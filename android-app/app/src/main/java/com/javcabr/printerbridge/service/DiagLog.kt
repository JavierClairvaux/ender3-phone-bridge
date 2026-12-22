package com.javcabr.printerbridge.service

import org.json.JSONArray
import org.json.JSONObject

/**
 * MCP batch 6: a small in-memory ring of what the app itself saw (HTTP errors and request times, USB and link failures, connect failures,
 * heartbeats, connection actions), read by `get_log` and `service_health`. Nothing here is persisted. Every line is redacted when it is
 * written AND when it is read ([redact]): the API token, the Telegram bot token, the GoDaddy credentials, the keystore password, PEM private
 * keys and token-looking URL/header parts never leave the app through it.
 */
object DiagLog {
    class Line(val at: Long, val level: String, val tag: String, val msg: String) {
        fun json(): JSONObject = JSONObject().put("at", at).put("level", level).put("tag", tag).put("msg", redact(msg)).put("source", "app")
    }
    class Request(val at: Long, val method: String, val path: String, val status: Int, val ms: Long)

    private const val MAX_LINES = 500
    private const val MAX_REQUESTS = 200
    private const val MAX_USB = 10
    private val lines = ArrayDeque<Line>()
    private val requests = ArrayDeque<Request>()
    private val usb = ArrayDeque<Line>()
    @Volatile var lastHeartbeat: Line? = null; private set

    fun record(level: String, tag: String, msg: String) {
        val l = Line(System.currentTimeMillis(), level, tag, redact(msg).take(1000))
        synchronized(lines) { lines.addLast(l); while (lines.size > MAX_LINES) lines.removeFirst() }
    }

    /** A lost printer link (USB unplugged, board reset, klippy disconnect): kept apart too, the last [MAX_USB] with timestamps. */
    fun usbError(kind: String, msg: String) {
        val l = Line(System.currentTimeMillis(), "E", "usb", redact("$kind: $msg").take(600))
        synchronized(usb) { usb.addLast(l); while (usb.size > MAX_USB) usb.removeFirst() }
        synchronized(lines) { lines.addLast(l); while (lines.size > MAX_LINES) lines.removeFirst() }
    }

    fun heartbeat(msg: String) { lastHeartbeat = Line(System.currentTimeMillis(), "I", "heartbeat", redact(msg).take(600)) }

    /** One HTTP request as the server saw it (path only, never the query string). Errors (>= 400) also go to the log lines. */
    fun request(method: String, path: String, status: Int, ms: Long) {
        val p = redact(path).take(120)
        synchronized(requests) { requests.addLast(Request(System.currentTimeMillis(), method, p, status, ms)); while (requests.size > MAX_REQUESTS) requests.removeFirst() }
        if (ms >= SLOW_REQUEST_MS) record("W", "http", "slow request: $method $p took $ms ms in the server (status $status)")
    }

    fun lines(): List<Line> = synchronized(lines) { lines.toList() }
    fun usbErrors(): List<Line> = synchronized(usb) { usb.toList() }
    fun requests(): List<Request> = synchronized(requests) { requests.toList() }

    fun usbJson(): JSONArray = JSONArray(usbErrors().reversed().map { JSONObject().put("at", it.at).put("message", redact(it.msg)) })

    /** A request that took this long inside the server is logged as slow (the known "about 20 s per call" symptom shows up here if it is the app's fault). */
    const val SLOW_REQUEST_MS = 5_000L

    // ------------------------------------------------------------------ redaction

    private val PEM = Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?(-----END [A-Z ]*PRIVATE KEY-----|$)")
    private val TELEGRAM_BOT = Regex("bot\\d{5,}:[A-Za-z0-9_-]{20,}")
    private val TELEGRAM_TOKEN = Regex("\\b\\d{6,}:[A-Za-z0-9_-]{30,}\\b")
    private val BEARER = Regex("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]+")
    private val QUERY_TOKEN = Regex("(?i)([?&](?:token|api_token|key)=)[^&\\s\"']+")
    private val SSO_KEY = Regex("(?i)(sso-key\\s+)\\S+")
    private val KEY_VALUE = Regex("(?i)(\"?(?:api_token|telegram_token|godaddy_credentials|x-api-token|password|secret)\"?\\s*[:=]\\s*\"?)[^\",\\s}&]+")

    /** The secrets the app holds right now (the service may not run in a unit test: then only the patterns apply). */
    private fun secrets(): List<String> {
        val st = PrinterService.instance?.settings ?: return emptyList()
        val out = ArrayList<String>()
        runCatching { st.apiToken }.getOrNull()?.let { out.add(it) }
        runCatching { st.telegramToken }.getOrNull()?.let { out.add(it) }
        runCatching { st.secrets.get(SecretStore.GODADDY) }.getOrNull()?.let { g -> out.add(g); out.addAll(g.split(':')) }
        runCatching { st.secrets.get(SecretStore.P12_PASSWORD) }.getOrNull()?.let { out.add(it) }
        return out.filter { it.length >= 6 }.sortedByDescending { it.length }
    }

    fun redact(t: String?): String {
        if (t.isNullOrEmpty()) return ""
        var s: String = t
        for (sec in secrets()) s = s.replace(sec, "<redacted>")
        s = PEM.replace(s, "<redacted private key>")
        s = TELEGRAM_BOT.replace(s, "bot<redacted>")
        s = TELEGRAM_TOKEN.replace(s, "<redacted>")
        s = BEARER.replace(s, "$1<redacted>")
        s = QUERY_TOKEN.replace(s, "$1<redacted>")
        s = SSO_KEY.replace(s, "$1<redacted>")
        s = KEY_VALUE.replace(s, "$1<redacted>")
        return s
    }
}
