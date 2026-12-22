package com.javcabr.printerbridge.printer

import android.util.Log
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.min
import kotlin.random.Random

/**
 * A simulated Ender 3 running Marlin 1.1.6, at the text-line level.
 *
 * Like the real machine it exists independently of any connection: opening or
 * closing a connection does not reset it (only [reboot] does), so heater
 * targets, position and line numbers survive a reconnect, which is exactly the
 * behaviour the DTR-safe real connection gives.
 *
 * Behaviour:
 *  - "ok" after each command, after [lineDelayMs] (moves also take that long).
 *  - N<line> ... *<checksum> framing is checked like Marlin: bad checksum or
 *    out-of-sequence line -> "Error:..." + "Resend: n" + "ok".
 *    [injectResendEvery] > 0 fakes a checksum error on every Nth numbered line.
 *  - Temperatures ramp toward M104/M140 targets (hotend ~2 C/s, bed ~0.7 C/s,
 *    times [timeScale]) and cool toward ambient; M109/M190 block and print
 *    temperature lines every second until reached; G28 prints "echo:busy".
 *  - Tracked XYZE position (G90/G91, M82/M83, G92), reported by M114.
 *  - [triggerError] "thermal_runaway" / "mintemp": emits Marlin's kill() error
 *    lines and halts (no more replies, like the real firmware).
 *  - M85 S<n> arms Marlin 1.1.6's inactivity kill(): after n (simulated) seconds
 *    without a command other than the read-only reports M105/M114/M115/M119/M503
 *    it prints "Error:KILL caused by too much inactive time - current command: M105"
 *    + "Error:Printer halted. kill() called!" and halts, as the real board did after
 *    a finished print. Heat waits (M109/M190) count as activity. M85 S0 disarms.
 *    (Which commands refresh the real timer is approximated: it is certain that M105
 *    does not.)
 *  - Marlin 1.1 positioning semantics: G90/G91 switch XYZ AND E (relative_mode),
 *    M82/M83 switch only E (axis_relative_modes[E]); E is relative if either says so.
 *    Tracks feedrate (F on G0/G1), fan (M106 S/M107), and refuses E moves below
 *    170 C ("echo: cold extrusion prevented", like PREVENT_COLD_EXTRUSION).
 *  - [commandLog]: every executed command (N/checksum stripped), for sequence tests.
 */
class FakeMarlin {
    @Volatile var lineDelayMs = 15L
    @Volatile var timeScale = 1.0
    @Volatile var reportDelayMs = 0L
    @Volatile var injectResendEvery = 0
    /**
     * Identity switch for M115: false = the Marlin 1.1.6.2 Ender 3 board (CH340), true = a Marlin 2.0.x
     * bugfix build as on the SKR Mini E3 V3.0 (native USB), which reports EMERGENCY_PARSER:1 and
     * AUTOLEVEL/Z_PROBE:0 like the real board (captured 2026-10-14). Everything else behaves the same.
     */
    @Volatile var marlin2 = false
    /**
     * SKR Mini E3 V3.0 + BLTouch as flashed from BTT's image (Marlin bugfix-2.0.x, Mar 11 2022 16:29:50):
     * implies the Marlin 2 identity, with AUTOLEVEL/Z_PROBE:1, the 235 x 235 x 250 soft limits and a
     * bilinear 5x5 leveling grid in M503. Off by default; the service sets it from the `fake_profile` extra.
     */
    @Volatile var skr = false

    @Volatile private var sink: ((String) -> Unit)? = null
    private val input = LinkedBlockingQueue<String>()

    // machine state
    @Volatile var hotend = AMBIENT; @Volatile var hotendTarget = 0.0
    @Volatile var bed = AMBIENT; @Volatile var bedTarget = 0.0
    @Volatile var x = 0.0; @Volatile var y = 0.0; @Volatile var z = 0.0; @Volatile var e = 0.0
    @Volatile var homed = false
    @Volatile var halted = false
    @Volatile var bootCount = 0
    @Volatile var linesProcessed = 0L
    /** Commands other than the read-only reports (so idle polling doesn't count). */
    @Volatile var nonReportCommands = 0L
    @Volatile var m85TimeoutS = 0.0
    @Volatile private var inactiveSimS = 0.0
    /** G91 (relative_mode): XYZ and E relative. */
    @Volatile var relativeAll = false
    /** M83 (axis_relative_modes[E]). */
    @Volatile var relativeE = false
    @Volatile var feedrate = 1500.0
    @Volatile var fan = 0
    @Volatile var coldExtrusionsPrevented = 0
    // Settings the batch-1 tools write and read back (M206 M851 M92 M301 M304 M204 M420 M900), with an EEPROM that M500 fills, M501 reloads and M502 defaults.
    @Volatile var m206z = DEFAULTS["m206z"]!!; @Volatile var m851z = DEFAULTS["m851z"]!!; @Volatile var stepsE = DEFAULTS["stepsE"]!!
    @Volatile var pidHotend = doubleArrayOf(21.03, 1.38, 80.12); @Volatile var pidBed = doubleArrayOf(54.03, 0.77, 948.18)
    @Volatile var accelPrint = DEFAULTS["accelPrint"]!!; @Volatile var accelTravel = DEFAULTS["accelTravel"]!!
    @Volatile var levelingOn = true
    @Volatile var linAdvK = 0.0
    @Volatile var steppersOn = false
    /** The BLTouch pin: TRIGGERED while stowed (the printer's convention), open when deployed. */
    @Volatile var probeStowed = true
    /** The bilinear mesh (5 x 5 over probe XY 30..190; rows = Y index j, columns = X index i): heights relative to the leveling base, as M503 lists them. */
    @Volatile var mesh: Array<DoubleArray> = defaultMesh()
    /** The real bed: an X tilt (mm across 80 mm) the stored mesh does not know about; probe scatter (mm); the number of G30 probes to fail ("Probing Failed"). */
    @Volatile var bedTilt = 0.0
    @Volatile var probeNoise = 0.0005
    @Volatile var probeFailures = 0
    /** Real milliseconds one G30 takes (FAKE_BED MS=). */
    @Volatile var probeMs = 0L
    /** What the firmware really adds on top of the mesh M503 lists (FAKE_BED MESH_SHIFT=): an uncorrected mesh, for mesh_verify. */
    @Volatile var meshHiddenShift = 0.0
    @Volatile var probeCount = 0
    /** Batch 5: M410 quickstops seen, and a one-shot failure of the next `M110` write (the "USB write failed" seen once at the start of a job). */
    @Volatile var quickstops = 0
    @Volatile var failNextM110Write = false
    val otherFans = IntArray(4)
    @Volatile var eepromWrites = 0
    private var eeprom: Map<String, Any>? = null
    private fun settingsSnapshot(): Map<String, Any> = mapOf("m206z" to m206z, "m851z" to m851z, "stepsE" to stepsE, "pidHotend" to pidHotend.copyOf(), "pidBed" to pidBed.copyOf(),
        "accelPrint" to accelPrint, "accelTravel" to accelTravel, "levelingOn" to levelingOn, "linAdvK" to linAdvK)
    @Suppress("UNCHECKED_CAST")
    private fun applySettings(m: Map<String, Any>) {
        m206z = m["m206z"] as Double; m851z = m["m851z"] as Double; stepsE = m["stepsE"] as Double; pidHotend = (m["pidHotend"] as DoubleArray).copyOf(); pidBed = (m["pidBed"] as DoubleArray).copyOf()
        accelPrint = m["accelPrint"] as Double; accelTravel = m["accelTravel"] as Double; levelingOn = m["levelingOn"] as Boolean; linAdvK = m["linAdvK"] as Double
    }
    private fun factoryDefaults() = mapOf<String, Any>("m206z" to DEFAULTS["m206z"]!!, "m851z" to DEFAULTS["m851z"]!!, "stepsE" to DEFAULTS["stepsE"]!!,
        "pidHotend" to doubleArrayOf(21.03, 1.38, 80.12), "pidBed" to doubleArrayOf(54.03, 0.77, 948.18), "accelPrint" to DEFAULTS["accelPrint"]!!, "accelTravel" to DEFAULTS["accelTravel"]!!,
        "levelingOn" to true, "linAdvK" to 0.0)
    val commandLog: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
    /** Test hook: state snapshot taken just BEFORE executing any command starting with one of these prefixes. */
    @Volatile var snapshotPrefixes: Set<String> = emptySet()
    val snapshots: MutableList<Pair<String, Map<String, Any>>> = java.util.Collections.synchronizedList(mutableListOf())
    fun state(): Map<String, Any> = mapOf("x" to x, "y" to y, "z" to z, "e" to e, "fan" to fan, "feedrate" to feedrate,
        "relativeAll" to relativeAll, "relativeE" to relativeE, "hotendTarget" to hotendTarget, "bedTarget" to bedTarget,
        "m85" to m85TimeoutS)
    private var lastN = 0L
    private var numberedCount = 0L
    private var injectedFor = -1L

    init {
        Thread(::commandLoop, "fake-marlin-cmd").apply { isDaemon = true; start() }
        Thread(::physicsLoop, "fake-marlin-physics").apply { isDaemon = true; start() }
    }

    fun attach(s: (String) -> Unit) { sink = s }
    fun detach() { sink = null; input.clear() }

    /** Host -> printer. */
    fun feed(line: String) { if (!halted) input.put(line) }

    private fun emit(s: String) { sink?.invoke(s) }

    fun reboot() {
        input.clear()
        synchronized(this) {
            hotendTarget = 0.0; bedTarget = 0.0; homed = false; halted = false
            lastN = 0; relativeAll = false; relativeE = false; fan = 0; bootCount++; m85TimeoutS = 0.0; inactiveSimS = 0.0
            applySettings(eeprom ?: factoryDefaults()); steppersOn = false; java.util.Arrays.fill(otherFans, 0)
        }
        Thread {
            Thread.sleep(300)
            listOf("start", "echo: External Reset", "Marlin 1.1.6.2 (simulated)",
                "echo: Last Updated: 2018-01-01 | Author: (PrinterBridge FakeMarlin)",
                "Compiled: Jan 1 2018", "echo: Free Memory: 2403  PlannerBufferBytes: 1232",
                "echo:SD init fail").forEach { emit(it); Thread.sleep(40) }
        }.start()
    }

    fun triggerError(kind: String) {
        if (kind == "drop_targets") { synchronized(this) { hotendTarget = 0.0; bedTarget = 0.0 }; return }   // a person set both targets to 0: no fault
        if (kind == "slow_reports") { reportDelayMs = 700L; return }       // temperature reports answer slowly (a degraded link)
        if (kind == "fast_reports") { reportDelayMs = 0L; return }
        if (kind == "tmc_y_low") { tmcYLow = true; return }                // MCP batch 6: M122 reports the Y driver as not answering (all LOW)
        if (kind == "tmc_ok") { tmcYLow = false; return }
        if (kind == "write_fail_once") { failNextM110Write = true; return }
        when (kind) {
            "mintemp" -> { emit("Error:MINTEMP triggered, system stopped! Heater_ID: 0"); emit("Error:Printer halted. kill() called!") }
            else -> { emit("Error:Thermal Runaway, system stopped! Heater_ID: 0"); emit("Error:Printer halted. kill() called!") }
        }
        synchronized(this) { halted = true; hotendTarget = 0.0; bedTarget = 0.0 }
        input.clear()
        Log.w(TAG, "simulated fatal error '$kind': printer halted")
    }

    private fun physicsLoop() {
        var last = System.nanoTime()
        while (true) {
            Thread.sleep(100)
            val now = System.nanoTime()
            val dt = (now - last) / 1e9 * timeScale
            last = now
            hotend = step(hotend, hotendTarget, 2.0 * dt, 0.03 * dt)
            bed = step(bed, bedTarget, 0.7 * dt, 0.01 * dt)
            inactiveSimS += dt
            if (m85TimeoutS > 0 && inactiveSimS > m85TimeoutS && !halted) {
                emit("Error:KILL caused by too much inactive time - current command: M105")
                emit("Error:Printer halted. kill() called!")
                synchronized(this) { halted = true; hotendTarget = 0.0; bedTarget = 0.0 }
                input.clear()
                Log.w(TAG, "M85 inactivity kill after ${"%.1f".format(inactiveSimS)} simulated s (timeout $m85TimeoutS s): printer halted")
            }
        }
    }

    private fun step(t: Double, target: Double, heatRate: Double, coolK: Double): Double {
        val goal = if (target > 0) target else AMBIENT
        val next = if (goal > t) t + min(heatRate, goal - t) else t + (goal - t) * min(1.0, coolK + 0.02)
        return next + (Random.nextDouble() - 0.5) * 0.1
    }

    private fun tempLine(ok: Boolean) = String.format(Locale.US,
        "%sT:%.2f /%.2f B:%.2f /%.2f @:%d B@:%d", if (ok) "ok " else "", hotend, hotendTarget, bed, bedTarget,
        if (hotendTarget > hotend) 127 else 0, if (bedTarget > bed) 127 else 0)

    /** Test hook: while true the simulated firmware doesn't process input (commands stay unanswered). */
    @Volatile var holdCommands = false

    private fun commandLoop() {
        while (true) {
            val raw = input.take()
            while (holdCommands) Thread.sleep(20)
            try { process(raw) } catch (t: Throwable) { Log.e(TAG, "fake marlin failed on '$raw'", t) }
        }
    }

    private fun checksum(s: String): Int { var cs = 0; for (c in s) cs = cs xor c.code; return cs and 0xFF }

    private fun process(raw: String) {
        if (halted) return
        var line = raw.trim()
        if (line.isEmpty()) return
        if (line.startsWith("N")) {
            val star = line.lastIndexOf('*')
            val m = Regex("^N(-?\\d+)\\s*(.*)$").find(if (star > 0) line.substring(0, star) else line)
            if (m == null || star < 0) {
                emit("Error:No Checksum with line number, Last Line: $lastN"); emit("Resend: ${lastN + 1}"); emit("ok"); return
            }
            val n = m.groupValues[1].toLong()
            val cmd = m.groupValues[2].trim()
            val given = line.substring(star + 1).trim().toIntOrNull()
            val isM110 = cmd.startsWith("M110")
            numberedCount++
            val inject = injectResendEvery > 0 && numberedCount % injectResendEvery == 0L && injectedFor != n && !isM110
            if (given != checksum(line.substring(0, star)) || inject) {
                if (inject) injectedFor = n
                emit("Error:checksum mismatch, Last Line: $lastN"); emit("Resend: ${lastN + 1}"); emit("ok"); return
            }
            if (!isM110 && n != lastN + 1) {
                emit("Error:Line Number is not Last Line Number+1, Last Line: $lastN"); emit("Resend: ${lastN + 1}"); emit("ok"); return
            }
            lastN = n
            line = cmd
        }
        val code = line.substringBefore(';').trim()
        execute(code)
        if (code.split(' ')[0].uppercase() !in REPORTS) inactiveSimS = 0.0   // long commands (G28) count until they finish
        linesProcessed++
    }

    private fun param(words: List<String>, key: Char): Double? =
        words.firstOrNull { it.length > 1 && it[0].uppercaseChar() == key }?.substring(1)?.toDoubleOrNull()

    private fun execute(cmd: String) {
        if (cmd.isEmpty()) { emit("ok"); return }
        val words = cmd.split(Regex("\\s+"))
        val code = words[0].uppercase()
        if (code !in REPORTS) {
            inactiveSimS = 0.0; nonReportCommands++
            if (snapshotPrefixes.any { cmd.startsWith(it) }) snapshots.add(cmd to state())
            synchronized(commandLog) { commandLog.add(cmd); if (commandLog.size > 5000) commandLog.removeAt(0) }
        }
        when (code) {
            "G0", "G1" -> {
                param(words, 'F')?.let { feedrate = it }
                param(words, 'X')?.let { x = if (relativeAll) x + it else it }
                param(words, 'Y')?.let { y = if (relativeAll) y + it else it }
                param(words, 'Z')?.let { z = if (relativeAll) z + it else it }
                param(words, 'E')?.let { ev ->
                    val newE = if (relativeAll || relativeE) e + ev else ev
                    if (newE != e && hotend < MIN_EXTRUDE_TEMP) { coldExtrusionsPrevented++; emit("echo: cold extrusion prevented") }
                    else e = newE
                }
                sleep(lineDelayMs); emit("ok")
            }
            "G28" -> {
                val end = System.currentTimeMillis() + (3000 / timeScale).toLong()
                while (System.currentTimeMillis() < end) { sleep(min(1000L, end - System.currentTimeMillis())); emit("echo:busy: processing") }
                x = 0.0; y = 0.0; z = 0.0; homed = true; steppersOn = true
                if (skr) levelingOn = true      // this firmware turns leveling ON after every G28
                emit("X:0.00 Y:0.00 Z:0.00 E:${fmt(e)} Count X:0 Y:0 Z:0"); emit("ok")
            }
            "FAKE_SLOW" -> {      // not on the known-slow list, but outlives the call
                val end = System.currentTimeMillis() + ((words.firstOrNull { it.uppercase().startsWith("MS=") }?.substring(3)?.toDoubleOrNull() ?: 0.0) / timeScale).toLong()
                while (System.currentTimeMillis() < end) sleep(min(500L, end - System.currentTimeMillis()))
                emit("ok")
            }
            "G29" -> {
                val end = System.currentTimeMillis() + ((param(words, 'S') ?: 3000.0) / timeScale).toLong()
                var n = 0
                while (System.currentTimeMillis() < end) { sleep(min(500L, end - System.currentTimeMillis())); emit("echo:busy: processing"); if (n++ % 2 == 0) emit("Bilinear Leveling Grid: probing point ${n / 2 + 1}") }
                mesh = Array(5) { j -> DoubleArray(5) { i -> bedDev(30.0 + 40.0 * i, 30.0 + 40.0 * j) } }; meshHiddenShift = 0.0
                levelingOn = true; emit("ok")
            }
            "G30" -> {
                if (!skr) { emit("echo:Unknown command: \"$cmd\""); emit("ok"); return }
                val px = param(words, 'X'); val py = param(words, 'Y')
                if (px != null && py != null) { x = px + 44.0; y = py + 5.0 }
                val bx = x - 44.0; val by = y - 5.0
                sleep(lineDelayMs * 3); if (probeMs > 0) sleep(probeMs)
                if (probeFailures > 0) { probeFailures--; emit("Error:Probing Failed"); emit("ok"); return }
                val k = probeCount++
                // the bed's native height under the probe: 3.3 (logical zero at the default home offset) plus how far the bed is from the base plane
                val native = -DEFAULTS["m206z"]!! + bedDev(bx, by) + probeNoise * ((k % 3) - 1)
                z = 5.0                                       // Marlin raises the probe after a point
                emit("Bed X: ${fmt(bx)} Y: ${fmt(by)} Z: ${String.format(Locale.US, "%.3f", native)}"); emit("ok")
            }
            "M401" -> { probeStowed = false; emit("ok") }
            "M402" -> { probeStowed = true; emit("ok") }
            "M421" -> {
                val i = param(words, 'I')?.toInt(); val j = param(words, 'J')?.toInt()
                if (i == null || j == null || i !in 0..4 || j !in 0..4) { emit("echo:M421 required parameter missing or out of range"); emit("ok"); return }
                val m = Array(5) { r -> mesh[r].copyOf() }
                param(words, 'Z')?.let { m[j][i] = it }; param(words, 'Q')?.let { m[j][i] += it }
                mesh = m; emit("ok")
            }
            "FAKE_BED" -> {
                words.drop(1).forEach { w -> val k = w.substringBefore('=').uppercase(); val v = w.substringAfter('=', "").toDoubleOrNull() ?: return@forEach
                    when (k) { "TILT" -> bedTilt = v; "NOISE" -> probeNoise = v; "FAIL" -> probeFailures = v.toInt(); "MESH_SHIFT" -> meshHiddenShift = v; "MS" -> probeMs = v.toLong() } }
                emit("ok")
            }
            "M303" -> {
                val end = System.currentTimeMillis() + ((param(words, 'S') ?: 3000.0) / timeScale).toLong()
                var n = 0
                while (System.currentTimeMillis() < end) { sleep(min(500L, end - System.currentTimeMillis())); emit("echo:busy: processing"); if (++n % 2 == 0) emit("bias: 95 d: 95 min: 195.00 max: 205.00") }
                emit("Kp: 22.20 Ki: 1.08 Kd: 114.00"); emit("ok")
            }
            "G90" -> { relativeAll = false; emit("ok") }
            "G91" -> { relativeAll = true; emit("ok") }
            "M82" -> { relativeE = false; emit("ok") }
            "M83" -> { relativeE = true; emit("ok") }
            "M106" -> { val v = (param(words, 'S') ?: 255.0).toInt(); val pi = (param(words, 'P') ?: 0.0).toInt(); if (pi == 0) fan = v else if (pi in otherFans.indices) otherFans[pi] = v; emit("ok") }
            "M107" -> { val pi = (param(words, 'P') ?: 0.0).toInt(); if (pi == 0) fan = 0 else if (pi in otherFans.indices) otherFans[pi] = 0; emit("ok") }
            "M17" -> { steppersOn = true; emit("ok") }
            "M84", "M18" -> { steppersOn = false; emit("ok") }
            "M206" -> { param(words, 'Z')?.let { m206z = it }; emit("ok") }
            "M851" -> { param(words, 'Z')?.let { m851z = it }; emit("ok") }
            "M92" -> { param(words, 'E')?.let { stepsE = it }; emit("ok") }
            "M301" -> { pidHotend = doubleArrayOf(param(words, 'P') ?: pidHotend[0], param(words, 'I') ?: pidHotend[1], param(words, 'D') ?: pidHotend[2]); emit("ok") }
            "M304" -> { pidBed = doubleArrayOf(param(words, 'P') ?: pidBed[0], param(words, 'I') ?: pidBed[1], param(words, 'D') ?: pidBed[2]); emit("ok") }
            "M204" -> { param(words, 'S')?.let { accelPrint = it; accelTravel = it }; param(words, 'P')?.let { accelPrint = it }; param(words, 'T')?.let { accelTravel = it }; emit("ok") }
            "M420" -> { param(words, 'S')?.let { levelingOn = it != 0.0 }; emit("ok") }
            "M900" -> { param(words, 'K')?.let { linAdvK = it }; emit("ok") }
            "M500" -> { eeprom = settingsSnapshot(); eepromWrites++; emit("echo:Settings Stored (123 bytes; crc 4567)"); emit("ok") }
            "M501" -> { eeprom?.let { applySettings(it) }; emit("echo:Stored settings retrieved (123 bytes; crc 4567)"); emit("ok") }
            "M502" -> { applySettings(factoryDefaults()); emit("echo:Hardcoded Default Settings Loaded"); emit("ok") }
            "G92" -> {
                param(words, 'X')?.let { x = it }; param(words, 'Y')?.let { y = it }
                param(words, 'Z')?.let { z = it }; param(words, 'E')?.let { e = it }
                if (words.size == 1) { x = 0.0; y = 0.0; z = 0.0; e = 0.0 }
                emit("ok")
            }
            "M104" -> { hotendTarget = param(words, 'S') ?: 0.0; emit("ok") }
            "M140" -> { bedTarget = param(words, 'S') ?: 0.0; emit("ok") }
            "M109" -> { hotendTarget = param(words, 'S') ?: param(words, 'R') ?: hotendTarget; waitFor { abs(hotend - hotendTarget) < 1.0 || hotendTarget <= 0 }; emit("ok") }
            "M190" -> { bedTarget = param(words, 'S') ?: param(words, 'R') ?: bedTarget; waitFor { bed >= bedTarget - 0.5 || bedTarget <= 0 }; emit("ok") }
            "M85" -> { m85TimeoutS = param(words, 'S') ?: 0.0; inactiveSimS = 0.0; emit("ok") }
            "M110" -> { param(words, 'N')?.let { lastN = it.toLong() }; emit("ok") }
            "M105" -> { if (reportDelayMs > 0) sleep(reportDelayMs); emit(tempLine(true)) }
            "M114" -> { emit("X:${fmt(x)} Y:${fmt(y)} Z:${fmt(z)} E:${fmt(e)} Count X:${(x * 80).toLong()} Y:${(y * 80).toLong()} Z:${Math.round(nativeZ() * 400)}"); emit("ok") }
            "M115" -> {
                if (marlin2 || skr) {
                    emit("FIRMWARE_NAME:Marlin bugfix-2.0.x (${if (skr) "Mar 11 2022 16:29:50" else "Oct 11 2022 14:32:21"}) SOURCE_CODE_URL:github.com/MarlinFirmware/Marlin PROTOCOL_VERSION:1.0 MACHINE_TYPE:Ender-3 EXTRUDER_COUNT:1 UUID:cede2a2f-41a2-4748-9b12-c55c62f367ff")
                    listOf("SERIAL_XON_XOFF:0", "BINARY_FILE_TRANSFER:0", "EEPROM:1", "VOLUMETRIC:1", "AUTOREPORT_POS:1",
                        "AUTOREPORT_TEMP:1", "PROGRESS:0", "PRINT_JOB:1", "AUTOLEVEL:${if (skr) 1 else 0}", "RUNOUT:0", "Z_PROBE:${if (skr) 1 else 0}",
                        "LEVELING_DATA:1", "BUILD_PERCENT:1", "SOFTWARE_POWER:0", "TOGGLE_LIGHTS:0",
                        "CASE_LIGHT_BRIGHTNESS:0", "EMERGENCY_PARSER:1", "HOST_ACTION_COMMANDS:1", "PROMPT_SUPPORT:1",
                        "SDCARD:1", "REPEAT:0", "SD_WRITE:1", "AUTOREPORT_SD_STATUS:1", "LONG_FILENAME:1",
                        "THERMAL_PROTECTION:1", "MOTION_MODES:0", "ARCS:1", "BABYSTEPPING:1", "CHAMBER_TEMPERATURE:0",
                        "COOLER_TEMPERATURE:0", "MEATPACK:0").forEach { emit("Cap:$it") }
                } else {
                    emit("FIRMWARE_NAME:Marlin FAKE-SIMULATOR (PrinterBridge FakeMarlin) SOURCE_CODE_URL:none PROTOCOL_VERSION:1.0 MACHINE_TYPE:Ender-3 (simulated) EXTRUDER_COUNT:1 UUID:00000000-0000-0000-0000-000000000000")
                    listOf("SERIAL_XON_XOFF:0", "EEPROM:1", "VOLUMETRIC:1", "AUTOREPORT_TEMP:0", "PROGRESS:0", "PRINT_JOB:1",
                        "AUTOLEVEL:0", "Z_PROBE:0", "LEVELING_DATA:0", "SOFTWARE_POWER:0", "TOGGLE_LIGHTS:0").forEach { emit("Cap:$it") }
                }
                emit("ok")
            }
            "M119" -> {
                emit("Reporting endstop status"); emit("x_min: ${if (x <= 0) "TRIGGERED" else "open"}"); emit("y_min: ${if (y <= 0) "TRIGGERED" else "open"}"); emit("z_min: ${if (z <= 0) "TRIGGERED" else "open"}")
                // the BLTouch reads TRIGGERED while stowed, open when deployed and free, and TRIGGERED again when the deployed pin touches the bed
                if (skr) emit("z_probe: ${if (probeStowed || nativeZ() <= -DEFAULTS["m206z"]!! + bedDev(x - 44.0, y - 5.0) - m851z) "TRIGGERED" else "open"}")
                emit("ok")
            }
            "M211" -> {
                if (skr) { emit("echo:  M211 S1 ; ON"); emit("echo:  Min:  X0.00 Y0.00 Z-3.30   Max:  X235.00 Y235.00 Z246.70") }
                else emit("Soft endstops: ON  Min: X0.00 Y0.00 Z0.00  Max: X220.00 Y220.00 Z250.00")
                emit("ok")
            }
            "M503" -> {
                val l = mutableListOf("echo:  G21    ; Units in mm", "echo:  M149 C ; Units in Celsius", "echo:Steps per unit:", "echo:  M92 X80.00 Y80.00 Z400.00 E93.00")
                l[3] = "echo:  M92 X80.00 Y80.00 Z400.00 E${fmt(stepsE)}"
                if (skr) l += listOf("echo:Maximum feedrates (units/s):", "echo:  M203 X500.00 Y500.00 Z10.00 E50.00", "echo:Maximum Acceleration (units/s2):", "echo:  M201 X500.00 Y500.00 Z100.00 E5000.00",
                    "echo:Acceleration (units/s2): P<print_accel> R<retract_accel> T<travel_accel>", "echo:  M204 P${fmt(accelPrint)} R500.00 T${fmt(accelTravel)}",
                    "echo:Advanced: B<min_segment_time_us> S<min_feedrate> T<min_travel_feedrate> J<junc_dev>", "echo:  M205 B20000.00 S0.00 T0.00 J0.01",
                    "echo:Home offset:", "echo:  M206 X0.00 Y0.00 Z${fmt(m206z)}", "echo:; Auto Bed Leveling:", "echo:  M420 S${if (levelingOn) 1 else 0} Z0.00 ; Leveling ${if (levelingOn) "ON" else "OFF"}") +
                    (0..4).flatMap { j -> (0..4).map { i -> "echo:  G29 W I$i J$j Z${String.format(Locale.US, "%.5f", mesh[j][i])}" } } +
                    listOf("echo:Z probe offset:", "echo:  M851 X-44.00 Y-5.00 Z${fmt(m851z)}",
                        "echo:Hotend PID:", "echo:  M301 P${fmt(pidHotend[0])} I${fmt(pidHotend[1])} D${fmt(pidHotend[2])}", "echo:Bed PID:", "echo:  M304 P${fmt(pidBed[0])} I${fmt(pidBed[1])} D${fmt(pidBed[2])}",
                        "echo:Stepper motor currents:", "echo:  M906 X580 Y580 Z580", "echo:Linear Advance:", "echo:  M900 K${fmt(linAdvK)}")
                l.forEach(::emit); emit("ok")
            }
            // batch 7: the board's SD card (M21 init, M20 list). The Marlin 2 boards have a card with G-code files and the FIRMWARE.CUR their bootloader left;
            // the Marlin 1.1.6 fake has none ("SD init fail", as its boot banner says). M20 L adds the long names (LONG_FILENAME_HOST_SUPPORT).
            "M21" -> { if (marlin2 || skr) emit("echo:SD card ok") else emit("echo:SD init fail"); emit("ok") }
            "M20" -> {
                if (!(marlin2 || skr)) { emit("echo:No SD card"); emit("ok"); return }
                val long = words.drop(1).any { it.uppercase() == "L" }
                emit("Begin file list")
                for ((short, size, name) in SD_FILES) emit(if (long) "$short $size $name" else "$short $size")
                emit("End file list"); emit("ok")
            }
            "M906" -> emit("ok")       // TMC currents: accepted (restore_settings re-applies the M503 line); the fake keeps no state for it
            "M410" -> { quickstops++; emit("ok") }
            "M73", "M117", "M220", "M221", "M205", "M201", "M203", "M400", "M413", "G4", "G21" -> { if (code == "G4") sleep(((param(words, 'P') ?: 0.0) / timeScale).toLong()); emit("ok") }
            "M122" -> {
                if (!skr) { emit("echo:Unknown command: \"$cmd\""); emit("ok"); return }
                m122().forEach { emit(it) }; emit("ok")
            }
            else -> { emit("echo:Unknown command: \"$cmd\""); emit("ok") }
        }
    }

    /** MCP batch 6: FakeMarlin's next M122 says the Y driver does not answer (see [triggerError] "tmc_y_low"). */
    @Volatile var tmcYLow = false

    /**
     * M122 of Marlin 2.0.9.x with TMC2209 on UART and TMC_DEBUG, laid out as Marlin's tmc_report_all() prints it (feature/tmc_util.cpp: a label,
     * then "\t" + value per axis, labels such as "Enabled\t" carry their own tab; DRVSTATUS flags print "*" or nothing) and followed by
     * test_tmc_connection() ("Testing X connection... OK", or "Error: All LOW" / "Error: All HIGH").
     */
    private fun m122(): List<String> {
        val on = if (steppersOn) "true" else "false"
        val yBad = tmcYLow
        fun row(label: String, vararg v: String) = label + v.joinToString("") { "\t$it" }
        return listOf(
            row("", "X", "Y", "Z", "E"),
            row("Address\t", "0", "2", "1", "3"),
            row("Enabled\t", on, on, on, on),
            row("Set current", "580", "580", "580", "650"),
            row("RMS current", "572", if (yBad) "0" else "572", "572", "636"),
            row("MAX current", "807", if (yBad) "0" else "807", "807", "897"),
            row("Run current", "17/31", "17/31", "17/31", "19/31"),
            row("Hold current", "8/31", "8/31", "8/31", "9/31"),
            row("CS actual", "8/31", if (yBad) "0/31" else "8/31", "8/31", "9/31"),
            row("PWM scale"),
            row("vsense\t", "1=.18", "1=.18", "1=.18", "1=.18"),
            row("stealthChop", "true", "true", "true", "false"),
            row("msteps\t", "16", "16", "16", "16"),
            row("interp\t", "true", "true", "true", "true"),
            row("tstep\t", "max", "max", "max", "max"),
            row("PWM thresh."),
            row("[mm/s]\t"),
            row("OT prewarn", "false", "false", "false", "false"),
            row("pwm scale sum", "11", "11", "11", "21"),
            row("pwm scale auto", "0", "0", "0", "0"),
            row("pwm offset auto", "36", "36", "36", "36"),
            row("pwm grad auto", "14", "14", "14", "14"),
            row("off time", "3", "3", "3", "3"),
            row("blank time", "24", "24", "24", "24"),
            row("hysteresis"),
            row(" -end\t", "-1", "-1", "-1", "-1"),
            row(" -start\t", "1", "1", "1", "1"),
            row("Stallguard thrs", "0", "0", "0", "0"),
            row("uStep count", "8", "8", "8", "8"),
            row("DRVSTATUS", "X", "Y", "Z", "E"),
            row("sg_result", "0", "0", "0", "0"),
            row("stst\t", "*", "*", "*", "*"),
            row("olb\t", "", "", "", ""),
            row("ola\t", "", "", "", ""),
            row("s2gb\t", "", "", "", ""),
            row("s2ga\t", "", "", "", ""),
            row("otpw\t", "", "", "", ""),
            row("ot\t", "", "", "", ""),
            row("157C\t", "", "", "", ""),
            row("150C\t", "", "", "", ""),
            row("143C\t", "", "", "", ""),
            row("120C\t", "", "", "", ""),
            row("s2vsa\t", "", "", "", ""),
            row("s2vsb\t", "", "", "", ""),
            "Driver registers:",
            "\tX\t0xC0:0C:00:00",
            "\tY\t" + if (yBad) "0x00:00:00:00\t Bad response!" else "0xC0:0C:00:00",
            "\tZ\t0xC0:0C:00:00",
            "\tE\t0xC0:0E:00:00",
            "",
            "Testing X connection... OK",
            "Testing Y connection... " + if (yBad) "Error: All LOW" else "OK",
            "Testing Z connection... OK",
            "Testing E connection... OK",
        )
    }

    /** The bed's height deviation (mm) at a probe bed XY: the stored-mesh shape plus the real tilt. */
    private fun bedDev(px: Double, py: Double): Double = interpolate(defaultMesh(), px, py) + bedTilt * (px - 110.0) / 80.0

    /** The nozzle's native Z (what the steppers count): logical minus the home offset, plus the mesh the firmware really applies while leveling is on. */
    private fun nativeZ(): Double = z - m206z + (if (levelingOn) interpolate(mesh, x, y) + meshHiddenShift else 0.0)

    private fun waitFor(done: () -> Boolean) {
        var lastReport = 0L
        while (!done() && !halted) {
            inactiveSimS = 0.0     // Marlin refreshes the inactivity timer while waiting for heaters
            val now = System.currentTimeMillis()
            if (now - lastReport >= 1000) {
                lastReport = now
                emit(String.format(Locale.US, " T:%.2f /%.2f B:%.2f /%.2f @:0 B@:0 W:?", hotend, hotendTarget, bed, bedTarget))
            }
            sleep(100)
        }
    }

    private fun fmt(v: Double) = String.format(Locale.US, "%.2f", v)
    private fun sleep(ms: Long) { if (ms > 0) Thread.sleep(ms) }

    companion object {
        fun defaultMesh(): Array<DoubleArray> = Array(5) { j -> DoubleArray(5) { i -> 0.01 * (i - j) } }
        /** Bilinear height of [m] (rows = Y, columns = X, probe XY 30..190) at a bed position. */
        fun interpolate(m: Array<DoubleArray>, px: Double, py: Double): Double {
            val fi = ((px - 30.0) / 40.0).coerceIn(0.0, 4.0); val fj = ((py - 30.0) / 40.0).coerceIn(0.0, 4.0)
            val i0 = minOf(fi.toInt(), 3); val j0 = minOf(fj.toInt(), 3); val a = fi - i0; val b = fj - j0
            return m[j0][i0] * (1 - a) * (1 - b) + m[j0][i0 + 1] * a * (1 - b) + m[j0 + 1][i0] * (1 - a) * b + m[j0 + 1][i0 + 1] * a * b
        }
        const val TAG = "PrinterBridge.fake"
        const val AMBIENT = 24.0
        val REPORTS = setOf("M105", "M114", "M115", "M119", "M503")
        /** The fake SD card of the Marlin 2 boards: (8.3 name, bytes, long name). */
        val SD_FILES = listOf(Triple("CUBE~1.GCO", 123456L, "cube.gcode"), Triple("BENCHY~1.GCO", 2345678L, "benchy.gcode"), Triple("FIRMWARE.CUR", 186412L, "FIRMWARE.CUR"))
        const val MIN_EXTRUDE_TEMP = 170.0
        val DEFAULTS = mapOf("m206z" to -3.3, "m851z" to -1.71, "stepsE" to 93.0, "accelPrint" to 500.0, "accelTravel" to 500.0)

        /** The one simulated machine, shared by every fake connection (it outlives connections). */
        val shared: FakeMarlin by lazy { FakeMarlin() }
    }
}

/** Fake backend: talks straight to the shared [FakeMarlin], no USB, no Python. */
class FakePrinterConnection(private val marlin: FakeMarlin = FakeMarlin.shared) : PrinterConnection {
    override val kind = "fake"
    @Volatile override var isOpen = false; private set
    @Volatile private var simulatedDisconnect = false
    private val out = LinkedBlockingQueue<String>()
    private var openedAt = 0L

    override fun open() {
        simulatedDisconnect = false
        out.clear()
        marlin.attach { out.put(it) }
        isOpen = true
        openedAt = System.currentTimeMillis()
    }

    override fun close() { isOpen = false; marlin.detach() }

    override fun writeLine(line: String) {
        if (simulatedDisconnect) throw java.io.IOException("USB device lost (simulated disconnect)")
        if (!isOpen) throw java.io.IOException("not open")
        if (marlin.failNextM110Write && line.startsWith("M110")) { marlin.failNextM110Write = false; throw java.io.IOException("USB write failed (-1 of ${line.length + 1} bytes)") }
        marlin.feed(line)
    }

    override fun readLine(timeoutMs: Long): String? {
        if (simulatedDisconnect) throw java.io.IOException("USB device lost (simulated disconnect)")
        return out.poll(timeoutMs, TimeUnit.MILLISECONDS)
    }

    override fun resetBoard() { marlin.reboot() }

    /** Simulates the USB cable being pulled: every later read/write throws. */
    fun simulateDisconnect() { simulatedDisconnect = true }

    override fun info(): Map<String, Any?> = mapOf(
        "backend" to kind, "open" to isOpen, "opened_at" to openedAt,
        "sim_line_delay_ms" to marlin.lineDelayMs, "sim_time_scale" to marlin.timeScale,
        "sim_inject_resend_every" to marlin.injectResendEvery, "sim_boot_count" to marlin.bootCount,
        "sim_halted" to marlin.halted, "sim_lines_processed" to marlin.linesProcessed,
        "sim_m85_timeout_s" to marlin.m85TimeoutS, "sim_non_report_commands" to marlin.nonReportCommands,
        "sim_x" to marlin.x, "sim_y" to marlin.y, "sim_z" to marlin.z, "sim_e" to marlin.e,
        "sim_fan" to marlin.fan, "sim_feedrate" to marlin.feedrate, "sim_relative_xyz" to marlin.relativeAll,
        "sim_relative_e" to marlin.relativeE, "sim_homed" to marlin.homed, "sim_hotend_target" to marlin.hotendTarget,
        "sim_bed_target" to marlin.bedTarget, "sim_m206z" to marlin.m206z, "sim_m851z" to marlin.m851z, "sim_steps_e" to marlin.stepsE,
        "sim_leveling_on" to marlin.levelingOn, "sim_steppers_on" to marlin.steppersOn, "sim_eeprom_writes" to marlin.eepromWrites, "sim_accel_print" to marlin.accelPrint,
        "sim_other_fans" to org.json.JSONArray(marlin.otherFans.toList()), "sim_lin_adv_k" to marlin.linAdvK, "sim_quickstops" to marlin.quickstops)

    override fun allowsMotion() = true
}
