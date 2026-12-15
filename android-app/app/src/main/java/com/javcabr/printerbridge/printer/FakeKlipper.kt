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
    /** Part fan, 0..255 (M106 S / M107). The heater_fan follows the hotend above 50 C, the controller_fan the motors. */
    @Volatile var fan = 0
    @Volatile var steppersOn = false
    /** SET_GCODE_OFFSET X/Y/Z: klippy's homing origin (positive Z = nozzle further from the bed). */
    @Volatile var originX = 0.0; @Volatile var originY = 0.0; @Volatile var originZ = 0.0
    @Volatile var maxVelocity = 300.0; @Volatile var maxAccel = 3000.0
    @Volatile var pressureAdvance = 0.0
    @Volatile var eRotation = 34.409
    /** What klippy's `save_config_pending` says: PID_CALIBRATE / PROBE_CALIBRATE queue values; SAVE_CONFIG then restarts klippy. */
    @Volatile var savePending = false
    @Volatile var probeState = "open"
    /** FAKE_HOTEND_FAN PRESENT=0 removes the [heater_fan] for the extruder, to test the heating refusal. */
    @Volatile var hotendFanPresent = true
    @Volatile var saveConfigCount = 0
    @Volatile var reportDelayMs = 0L
    /** Wall clock of the last move or homing (0 = none since start): klippy's [idle_timeout] is Idle until then, Ready afterwards. */
    @Volatile var lastMoveAt = 0L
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
        state = "shutdown"; stateMessage = message; hotendTarget = 0.0; bedTarget = 0.0; homed = false; steppersOn = false
        emit("!! $message")
        emit("// Klipper state: Shutdown")
    }
    fun firmwareRestart() { state = "ready"; stateMessage = "Printer is ready"; hotend = 24.0; bed = 24.0; hotendTarget = 0.0; bedTarget = 0.0; homed = false; x = 0.0; y = 0.0; z = 0.0; fan = 0; steppersOn = false; originX = 0.0; originY = 0.0; originZ = 0.0 }

    fun triggerError(kind: String) = when (kind) {
        "drop_targets" -> { hotendTarget = 0.0; bedTarget = 0.0 }       // what [idle_timeout] or a person at the printer does: no fault
        "slow_reports" -> { reportDelayMs = 700L }                      // temperature reports answer slowly (a degraded link)
        "fast_reports" -> { reportDelayMs = 0L }
        "klippy_restart" -> { firmwareRestart(); emit("// Klipper state: Disconnect"); emit("// Klipper state: Ready") }   // klippy restarted by something else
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

    /** What `klipper_link.status_json` returns for the real thing (same keys). */
    fun statusJson(): JSONObject {
        fun d(v: Double) = v
        val axes = if (homed) "xyz" else ""
        val spm = mapOf("stepper_x" to 80.0, "stepper_y" to 80.0, "stepper_z" to 400.0, "extruder" to 3200.0 / eRotation)
        val rot = mapOf("stepper_x" to 40.0, "stepper_y" to 40.0, "stepper_z" to 8.0, "extruder" to eRotation)
        val steppers = JSONObject().also { o -> for ((n, v) in spm) o.put(n, JSONObject().put("rotation_distance", rot[n]).put("microsteps", 16.0).put("steps_per_mm", v)) }
        fun fan(name: String, kind: String, speed: Double, auto: Boolean, rule: String?) = JSONObject().put("name", name).put("section", if (kind == "fan") "fan" else "$kind $name").put("kind", kind)
            .put("speed", speed).put("speed_255", Math.round(speed * 255).toInt()).put("rpm", JSONObject.NULL).put("automatic", auto)
            .put("gcode", if (kind == "fan") "M106 S<0-255> / M107" else JSONObject.NULL)
            .also { if (rule != null) it.put("rule", rule) }
        val fans = JSONArray().put(fan("fan", "fan", fan / 255.0, false, null))
        if (hotendFanPresent) fans.put(fan("heatbreak_cooling_fan", "heater_fan", if (hotend > 50) 1.0 else 0.0, true, "on while extruder is above 50.0 C").put("heater", "('extruder',)").put("heater_temp", 50.0))
        fans.put(fan("controller_fan", "controller_fan", if (steppersOn || hotendTarget > 0 || bedTarget > 0) 1.0 else 0.0, true, "on while the motors or heaters are active, off 60 s after they stop").put("idle_timeout_s", 60.0))
        fun heater(cur: Double, tgt: Double, max: Double) = JSONObject().put("temperature", cur).put("target", tgt).put("power", 0.0).put("min_temp", 0.0).put("max_temp", max)
        return JSONObject().put("state", state).put("state_message", stateMessage)
            .put("save_config_pending", savePending).put("save_config_pending_items", JSONArray(if (savePending) listOf("extruder") else emptyList<String>()))
            .put("toolhead", JSONObject().put("position", JSONArray(listOf(x, y, z, e))).put("homed_axes", axes).put("max_velocity", maxVelocity).put("max_accel", maxAccel)
                .put("square_corner_velocity", 5.0).put("minimum_cruise_ratio", 0.5)
                .put("axis_minimum", JSONArray(listOf(0.0, 0.0, -3.0))).put("axis_maximum", JSONArray(listOf(235.0, 235.0, 250.0))))
            .put("gcode_move", JSONObject().put("homing_origin", JSONArray(listOf(originX, originY, originZ, 0.0))).put("absolute_coordinates", absolute).put("absolute_extrude", true)
                .put("speed_factor", 1.0).put("extrude_factor", 1.0))
            .put("heaters", JSONObject().put("extruder", heater(hotend, hotendTarget, 250.0).put("can_extrude", hotend >= 170).put("pressure_advance", pressureAdvance).put("pressure_advance_smooth_time", 0.04))
                .put("heater_bed", heater(bed, bedTarget, 130.0)))
            .put("fans", fans)
            .put("probe", JSONObject().put("present", true).put("type", "bltouch").put("x_offset", -44.0).put("y_offset", -5.0).put("z_offset", 1.71))
            .put("bed_mesh", JSONObject().put("present", true).put("profile_name", if (meshLoaded) "default" else JSONObject.NULL).put("profiles", JSONArray(listOf("default")))
                .put("mesh_min", JSONArray(listOf(30.0, 30.0))).put("mesh_max", JSONArray(listOf(190.0, 190.0))).put("grid", JSONArray(listOf(5, 5))).put("z_min", -0.21).put("z_max", 0.34))
            .put("steppers_enabled", JSONObject().put("stepper_x", steppersOn).put("stepper_y", steppersOn).put("stepper_z", steppersOn).put("extruder", steppersOn))
            .put("settings", JSONObject().put("steppers", steppers).put("max_z_velocity", 5.0).put("max_z_accel", 100.0).put("config_file", "/fake/printer.cfg")
                .put("pid", JSONObject().put("extruder", JSONObject().put("control", "pid").put("kp", 21.03).put("ki", 1.38).put("kd", 80.12))
                    .put("heater_bed", JSONObject().put("control", "pid").put("kp", 54.027).put("ki", 0.77).put("kd", 948.182)))
                .put("run_current", JSONObject().put("tmc2209 stepper_x", 0.58).put("tmc2209 stepper_y", 0.58).put("tmc2209 stepper_z", 0.58).put("tmc2209 extruder", 0.65)))
            .put("errors", JSONArray())
            .put("idle_timeout", JSONObject().put("state", if (lastMoveAt == 0L) "Idle" else "Ready").put("timeout_s", 600.0).put("printing_time", 0.0)
                .put("idle_s", if (lastMoveAt == 0L) 0.0 else (System.currentTimeMillis() - lastMoveAt) / 1000.0).put("toolhead_busy", false))
            .put("heater_max_duration_s", 3.0)
            .also { o -> lastEndstops?.let { o.put("endstops", it) } }
    }

    @Volatile private var lastEndstops: JSONObject? = null
    /** What `klipper_link.endstops_json` returns. */
    fun endstopsJson(): JSONObject {
        // klippy names the endstops after the steppers
        val sx = if (x <= 0 && homed) "TRIGGERED" else "open"
        val r = JSONObject().put("endstops", JSONObject().put("stepper_x", sx).put("stepper_y", "open").put("stepper_z", "open"))
            .put("axes", JSONObject().put("x", sx).put("y", "open").put("z", "open"))
            .put("z_probe", probeState).put("z_probe_source", "probe.query_endstop").put("raw", "stepper_x:$sx stepper_y:open stepper_z:open").put("at", System.currentTimeMillis())
        lastEndstops = r
        return r
    }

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
            "M105" -> { if (reportDelayMs > 0) Thread.sleep(reportDelayMs); emit(tempLine(true)); return }
            "M114" -> emit(String.format(Locale.US, "X:%.3f Y:%.3f Z:%.3f E:%.3f Count X:%d Y:%d Z:%d", x, y, z, e, (x * 80).toInt(), (y * 80).toInt(), (z * 400).toInt()))
            "STATUS" -> emit(if (state == "ready") "// Klipper state: Ready" else "// Klipper state: Shutdown")
            "GET_POSITION" -> {
                emit("// mcu: stepper_x:${(x * 80).toInt()} stepper_y:${(y * 80).toInt()} stepper_z:${(z * 400).toInt()}")
                emit(String.format(Locale.US, "// toolhead: X:%.6f Y:%.6f Z:%.6f E:0.000000", x, y, z))
            }
            "HELP" -> emit("// Available extended commands:")
            "G28" -> { sleep(); lastMoveAt = System.currentTimeMillis(); x = 154.0; y = 115.0; z = 10.0; if (words.size == 1) { x = 0.0; y = 0.0 }; homed = true; steppersOn = true }
            "G0", "G1" -> {
                if (!homed) { emit("!! Must home axis first: ${fmt(x)} ${fmt(y)} ${fmt(z)} [${fmt(e)}]"); emit("ok"); return }
                val nx = p('X')?.let { if (absolute) it else x + it } ?: x
                val ny = p('Y')?.let { if (absolute) it else y + it } ?: y
                val nz = p('Z')?.let { if (absolute) it else z + it } ?: z
                if (nx < 0 || nx > 235 || ny < 0 || ny > 235 || nz < 0 || nz > 250) { emit("!! Move out of range: ${fmt(nx)} ${fmt(ny)} ${fmt(nz)} [${fmt(e)}]"); emit("ok"); return }
                sleep(); lastMoveAt = System.currentTimeMillis(); x = nx; y = ny; z = nz
            }
            "G90" -> absolute = true
            "G91" -> absolute = false
            "FAKE_SLOW" -> pause(kv("MS")?.toDoubleOrNull() ?: 0.0)      // a command that is not on the known-slow list but outlives the call
            "G4" -> pause(p('P') ?: 0.0)      // klippy's G4 only queues the dwell and M400 waits for it; the fake just blocks here
            "BED_MESH_CALIBRATE" -> {
                if (!homed) { emit("!! Must home axis first: ${fmt(x)} ${fmt(y)} ${fmt(z)} [${fmt(e)}]"); emit("ok"); return }
                val ms = (kv("FAKE_MS")?.toDoubleOrNull() ?: 4000.0)
                for (i in 1..4) { pause(ms / 4); emit("// probe at ${15 * i}.000,${15 * i}.000 is z=0.0${i}0000") }
                meshLoaded = true
            }
            "PID_CALIBRATE" -> {
                val ms = (kv("FAKE_MS")?.toDoubleOrNull() ?: 4000.0)
                for (i in 1..4) { pause(ms / 4); emit("// sample:$i pwm:0.5 asymmetry:0.0 tolerance:n/a") }
                savePending = true
            }
            "M82", "M83", "G92", "M220", "M221", "M400", "M117", "M73", "G21" -> {}
            "M204" -> { p('S')?.let { maxAccel = it } }
            "M106" -> { fan = ((p('S') ?: 255.0).coerceIn(0.0, 255.0)).toInt() }     // klippy ignores P
            "M107" -> { fan = 0 }
            "M84", "M18" -> { steppersOn = false; homed = false }
            "SET_STEPPER_ENABLE" -> { steppersOn = (kv("ENABLE") ?: "1") != "0"; if (!steppersOn) homed = false }
            "SET_GCODE_OFFSET" -> {
                kv("X")?.toDoubleOrNull()?.let { originX = it }; kv("Y")?.toDoubleOrNull()?.let { originY = it }
                kv("Z")?.toDoubleOrNull()?.let { originZ = it }; kv("Z_ADJUST")?.toDoubleOrNull()?.let { originZ += it }
            }
            "SET_VELOCITY_LIMIT" -> { kv("VELOCITY")?.toDoubleOrNull()?.let { maxVelocity = it }; kv("ACCEL")?.toDoubleOrNull()?.let { maxAccel = it } }
            "SET_PRESSURE_ADVANCE" -> { kv("ADVANCE")?.toDoubleOrNull()?.let { pressureAdvance = it } }
            "SET_EXTRUDER_ROTATION_DISTANCE" -> { kv("DISTANCE")?.toDoubleOrNull()?.let { eRotation = it } }
            "QUERY_ENDSTOPS", "M119" -> { val r = endstopsJson(); emit(r.getString("raw")) }
            "FAKE_PENDING" -> savePending = true
            "FAKE_PROBE" -> probeState = kv("STATE") ?: "open"
            "FAKE_HOTEND_FAN" -> hotendFanPresent = (kv("PRESENT") ?: "1") != "0"
            "M104", "M109", "M140", "M190" -> {
                val t = p('S') ?: 0.0
                val hot = w == "M104" || w == "M109"
                val max = if (hot) 250.0 else 130.0
                if (t < 0 || t > max) { emit("!! Requested temperature (${fmt(t).trimEnd('0').trimEnd('.')}) out of range (0.0:$max)"); emit("ok"); return }
                if (hot) { hotendTarget = t; hotend = t.coerceAtLeast(24.0) } else { bedTarget = t; bed = t.coerceAtLeast(24.0) }
            }
            "BED_MESH_PROFILE" -> if (kv("LOAD") != null) meshLoaded = true else if (kv("REMOVE") != null) {} else {}
            "BED_MESH_CLEAR" -> meshLoaded = false
            "SAVE_CONFIG" -> {
                saveConfigCount++
                if (!savePending) { emit("ok"); return }      // klippy: nothing pending, nothing written, no restart
                savePending = false; emit("ok"); firmwareRestart(); emit("// Klipper state: Disconnect"); emit("// Klipper state: Ready"); return
            }
            "RESTART", "FIRMWARE_RESTART" -> { firmwareRestart(); emit("ok"); emit("// Klipper state: Disconnect"); emit("// Klipper state: Ready"); return }
            "M112", "EMERGENCY_STOP" -> { shutdown("Shutdown due to M112 command"); emit("ok"); return }
            "FAKE_ERROR" -> { emit("!! ${words.drop(1).joinToString(" ").ifEmpty { "Error evaluating 'gcode_macro': fake" }}") }
            else -> emit("// Unknown command:\"$w\"")
        }
        emit("ok")
    }

    private fun tempLine(ok: Boolean) = String.format(Locale.US, "%sB:%.1f /%.1f T0:%.1f /%.1f", if (ok) "ok " else "", bed, bedTarget, hotend, hotendTarget)
    private fun fmt(v: Double) = String.format(Locale.US, "%.3f", v)
    private fun sleep() { val d = FakeMarlin.shared.lineDelayMs; if (d > 0) Thread.sleep(d) }
    /** Time passing in the firmware, scaled like the Marlin fake's (`time_scale`). */
    private fun pause(ms: Double) { val t = (ms / maxOf(0.01, FakeMarlin.shared.timeScale)).toLong(); if (t > 0) Thread.sleep(t) }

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

    @Volatile private var simulatedDisconnect = false
    override fun open() { simulatedDisconnect = false; out.clear(); k.attach { out.put(it) }; isOpen = true }
    override fun close() { isOpen = false; k.detach() }
    override fun writeLine(line: String) {
        if (simulatedDisconnect) throw java.io.IOException("USB device lost (simulated disconnect)")
        if (!isOpen) throw java.io.IOException("not open"); linesWritten++; k.feed(line)
    }
    override fun readLine(timeoutMs: Long): String? {
        if (simulatedDisconnect) throw java.io.IOException("USB device lost (simulated disconnect)")
        val l = out.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: return null
        return l
    }
    /** The cable is pulled: every later read and write throws. */
    fun simulateDisconnect() { simulatedDisconnect = true }
    override fun resetBoard() { throw java.io.IOException("a Klipper board is not reset by the host link: send FIRMWARE_RESTART or power-cycle the printer") }
    override fun allowsMotion() = true
    override fun klipperProfile(): JSONObject = k.profileJson()
    override fun klipperStatus(): JSONObject = k.statusJson()
    override fun klipperEndstops(): JSONObject = k.endstopsJson()
    override fun info(): Map<String, Any?> = mapOf("backend" to kind, "open" to isOpen, "sim_state" to k.state, "sim_homed" to k.homed,
        "sim_x" to k.x, "sim_y" to k.y, "sim_z" to k.z, "sim_fan" to k.fan, "sim_steppers_on" to k.steppersOn, "sim_origin_z" to k.originZ,
        "sim_max_accel" to k.maxAccel, "sim_max_velocity" to k.maxVelocity, "sim_pressure_advance" to k.pressureAdvance, "sim_e_rotation" to k.eRotation,
        "sim_save_pending" to k.savePending, "sim_save_config_count" to k.saveConfigCount, "sim_hotend_target" to k.hotendTarget, "sim_bed_target" to k.bedTarget,
        "sim_lines_processed" to k.linesProcessed)
}
