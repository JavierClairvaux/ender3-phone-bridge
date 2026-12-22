package com.javcabr.printerbridge.server.mcp

import com.javcabr.printerbridge.printer.Bounded
import com.javcabr.printerbridge.printer.GcodeFileInfo
import com.javcabr.printerbridge.printer.MachineBackend
import com.javcabr.printerbridge.printer.PrinterController
import com.javcabr.printerbridge.printer.opt0
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.Fail
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.fail
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.flag
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.fmt
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.guarded
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.homedNow
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.moveImpl
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.num
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Batch 5: print safety, files and monitoring. The same tools and result shapes on Marlin and on Klipper.
 *
 *  | tool | Marlin | Klipper (klippy in the app) |
 *  |---|---|---|
 *  | preflight_check | M503 offsets and mesh, `probe_point` + `mesh_verify` (step count) | klippy's objects, `probe_point` (PROBE); mesh_verify does not exist there |
 *  | safe_stop | job cancel (M410 quickstop first), M104/M140 S0, M107, lift, M84 | job cancel (no planner flush exists short of M112), the same plus TURN_OFF_HEATERS |
 *  | job_health, file_info, upload_file, delete_file, get_temp_history | the app's own job, files and temperature log: no firmware difference |
 *
 * The app streams every print itself on both firmwares (klippy gets the lines over its G-code port), so pause, resume and cancel are the app's,
 * not klippy's PAUSE / RESUME / CANCEL_PRINT macros. Every command goes through [FoundationTools.sendOne] (job guard, safety lock, Klipper not ready).
 */
object PrintSafetyTools : ToolGroup {
    private const val DRIFT_FAIL_MM = 0.15
    private const val ABSOLUTE_MESH_MM = 1.0
    private const val DEFAULT_LIFT_MM = 10.0
    private const val MAX_CONTENT_BYTES = 900_000
    private val W = Schema.num("How long the call waits before it returns a running operation to poll with get_operation (default 60, at most 90)")

    override fun tools(ctx: ToolContext): List<McpTool> = listOf(
        McpTool("preflight_check",
            "Check, before start_print, that a print can start safely; pass or fail with reasons, nothing printed. Checks: connected (and klippy ready), no print job or operation running, the real-printer safety lock, the file (exists, commands, temperatures within the heater limits, " +
                "bounds inside the soft limits, homes, heats before extruding, its leveling commands and macro calls), the hotend fan (Klipper: a [heater_fan]; Marlin cannot report it), homed or the file homes, leveling state, " +
                "the STALE-MESH GUARD (skipped when the file builds a fresh mesh): a mesh that holds absolute heights (mean above 1 mm) fails; offsets changed since this mesh was first seen fail (Marlin M206 Z / M851 Z, Klipper the probe z_offset; the first check of a mesh records it); " +
                "a probe at the mesh centre compared with the mesh there (drift above 0.15 mm fails; with `probe` true, or by default when the printer is homed, has a probe and nothing blocks motion); on Marlin also mesh_verify (Z step count). " +
                "Offsets not saved (Marlin: changed since the printer connected and maybe not stored with M500; Klipper: save_config_pending, a session-only SET_GCODE_OFFSET) and a low phone battery are warnings. " +
                "Probing moves the head (lift to Z5 first) and can outlive the call: the check then reports the running operation. Read-only otherwise.",
            Schema.obj("file" to Schema.str("File name as shown by list_files (optional: without it the file checks are skipped)"),
                "probe" to Schema.bool("Probe the mesh centre to measure drift (default: when the printer is homed, has a probe and nothing blocks motion; false = no motion)"), "wait_s" to W)) { a -> guarded { preflight(ctx, a) } },
        McpTool("safe_stop",
            "Stop everything safely, whatever is running; idempotent and safe when nothing runs. Cancels a heat hold, waits for a running firmware command to end (it cannot be interrupted), cancels a print job and waits until it has ended " +
                "(Marlin: M410 empties the planner first; Klipper has no planner flush short of M112, so its queued moves, about a second, finish), lifts the head `lift_mm` (default 10, clamped to Z max; a job is lifted before the motors go off, " +
                "otherwise only when the head is below `lift_mm` and the printer is homed), then heaters off (M104 S0, M140 S0; Klipper also TURN_OFF_HEATERS), part fan off (M107) and motors off (M84). Reports what is still hot. " +
                "A firmware heat wait in the print delays the stop until it ends (said plainly in `firmware_wait`); the call then returns a running operation. While klippy is shut down or Marlin halted the firmware has already cut the heaters: nothing is sent.",
            Schema.obj("reason" to Schema.str("Why (kept in the result and the log)"), "lift_mm" to Schema.num("How far to lift (mm, default 10, 0 = no lift)"), "wait_s" to W)) { a -> guarded { safeStop(ctx, a) } },
        McpTool("job_health",
            "How the current (or last) print job is going: state, progress, the rate over a short sample (`sample_s`, default 2), resends, pauses, stalls (a command in flight for over 30 s that is not a firmware wait), " +
                "a firmware wait in progress, link errors from the app log during the job (resends, M105 pokes, write failures, a retried first write, a lost link), temperature stability since each heater reached its target (max and mean deviation over the last 5 minutes), " +
                "and the last lines sent. With `job_id` of an earlier job: its stored summary from the history. Read-only; the same on both firmwares (klippy never asks for a resend).",
            Schema.obj("job_id" to Schema.str("A job id (default: the current or last job)"), "sample_s" to Schema.num("Seconds to watch progress (0 to 10, default 2)"))) { a -> guarded { jobHealth(ctx, a) } },
        McpTool("file_info",
            "What a G-code file in the app's folder says about itself, without running it: slicer and flavor, estimated time, filament (mm, g, cm3), layer height and layer count, the temperatures it sets (first and maximum, and from macro arguments such as PRINT_START BED=60), " +
                "the XY/Z bounds of its extruding moves, and its start code: whether it homes (G28), its leveling commands (M420, G29, BED_MESH_CALIBRATE / BED_MESH_PROFILE LOAD) with a summary, whether it waits for the heaters before extruding, and macro calls (their contents are in printer.cfg and not checked). " +
                "Values the file does not state are null.",
            Schema.obj("file" to Schema.str("File name as shown by list_files"), required = listOf("file"))) { a -> guarded { fileInfo(ctx, a) } },
        McpTool("upload_file",
            "Store a G-code file in the app's folder (the MCP twin of PUT /api/files/<name>): `content` as text, or base64 with `encoding: base64`. At most about 900 kB per call (use PUT /api/files for bigger files). " +
                "Replaces a file of the same name unless `overwrite` is false; refused for the file a print job is using. Returns the size and SHA-256.",
            Schema.obj("name" to Schema.str("File name (no slashes)"), "content" to Schema.str("The file content"), "encoding" to Schema.str("text (default) or base64"),
                "overwrite" to Schema.bool("Replace an existing file (default true)"), required = listOf("name", "content"))) { a -> guarded { uploadFile(ctx, a) } },
        McpTool("delete_file",
            "Delete a G-code file from the app's folder (the MCP twin of DELETE /api/files/<name>). Refused for the file a print job is using.",
            Schema.obj("name" to Schema.str("File name as shown by list_files"), required = listOf("name"))) { a -> guarded { deleteFile(ctx, a) } },
        McpTool("get_temp_history",
            "The temperature log the app keeps (what GET /api/temps has): samples [t_ms, hotend, hotend_target, bed, bed_target], one every 2 s or more when a temperature report arrives, the last 900 (about 30 minutes). " +
                "`minutes` (default 10, at most 60) limits how far back; `max_points` (default 300) thins it out evenly. Adds min, max and last per heater. When idle polling is off and nothing asks for temperatures, the log has gaps.",
            Schema.obj("minutes" to Schema.num("How far back (default 10, at most 60)"), "max_points" to Schema.int("At most this many samples (default 300, 10 to 900)"))) { a -> guarded { tempHistory(ctx, a) } },
    )

    // ------------------------------------------------------------------ helpers

    private fun ctlOf(ctx: ToolContext): PrinterController = ctx.ctl()
    private fun r4(v: Double) = Math.round(v * 1e4) / 1e4
    private fun nul(v: Any?): Any = v ?: JSONObject.NULL
    private fun dnum(o: JSONObject?, k: String): Double? = (o?.opt0(k) as? Number)?.toDouble()

    /** The file a print job is using right now (null when no job is active). */
    private fun activeJobFile(ctl: PrinterController): String? = ctl.statusJson().optJSONObject("job")?.takeIf { it.optString("state") in setOf("queued", "printing", "pausing", "paused", "resuming") }?.optString("file")

    private fun existingFile(ctx: ToolContext, name: String): File {
        val f = try { ctx.ctl().safeFile(name) } catch (e: IllegalArgumentException) { throw fail(e.message ?: "bad file name") }
        if (!f.isFile) throw fail("no such file: $name (list_files shows the files)")
        return f
    }

    // ------------------------------------------------------------------ files

    private fun fileInfo(ctx: ToolContext, a: JSONObject): JSONObject {
        val name = a.optString("file").ifBlank { throw fail("give `file`") }
        val info = GcodeFileInfo.read(existingFile(ctx, name))
        val warnings = ArrayList<String>()
        if (info.optInt("commands") == 0) warnings.add("the file has no G-code commands")
        if (info.optJSONObject("start")?.optJSONArray("macros")?.length() ?: 0 > 0) warnings.add("the start code calls macros (${macroNames(info)}): what they do is in printer.cfg, not in the file")
        return McpResults.ok(info, warnings)
    }

    private fun macroNames(info: JSONObject): String {
        val m = info.optJSONObject("start")?.optJSONArray("macros") ?: return ""
        return (0 until m.length()).joinToString { m.getJSONObject(it).optString("name") }
    }

    private fun uploadFile(ctx: ToolContext, a: JSONObject): JSONObject {
        val name = a.optString("name").ifBlank { throw fail("give `name`") }
        if (!a.has("content") || a.isNull("content")) throw fail("give `content`")
        val enc = a.optString("encoding", "text").lowercase().ifEmpty { "text" }
        val bytes = when (enc) {
            "text" -> a.getString("content").toByteArray(Charsets.UTF_8)
            "base64" -> try { Base64.getMimeDecoder().decode(a.getString("content")) } catch (e: IllegalArgumentException) { throw fail("`content` is not valid base64: ${e.message}") }
            else -> throw fail("`encoding` is text or base64")
        }
        if (bytes.isEmpty()) throw fail("`content` is empty")
        if (bytes.size > MAX_CONTENT_BYTES) throw fail("${bytes.size} bytes is more than one MCP call carries (at most $MAX_CONTENT_BYTES): upload it with PUT /api/files/<name>")
        val ctl = ctlOf(ctx)
        val f = try { ctl.safeFile(name) } catch (e: IllegalArgumentException) { throw fail(e.message ?: "bad file name") }
        if (activeJobFile(ctl) == name) throw fail("refused: $name is being printed; upload under another name", true)
        val existed = f.isFile
        if (existed && !flag(a, "overwrite", true)) throw fail("$name exists and `overwrite` is false: nothing written", true)
        val tmp = File(f.path + ".part")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(f)) { tmp.delete(); throw fail("could not store $name (rename failed)") }
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return McpResults.ok(JSONObject().put("saved", name).put("bytes", bytes.size).put("replaced", existed).put("sha256", sha).put("encoding", enc))
    }

    private fun deleteFile(ctx: ToolContext, a: JSONObject): JSONObject {
        val name = a.optString("name").ifBlank { throw fail("give `name`") }
        val f = existingFile(ctx, name)
        if (activeJobFile(ctx.ctl()) == name) throw fail("refused: $name is being printed", true)
        if (!f.delete()) throw fail("could not delete $name")
        return McpResults.ok(JSONObject().put("deleted", name))
    }

    // ------------------------------------------------------------------ temperature history

    private fun tempHistory(ctx: ToolContext, a: JSONObject): JSONObject {
        val minutes = (num(a, "minutes") ?: 10.0).also { if (it <= 0 || it > 60) throw fail("`minutes` must be above 0 and at most 60") }
        val maxPts = (num(a, "max_points") ?: 300.0).toInt().also { if (it < 10 || it > 900) throw fail("`max_points` must be between 10 and 900") }
        val ctl = ctlOf(ctx)
        val all = ctl.tempHistoryJson()
        val since = System.currentTimeMillis() - (minutes * 60_000).toLong()
        val rows = (0 until all.length()).map { all.getJSONArray(it) }.filter { it.getDouble(0) >= since }
        val stride = maxOf(1, (rows.size + maxPts - 1) / maxPts)
        val out = JSONArray()
        rows.forEachIndexed { i, r -> if (i % stride == 0 || i == rows.size - 1) out.put(r) }
        fun stats(idx: Int) = if (rows.isEmpty()) JSONObject.NULL else JSONObject().put("min", r4(rows.minOf { it.getDouble(idx) })).put("max", r4(rows.maxOf { it.getDouble(idx) })).put("last", r4(rows.last().getDouble(idx)))
            .put("last_target", r4(rows.last().getDouble(idx + 1)))
        val warnings = ArrayList<String>()
        if (rows.isEmpty()) warnings.add("no samples in the last ${fmt(minutes)} min: the log fills only when temperature reports arrive (idle polling, a print, check_temps)")
        return McpResults.ok(JSONObject().put("current", ctl.tempsJson()).put("history", out).put("history_format", "[t_ms, hotend, hotend_target, bed, bed_target]")
            .put("samples_in_window", rows.size).put("returned", out.length()).put("stride", stride).put("minutes", minutes)
            .put("oldest_at", if (rows.isEmpty()) JSONObject.NULL else rows.first().getLong(0))
            .put("hotend", stats(1)).put("bed", stats(3))
            .put("log_limits", "one sample per 2 s at most, the last 900 kept (about 30 minutes)"), warnings)
    }

    // ------------------------------------------------------------------ job_health

    private val LINK_ERRORS = listOf("resending line", "poking with M105", "connection lost", "write failed", "not responding", "first write failed")

    private fun jobHealth(ctx: ToolContext, a: JSONObject): JSONObject {
        val ctl = ctlOf(ctx)
        val want = a.optString("job_id").ifBlank { null }
        val sampleS = (num(a, "sample_s") ?: 2.0).also { if (it < 0 || it > 10) throw fail("`sample_s` must be between 0 and 10") }
        var j = ctl.statusJson().optJSONObject("job")
        if (want != null && j?.optString("id") != want) {
            val h = ctl.history(200)
            val past = (0 until h.length()).map { h.getJSONObject(it) }.firstOrNull { it.optString("id") == want } ?: throw fail("no job with id $want in the current job or the history (list_print_history)")
            return McpResults.ok(JSONObject().put("live", false).put("job", past).put("resends", past.optInt("resends")).put("pauses", past.optInt("pauses"))
                .put("error", past.opt("error") ?: JSONObject.NULL).put("first_write_retry", past.opt("first_write_retry") ?: JSONObject.NULL)
                .put("verdict", if (past.optString("state") == "done") "finished" else "ended ${past.optString("state")}${past.optString("error").takeIf { it.isNotEmpty() && it != "null" }?.let { ": $it" } ?: ""}"),
                listOf("an earlier job: only its stored summary is kept (no temperatures, no last lines)"))
        }
        if (j == null) throw fail("no job has run since the app started (list_print_history shows earlier ones)")
        val warnings = ArrayList<String>()
        val issues = ArrayList<String>()
        var rate: Any = JSONObject.NULL
        if (j.optString("state") == "printing" && sampleS > 0) {
            val d0 = j.optInt("lines_done"); val t0 = System.currentTimeMillis()
            Thread.sleep((sampleS * 1000).toLong())
            j = ctl.statusJson().optJSONObject("job") ?: j
            val dt = (System.currentTimeMillis() - t0) / 1000.0
            if (j.optString("id") == want ?: j.optString("id")) rate = r4((j.optInt("lines_done") - d0) / dt)
        }
        val active = j.optString("state") in setOf("queued", "printing", "pausing", "paused", "resuming")
        val inFlight = j.opt0("in_flight") as? String
        val inFlightS = (j.opt0("in_flight_s") as? Number)?.toLong() ?: 0L
        val word = inFlight?.trim()?.substringBefore(' ')?.uppercase()
        val fwWait = word in setOf("M109", "M190", "M400", "M116", "G4", "G28", "G29", "TEMPERATURE_WAIT")
        val stalled = active && inFlight != null && !fwWait && inFlightS > 30
        if (stalled) issues.add("stalled: '$inFlight' has had no ok for $inFlightS s")
        if (active && j.optString("state") == "printing" && rate == 0.0 && inFlight != null && !fwWait) issues.add("no progress during the ${fmt(sampleS)} s sample")
        // link errors from the app log during this job (the log keeps the last 100 lines)
        val queuedAt = j.optLong("queued_at")
        val log = ctl.recentLog()
        val linkLines = JSONArray(); var resendLines = 0; var pokes = 0
        for (i in 0 until log.length()) {
            val l = log.getString(i)
            val ts = l.substringBefore(' ').toLongOrNull() ?: continue
            if (ts < queuedAt) continue
            if (LINK_ERRORS.any { l.contains(it, true) }) { linkLines.put(com.javcabr.printerbridge.service.DiagLog.redact(l)); if (l.contains("resending line")) resendLines++; if (l.contains("poking")) pokes++ }
        }
        if (j.optInt("resends") > 0) issues.add("${j.optInt("resends")} resends (line noise on the link)")
        if (pokes > 0) issues.add("$pokes M105 pokes (the printer went quiet)")
        j.opt0("first_write_retry")?.let { issues.add(it.toString()) }
        if (j.optString("state") == "error") issues.add("the job ended in error: ${j.optString("error")}")
        val temps = stability(ctl, j)
        temps.optJSONObject("hotend")?.takeIf { it.opt("stable") == false }?.let { issues.add("nozzle temperature unstable (max deviation ${it.opt("max_dev")} C)") }
        temps.optJSONObject("bed")?.takeIf { it.opt("stable") == false }?.let { issues.add("bed temperature unstable (max deviation ${it.opt("max_dev")} C)") }
        if (ctl.profile?.isKlipper == true) warnings.add("klippy reads the lines over its G-code port without line numbers being checked: resends do not happen on Klipper")
        val d = JSONObject().put("live", true).put("job", j).put("state", j.optString("state")).put("progress_pct", j.opt("progress_pct"))
            .put("lines_per_s", rate).put("sample_s", sampleS)
            .put("resends", j.optInt("resends")).put("pauses", j.optInt("pauses"))
            .put("in_flight", nul(inFlight)).put("in_flight_s", if (inFlight != null) inFlightS else JSONObject.NULL)
            .put("firmware_wait", if (fwWait && active) JSONObject().put("command", inFlight).put("since_s", inFlightS).put("note", "the firmware answers only when it ends; that is not a stall") else JSONObject.NULL)
            .put("stalled", stalled)
            .put("link", JSONObject().put("errors_in_log", linkLines.length()).put("resend_lines", resendLines).put("pokes", pokes).put("lines", linkLines)
                .put("first_write_retry", j.opt("first_write_retry") ?: JSONObject.NULL).put("note", "from the app log, which keeps its last 100 lines"))
            .put("temperatures", temps)
            .put("last_lines_sent", ctl.jobRecentLines(8)).put("last_line_received", nul(ctl.lastLineRx))
            .put("issues", JSONArray(issues))
            .put("verdict", when { issues.isEmpty() && active -> "healthy"; issues.isEmpty() -> "ended ${j.optString("state")}, no problems seen"; else -> issues.joinToString("; ") })
        return McpResults.ok(d, warnings)
    }

    /** Max and mean deviation from the target over the last 5 minutes of the job, counted from when each heater first reached its target. */
    private fun stability(ctl: PrinterController, j: JSONObject): JSONObject {
        val start = j.optLong("started_at", 0L).takeIf { it > 0 } ?: j.optLong("queued_at")
        val end = (j.opt0("ended_at") as? Number)?.toLong() ?: System.currentTimeMillis()
        val h = ctl.tempHistoryJson()
        val rows = (0 until h.length()).map { h.getJSONArray(it) }.filter { it.getDouble(0) >= start && it.getDouble(0) <= end }
        fun one(ti: Int, band: Double, limit: Double): Any {
            var reached = false
            val dev = ArrayList<Double>()
            for (r in rows) {
                val t = r.getDouble(ti); val target = r.getDouble(ti + 1)
                if (target <= 0) { reached = false; continue }
                if (!reached && abs(t - target) <= band) reached = true
                if (reached && r.getDouble(0) >= end - 300_000) dev.add(t - target)
            }
            if (dev.isEmpty()) return JSONObject().put("samples", 0).put("stable", JSONObject.NULL).put("note", "no samples at target during the job yet")
            val mx = dev.maxOf { abs(it) }
            return JSONObject().put("samples", dev.size).put("max_dev", r4(mx)).put("mean_dev", r4(dev.average())).put("std_dev", r4(sqrt(dev.sumOf { (it - dev.average()) * (it - dev.average()) } / dev.size)))
                .put("limit", limit).put("stable", mx <= limit)
        }
        return JSONObject().put("hotend", one(1, 2.0, 5.0)).put("bed", one(3, 1.5, 3.0)).put("window", "the last 5 minutes of the job, after each heater reached its target")
    }

    // ------------------------------------------------------------------ safe_stop

    private fun safeStop(ctx: ToolContext, a: JSONObject): JSONObject {
        val reason = a.optString("reason").ifBlank { "safe_stop" }
        val liftMm = (num(a, "lift_mm") ?: DEFAULT_LIFT_MM).also { if (it < 0 || it > 50) throw fail("`lift_mm` must be between 0 and 50") }
        val ctl = ctlOf(ctx)
        val c = ctl.connection()
        val p = ctl.profile
        if (c == null || !c.isOpen || p == null) return McpResults.ok(JSONObject().put("stopped", false).put("reason", reason).put("connected", false).put("connection_state", ctl.connState)
            .put("heater_cutoff_if_host_lost", ctl.heaterCutoffJson()), listOf("the printer is not connected: nothing can be sent. A board that lost its host: ${ctl.heaterCutoffJson().optString("note")}"))
        if (ctl.halted || (p.isKlipper && ctl.refreshKlipperProfile()?.klipperState != "ready")) {
            return McpResults.ok(JSONObject().put("stopped", true).put("reason", reason).put("sent", JSONArray()).put("firmware_stopped", true)
                .put("note", if (p.isKlipper) "klippy is not ready (state ${p.klipperState}): its shutdown already switched the heaters off; nothing was sent" else "the printer is halted (kill()): the firmware switched the heaters off; nothing was sent")
                .put("temps", ctl.tempsJson()))
        }
        val waitMs = FoundationTools.waitMs(a)
        val outcome = ctl.runBounded("safe_stop", "safe_stop: $reason", registerAtStart = false, waitMs = waitMs) { token -> guarded { safeStopBody(ctx, token, reason, liftMm) } }
        return when (outcome) {
            is Bounded.Finished -> outcome.result ?: McpResults.failed(outcome.error?.message ?: "failed")
            is Bounded.Running -> {
                val j = ctl.statusJson().optJSONObject("job")
                McpResults.ok(JSONObject().put("running", true).put("operation", outcome.op.json()).put("job", j ?: JSONObject.NULL),
                    listOf("still stopping after ${waitMs / 1000} s (a firmware wait or command has to end first: it cannot be interrupted; send_gcode M112 is the emergency stop). " +
                        "It carries on: get_operation job_id=${outcome.op.id} has the result when it ends."))
            }
        }
    }

    private fun safeStopBody(ctx: ToolContext, token: com.javcabr.printerbridge.printer.OpToken, reason: String, liftMm: Double): JSONObject {
        val ctl = ctlOf(ctx)
        val warnings = ArrayList<String>()
        val sent = JSONArray()
        val d = JSONObject().put("reason", reason)
        // 1. heat holds (watchers) would fight the heaters-off: stop them first
        val holds = JSONArray()
        for (o in ctl.operations.running().filter { it.kind == "hold_temperature" }) { o.cancel(); o.finished.await(20, java.util.concurrent.TimeUnit.SECONDS); holds.put(o.id) }
        d.put("holds_cancelled", holds)
        // 2. another operation that owns the printer (a firmware command, a probe): ask it to stop and wait for its end
        val other = ctl.operations.activeExclusive()?.takeIf { !ctl.operations.ownedByCaller(it) }
        if (other != null) {
            token.progress = JSONObject().put("phase", "waiting for ${other.title} to end")
            other.cancel()
            if (other.kind == "gcode") other.cancelNote = "a firmware command cannot be interrupted: safe_stop waits for its end, then switches everything off"
            d.put("operation_waited", JSONObject().put("job_id", other.id).put("title", other.title))
            while (other.state == "running") other.finished.await(1, java.util.concurrent.TimeUnit.SECONDS)
        } else d.put("operation_waited", JSONObject.NULL)
        // 3. the print job: cancel (the controller quickstops, lifts before the motors go off) and wait until it has ended
        val j0 = ctl.statusJson().optJSONObject("job")
        val jobWasActive = ctl.jobActive
        if (jobWasActive) {
            token.progress = JSONObject().put("phase", "cancelling the print job").put("job", j0?.optString("id"))
            val r = try { ctl.cancel(liftMm) } catch (e: IllegalStateException) { JSONObject().put("error", e.message) }
            if (r.opt("firmware_wait") is JSONObject) { d.put("firmware_wait", r.getJSONObject("firmware_wait")); token.progress = JSONObject().put("phase", "waiting for the firmware wait to end").put("firmware_wait", r.getJSONObject("firmware_wait")) }
            while (ctl.jobActive) Thread.sleep(200)
        }
        val j1 = ctl.statusJson().optJSONObject("job")
        d.put("job", if (j0 == null) JSONObject.NULL else JSONObject().put("id", j0.optString("id")).put("file", j0.optString("file")).put("was_active", jobWasActive)
            .put("state_before", j0.optString("state")).put("state_after", j1?.optString("state") ?: JSONObject.NULL).put("cancel_info", j1?.opt("cancel_info") ?: JSONObject.NULL))
        token.progress = JSONObject().put("phase", "switching off")
        // 4. heaters and fan off, a lift when no job did one, motors off
        val k = ctl.profile?.isKlipper == true
        val errors = ArrayList<String>()
        fun send(cmd: String): Boolean {
            val r = FoundationTools.sendOne(ctx, cmd)
            if (r.optBoolean("ok")) { sent.put(cmd); return true }
            errors.add("$cmd: ${r.optString("error", r.optString("reason"))}"); return false
        }
        val heatersOff = listOfNotNull("M104 S0", "M140 S0", if (k) "TURN_OFF_HEATERS" else null).map { send(it) }.all { it }
        val fanOff = send("M107")
        var lifted: Any = JSONObject.NULL
        val jobLift = j1?.optJSONObject("cancel_info")?.optJSONObject("lift")
        if (jobWasActive) lifted = jobLift ?: JSONObject().put("lifted", false).put("why", "the cancel did not report a lift")
        else if (liftMm > 0) {
            lifted = try {
                val m = ctl.machine ?: throw fail("no machine state")
                if (!homedNow(ctl, m)) JSONObject().put("lifted", false).put("why", "not homed: the position is unknown, no lift")
                else {
                    val cur = ctl.refreshPosition()
                    val z = if (cur.optBoolean("known")) cur.getDouble("z") else null
                    if (z == null) JSONObject().put("lifted", false).put("why", "no position from M114")
                    else if (z >= liftMm - 0.001) JSONObject().put("lifted", false).put("why", "already at Z${fmt(z)}, at or above ${fmt(liftMm)}").put("from_z", z)
                    else {
                        moveImpl(ctx, JSONObject().put("z", liftMm).put("safe", true), warnings); sent.put("lift to Z${fmt(liftMm)}")
                        JSONObject().put("lifted", true).put("from_z", z).put("to_z", liftMm)
                    }
                }
            } catch (e: Fail) { JSONObject().put("lifted", false).put("why", e.result.optString("error", e.result.optString("reason"))) }
        }
        val motorsOff = if (jobWasActive) (j1?.optString("state") == "cancelled") else send("M84")
        if (errors.isNotEmpty()) warnings.add("not accepted: ${errors.joinToString("; ")}")
        if (k && motorsOff) warnings.add("the motors are off: klippy forgot the homing, home before moving")
        val temps = try { ctl.checkTemps() } catch (_: Exception) { ctl.tempsJson() }
        val hot = JSONObject()
        dnum(temps, "hotend")?.takeIf { it > 50 }?.let { hot.put("nozzle", r4(it)) }
        dnum(temps, "bed")?.takeIf { it > 40 }?.let { hot.put("bed", r4(it)) }
        if (hot.length() > 0) warnings.add("still hot (cooling): ${hot.keys().asSequence().joinToString { "$it ${fmt(hot.getDouble(it))} C" }}")
        val targetsOff = (dnum(temps, "hotend_target") ?: 0.0) <= 0 && (dnum(temps, "bed_target") ?: 0.0) <= 0
        d.put("sent", sent).put("heaters_off", heatersOff && targetsOff).put("fan_off", fanOff).put("lift", lifted).put("steppers_off", motorsOff)
            .put("still_hot", hot).put("temps", temps).put("position", ctl.posJson()).put("stopped", heatersOff && targetsOff)
        return McpResults.ok(d, warnings)
    }

    // ------------------------------------------------------------------ preflight_check

    private class Checks {
        val list = JSONArray()
        fun add(name: String, status: String, detail: String, extra: JSONObject? = null) {
            val o = JSONObject().put("check", name).put("status", status).put("detail", detail)
            extra?.let { e -> e.keys().forEach { o.put(it, e.get(it)) } }
            list.put(o)
        }
        fun of(status: String) = (0 until list.length()).map { list.getJSONObject(it) }.filter { it.getString("status") == status }
    }

    private fun preflight(ctx: ToolContext, a: JSONObject): JSONObject {
        val ctl = ctlOf(ctx)
        val ck = Checks()
        val started = System.currentTimeMillis()
        val budgetMs = FoundationTools.waitMs(a)
        val fileName = a.optString("file").ifBlank { null }
        val probeArg: Boolean? = if (a.has("probe") && !a.isNull("probe")) a.optBoolean("probe") else null

        // connection
        val c = ctl.connection(); val p = ctl.profile
        if (c == null || !c.isOpen || p == null) {
            ck.add("connection", "fail", "the printer is not connected (state ${ctl.connState})")
            return verdict(ck, JSONObject().put("file", nul(fileName)), emptyList())
        }
        val k = p.isKlipper
        var motionOk = true
        if (ctl.halted) { ck.add("connection", "fail", "the printer is halted: power-cycle or FIRMWARE_RESTART and reconnect"); motionOk = false }
        else if (k && ctl.refreshKlipperProfile()?.klipperState != "ready") { ck.add("connection", "fail", "klippy is not ready (state ${p.klipperState})"); motionOk = false }
        else ck.add("connection", "pass", "connected (${if (k) "Klipper, klippy ready" else "Marlin"})")
        // job and operations
        if (ctl.jobActive) { ck.add("no_job", "fail", "a print job is ${ctl.currentJobState}"); motionOk = false }
        else ck.add("no_job", "pass", "no print job running")
        val opBusy = ctl.operationRefusal("preflight_check probing")
        if (opBusy != null) { ck.add("no_operation", "fail", opBusy.message ?: "an operation is running"); motionOk = false }
        if (!c.allowsMotion()) { ck.add("safety_lock", "fail", "the real-printer safety lock is ON: the print would be refused at its first move"); motionOk = false }
        else ck.add("safety_lock", "pass", "safety lock off")

        val m = ctl.machine
        val warnings = ArrayList<String>()
        // file
        var info: JSONObject? = null
        if (fileName != null) {
            val f = try { ctl.safeFile(fileName) } catch (e: IllegalArgumentException) { null }
            if (f == null || !f.isFile) ck.add("file", "fail", "no such file: $fileName")
            else {
                info = GcodeFileInfo.read(f)
                if (info.optInt("commands") == 0) ck.add("file", "fail", "the file has no G-code commands")
                else ck.add("file", "pass", "${info.optInt("commands")} commands" + (info.opt0("estimated_time_s")?.let { ", about ${(it as Number).toLong() / 60} min" } ?: ""))
            }
        } else ck.add("file", "skip", "no `file` given: the file checks are skipped")
        val start = info?.optJSONObject("start")
        val temps = info?.optJSONObject("temperatures")
        val fileRebuildsMesh = start?.optString("leveling_summary") == "builds a fresh mesh"

        // temperatures in the file against the limits
        if (info != null && m != null) {
            val lim = m.heaterLimits()
            val hotMax = listOfNotNull(dnum(temps, "hotend_max"), dnum(temps, "macro_hotend_max")).maxOrNull()
            val bedMax = listOfNotNull(dnum(temps, "bed_max"), dnum(temps, "macro_bed_max")).maxOrNull()
            val nl = dnum(lim, "nozzle_max"); val bl = dnum(lim, "bed_max")
            val probs = ArrayList<String>()
            if (hotMax != null && nl != null && hotMax > nl) probs.add("nozzle ${fmt(hotMax)} C is above the limit ${fmt(nl)} C")
            if (bedMax != null && bl != null && bedMax > bl) probs.add("bed ${fmt(bedMax)} C is above the limit ${fmt(bl)} C")
            when {
                probs.isNotEmpty() -> ck.add("temperatures", "fail", probs.joinToString("; ") + " (${lim.optString("source")})")
                hotMax == null && bedMax == null -> ck.add("temperatures", "warn", "the file sets no temperatures itself" + if (start?.optJSONArray("macros")?.length() ?: 0 > 0) " (its macros may: ${macroNames(info)})" else "")
                (hotMax != null && nl == null) || (bedMax != null && bl == null) -> ck.add("temperatures", "warn", "a heater limit is unknown (${lim.optString("source")})")
                else -> ck.add("temperatures", "pass", "nozzle up to ${hotMax?.let { fmt(it) } ?: "-"} C, bed up to ${bedMax?.let { fmt(it) } ?: "-"} C, within ${nl?.let { fmt(it) }} / ${bl?.let { fmt(it) }} C")
            }
            // the hotend fan
            if ((hotMax ?: 0.0) > 50) {
                if (k) {
                    val fans = c.klipperStatus()?.optJSONArray("fans")
                    val has = fans != null && (0 until fans.length()).any { fans.getJSONObject(it).optString("kind") == "heater_fan" && fans.getJSONObject(it).opt("heater")?.toString()?.contains("extruder") != false }
                    if (has) ck.add("hotend_fan", "pass", "printer.cfg has a [heater_fan] for the extruder")
                    else ck.add("hotend_fan", "fail", if (fans == null) "klippy did not report its fans" else "printer.cfg has no [heater_fan] for the extruder: nothing cools the heatbreak")
                } else if (p.boardKey?.startsWith("skr-mini-e3-v3-btt") == true) ck.add("hotend_fan", "pass", "this board runs FAN1 by itself above 50 C (quirks registry; Marlin does not report it)")
                else ck.add("hotend_fan", "warn", "Marlin does not report the hotend fan: check that it spins when the nozzle heats")
            }
            // start code
            if (start != null) {
                if (!start.optBoolean("heats_before_extruding")) ck.add("start_heating", "warn", "the file extrudes before it waits for the nozzle (M109)" + if (start.optJSONArray("macros")?.length() ?: 0 > 0) "; its macros may heat (${macroNames(info)})" else "")
                else ck.add("start_heating", "pass", "waits for the nozzle before extruding")
                if (start.optJSONArray("macros")?.length() ?: 0 > 0) warnings.add("the start code calls macros (${macroNames(info)}): their contents are in printer.cfg and were not checked")
            }
            // bounds
            info.optJSONObject("bounds")?.let { b ->
                val sl = m.softLimits()
                val out = ArrayList<String>()
                fun chk(v: Double, key: String, low: Boolean) { val l = sl[key] ?: return; if (if (low) v < l - 0.5 else v > l + 0.5) out.add("${key.substringBefore('_').uppercase()} ${fmt(v)} beyond ${fmt(l)}") }
                chk(b.getDouble("x_min"), "x_min", true); chk(b.getDouble("x_max"), "x_max", false); chk(b.getDouble("y_min"), "y_min", true); chk(b.getDouble("y_max"), "y_max", false)
                if (sl.isEmpty()) ck.add("bounds", "warn", "the soft limits are unknown")
                else if (out.isEmpty()) ck.add("bounds", "pass", "extrusion X ${fmt(b.getDouble("x_min"))}..${fmt(b.getDouble("x_max"))}, Y ${fmt(b.getDouble("y_min"))}..${fmt(b.getDouble("y_max"))} inside the soft limits")
                else ck.add("bounds", if (k) "fail" else "warn", out.joinToString("; ") + if (k) " (klippy stops the print with 'Move out of range')" else " (Marlin clamps to the soft limits: the print would be distorted)")
            }
        }

        // homed
        val homed = m?.let { try { homedNow(ctl, it) } catch (_: Exception) { ctl.homed } } ?: ctl.homed
        when {
            start?.optBoolean("homes") == true -> ck.add("homed", "pass", "the file homes (${start?.optString("home_command")})")
            homed -> ck.add("homed", if (info == null) "pass" else "warn", "the printer is homed" + if (info != null) " but the file does not home: it relies on the current position" else "")
            else -> ck.add("homed", "fail", "the printer is not homed" + if (info != null) " and the file does not home" else "")
        }

        // leveling and the mesh
        var mesh: JSONObject? = null
        var settings: JSONObject? = null
        if (m != null && p.hasCap("AUTOLEVEL")) {
            settings = try { m.settings() } catch (e: Exception) { warnings.add("could not read the settings: ${e.message}"); null }
            mesh = try { m.mesh(emptyList()) } catch (e: Exception) { warnings.add("could not read the mesh: ${e.message}"); null }
            val loaded = mesh?.optBoolean("loaded") == true
            val on = settings?.optJSONObject("leveling")?.opt0("on") as? Boolean
            val summary = start?.optString("leveling_summary")
            when {
                fileRebuildsMesh -> ck.add("leveling", "pass", "the file builds a fresh mesh")
                summary == "switches leveling off" -> ck.add("leveling", "warn", "the file switches leveling off")
                summary == "loads the stored mesh" && loaded -> ck.add("leveling", "pass", "the file loads the stored mesh")
                !loaded -> ck.add("leveling", "warn", "no mesh is loaded: the print runs without leveling" + if (k) " (BED_MESH_CALIBRATE, or leveling enable true for a stored profile)" else " (G29, or M420 S1 for a stored one)")
                on == false && !k -> ck.add("leveling", "warn", "leveling is OFF and the file does not switch it on (M420 S1); this printer's G28 turns it back on only on builds with RESTORE_LEVELING_AFTER_G28")
                else -> ck.add("leveling", "pass", "leveling is on${mesh?.opt0("profile")?.let { " (profile $it)" } ?: ""}")
            }
            if (fileRebuildsMesh) ck.add("stale_mesh", "pass", "the file builds a fresh mesh: the stored one is not used")
            else if (loaded && mesh != null) staleMeshChecks(ctx, ck, p.isKlipper, m, mesh, settings, warnings)
        } else ck.add("leveling", "skip", if (m == null) "no machine state" else "this printer has no automatic leveling")

        // the probe at the mesh centre and (Marlin) mesh_verify
        val meshLoaded = mesh?.optBoolean("loaded") == true
        val canProbe = motionOk && p.probePresent && homed && meshLoaded && !fileRebuildsMesh
        val doProbe = probeArg ?: canProbe
        if (doProbe && !canProbe) ck.add("probe_drift", "fail", "a probe was asked for but cannot run: " + listOfNotNull(
            if (!motionOk) "motion is blocked (see the failed checks)" else null, if (!p.probePresent) "no probe" else null, if (!homed) "not homed" else null,
            if (!meshLoaded) "no mesh loaded" else null, if (fileRebuildsMesh) "the file builds a fresh mesh" else null).joinToString(", "))
        else if (!doProbe) ck.add("probe_drift", "skip", if (probeArg == false) "probe: false (no motion)" else "not run: " + listOfNotNull(if (!p.probePresent) "no probe" else null,
            if (!homed) "not homed" else null, if (!meshLoaded) "no mesh loaded" else null, if (fileRebuildsMesh) "the file builds a fresh mesh" else null, if (!motionOk) "motion is blocked" else null).joinToString(", "))
        else if (m != null && mesh != null) probeDrift(ctx, ck, k, m, mesh, budgetMs - (System.currentTimeMillis() - started), warnings)
        if (doProbe && canProbe && !k && settings?.optJSONObject("leveling")?.opt0("on") == true) {
            val left = budgetMs - (System.currentTimeMillis() - started)
            val r = ProbeTools.tools(ctx).first { it.name == "mesh_verify" }.run(JSONObject().put("wait_s", maxOf(5.0, left / 1000.0))) as JSONObject
            val d = r.optJSONObject("data")
            when {
                d?.optBoolean("running") == true -> ck.add("mesh_verify", "warn", "still running as operation ${d.optJSONObject("operation")?.optString("job_id")}: read its result with get_operation")
                r.optBoolean("ok") -> ck.add("mesh_verify", if (d?.optBoolean("pass") == true) "pass" else "fail", d?.optString("verdict") ?: "")
                else -> ck.add("mesh_verify", "warn", "could not run: ${r.optString("error", r.optString("reason"))}")
            }
        }

        // offsets saved
        if (m != null) savedChecks(ck, ctl, p.isKlipper, m, settings)
        // the phone
        ctx.phone().optJSONObject("battery")?.let { b ->
            val lvl = (b.opt0("level_percent") as? Number)?.toInt(); val ch = b.opt0("charging") as? Boolean
            if (lvl != null && lvl < 30 && ch == false) ck.add("phone_battery", "warn", "the phone is at $lvl% and not charging: plug it in for a long print")
            else if (lvl != null) ck.add("phone_battery", "pass", "$lvl%${if (ch == true) ", charging" else ""}")
        }
        val data = JSONObject().put("file", nul(fileName)).put("file_info", info?.let { JSONObject().put("estimated_time_s", it.opt("estimated_time_s")).put("temperatures", it.opt("temperatures")).put("start", it.optJSONObject("start")?.let { s -> JSONObject(s.toString()).also { x -> x.remove("first_commands") } }).put("bounds", it.opt("bounds")) } ?: JSONObject.NULL)
        return verdict(ck, data, warnings)
    }

    private fun verdict(ck: Checks, data: JSONObject, warnings: List<String>): JSONObject {
        val fails = ck.of("fail"); val warns = ck.of("warn")
        val all = ArrayList(warnings); warns.forEach { all.add("${it.getString("check")}: ${it.getString("detail")}") }
        return McpResults.ok(data.put("pass", fails.isEmpty()).put("verdict", if (fails.isEmpty()) "pass" + if (warns.isNotEmpty()) " (with ${warns.size} warning${if (warns.size > 1) "s" else ""})" else "" else "fail")
            .put("failures", JSONArray(fails.map { "${it.getString("check")}: ${it.getString("detail")}" })).put("checks", ck.list), all)
    }

    /** The stale-mesh guard that needs no motion: absolute heights, and offsets changed since this mesh was first seen. */
    private fun staleMeshChecks(ctx: ToolContext, ck: Checks, klipper: Boolean, m: MachineBackend, mesh: JSONObject, settings: JSONObject?, warnings: MutableList<String>) {
        val matrix = mesh.optJSONArray("matrix") ?: JSONArray()
        val vals = ArrayList<Double>()
        for (r in 0 until matrix.length()) matrix.optJSONArray(r)?.let { row -> for (c in 0 until row.length()) (row.opt(c) as? Number)?.let { vals.add(it.toDouble()) } }
        if (vals.isEmpty()) { ck.add("mesh_heights", "warn", "the mesh matrix is empty"); return }
        val mean = vals.average()
        if (abs(mean) > ABSOLUTE_MESH_MM) ck.add("mesh_heights", "fail", "the mesh holds absolute heights (mean ${fmt(r4(mean))} mm; a usable mesh sits within about +-0.5 of 0): " +
            if (klipper) "it was made with another z_offset or setup; rebuild it (BED_MESH_CALIBRATE)" else "the firmware adds them on top of the offsets; rebuild it (G29) after setting M206/M851", JSONObject().put("mesh_mean", r4(mean)))
        else ck.add("mesh_heights", "pass", "mesh mean ${fmt(r4(mean))} mm, spread ${fmt(r4(vals.max() - vals.min()))} mm", JSONObject().put("mesh_mean", r4(mean)))
        // offsets now vs when this mesh was first seen
        val offs = JSONObject()
        val s = settings
        if (klipper) offs.put("probe_z_offset", nul(dnum(s?.optJSONObject("probe_offset"), "z")))
        else { offs.put("m206_z", nul(dnum(s?.optJSONObject("home_offset"), "z"))); offs.put("m851_z", nul(dnum(s?.optJSONObject("probe_offset"), "z"))) }
        val key = (if (klipper) "klipper:" else "marlin:") + (mesh.opt0("profile") ?: "") + ":" + vals.joinToString(",") { String.format(java.util.Locale.US, "%.4f", it) }
        val rec = MeshFingerprints.lookupOrRecord(ctx, key, offs)
        if (rec == null) ck.add("mesh_offsets", "warn", "first check of this mesh: its offsets (${offs}) are recorded now; a later preflight fails if they change while this mesh stays", JSONObject().put("offsets", offs))
        else {
            val then = rec.getJSONObject("offsets")
            val changed = offs.keys().asSequence().filter { kk -> val a = dnum(offs, kk); val b = dnum(then, kk); a != null && b != null && abs(a - b) > 0.0005 }.toList()
            if (changed.isEmpty()) ck.add("mesh_offsets", "pass", "the offsets are the same as when this mesh was first seen", JSONObject().put("offsets", offs).put("first_seen_at", rec.opt("first_seen_at")))
            else ck.add("mesh_offsets", "fail", "offsets changed after this mesh was made (first seen with ${then}): ${changed.joinToString { "$it ${then.opt(it)} -> ${offs.opt(it)}" }}; the mesh no longer matches: rebuild it (${if (klipper) "BED_MESH_CALIBRATE" else "G29"}) or put the offsets back",
                JSONObject().put("offsets", offs).put("offsets_then", then).put("first_seen_at", rec.opt("first_seen_at")))
        }
        if (klipper) {
            val pending = m.pendingConfig()
            if (pending.any { it == "bltouch" || it == "probe" || it.startsWith("probe ") }) ck.add("pending_z_offset", "warn", "a new probe z_offset is pending (PROBE_CALIBRATE ACCEPT): after save_settings this mesh no longer matches; rebuild it then")
        }
    }

    /** One probe at the mesh centre, compared with the mesh there: (reading - base) - mesh, base = -M206 Z on Marlin, 0 on Klipper (klippy prints bed heights). */
    private fun probeDrift(ctx: ToolContext, ck: Checks, klipper: Boolean, m: MachineBackend, mesh: JSONObject, leftMs: Long, warnings: MutableList<String>) {
        val b = mesh.optJSONObject("bounds")
        val cx = if (b != null) (b.getDouble("x_min") + b.getDouble("x_max")) / 2 else 110.0
        val cy = if (b != null) (b.getDouble("y_min") + b.getDouble("y_max")) / 2 else 110.0
        val r = ProbeTools.tools(ctx).first { it.name == "probe_point" }.run(JSONObject().put("x", cx).put("y", cy).put("wait_s", maxOf(5.0, leftMs / 1000.0))) as JSONObject
        val d = r.optJSONObject("data")
        if (d?.optBoolean("running") == true) { ck.add("probe_drift", "warn", "the probe is still running as operation ${d.optJSONObject("operation")?.optString("job_id")}: run preflight_check again when it ends"); return }
        if (!r.optBoolean("ok")) { ck.add("probe_drift", "fail", "the probe failed: ${r.optString("error", r.optString("reason"))}"); return }
        val native = d?.optJSONArray("readings")?.optJSONObject(0)?.optDouble("z_native") ?: run { ck.add("probe_drift", "fail", "the probe gave no reading"); return }
        val base = if (klipper) 0.0 else -(d!!.optDouble("native_to_logical"))
        val meshAt = (m.mesh(listOf(cx to cy), if (klipper) null else doubleArrayOf(30.0, 190.0, 30.0, 190.0)).optJSONArray("at")?.optJSONObject(0)?.opt0("z") as? Number)?.toDouble()
        if (meshAt == null) { ck.add("probe_drift", "warn", "could not read the mesh at the centre"); return }
        val drift = (native - base) - meshAt
        val extra = JSONObject().put("probe_xy", JSONObject().put("x", cx).put("y", cy)).put("z_native", r4(native)).put("base", r4(base)).put("mesh_at_point", r4(meshAt)).put("drift", r4(drift)).put("threshold", DRIFT_FAIL_MM)
            .put("formula", "drift = (probe native Z - base) - mesh at the point; base = ${if (klipper) "0 (klippy prints bed heights)" else "-M206 Z"}")
        if (abs(drift) > DRIFT_FAIL_MM) ck.add("probe_drift", "fail", "the bed is ${fmt(r4(drift))} mm away from the stored mesh at the centre (threshold ${fmt(DRIFT_FAIL_MM)}): the mesh is stale (offsets or the bed changed after it was made); rebuild it (${if (klipper) "BED_MESH_CALIBRATE" else "G29"})", extra)
        else ck.add("probe_drift", "pass", "the bed matches the stored mesh at the centre within ${fmt(r4(abs(drift)))} mm", extra)
    }

    /** Offsets that are not stored: Marlin compares M503 now with the values read at connect (what the EEPROM loaded at boot); Klipper reads save_config_pending and the session G-code offset. */
    private fun savedChecks(ck: Checks, ctl: PrinterController, klipper: Boolean, m: MachineBackend, settings0: JSONObject?) {
        val s = settings0 ?: try { m.settings() } catch (_: Exception) { null } ?: return
        if (klipper) {
            val pending = m.pendingConfig()
            val gz = dnum(s.optJSONObject("home_offset"), "z")
            val notes = ArrayList<String>()
            if (pending.isNotEmpty()) notes.add("save_config_pending: ${pending.joinToString()} (written only by save_settings, which restarts klippy)")
            if (gz != null && abs(gz) > 0.0005) notes.add("a session-only G-code offset Z=${fmt(gz)} is active (SET_GCODE_OFFSET; a klippy restart drops it)")
            ck.add("offsets_saved", if (notes.isEmpty()) "pass" else "warn", if (notes.isEmpty()) "nothing pending, no session G-code offset" else notes.joinToString("; "))
            return
        }
        val p = ctl.profile ?: return
        val now = mapOf("M206 Z" to dnum(s.optJSONObject("home_offset"), "z"), "M851 Z" to dnum(s.optJSONObject("probe_offset"), "z"))
        val boot = mapOf("M206 Z" to p.settings["m206_z"], "M851 Z" to p.settings["m851_z"])
        val diff = now.keys.filter { val a = now[it]; val b = boot[it]; a != null && b != null && abs(a - b) > 0.0005 }
        ck.add("offsets_saved", if (diff.isEmpty()) "pass" else "warn", if (diff.isEmpty()) "M206 Z / M851 Z are what the board loaded when it connected"
            else "${diff.joinToString { "$it ${fmt(boot[it]!!)} -> ${fmt(now[it]!!)}" }} changed since the printer connected: unless save_settings (M500) was run, a reset brings back the old value")
    }
}

/**
 * The offsets each bed mesh was first seen with by `preflight_check`, kept in the app's files folder (`mesh_fingerprints.json`, the last 20).
 * A mesh is known by its values (and profile): when the same mesh comes back with other offsets, the offsets changed after it was made.
 */
internal object MeshFingerprints {
    private const val KEEP = 20
    private val lock = Any()

    private fun file(ctx: ToolContext): File? = try { ctx.ctl().safeFile("x").parentFile?.parentFile?.let { File(it, "mesh_fingerprints.json") } } catch (_: Exception) { null }

    /** The record for [key], or null after recording [offsets] for it now. */
    fun lookupOrRecord(ctx: ToolContext, key: String, offsets: JSONObject): JSONObject? = synchronized(lock) {
        val f = file(ctx)
        val all = try { if (f != null && f.isFile) JSONObject(f.readText()) else JSONObject() } catch (_: Exception) { JSONObject() }
        val h = MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }.take(24)
        all.optJSONObject(h)?.let { return it }
        all.put(h, JSONObject().put("offsets", offsets).put("first_seen_at", System.currentTimeMillis()))
        while (all.length() > KEEP) {
            val oldest = all.keys().asSequence().minByOrNull { all.getJSONObject(it).optLong("first_seen_at") } ?: break
            all.remove(oldest)
        }
        try { if (f != null) { val tmp = File(f.path + ".tmp"); tmp.writeText(all.toString()); tmp.renameTo(f) } } catch (_: Exception) {}
        null
    }
}
