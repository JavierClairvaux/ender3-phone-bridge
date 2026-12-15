package com.javcabr.printerbridge.service

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.javcabr.printerbridge.BuildConfig
import com.javcabr.printerbridge.printer.ControllerSettings
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom

/**
 * All runtime settings, in SharedPreferences ("settings"). Changed from the
 * Settings screen, the REST API (/api/config/...), service start extras, or a
 * one-shot local config file (see [importConfigFile]).
 */
class AppSettings(context: Context) {
    val prefs: SharedPreferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    /** Encrypted store for secrets (GoDaddy credentials, keystore password). */
    val secrets = SecretStore(context)

    init {
        if (!prefs.contains(K_API_TOKEN)) prefs.edit().putString(K_API_TOKEN, randomToken()).apply()
    }

    var backend: String
        get() = prefs.getString(K_BACKEND, BuildConfig.DEFAULT_BACKEND) ?: "fake"
        set(v) { require(v in BACKENDS) { "backend must be one of $BACKENDS" }; prefs.edit().putString(K_BACKEND, v).apply() }
    /** sim-klipper-usb: host:port of the simulated Klipper MCU bridge (not persisted: set per run over adb). */
    @Volatile var simMcuAddress: String = "10.0.2.2:28555"
    var apiToken: String
        get() = prefs.getString(K_API_TOKEN, "") ?: ""
        set(v) = prefs.edit().putString(K_API_TOKEN, v).apply()
    var httpPort: Int
        get() = prefs.getInt("http_port", 8080)
        set(v) = prefs.edit().putInt("http_port", v).apply()
    var autoConnect: Boolean
        get() = prefs.getBoolean("auto_connect", true)
        set(v) = prefs.edit().putBoolean("auto_connect", v).apply()
    var keepAwake: Boolean
        get() = prefs.getBoolean("keep_awake", true)
        set(v) = prefs.edit().putBoolean("keep_awake", v).apply()

    // real printer
    /** Real backend only accepts M115/M105/M503/M114/M119 while this is on. ON until the hardware pass. */
    var realSafetyLock: Boolean
        get() = prefs.getBoolean("real_safety_lock", true)
        set(v) = prefs.edit().putBoolean("real_safety_lock", v).apply()
    var realSettleMs: Long
        get() = prefs.getLong("real_settle_ms", 750)
        set(v) = prefs.edit().putLong("real_settle_ms", v).apply()

    // controller
    var idleTempPoll: Boolean
        get() = prefs.getBoolean("idle_temp_poll", true)
        set(v) = prefs.edit().putBoolean("idle_temp_poll", v).apply()
    var idleShutdownS: Int
        get() = prefs.getInt("idle_shutdown_s", 300)
        set(v) = prefs.edit().putInt("idle_shutdown_s", v).apply()
    var notifyOnCancel: Boolean
        get() = prefs.getBoolean("notify_on_cancel", false)
        set(v) = prefs.edit().putBoolean("notify_on_cancel", v).apply()

    // notifications beyond print done/error (batch 2)
    /** Telegram message when a `hold_temperature` soak ends or runs into trouble (a call can still mute it with notify: false). */
    var notifyOnSoak: Boolean
        get() = prefs.getBoolean("notify_on_soak", true)
        set(v) = prefs.edit().putBoolean("notify_on_soak", v).apply()
    /** active_only (default): message only when something was running; always; off. */
    var notifyDisconnect: String
        get() = prefs.getString("notify_disconnect", "active_only") ?: "active_only"
        set(v) { require(v in NOTIFY_DISCONNECT_MODES) { "notify_disconnect must be one of $NOTIFY_DISCONNECT_MODES" }; prefs.edit().putString("notify_disconnect", v).apply() }
    /** An idle disconnect that comes back within this many seconds is ignored (USB re-enumeration, a Wi-Fi blip). */
    var disconnectDebounceS: Int
        get() = prefs.getInt("disconnect_debounce_s", 10)
        set(v) { require(v in 0..600) { "disconnect_debounce_s must be 0..600" }; prefs.edit().putInt("disconnect_debounce_s", v).apply() }
    /** An idle printer that stays disconnected this long gets one single notice. */
    var disconnectIdleNoticeS: Int
        get() = prefs.getInt("disconnect_idle_notice_s", 1800)
        set(v) { require(v in 1..86400) { "disconnect_idle_notice_s must be 1..86400" }; prefs.edit().putInt("disconnect_idle_notice_s", v).apply() }
    /** While disconnected with something running: "still disconnected after N min" every this many seconds. */
    var disconnectFollowupS: Int
        get() = prefs.getInt("disconnect_followup_s", 300)
        set(v) { require(v in 1..86400) { "disconnect_followup_s must be 1..86400" }; prefs.edit().putInt("disconnect_followup_s", v).apply() }
    /** Phone alerts while the printer is busy (low battery, thermal throttling, Wi-Fi or VPN drop, slow responses). */
    var phoneAlerts: Boolean
        get() = prefs.getBoolean("phone_alerts", true)
        set(v) = prefs.edit().putBoolean("phone_alerts", v).apply()
    var phoneAlertBatteryPct: Int
        get() = prefs.getInt("phone_alert_battery_pct", 20)
        set(v) { require(v in 1..99) { "phone_alert_battery_pct must be 1..99" }; prefs.edit().putInt("phone_alert_battery_pct", v).apply() }
    /** The idle/print temperature poll answering slower than this (smoothed) counts as degraded. */
    var phoneAlertSlowMs: Int
        get() = prefs.getInt("phone_alert_slow_ms", 3000)
        set(v) { require(v in 200..120000) { "phone_alert_slow_ms must be 200..120000" }; prefs.edit().putInt("phone_alert_slow_ms", v).apply() }

    fun notificationsJson(): JSONObject = JSONObject().put("notify_on_cancel", notifyOnCancel).put("notify_on_soak", notifyOnSoak)
        .put("notify_disconnect", notifyDisconnect).put("disconnect_debounce_s", disconnectDebounceS)
        .put("disconnect_idle_notice_s", disconnectIdleNoticeS).put("disconnect_followup_s", disconnectFollowupS)
        .put("phone_alerts", phoneAlerts).put("phone_alert_battery_pct", phoneAlertBatteryPct).put("phone_alert_slow_ms", phoneAlertSlowMs)

    // pause / park (see PauseSettings)
    var pauseParkEnabled: Boolean
        get() = prefs.getBoolean("pause_park_enabled", true)
        set(v) = prefs.edit().putBoolean("pause_park_enabled", v).apply()
    var pauseParkX: Double
        get() = prefs.getFloat("pause_park_x", 10f).toDouble()
        set(v) = prefs.edit().putFloat("pause_park_x", v.toFloat()).apply()
    var pauseParkY: Double
        get() = prefs.getFloat("pause_park_y", 210f).toDouble()
        set(v) = prefs.edit().putFloat("pause_park_y", v.toFloat()).apply()
    var pauseZRaiseMm: Double
        get() = prefs.getFloat("pause_z_raise_mm", 10f).toDouble()
        set(v) { require(v in 0.0..100.0) { "pause_z_raise_mm must be 0..100" }; prefs.edit().putFloat("pause_z_raise_mm", v.toFloat()).apply() }
    var pauseRetractMm: Double
        get() = prefs.getFloat("pause_retract_mm", 5f).toDouble()
        set(v) { require(v in 0.0..15.0) { "pause_retract_mm must be 0..15" }; prefs.edit().putFloat("pause_retract_mm", v.toFloat()).apply() }
    var pauseExtraPurgeMm: Double
        get() = prefs.getFloat("pause_extra_purge_mm", 1.5f).toDouble()
        set(v) { require(v in 0.0..20.0) { "pause_extra_purge_mm must be 0..20" }; prefs.edit().putFloat("pause_extra_purge_mm", v.toFloat()).apply() }
    var pauseNozzleStandbyS: Int
        get() = prefs.getInt("pause_nozzle_standby_s", 300)
        set(v) = prefs.edit().putInt("pause_nozzle_standby_s", v).apply()

    fun pauseSettings() = com.javcabr.printerbridge.printer.PauseSettings(
        parkEnabled = pauseParkEnabled, parkX = pauseParkX, parkY = pauseParkY, zRaiseMm = pauseZRaiseMm,
        retractMm = pauseRetractMm, extraPurgeMm = pauseExtraPurgeMm, nozzleStandbyS = pauseNozzleStandbyS)

    fun pauseJson(): JSONObject = JSONObject().put("pause_park_enabled", pauseParkEnabled).put("pause_park_x", pauseParkX)
        .put("pause_park_y", pauseParkY).put("pause_z_raise_mm", pauseZRaiseMm).put("pause_retract_mm", pauseRetractMm)
        .put("pause_extra_purge_mm", pauseExtraPurgeMm).put("pause_nozzle_standby_s", pauseNozzleStandbyS)

    // HTTP / HTTPS listeners
    var httpEnabled: Boolean
        get() = prefs.getBoolean("http_enabled", true)
        set(v) = prefs.edit().putBoolean("http_enabled", v).apply()
    var httpBind: String
        get() = prefs.getString("http_bind", "0.0.0.0") ?: "0.0.0.0"
        set(v) { require(v == "0.0.0.0" || v == "127.0.0.1") { "http_bind must be 0.0.0.0 or 127.0.0.1" }; prefs.edit().putString("http_bind", v).apply() }
    var tlsEnabled: Boolean
        get() = prefs.getBoolean("tls_enabled", false)
        set(v) = prefs.edit().putBoolean("tls_enabled", v).apply()
    var httpsPort: Int
        get() = prefs.getInt("https_port", 8443)
        set(v) { require(v in 1..65535) { "https_port must be 1..65535" }; prefs.edit().putInt("https_port", v).apply() }

    // Source-address restriction (both listeners). Empty + restrict off = allow everything.
    var allowedCidrs: List<String>
        get() = (prefs.getString("allowed_cidrs", "") ?: "").split(',').map { it.trim() }.filter { it.isNotEmpty() }
        set(v) { com.javcabr.printerbridge.server.SourceFilter.validate(v); prefs.edit().putString("allowed_cidrs", v.joinToString(",")).apply() }
    var restrictToTailnet: Boolean
        get() = prefs.getBoolean("restrict_to_tailnet", false)
        set(v) = prefs.edit().putBoolean("restrict_to_tailnet", v).apply()

    /** The CIDRs actually enforced (loopback is always allowed on top); empty = allow all. */
    fun effectiveCidrs(restrict: Boolean = restrictToTailnet, extra: List<String> = allowedCidrs): List<String> =
        (if (restrict) listOf(com.javcabr.printerbridge.server.SourceFilter.TAILNET) else emptyList()) + extra

    fun accessJson(): JSONObject = JSONObject().put("restrict_to_tailnet", restrictToTailnet)
        .put("allowed_cidrs", org.json.JSONArray(allowedCidrs))
        .put("effective", org.json.JSONArray(effectiveCidrs().let { if (it.isEmpty()) listOf("any") else it + "loopback" }))

    /** Parses allowed_cidrs from a JSON array or a comma-separated string. */
    fun cidrsFrom(v: Any?): List<String> = when (v) {
        is org.json.JSONArray -> (0 until v.length()).map { v.getString(it).trim() }.filter { it.isNotEmpty() }
        is String -> v.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        else -> throw IllegalArgumentException("allowed_cidrs must be a list of CIDRs or a comma-separated string")
    }.also { com.javcabr.printerbridge.server.SourceFilter.validate(it) }

    // ACME (Let's Encrypt, DNS-01 via GoDaddy)
    var tlsDomain: String
        get() = prefs.getString("tls_domain", "") ?: ""
        set(v) { val d = v.trim().lowercase(); require(d.isEmpty() || Regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$").matches(d)) { "tls_domain is not a valid host name" }; prefs.edit().putString("tls_domain", d).apply() }
    var tlsDnsZone: String
        get() = prefs.getString("tls_dns_zone", "") ?: ""
        set(v) = prefs.edit().putString("tls_dns_zone", v.trim().lowercase()).apply()
    var acmeDirectory: String
        get() = prefs.getString("acme_directory", "staging") ?: "staging"
        set(v) { require(v == "staging" || v == "production") { "acme_directory must be staging or production" }; prefs.edit().putString("acme_directory", v).apply() }
    var acmeEmail: String
        get() = prefs.getString("acme_email", "") ?: ""
        set(v) { val e = v.trim(); require(e.isEmpty() || Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$").matches(e)) { "acme_email is not an e-mail address" }; prefs.edit().putString("acme_email", e).apply() }

    /** DNS zone (the GoDaddy domain) for tls_domain: tls_dns_zone, else its last two labels. */
    fun effectiveZone(): String = tlsDnsZone.ifEmpty { tlsDomain.split('.').takeLast(2).joinToString(".") }

    fun tlsJson(): JSONObject = JSONObject().put("tls_enabled", tlsEnabled).put("https_port", httpsPort)
        .put("http_enabled", httpEnabled).put("http_bind", httpBind).put("tls_domain", tlsDomain)
        .put("tls_dns_zone", tlsDnsZone).put("acme_directory", acmeDirectory).put("acme_email", acmeEmail)
        .put("godaddy_credentials_set", secrets.has(SecretStore.GODADDY))

    // telegram
    var telegramToken: String
        get() = prefs.getString("telegram_token", "") ?: ""
        set(v) = prefs.edit().putString("telegram_token", v.trim()).apply()
    var telegramChatId: String
        get() = prefs.getString("telegram_chat_id", "") ?: ""
        set(v) = prefs.edit().putString("telegram_chat_id", v.trim()).apply()
    var telegramBaseUrl: String
        get() = prefs.getString("telegram_base_url", DEFAULT_TELEGRAM_BASE) ?: DEFAULT_TELEGRAM_BASE
        set(v) = prefs.edit().putString("telegram_base_url", v.trim().trimEnd('/').ifEmpty { DEFAULT_TELEGRAM_BASE }).apply()
    var telegramEnabled: Boolean
        get() = prefs.getBoolean("telegram_enabled", true)
        set(v) = prefs.edit().putBoolean("telegram_enabled", v).apply()

    // fake simulator
    var fakeLineDelayMs: Long
        get() = prefs.getLong("fake_line_delay_ms", 15)
        set(v) = prefs.edit().putLong("fake_line_delay_ms", v).apply()
    var fakeTimeScale: Double
        get() = prefs.getFloat("fake_time_scale", 1f).toDouble()
        set(v) = prefs.edit().putFloat("fake_time_scale", v.toFloat()).apply()
    var fakeInjectResendEvery: Int
        get() = prefs.getInt("fake_inject_resend_every", 0)
        set(v) = prefs.edit().putInt("fake_inject_resend_every", v).apply()

    var nozzleMaxC: Double
        get() = prefs.getFloat("nozzle_max_c", 240f).toDouble()
        set(v) = prefs.edit().putFloat("nozzle_max_c", v.toFloat()).apply()
    var bedMaxC: Double
        get() = prefs.getFloat("bed_max_c", 120f).toDouble()
        set(v) = prefs.edit().putFloat("bed_max_c", v.toFloat()).apply()

    fun controllerSettings() = ControllerSettings(
        nozzleMaxC = nozzleMaxC, bedMaxC = bedMaxC, idleTempPoll = idleTempPoll, idleShutdownS = idleShutdownS, notifyOnCancel = notifyOnCancel, pause = pauseSettings())

    fun telegramJson(): JSONObject = JSONObject()
        .put("enabled", telegramEnabled).put("configured", telegramToken.isNotEmpty() && telegramChatId.isNotEmpty())
        .put("token", mask(telegramToken)).put("chat_id", telegramChatId).put("base_url", telegramBaseUrl)
        .put("notify_on_cancel", notifyOnCancel).put("notify_on_soak", notifyOnSoak).put("notify_disconnect", notifyDisconnect)

    /** Apply keys from a JSON object (REST body / config file). Returns the keys applied. */
    fun apply(o: JSONObject): List<String> {
        // Validate the listener combination BEFORE changing anything, so a rejected request is a no-op.
        val newHttp = if (o.has("http_enabled")) o.getBoolean("http_enabled") else httpEnabled
        val newTls = if (o.has("tls_enabled")) o.getBoolean("tls_enabled") else tlsEnabled
        require(newHttp || newTls) { "refusing to turn off both HTTP and HTTPS (the API would become unreachable); nothing was changed" }
        val newCidrs = if (o.has("allowed_cidrs")) cidrsFrom(o.get("allowed_cidrs")) else null   // validated up front too
        val applied = mutableListOf<String>()
        fun has(k: String) = o.has(k).also { if (it) applied.add(k) }
        if (newCidrs != null) { applied.add("allowed_cidrs"); allowedCidrs = newCidrs }
        if (has("restrict_to_tailnet")) restrictToTailnet = o.getBoolean("restrict_to_tailnet")
        if (has("backend")) backend = o.getString("backend")
        if (has("telegram_token")) telegramToken = o.getString("telegram_token")
        if (has("telegram_chat_id")) telegramChatId = o.get("telegram_chat_id").toString()
        if (has("telegram_base_url")) telegramBaseUrl = o.getString("telegram_base_url")
        if (has("telegram_enabled")) telegramEnabled = o.getBoolean("telegram_enabled")
        if (has("notify_on_cancel")) notifyOnCancel = o.getBoolean("notify_on_cancel")
        if (has("notify_on_soak")) notifyOnSoak = o.getBoolean("notify_on_soak")
        if (has("notify_disconnect")) notifyDisconnect = o.getString("notify_disconnect")
        if (has("disconnect_debounce_s")) disconnectDebounceS = o.getInt("disconnect_debounce_s")
        if (has("disconnect_idle_notice_s")) disconnectIdleNoticeS = o.getInt("disconnect_idle_notice_s")
        if (has("disconnect_followup_s")) disconnectFollowupS = o.getInt("disconnect_followup_s")
        if (has("phone_alerts")) phoneAlerts = o.getBoolean("phone_alerts")
        if (has("phone_alert_battery_pct")) phoneAlertBatteryPct = o.getInt("phone_alert_battery_pct")
        if (has("phone_alert_slow_ms")) phoneAlertSlowMs = o.getInt("phone_alert_slow_ms")
        if (has("idle_temp_poll")) idleTempPoll = o.getBoolean("idle_temp_poll")
        if (has("idle_shutdown_s")) idleShutdownS = o.getInt("idle_shutdown_s")
        if (has("nozzle_max_c")) nozzleMaxC = o.getDouble("nozzle_max_c").also { require(it in 100.0..500.0) { "nozzle_max_c must be 100..500" } }
        if (has("bed_max_c")) bedMaxC = o.getDouble("bed_max_c").also { require(it in 40.0..200.0) { "bed_max_c must be 40..200" } }
        if (has("real_safety_lock")) realSafetyLock = o.getBoolean("real_safety_lock")
        if (has("real_settle_ms")) realSettleMs = o.getLong("real_settle_ms")
        if (has("fake_line_delay_ms")) fakeLineDelayMs = o.getLong("fake_line_delay_ms")
        if (has("fake_time_scale")) fakeTimeScale = o.getDouble("fake_time_scale")
        if (has("fake_inject_resend_every")) fakeInjectResendEvery = o.getInt("fake_inject_resend_every")
        if (has("api_token")) apiToken = o.getString("api_token")
        if (has("http_port")) httpPort = o.getInt("http_port")
        if (has("auto_connect")) autoConnect = o.getBoolean("auto_connect")
        if (has("keep_awake")) keepAwake = o.getBoolean("keep_awake")
        if (has("pause_park_enabled")) pauseParkEnabled = o.getBoolean("pause_park_enabled")
        if (has("pause_park_x")) pauseParkX = o.getDouble("pause_park_x").coerceIn(0.0, 220.0)
        if (has("pause_park_y")) pauseParkY = o.getDouble("pause_park_y").coerceIn(0.0, 220.0)
        if (has("pause_z_raise_mm")) pauseZRaiseMm = o.getDouble("pause_z_raise_mm")
        if (has("pause_retract_mm")) pauseRetractMm = o.getDouble("pause_retract_mm")
        if (has("pause_extra_purge_mm")) pauseExtraPurgeMm = o.getDouble("pause_extra_purge_mm")
        if (has("pause_nozzle_standby_s")) pauseNozzleStandbyS = o.getInt("pause_nozzle_standby_s")
        if (has("tls_enabled")) tlsEnabled = o.getBoolean("tls_enabled")
        if (has("https_port")) httpsPort = o.getInt("https_port")
        if (has("http_enabled")) httpEnabled = o.getBoolean("http_enabled")
        if (has("http_bind")) httpBind = o.getString("http_bind")
        if (has("tls_domain")) tlsDomain = o.getString("tls_domain")
        if (has("tls_dns_zone")) tlsDnsZone = o.getString("tls_dns_zone")
        if (has("acme_directory")) acmeDirectory = o.getString("acme_directory")
        if (has("acme_email")) acmeEmail = o.getString("acme_email")
        if (o.has("godaddy_credentials")) {
            // Secret: stored encrypted, never echoed. Errors must not include the value.
            applied.add("godaddy_credentials")
            val v = o.opt("godaddy_credentials") as? String ?: throw IllegalArgumentException("godaddy_credentials must be a string")
            if (v.isEmpty()) secrets.remove(SecretStore.GODADDY)
            else {
                require(Regex("^[A-Za-z0-9_\\-]+:[A-Za-z0-9_\\-]+$").matches(v)) { "godaddy_credentials must have the form KEY:SECRET" }
                secrets.put(SecretStore.GODADDY, v)
            }
        }
        return applied
    }

    /**
     * One-shot local config: if <external files dir>/config.json exists
     * (adb push tools/telegram_config.local.json /sdcard/Android/data/<pkg>/files/config.json),
     * apply it and rename it to config.json.applied so secrets don't linger in a readable place.
     */
    fun importConfigFile(dir: File?) {
        val f = File(dir ?: return, "config.json")
        if (!f.isFile) return
        try {
            val keys = apply(JSONObject(f.readText()))
            Log.i("PrinterBridge", "applied config.json keys: $keys")
        } catch (e: Exception) { Log.e("PrinterBridge", "bad config.json: $e") }
        f.delete()
    }

    companion object {
        const val K_BACKEND = "backend"
        const val K_API_TOKEN = "api_token"
        const val DEFAULT_TELEGRAM_BASE = "https://api.telegram.org"
        val NOTIFY_DISCONNECT_MODES = listOf("active_only", "always", "off")
        val BACKENDS = listOf("fake", "real", "sim-usb", "sim-cdc", "sim-klipper", "sim-klipper-usb", "fake-klipper")

        fun mask(s: String) = if (s.isEmpty()) "" else if (s.length <= 8) "****" else s.take(4) + "..." + s.takeLast(4)

        fun randomToken(): String {
            val chars = "abcdefghjkmnpqrstuvwxyz23456789"
            val r = SecureRandom()
            return (1..20).map { chars[r.nextInt(chars.length)] }.joinToString("")
        }
    }
}
