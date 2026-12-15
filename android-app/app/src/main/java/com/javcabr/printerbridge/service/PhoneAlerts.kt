package com.javcabr.printerbridge.service

import android.util.Log
import com.javcabr.printerbridge.notify.LinkNotices
import com.javcabr.printerbridge.notify.TelegramNotifier
import com.javcabr.printerbridge.printer.PrinterController
import org.json.JSONObject

/**
 * Alerts about the phone itself, while the printer is busy (a print, a soak or other operation, or a heater that is on): the phone is the one
 * thing between the printer and a cut-off, so its battery, heat, Wi-Fi/VPN and the app's own response time matter then. Idle printer: nothing is sent.
 *
 * Each condition alerts once when it starts and re-arms when it clears (the same condition does not repeat within [REPEAT_MS]). A Wi-Fi or VPN drop can
 * stop the alert itself from getting out, so the "back after N s" message that follows is the one that is certain to arrive.
 * Settings: `phone_alerts` (off switch), `phone_alert_battery_pct`, `phone_alert_slow_ms`. Values come from [PhoneStatus]; a value the system does not give is
 * never treated as a problem.
 */
class PhoneAlerts(private val settings: AppSettings, private val telegram: TelegramNotifier, private val controller: PrinterController,
                  private val collect: () -> JSONObject, private val nowMs: () -> Long = System::currentTimeMillis) {
    private class Raised(val since: Long)
    private val raised = HashMap<String, Raised>()
    private val lastSent = HashMap<String, Long>()
    private var lastWifi: Boolean? = null
    private var lastVpn: Boolean? = null
    private var pendingWifiDrop: Long? = null
    private var pendingVpnDrop: Long? = null

    /** Called every few seconds from the service ticker. Never throws. */
    @Synchronized fun tick() {
        try { check() } catch (e: Exception) { Log.w(TAG, "phone alert check failed: $e") }
    }

    private fun check() {
        val st = collect()
        val net = st.optJSONObject("network")
        val wifi = net?.takeIf { it.has("wifi") }?.optBoolean("wifi")
        val vpn = net?.takeIf { it.has("vpn_up") }?.optBoolean("vpn_up")
        val now = nowMs()
        val busy = settings.phoneAlerts && controller.activity().isNotEmpty()
        val what = controller.activity().firstOrNull() ?: "nothing"

        // network drops: only an up -> down change counts, and only while busy
        if (busy && lastWifi == true && wifi == false && pendingWifiDrop == null) {
            pendingWifiDrop = now; raise("wifi", now, "Wi-Fi dropped while the printer was busy ($what). The app keeps its connection to the printer, but cannot be reached and this message may be delayed.")
        }
        if (busy && lastVpn == true && vpn == false && pendingVpnDrop == null) {
            pendingVpnDrop = now; raise("vpn", now, "The VPN went down while the printer was busy ($what). The phone is not reachable from your other devices until it is back.")
        }
        if (wifi == true) pendingWifiDrop?.let { telegram.notify("phone_wifi_back", "[Printer Bridge] Wi-Fi is back after ${LinkNotices.dur((now - it) / 1000)}."); pendingWifiDrop = null; raised.remove("wifi") }
        if (vpn == true) pendingVpnDrop?.let { telegram.notify("phone_vpn_back", "[Printer Bridge] The VPN is back after ${LinkNotices.dur((now - it) / 1000)}."); pendingVpnDrop = null; raised.remove("vpn") }
        if (wifi != null) lastWifi = wifi
        if (vpn != null) lastVpn = vpn

        if (!busy) { raised.keys.removeAll(setOf("battery", "thermal", "slow")); return }

        // battery below the threshold and not charging
        val bat = st.optJSONObject("battery")
        val level = bat?.takeIf { !it.isNull("level_percent") }?.optInt("level_percent")
        val charging = bat?.takeIf { !it.isNull("charging") }?.optBoolean("charging")
        val low = level != null && charging == false && level < settings.phoneAlertBatteryPct
        condition("battery", low, now, "Phone battery is at $level% and not charging (alert below ${settings.phoneAlertBatteryPct}%) while the printer is busy ($what). Plug the phone in: if it dies, only the board's own cut-off protects the heaters.")

        // thermal throttling: moderate or worse slows the app down
        val th = st.optJSONObject("thermal")?.takeIf { !it.isNull("status") }?.optString("status")
        condition("thermal", th in THROTTLED, now, "The phone is thermally throttled (status $th) while the printer is busy ($what): the app may respond slowly.")

        // the app's own response time: the temperature poll's round trip, smoothed
        val rtt = controller.pollRttMs
        condition("slow", rtt != null && rtt > settings.phoneAlertSlowMs, now, "The printer link is answering slowly (about ${rtt?.let { Math.round(it) }} ms per temperature poll, alert above ${settings.phoneAlertSlowMs} ms) while the printer is busy ($what).")
    }

    private fun condition(key: String, on: Boolean, now: Long, text: String) {
        if (on) raise(key, now, text) else raised.remove(key)
    }

    private fun raise(key: String, now: Long, text: String) {
        if (raised.containsKey(key) && key !in setOf("wifi", "vpn")) return
        raised[key] = Raised(now)
        if (now - (lastSent[key] ?: 0L) < REPEAT_MS && key !in setOf("wifi", "vpn")) return
        lastSent[key] = now
        telegram.notify("phone_$key", "[Printer Bridge] PHONE ALERT: $text")
    }

    companion object {
        const val TAG = "PrinterBridge.alerts"
        const val REPEAT_MS = 10 * 60_000L
        val THROTTLED = setOf("moderate", "severe", "critical", "emergency", "shutdown")
    }
}
