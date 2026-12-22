package com.javcabr.printerbridge.server.mcp

import com.javcabr.printerbridge.notify.LinkNotices
import com.javcabr.printerbridge.printer.Operation
import com.javcabr.printerbridge.printer.OperationBusyException
import com.javcabr.printerbridge.printer.PrinterController
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Batch 2: operations that outlive a request, and timers. Same tools and result shapes on Marlin and on Klipper.
 *
 *  - `get_operation` / `cancel_operation` work on any operation: an async G-code command (see `send_gcode`), a heat hold, a wait, a timer.
 *  - `hold_temperature` is a host-side loop (poll the temperatures, re-send a target that dropped, Telegram when done or in trouble). It sends only through
 *    [HeatMotionTools] / [FoundationTools.sendOne], so the batch 1 heater limits, the Klipper hotend-fan refusal, the job guard and the safety lock apply to every send.
 *  - `wait_for` and `schedule_notification` are watchers: they only read, never own the printer and never block another tool.
 *
 * One exclusive operation at a time: an async firmware command. The controller refuses every other caller with a message that names it. A heat hold is a watcher
 * like the rest: it never blocks a tool; a heater command from another caller ends it for that heater ([PrinterController.hotendCmdSeq]).
 */
object AsyncTools : ToolGroup {
    private const val MAX_HOLD_MIN = 24 * 60.0
    private const val MAX_TIMER_MIN = 7 * 24 * 60.0
    private const val BAND_C = 2.0          // "at temperature": within this of the target
    private const val STAY_C = 5.0          // once there, it takes a drop this large to count as heating again

    override fun tools(ctx: ToolContext): List<McpTool> = listOf(
        McpTool("get_operation",
            "State of a long operation: `running`, `done`, `failed` or `cancelled`, with progress, the partial output of a G-code command, the result when it ended and the reason when it failed. " +
                "Without `job_id` it shows the running one (else the latest). `get_status` also shows the running operation under `operation` (and waits/timers under `watches`). " +
                "Operations: an async `send_gcode` (a command that outlived the call), `hold_temperature`, `wait_for`, `schedule_notification`. They end as failed with a clear reason when the link drops, the printer halts or klippy restarts.",
            Schema.obj("job_id" to Schema.str("The operation's job_id (from the tool that started it)"))) { a -> guarded { getOperation(ctx, a) } },
        McpTool("cancel_operation",
            "Stop an operation and make the printer safe. `hold_temperature`: heaters off (M104 S0, M140 S0), then cancelled. `wait_for` / `schedule_notification`: stopped, nothing touched. " +
                "A firmware command (BED_MESH_CALIBRATE, PID_CALIBRATE, G28, G29, M303, M109 ...) CANNOT be interrupted from the host: it is marked cancel-requested, ends by itself, then becomes `cancelled` and any heater that is on is switched off; " +
                "the answer says so. The emergency stop is send_gcode M112 (confirm: true on Klipper) and needs a restart afterwards.",
            Schema.obj("job_id" to Schema.str("The operation's job_id"), required = listOf("job_id"))) { a -> guarded { cancelOperation(ctx, a) } },
        McpTool("hold_temperature",
            "Heat and hold: sets the targets through the same checks as set_temperature (limits, Klipper hotend-fan refusal, job guard, safety lock), then a background loop polls the temperatures (default every 30 s), " +
                "re-sends a target that dropped (M104/M140), and counts `minutes` only while the heaters are at temperature. Returns at once with a job_id: poll get_operation or wait for the Telegram message. " +
                "Telegram: a message when the soak is done (\"Soak done: 15 min at bed 60 / nozzle 140 C, nozzle 140.0, bed 60.1, 0 target re-sends. Heaters are still on.\") and on trouble (a target had to be re-sent, the heater did not reach its target within `heat_timeout_min` (default 10), the printer halted, the link was lost), " +
                "unless `notify: false` or the app setting `notify_on_soak` is off. The heaters stay on after the soak until you say otherwise (cooldown or set_temperature 0); cancel_operation switches them off. " +
                "The hold does not block anything: moves, fans, probing and the rest keep working while it runs. A heater command from anyone else (set_temperature, cooldown, M104/M140/M109/M190, SET_HEATER_TEMPERATURE) ends the hold for that heater (state cancelled, reason says which command; the heaters stay as that command left them, a Telegram message says so), so you can turn a target up and down freely; only a target that vanishes by itself is re-sent. A print job starting also ends it. On Klipper [idle_timeout] (default 600 s, TURN_OFF_HEATERS then M84, which also un-homes the printer) would cut a long soak without movement, so the hold sends a silent keep-alive (the same M104/M140 targets, which klippy counts as activity) every idle_timeout / 4, read live; the result counts them as `keepalives` (separately from `resends`, which are real drops).",
            Schema.obj("hotend" to Schema.num("Nozzle target in C"), "bed" to Schema.num("Bed target in C"),
                "minutes" to Schema.num("Hold time at temperature in minutes (0 = until reached; at most 1440)"),
                "notify" to Schema.bool("Telegram message when done and on trouble (default true)"),
                "heat_timeout_min" to Schema.num("Give up when a heater is not at its target after this long (default 10)"),
                "poll_s" to Schema.num("Seconds between temperature polls (default 30, 1 to 300)"),
                required = listOf("minutes"))) { a -> guarded { holdTemperature(ctx, a) } },
        McpTool("wait_for",
            "Wait for one condition: `temp_below` or `temp_above` (C) with `which` (hotend or bed), or `job_state` (printing, paused, done, cancelled, error, idle = no job, finished = done/cancelled/error), or `seconds`. " +
                "The call waits up to `wait_s` (default 60, at most 90) and returns the result when the condition holds, else a running operation to poll with get_operation; it gives up after `timeout` seconds (default 3600) as `failed`. " +
                "Sends a Telegram message when the condition is met or it times out unless `notify: false`. A temperature wait fails when the link drops or the printer halts. It only reads: it never blocks another tool.",
            Schema.obj("temp_below" to Schema.num("Wait until the temperature is below this (C)"), "temp_above" to Schema.num("Wait until the temperature is above this (C)"),
                "which" to Schema.str("hotend or bed (for temp_below / temp_above)"), "job_state" to Schema.str("printing, paused, done, cancelled, error, idle, finished"),
                "seconds" to Schema.num("A plain timer: wait this many seconds"), "timeout" to Schema.num("Give up after this many seconds (default 3600)"),
                "wait_s" to Schema.num("How long this call waits before returning a running operation (default 60, at most 90)"),
                "notify" to Schema.bool("Telegram message when met or timed out (default true)"), "poll_s" to Schema.num("Seconds between checks (default 5)"))) { a -> guarded { waitFor(ctx, a) } },
        McpTool("notify",
            "Send a Telegram message now (the app's existing Telegram setup). Fails with the reason when Telegram is disabled or not configured.",
            Schema.obj("message" to Schema.str("Text to send"), required = listOf("message"))) { a -> guarded { notifyNow(ctx, a) } },
        McpTool("schedule_notification",
            "Send a Telegram message after `minutes` (fractions allowed, at most 10080). It runs as a timer operation (job_id): get_operation shows the time left and cancel_operation stops it. " +
                "Timers live in the app: they are lost if the app restarts. Never blocks another tool.",
            Schema.obj("message" to Schema.str("Text to send"), "minutes" to Schema.num("Delay in minutes"), required = listOf("message", "minutes"))) { a -> guarded { scheduleNotification(ctx, a) } },
    )

    private class Fail(val result: JSONObject) : Exception(result.optString("error"), null, false, false)
    private fun fail(msg: String) = Fail(McpResults.failed(msg))
    private fun guarded(f: () -> JSONObject): JSONObject = try { f() } catch (e: Fail) { e.result } catch (e: OperationBusyException) {
        McpResults.failed(e.message ?: "an operation is running").put("refused", true).put("operation", e.operation)
    } catch (e: Exception) { McpResults.failed(e.message ?: e.javaClass.simpleName) }

    private fun num(a: JSONObject, key: String): Double? {
        if (!a.has(key) || a.isNull(key)) return null
        val v = try { a.getDouble(key) } catch (e: Exception) { throw fail("`$key` must be a number") }
        if (v.isNaN() || v.isInfinite()) throw fail("`$key` must be a finite number")
        return v
    }
    private fun f1(v: Double?) = v?.let { String.format(Locale.US, "%.1f", it) } ?: "?"
    private fun f0(v: Double?) = v?.let { String.format(Locale.US, "%.0f", it) } ?: "?"
    private fun fmtMin(m: Double) = if (m == Math.rint(m)) "${m.toLong()} min" else String.format(Locale.US, "%.1f min", m)
    private fun fmtTarget(v: Double) = if (v == Math.rint(v)) v.toLong().toString() else String.format(Locale.US, "%.1f", v)

    // ------------------------------------------------------------------ get / cancel

    private fun getOperation(ctx: ToolContext, a: JSONObject): JSONObject {
        val reg = ctx.ctl().operations
        val id = a.optString("job_id").ifBlank { null }
        val op = if (id != null) reg.get(id) ?: throw fail("no operation with job_id $id (the app keeps the last ${com.javcabr.printerbridge.printer.OperationRegistry.MAX_KEPT}; it may be older, or the app restarted)")
            else reg.activeExclusive() ?: reg.watches().firstOrNull() ?: reg.latest() ?: throw fail("no operation has run since the app started")
        return McpResults.ok(JSONObject().put("operation", op.json()).put("active", JSONArray(reg.running().map { it.id }))
            .put("recent", JSONArray(reg.recent(5).map { JSONObject().put("job_id", it.id).put("kind", it.kind).put("state", it.state).put("title", it.title) })))
    }

    private fun cancelOperation(ctx: ToolContext, a: JSONObject): JSONObject {
        val ctl = ctx.ctl()
        val id = a.optString("job_id").ifBlank { throw fail("give `job_id`") }
        val op = ctl.operations.get(id) ?: throw fail("no operation with job_id $id")
        if (op.state != "running") return McpResults.ok(JSONObject().put("operation", op.json()).put("already_ended", true), listOf("it had already ended as ${op.state}: nothing to cancel"))
        op.cancel()
        val warnings = ArrayList<String>()
        if (op.kind == "gcode") {
            op.cancelNote = "a firmware command cannot be interrupted: it runs to its end, then this operation becomes cancelled and the heaters are switched off"
            warnings.add(op.cancelNote!!)
            // after it returns: make the printer safe (the operation no longer owns it by then)
            Thread({
                op.finished.await()
                if (((ctl.hotendTarget ?: 0.0) > 0) || ((ctl.bedTarget ?: 0.0) > 0)) { FoundationTools.sendOne(ctx, "M104 S0"); FoundationTools.sendOne(ctx, "M140 S0") }
            }, "cancel-safe").apply { isDaemon = true; start() }
            return McpResults.ok(JSONObject().put("operation", op.json()).put("cancel", "requested"), warnings)
        }
        // host-side loops end promptly (a hold switches the heaters off first)
        op.finished.await(20, java.util.concurrent.TimeUnit.SECONDS)
        if (op.state == "running") warnings.add("still stopping after 20 s: poll get_operation")
        return McpResults.ok(JSONObject().put("operation", op.json()).put("cancel", if (op.state == "running") "requested" else "stopped"), warnings)
    }

    // ------------------------------------------------------------------ notify

    private fun notifyNow(ctx: ToolContext, a: JSONObject): JSONObject {
        val msg = a.optString("message").trim().ifEmpty { throw fail("give a non-empty `message`") }
        if (msg.length > 3500) throw fail("message is too long (at most 3500 characters)")
        val r = ctx.notify("custom", "[Printer Bridge] $msg")
        if (r != "pending") throw fail("not sent: $r")
        return McpResults.ok(JSONObject().put("queued", true).put("delivery", r))
    }

    private fun scheduleNotification(ctx: ToolContext, a: JSONObject): JSONObject {
        val msg = a.optString("message").trim().ifEmpty { throw fail("give a non-empty `message`") }
        val minutes = num(a, "minutes") ?: throw fail("give `minutes`")
        if (minutes < 0 || minutes > MAX_TIMER_MIN) throw fail("`minutes` must be between 0 and ${MAX_TIMER_MIN.toLong()}")
        val ctl = ctx.ctl()
        val op = ctl.operations.begin("timer", "notification in ${fmtMin(minutes)}: ${msg.take(40)}", exclusive = false)
        val due = System.currentTimeMillis() + (minutes * 60_000).toLong()
        op.token.progress = JSONObject().put("due_at", due).put("message", msg)
        Thread({
            while (System.currentTimeMillis() < due) {
                op.token.progress = JSONObject().put("due_at", due).put("message", msg).put("remaining_s", maxOf(0L, (due - System.currentTimeMillis()) / 1000))
                if (op.sleep(minOf(1000L, maxOf(1L, due - System.currentTimeMillis())))) break
            }
            if (op.cancelRequested && op.state == "running") ctl.operations.finish(op, "cancelled", null, null, "cancelled by request")
            else if (op.state == "running") {
                val r = ctx.notify("timer", "[Printer Bridge] $msg")
                if (r == "pending") ctl.operations.finish(op, "done", JSONObject().put("sent", true).put("delivery", r))
                else ctl.operations.finish(op, "failed", JSONObject().put("sent", false), "notification not sent: $r", r)
            }
        }, "timer-${op.id}").apply { isDaemon = true; start() }
        return McpResults.ok(JSONObject().put("operation", op.json()))
    }

    // ------------------------------------------------------------------ hold_temperature

    private fun holdTemperature(ctx: ToolContext, a: JSONObject): JSONObject {
        val hot = num(a, "hotend"); val bed = num(a, "bed")
        val minutes = num(a, "minutes") ?: throw fail("give `minutes` (0 = hold until the targets are reached)")
        if (hot == null && bed == null) throw fail("give `hotend` and/or `bed`")
        if ((hot ?: 1.0) <= 0 || (bed ?: 1.0) <= 0) throw fail("a hold target must be above 0 (use cooldown to switch heaters off)")
        if (minutes < 0 || minutes > MAX_HOLD_MIN) throw fail("`minutes` must be between 0 and ${MAX_HOLD_MIN.toLong()}")
        val pollS = (num(a, "poll_s") ?: 30.0).also { if (it < 1.0 || it > 300.0) throw fail("`poll_s` must be between 1 and 300") }
        val heatTimeoutS = (num(a, "heat_timeout_min") ?: 10.0).also { if (it <= 0 || it > 240) throw fail("`heat_timeout_min` must be between 0 and 240") } * 60.0
        val notify = if (a.has("notify") && !a.isNull("notify")) a.optBoolean("notify", true) else true
        val doNotify = notify && ctx.setting("notify_on_soak") != false
        val ctl = ctx.ctl()

        ctl.operationRefusal("hold_temperature")?.let { throw it }
        val title = "hold_temperature " + listOfNotNull(hot?.let { "nozzle ${fmtTarget(it)}" }, bed?.let { "bed ${fmtTarget(it)}" }).joinToString(" / ") + " for ${fmtMin(minutes)}"
        // a watcher, not an owner: other tools keep working during a hold (a move, a fan, a probe). A heater command from anyone else ends the hold for that heater.
        val op = ctl.operations.begin("hold_temperature", title, exclusive = false)
        // heat through the batch 1 tool: limits, hotend-fan refusal, job guard, safety lock; nothing is sent when it refuses
        val applied = ctl.operations.runAs(op.token) {
            HeatMotionTools.applyTargets(ctx, JSONObject().also { o -> hot?.let { o.put("hotend", it) }; bed?.let { o.put("bed", it) } })
        }
        if (!applied.optBoolean("ok")) { ctl.operations.discard(op); return applied }
        val seenHot = ctl.hotendCmdSeq; val seenBed = ctl.bedCmdSeq

        val warnings = ArrayList<String>(); applied.optJSONArray("warnings")?.let { w -> for (i in 0 until w.length()) warnings.add(w.getString(i)) }
        val cutoff = ctl.heaterCutoffJson()
        cutoff.optJSONObject("idle_timeout")?.takeIf { it.optString("state") == "Ready" || it.optString("state") == "Printing" }?.let {
            warnings.add("klippy's [idle_timeout] (${f0(it.optDouble("timeout_s"))} s, default gcode TURN_OFF_HEATERS then M84) would switch the heaters off and disable the motors (so the printer is un-homed) during a long hold without movement: ${it.optString("note")}. " +
                "The hold prevents it: every idle_timeout / 4 (${f0(it.optDouble("timeout_s") / 4)} s now) it silently re-sends the same M104/M140 targets, which klippy counts as activity (`keepalives` in the result). A heater command or movement from anyone else also restarts the idle countdown.")
        }
        op.token.progress = JSONObject().put("phase", "heating").put("hotend_target", hot ?: JSONObject.NULL).put("bed_target", bed ?: JSONObject.NULL).put("minutes", minutes)
        Thread({
            ctl.operations.runAs(op.token) {
                try { holdLoop(ctx, op, hot, bed, minutes, doNotify, (pollS * 1000).toLong(), heatTimeoutS, seenHot, seenBed) }
                catch (t: Throwable) { ctl.operations.finish(op, "failed", null, "hold loop crashed: ${t.javaClass.simpleName}: ${t.message}", "internal error") }
            }
        }, "hold-${op.id}").apply { isDaemon = true; start() }
        return McpResults.ok(JSONObject().put("operation", op.json()).put("applied", applied.optJSONObject("data")?.opt("applied") ?: JSONArray())
            .put("limits", applied.optJSONObject("data")?.opt("limits") ?: JSONObject.NULL).put("heater_cutoff_if_host_lost", cutoff)
            .put("notify", doNotify).put("note", "returns at once; get_operation job_id=${op.id} shows the phase, the temperatures and the minutes held. Other tools keep working during the hold; a heater command from anyone else (set_temperature, cooldown, M104/M140 ...) ends the hold for that heater, and a target that vanishes by itself is re-sent"), warnings)
    }

    private fun holdLoop(ctx: ToolContext, op: Operation, hot: Double?, bed: Double?, minutes: Double, notify: Boolean, pollMs: Long, heatTimeoutS: Double, seenHot0: Long, seenBed0: Long) {
        val ctl = ctx.ctl()
        val reg = ctl.operations
        var seenHot = seenHot0; var seenBed = seenBed0
        val startMs = System.currentTimeMillis()
        val soakS = minutes * 60.0
        var inBandS = 0.0; var heatingS = 0.0
        var resends = 0; var reheats = 0; var problems = 0
        var keepalives = 0
        var nextKeepAlive = Long.MAX_VALUE        // Klipper only: armed from the live [idle_timeout] below
        var soaking = false
        var last = System.currentTimeMillis()
        var stale = 0
        val what = listOfNotNull(bed?.let { "bed ${fmtTarget(it)}" }, hot?.let { "nozzle ${fmtTarget(it)}" }).joinToString(" / ")

        fun elapsed() = (System.currentTimeMillis() - startMs) / 1000
        fun temps() = "nozzle ${f1(ctl.hotend)}, bed ${f1(ctl.bed)}"
        fun trouble(text: String, heatersLine: String = "Heaters are still on.") {
            if (notify && problems++ < 3) ctx.notify("soak_trouble", "[Printer Bridge] Soak trouble: $text. Elapsed ${LinkNotices.dur(elapsed())}; ${temps()} (targets ${what.ifEmpty { "none" }} C). $heatersLine")
        }
        fun end(state: String, error: String?, text: String?, extra: JSONObject = JSONObject(), reason: String? = error) {
            val result = JSONObject().put("held_s", Math.round(inBandS)).put("elapsed_s", elapsed()).put("resends", resends).put("keepalives", keepalives).put("reheats", reheats)
                .put("hotend", ctl.hotend ?: JSONObject.NULL).put("bed", ctl.bed ?: JSONObject.NULL).put("hotend_target", ctl.hotendTarget ?: JSONObject.NULL).put("bed_target", ctl.bedTarget ?: JSONObject.NULL)
                .put("heaters_left_on", state == "done")
            for (k in extra.keys()) result.put(k, extra.get(k))
            reg.finish(op, state, result, error, reason)
        }

        while (true) {
            if (op.state != "running") break
            // --- health
            if (ctl.halted || ctl.connection()?.isOpen != true) {
                val why = if (ctl.halted) "the printer halted" else "the app lost the printer"
                trouble(why, if (ctl.halted) "The firmware has stopped the heaters: check the printer." else "See the link-lost message for what the board does with the heaters.")
                end("failed", "$why (${ctl.connectionJson().optString("error", ctl.connState)})", null); return
            }
            if (ctl.profile?.isKlipper == true) {
                ctl.refreshKlipperProfile()
                if (ctl.profile?.klipperState != "ready") { val m = "klippy is ${ctl.profile?.klipperState}"; trouble(m, "klippy's shutdown switches the heaters off: check the printer."); end("failed", m, null); return }
            }
            // --- someone else took over: a heater command from another caller, or a print job. Stop holding, never fight it.
            val takenOver = ArrayList<String>()
            if (hot != null && ctl.hotendCmdSeq != seenHot) takenOver.add("nozzle")
            if (bed != null && ctl.bedCmdSeq != seenBed) takenOver.add("bed")
            if (ctl.jobActive) takenOver.add("a print job started")
            if (takenOver.isNotEmpty()) {
                val m = if (ctl.jobActive) "a print job started" else "the ${takenOver.joinToString(" and ")} target was changed by another command (${ctl.lastHeaterCmd ?: "heater command"})"
                if (notify) ctx.notify("soak_superseded", "[Printer Bridge] Soak ended early: $m. Held ${LinkNotices.dur(Math.round(inBandS))} of ${fmtMin(minutes)}; the heaters are as that command left them (${temps()}).")
                end("cancelled", null, null, JSONObject().put("superseded", true).put("heaters_left_as_set_by_others", true), m); return
            }
            // --- a firmware command (BED_MESH_CALIBRATE, G28 ...) is running: the board answers nothing else until it ends, so there is nothing to poll or re-send.
            // The hold stays alive, does not count this time as soak time, and carries on afterwards. It still stops if the link drops or the printer halts (checked above).
            if (reg.linkBlocked()) {
                last = System.currentTimeMillis(); stale = 0
                op.token.progress = JSONObject(op.token.progress.toString()).put("phase", "waiting for a firmware command")
                if (op.sleep(minOf(pollMs, 5000L))) break
                continue
            }
            // --- temperatures
            ctl.checkTemps()
            if (System.currentTimeMillis() - ctl.tempsAt > maxOf(20_000L, pollMs * 4)) {
                if (++stale >= 2) { val m = "no temperature report for ${(System.currentTimeMillis() - ctl.tempsAt) / 1000} s"; trouble(m); end("failed", m, null); return }
            } else stale = 0
            // --- a target that dropped (set to 0 by hand, a firmware reset, klippy's idle timeout): put it back
            val dropped = ArrayList<String>()
            val resend = JSONObject()
            if (hot != null && (ctl.hotendTarget ?: 0.0) < hot - 0.5) { dropped.add("nozzle target is ${f0(ctl.hotendTarget)} instead of ${fmtTarget(hot)}"); resend.put("hotend", hot) }
            if (bed != null && (ctl.bedTarget ?: 0.0) < bed - 0.5) { dropped.add("bed target is ${f0(ctl.bedTarget)} instead of ${fmtTarget(bed)}"); resend.put("bed", bed) }
            if (dropped.isNotEmpty()) {
                val idleCut = ctl.profile?.isKlipper == true && ctl.heaterCutoffJson().optJSONObject("idle_timeout")?.optString("state") == "Idle"
                val r = HeatMotionTools.applyTargets(ctx, resend)
                if (!r.optBoolean("ok")) { val m = "a dropped target could not be re-sent: ${r.optString("error", r.optString("reason"))}"; trouble(m); end("failed", m, null); return }
                seenHot = ctl.hotendCmdSeq; seenBed = ctl.bedCmdSeq   // our own re-send is not someone else's change
                resends++
                trouble("target re-sent (${dropped.joinToString(", ")})" + if (idleCut) "; klippy's idle timeout probably switched the heaters off" else "")
            }
            // --- Klipper keep-alive: klippy counts a heater command as activity, so re-sending the same targets every idle_timeout / 4 keeps [idle_timeout]
            // (TURN_OFF_HEATERS + M84, which also un-homes the printer) from ever firing during a soak. Silent: no message, not a re-send, and only through the
            // normal sender (limits, fan refusal, guards). Not while a firmware command blocks the link (handled above: nothing is sent then).
            val kaMs = keepaliveMs(ctl)
            if (kaMs == null) nextKeepAlive = Long.MAX_VALUE
            else {
                val nowKa = System.currentTimeMillis()
                if (dropped.isNotEmpty()) nextKeepAlive = nowKa + kaMs        // the re-send above already counted as activity
                else if (nextKeepAlive == Long.MAX_VALUE || nextKeepAlive > nowKa + kaMs) nextKeepAlive = nowKa + kaMs   // first tick, or the timeout was shortened
                else if (nowKa >= nextKeepAlive) {
                    val ka = JSONObject(); hot?.let { ka.put("hotend", it) }; bed?.let { ka.put("bed", it) }
                    val r = HeatMotionTools.applyTargets(ctx, ka)
                    if (!r.optBoolean("ok")) { val m = "a keep-alive could not be sent: ${r.optString("error", r.optString("reason"))}"; trouble(m); end("failed", m, null); return }
                    seenHot = ctl.hotendCmdSeq; seenBed = ctl.bedCmdSeq
                    keepalives++
                    nextKeepAlive = System.currentTimeMillis() + kaMs
                }
            }
            // --- at temperature?
            val tol = if (soaking) STAY_C else BAND_C
            val inBand = (hot == null || (ctl.hotend ?: -99.0) >= hot - tol) && (bed == null || (ctl.bed ?: -99.0) >= bed - tol)
            val now = System.currentTimeMillis(); val dt = (now - last) / 1000.0; last = now
            if (inBand) { if (!soaking) soaking = true; inBandS += dt; heatingS = 0.0 }
            else { if (soaking) { soaking = false; reheats++ }; heatingS += dt }
            op.token.progress = JSONObject().put("phase", if (soaking) "soaking" else "heating").put("hotend", ctl.hotend ?: JSONObject.NULL).put("bed", ctl.bed ?: JSONObject.NULL)
                .put("hotend_target", hot ?: JSONObject.NULL).put("bed_target", bed ?: JSONObject.NULL).put("minutes", minutes)
                .put("held_s", Math.round(inBandS)).put("remaining_s", if (soaking) maxOf(0L, Math.round(soakS - inBandS)) else JSONObject.NULL).put("resends", resends).put("keepalives", keepalives).put("reheats", reheats)
            if (!soaking && heatingS > heatTimeoutS) {
                val m = "the heaters did not reach their targets within ${LinkNotices.dur(heatTimeoutS.toLong())} (${temps()})"
                trouble(m); end("failed", m, null); return
            }
            if (soaking && inBandS >= soakS) {
                if (notify) ctx.notify("soak_done", "[Printer Bridge] Soak done: ${fmtMin(minutes)} at $what C, ${temps()}, $resends target re-sends${if (keepalives > 0) ", $keepalives keep-alives" else ""}. Heaters are still on.")
                end("done", null, null); return
            }
            val untilKa = if (nextKeepAlive == Long.MAX_VALUE) pollMs else maxOf(250L, nextKeepAlive - System.currentTimeMillis())
            if (op.sleep(minOf(pollMs, untilKa))) break
        }
        // woken up: cancelled by the caller, or ended by someone else (the link dropped, the printer halted)
        if (op.cancelRequested && op.state == "running") {
            FoundationTools.sendOne(ctx, "M104 S0"); FoundationTools.sendOne(ctx, "M140 S0")
            reg.finish(op, "cancelled", JSONObject().put("held_s", Math.round(inBandS)).put("resends", resends).put("keepalives", keepalives).put("heaters_off", true), null, "cancelled by request: heaters switched off")
        } else if (op.state == "failed") {
            // ended by someone else: the link dropped, the printer halted or klippy restarted. The heaters are not "still on": the board decides (see the link-lost message)
            trouble(op.reason ?: op.error ?: "the operation was stopped", "The firmware, not the app, decides what the heaters do now: see the link-lost message and check the printer.")
        }
    }

    /** Klipper: the keep-alive interval, idle_timeout / 4 read from klippy now (so SET_IDLE_TIMEOUT is followed), at least 1 s; null on Marlin (no idle timeout) or when klippy does not report one. */
    private fun keepaliveMs(ctl: PrinterController): Long? {
        if (ctl.profile?.isKlipper != true) return null
        val t = (ctl.heaterCutoffJson().optJSONObject("idle_timeout")?.opt("timeout_s") as? Number)?.toDouble() ?: return null
        if (t <= 0.0) return null
        return maxOf(1000L, (t * 1000.0 / 4.0).toLong())
    }

    // ------------------------------------------------------------------ wait_for

    private fun waitFor(ctx: ToolContext, a: JSONObject): JSONObject {
        val below = num(a, "temp_below"); val above = num(a, "temp_above"); val seconds = num(a, "seconds")
        val jobState = a.optString("job_state").trim().lowercase().ifEmpty { null }
        val which = a.optString("which", "hotend").lowercase().let { if (it == "nozzle") "hotend" else it }
        val given = listOfNotNull(below, above, seconds, jobState).size
        if (given != 1) throw fail("give exactly one condition: temp_below, temp_above, job_state or seconds (got $given)")
        if ((below != null || above != null) && which !in setOf("hotend", "bed")) throw fail("`which` must be hotend or bed")
        if (jobState != null && jobState !in JOB_STATES) throw fail("`job_state` must be one of ${JOB_STATES.sorted().joinToString()}")
        if (seconds != null && (seconds < 0 || seconds > 86400)) throw fail("`seconds` must be between 0 and 86400")
        val timeoutS = num(a, "timeout") ?: 3600.0
        if (timeoutS <= 0 || timeoutS > 86400) throw fail("`timeout` must be between 0 and 86400 seconds")
        val pollMs = ((num(a, "poll_s") ?: 5.0).also { if (it < 0.2 || it > 300) throw fail("`poll_s` must be between 0.2 and 300") } * 1000).toLong()
        val notify = if (a.has("notify") && !a.isNull("notify")) a.optBoolean("notify", true) else true
        val ctl = ctx.ctl()
        if ((below != null || above != null) && (ctl.connection()?.isOpen != true)) throw fail("printer not connected (connection state: ${ctl.connState})")

        val label = when {
            below != null -> "${if (which == "hotend") "nozzle" else "bed"} below ${fmtTarget(below)} C"
            above != null -> "${if (which == "hotend") "nozzle" else "bed"} above ${fmtTarget(above)} C"
            jobState != null -> "job state $jobState"
            else -> "${fmtTarget(seconds!!)} s"
        }
        val op = ctl.operations.begin("wait_for", "wait_for $label", exclusive = false)
        val startMs = System.currentTimeMillis()
        Thread({
            val reg = ctl.operations
            var value: String
            fun cur(): Double? = if (which == "hotend") ctl.hotend else ctl.bed
            fun met(): Boolean = when {
                below != null -> cur()?.let { it < below } == true
                above != null -> cur()?.let { it > above } == true
                jobState != null -> jobStateMatches(ctl, jobState)
                else -> (System.currentTimeMillis() - startMs) / 1000.0 >= seconds!!
            }
            try {
                while (op.state == "running") {
                    if (below != null || above != null) {
                        if (System.currentTimeMillis() - ctl.tempsAt > 4000) ctl.checkTemps()
                        if (ctl.halted || ctl.connection()?.isOpen != true) { val m = if (ctl.halted) "the printer halted" else "the app lost the printer"; reg.finish(op, "failed", null, m, m); if (notify) ctx.notify("wait_for", "[Printer Bridge] Wait stopped ($label): $m."); return@Thread }
                    }
                    value = when { below != null || above != null -> "${f1(cur())} C"; jobState != null -> ctl.currentJobState ?: "idle"; else -> "${(System.currentTimeMillis() - startMs) / 1000} s" }
                    op.token.progress = JSONObject().put("condition", label).put("current", value).put("timeout_s", timeoutS).put("waited_s", (System.currentTimeMillis() - startMs) / 1000)
                    if (met()) {
                        val waited = (System.currentTimeMillis() - startMs) / 1000
                        reg.finish(op, "done", JSONObject().put("condition", label).put("condition_met", true).put("value", value).put("waited_s", waited).put("temps", ctl.tempsJson()).put("job_state", ctl.currentJobState ?: JSONObject.NULL))
                        if (notify) ctx.notify("wait_for", "[Printer Bridge] Wait over: $label (now $value). Waited ${LinkNotices.dur(waited)}.")
                        return@Thread
                    }
                    if ((System.currentTimeMillis() - startMs) / 1000.0 >= timeoutS) {
                        val m = "timed out after ${LinkNotices.dur(timeoutS.toLong())}: $label is not true (now $value)"
                        reg.finish(op, "failed", JSONObject().put("condition", label).put("condition_met", false).put("value", value), m, "timeout")
                        if (notify) ctx.notify("wait_for", "[Printer Bridge] Wait timed out: $label did not happen within ${LinkNotices.dur(timeoutS.toLong())} (now $value).")
                        return@Thread
                    }
                    if (op.sleep(minOf(pollMs, maxOf(50L, ((seconds ?: 1e9) * 1000 - (System.currentTimeMillis() - startMs)).toLong())))) break
                }
                if (op.cancelRequested && op.state == "running") reg.finish(op, "cancelled", null, null, "cancelled by request")
                else if (op.state == "failed" && notify) ctx.notify("wait_for", "[Printer Bridge] Wait stopped ($label): ${op.reason ?: op.error}.")
            } catch (t: Throwable) { reg.finish(op, "failed", null, "wait crashed: ${t.javaClass.simpleName}: ${t.message}", "internal error") }
        }, "wait-${op.id}").apply { isDaemon = true; start() }

        // wait a bounded time for a quick answer
        val waitMs = FoundationTools.waitMs(a)
        if (waitMs > 0) op.finished.await(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        val warnings = if (op.state == "running") listOf("not met yet after ${waitMs / 1000} s: it keeps waiting in the background (gives up after ${LinkNotices.dur(timeoutS.toLong())}). Poll get_operation job_id=${op.id}") else emptyList()
        return McpResults.ok(JSONObject().put("operation", op.json()).put("finished", op.state != "running"), warnings)
    }

    private val JOB_STATES = setOf("queued", "printing", "pausing", "paused", "resuming", "done", "cancelled", "error", "idle", "finished", "active")

    private fun jobStateMatches(ctl: PrinterController, want: String): Boolean {
        val s = ctl.currentJobState
        return when (want) {
            "idle" -> !ctl.jobActive
            "active" -> ctl.jobActive
            "finished" -> s == "done" || s == "cancelled" || s == "error"
            else -> s == want
        }
    }
}
