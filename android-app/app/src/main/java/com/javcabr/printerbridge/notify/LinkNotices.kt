package com.javcabr.printerbridge.notify

import android.util.Log
import com.javcabr.printerbridge.printer.LinkLoss
import com.javcabr.printerbridge.service.AppSettings
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * What to tell the person when the link to the printer drops, depending on what the printer was doing (setting `notify_disconnect`):
 *
 *  - **Something was running** (a print, a `hold_temperature` soak, a `wait_for`, an async G-code command, or a heater target above 0): a message at once
 *    with what was running, the last temperatures and targets, how long ago the last data came, and what the firmware does with the heaters now;
 *    then "still disconnected after N min" every `disconnect_followup_s`, and "reconnected after X s" when it comes back.
 *  - **Idle**: no message. It goes to the app log and the notification list only (result `silent: ...`). A disconnect that comes back within
 *    `disconnect_debounce_s` is not even logged as an outage. If it stays down longer than `disconnect_idle_notice_s`, one single message goes out.
 *  - `always`: also tells about an idle disconnect (after the debounce); `off`: never messages.
 *
 * A planned klippy restart (RESTART, FIRMWARE_RESTART, SAVE_CONFIG that the app sent itself) never gets here: the controller handles it with its own
 * `klipper_restart` notice. Faults the printer reports itself (halted, thermal runaway, a Klipper shutdown) are not link losses and always notify.
 */
class LinkNotices(private val settings: AppSettings, private val telegram: TelegramNotifier, private val nowMs: () -> Long = System::currentTimeMillis) {
    private val exec = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "link-notices").apply { isDaemon = true } }

    private class Episode(val loss: LinkLoss, val active: Boolean, val mode: String) {
        var notified = false
        var followups = 0
        val timers = ArrayList<ScheduledFuture<*>>()
    }
    private var ep: Episode? = null

    @Synchronized fun onLost(loss: LinkLoss) {
        if (ep != null) { Log.i(TAG, "another link loss while one is open: ${loss.message}"); return }
        val mode = settings.notifyDisconnect
        val e = Episode(loss, loss.active.isNotEmpty(), mode)
        ep = e
        if (mode == "off") { telegram.logOnly("link_lost", plainLoss(loss), "notify_disconnect is off"); return }
        if (e.active) {
            send(e, "link_lost", activeText(loss))
            e.timers += exec.scheduleWithFixedDelay({ followUp(e) }, settings.disconnectFollowupS.toLong(), settings.disconnectFollowupS.toLong(), TimeUnit.SECONDS)
        } else {
            telegram.logOnly("link_lost_idle", plainLoss(loss), "printer was idle, no message unless it stays down")
            val debounce = settings.disconnectDebounceS.toLong()
            if (mode == "always") e.timers += exec.schedule({ idleAlways(e) }, debounce, TimeUnit.SECONDS)
            e.timers += exec.schedule({ idleLong(e) }, maxOf(settings.disconnectIdleNoticeS.toLong(), debounce), TimeUnit.SECONDS)
        }
    }

    @Synchronized fun onRestored() {
        val e = ep ?: return
        ep = null
        e.timers.forEach { it.cancel(false) }
        val secs = (nowMs() - e.loss.at) / 1000
        if (e.notified) telegram.notify("link_restored", "[Printer Bridge] Printer reconnected after ${dur(secs)}.")
        else telegram.logOnly("link_restored", "Printer reconnected after ${dur(secs)} (it was idle: no message sent).", "idle outage, short")
    }

    private fun send(e: Episode, kind: String, text: String) { e.notified = true; telegram.notify(kind, text) }

    @Synchronized private fun followUp(e: Episode) {
        if (ep !== e) return
        e.followups++
        val secs = (nowMs() - e.loss.at) / 1000
        send(e, "link_followup", "[Printer Bridge] Printer still disconnected after ${dur(secs)} (it was: ${e.loss.active.firstOrNull() ?: "idle"}). ${cutoffText(e.loss, secs)}")
    }

    @Synchronized private fun idleAlways(e: Episode) {
        if (ep !== e) return
        send(e, "link_lost", "[Printer Bridge] Printer disconnected (it was idle, heaters off): ${e.loss.message}.")
    }

    @Synchronized private fun idleLong(e: Episode) {
        if (ep !== e || e.notified) return
        val secs = (nowMs() - e.loss.at) / 1000
        send(e, "link_idle_long", "[Printer Bridge] The printer has been disconnected for ${dur(secs)} (it was idle when the link dropped: ${e.loss.message}). This is the only notice for this outage.")
    }

    private fun plainLoss(l: LinkLoss) = "Printer link lost (${l.kind}): ${l.message}. Idle: ${l.active.ifEmpty { listOf("nothing running") }.joinToString("; ")}."

    private fun activeText(l: LinkLoss): String {
        fun t(v: Double?) = v?.let { "%.1f".format(it) } ?: "?"
        fun tg(v: Double?) = v?.let { "%.0f".format(it) } ?: "?"
        val ago = l.lastDataAgoS?.let { "${dur(it)} ago" } ?: "no temperature data yet"
        return "[Printer Bridge] PRINTER LINK LOST while busy.\n" +
            "Running: ${l.active.joinToString("; ")}.\n" +
            "Last data $ago: nozzle ${t(l.hotend)} C (target ${tg(l.hotendTarget)}), bed ${t(l.bed)} C (target ${tg(l.bedTarget)}).\n" +
            "${cutoffText(l, 0)}\n" +
            "Why: ${l.message}. I will report when it reconnects, and every ${dur(settings.disconnectFollowupS.toLong())} while it stays down."
    }

    companion object {
        const val TAG = "PrinterBridge.link"

        fun dur(s: Long): String = if (s < 120) "$s s" else if (s < 7200) "${s / 60} min" else "${s / 3600} h ${s % 3600 / 60} min"

        /** The firmware's heater cut-off in words, from [LinkLoss.cutoff] ([com.javcabr.printerbridge.printer.MachineBackend.hostLossCutoff]); [elapsed] seconds have passed since the loss. */
        fun cutoffText(l: LinkLoss, elapsed: Long): String {
            val c: JSONObject = l.cutoff
            return when (c.optString("mechanism")) {
                "M85" -> {
                    val left = c.optLong("remaining_s") - elapsed
                    if (left > 0) "Heater cut-off: Marlin's M85 inactivity timer is armed (${c.optLong("timeout_s")} s): about $left s until the board stops and the heaters go off if it hears nothing."
                    else "Heater cut-off: Marlin's M85 inactivity timer (${c.optLong("timeout_s")} s) should have run out by now: the board has probably stopped and the heaters are off. Check the printer."
                }
                "mcu_heater_max_duration" -> {
                    val sec = c.opt("max_duration_s")?.let { (it as? Number)?.toDouble() }
                    val idle = c.optJSONObject("idle_timeout")?.optString("state")?.let { st -> if (st == "Ready") " klippy's [idle_timeout] would also switch them off after ${c.getJSONObject("idle_timeout").optLong("timeout_s")} s without movement." else "" } ?: ""
                    "Heater cut-off: Klipper has no countdown. The board switches the heaters off within about ${sec?.let { "%.0f".format(it) } ?: "a few"} s of losing klippy, so they should be off already.$idle"
                }
                else -> "Heater cut-off: ${c.optString("note", "unknown")}."
            }
        }
    }
}
