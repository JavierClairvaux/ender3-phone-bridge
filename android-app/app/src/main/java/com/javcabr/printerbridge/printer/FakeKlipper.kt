package com.javcabr.printerbridge.printer

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A simulated Klipper printer for tests, at the level of klippy's Marlin-dialect G-code port (the text the app
 * really sees): every command is acknowledged with `ok`; `ok B:.. /.. T0:.. /..` for M105; `// ...` info lines;
 * `!! ...` for an error, always followed by `ok`; `// Unknown command:"X"` for a command klippy does not have; and
 * `// Klipper state: Shutdown` after a fault (then everything but reports and FIRMWARE_RESTART answers `!! Printer is shut down`).
 * Modelled on an SKR Mini E3 V3.0 with a BLTouch (235 x 235 x 250, probe offsets -44 / -5 / 1.71, bed mesh profile "default").
 * Temperatures jump to their target at once and moves take [FakeMarlin.lineDelayMs]. No physics: this exists to
 * exercise the app's Klipper paths (profile, send_gcode, refusals), not klippy.
 */
class FakeKlipper {
    @Volatile var state = "ready"            // ready | shutdown | startup
    @Volatile var stateMessage = "Printer is ready"
    @Volatile var hotend = 24.0; @Volatile var hotendTarget = 0.0
    @Volatile var bed = 24.0; @Volatile var bedTarget = 0.0
    @Volatile var x = 0.0; @Volatile var y = 0.0; @Volatile var z = 0.0; @Volatile var e = 0.0
    @Volatile var homed = false
    @Volatile var meshLoaded = true
    @Volatile var linesProcessed = 0L
    /** Every executed command, for sequence tests. */
    val commandLog = java.util.Collections.synchronizedList(ArrayList<String>())
    @Volatile private var sink: ((String) -> Unit)? = null
    private val input = LinkedBlockingQueue<String>()
    @Volatile private var running = false
    @Volatile private var absolute = true

    fun attach(s: (String) -> Unit) {
        sink = s
        if (!running) { running = true; Thread(::loop, "fake-klipper").apply { isDaemon = true; start() } }
    }
    fun detach() { sink = null; input.clear() }
    fun feed(line: String) { input.put(line) }
    private fun emit(s: String) { sink?.invoke(s) }

    /** Fault: klippy goes to Shutdown (an MCU error, a lost link, M112). Only [firmwareRestart] leaves it. */
    fun shutdown(message: String) {
        state = "shutdown"; stateMessage = message; hotendTarget = 0.0; bedTarget = 0.0; homed = false
        emit("!! $message")
        emit("// Klipper state: Shutdown")
    }
    fun firmwareRestart() { state = "ready"; stateMessage = "Printer is ready"; hotend = 24.0; bed = 24.0; hotendTarget = 0.0; bedTarget = 0.0; homed = false; x = 0.0; y = 0.0; z = 0.0 }

    fun triggerError(kind: String) = when (kind) {
        "shutdown", "thermal_runaway", "mintemp" -> shutdown("Heater extruder not heating at expected rate")
        else -> shutdown("Lost communication with MCU 'mcu'")
    }

    /** What `klipper_link.profile_json` returns for the real thing. */
    fun profileJson(): JSONObject = JSONObject()
        .put("state", state).put("state_message", stateMessage)
        .put("version", VERSION).put("config_file", "/fake/printer.cfg")
        .put("probe", JSONObject().put("present", true).put("type", "bltouch").put("x_offset", -44.0).put("y_offset", -5.0).put("z_offset", 1.71).put("samples", 1.0))
        .put("bed_mesh", JSONObject().put("present", true).put("profile_name", if (meshLoaded) "default" else "")
            .put("profiles", JSONArray(listOf("default"))).put("mesh_min", JSONArray(listOf(15.0, 15.0))).put("mesh_max", JSONArray(listOf(190.0, 215.0)))
            .put("grid", JSONArray(listOf(5, 5))).put("z_min", -0.21).put("z_max", 0.34).put("probe_count", "5,5").put("algorithm", "bicubic"))
        .put("heaters", JSONObject().put("extruder", JSONObject().put("min_temp", 0.0).put("max_temp", 250.0))
            .put("heater_bed", JSONObject().put("min_temp", 0.0).put("max_temp", 130.0)))
        .put("limits", JSONObject().put("x_min", 0.0).put("x_max", 235.0).put("y_min", 0.0).put("y_max", 235.0).put("z_min", 0.0).put("z_max", 250.0))
        .put("max_velocity", 300.0).put("max_accel", 3000.0).put("square_corner_velocity", 5.0)
        .put("homed_axes", if (homed) "xyz" else "")
        .put("safe_z_home", JSONObject().put("xy", JSONArray(listOf(154.0, 115.0))).put("z_hop", 10.0))
        .put("mcu", JSONObject().put("name", "mcu").put("version", "v0.12.0-fake").put("serial", "/dev/ttyACM0").put("baud", 250000))
        .put("errors", JSONArray())

    private fun loop() {
        while (true) {
            val raw = input.take()
            try { process(raw) } catch (ex: InterruptedException) { return }
        }
    }

    private fun process(raw: String) {
        // N<line> and *<checksum> framing: klippy accepts it, the fake just strips it (no resend logic here)
        var l = raw.substringBefore(';').trim()
        if (Regex("^N\\d+\\s").containsMatchIn(l)) l = l.substringAfter(' ').trim()
        l = l.substringBefore('*').trim()
        if (l.isEmpty()) { emit("ok"); return }
        linesProcessed++
        val words = l.split(Regex("\\s+"))
        val w = words[0].uppercase()
        if (w !in REPORTS) commandLog.add(l)
        if (state != "ready" && w !in setOf("M115", "STATUS", "FIRMWARE_RESTART", "RESTART", "M112", "HELP")) {
            emit("!! Printer is shut down"); emit("ok"); return
        }
        fun p(k: Char) = words.drop(1).firstOrNull { it.length > 1 && it[0].uppercaseChar() == k }?.substring(1)?.toDoubleOrNull()
        fun kv(key: String) = words.drop(1).firstOrNull { it.uppercase().startsWith("$key=") }?.substringAfter('=')
        when (w) {
            "M115" -> emit("FIRMWARE_NAME:Klipper FIRMWARE_VERSION:$VERSION")
            "M105" -> { emit(tempLine(true)); return }
            "M114" -> emit(String.format(Locale.US, "X:%.3f Y:%.3f Z:%.3f E:%.3f Count X:%d Y:%d Z:%d", x, y, z, e, (x * 80).toInt(), (y * 80).toInt(), (z * 400).toInt()))
            "STATUS" -> emit(if (state == "ready") "// Klipper state: Ready" else "// Klipper state: Shutdown")
            "GET_POSITION" -> {
                emit("// mcu: stepper_x:${(x * 80).toInt()} stepper_y:${(y * 80).toInt()} stepper_z:${(z * 400).toInt()}")
                emit(String.format(Locale.US, "// toolhead: X:%.6f Y:%.6f Z:%.6f E:0.000000", x, y, z))
            }
            "HELP" -> emit("// Available extended commands:")
            "G28" -> { sleep(); x = 154.0; y = 115.0; z = 10.0; if (words.size == 1) { x = 0.0; y = 0.0 }; homed = true }
            "G0", "G1" -> {
                if (!homed) { emit("!! Must home axis first: ${fmt(x)} ${fmt(y)} ${fmt(z)} [${fmt(e)}]"); emit("ok"); return }
                val nx = p('X')?.let { if (absolute) it else x + it } ?: x
                val ny = p('Y')?.let { if (absolute) it else y + it } ?: y
                val nz = p('Z')?.let { if (absolute) it else z + it } ?: z
                if (nx < 0 || nx > 235 || ny < 0 || ny > 235 || nz < 0 || nz > 250) { emit("!! Move out of range: ${fmt(nx)} ${fmt(ny)} ${fmt(nz)} [${fmt(e)}]"); emit("ok"); return }
                sleep(); x = nx; y = ny; z = nz
            }
            "G90" -> absolute = true
            "G91" -> absolute = false
            "M82", "M83", "G92", "M106", "M107", "M220", "M221", "M204", "M84", "M18", "M400", "M117", "G4", "M73", "SET_VELOCITY_LIMIT", "G21", "SET_GCODE_OFFSET" -> {}
            "M104", "M109" -> { hotendTarget = p('S') ?: 0.0; hotend = hotendTarget.coerceAtLeast(24.0) }
            "M140", "M190" -> { bedTarget = p('S') ?: 0.0; bed = bedTarget.coerceAtLeast(24.0) }
            "BED_MESH_PROFILE" -> if (kv("LOAD") != null) meshLoaded = true else if (kv("REMOVE") != null) {} else {}
            "BED_MESH_CLEAR" -> meshLoaded = false
            "SAVE_CONFIG" -> { emit("ok"); firmwareRestart(); emit("// Klipper state: Ready"); return }
            "RESTART", "FIRMWARE_RESTART" -> { firmwareRestart(); emit("ok"); return }
            "M112", "EMERGENCY_STOP" -> { shutdown("Shutdown due to M112 command"); emit("ok"); return }
            "FAKE_ERROR" -> { emit("!! ${words.drop(1).joinToString(" ").ifEmpty { "Error evaluating 'gcode_macro': fake" }}") }
            else -> emit("// Unknown command:\"$w\"")
        }
        emit("ok")
    }

    private fun tempLine(ok: Boolean) = String.format(Locale.US, "%sB:%.1f /%.1f T0:%.1f /%.1f", if (ok) "ok " else "", bed, bedTarget, hotend, hotendTarget)
    private fun fmt(v: Double) = String.format(Locale.US, "%.3f", v)
    private fun sleep() { val d = FakeMarlin.shared.lineDelayMs; if (d > 0) Thread.sleep(d) }

    companion object {
        const val VERSION = "v0.12.0-fake-0-gabcdef"
        val REPORTS = setOf("M105", "M114", "M115", "STATUS", "GET_POSITION")
        val shared: FakeKlipper by lazy { FakeKlipper() }
    }
}

/** Test backend: the app's Klipper paths (profile, send_gcode, refusals) against [FakeKlipper], no USB, no Python, no klippy. */
class FakeKlipperConnection(private val k: FakeKlipper = FakeKlipper.shared) : PrinterConnection {
    override val kind = "fake-klipper"
    @Volatile override var isOpen = false; private set
    private val out = LinkedBlockingQueue<String>()
    @Volatile var linesWritten = 0L; private set

    override fun open() { out.clear(); k.attach { out.put(it) }; isOpen = true }
    override fun close() { isOpen = false; k.detach() }
    override fun writeLine(line: String) { if (!isOpen) throw java.io.IOException("not open"); linesWritten++; k.feed(line) }
    override fun readLine(timeoutMs: Long): String? {
        val l = out.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: return null
        return l
    }
    override fun resetBoard() { throw java.io.IOException("a Klipper board is not reset by the host link: send FIRMWARE_RESTART or power-cycle the printer") }
    override fun allowsMotion() = true
    override fun klipperProfile(): JSONObject = k.profileJson()
    override fun info(): Map<String, Any?> = mapOf("backend" to kind, "open" to isOpen, "sim_state" to k.state, "sim_homed" to k.homed,
        "sim_x" to k.x, "sim_y" to k.y, "sim_z" to k.z, "sim_hotend_target" to k.hotendTarget, "sim_bed_target" to k.bedTarget,
        "sim_lines_processed" to k.linesProcessed)
}
