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
    /** The active bed mesh profile (null = none loaded) and the profiles klippy holds, with the matrix of each (rows = Y index, columns = X index; heights are what klippy stores: probe trigger minus z_offset). */
    @Volatile var meshProfile: String? = "default"
    val meshProfiles = java.util.concurrent.ConcurrentHashMap<String, Array<DoubleArray>>().also { it["default"] = defaultMatrix() }
    /** Profiles that exist only in memory: BED_MESH_CALIBRATE and BED_MESH_PROFILE SAVE queue them, SAVE_CONFIG writes them (and restarts). */
    val unsavedProfiles: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    val meshLoaded: Boolean get() = meshProfile != null
    @Volatile var meshMatrix: Array<DoubleArray> = defaultMatrix()
    /** The real bed (FAKE_BED TILT=): an X tilt in mm across 80 mm that the stored mesh does not know about, and FAKE_BED NOISE= probe scatter. */
    @Volatile var bedTilt = 0.0
    @Volatile var probeNoise = 0.0005
    @Volatile var probeCount = 0
    @Volatile var probeFailures = 0
    /** Real milliseconds one probe takes (FAKE_BED MS=): a test can watch a long probing command run. */
    @Volatile var probeMs = 0L
    /** Batch 5: the whole bed raised (+) or lowered by this many mm since the mesh was made (FAKE_BED SHIFT=): a stale mesh. One-shot failure of the next M110 write. */
    @Volatile var bedShift = 0.0
    @Volatile var failNextM110Write = false
    /** BLTouch pin: BLTOUCH_DEBUG COMMAND=pin_down / pin_up. */
    @Volatile var pinDeployed = false
    /** PROBE_CALIBRATE ... ACCEPT/ABORT (klippy's manual_probe): the trigger height found, the z_offset the config had, and where the nozzle is (native Z). */
    @Volatile var manualActive = false
    @Volatile var manualTriggerZ = 0.0
    @Volatile var manualZ = 0.0
    @Volatile var probeZOffset = 1.71
    @Volatile var acceptedZOffset: Double? = null
    /** klippy's [idle_timeout]: SET_IDLE_TIMEOUT TIMEOUT=s. Ready after a move or heater command, Idle after it fires (TURN_OFF_HEATERS + M84). */
    @Volatile var idleTimeoutS = 600.0
    @Volatile var idleActive = false
    @Volatile var idleFired = 0
    @Volatile var busy = false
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
    /** Heater commands count as activity for [idle_timeout] (klippy's heaters.set_temperature registers a lookahead callback), as do moves. */
    private fun touch() { lastMoveAt = System.currentTimeMillis(); idleActive = true }
    /** Every executed command, for sequence tests. */
    val commandLog = java.util.Collections.synchronizedList(ArrayList<String>())
    /**
     * Batch 7: a real printer.cfg (in the app's cache dir) that the fake reads at every (re)start, as klippy does: the probe z_offset comes from
     * its SAVE_CONFIG block, and SAVE_CONFIG rewrites that block and keeps the old file as `printer-YYYYMMDD_HHMMSS.cfg`, like klippy's configfile.py.
     * A config without a `[printer]` section leaves the fake in state `error` (klippy: "Config error") until a restart with a good file.
     * Seeded fresh (and the old copies removed) when the app process starts, so every test run begins the same.
     */
    val configFile: java.io.File = java.io.File(System.getProperty("java.io.tmpdir") ?: "/data/local/tmp", "fake-klipper/printer.cfg")
    /** FIRMWARE_RESTART count (the MCU itself restarted; RESTART only restarts klippy). */
    @Volatile var mcuBoots = 0
    init {
        try { configFile.parentFile?.let { d -> d.mkdirs(); d.listFiles()?.forEach { it.delete() } }; configFile.writeText(seedConfig(probeZOffset)) } catch (_: Exception) {}
    }
    @Volatile private var sink: ((String) -> Unit)? = null
    private val input = LinkedBlockingQueue<String>()
    @Volatile private var running = false
    @Volatile private var absolute = true

    fun attach(s: (String) -> Unit) {
        sink = s
        if (!running) { running = true; Thread(::loop, "fake-klipper").apply { isDaemon = true; start() }; Thread(::idleWatch, "fake-klipper-idle").apply { isDaemon = true; start() } }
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
    fun firmwareRestart() { manualActive = false; pinDeployed = false; idleActive = false; unsavedProfiles.clear(); state = "ready"; stateMessage = "Printer is ready"; hotend = 24.0; bed = 24.0; hotendTarget = 0.0; bedTarget = 0.0; homed = false; x = 0.0; y = 0.0; z = 0.0; fan = 0; steppersOn = false; originX = 0.0; originY = 0.0; originZ = 0.0; loadConfig() }

    /** klippy reads printer.cfg when it starts: the fake takes the probe z_offset from the SAVE_CONFIG block, and refuses a file without [printer]. */
    private fun loadConfig() {
        val text = try { configFile.readText() } catch (e: Exception) { return }
        val (regular, auto) = splitAutosave(text)
        if (!Regex("(?m)^\\[printer\\]").containsMatchIn(regular)) { state = "error"; stateMessage = "Config error: Section 'printer' not found"; return }
        Regex("(?m)^#\\*# z_offset = (-?[0-9.]+)").find(auto)?.let { m -> m.groupValues[1].toDoubleOrNull()?.let { probeZOffset = it } }
    }

    /** klippy's SAVE_CONFIG: the old file is renamed to printer-YYYYMMDD_HHMMSS.cfg, the new one has the updated SAVE_CONFIG block. */
    private fun writeSaveConfig() {
        try {
            val (regular, auto) = splitAutosave(configFile.readText())
            var block = if (auto.isEmpty()) "#*# [bltouch]\n#*# z_offset = 0.000\n" else auto
            block = block.replace(Regex("(?m)^#\\*# z_offset = .*$"), String.format(Locale.US, "#*# z_offset = %.3f", probeZOffset))
            for (name in unsavedProfiles.sorted()) if (meshProfiles.containsKey(name) && !block.contains("#*# [bed_mesh $name]")) block += "#*#\n#*# [bed_mesh $name]\n#*# version = 1\n"
            val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(java.util.Date())
            var backup = java.io.File(configFile.parentFile, "printer-$stamp.cfg"); var n = 1
            while (backup.exists()) backup = java.io.File(configFile.parentFile, "printer-$stamp-${n++}.cfg")
            val tmp = java.io.File(configFile.parentFile, "printer_autosave.cfg")
            tmp.writeText(regular.trimEnd() + "\n" + AUTOSAVE_HEADER + block)
            configFile.renameTo(backup); tmp.renameTo(configFile)
        } catch (_: Exception) {}
    }

    fun triggerError(kind: String) = when (kind) {
        "drop_targets" -> { hotendTarget = 0.0; bedTarget = 0.0 }       // what [idle_timeout] or a person at the printer does: no fault
        "slow_reports" -> { reportDelayMs = 700L }                      // temperature reports answer slowly (a degraded link)
        "fast_reports" -> { reportDelayMs = 0L }
        "write_fail_once" -> { failNextM110Write = true }
        "klippy_restart" -> { firmwareRestart(); emit("// Klipper state: Disconnect"); emit("// Klipper state: Ready") }   // klippy restarted by something else
        "shutdown", "thermal_runaway", "mintemp" -> shutdown("Heater extruder not heating at expected rate")
        else -> shutdown("Lost communication with MCU 'mcu'")
    }

    /** What `klipper_link.profile_json` returns for the real thing. */
    /** MCP batch 6: E moved by G1 (as relative, the way extrude_test sends it after M83). */
    @Volatile var extrudedMm = 0.0
    /** MCP batch 6: FAKE_TMC STEPPER=stepper_y STATE=error|ok|ot makes that driver fail its live read or report overtemperature. */
    val tmcFault = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** The same shape as klipper_link.drivers_json: four TMC2209 on UART (the SKR Mini E3 V3), checks running only while the motors are on. */
    fun driversJson(): JSONObject {
        val arr = org.json.JSONArray()
        for ((stepper, cur) in listOf("stepper_x" to 0.58, "stepper_y" to 0.58, "stepper_z" to 0.58, "extruder" to 0.65)) {
            val fault = tmcFault[stepper] ?: "ok"
            val d = JSONObject().put("name", "tmc2209 $stepper").put("chip", "tmc2209").put("stepper", stepper)
                .put("run_current", cur).put("hold_current", cur).put("temperature", JSONObject.NULL)
                .put("checks_running", steppersOn).put("drv_status", if (steppersOn) JSONObject().put("cs_actual", 18).also { if (fault == "ot") it.put("ot", 1) } else JSONObject.NULL)
                .put("mode", if (stepper == "extruder") "spreadcycle" else "stealthchop").put("microsteps", 16)
                .put("stealthchop_threshold", if (stepper == "extruder") JSONObject.NULL else 999999.0).put("sense_resistor", 0.11).put("interface", "uart")
            if (state != "ready") d.put("connection", "unknown").put("connection_note", "klippy is not ready ($state): no live read")
            else if (fault == "error") d.put("connection", "error").put("connection_note", "Unable to read tmc uart '$stepper' register DRV_STATUS")
            else d.put("connection", "ok").put("register", JSONObject().put("name", "DRV_STATUS").put("value", if (fault == "ot") "0xc0120002" else "0xc0120000"))
                .put("live_flags", JSONObject().put("cs_actual", 18).put("stealth", 1).also { if (fault == "ot") it.put("ot", 1) })
            d.put("errors", org.json.JSONArray().also { if (fault == "ot") it.put("ot") }).put("warnings", org.json.JSONArray())
            arr.put(d)
        }
        return JSONObject().put("state", state).put("state_message", stateMessage).put("drivers", arr).put("errors", org.json.JSONArray()).put("at", System.currentTimeMillis())
    }

    fun profileJson(): JSONObject = JSONObject()
        .put("state", state).put("state_message", stateMessage)
        .put("version", VERSION).put("config_file", configFile.path)
        .put("probe", JSONObject().put("present", true).put("type", "bltouch").put("x_offset", -44.0).put("y_offset", -5.0).put("z_offset", probeZOffset).put("samples", 1.0))
        .put("bed_mesh", JSONObject().put("present", true).put("profile_name", meshProfile ?: "")
            .put("profiles", JSONArray(meshProfiles.keys.sorted())).put("mesh_min", JSONArray(listOf(15.0, 15.0))).put("mesh_max", JSONArray(listOf(190.0, 215.0)))
            .put("grid", JSONArray(listOf(5, 5))).put("z_min", meshMatrix.minOf { r -> r.min() }).put("z_max", meshMatrix.maxOf { r -> r.max() }).put("probe_count", "5,5").put("algorithm", "bicubic"))
        .put("heaters", JSONObject().put("extruder", JSONObject().put("min_temp", 0.0).put("max_temp", 250.0))
            .put("heater_bed", JSONObject().put("min_temp", 0.0).put("max_temp", 130.0)))
        .put("limits", JSONObject().put("x_min", 0.0).put("x_max", 235.0).put("y_min", 0.0).put("y_max", 235.0).put("z_min", 0.0).put("z_max", 250.0))
        .put("max_velocity", 300.0).put("max_accel", 3000.0).put("square_corner_velocity", 5.0)
        .put("homed_axes", if (homed) "xyz" else "")
        .put("safe_z_home", JSONObject().put("xy", JSONArray(listOf(154.0, 115.0))).put("z_hop", 10.0))
        .put("mcu", JSONObject().put("name", "mcu").put("version", MCU_VERSION).put("serial", "/dev/ttyACM0").put("baud", 250000)
            .put("build_versions", "gcc: (fake) 10.3.1 binutils: (fake) 2.38").put("mcu", "stm32g0b1xx").put("clock_freq", 64000000))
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
            .put("save_config_pending", savePending || unsavedProfiles.isNotEmpty())
            .put("save_config_pending_items", JSONArray((if (savePending) listOf("extruder") else emptyList<String>()) + unsavedProfiles.sorted().map { "bed_mesh $it" }))
            .put("toolhead", JSONObject().put("position", JSONArray(listOf(x, y, z, e))).put("homed_axes", axes).put("max_velocity", maxVelocity).put("max_accel", maxAccel)
                .put("square_corner_velocity", 5.0).put("minimum_cruise_ratio", 0.5)
                .put("axis_minimum", JSONArray(listOf(0.0, 0.0, -3.0))).put("axis_maximum", JSONArray(listOf(235.0, 235.0, 250.0))))
            .put("gcode_move", JSONObject().put("homing_origin", JSONArray(listOf(originX, originY, originZ, 0.0))).put("absolute_coordinates", absolute).put("absolute_extrude", true)
                .put("speed_factor", 1.0).put("extrude_factor", 1.0))
            .put("heaters", JSONObject().put("extruder", heater(hotend, hotendTarget, 250.0).put("can_extrude", hotend >= 170).put("pressure_advance", pressureAdvance).put("pressure_advance_smooth_time", 0.04))
                .put("heater_bed", heater(bed, bedTarget, 130.0)))
            .put("fans", fans)
            .put("probe", JSONObject().put("present", true).put("type", "bltouch").put("x_offset", -44.0).put("y_offset", -5.0).put("z_offset", probeZOffset))
            .put("bed_mesh", JSONObject().put("present", true).put("profile_name", meshProfile ?: JSONObject.NULL).put("profiles", JSONArray(meshProfiles.keys.sorted()))
                .put("mesh_min", JSONArray(listOf(30.0, 30.0))).put("mesh_max", JSONArray(listOf(190.0, 190.0))).put("grid", JSONArray(listOf(5, 5)))
                .put("z_min", if (meshLoaded) meshMatrix.minOf { r -> r.min() } else JSONObject.NULL).put("z_max", if (meshLoaded) meshMatrix.maxOf { r -> r.max() } else JSONObject.NULL))
            .put("manual_probe", JSONObject().put("is_active", manualActive).put("z_position", if (manualActive) manualZ else JSONObject.NULL))
            .put("steppers_enabled", JSONObject().put("stepper_x", steppersOn).put("stepper_y", steppersOn).put("stepper_z", steppersOn).put("extruder", steppersOn))
            .put("settings", JSONObject().put("steppers", steppers).put("max_z_velocity", 5.0).put("max_z_accel", 100.0).put("config_file", configFile.path)
                .put("pid", JSONObject().put("extruder", JSONObject().put("control", "pid").put("kp", 21.03).put("ki", 1.38).put("kd", 80.12))
                    .put("heater_bed", JSONObject().put("control", "pid").put("kp", 54.027).put("ki", 0.77).put("kd", 948.182)))
                .put("run_current", JSONObject().put("tmc2209 stepper_x", 0.58).put("tmc2209 stepper_y", 0.58).put("tmc2209 stepper_z", 0.58).put("tmc2209 extruder", 0.65)))
            .put("errors", JSONArray())
            .put("idle_timeout", JSONObject().put("state", if (busy) "Printing" else if (idleActive) "Ready" else "Idle").put("timeout_s", idleTimeoutS).put("printing_time", 0.0)
                .put("idle_s", if (lastMoveAt == 0L) 0.0 else (System.currentTimeMillis() - lastMoveAt) / 1000.0).put("toolhead_busy", busy))
            .put("heater_max_duration_s", 3.0)
            .also { o -> lastEndstops?.let { o.put("endstops", it) } }
    }

    /** What `klipper_link.mesh_json` returns: the matrix and klippy's interpolated height at each probe XY asked for. */
    fun meshJson(points: List<Pair<Double, Double>>): JSONObject {
        val name = meshProfile
        val m = meshMatrix
        val flat = m.flatMap { it.toList() }
        val at = JSONArray()
        if (name != null) for ((x, y) in points) at.put(JSONObject().put("x", x).put("y", y).put("z", interpolate(m, x, y)))
        return JSONObject().put("present", true).put("profile_name", name ?: JSONObject.NULL).put("profiles", JSONArray(meshProfiles.keys.sorted()))
            .put("saved", name != null && name !in unsavedProfiles)
            .put("mesh_min", if (name != null) JSONArray(listOf(30.0, 30.0)) else JSONObject.NULL).put("mesh_max", if (name != null) JSONArray(listOf(190.0, 190.0)) else JSONObject.NULL)
            .put("mesh_matrix", if (name != null) JSONArray(m.map { r -> JSONArray(r.toList()) }) else JSONArray())
            .put("probed_matrix", if (name != null) JSONArray(m.map { r -> JSONArray(r.toList()) }) else JSONArray())
            .put("grid", if (name != null) JSONArray(listOf(5, 5)) else JSONObject.NULL)
            .put("z_min", if (name != null) flat.min() else JSONObject.NULL).put("z_max", if (name != null) flat.max() else JSONObject.NULL).put("at", at)
    }

    /** The bed itself, in the probe's bed XY: the stored default shape plus the unmapped tilt. Heights as klippy stores them (trigger minus z_offset). */
    private fun bedHeight(px: Double, py: Double): Double = shape(px, py) + bedTilt * (px - 110.0) / 80.0 + bedShift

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

    private fun idleWatch() {
        while (true) {
            Thread.sleep(200)
            if (idleActive && !busy && state == "ready" && System.currentTimeMillis() - lastMoveAt > idleTimeoutS * 1000) {
                // [idle_timeout]'s default gcode: TURN_OFF_HEATERS then M84 (the motors off, so nothing is homed any more)
                hotendTarget = 0.0; bedTarget = 0.0; steppersOn = false; homed = false; idleActive = false; idleFired++
                commandLog.add("(idle_timeout fired)")
            }
        }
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
            "G28" -> { sleep(); touch(); x = 154.0; y = 115.0; z = 10.0; if (words.size == 1) { x = 0.0; y = 0.0 }; homed = true; steppersOn = true }
            "G0", "G1" -> {
                // klippy checks homing only for a move that changes X, Y or Z (toolhead Move.is_kinematic_move): an E-only move is allowed unhomed
                if (!homed && (p('X') != null || p('Y') != null || p('Z') != null)) { emit("!! Must home axis first: ${fmt(x)} ${fmt(y)} ${fmt(z)} [${fmt(e)}]"); emit("ok"); return }
                p('E')?.let { extrudedMm += it; e += it }
                val nx = p('X')?.let { if (absolute) it else x + it } ?: x
                val ny = p('Y')?.let { if (absolute) it else y + it } ?: y
                val nz = p('Z')?.let { if (absolute) it else z + it } ?: z
                if (nx < 0 || nx > 235 || ny < 0 || ny > 235 || nz < 0 || nz > 250) { emit("!! Move out of range: ${fmt(nx)} ${fmt(ny)} ${fmt(nz)} [${fmt(e)}]"); emit("ok"); return }
                sleep(); touch(); x = nx; y = ny; z = nz
            }
            "G90" -> absolute = true
            "G91" -> absolute = false
            "FAKE_SLOW" -> pause(kv("MS")?.toDoubleOrNull() ?: 0.0)      // a command that is not on the known-slow list but outlives the call
            "G4" -> pause(p('P') ?: 0.0)      // klippy's G4 only queues the dwell and M400 waits for it; the fake just blocks here
            "BED_MESH_CALIBRATE" -> {
                if (!homed) { emit("!! Must home axis first: ${fmt(x)} ${fmt(y)} ${fmt(z)} [${fmt(e)}]"); emit("ok"); return }
                val ms = (kv("FAKE_MS")?.toDoubleOrNull() ?: 4000.0)
                val name = kv("PROFILE") ?: "default"
                meshProfile = null            // klippy clears the active mesh first: a mesh built part-way is never half used
                busy = true
                try { for (i in 1..4) { pause(ms / 4); emit("// probe at ${15 * i}.000,${15 * i}.000 is z=0.0${i}0000") } } finally { busy = false; touch() }
                // heights as the bed really is now (tilt included), 5 x 5 probe points 30..190
                val m = Array(5) { j -> DoubleArray(5) { i -> bedHeight(30.0 + 40.0 * i, 30.0 + 40.0 * j) } }
                meshMatrix = m; meshProfiles[name] = m; meshProfile = name
                unsavedProfiles.add(name)     // klippy keeps the new mesh in memory until SAVE_CONFIG writes it
                emit("// Mesh Bed Leveling Complete")
            }
            "PROBE" -> probeCmd(words, 1, false)
            "PROBE_ACCURACY" -> probeCmd(words, (kv("SAMPLES")?.toDoubleOrNull() ?: 10.0).toInt().coerceIn(1, 100), true)
            "QUERY_PROBE" -> emit("// probe: $probeState")
            "BLTOUCH_DEBUG" -> {
                when (kv("COMMAND")?.lowercase()) {
                    "pin_down" -> pinDeployed = true
                    "pin_up" -> pinDeployed = false
                    "reset" -> { pinDeployed = false; probeState = "open" }
                    else -> { emit("!! Invalid BLTOUCH_DEBUG command: ${kv("COMMAND")}"); emit("ok"); return }
                }
                emit("// Sending BLTOUCH_DEBUG COMMAND=${kv("COMMAND")}")
            }
            "PROBE_CALIBRATE" -> {
                if (!homed) { emit("!! Must home axis first: ${fmt(x)} ${fmt(y)} ${fmt(z)} [${fmt(e)}]"); emit("ok"); return }
                if (manualActive) { emit("!! Already in a manual Z probe. Use ABORT to abort it."); emit("ok"); return }
                if (probeOnce(listOf(w), false)) {
                    val tz = lastProbeNativeZ
                    // klippy then moves the nozzle over the probed bed point and starts a manual probe there at the trigger height
                    x += -44.0; y += -5.0; z = tz - originZ
                    manualTriggerZ = tz; manualZ = tz; manualActive = true
                    emit(String.format(Locale.US, "// Z position: ?????? --> %.3f <-- ??????", manualZ))
                }
            }
            "TESTZ" -> {
                if (!manualActive) { emit("!! Manual probe not in progress"); emit("ok"); return }
                val arg = kv("Z")
                val d = arg?.toDoubleOrNull() ?: when (arg) { "+" -> 0.1; "-" -> -0.1; "++" -> 1.0; "--" -> -1.0; else -> { emit("!! Error on 'TESTZ': missing Z"); emit("ok"); return } }
                manualZ += d; z = manualZ - originZ; sleep()
                emit(String.format(Locale.US, "// Z position: ?????? --> %.3f <-- ??????", manualZ))
            }
            "ACCEPT" -> {
                if (!manualActive) { emit("!! Manual probe not in progress"); emit("ok"); return }
                manualActive = false
                val newOffset = manualTriggerZ - manualZ
                acceptedZOffset = newOffset; savePending = true
                emit(String.format(Locale.US, "// bltouch: z_offset: %.3f", newOffset)); emit("// The SAVE_CONFIG command will update the printer config file"); emit("// with the above and restart the printer.")
            }
            "ABORT" -> {
                if (!manualActive) { emit("!! Manual probe not in progress"); emit("ok"); return }
                manualActive = false
            }
            "SET_IDLE_TIMEOUT" -> { kv("TIMEOUT")?.toDoubleOrNull()?.let { idleTimeoutS = it } }
            "FAKE_BED" -> { kv("TILT")?.toDoubleOrNull()?.let { bedTilt = it }; kv("NOISE")?.toDoubleOrNull()?.let { probeNoise = it }; kv("FAIL")?.toIntOrNull()?.let { probeFailures = it }; kv("MS")?.toLongOrNull()?.let { probeMs = it }; kv("SHIFT")?.toDoubleOrNull()?.let { bedShift = it } }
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
            "FAKE_TMC" -> { val st = kv("STEPPER") ?: "stepper_x"; val v = kv("STATE") ?: "ok"; if (v == "ok") tmcFault.remove(st) else tmcFault[st] = v }
            "FAKE_PENDING" -> savePending = true
            "FAKE_PROBE" -> { kv("Z_OFFSET")?.toDoubleOrNull()?.let { probeZOffset = it }; if (kv("STATE") != null || kv("Z_OFFSET") == null) probeState = kv("STATE") ?: "open" }
            "TURN_OFF_HEATERS" -> { hotendTarget = 0.0; bedTarget = 0.0; hotend = 24.0; bed = 24.0 }
            "FAKE_PENDING_MESH" -> unsavedProfiles.add(kv("PROFILE") ?: "default")
            "FAKE_MCU_VERSION" -> MCU_VERSION = kv("V") ?: VERSION
            "FAKE_HOTEND_FAN" -> hotendFanPresent = (kv("PRESENT") ?: "1") != "0"
            "M104", "M109", "M140", "M190" -> {
                val t = p('S') ?: 0.0
                val hot = w == "M104" || w == "M109"
                val max = if (hot) 250.0 else 130.0
                if (t < 0 || t > max) { emit("!! Requested temperature (${fmt(t).trimEnd('0').trimEnd('.')}) out of range (0.0:$max)"); emit("ok"); return }
                if (hot) { hotendTarget = t; hotend = t.coerceAtLeast(24.0) } else { bedTarget = t; bed = t.coerceAtLeast(24.0) }
                touch()
            }
            "BED_MESH_PROFILE" -> {
                val load = kv("LOAD"); val save = kv("SAVE"); val remove = kv("REMOVE")
                when {
                    load != null -> { val m = meshProfiles[load]; if (m == null) { emit("!! bed_mesh: Unknown profile [$load]"); emit("ok"); return }; meshMatrix = m; meshProfile = load }
                    save != null -> { if (meshProfile == null) { emit("!! Unable to save to profile [$save]: no mesh is loaded"); emit("ok"); return }; meshProfiles[save] = meshMatrix; unsavedProfiles.add(save); meshProfile = save }
                    remove != null -> { if (meshProfiles.remove(remove) == null) { emit("!! bed_mesh: Unknown profile [$remove]"); emit("ok"); return }; unsavedProfiles.add(remove); if (meshProfile == remove) meshProfile = null }
                    else -> { emit("!! Invalid syntax"); emit("ok"); return }
                }
            }
            "BED_MESH_CLEAR" -> meshProfile = null
            "SAVE_CONFIG" -> {
                saveConfigCount++
                if (!savePending && unsavedProfiles.isEmpty()) { emit("ok"); return }      // klippy: nothing pending, nothing written, no restart
                acceptedZOffset?.let { probeZOffset = it; acceptedZOffset = null }; writeSaveConfig(); savePending = false; unsavedProfiles.clear(); emit("ok"); firmwareRestart(); emit("// Klipper state: Disconnect"); emit("// Klipper state: Ready"); return
            }
            "RESTART", "FIRMWARE_RESTART" -> { if (w == "FIRMWARE_RESTART") mcuBoots++; firmwareRestart(); emit("ok"); emit("// Klipper state: Disconnect"); emit("// Klipper state: Ready"); return }
            "M112", "EMERGENCY_STOP" -> { shutdown("Shutdown due to M112 command"); emit("ok"); return }
            "FAKE_ERROR" -> { emit("!! ${words.drop(1).joinToString(" ").ifEmpty { "Error evaluating 'gcode_macro': fake" }}") }
            else -> emit("// Unknown command:\"$w\"")
        }
        emit("ok")
    }

    @Volatile private var lastProbeNativeZ = 0.0
    private val lastProbeReadings = ArrayList<Double>()

    /** One probe at the current nozzle XY (probe XY = nozzle + offsets): the reply lines klippy prints. False when it failed (the error is emitted). */
    private fun probeOnce(words: List<String>, quietResult: Boolean): Boolean {
        if (!homed) { emit("!! Must home axis first: ${fmt(x)} ${fmt(y)} ${fmt(z)} [${fmt(e)}]"); return false }
        if (probeFailures > 0) { probeFailures--; emit("!! Probe triggered prior to movement"); return false }
        val px = x - 44.0; val py = y - 5.0
        val nativeZ = z + originZ
        val k = probeCount++
        val trig = probeZOffset + bedHeight(px, py) + probeNoise * ((k % 3) - 1)
        if (nativeZ < trig) { emit("!! Probe triggered prior to movement"); return false }
        sleep(); if (probeMs > 0) Thread.sleep(probeMs)
        lastProbeNativeZ = trig; z = trig - originZ; touch()
        lastProbeReadings.add(trig)
        emit(String.format(Locale.US, "// probe: at %.3f,%.3f bed will contact at z=%.6f", x, y, trig - probeZOffset))   // klippy prints the bed height (trigger minus z_offset), not the trigger height
        return true
    }

    private fun probeCmd(words: List<String>, samples: Int, accuracy: Boolean) {
        busy = true
        try {
            lastProbeReadings.clear()
            val startZ = z
            for (i in 1..samples) {
                if (!probeOnce(words, false)) return
                if (i < samples) z = startZ         // klippy lifts between samples
            }
            if (accuracy) {
                val v = lastProbeReadings.map { it - probeZOffset }.sorted(); val mean = v.average()
                val median = if (v.size % 2 == 1) v[v.size / 2] else (v[v.size / 2 - 1] + v[v.size / 2]) / 2
                val sd = Math.sqrt(v.sumOf { (it - mean) * (it - mean) } / maxOf(1, v.size - 1))
                emit(String.format(Locale.US, "// probe accuracy results: maximum %.6f, minimum %.6f, range %.6f, average %.6f, median %.6f, standard deviation %.6f", v.last(), v.first(), v.last() - v.first(), mean, median, sd))
            } else emit(String.format(Locale.US, "// Result: at %.3f,%.3f estimate contact at z=%.6f", x + 0.0, y + 0.0, lastProbeNativeZ - probeZOffset))
        } finally { busy = false }
    }

    private fun tempLine(ok: Boolean) = String.format(Locale.US, "%sB:%.1f /%.1f T0:%.1f /%.1f", if (ok) "ok " else "", bed, bedTarget, hotend, hotendTarget)
    private fun fmt(v: Double) = String.format(Locale.US, "%.3f", v)
    private fun sleep() { val d = FakeMarlin.shared.lineDelayMs; if (d > 0) Thread.sleep(d) }
    /** Time passing in the firmware, scaled like the Marlin fake's (`time_scale`). */
    private fun pause(ms: Double) { val t = (ms / maxOf(0.01, FakeMarlin.shared.timeScale)).toLong(); if (t > 0) Thread.sleep(t) }

    companion object {
        /** The stored bed shape in the probe's bed XY (5 x 5 points, 30..190 mm): -0.21 at the front left to 0.34 at the back right. */
        fun shape(px: Double, py: Double): Double {
            val i = ((px - 30.0) / 40.0).coerceIn(0.0, 4.0); val j = ((py - 30.0) / 40.0).coerceIn(0.0, 4.0)
            return -0.21 + 0.55 * (i + j) / 8.0
        }
        fun defaultMatrix(): Array<DoubleArray> = Array(5) { j -> DoubleArray(5) { i -> shape(30.0 + 40.0 * i, 30.0 + 40.0 * j) } }
        /** Bilinear height of [m] (rows = Y, columns = X, probe XY 30..190) at a probe bed position. */
        fun interpolate(m: Array<DoubleArray>, px: Double, py: Double): Double {
            val fi = ((px - 30.0) / 40.0).coerceIn(0.0, 4.0); val fj = ((py - 30.0) / 40.0).coerceIn(0.0, 4.0)
            val i0 = minOf(fi.toInt(), 3); val j0 = minOf(fj.toInt(), 3); val a = fi - i0; val b = fj - j0
            return m[j0][i0] * (1 - a) * (1 - b) + m[j0][i0 + 1] * a * (1 - b) + m[j0 + 1][i0] * (1 - a) * b + m[j0 + 1][i0 + 1] * a * b
        }
        const val VERSION = "v0.12.0-fake-0-gabcdef"
        /** The MCU image the fake board reports: built from the same revision as the fake klippy (FAKE_MCU_VERSION V= changes it). */
        @Volatile var MCU_VERSION = VERSION
        const val AUTOSAVE_HEADER = "\n#*# <---------------------- SAVE_CONFIG ---------------------->\n#*# DO NOT EDIT THIS BLOCK OR BELOW. The contents are auto-generated.\n#*#\n"
        /** (regular part, the SAVE_CONFIG block below the header without the header); the block is empty when there is none. */
        fun splitAutosave(text: String): Pair<String, String> {
            val i = text.indexOf(AUTOSAVE_HEADER)
            return if (i < 0) text to "" else text.substring(0, i) to text.substring(i + AUTOSAVE_HEADER.length)
        }
        fun seedConfig(zOffset: Double): String = "# fake-klipper printer.cfg: the test backend's config (not a real machine config)\n" +
            "[mcu]\nserial: /dev/ttyACM0\n\n[printer]\nkinematics: cartesian\nmax_velocity: 300\nmax_accel: 3000\n\n" +
            "[bltouch]\nsensor_pin: ^PC14\ncontrol_pin: PA1\nx_offset: -44\ny_offset: -5\n\n[bed_mesh]\nmesh_min: 30, 30\nmesh_max: 190, 190\nprobe_count: 5, 5\n" +
            AUTOSAVE_HEADER + String.format(Locale.US, "#*# [bltouch]\n#*# z_offset = %.3f\n#*#\n#*# [bed_mesh default]\n#*# version = 1\n#*# points =\n#*# \t-0.210000, -0.141250, -0.072500, -0.003750, 0.065000\n#*# x_count = 5\n#*# y_count = 5\n", zOffset)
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
        if (!isOpen) throw java.io.IOException("not open")
        if (k.failNextM110Write && line.startsWith("M110")) { k.failNextM110Write = false; throw java.io.IOException("write failed: simulated (-1 of ${line.length + 1} bytes)") }
        linesWritten++; k.feed(line)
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
    override fun klipperDrivers(): JSONObject = k.driversJson()
    override fun klipperMesh(points: List<Pair<Double, Double>>): JSONObject = k.meshJson(points)
    override fun info(): Map<String, Any?> = mapOf("backend" to kind, "open" to isOpen, "sim_state" to k.state, "sim_homed" to k.homed,
        "sim_x" to k.x, "sim_y" to k.y, "sim_z" to k.z, "sim_fan" to k.fan, "sim_steppers_on" to k.steppersOn, "sim_origin_z" to k.originZ,
        "sim_max_accel" to k.maxAccel, "sim_max_velocity" to k.maxVelocity, "sim_pressure_advance" to k.pressureAdvance, "sim_e_rotation" to k.eRotation,
        "sim_save_pending" to k.savePending, "sim_save_config_count" to k.saveConfigCount, "sim_hotend_target" to k.hotendTarget, "sim_bed_target" to k.bedTarget,
        "sim_lines_processed" to k.linesProcessed, "sim_extruded_mm" to k.extrudedMm, "sim_idle_fired" to k.idleFired, "sim_idle_timeout" to k.idleTimeoutS, "sim_probe_count" to k.probeCount,
        "sim_mesh_profile" to k.meshProfile, "sim_manual_probe" to k.manualActive,
        "sim_mcu_boots" to k.mcuBoots, "sim_probe_z_offset" to k.probeZOffset, "sim_state_message" to k.stateMessage)
}
