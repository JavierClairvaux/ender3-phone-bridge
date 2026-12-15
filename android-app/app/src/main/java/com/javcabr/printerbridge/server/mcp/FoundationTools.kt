package com.javcabr.printerbridge.server.mcp

import com.javcabr.printerbridge.printer.Bounded
import com.javcabr.printerbridge.printer.BusyException
import com.javcabr.printerbridge.printer.OperationBusyException
import com.javcabr.printerbridge.printer.SlowCommands
import com.javcabr.printerbridge.printer.CapabilityProfile
import com.javcabr.printerbridge.printer.KlipperCompat
import com.javcabr.printerbridge.printer.RealPrinterConnection
import com.javcabr.printerbridge.printer.SafetyLockException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Batch 0: raw G-code, the capability profile and version information. Works on Marlin and on Klipper (klippy inside
 * the app, Marlin-dialect G-code port): on Klipper the profile comes from klippy, Marlin-only commands come back as
 * `supported:false` with an `alternative`, and nothing but reports and the way out of a fault is sent while klippy is not ready.
 */
object FoundationTools : ToolGroup {
    /** Motion words whose `ok` comes when the move is queued, not finished: `wait_for_moves` follows them with M400. */
    private val QUEUED_MOVES = setOf("G0", "G1", "G2", "G3", "G5")
    /** Commands that need a Z probe; not sent when M115 says `Cap:Z_PROBE:0`. */
    private val PROBE_COMMANDS = setOf("G29", "G30", "G31", "G32", "M401", "M402")

    override fun tools(ctx: ToolContext): List<McpTool> = listOf(
        McpTool("send_gcode",
            "Send raw G-code to the printer: one `command` or a list `commands` (run in order). Goes through the same guard as POST /api/gcode: " +
                "while a print is queued/printing/paused only read-only commands (M105, M114, M115, M119, M503, M211 with no arguments) are allowed " +
                "and G28, moves and heater commands are refused; with the real-printer safety lock ON the same read-only set is all that is sent. " +
                "A command the firmware is known not to have (see board_info known_missing_commands), or a probe command (G29, G30, G31, G32, M401, M402) when the board reports no Z probe, is not sent and comes back as supported:false. " +
                "`wait_for_moves` follows G0/G1/G2/G3/G5 with M400 so the reply means the move finished. " +
                "`stop_on_error` (default true) stops the list at the first refused or failed command; the rest are listed as skipped. " +
                "On a Klipper printer: Marlin-only commands (M500, M503, M211, M420, M421, G29, G30, M206, M851, M290, M900 ...) are not sent and come back supported:false with an `alternative` (text, never run); " +
                "Klipper errors (`!! ...`) come back as ok:false with the message; while klippy is not `ready` (shutdown, error, startup) only reports (M105, M114, M115, STATUS, GET_POSITION) and FIRMWARE_RESTART/RESTART are sent; " +
                "FIRMWARE_RESTART, RESTART, SAVE_CONFIG and M112 need `confirm: true` (SAVE_CONFIG and the restarts stop klippy, heaters go off). " +
                "Slow commands do not hold the call: G28, M109/M190, M400, G4, G29, M303 and, on Klipper, BED_MESH_CALIBRATE, PID_CALIBRATE, PROBE_ACCURACY, Z_TILT_ADJUST, TEMPERATURE_WAIT ... (and anything else that runs past the wait) " +
                "run as an operation: the call returns after `wait_s` (default 60, at most 90) with `data.running: true` and an `operation` (job_id); poll get_operation. While it runs every other printer tool is refused with a message that names it. A firmware command cannot be interrupted (cancel_operation then marks it cancelled once it returns). " +
                "Prefer a dedicated tool when there is one: this does no clamping to soft limits or lifting before XY moves.",
            Schema.obj(
                "command" to Schema.str("One G-code line, e.g. \"M105\""),
                "commands" to Schema.strArray("Several lines, sent one after another"),
                "wait_for_moves" to Schema.bool("Send M400 after G0/G1/G2/G3/G5 (default false)"),
                "stop_on_error" to Schema.bool("Stop at the first refused or failed command (default true)"),
                "confirm" to Schema.bool("Klipper: required for FIRMWARE_RESTART, RESTART, SAVE_CONFIG and M112 (they restart or stop klippy)"),
                "wait_s" to Schema.num("How long to wait for the answer before the call returns a running operation instead (default 60, 0 to 90)"),
            )) { a -> sendGcode(ctx, a) },
        McpTool("board_info",
            "What this printer can do: firmware (marlin or klipper) with version, backend and host, soft limits and bed size, probe present, leveling/mesh state, " +
                "SD, emergency parser, known_missing_commands (learned from 'Unknown command' answers) and the matching known-board quirks. " +
                "Marlin: the M115 capability map, M211 limits and M503 settings, read when the printer connects. " +
                "Klipper: read from klippy itself and refreshed on every call: `klippy` block with state (ready/startup/shutdown/error) and message, MCU, probe type and x/y/z offsets, " +
                "bed_mesh profiles and grid, heater min/max temperatures, safe_z_home, max_velocity, max_accel; limits are the stepper position limits. " +
                "No printer connected gives supported:false.",
            Schema.obj()) { board(ctx) },
        McpTool("server_info",
            "Version information: app version name/code and git commit, MCP schema_version and supported protocol versions, backend (connection kind), firmware (marlin or klipper), " +
                "for Klipper its version and `host: in-app` (klippy runs inside the app), and the printer profile name.",
            Schema.obj()) { serverInfo(ctx) },
    )

    private fun board(ctx: ToolContext): JSONObject {
        val p = ctx.ctl().profile ?: return McpResults.unsupported("no printer profile yet: the printer is not connected (connection state: ${ctx.ctl().connState})", "connected printer")
        if (!p.isKlipper) return McpResults.ok(p.toJson(), p.notes)
        ctx.ctl().refreshKlipperProfile()
        val warnings = ArrayList(p.notes)
        if (p.klipperState != "ready") warnings.add("klippy is not ready (state ${p.klipperState}): ${p.klipper?.optString("state_message")}; motion and heating are refused until it is")
        return McpResults.ok(p.toJson(), warnings)
    }

    fun serverInfo(ctx: ToolContext): JSONObject {
        val ctl = ctx.ctl()
        val p = ctl.profile
        return McpResults.ok(JSONObject()
            .put("app", ctx.appInfo())
            .put("mcp", JSONObject().put("schema_version", McpRegistry.SCHEMA_VERSION)
                .put("protocol_versions", JSONArray(com.javcabr.printerbridge.server.McpHandler.SUPPORTED.sorted()))
                .put("latest_protocol_version", com.javcabr.printerbridge.server.McpHandler.LATEST))
            .put("backend", ctl.connection()?.kind ?: JSONObject.NULL)
            .put("firmware", if (p == null) JSONObject.NULL else if (p.isKlipper) "klipper" else p.board.kind)
            .also { o -> if (p?.isKlipper == true) {
                ctl.refreshKlipperProfile()
                o.put("klipper_version", p.klipper?.optString("version")?.takeIf { it.isNotEmpty() } ?: p.board.version ?: JSONObject.NULL)
                o.put("host", "in-app")
                o.put("klippy_state", p.klipperState ?: JSONObject.NULL)
            } }
            .put("connection_state", ctl.connState)
            .put("printer_profile", p?.let { it.boardKey ?: it.board.firmwareName } ?: JSONObject.NULL))
    }

    /** How long a call waits for a command before it hands back the running operation. Under the HTTP limit of about 100 s. */
    const val DEFAULT_WAIT_S = 60.0
    const val MAX_WAIT_S = 90.0

    internal fun waitMs(a: JSONObject, default: Double = DEFAULT_WAIT_S): Long {
        val w = if (a.has("wait_s") && !a.isNull("wait_s")) a.optDouble("wait_s", default) else default
        return (w.coerceIn(0.0, MAX_WAIT_S) * 1000).toLong()
    }

    private fun sendGcode(ctx: ToolContext, a: JSONObject): JSONObject {
        val cmds = ArrayList<String>()
        a.optString("command").takeIf { it.isNotBlank() }?.let { cmds.add(it) }
        a.optJSONArray("commands")?.let { arr -> for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let(cmds::add) }
        if (cmds.isEmpty()) return McpResults.failed("give `command` or a non-empty `commands` list")
        // the guard looks at the first word only, and the link appends "\n": an embedded line break would smuggle a second command past it
        if (cmds.any { '\n' in it || '\r' in it }) return McpResults.failed("a command must be a single line (no line breaks): pass several in `commands`")
        if (cmds.size > 200) return McpResults.failed("at most 200 commands per call (got ${cmds.size})")
        val waitMoves = a.optBoolean("wait_for_moves", false)
        val stopOnError = a.optBoolean("stop_on_error", true)
        val confirm = a.optBoolean("confirm", false)
        val slowCmd = cmds.firstOrNull { SlowCommands.isSlow(RealPrinterConnection.commandWord(it)) }
        val title = "send_gcode ${(slowCmd ?: cmds.first()).take(40)}" + if (cmds.size > 1) " (+${cmds.size - 1} more)" else ""

        val outcome = try {
            ctx.ctl().runBounded("gcode", title, registerAtStart = slowCmd != null, waitMs = waitMs(a),
                discard = { r, t -> t != null || (r?.optJSONObject("data")?.optJSONArray("results")?.optJSONObject(0)?.let { it.optBoolean("refused") && !it.optBoolean("sent", true) } == true) }) { token ->
                val results = JSONArray()
                val skipped = JSONArray()
                var stopped = false
                for ((i, raw) in cmds.withIndex()) {
                    if (stopped) { skipped.put(raw); continue }
                    token.progress = JSONObject().put("commands_total", cmds.size).put("commands_done", i).put("current", raw.take(80)).put("results", JSONArray(results.toString()))
                    val r = one(ctx, raw.trim(), confirm, reconnectAfterRestart = true)
                    if (waitMoves && r.optBoolean("ok") && RealPrinterConnection.commandWord(raw) in QUEUED_MOVES) {
                        val w = one(ctx, "M400", false, reconnectAfterRestart = false)
                        r.put("moves_finished", w.optBoolean("ok"))
                        if (!w.optBoolean("ok")) r.put("ok", false).put("error", "M400 after the move failed: ${w.optString("error")}")
                    }
                    results.put(r)
                    if (!r.optBoolean("ok") && stopOnError) stopped = true
                }
                token.progress = JSONObject().put("commands_total", cmds.size).put("commands_done", results.length())
                val allOk = (0 until results.length()).all { results.getJSONObject(it).optBoolean("ok") } && skipped.length() == 0
                JSONObject().put("ok", allOk)
                    .put("data", JSONObject().put("results", results).put("skipped", skipped))
                    .put("warnings", JSONArray())
            }
        } catch (e: OperationBusyException) {
            return McpResults.failed(e.message ?: "an operation is running").put("refused", true).put("sent", false).put("operation", e.operation)
        }
        return when (outcome) {
            is Bounded.Finished -> outcome.result ?: McpResults.failed(outcome.error?.message ?: "failed")
            is Bounded.Running -> McpResults.ok(JSONObject().put("running", true).put("operation", outcome.op.json()),
                listOf("still running after ${waitMs(a) / 1000} s: the command carries on in the firmware. Poll get_operation job_id=${outcome.op.id}; other printer tools are refused until it ends."))
        }
    }

    /**
     * Send one line through every gate of batch 0 (known-missing commands, the Klipper gate with confirm and not-ready refusal, probe commands,
     * the job guard and the safety lock); never throws. Batch 1 and later tools send all their commands through here.
     */
    internal fun sendOne(ctx: ToolContext, cmd: String, confirm: Boolean = false): JSONObject = one(ctx, cmd, confirm, reconnectAfterRestart = false)

    /** Send one line; never throws. */
    private fun one(ctx: ToolContext, cmd: String, confirm: Boolean, reconnectAfterRestart: Boolean): JSONObject {
        val word = RealPrinterConnection.commandWord(cmd)
        ctx.requireCommand(word)?.let { return it.put("command", cmd).put("sent", false) }
        ctx.ctl().profile?.takeIf { it.isKlipper }?.let { p -> klipperGate(ctx, p, cmd, word, confirm)?.let { return it } }
        // only a definite Cap:Z_PROBE:0 blocks it: a short M115 list (capability not reported) must not stop a real probe
        if (word in PROBE_COMMANDS && ctx.ctl().profile?.cap("Z_PROBE") == false)
            ctx.requireCap("Z_PROBE")?.let { return it.put("command", cmd).put("sent", false) }
        return try {
            val reply = ctx.ctl().sendGcode(cmd).optJSONArray("reply") ?: JSONArray()
            val lines = (0 until reply.length()).map { reply.getString(it) }
            // Marlin: `Error:...`; Klipper: `!! ...` (always followed by ok) and `// Unknown command:"X"`. Both come back as the same error shape.
            val bad = lines.firstOrNull { it.startsWith("Error:") || it.startsWith("!!") || it.contains("Unknown command") }
            JSONObject().put("command", cmd).put("sent", true).put("ok", bad == null).put("reply", JSONArray(lines))
                .also { if (bad != null) it.put("error", if (bad.startsWith("!!")) "Error:" + bad.removePrefix("!!").trim() else bad) }
                .also { if (bad == null && reconnectAfterRestart && ctx.ctl().profile?.isKlipper == true && word in KLIPPER_RESTARTS) reconnectAfterKlipperRestart(ctx, it) }
        } catch (e: Exception) {
            val refused = e is BusyException || e is SafetyLockException
            JSONObject().put("command", cmd).put("ok", false).put("refused", refused)
                .put("error", e.message ?: e.javaClass.simpleName).also { if (refused) it.put("sent", false) }
        }
    }

    /** After a klippy restart: wait, then rebuild the link; klippy can still be "attempting to connect" the first time, so try up to three times. Returns the last error, or null. */
    internal fun reconnectWithRetry(ctx: ToolContext): String? {
        var err: String? = null
        for (attempt in 1..3) {
            Thread.sleep(if (attempt == 1) 2500L else 4000L)
            try { ctx.reconnect(); return null } catch (e: Exception) { err = e.message ?: e.javaClass.simpleName }
        }
        return err
    }

    private val KLIPPER_RESTARTS = setOf("RESTART", "FIRMWARE_RESTART", "SAVE_CONFIG")

    /** klippy restarted itself: without a reconnect the app keeps `halted: true` and refuses everything. Nothing stays homed and the heaters are off. */
    private fun reconnectAfterKlipperRestart(ctx: ToolContext, r: JSONObject) {
        val err = reconnectWithRetry(ctx)
        if (err == null) r.put("restarted", true).put("reconnected", true)
        else r.put("restarted", true).put("reconnected", false).put("reconnect_error", err)
        ctx.ctl().profile?.takeIf { it.isKlipper }?.let { ctx.ctl().refreshKlipperProfile() }
        r.put("klippy_state", ctx.ctl().profile?.klipperState ?: JSONObject.NULL)
        r.put("note", "klippy restarted: the heaters are off and nothing is homed (position.known is false until home); give the startup script about 10 s to load the saved bed mesh before relying on leveling")
    }

    /**
     * Klipper only, before anything is sent: `confirm` for the commands that restart or stop klippy, and nothing but reports and the way
     * out of a fault while klippy is not `ready`. Returns the refusal, or null to go ahead.
     */
    private fun klipperGate(ctx: ToolContext, p: CapabilityProfile, cmd: String, word: String, confirm: Boolean): JSONObject? {
        fun refusal(msg: String) = JSONObject().put("command", cmd).put("ok", false).put("refused", true).put("sent", false).put("error", msg)
        if (word in KlipperCompat.NEEDS_CONFIRM && !confirm)
            return refusal("$word restarts or stops klippy (heaters go off, the board link has to come back): repeat with confirm: true")
        ctx.ctl().refreshKlipperProfile()
        val state = p.klipperState ?: "unknown"
        if (state != "ready" && word !in KlipperCompat.ALLOWED_WHEN_NOT_READY)
            return refusal("klippy is not ready (state $state: ${p.klipper?.optString("state_message") ?: "no message"}); only reports and FIRMWARE_RESTART / RESTART are sent until it is ready")
        return null
    }
}
