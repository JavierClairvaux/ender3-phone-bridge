package com.javcabr.printerbridge.printer

import android.content.Context
import android.util.Log
import com.chaquo.python.PyException
import com.chaquo.python.PyObject
import com.javcabr.printerbridge.usb.AndroidUsbIo
import com.javcabr.printerbridge.usb.CdcControl
import com.javcabr.printerbridge.usb.UsbIo
import org.json.JSONObject
import java.io.IOException

/**
 * A printer running Klipper. klippy (Klipper's host software) runs inside the app (python/klipper_link.py) and
 * this class speaks to it in the Marlin dialect klippy offers on its G-code port, the same way OctoPrint does:
 * `ok`, `ok T:.. /.. B:.. /..`, `// message`, `!! error`. So [PrinterController], the job streaming, the
 * dashboard, Telegram and MCP all work unchanged on top of it.
 *
 * Three flavours:
 *  - a real board ([usbIo] = AndroidUsbIo): klippy gets a pty whose other end is relayed to the board over the
 *    [UsbIo] (the same userspace USB the Marlin CDC backend uses);
 *  - `sim-klipper-usb` ([simBoard]): the same relay, to Klipper's host-built MCU firmware on the laptop over TCP;
 *  - `sim-klipper` ([usbIo] null): klippy against its own built-in fake MCU, no relay.
 *
 * What differs from Marlin and is NOT modelled here: no `busy:` lines (a long G28 delays a queued M105's answer),
 * no M85 (Klipper answers "Unknown command", which the controller learns), `FIRMWARE_RESTART` re-enumerates the USB
 * device so the app has to reconnect. A board reset by DTR does not exist: [resetBoard] is refused.
 * The safety lock is the same as the other backends: only M115, M105, M503, M114, M119 pass while it is on.
 */
class KlipperConnection(
    override val kind: String,
    private val context: Context,
    private val usbIo: (() -> UsbIo)?,
    private val readOnlyLock: () -> Boolean,
    /** True for the simulated USB board ([com.javcabr.printerbridge.usb.SimKlipperUsbIo]): use the pin-less test config. */
    private val simBoard: Boolean = false,
) : PrinterConnection {
    private var host: PyObject? = null
    private var io: UsbIo? = null
    @Volatile override var isOpen = false; private set
    @Volatile var linesWritten = 0L; private set
    private var openInfo: Map<String, Any?> = emptyMap()
    private val paths = KlipperPaths(context)

    override fun open() {
        val version = try { paths.prepare() } catch (e: IllegalStateException) { throw IOException(e.message, e) }
        val simulated = usbIo == null
        if (simulated && !paths.hasSimDict) throw IOException("sim-klipper needs this build to include a klipper.dict (-PklipperSimDict)")
        val newIo = usbIo?.invoke()
        try {
            System.loadLibrary("klipper_chelper")        // so klippy's dlopen by name finds the one packaged in the APK
            val py = RealPrinterConnection.py(context)
            val cfg = if (simulated) paths.simConfig else if (simBoard) paths.simUsbConfig else paths.config
            val h = py.getModule("klipper_link").callAttr(
                "create", paths.klippyDir.path, cfg.path, paths.log.path,
                newIo, newIo as? CdcControl,
                if (simulated) paths.simDict.path else null,
                if (simulated) paths.simOut.path else null,
                version)
            host = h; io = newIo
            // klippy answers M115 before it has reached the MCU; only `Ready` means the printer is usable.
            try { h.callAttr("wait_ready", READY_TIMEOUT_S) }
            catch (e: PyException) { try { h.callAttr("stop", 5.0) } catch (_: Exception) {}; throw IOException(e.message ?: "klippy did not become ready", e) }
            isOpen = true; linesWritten = 0
            openInfo = mapOf("klipper_version" to version, "config" to cfg.path, "klippy_log" to paths.log.path,
                "mode" to if (simulated) "sim" else "usb", "opened_at" to System.currentTimeMillis())
            Log.i(TAG, "opened $kind: $openInfo")
        } catch (e: Throwable) {
            try { newIo?.close() } catch (_: Throwable) {}
            host = null; io = null; isOpen = false
            throw if (e is IOException) e else IOException("klippy start failed: ${e.message}", e)
        }
    }

    override fun close() {
        val h = host ?: return
        isOpen = false
        try { h.callAttr("stop", 10.0) } catch (e: Exception) { Log.w(TAG, "close: $e") }
        host = null; io = null
        Log.i(TAG, "closed $kind")
    }

    override fun writeLine(line: String) {
        if (readOnlyLock()) {
            val code = RealPrinterConnection.commandWord(line)
            if (!isReadOnly(line)) throw SafetyLockException(
                "real-printer safety lock is ON: '$code' refused (only ${(RealPrinterConnection.READ_ONLY + KLIPPER_READ_ONLY).joinToString()} " +
                "and M211 without arguments allowed; disable the lock in Settings for the hardware pass)")
        }
        val h = host ?: throw IOException("not open")
        try { h.callAttr("write_line", line); linesWritten++ } catch (e: PyException) { throw IOException("write failed: ${e.message}", e) }
    }

    override fun readLine(timeoutMs: Long): String? {
        val h = host ?: throw IOException("not open")
        return try { h.callAttr("read_line", timeoutMs / 1000.0)?.toString() } catch (e: PyException) { throw IOException("read failed: ${e.message}", e) }
    }

    override fun resetBoard() {
        if (readOnlyLock()) throw SafetyLockException("real-printer safety lock is ON: board reset refused")
        throw IOException("a Klipper board is not reset by the host link: send FIRMWARE_RESTART (re-enumerates USB, then reconnect) or power-cycle the printer")
    }

    override fun allowsMotion() = !readOnlyLock()

    /** klippy's own state, for /api/connection: starting | running | stopped | failed, plus relay byte counters. */
    fun hostInfo(): Map<String, Any?> = try {
        host?.callAttr("info_json")?.let { JSONObject(it.toString()).toMap() } ?: emptyMap()
    } catch (e: Exception) { mapOf("info_error" to e.message) }

    override fun klipperProfile(): JSONObject? {
        val h = host ?: return null
        return try { JSONObject(h.callAttr("profile_json", 5.0).toString()) }
        catch (e: Exception) { JSONObject().put("state", "unknown").put("state_message", "profile query failed: ${e.message}").put("errors", org.json.JSONArray().put(e.message ?: "error")) }
    }

    override fun klipperStatus(): JSONObject? = pyJson("status_json", 3.0)
    override fun klipperEndstops(): JSONObject? = pyJson("endstops_json", 10.0)
    override fun klipperDrivers(): JSONObject? = pyJson("drivers_json", 10.0)
    override fun klipperMesh(points: List<Pair<Double, Double>>): JSONObject? {
        val h = host ?: return null
        val pts = org.json.JSONArray().also { a -> points.forEach { a.put(org.json.JSONArray().put(it.first).put(it.second)) } }
        return try { JSONObject(h.callAttr("mesh_json", pts.toString(), 5.0).toString()) }
        catch (e: Exception) { JSONObject().put("error", "mesh_json failed: ${e.message}") }
    }

    private fun pyJson(fn: String, timeoutS: Double): JSONObject? {
        val h = host ?: return null
        return try { JSONObject(h.callAttr(fn, timeoutS).toString()) }
        catch (e: Exception) { JSONObject().put("error", "$fn failed: ${e.message}") }
    }

    override fun info(): Map<String, Any?> {
        val usb = io as? AndroidUsbIo
        return mapOf("backend" to kind, "open" to isOpen, "safety_lock" to readOnlyLock(), "lines_written" to linesWritten,
            "usb_device" to usb?.let { AndroidUsbIo.describe(it.device) },
            "usb_rx_bytes" to usb?.rxBytes, "usb_failure" to usb?.failure) + openInfo + mapOf("klippy" to hostInfo())
    }

    private fun JSONObject.toMap(): Map<String, Any?> = keys().asSequence().associateWith { k -> opt(k).takeIf { it != JSONObject.NULL } }

    companion object {
        /** Klipper's own read-only reports (no effect on the printer), allowed with the safety lock on, without arguments. */
        val KLIPPER_READ_ONLY = setOf("STATUS", "GET_POSITION")

        /** Marlin's read-only set (shared with the other backends) plus [KLIPPER_READ_ONLY]. Everything else is refused. */
        fun isReadOnly(line: String): Boolean {
            if (RealPrinterConnection.isReadOnly(line)) return true
            if (RealPrinterConnection.commandWord(line) !in KLIPPER_READ_ONLY) return false
            var rest = line.substringBefore('*').substringBefore(';').trim()
            if (rest.startsWith("N")) rest = rest.substringAfter(' ', "").trim()
            return rest.split(Regex("\\s+")).size == 1      // an argument could change something: refuse
        }

        const val TAG = "PrinterBridge.klipper"
        const val READY_TIMEOUT_S = 45.0
    }
}
