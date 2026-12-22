package com.javcabr.printerbridge.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.javcabr.printerbridge.notify.LinkNotices
import com.javcabr.printerbridge.notify.TelegramNotifier
import com.javcabr.printerbridge.printer.LinkLoss
import com.javcabr.printerbridge.printer.ControllerEvents
import com.javcabr.printerbridge.printer.FakeKlipper
import com.javcabr.printerbridge.printer.FakeKlipperConnection
import com.javcabr.printerbridge.printer.FakeMarlin
import com.javcabr.printerbridge.printer.QuirkRegistry
import com.javcabr.printerbridge.printer.FakePrinterConnection
import com.javcabr.printerbridge.printer.PrinterConnection
import com.javcabr.printerbridge.printer.PrinterController
import com.javcabr.printerbridge.printer.RealPrinterConnection
import com.javcabr.printerbridge.server.ApiServer
import com.javcabr.printerbridge.server.BridgeHost
import com.javcabr.printerbridge.ui.MainActivity
import com.javcabr.printerbridge.printer.CdcPrinterConnection
import com.javcabr.printerbridge.printer.KlipperConnection
import com.javcabr.printerbridge.printer.KlipperPaths
import com.javcabr.printerbridge.usb.AndroidUsbIo
import com.javcabr.printerbridge.usb.SimCdcUsbIo
import com.javcabr.printerbridge.usb.SimKlipperUsbIo
import com.javcabr.printerbridge.usb.SimCh340UsbIo
import com.javcabr.printerbridge.usb.Transport
import com.javcabr.printerbridge.usb.UsbCatalog
import com.javcabr.printerbridge.usb.UsbProfile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Foreground service (type connectedDevice) that owns the PrinterController
 * (and through it the active PrinterConnection and all job state), the
 * embedded HTTP server (dashboard + REST + MCP) and Telegram notifications.
 *
 * Survives the activity going away and screen-off/Doze: it is a foreground
 * service (exempt from Doze's network and wake-lock restrictions), holds a
 * partial wake lock (always if keep_awake, else only while a job is active)
 * and a Wi-Fi lock, and is START_STICKY.
 *
 * Connection management relies on the DTR-safe real connection: connecting,
 * reconnecting (after app restart, USB re-attach, backend switch) and
 * disconnecting never reboot Marlin, so no re-homing is needed.
 *
 * adb control (all extras optional):
 *   am start-foreground-service -n <pkg>/com.javcabr.printerbridge.service.PrinterService \
 *     --es backend fake|real|sim-usb|sim-cdc|sim-klipper|fake-klipper --ez idle_temp_poll false --el real_settle_ms 4000 \
 *     --ez auto_connect false --ez connect true | --ez disconnect true | --ez stop true
 */
class PrinterService : Service(), ControllerEvents, BridgeHost {
    override lateinit var controller: PrinterController
    override lateinit var settings: AppSettings
    override lateinit var telegram: TelegramNotifier
    private lateinit var linkNotices: LinkNotices
    private lateinit var phoneAlerts: PhoneAlerts
    // HTTP/HTTPS listeners; (re)configured only on the "net-config" thread (see reconfigureServers)
    lateinit var tls: TlsManager
    @Volatile private var httpServer: ApiServer? = null
    @Volatile private var httpsServer: ApiServer? = null
    @Volatile private var httpError: String? = null
    @Volatile private var httpsError: String? = null
    private var httpKey: String? = null
    @Volatile private var httpsCertStamp = 0L
    private var httpsKey: String? = null
    private val netExec = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "net-config").apply { isDaemon = true } }
    private lateinit var usb: UsbManager
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val handler = Handler(Looper.getMainLooper())
    private val createdAt = SystemClock.elapsedRealtime()
    @Volatile private var permissionRequested = false
    private var lastNotifText = ""

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val dev = deviceExtra(i)
            val profile = dev?.let { UsbCatalog.identify(it) }   // a known printer board, or null for any other USB device
            when (i.action) {
                UsbManager.ACTION_USB_DEVICE_DETACHED -> if (profile != null) {
                    Log.w(TAG, "${profile.id} detached")
                    if (controller.connection()?.kind == "real") controller.onDeviceDetached("USB device detached")
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> if (profile != null && settings.backend == "real" && settings.autoConnect) {
                    Log.i(TAG, "${profile.id} attached: auto-connecting"); connectAsync()
                }
                ACTION_USB_PERMISSION -> {
                    val granted = i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    Log.i(TAG, "USB permission result: granted=$granted")
                    permissionRequested = false
                    if (granted && settings.backend == "real") connectAsync()
                }
            }
        }
    }

    private val ticker = object : Runnable {
        var n = 0L
        override fun run() {
            updateNotification()
            updateLocks()
            // hot-reload HTTPS when the keystore file was replaced (ACME renewal, regeneration, adb push)
            if (::tls.isInitialized && settings.tlsEnabled && httpsServer != null && tls.certStamp() != httpsCertStamp)
                reconfigureServers("certificate changed")
            if (n % 5 == 0L && ::phoneAlerts.isInitialized) phoneAlerts.tick()
            if (n++ % 15 == 0L) heartbeat()
            handler.postDelayed(this, 2000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        settings = AppSettings(this)
        settings.importConfigFile(getExternalFilesDir(null))
        telegram = TelegramNotifier(settings)
        linkNotices = LinkNotices(settings, telegram)
        tls = TlsManager(this, settings, settings.secrets)
        usb = getSystemService(Context.USB_SERVICE) as UsbManager
        createChannel()
        val n = buildNotification("Starting", null)
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        else startForeground(NOTIF_ID, n)
        controller = PrinterController(File(filesDir, "history.json"), File(filesDir, "gcode").apply { mkdirs() }, this, settings.controllerSettings())
        phoneAlerts = PhoneAlerts(settings, telegram, controller, { PhoneStatus.collect(this, File(filesDir, "gcode")) })
        runCatching { controller.quirks = QuirkRegistry.parse(assets.open("quirks.json").bufferedReader().use { it.readText() }) }
            .onFailure { Log.w(TAG, "quirks.json: $it") }
        applyRuntimeSettings()
        reconfigureServers("start")
        Thread(::renewalLoop, "tls-renewal").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
        val f = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED); addAction(UsbManager.ACTION_USB_DEVICE_DETACHED); addAction(ACTION_USB_PERMISSION)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbReceiver, f, RECEIVER_NOT_EXPORTED) else registerReceiver(usbReceiver, f)
        handler.post(ticker)
        Log.i(TAG, "service created: backend=${settings.backend} http=${settings.httpEnabled}@${settings.httpBind}:${settings.httpPort} " +
            "tls=${settings.tlsEnabled}:${settings.httpsPort} api_token_set=${settings.apiToken.isNotEmpty()}")
    }

    private var firstStart = true

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        intent?.let { i ->
            if (i.getBooleanExtra("stop", false)) { stopSelf(); return START_NOT_STICKY }
            i.getStringExtra("backend")?.let { settings.backend = it }
            // fake backend only: answer as the SKR Mini E3 V3.0 + BLTouch (--es fake_profile skr) or as the Ender 3 (anything else)
            if (i.hasExtra("fake_profile")) FakeMarlin.shared.skr = i.getStringExtra("fake_profile") == "skr"
            // sim-klipper-usb only: where tools/klipper_sim_mcu_bridge.py listens (the emulator reaches the laptop at 10.0.2.2)
            i.getStringExtra("sim_mcu_addr")?.let { settings.simMcuAddress = it }
            if (i.hasExtra("idle_temp_poll")) settings.idleTempPoll = i.getBooleanExtra("idle_temp_poll", true)
            if (i.hasExtra("real_settle_ms")) settings.realSettleMs = i.getLongExtra("real_settle_ms", 750)
            // diagnostics (adb only): log every bulk-IN packet length and every received line other than "ok"
            if (i.hasExtra("rx_trace")) AndroidUsbIo.rxTrace = i.getBooleanExtra("rx_trace", false)
            applyRuntimeSettings()
            if (i.getBooleanExtra("disconnect", false)) Thread { runCatching { disconnectPrinter() }.onFailure { Log.w(TAG, "disconnect: $it") } }.start()
            if (i.hasExtra("auto_connect")) settings.autoConnect = i.getBooleanExtra("auto_connect", true)
            // lock-out recovery over adb: --ez restrict_to_tailnet false / --es allowed_cidrs ""
            if (i.hasExtra("restrict_to_tailnet")) settings.restrictToTailnet = i.getBooleanExtra("restrict_to_tailnet", false)
            if (i.hasExtra("allowed_cidrs")) try { settings.allowedCidrs = settings.cidrsFrom(i.getStringExtra("allowed_cidrs") ?: "") }
                catch (e: IllegalArgumentException) { Log.w(TAG, "ignored allowed_cidrs extra: ${e.message}") }
            if (i.getBooleanExtra("connect", false)) { firstStart = false; connectAsync() }
        }
        // Initial auto-connect happens here (not in onCreate) so start extras apply first.
        if (firstStart) { firstStart = false; if (settings.autoConnect) connectAsync() }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        Log.i(TAG, "service destroyed")
        handler.removeCallbacksAndMessages(null)
        try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}
        netExec.execute { httpServer?.stop(); httpsServer?.stop() }
        netExec.shutdown()
        Thread { runCatching { controller.disconnect() } }.start()
        wakeLock?.takeIf { it.isHeld }?.release()
        wifiLock?.takeIf { it.isHeld }?.release()
        instance = null
        super.onDestroy()
    }

    // ------------------------------------------------------------------ BridgeHost

    /** Open the attached device on the Android USB Host API, asking for permission first if needed. */
    private fun openAndroidUsb(d: UsbDevice, profile: UsbProfile): AndroidUsbIo {
        if (!usb.hasPermission(d)) {
            requestUsbPermission(d)
            throw IllegalStateException("USB permission not granted yet for ${profile.name}: accept the dialog on the phone, then connect again")
        }
        return AndroidUsbIo(usb, d)
    }

    fun makeConnection(backend: String): PrinterConnection {
        if (backend != "sim-cdc") FakeMarlin.shared.marlin2 = false   // SimCdcUsbIo switches it on for itself
        return when (backend) {
            "fake" -> FakePrinterConnection(FakeMarlin.shared)
            "sim-usb" -> RealPrinterConnection(this, "sim-usb",
                { SimCh340UsbIo(FakeMarlin.shared, staleOnOpen = byteArrayOf(0xf8.toByte(), 0x80.toByte(), 0x78, 0xfe.toByte(), 0x00, 0x86.toByte(), 0x0e)) },
                { false }, settings.realSettleMs)
            // Simulated SKR (native USB CDC, Marlin 2) with a port that stays silent until DTR is raised.
            "sim-cdc" -> CdcPrinterConnection("sim-cdc", UsbCatalog.KNOWN.first { it.transport == Transport.CDC_ACM },
                { SimCdcUsbIo(FakeMarlin.shared, requireDtr = true) }, { false }, settings.realSettleMs)
            // klippy against its own fake MCU: the whole Klipper path (Python glue, Kotlin backend, controller) with no board.
            "sim-klipper" -> KlipperConnection("sim-klipper", this, null, { false })
            // text-level fake of klippy's G-code port (no Python, no klippy): tests the app's Klipper paths on any build
            "fake-klipper" -> FakeKlipperConnection(FakeKlipper.shared)
            // the same relay to a real board, with Klipper's own firmware (host build) as the board
            "sim-klipper-usb" -> KlipperConnection("sim-klipper-usb", this, { SimKlipperUsbIo(settings.simMcuAddress) }, { false }, simBoard = true)
            // The printer over USB. The board is detected from its USB ids: a CH340 uses the Python driver
            // (Marlin 1.1.6 Ender 3 board), a CDC-ACM board (SKR Mini E3 V3.0) uses CdcPrinterConnection.
            "real" -> {
                val found = UsbCatalog.find(usb)
                // A board that names itself "Klipper" in its USB descriptor gets the Klipper backend (klippy runs
                // in the app, docs/KLIPPER.md). Nothing is sent to it before klippy's own identify handshake.
                // Boards on Marlin never take this branch, so the CH340 Ender 3 board and the Marlin SKR are unchanged.
                if (found != null && found.hint == UsbCatalog.FirmwareHint.KLIPPER && KlipperPaths(this).builtIn)
                    return KlipperConnection("real", this, { openAndroidUsb(found.device, found.profile) }, { settings.realSafetyLock })
                // The descriptor strings can say what a board runs before anything is sent to it (Klipper
                // boards name themselves "Klipper"); a board in a bootloader isn't a printer yet either.
                val refusal = found?.let { UsbCatalog.refusal(it.hint) }
                    ?.let { if (it.contains("Klipper") && !KlipperPaths(this).builtIn) "$it. ${KlipperPaths.NOT_BUILT_IN}" else it }
                    ?: UsbCatalog.findRefused(usb)?.let { (d, why) -> "${AndroidUsbIo.describe(d)}: $why" }
                if (refusal != null)
                    CdcPrinterConnection("real", found?.profile ?: UsbCatalog.GENERIC_CDC, { throw IOException(refusal) },
                        { settings.realSafetyLock }, settings.realSettleMs)
                else if (found != null && found.profile.transport == Transport.CDC_ACM)
                    CdcPrinterConnection("real", found.profile, { openAndroidUsb(found.device, found.profile) },
                        { settings.realSafetyLock }, settings.realSettleMs)
                else
                    RealPrinterConnection(this, "real", {
                        val f = UsbCatalog.find(usb)?.takeIf { it.profile.transport == Transport.CH340 }
                            ?: throw IOException("no supported printer board attached (looking for a CH340 1a86:7523 or a CDC-ACM board such as the SKR Mini E3 V3.0 0483:5740)")
                        openAndroidUsb(f.device, f.profile)
                    }, { settings.realSafetyLock }, settings.realSettleMs)
            }
            else -> throw IllegalArgumentException("unknown backend $backend")
        }
    }

    override fun connectBackend(backend: String?): JSONObject {
        if (backend != null) settings.backend = backend
        applyRuntimeSettings()
        return controller.connect(makeConnection(settings.backend))
    }

    fun connectAsync() = Thread {
        try { connectBackend(null) } catch (e: Exception) { Log.w(TAG, "connect (${settings.backend}) failed: ${e.message}"); DiagLog.record("W", "connect", "connect (${settings.backend}) failed: ${e.message}") }
    }.start()

    override fun disconnectPrinter(): JSONObject = controller.disconnect()

    fun requestUsbPermission(d: UsbDevice) {
        if (permissionRequested) return
        permissionRequested = true
        Log.i(TAG, "requesting USB permission for ${AndroidUsbIo.describe(d)}")
        val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_USB_PERMISSION).setPackage(packageName),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        usb.requestPermission(d, pi)
    }

    override fun simulateError(kind: String): JSONObject {
        val c = controller.connection() ?: throw IllegalStateException("not connected")
        when {
            c is FakePrinterConnection && kind == "disconnect" -> c.simulateDisconnect()
            c is FakeKlipperConnection && kind == "disconnect" -> c.simulateDisconnect()
            c.kind == "fake" || c.kind == "sim-usb" || c.kind == "sim-cdc" -> FakeMarlin.shared.triggerError(kind)
            c is FakeKlipperConnection -> FakeKlipper.shared.triggerError(kind)
            else -> throw IllegalStateException("simulated errors are only available on the fake / sim-usb / sim-cdc backends")
        }
        return JSONObject().put("triggered", kind).put("backend", c.kind)
    }

    override fun applyRuntimeSettings() {
        // listener changes (ports, bind, TLS on/off) apply shortly after, so the HTTP response
        // carrying the config change still gets out before its listener may restart
        if (::tls.isInitialized) handler.postDelayed({ reconfigureServers("settings") }, 400)
        controller.settings = settings.controllerSettings()
        FakeMarlin.shared.lineDelayMs = settings.fakeLineDelayMs
        FakeMarlin.shared.timeScale = settings.fakeTimeScale
        FakeMarlin.shared.injectResendEvery = settings.fakeInjectResendEvery
    }

    override fun serviceInfo(): JSONObject {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val port = settings.httpPort
        val urls = mutableListOf<String>()
        if (httpServer != null) urls += if (settings.httpBind == "127.0.0.1") listOf("http://127.0.0.1:$port/") else ipv4Addresses().map { "http://$it:$port/" }
        if (httpsServer != null) {
            if (settings.tlsDomain.isNotEmpty()) urls += "https://${settings.tlsDomain}:${settings.httpsPort}/"
            urls += ipv4Addresses().map { "https://$it:${settings.httpsPort}/" }
        }
        return JSONObject()
            .put("uptime_s", (SystemClock.elapsedRealtime() - createdAt) / 1000)
            .put("backend_setting", settings.backend)
            .put("http_port", port).put("http_enabled", settings.httpEnabled).put("http_bind", settings.httpBind)
            .put("http_running", httpServer != null).put("http_error", httpError ?: JSONObject.NULL)
            .put("tls", tls.shortJson(httpsServer != null))
            .put("access", settings.accessJson())
            .put("urls", JSONArray(urls))
            .put("wake_lock_held", wakeLock?.isHeld == true).put("wifi_lock_held", wifiLock?.isHeld == true)
            .put("device_idle_mode", pm.isDeviceIdleMode).put("interactive", pm.isInteractive)
            .put("ignoring_battery_optimizations", pm.isIgnoringBatteryOptimizations(packageName))
            .put("usb_permission", UsbCatalog.find(usb)?.let { usb.hasPermission(it.device) } ?: JSONObject.NULL)
            .put("usb_detected", UsbCatalog.find(usb)?.let { f ->
                JSONObject().put("profile", f.profile.id).put("name", f.profile.name).put("transport", f.profile.transport.wire)
                    .put("vendor_id", "%04x".format(f.device.vendorId)).put("product_id", "%04x".format(f.device.productId))
                    .put("manufacturer", f.device.manufacturerName ?: JSONObject.NULL)
                    .put("product", f.device.productName ?: JSONObject.NULL).put("verified", f.profile.verified)
                    .put("firmware_hint", f.hint.name.lowercase())
            } ?: JSONObject.NULL)
            .put("real_safety_lock", settings.realSafetyLock)
            .put("phone", PhoneStatus.collect(this, File(filesDir, "gcode")))
    }

    // ------------------------------------------------------------------ ControllerEvents

    override fun onJobFinished(job: JSONObject) {
        val st = job.optString("state")
        if (st == "done" || st == "error" || (st == "cancelled" && settings.notifyOnCancel))
            telegram.notify("job_$st", TelegramNotifier.jobMessage(job))
        handler.post { updateNotification(force = true) }
    }

    override fun onPrinterError(message: String) {
        telegram.notify("printer_error", "[Printer Bridge] Printer error: $message")
        handler.post { updateNotification(force = true) }
    }

    /** The link dropped: tell the person only as much as the situation deserves (see [LinkNotices]); the controller already wrote it to the log. */
    override fun onLinkLost(loss: LinkLoss) {
        linkNotices.onLost(loss)
        DiagLog.usbError(loss.kind, loss.message)   // MCP batch 6: service_health, get_log
        handler.post { updateNotification(force = true) }
    }

    override fun onLinkRestored() { linkNotices.onRestored() }

    override fun onNotice(kind: String, message: String) {
        telegram.notify(kind, "[Printer Bridge] $message")
        handler.post { updateNotification(force = true) }
    }

    override fun onStateChanged() { handler.post { updateNotification() } }

    // ------------------------------------------------------------------ internals

    /**
     * Brings the listeners in line with the settings and the current certificate. Runs on the
     * single "net-config" thread, never on printer-io, so a print job is unaffected. Restarting
     * the HTTPS listener (hot reload) drops in-flight HTTPS connections for a moment only.
     */
    fun reconfigureServers(reason: String) {
        if (netExec.isShutdown) return
        netExec.execute {
            try { doReconfigure(reason) } catch (t: Throwable) { Log.e(TAG, "reconfigure ($reason) failed: ${t.javaClass.simpleName}: ${t.message}") }
        }
    }

    private fun doReconfigure(reason: String) {
        val timeout = fi.iki.elonen.NanoHTTPD.SOCKET_READ_TIMEOUT
        // plain HTTP
        val hk = "${settings.httpBind}:${settings.httpPort}"
        if (!settings.httpEnabled || hk != httpKey) {
            httpServer?.let { it.stop(); Log.i(TAG, "HTTP listener stopped ($reason)") }
            httpServer = null; httpKey = null
        }
        if (settings.httpEnabled && httpServer == null) {
            try {
                httpServer = ApiServer(this, settings.httpBind, settings.httpPort, this).also { it.start(timeout, false) }
                httpKey = hk; httpError = null
                Log.i(TAG, "HTTP listener on $hk ($reason)")
            } catch (e: IOException) { httpError = e.toString(); Log.e(TAG, "HTTP listener failed: $e") }
        }
        // HTTPS
        if (settings.tlsEnabled) {
            try { tls.ensureCert() } catch (e: Exception) { httpsError = "certificate: ${e.javaClass.simpleName}"; Log.e(TAG, "self-signed certificate failed", e) }
        }
        val wantHttps = settings.tlsEnabled && tls.hasCert()
        val stamp = tls.certStamp()
        val sk = "${settings.httpsPort}:$stamp"
        if (!wantHttps || sk != httpsKey) {
            httpsServer?.let { it.stop(); Log.i(TAG, "HTTPS listener stopped ($reason)") }
            httpsServer = null; httpsKey = null
        }
        if (wantHttps && httpsServer == null) {
            try {
                val srv = ApiServer(this, "0.0.0.0", settings.httpsPort, this, secure = true)
                srv.makeSecure(tls.sslServerSocketFactory(), null)
                srv.start(timeout, false)
                httpsServer = srv; httpsKey = sk; httpsCertStamp = stamp; httpsError = null
                val info = tls.certInfo()
                Log.i(TAG, "HTTPS listener on 0.0.0.0:${settings.httpsPort} ($reason), cert ${info?.optString("subject_cn")} " +
                    "issuer ${info?.optString("issuer_cn")} serial ${info?.optString("serial")} expires ${info?.optString("not_after")}")
            } catch (e: Exception) { httpsError = "${e.javaClass.simpleName}: ${e.message}"; Log.e(TAG, "HTTPS listener failed: $httpsError") }
        }
    }

    // ------------------------------------------------------------------ TLS (BridgeHost)

    override fun tlsStatus(): JSONObject = tls.statusJson(httpsServer != null, httpsError)

    override fun tlsSelfSigned(confirm: Boolean): JSONObject {
        if (tls.source() == "acme" && !confirm)
            throw IllegalArgumentException("the current certificate was issued by ACME; send {\"confirm\": true} to replace it with a self-signed one")
        tls.makeSelfSigned()
        reconfigureServers("self-signed certificate regenerated")
        return tlsStatus()
    }

    private fun printJobActive() = controller.currentJobState in setOf("queued", "printing", "pausing", "paused", "resuming")

    override fun tlsIssue(): JSONObject = startIssuance("manual")

    private fun startIssuance(trigger: String): JSONObject = tls.issueAsync(trigger, printJobActive()) { ok, msg ->
        if (ok) {
            reconfigureServers("ACME certificate installed")
            telegram.notify("tls_renewed", "[Printer Bridge] TLS $msg")
        } else {
            telegram.notify("tls_failed", "[Printer Bridge] TLS certificate issuance/renewal FAILED for ${settings.tlsDomain}: $msg")
        }
        synchronized(renewLock) { renewLock.notifyAll() }
    }

    /**
     * Renewal scheduler: checks 60 s after start and then every 24 h; renews when the cert is
     * missing/self-signed/staging-vs-production mismatch/for another domain/< 30 days left.
     * Does nothing while TLS is off or ACME isn't configured. Defers (30 min) while a print job
     * is active. Failures back off 1 h, 2 h, 4 h ... 24 h.
     */
    private val renewLock = Object()
    private fun renewalLoop() {
        var wait = 60_000L
        var backoff = 3_600_000L
        while (!netExec.isShutdown) {
            tls.updateMeta { it.put("next_check_at", System.currentTimeMillis() + wait) }
            synchronized(renewLock) { renewLock.wait(wait) }
            if (netExec.isShutdown) return
            val reason = try { tls.renewalReason() } catch (e: Exception) { null }
            if (reason == null || tls.issuing()) { wait = DAY_MS; continue }
            if (printJobActive()) { Log.i(TAG, "certificate renewal due ($reason) but a print job is active: retry in 30 min"); wait = 30 * 60_000L; continue }
            Log.i(TAG, "certificate renewal due: $reason")
            try {
                startIssuance("scheduled: $reason")
                while (tls.issuing()) synchronized(renewLock) { renewLock.wait(5_000) }
            } catch (e: Exception) { Log.w(TAG, "scheduled issuance not started: ${tls.redact(e.message)}") }
            if (tls.jobJson().optString("state") == "succeeded") { wait = DAY_MS; backoff = 3_600_000L }
            else { wait = backoff; backoff = minOf(backoff * 2, DAY_MS) }
        }
    }

    override fun tlsChainPem(): String? = if (tls.hasCert()) tls.chainPem() else null
    override fun tlsCaPem(): String? = if (tls.hasCert()) tls.caPem() else null

    private fun updateLocks() {
        val jobActive = controller.statusJson().optJSONObject("job")?.optString("state") in setOf("queued", "printing", "pausing", "paused", "resuming")
        val want = settings.keepAwake || jobActive
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (wakeLock == null) wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PrinterBridge:service").apply { setReferenceCounted(false) }
        if (want && wakeLock?.isHeld != true) { wakeLock?.acquire(); Log.i(TAG, "wake lock acquired") }
        if (!want && wakeLock?.isHeld == true) { wakeLock?.release(); Log.i(TAG, "wake lock released") }
        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "PrinterBridge:wifi").apply { setReferenceCounted(false) }
        }
        if (wifiLock?.isHeld != true) wifiLock?.acquire()
    }

    private fun heartbeat() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val s = controller.statusJson()
        val j = s.optJSONObject("job")
        Log.i(TAG, "HEARTBEAT uptime=${(SystemClock.elapsedRealtime() - createdAt) / 1000}s idle=${pm.isDeviceIdleMode} " +
            "interactive=${pm.isInteractive} conn=${s.getJSONObject("connection").optString("state")} " +
            "job=${j?.optString("state")} ${j?.optInt("lines_done")}/${j?.optInt("lines_total")} (${j?.optDouble("progress_pct")}%) " +
            "hotend=${s.getJSONObject("temps").opt("hotend")} wake=${wakeLock?.isHeld}")
        DiagLog.heartbeat("uptime=${(SystemClock.elapsedRealtime() - createdAt) / 1000}s conn=${s.getJSONObject("connection").optString("state")} job=${j?.optString("state")} wake=${wakeLock?.isHeld} idle=${pm.isDeviceIdleMode}")   // MCP batch 6
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Printer status", NotificationManager.IMPORTANCE_LOW))
    }

    private fun buildNotification(text: String, progress: Int?): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Printer Bridge")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .apply { if (progress != null) setProgress(1000, progress, false) }
            .build()
    }

    private fun updateNotification(force: Boolean = false) {
        if (!::controller.isInitialized) return
        val s = controller.statusJson()
        val conn = s.getJSONObject("connection")
        val j = s.optJSONObject("job")
        val t = s.getJSONObject("temps")
        fun temp(k: String) = if (t.isNull(k)) "-" else "%.0f".format(t.getDouble(k))
        val temps = "T ${temp("hotend")}/${temp("hotend_target")} B ${temp("bed")}/${temp("bed_target")}"
        val text = if (j != null && j.optString("state") in setOf("queued", "printing", "pausing", "paused", "resuming"))
            "${j.optString("state")} ${j.optString("file")} ${j.optDouble("progress_pct")}% | $temps"
        else "${conn.optString("backend", "-")} ${conn.optString("state")}${j?.let { " | last job ${it.optString("state")}" } ?: ""} | $temps"
        if (!force && text == lastNotifText) return
        lastNotifText = text
        val prog = if (j != null && j.optString("state") in setOf("printing", "pausing", "paused", "resuming")) (j.optDouble("progress_pct") * 10).toInt() else null
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text, prog))
    }

    private fun deviceExtra(i: Intent): UsbDevice? =
        if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        else @Suppress("DEPRECATION") i.getParcelableExtra(UsbManager.EXTRA_DEVICE)

    companion object {
        const val TAG = "PrinterBridge.svc"
        const val CHANNEL = "printer"
        const val NOTIF_ID = 1
        const val DAY_MS = 24 * 3_600_000L
        const val ACTION_USB_PERMISSION = "com.javcabr.printerbridge.USB_PERMISSION"
        @Volatile var instance: PrinterService? = null

        fun ipv4Addresses(): List<String> = try {
            NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>().map { it.hostAddress ?: "" }
        } catch (e: Exception) { emptyList() }
    }
}
