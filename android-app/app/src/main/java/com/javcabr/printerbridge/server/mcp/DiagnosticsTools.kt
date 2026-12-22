package com.javcabr.printerbridge.server.mcp

import android.os.SystemClock
import com.javcabr.printerbridge.printer.Bounded
import com.javcabr.printerbridge.printer.BusyException
import com.javcabr.printerbridge.printer.CdcPrinterConnection
import com.javcabr.printerbridge.printer.OpToken
import com.javcabr.printerbridge.printer.OperationBusyException
import com.javcabr.printerbridge.printer.SafetyLockException
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.Fail
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.fail
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.flag
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.fmt
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.guarded
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.num
import com.javcabr.printerbridge.service.AppSettings
import com.javcabr.printerbridge.service.DiagLog
import com.javcabr.printerbridge.service.PrinterService
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Batch 6: diagnostics and operations, the checks and recovery steps that used to need logcat and a shell. Same tools and result shapes on
 * Marlin and on Klipper. Everything that moves, heats or spins goes through the batch 1 paths: [HeatMotionTools.gate] (job guard, safety lock,
 * operation refusal, Klipper not ready), [HeatMotionTools.run] / [FoundationTools.sendOne] for every command, [HeatMotionTools.moveImpl] for
 * axis moves (homing, soft limits, lift to Z5, no Z below 0.1) and [HeatMotionTools.applyTargets] for heating (limits, hotend fan). Logs and
 * config never carry the API token, the Telegram bot token, the GoDaddy credentials or the keystore password ([DiagLog.redact]).
 */
object DiagnosticsTools : ToolGroup {
    private const val MIN_EXTRUDE_C = 170.0
    private const val DEFAULT_EXTRUDE_C = 200.0

    private fun host(): PrinterService = PrinterService.instance ?: throw fail("the app's service is not running")

    override fun tools(ctx: ToolContext): List<McpTool> = listOf(
        McpTool("fan_test",
            "Spin every fan the host can command (the part fan: Marlin M106 index 0, Klipper the [fan] section) at full speed for `seconds` (default 3, 1 to 10), one after another, then set each back to its previous speed. " +
                "Fans the board runs by itself (hotend fan above its temperature, controller fan with the motors) cannot be commanded: they are listed with their rule and, on Klipper, their reported speed. " +
                "Returns `prompt`: the question to ask the person at the printer (which fans moved). Refused during a print job, with the safety lock on, while an operation runs or while Klipper is not ready.",
            Schema.obj("seconds" to Schema.num("How long each fan runs at full speed (1 to 10, default 3)"))) { a -> guarded { fanTest(ctx, a) } },
        McpTool("extrude_test",
            "Extrude `mm` of filament (default 10, at most 50) at `speed` mm/s (default 2, at most 10) with M83 + G1 E, then M400. Heats first if needed: to `temp` (default ${fmt(DEFAULT_EXTRUDE_C)} C, or the current target when it is already at least ${fmt(MIN_EXTRUDE_C)} C) " +
                "through the set_temperature path (heater limit and hotend-fan rules apply) and waits for it; afterwards puts the previous target back unless `keep_hot`. " +
                "Refuses a `temp` below the minimum extrusion temperature (${fmt(MIN_EXTRUDE_C)} C), a homed nozzle below Z1 (lift it first), a print job, the safety lock, a running operation, Klipper not ready. Homing is not needed. " +
                "Heating can outlive the call: after `wait_s` (default 60) it returns a running operation; get_operation gives the result.",
            Schema.obj("mm" to Schema.num("Filament length in mm (default 10, 0 < mm <= 50)"), "speed" to Schema.num("mm/s (default 2, at most 10)"),
                "temp" to Schema.num("Nozzle temperature in C (default ${fmt(DEFAULT_EXTRUDE_C)}; at least ${fmt(MIN_EXTRUDE_C)})"), "keep_hot" to Schema.bool("Leave the nozzle at temp afterwards (default false)"),
                "wait_s" to Schema.num("How long to wait before returning a running operation (default 60, 0 to 90)"))) { a -> extrudeTest(ctx, a) },
        McpTool("axis_test",
            "Jog one axis (`axis` x, y or z) by `mm` (default 10, 0.5 to 50 either way) and back to where it was, with the guarded move: needs a homed printer, clamps to the soft limits, lifts to Z5 before an X/Y move near the bed, never below Z0.1. " +
                "Returns the start, the turning point and the end position and whether it came back. Refused during a print job, with the safety lock on, while an operation runs or while Klipper is not ready.",
            Schema.obj("axis" to Schema.str("x, y or z"), "mm" to Schema.num("Distance (default 10; negative = towards the minimum)"), required = listOf("axis"))) { a -> guarded { axisTest(ctx, a) } },
        McpTool("driver_status",
            "The stepper drivers: for each, a connection test, current, mode (stealthChop or spreadCycle), microsteps, enabled and the error/warning flags. " +
                "Marlin: M122 parsed (`Testing X connection... OK` lines, and the TMC_DEBUG table when the firmware has it); a board without Trinamic drivers answers supported:false. M122 is not a read-only command, so it is refused during a print job and with the safety lock on. " +
                "Klipper: klippy's own [tmcXXXX] objects in-process (run/hold current, mode, DRV_STATUS flags) plus one live DRV_STATUS read per driver as the connection test; works during a print; no TMC sections gives supported:false.",
            Schema.obj()) { guarded { driverStatus(ctx) } },
        McpTool("get_log",
            "Recent log lines of the app (the logcat equivalent): its own log of this process, the controller's event log, HTTP errors and slow requests, USB and link failures, connect failures; plus the last USB failure and the last heartbeat. " +
                "`since` seconds back (default 3600; a value above 10^11 is an epoch time in ms), `level` debug/info/warn/error (minimum, default info), `grep` case-insensitive text, `limit` lines (default 100, at most 500, newest last). " +
                "`source: klippy` reads the tail of klippy's own log instead (Klipper only; no timestamps, so `since` does not apply). Secrets (API token, Telegram token, GoDaddy credentials, keystore password, private keys) are replaced by <redacted>.",
            Schema.obj("since" to Schema.num("Seconds back (default 3600), or an epoch time in ms"), "level" to Schema.str("debug, info (default), warn or error"),
                "grep" to Schema.str("Only lines containing this text (case-insensitive)"), "limit" to Schema.int("Max lines (default 100, at most 500)"), "source" to Schema.str("app (default) or klippy"))) { a -> guarded { getLog(ctx, a) } },
        McpTool("service_health",
            "How the bridge itself is doing: its own response time (status build, a printer round trip, the whole call), HTTP request times and errors seen by the server (last 10 min), the last 10 USB/link failures with timestamps, " +
                "uptime of the service and the process, wake lock, Wi-Fi lock, Doze and battery optimisation, Wi-Fi/VPN (Tailscale) state and the last heartbeat, then `symptoms`: known problems detected (slow responses of about 20 s after a Wi-Fi drop or an app restart, a slow printer link, recent USB failures, no Wi-Fi lock ...). Read-only.",
            Schema.obj()) { guarded { serviceHealth(ctx) } },
        McpTool("connection",
            "The printer link. `action`: status (default; when the link is down, a plain reason and what the person should check), connect (open the configured backend), disconnect, reset_board (`confirm: true`): " +
                "on a CH340 board (the stock Ender 3) a DTR pulse reboots it; on a native-USB Marlin board (the SKR) M997, when the firmware has it (else supported:false: power-cycle it); on Klipper FIRMWARE_RESTART, then the app reconnects. " +
                "A reboot loses the homing and switches the heaters off. disconnect and reset_board are refused during a print job; reset_board also with the safety lock on and while an operation, hold or wait runs (like restore_settings and reboot_board).",
            Schema.obj("action" to Schema.str("status (default), connect, disconnect or reset_board"), "confirm" to Schema.bool("reset_board: required"))) { a -> guarded { connection(ctx, a) } },
        McpTool("get_config",
            "The app's settings (allow-listed): backend, listeners, safety lock, temperature limits, polling, notifications, pause/park, TLS and access settings, and for each whether set_config may change it. " +
                "Secrets are never returned: the API token, the Telegram bot token, the GoDaddy credentials, the e-mail and the chat id show only as *_set booleans. `key` returns one setting.",
            Schema.obj("key" to Schema.str("One setting (optional)"))) { a -> guarded { getConfig(a) } },
        McpTool("set_config",
            "Change one allow-listed app setting: ${SETTABLE.joinToString()}. Refused (a person changes them in the app or with POST /api/config): the safety lock, the temperature limits nozzle_max_c / bed_max_c, the backend, " +
                "listeners, TLS and access restrictions (a mistake would lock everyone out), and every secret. Returns the previous and the new value.",
            Schema.obj("key" to Schema.str("Setting name"), "value" to JSONObject().put("description", "New value (boolean, number or text, as the setting needs)"), required = listOf("key", "value"))) { a -> guarded { setConfig(a) } },
        McpTool("tls_status",
            "The HTTPS certificate: TLS on/off, HTTPS listener running, source (self-signed or ACME), subject, issuer, expiry and days left, the last renewal and the last error, whether a renewal is due and when the next check runs. No keys or credentials. Read-only.",
            Schema.obj()) { guarded { tlsStatus() } },
    )

    // ------------------------------------------------------------------ fan_test

    private fun fanTest(ctx: ToolContext, a: JSONObject): JSONObject {
        val seconds = num(a, "seconds") ?: 3.0
        if (seconds < 1.0 || seconds > 10.0) throw fail("`seconds` is 1 to 10")
        val p = HeatMotionTools.gate(ctx)
        val m = HeatMotionTools.machine(ctx)
        val ctl = ctx.ctl()
        val fans = m.fans().optJSONArray("fans") ?: JSONArray()
        val all = (0 until fans.length()).map { fans.getJSONObject(it) }
        val commandable = all.filter { it.optBoolean("commandable") }
        val automatic = all.filter { it.optBoolean("automatic") }
        if (commandable.isEmpty()) throw fail("no fan can be commanded from the host on this printer${if (p.isKlipper) " (printer.cfg has no [fan] section)" else ""}", true)
        val steps = JSONArray()
        val names = ArrayList<String>()
        for (f in commandable) {
            val idx = f.optInt("index", 0)
            val prev = if (p.isKlipper) (f.opt("speed") as? Number)?.toInt() ?: 0 else ctl.fanSpeed
            val on = if (p.isKlipper || idx == 0) "M106 S255" else "M106 P$idx S255"
            val off = if (prev <= 0) (if (p.isKlipper || idx == 0) "M107" else "M107 P$idx") else (if (p.isKlipper || idx == 0) "M106 S$prev" else "M106 P$idx S$prev")
            val start = System.currentTimeMillis()
            HeatMotionTools.run(ctx, on)
            try { Thread.sleep((seconds * 1000).toLong()) } finally { FoundationTools.sendOne(ctx, off) }
            val name = f.optString("name").ifEmpty { "fan $idx" }
            names.add(name)
            steps.put(JSONObject().put("fan", name).put("index", idx).put("on", on).put("started_at", start).put("ran_s", seconds).put("restored", off).put("previous_speed", prev))
        }
        if (p.isKlipper) m.refreshQuick()
        val hot = ctl.hotend
        val auto = JSONArray()
        val autoText = ArrayList<String>()
        for (f in automatic) {
            val name = f.optString("name").ifEmpty { "fan ${f.opt("index")}" }
            val rule = f.optString("rule").takeIf { it.isNotEmpty() && it != "null" } ?: "runs by itself"
            val speed = f.opt("speed").takeIf { it is Number }
            auto.put(JSONObject().put("fan", name).put("rule", rule).put("reported_speed", speed ?: JSONObject.NULL))
            autoText.add("$name ($rule${speed?.let { "; klippy reports speed $it of 255 right now" } ?: ""})")
        }
        val prompt = StringBuilder("Fan test done: ")
            .append(steps.let { s -> (0 until s.length()).joinToString("; ") { i -> val o = s.getJSONObject(i); "the ${o.getString("fan")} ran at full speed for ${fmt(seconds)} s and is back to speed ${o.getInt("previous_speed")}" } })
            .append(". Please ask the person at the printer: which fans did you see or hear speed up? ")
        if (autoText.isNotEmpty()) prompt.append("The board runs these by itself and the test did not change them: ${autoText.joinToString("; ")}. ")
            .append("The nozzle is at ${hot?.let { fmt(it) } ?: "an unknown temperature"} C now, so a hotend fan that switches on above about 50 C should be ${if (hot != null && hot > 50) "spinning" else "still"}. ")
        else if (!p.isKlipper) prompt.append("Marlin does not report the board's automatic fans on this board, so only the part fan was tested. ")
        return McpResults.ok(JSONObject().put("tested", steps).put("automatic", auto).put("prompt", prompt.toString().trim()))
    }

    // ------------------------------------------------------------------ extrude_test

    private fun extrudeTest(ctx: ToolContext, a: JSONObject): JSONObject {
        val pre = guarded {
            val mm = num(a, "mm") ?: 10.0
            val speed = num(a, "speed") ?: 2.0
            val temp = num(a, "temp")
            if (mm <= 0 || mm > 50) throw fail("`mm` is more than 0 and at most 50")
            if (speed <= 0 || speed > 10) throw fail("`speed` is more than 0 and at most 10 mm/s")
            if (temp != null && temp < MIN_EXTRUDE_C) throw fail("refused: ${fmt(temp)} C is below the minimum extrusion temperature (${fmt(MIN_EXTRUDE_C)} C); the firmware would refuse a cold extrusion", true)
            HeatMotionTools.gate(ctx)
            val ctl = ctx.ctl()
            ctl.checkTemps()
            val cur = ctl.hotend ?: throw fail("hotend temperature unknown: run check_temps first", true)
            val curTarget = ctl.hotendTarget ?: 0.0
            val target = temp ?: if (curTarget >= MIN_EXTRUDE_C) curTarget else DEFAULT_EXTRUDE_C
            val warnings = JSONArray()
            if (HeatMotionTools.homedNow(ctl, HeatMotionTools.machine(ctx))) {
                val pos = ctl.refreshPosition()
                if (pos.optBoolean("known") && pos.getDouble("z") < 1.0) throw fail("refused: the nozzle is at Z${fmt(pos.getDouble("z"))}, too close to the bed to extrude freely: lift it first (move z=10, or park)", true)
            } else warnings.put("not homed: make sure the nozzle is not resting on the bed or a print")
            McpResults.ok(JSONObject().put("mm", mm).put("speed", speed).put("target", target).put("cur", cur).put("cur_target", curTarget).put("warnings", warnings))
        }
        if (!pre.optBoolean("ok")) return pre
        val d = pre.getJSONObject("data")
        val mm = d.getDouble("mm"); val feed = d.getDouble("speed") * 60; val target = d.getDouble("target"); val prevTarget = d.getDouble("cur_target")
        val keepHot = flag(a, "keep_hot", false)
        val waitMs = FoundationTools.waitMs(a)
        val ctl = ctx.ctl()
        val outcome = try {
            ctl.runBounded("extrude_test", "extrude_test ${fmt(mm)} mm at ${fmt(target)} C", registerAtStart = true, waitMs = waitMs,
                discard = { r, t -> t != null || (r != null && !r.optBoolean("ok", true) && r.optBoolean("refused") && r.optBoolean("before_heating")) }) { token ->
                guarded { extrudeBody(ctx, token, mm, feed, target, prevTarget, keepHot, d.getJSONArray("warnings")) }
            }
        } catch (e: OperationBusyException) {
            return McpResults.failed(e.message ?: "an operation is running").put("refused", true).put("operation", e.operation)
        }
        return when (outcome) {
            is Bounded.Finished -> outcome.result ?: McpResults.failed(outcome.error?.message ?: "failed")
            is Bounded.Running -> McpResults.ok(JSONObject().put("running", true).put("operation", outcome.op.json()),
                listOf("still heating or extruding after ${waitMs / 1000} s: it carries on. Poll get_operation job_id=${outcome.op.id}: its `result` is this tool's result. cancel_operation stops the heat wait and puts the previous target back."))
        }
    }

    private fun extrudeBody(ctx: ToolContext, token: OpToken, mm: Double, feed: Double, target: Double, prevTarget: Double, keepHot: Boolean, warn: JSONArray): JSONObject {
        val ctl = ctx.ctl()
        val warnings = (0 until warn.length()).map { warn.getString(it) }.toMutableList()
        val commands = JSONArray()
        val setTarget = abs(prevTarget - target) > 0.5
        var heated = false
        fun restore(): Any {
            if (!heated || keepHot) return JSONObject.NULL
            val r = HeatMotionTools.applyTargets(ctx, JSONObject().put("hotend", prevTarget))
            if (!r.optBoolean("ok")) warnings.add("could not put the previous target ${fmt(prevTarget)} C back: ${r.optString("error")}")
            return prevTarget
        }
        if (setTarget) {
            token.progress = JSONObject().put("phase", "setting the nozzle to ${fmt(target)} C")
            val r = HeatMotionTools.applyTargets(ctx, JSONObject().put("hotend", target))
            if (!r.optBoolean("ok")) return r.put("before_heating", true)
            heated = true
            commands.put("M104 S${fmt(target)}")
        }
        val ready = maxOf(target - 3.0, MIN_EXTRUDE_C)
        val start = System.currentTimeMillis()
        while (true) {
            try { ctl.sendGcode("M105", 10_000) } catch (_: Exception) {}
            val t = ctl.hotend
            token.progress = JSONObject().put("phase", "heating").put("hotend", t ?: JSONObject.NULL).put("target", target).put("ready_at", ready)
            if (t != null && t >= ready) break
            if (System.currentTimeMillis() - start > HEAT_TIMEOUT_MS) { val back = restore(); return McpResults.failed("the nozzle did not reach ${fmt(ready)} C within ${HEAT_TIMEOUT_MS / 1000} s (now ${t?.let { fmt(it) }} C): nothing was extruded").put("restored_target", back) }
            if (token.op?.sleep(1000) == true) { val back = restore(); return McpResults.failed("cancelled while heating: nothing was extruded").put("restored_target", back) }
        }
        val posBefore = try { ctl.refreshPosition() } catch (_: Exception) { ctl.posJson() }
        val prevRelE = ctl.relativeE
        token.progress = JSONObject().put("phase", "extruding").put("mm", mm)
        var failure: Fail? = null
        try {
            for (c in listOf("M83", "G1 E${fmt(mm)} F${fmt(feed)}", "M400")) { HeatMotionTools.run(ctx, c); commands.put(c) }
        } catch (e: Fail) { failure = e }
        if (!prevRelE) { FoundationTools.sendOne(ctx, "M82"); commands.put("M82") }
        val posAfter = try { ctl.refreshPosition() } catch (_: Exception) { ctl.posJson() }
        val back = restore()
        failure?.let { throw Fail(it.result.put("commands_sent", commands).put("restored_target", back)) }
        if (keepHot && heated) warnings.add("keep_hot: the nozzle stays at ${fmt(target)} C; cooldown or set_temperature hotend=0 switches it off")
        return McpResults.ok(JSONObject().put("extruded_mm", mm).put("speed_mm_s", feed / 60).put("temp_c", target).put("hotend_c", ctl.hotend ?: JSONObject.NULL)
            .put("heated", heated).put("restored_target", back).put("commands", commands)
            .put("e_before", posBefore.opt("e") ?: JSONObject.NULL).put("e_after", posAfter.opt("e") ?: JSONObject.NULL)
            .put("note", "check that filament came out of the nozzle evenly; an extruder that clicks or skips means too fast, too cold or a blocked nozzle"), warnings)
    }

    private const val HEAT_TIMEOUT_MS = 600_000L

    // ------------------------------------------------------------------ axis_test

    private fun axisTest(ctx: ToolContext, a: JSONObject): JSONObject {
        val axis = a.optString("axis").trim().lowercase()
        if (axis !in setOf("x", "y", "z")) throw fail("`axis` is x, y or z")
        val mm = num(a, "mm") ?: 10.0
        if (abs(mm) < 0.5 || abs(mm) > 50) throw fail("`mm` is 0.5 to 50 (negative = towards the minimum)")
        HeatMotionTools.gate(ctx)
        val ctl = ctx.ctl()
        if (!HeatMotionTools.homedNow(ctl, HeatMotionTools.machine(ctx))) throw fail("not homed: axis_test needs a known position, use home first", true)
        val start = ctl.refreshPosition()
        if (!start.optBoolean("known")) throw fail("the position is unknown (M114 returned none): try again or home", true)
        val from = start.getDouble(axis)
        val warnings = ArrayList<String>()
        val c1 = HeatMotionTools.moveImpl(ctx, JSONObject().put(axis, from + mm).put("safe", true), warnings)
        val mid = ctl.posJson()
        val c2 = HeatMotionTools.moveImpl(ctx, JSONObject().put(axis, from).put("safe", true), warnings)
        val end = ctl.posJson()
        val reached = mid.optDouble(axis, Double.NaN)
        val back = end.optDouble(axis, Double.NaN)
        val moved = reached - from
        val returned = abs(back - from) < 0.05
        if (abs(moved - mm) > 0.05) warnings.add("moved ${fmt(moved)} mm instead of ${fmt(mm)} (soft limit or minimum Z)")
        val cmds = JSONArray(); for (c in listOf(c1, c2)) c.optJSONArray("commands")?.let { for (i in 0 until it.length()) cmds.put(it.get(i)) }
        return McpResults.ok(HeatMotionTools.withState(ctx, JSONObject().put("axis", axis).put("requested_mm", mm).put("moved_mm", moved)
            .put("start", start).put("turning_point", mid).put("end", end).put("returned", returned).put("commands", cmds)
            .put("note", "watch or listen: the ${axis.uppercase()} axis should move smoothly both ways; grinding or a missed return means a loose belt, a stall or a driver problem (driver_status)")), warnings)
    }

    // ------------------------------------------------------------------ driver_status

    private fun driverStatus(ctx: ToolContext): JSONObject {
        val p = HeatMotionTools.gate(ctx, writes = false)
        val ctl = ctx.ctl()
        if (p.isKlipper) {
            val r = ctl.connection()?.klipperDrivers() ?: throw fail("this backend does not report klippy's drivers")
            r.optString("error").takeIf { it.isNotEmpty() }?.let { throw fail(it) }
            val src = r.optJSONArray("drivers") ?: JSONArray()
            if (src.length() == 0) return McpResults.unsupported("printer.cfg has no [tmcXXXX] driver sections: klippy has no driver it can ask", "config:[tmc2209 stepper_x]",
                "standalone (step/dir only) drivers cannot report anything; for TMC drivers on UART or SPI add their [tmc2209 stepper_x] (uart_pin, run_current) sections to printer.cfg and RESTART")
            val out = JSONArray()
            for (i in 0 until src.length()) {
                val s = src.getJSONObject(i)
                val stepper = s.optString("stepper")
                val axis = if (stepper.startsWith("stepper_")) stepper.removePrefix("stepper_") else if (stepper == "extruder") "e" else stepper
                val conn = s.optString("connection", "unknown")
                val errs = s.optJSONArray("errors") ?: JSONArray()
                out.put(JSONObject().put("axis", axis).put("name", s.optString("name")).put("chip", s.optString("chip")).put("interface", s.opt("interface") ?: JSONObject.NULL)
                    .put("connection", conn).put("connection_detail", s.opt("connection_note") ?: JSONObject.NULL)
                    .put("enabled", s.optBoolean("checks_running")).put("current_ma", (s.opt("run_current") as? Number)?.let { Math.round(it.toDouble() * 1000) } ?: JSONObject.NULL)
                    .put("hold_current_ma", (s.opt("hold_current") as? Number)?.let { Math.round(it.toDouble() * 1000) } ?: JSONObject.NULL)
                    .put("mode", s.opt("mode") ?: JSONObject.NULL).put("microsteps", s.opt("microsteps") ?: JSONObject.NULL)
                    .put("stealthchop_threshold", s.opt("stealthchop_threshold") ?: JSONObject.NULL)
                    .put("errors", errs).put("warnings", s.optJSONArray("warnings") ?: JSONArray())
                    .put("ok", conn == "ok" && errs.length() == 0)
                    .put("raw", JSONObject().put("register", s.opt("register") ?: JSONObject.NULL).put("live_flags", s.opt("live_flags") ?: JSONObject.NULL).put("drv_status", s.opt("drv_status") ?: JSONObject.NULL)))
            }
            return driversResult(out, "klippy [tmcXXXX] objects in-process + one DRV_STATUS read each", listOf(
                "current_ma is klippy's run_current (RMS); enabled = klippy runs its 1 s DRV_STATUS check, which it does only while the stepper is enabled" +
                    if (r.optString("state") != "ready") "; klippy is not ready (${r.optString("state")}): no live read was made" else ""))
        }
        ctx.requireCommand("M122")?.let { return it.put("reason", "this firmware has no M122: its stepper drivers are not Trinamic UART/SPI drivers, or TMC support is not built in") }
        val r = FoundationTools.sendOne(ctx, "M122")
        val lines = r.optJSONArray("reply")?.let { arr -> (0 until arr.length()).map { arr.getString(it) } } ?: emptyList()
        if (lines.any { it.contains("Unknown command") })
            return McpResults.unsupported("this firmware answered 'Unknown command' to M122: its stepper drivers are not Trinamic UART/SPI drivers, or TMC support is not built in", "command:M122")
        if (!r.optBoolean("ok")) return McpResults.failed(r.optString("error").ifEmpty { "M122 failed" }).also { o -> if (r.optBoolean("refused")) o.put("refused", true) }
        val parsed = M122Parser.parse(lines)
        if (parsed.length() == 0) return McpResults.failed("M122 answered nothing this parser knows (no `Testing X connection...` lines)").put("reply", JSONArray(lines))
        return driversResult(parsed, "M122", listOf("current_ma is Marlin's `Set current` (RMS, mA)" +
            if (lines.none { it.trimStart().startsWith("Set current") }) "; this firmware prints only the connection test (built without TMC_DEBUG): current, mode and flags are null" else ""))
    }

    private fun driversResult(drivers: JSONArray, source: String, notes: List<String>): JSONObject {
        val all = (0 until drivers.length()).map { drivers.getJSONObject(it) }
        val bad = all.filter { !it.optBoolean("ok") }
        val summary = all.joinToString(", ") { d -> "${d.optString("axis")} " + if (d.optBoolean("ok")) "ok" else
            "PROBLEM (${listOf(d.optString("connection"), d.optString("connection_detail").takeIf { it.isNotEmpty() && it != "null" }, d.optJSONArray("errors")?.takeIf { it.length() > 0 }?.join(" "))
                .filterNotNull().joinToString(", ")})" }
        return McpResults.ok(JSONObject().put("drivers", drivers).put("all_ok", bad.isEmpty()).put("summary", "${all.size} drivers: $summary").put("source", source), notes)
    }

    /** Marlin's M122 (feature/tmc_util.cpp, 2.0.9.x): `Testing X connection... OK|Error: All HIGH|Error: All LOW`, and with TMC_DEBUG the tab-separated table of tmc_report_all(). */
    internal object M122Parser {
        private val TEST = Regex("Testing\\s+(\\S+)\\s+connection\\.\\.\\.\\s*(Error: All\\s+)?(OK|HIGH|LOW)")
        private val AXIS = Regex("^[XYZEIJK][0-9]?$")
        /** Labels printed with their own trailing tab ("Enabled\t"), so the first cell after them is empty. */
        private val OWN_TAB = setOf("Address", "Enabled", "vsense", "msteps", "interp", "tstep", "[mm/s]", "-end", "-start", "stst", "olb", "ola", "s2gb", "s2ga", "otpw", "ot",
            "157C", "150C", "143C", "120C", "s2vsa", "s2vsb")
        private val ERR = listOf("ot", "s2ga", "s2gb", "s2vsa", "s2vsb")
        private val WARN = listOf("otpw", "157C", "150C", "143C", "120C")

        fun parse(lines: List<String>): JSONArray {
            val conn = LinkedHashMap<String, String>()
            for (l in lines) TEST.find(l)?.let { conn[it.groupValues[1]] = it.groupValues[3] }
            var axes: List<String>? = null
            val rows = HashMap<String, List<String>>()
            for (raw in lines) {
                val l = raw.removePrefix("echo:")
                if (l.startsWith("Driver registers") || l.startsWith("Testing")) { if (axes != null) break else continue }
                val toks = l.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                if (axes == null) { if (toks.isNotEmpty() && toks.all { AXIS.matches(it) }) axes = toks; continue }
                val n = axes.size
                val label: String; var cells: List<String>
                if ('\t' in l) {
                    val parts = l.split('\t')
                    label = parts[0].trim(); cells = parts.drop(1)
                    if (label in OWN_TAB && cells.firstOrNull() == "") cells = cells.drop(1)
                } else {
                    if (toks.size <= n) { rows[toks.joinToString(" ")] = emptyList(); continue }
                    label = toks.dropLast(n).joinToString(" "); cells = toks.takeLast(n)
                }
                rows[label] = (0 until n).map { cells.getOrNull(it)?.trim() ?: "" }
            }
            val names = (axes ?: emptyList()).ifEmpty { conn.keys.toList() }
            val out = JSONArray()
            for ((i, name) in names.withIndex()) {
                fun cell(label: String): String? = rows[label]?.getOrNull(i)?.takeIf { it.isNotEmpty() }
                fun flag(label: String): Boolean? = rows[label]?.let { it.getOrNull(i) == "*" }
                val c = conn[name]
                val errs = JSONArray(ERR.filter { flag(it) == true }); val warns = JSONArray(WARN.filter { flag(it) == true })
                val stealth = cell("stealthChop")
                out.put(JSONObject().put("axis", name.lowercase()).put("name", name).put("chip", JSONObject.NULL).put("interface", JSONObject.NULL)
                    .put("connection", when (c) { "OK" -> "ok"; null -> "unknown"; else -> "error" })
                    .put("connection_detail", when (c) { "HIGH" -> "Error: All HIGH (no answer from the driver)"; "LOW" -> "Error: All LOW (no answer from the driver)"; null -> "not in the M122 output"; else -> JSONObject.NULL })
                    .put("enabled", cell("Enabled")?.let { it == "true" } ?: JSONObject.NULL)
                    .put("current_ma", cell("Set current")?.toIntOrNull() ?: JSONObject.NULL).put("rms_current_ma", cell("RMS current")?.toIntOrNull() ?: JSONObject.NULL)
                    .put("run_current", cell("Run current") ?: JSONObject.NULL).put("hold_current", cell("Hold current") ?: JSONObject.NULL).put("cs_actual", cell("CS actual") ?: JSONObject.NULL)
                    .put("mode", when (stealth) { "true" -> "stealthchop"; "false" -> "spreadcycle"; else -> JSONObject.NULL })
                    .put("microsteps", cell("msteps")?.toIntOrNull() ?: JSONObject.NULL)
                    .put("ot_prewarn", cell("OT prewarn")?.let { it == "true" } ?: JSONObject.NULL)
                    .put("open_load", JSONObject().put("a", flag("ola") ?: JSONObject.NULL).put("b", flag("olb") ?: JSONObject.NULL))
                    .put("errors", errs).put("warnings", warns)
                    .put("ok", c == "OK" && errs.length() == 0))
            }
            return out
        }
    }

    // ------------------------------------------------------------------ get_log

    private val LEVELS = mapOf("V" to 0, "D" to 1, "I" to 2, "W" to 3, "E" to 4, "F" to 5, "A" to 5)
    private fun levelOf(s: String?): Int = when (s?.trim()?.lowercase()) {
        null, "", "info", "i" -> 2; "verbose", "v" -> 0; "debug", "d" -> 1; "warn", "warning", "w" -> 3; "error", "e" -> 4
        else -> throw fail("`level` is debug, info, warn or error")
    }

    private fun getLog(ctx: ToolContext, a: JSONObject): JSONObject {
        val sinceArg = num(a, "since")
        val now = System.currentTimeMillis()
        val since = when { sinceArg == null -> now - 3_600_000L; sinceArg > 1e11 -> sinceArg.toLong(); else -> now - (sinceArg * 1000).toLong() }
        val minLevel = levelOf(a.optString("level").takeIf { a.has("level") && !a.isNull("level") })
        val grep = a.optString("grep").takeIf { a.has("grep") && !a.isNull("grep") && it.isNotEmpty() }
        val limit = (num(a, "limit")?.toInt() ?: 100).coerceIn(1, 500)
        val source = a.optString("source", "app").ifEmpty { "app" }.lowercase()
        if (source == "klippy") return klippyLog(ctx, grep, limit)
        if (source != "app") throw fail("`source` is app or klippy")
        val all = ArrayList<JSONObject>()
        for (l in DiagLog.lines()) all.add(l.json())
        val (logcat, logcatError) = logcat(since)
        all.addAll(logcat)
        if (logcat.isEmpty()) {
            // no logcat: the controller's own event ring (it also goes to logcat, so it is only added here to avoid doubles)
            val cl = ctx.ctl().recentLog()
            for (i in 0 until cl.length()) {
                val s = cl.getString(i); val at = s.substringBefore(' ').toLongOrNull() ?: continue
                val msg = s.substringAfter(' ')
                all.add(JSONObject().put("at", at).put("level", if (msg.contains("Error") || msg.contains("!!") || msg.contains("lost")) "W" else "I").put("tag", "controller").put("msg", DiagLog.redact(msg)).put("source", "controller"))
            }
        }
        val sel = all.asSequence().filter { it.optLong("at") >= since }
            .filter { (LEVELS[it.optString("level")] ?: 2) >= minLevel }
            .filter { grep == null || it.optString("msg").contains(grep, true) || it.optString("tag").contains(grep, true) }
            .sortedBy { it.optLong("at") }.toList()
        val shown = sel.takeLast(limit)
        val details = ctx.ctl().connectionJson().optJSONObject("details")
        val lastUsb = DiagLog.usbErrors().lastOrNull()
        val d = JSONObject().put("lines", JSONArray(shown)).put("matched", sel.size).put("shown", shown.size)
            .put("since", since).put("min_level", listOf("verbose", "debug", "info", "warn", "error")[minLevel.coerceAtMost(4)]).put("grep", grep ?: JSONObject.NULL)
            .put("sources", JSONArray(listOfNotNull("app (HTTP, USB, connect events)", if (logcat.isNotEmpty()) "logcat (this process)" else "controller event log")))
            .put("last_usb_failure", lastUsb?.let { JSONObject().put("at", it.at).put("message", DiagLog.redact(it.msg)) } ?: JSONObject.NULL)
            .put("usb_failure_now", details?.opt("usb_failure")?.takeIf { it != JSONObject.NULL }?.let { DiagLog.redact(it.toString()) } ?: JSONObject.NULL)
            .put("heartbeat", DiagLog.lastHeartbeat?.let { JSONObject().put("at", it.at).put("age_s", (now - it.at) / 1000).put("msg", DiagLog.redact(it.msg)) } ?: JSONObject.NULL)
        val warnings = ArrayList<String>()
        logcatError?.let { warnings.add("logcat could not be read ($it): only the app's own rings are shown") }
        if (sel.size > shown.size) warnings.add("${sel.size - shown.size} older matching lines not shown (limit $limit)")
        return McpResults.ok(d, warnings)
    }

    private val LOGCAT = Regex("^\\s*(\\d+)\\.(\\d{1,3})\\s+(\\d+)\\s+(\\d+)\\s+([VDIWEFA])\\s+(.*?)\\s*: (.*)$")

    /** This process's logcat lines (an app may read its own), newest last; the error text when logcat is not readable. */
    private fun logcat(since: Long): Pair<List<JSONObject>, String?> {
        val pid = android.os.Process.myPid()
        return try {
            val proc = ProcessBuilder("logcat", "-d", "-v", "epoch", "-t", "4000", "--pid=$pid").redirectErrorStream(true).start()
            val text = proc.inputStream.bufferedReader().use { it.readText() }
            if (!proc.waitFor(5, TimeUnit.SECONDS)) proc.destroy()
            val out = ArrayList<JSONObject>()
            var parsed = 0
            for (line in text.lineSequence()) {
                val m = LOGCAT.find(line) ?: continue
                parsed++
                val at = m.groupValues[1].toLong() * 1000 + m.groupValues[2].padEnd(3, '0').toLong()
                if (at < since || m.groupValues[3].toInt() != pid) continue
                out.add(JSONObject().put("at", at).put("level", m.groupValues[5]).put("tag", m.groupValues[6].trim()).put("msg", DiagLog.redact(m.groupValues[7])).put("source", "logcat"))
            }
            out to (if (parsed == 0) (text.lineSequence().firstOrNull { it.isNotBlank() }?.take(120) ?: "no output") else null)
        } catch (e: Exception) { emptyList<JSONObject>() to (e.message ?: e.javaClass.simpleName) }
    }

    private fun klippyLog(ctx: ToolContext, grep: String?, limit: Int): JSONObject {
        val p = ctx.ctl().profile ?: throw fail("printer not connected")
        if (!p.isKlipper) return McpResults.unsupported("klippy's log exists only on a Klipper printer", "firmware:klipper", null)
        val path = ctx.ctl().connection()?.info()?.get("klippy_log") as? String
        val f = path?.let { File(it) }
        if (f == null || !f.isFile) return McpResults.ok(JSONObject().put("lines", JSONArray()).put("note", "this backend has no klippy log file (the fake-klipper backend has none; sim-klipper and real boards do)"))
        val size = f.length(); val from = maxOf(0L, size - 262_144L)
        val text = RandomAccessFile(f, "r").use { r -> r.seek(from); val b = ByteArray((size - from).toInt()); r.readFully(b); String(b, Charsets.UTF_8) }
        val lines = text.lines().drop(if (from > 0) 1 else 0).filter { it.isNotBlank() }.filter { grep == null || it.contains(grep, true) }
        val shown = lines.takeLast(limit).map { DiagLog.redact(it) }
        return McpResults.ok(JSONObject().put("lines", JSONArray(shown)).put("matched", lines.size).put("shown", shown.size).put("source", "klippy log (last 256 KB)").put("log_bytes", size),
            if (lines.size > shown.size) listOf("${lines.size - shown.size} older matching lines not shown (limit $limit)") else emptyList())
    }

    // ------------------------------------------------------------------ service_health

    private fun serviceHealth(ctx: ToolContext): JSONObject {
        val t0 = SystemClock.elapsedRealtime()
        val ctl = ctx.ctl()
        val svcT = SystemClock.elapsedRealtime()
        val svc = ctx.service()
        val svcMs = SystemClock.elapsedRealtime() - svcT
        val stT = SystemClock.elapsedRealtime()
        val st = ctl.statusJson()
        val stMs = SystemClock.elapsedRealtime() - stT
        var printerMs: Any = JSONObject.NULL
        var printerNote: String? = null
        val c = ctl.connection()
        if (c == null || !c.isOpen) printerNote = "printer not connected"
        else if (ctl.operations.linkBlocked()) printerNote = "a firmware command is running: no round trip measured"
        else try { val t = SystemClock.elapsedRealtime(); ctl.sendGcode("M105", 10_000); printerMs = SystemClock.elapsedRealtime() - t } catch (e: Exception) { printerNote = "M105 failed: ${e.message}" }
        val now = System.currentTimeMillis()
        val reqs = DiagLog.requests().filter { now - it.at <= 600_000L }
        val times = reqs.map { it.ms }.sorted()
        val median = if (times.isEmpty()) null else times[times.size / 2]
        val slow = reqs.filter { it.ms >= DiagLog.SLOW_REQUEST_MS }
        val http = JSONObject().put("window_s", 600).put("requests", reqs.size).put("median_ms", median ?: JSONObject.NULL).put("max_ms", times.lastOrNull() ?: JSONObject.NULL)
            .put("errors_4xx", reqs.count { it.status in 400..499 }).put("errors_5xx", reqs.count { it.status >= 500 }).put("slow_requests", slow.size)
            .put("slowest", JSONArray(reqs.sortedByDescending { it.ms }.take(3).map { JSONObject().put("at", it.at).put("method", it.method).put("path", it.path).put("status", it.status).put("ms", it.ms) }))
            .put("note", "times measured inside the server, from the request arriving to the response; time spent on the network is not visible here")
        val phone = svc.optJSONObject("phone") ?: JSONObject()
        val net = phone.optJSONObject("network") ?: JSONObject()
        val usb = DiagLog.usbJson()
        val details = ctl.connectionJson().optJSONObject("details")
        val uptime = svc.optLong("uptime_s", -1)
        val hb = DiagLog.lastHeartbeat
        val tail = tailscale()
        val settings = PrinterService.instance?.settings
        val job = st.optJSONObject("job")?.optString("state")
        val jobActive = ctl.jobActive
        val symptoms = JSONArray()
        fun sym(id: String, detected: Boolean, detail: String) { symptoms.put(JSONObject().put("id", id).put("detected", detected).put("detail", detail)) }
        val verySlow = reqs.filter { it.ms >= 15_000L }
        sym("slow_responses_about_20s", verySlow.isNotEmpty() || (median != null && median >= DiagLog.SLOW_REQUEST_MS),
            if (verySlow.isNotEmpty()) "${verySlow.size} request(s) in the last 10 min took 15 s or more inside the server (slowest ${verySlow.maxOf { it.ms }} ms): the app itself was slow, look at get_log level=warn" +
                (if (uptime in 0L..600L) "; the app restarted ${uptime} s ago, so the first calls also start Python and the printer link" else "")
            else "the server answers quickly (median ${median ?: "-"} ms): if a client still sees about 20 s per call, typically after a Wi-Fi drop or an app restart, the delay is on the network path (Wi-Fi power save, the VPN/Tailscale tunnel re-establishing, a stale kept-alive connection): reconnect the client, check wifi_lock_held and the VPN below")
        sym("recent_app_restart", uptime in 0L..600L, if (uptime in 0L..600L) "the service started $uptime s ago: the printer link and klippy may still be coming up, and clients holding old connections see resets (repeat the call)" else "service up for $uptime s")
        val poll = ctl.pollRttMs
        val slowMs = settings?.phoneAlertSlowMs ?: 3000
        val pm = printerMs as? Long
        sym("slow_printer_link", (poll != null && poll > slowMs) || (pm != null && pm > slowMs), "printer round trip ${pm ?: "-"} ms now, smoothed poll ${poll?.let { Math.round(it) } ?: "-"} ms (alert above $slowMs ms)")
        val recentUsb = DiagLog.usbErrors().count { now - it.at <= 3_600_000L }
        sym("recent_usb_failures", recentUsb > 0, if (recentUsb > 0) "$recentUsb USB/link failure(s) in the last hour (see usb_errors): check the cable and the OTG adapter, and whether the printer lost power" else "none in the last hour")
        sym("no_wifi_lock", svc.optBoolean("wifi_lock_held", true).not(), if (!svc.optBoolean("wifi_lock_held", true)) "the Wi-Fi lock is not held: Wi-Fi may doze and calls get slow" else "Wi-Fi lock held")
        sym("doze", svc.optBoolean("device_idle_mode"), if (svc.optBoolean("device_idle_mode")) "the phone is in Doze" else "not in Doze")
        sym("battery_optimisation", svc.has("ignoring_battery_optimizations") && !svc.optBoolean("ignoring_battery_optimizations"),
            if (!svc.optBoolean("ignoring_battery_optimizations", true)) "the app is not exempt from battery optimisation: Android may restrict it in the background" else "exempt from battery optimisation")
        sym("no_wake_lock_during_job", jobActive && !svc.optBoolean("wake_lock_held"), if (jobActive) "a job is $job; wake lock held: ${svc.optBoolean("wake_lock_held")}" else "no job running")
        val restrict = settings?.restrictToTailnet == true
        sym("vpn_down_while_restricted", restrict && net.optBoolean("vpn_up", true).not(), if (restrict) "restrict_to_tailnet is on; VPN up: ${net.opt("vpn_up")}" else "access is not restricted to the tailnet")
        val detected = (0 until symptoms.length()).count { symptoms.getJSONObject(it).optBoolean("detected") }
        val total = SystemClock.elapsedRealtime() - t0
        val d = JSONObject().put("status", if (detected == 0) "ok" else "degraded").put("symptoms_detected", detected)
            .put("response_time_ms", JSONObject().put("service_info", svcMs).put("status_build", stMs).put("printer_round_trip", printerMs).put("printer_note", printerNote ?: JSONObject.NULL)
                .put("poll_rtt_smoothed", poll?.let { Math.round(it) } ?: JSONObject.NULL).put("this_call", total))
            .put("http", http)
            .put("usb_errors", usb).put("usb_failure_now", details?.opt("usb_failure")?.takeIf { it != JSONObject.NULL }?.let { DiagLog.redact(it.toString()) } ?: JSONObject.NULL)
            .put("connection", JSONObject().put("state", ctl.connState).put("backend", c?.kind ?: JSONObject.NULL).put("halted", ctl.halted).put("error", ctl.connError?.let { DiagLog.redact(it) } ?: JSONObject.NULL))
            .put("uptime_s", uptime).put("process_uptime_s", phone.optJSONObject("app")?.opt("uptime_s") ?: JSONObject.NULL)
            .put("wake_lock_held", svc.opt("wake_lock_held") ?: JSONObject.NULL).put("keep_awake", settings?.keepAwake ?: JSONObject.NULL)
            .put("wifi_lock_held", svc.opt("wifi_lock_held") ?: JSONObject.NULL).put("device_idle_mode", svc.opt("device_idle_mode") ?: JSONObject.NULL)
            .put("ignoring_battery_optimizations", svc.opt("ignoring_battery_optimizations") ?: JSONObject.NULL)
            .put("network", JSONObject().put("connected", net.opt("connected") ?: JSONObject.NULL).put("wifi", net.opt("wifi") ?: JSONObject.NULL).put("vpn_up", net.opt("vpn_up") ?: JSONObject.NULL)
                .put("wifi_rssi_dbm", net.opt("wifi_rssi_dbm") ?: JSONObject.NULL).put("validated", net.opt("validated") ?: JSONObject.NULL).put("tailscale", tail))
            .put("http_listener", JSONObject().put("running", svc.opt("http_running") ?: JSONObject.NULL).put("error", svc.opt("http_error") ?: JSONObject.NULL))
            .put("heartbeat", hb?.let { JSONObject().put("at", it.at).put("age_s", (now - it.at) / 1000).put("msg", DiagLog.redact(it.msg)) } ?: JSONObject.NULL)
            .put("symptoms", symptoms)
        return McpResults.ok(d)
    }

    /** A Tailscale interface: an address in 100.64.0.0/10 on an interface that is up (no address is returned). */
    private fun tailscale(): JSONObject = try {
        val ifs = NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp }
        val hit = ifs.firstOrNull { i -> i.inetAddresses.toList().any { a -> a is Inet4Address && a.address[0].toInt() and 0xff == 100 && (a.address[1].toInt() and 0xc0) == 64 } }
        JSONObject().put("tailnet_address_present", hit != null).put("interface", hit?.name ?: JSONObject.NULL)
    } catch (e: Exception) { JSONObject().put("tailnet_address_present", JSONObject.NULL).put("error", e.message) }

    // ------------------------------------------------------------------ connection

    private fun connection(ctx: ToolContext, a: JSONObject): JSONObject {
        val action = a.optString("action", "status").ifEmpty { "status" }.lowercase()
        val ctl = ctx.ctl()
        val h = host()
        return when (action) {
            "status" -> McpResults.ok(linkJson(ctx, h))
            "connect" -> {
                if (ctl.connState == "connected" && ctl.connection()?.isOpen == true) return McpResults.ok(linkJson(ctx, h).put("note", "already connected: nothing done"))
                try { h.connectBackend(null); DiagLog.record("I", "connection", "connect requested over MCP: ${ctl.connState}") }
                catch (e: Exception) {
                    DiagLog.record("W", "connection", "connect over MCP failed: ${e.message}")
                    return McpResults.failed("connect failed: ${DiagLog.redact(e.message)}").put("data", linkJson(ctx, h)).also { if (e is BusyException) it.put("refused", true) }
                }
                McpResults.ok(linkJson(ctx, h))
            }
            "disconnect" -> {
                try { h.disconnectPrinter(); DiagLog.record("I", "connection", "disconnected over MCP") }
                catch (e: BusyException) { return McpResults.failed(e.message ?: "refused").put("refused", true) }
                McpResults.ok(linkJson(ctx, h).put("note", "disconnected on purpose: connection action=connect opens it again (nothing was reset)"))
            }
            "reset_board" -> resetBoard(ctx, h, flag(a, "confirm", false))
            else -> throw fail("`action` is status, connect, disconnect or reset_board")
        }
    }

    private fun resetBoard(ctx: ToolContext, h: PrinterService, confirm: Boolean): JSONObject {
        val ctl = ctx.ctl()
        val c = ctl.connection()
        val p = ctl.profile
        if (c == null || !c.isOpen || p == null) throw fail("printer not connected (connection state: ${ctl.connState}): nothing to reset; connection action=connect, or power-cycle the printer")
        if (!confirm) throw fail("reset_board reboots the printer's controller: the heaters go off and the homing is lost. Repeat with confirm: true", true)
        if (ctl.jobActive) throw fail("refused: a print job is ${ctl.currentJobState}; cancel it first", true)
        ctl.operationRefusal("reset_board")?.let { throw Fail(McpResults.failed(it.message ?: "an operation is running").put("refused", true).put("operation", it.operation)) }
        // the same rule as restore_settings / reboot_board (FirmwareTools.writeGate): a hold would re-send its target after the reset and heat again
        val busy = ctl.operations.running().filter { it.kind != "timer" }
        if (busy.isNotEmpty()) throw fail("refused: ${busy.joinToString { "${it.title} (operation ${it.id})" }} is running and reset_board would cut it off; cancel_operation first", true)
        DiagLog.record("W", "connection", "reset_board requested over MCP (${c.kind}, ${if (p.isKlipper) "klipper" else "marlin"})")
        if (p.isKlipper) {
            val r = FoundationTools.sendOne(ctx, "FIRMWARE_RESTART", confirm = true)
            if (!r.optBoolean("ok")) return McpResults.failed(r.optString("error").ifEmpty { "FIRMWARE_RESTART failed" }).also { if (r.optBoolean("refused")) it.put("refused", true) }
            val err = FoundationTools.reconnectWithRetry(ctx)
            ctl.profile?.takeIf { it.isKlipper }?.let { ctl.refreshKlipperProfile() }
            val d = linkJson(ctx, h).put("method", "FIRMWARE_RESTART").put("reconnected", err == null).put("klippy_state", ctl.profile?.klipperState ?: JSONObject.NULL)
                .put("note", "klippy and the MCU restarted: heaters off, nothing homed (home before moving)")
            return if (err == null) McpResults.ok(d) else McpResults.failed("FIRMWARE_RESTART was sent but the app did not reconnect: $err; connection action=connect").put("data", d)
        }
        if (c is CdcPrinterConnection) {
            if (p.isMissing("M997")) return McpResults.unsupported("this firmware has no M997 (it answered 'Unknown command'): a native-USB board cannot be reset from the host", "command:M997",
                "power-cycle the printer; the SKR is also powered from USB, so unplug the phone's cable too")
            val r = FoundationTools.sendOne(ctx, "M997")
            if (r.has("supported")) return r
            if ((r.optJSONArray("reply")?.toString() ?: "").contains("Unknown command"))
                return McpResults.unsupported("this firmware has no M997 (it answered 'Unknown command'): a native-USB board cannot be reset from the host", "command:M997",
                    "power-cycle the printer; the SKR is also powered from USB, so unplug the phone's cable too")
            if (!r.optBoolean("ok") && r.optBoolean("refused")) return McpResults.failed(r.optString("error")).put("refused", true)
            // the board reboots and its USB device goes away; give it time, then reopen the link
            var err: String? = null
            for (i in 1..3) { Thread.sleep(if (i == 1) 4000L else 4000L); err = try { h.connectBackend(null); null } catch (e: Exception) { e.message ?: e.javaClass.simpleName }; if (err == null) break }
            val d = linkJson(ctx, h).put("method", "M997").put("reconnected", err == null)
                .put("note", "M997 reboots the board (an SKR bootloader also flashes firmware.bin from its SD card, if one is there); heaters off, homing lost")
            return if (err == null) McpResults.ok(d) else McpResults.failed("M997 was sent but the board did not come back: $err; check the USB permission dialog on the phone, then connection action=connect").put("data", d)
        }
        try { ctl.resetBoard() }
        catch (e: SafetyLockException) { return McpResults.failed(e.message ?: "safety lock").put("refused", true) }
        catch (e: BusyException) { return McpResults.failed(e.message ?: "refused").put("refused", true) }
        Thread.sleep(2500)
        return McpResults.ok(linkJson(ctx, h).put("method", "DTR pulse").put("note", "the board rebooted (DTR pulse; the link stays open): heaters off, homing lost; wait for the boot messages to stop before printing"))
    }

    /** The link and, when it is down, a plain reason and what to check. */
    private fun linkJson(ctx: ToolContext, h: PrinterService): JSONObject {
        val ctl = ctx.ctl()
        val c = ctl.connection()
        val st = ctl.connState
        val err = ctl.connError?.let { DiagLog.redact(it) }
        val backend = h.settings.backend
        val svc = try { h.serviceInfo() } catch (_: Exception) { JSONObject() }
        val usb = svc.optJSONObject("usb_detected")
        val perm = svc.opt("usb_permission")
        val up = st == "connected" && c?.isOpen == true
        val p = ctl.profile
        val checks = ArrayList<String>()
        val reason: String = when {
            up && ctl.halted -> {
                if (p?.isKlipper == true) { checks.add("send_gcode FIRMWARE_RESTART (confirm: true), or connection action=reset_board"); "the link is open but klippy reported a fault: ${p.klipper?.optString("state_message") ?: "shutdown"}" }
                else { checks.add("read get_log level=warn for the error (thermal runaway, MINTEMP ...)"); checks.add("fix the cause, then connection action=reset_board (CH340) or power-cycle the printer"); "the link is open but the printer halted (kill)" }
            }
            up && p?.isKlipper == true && p.klipperState != "ready" -> { checks.add("send_gcode FIRMWARE_RESTART (confirm: true)"); "klippy is ${p.klipperState}: ${p.klipper?.optString("state_message")}" }
            up -> "connected"
            st == "connecting" -> "connecting now: wait a few seconds"
            st == "disconnected" && err == null -> { checks.add("connection action=connect"); "disconnected on purpose (nothing is wrong with the cable)" }
            backend == "real" && usb == null -> { checks += listOf("the USB cable and the OTG adapter between the phone and the printer", "that the printer is switched on (a board powered only by USB may not answer)", "a different cable: many are charge-only"); "no printer board is visible on the phone's USB port" }
            backend == "real" && perm == false -> { checks.add("accept the USB permission dialog on the phone (tick 'always'), then connection action=connect"); "the board is plugged in but Android has not given the app permission to use it" }
            err?.contains("permission", true) == true -> { checks.add("accept the USB permission dialog on the phone, then connection action=connect"); "Android has not given the app USB permission yet" }
            err?.contains("lost", true) == true || err?.contains("detached", true) == true -> { checks += listOf("whether the cable was pulled or the printer lost power", "get_log grep=USB for the failure", "connection action=connect once it is plugged in again"); "the link dropped: $err" }
            err?.contains("klippy", true) == true -> { checks += listOf("get_log source=klippy for klippy's own error", "connection action=connect"); "klippy did not start: $err" }
            err != null -> { checks += listOf("get_log level=warn", "connection action=connect"); "the last connect failed: $err" }
            else -> { checks.add("connection action=connect"); "not connected" }
        }
        val lastUsb = DiagLog.usbErrors().lastOrNull()
        return JSONObject().put("link_up", up && !ctl.halted).put("state", st).put("backend", c?.kind ?: backend).put("error", err ?: JSONObject.NULL)
            .put("firmware", if (p == null) JSONObject.NULL else if (p.isKlipper) "klipper" else p.board.kind).put("halted", ctl.halted)
            .put("klippy_state", p?.takeIf { it.isKlipper }?.klipperState ?: JSONObject.NULL)
            .put("usb_detected", usb?.let { JSONObject().put("name", it.opt("name")).put("transport", it.opt("transport")).put("firmware_hint", it.opt("firmware_hint")) } ?: JSONObject.NULL)
            .put("usb_permission", perm ?: JSONObject.NULL)
            .put("reason", reason).put("check", JSONArray(checks))
            .put("last_usb_failure", lastUsb?.let { JSONObject().put("at", it.at).put("message", DiagLog.redact(it.msg)) } ?: JSONObject.NULL)
    }

    // ------------------------------------------------------------------ config

    /** What set_config may change; everything else is read-only over MCP. */
    private val SETTABLE = listOf("keep_awake", "auto_connect", "idle_temp_poll", "idle_shutdown_s", "notify_on_cancel", "notify_on_soak", "notify_disconnect",
        "disconnect_debounce_s", "disconnect_idle_notice_s", "disconnect_followup_s", "phone_alerts", "phone_alert_battery_pct", "phone_alert_slow_ms", "telegram_enabled",
        "pause_park_enabled", "pause_park_x", "pause_park_y", "pause_z_raise_mm", "pause_retract_mm", "pause_extra_purge_mm", "pause_nozzle_standby_s")

    private val REFUSED_WHY = mapOf(
        "real_safety_lock" to "the real-printer safety lock is switched by a person in the app's Settings, never over MCP",
        "nozzle_max_c" to "the heater limits are set by a person for this hotend (app Settings or POST /api/config), deliberately not over MCP",
        "bed_max_c" to "the heater limits are set by a person (app Settings or POST /api/config), deliberately not over MCP",
        "backend" to "switching the backend replaces the printer link: a person does it in the app or with POST /api/connection",
        "api_token" to "a secret: never read or written over MCP", "telegram_token" to "a secret: never read or written over MCP",
        "godaddy_credentials" to "a secret: never read or written over MCP", "telegram_chat_id" to "private: changed in the app or with POST /api/config/telegram",
        "telegram_base_url" to "would redirect the notifications: changed in the app or with POST /api/config/telegram",
        "acme_email" to "private: changed in the app", "http_port" to "a mistake would lock everyone out: changed in the app",
        "http_enabled" to "a mistake would lock everyone out: changed in the app", "http_bind" to "a mistake would lock everyone out: changed in the app",
        "tls_enabled" to "a mistake would lock everyone out: changed in the app", "https_port" to "a mistake would lock everyone out: changed in the app",
        "restrict_to_tailnet" to "a mistake would lock everyone out: changed in the app or with POST /api/config (it refuses a change that blocks the caller)",
        "allowed_cidrs" to "a mistake would lock everyone out: changed in the app or with POST /api/config (it refuses a change that blocks the caller)",
    )

    private fun configView(st: AppSettings): JSONObject {
        val o = JSONObject().put("backend", st.backend).put("auto_connect", st.autoConnect).put("keep_awake", st.keepAwake)
            .put("real_safety_lock", st.realSafetyLock).put("real_settle_ms", st.realSettleMs).put("idle_temp_poll", st.idleTempPoll).put("idle_shutdown_s", st.idleShutdownS)
            .put("nozzle_max_c", st.nozzleMaxC).put("bed_max_c", st.bedMaxC)
            .put("http_enabled", st.httpEnabled).put("http_port", st.httpPort).put("http_bind", st.httpBind).put("tls_enabled", st.tlsEnabled).put("https_port", st.httpsPort)
            .put("tls_domain", st.tlsDomain).put("acme_directory", st.acmeDirectory)
            .put("restrict_to_tailnet", st.restrictToTailnet).put("allowed_cidrs", JSONArray(st.allowedCidrs))
            .put("telegram_enabled", st.telegramEnabled)
            .put("api_token_set", st.apiToken.isNotEmpty()).put("telegram_token_set", st.telegramToken.isNotEmpty()).put("telegram_chat_id_set", st.telegramChatId.isNotEmpty())
            .put("godaddy_credentials_set", st.secrets.has(com.javcabr.printerbridge.service.SecretStore.GODADDY)).put("acme_email_set", st.acmeEmail.isNotEmpty())
        val n = st.notificationsJson(); for (k in n.keys()) o.put(k, n.get(k))
        val pz = st.pauseJson(); for (k in pz.keys()) o.put(k, pz.get(k))
        return o
    }

    private fun getConfig(a: JSONObject): JSONObject {
        val st = host().settings
        val view = configView(st)
        val key = a.optString("key").trim().takeIf { a.has("key") && !a.isNull("key") && it.isNotEmpty() }
        if (key != null) {
            if (!view.has(key)) return McpResults.failed(if (key in REFUSED_WHY) "$key is not readable over MCP: ${REFUSED_WHY[key]}" else "unknown or unlisted setting \"$key\"; get_config without key lists them")
            return McpResults.ok(JSONObject().put("key", key).put("value", view.get(key)).put("settable", key in SETTABLE).put("why_not", if (key in SETTABLE) JSONObject.NULL else REFUSED_WHY[key] ?: "read-only over MCP"))
        }
        return McpResults.ok(JSONObject().put("settings", view).put("settable", JSONArray(SETTABLE))
            .put("note", "secrets are shown only as *_set booleans; settings not in `settable` are changed by a person in the app or with POST /api/config"))
    }

    private fun setConfig(a: JSONObject): JSONObject {
        val key = a.optString("key").trim()
        if (key.isEmpty()) throw fail("`key` is required")
        if (!a.has("value")) throw fail("`value` is required")
        if (key !in SETTABLE) return McpResults.failed("refused: $key cannot be changed over MCP: ${REFUSED_WHY[key] ?: "it is not on the allow-list (${SETTABLE.joinToString()})"}").put("refused", true)
        val h = host()
        val before = configView(h.settings).opt(key)
        try { h.settings.apply(JSONObject().put(key, a.get("value"))) }
        catch (e: Exception) { return McpResults.failed("$key: ${DiagLog.redact(e.message) .ifEmpty { "invalid value" }}").put("refused", true) }
        h.applyRuntimeSettings()
        val after = configView(h.settings).opt(key)
        DiagLog.record("I", "config", "set_config $key: $before -> $after")
        return McpResults.ok(JSONObject().put("key", key).put("previous", before ?: JSONObject.NULL).put("current", after ?: JSONObject.NULL))
    }

    // ------------------------------------------------------------------ tls_status

    private fun tlsStatus(): JSONObject {
        val t = host().tlsStatus()
        val email = t.opt("acme_email")
        t.remove("acme_email"); t.put("acme_email_set", email != null && email != JSONObject.NULL)
        val days = (t.opt("days_left") as? Number)?.toDouble()
        val enabled = t.optBoolean("enabled")
        val summary = when {
            !enabled -> "TLS is off (tls_enabled false): only plain HTTP is served"
            !t.optBoolean("https_running") -> "TLS is on but the HTTPS listener is not running: ${t.opt("https_error")}"
            days == null -> "HTTPS runs but the certificate could not be read"
            days < 0 -> "the certificate EXPIRED ${fmt(-days)} days ago"
            else -> "HTTPS runs with a ${t.optString("source")} certificate for ${t.opt("subject")}, ${fmt(Math.floor(days))} days left" +
                (t.opt("renewal_due")?.takeIf { it != JSONObject.NULL }?.let { "; renewal due: $it" } ?: "")
        }
        val last = (t.opt("last_renewal") as? Number)?.toLong()
        t.put("days_left", days?.let { Math.round(it * 10) / 10.0 } ?: JSONObject.NULL)
            .put("last_renewal_iso", last?.let { java.time.Instant.ofEpochMilli(it).toString() } ?: JSONObject.NULL)
            .put("summary", summary)
        // last_error and the issuance steps are redacted already; once more for any secret the app holds now
        t.opt("last_error")?.takeIf { it is String }?.let { t.put("last_error", DiagLog.redact(it as String)) }
        return McpResults.ok(JSONObject(DiagLog.redact(t.toString())))
    }
}
