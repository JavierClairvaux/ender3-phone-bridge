package com.javcabr.printerbridge.printer

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Batch 5 (`file_info`, `preflight_check`): what a G-code file says about itself, read in one pass without running anything.
 * The slicer header (Cura `;TIME:` / `;LAYER_COUNT:` / `;Filament used:`, PrusaSlicer and OrcaSlicer `; estimated printing time ... =`,
 * `; filament used [mm] =`, `; total layers count =` ...), the temperatures the commands set, the bounds of the extruding moves, and
 * what the start code does before the first layer: homing, leveling (`M420`, `G29`, `BED_MESH_*`), heat waits, and macro calls whose
 * contents live in printer.cfg (Klipper) and cannot be checked from the file. Values not found are null, never guessed.
 */
object GcodeFileInfo {
    private val num = "(-?\\d+(?:\\.\\d+)?)"
    private val prusaTime = Regex("estimated printing time(?: \\(normal mode\\))?\\s*[=:]\\s*(.+)", RegexOption.IGNORE_CASE)
    private val curaTime = Regex("^;TIME:(\\d+)")
    private val curaFil = Regex("^;Filament used:\\s*$num\\s*m", RegexOption.IGNORE_CASE)
    private val filMm = Regex("^;\\s*(?:total )?filament used \\[mm\\]\\s*=\\s*$num", RegexOption.IGNORE_CASE)
    private val filG = Regex("^;\\s*(?:total )?filament used \\[g\\]\\s*=\\s*$num", RegexOption.IGNORE_CASE)
    private val filCm3 = Regex("^;\\s*(?:total )?filament used \\[cm3\\]\\s*=\\s*$num", RegexOption.IGNORE_CASE)
    private val curaLayerH = Regex("^;Layer height:\\s*$num", RegexOption.IGNORE_CASE)
    private val prusaLayerH = Regex("^;\\s*layer_height\\s*=\\s*$num")
    private val curaLayers = Regex("^;LAYER_COUNT:(\\d+)")
    private val orcaLayers = Regex("^;\\s*total layers? (?:count|number)\\s*[=:]\\s*(\\d+)", RegexOption.IGNORE_CASE)
    private val genBy = Regex("^;\\s*generated (?:by|with)\\s+(.+)", RegexOption.IGNORE_CASE)
    private val flavor = Regex("^;FLAVOR:(\\S+)")
    private val headerTemp = Regex("^;\\s*(first_layer_temperature|temperature|first_layer_bed_temperature|bed_temperature|nozzle_temperature_initial_layer|nozzle_temperature|bed_temperature_initial_layer_single|hot_plate_temp_initial_layer|hot_plate_temp)\\s*=\\s*$num")
    private val layerMark = Regex("^;(LAYER:-?\\d+|LAYER_CHANGE|layer num/total_layer_count|CHANGE_LAYER)", RegexOption.IGNORE_CASE)

    private val LEVELING = setOf("M420", "G29", "BED_MESH_CALIBRATE", "BED_MESH_PROFILE", "BED_MESH_CLEAR")
    /** Commands a Klipper start block uses that are not user macros. */
    private val KLIPPER_BUILTINS = setOf("BED_MESH_CALIBRATE", "BED_MESH_PROFILE", "BED_MESH_CLEAR", "SET_HEATER_TEMPERATURE", "TEMPERATURE_WAIT", "SET_GCODE_OFFSET",
        "SET_VELOCITY_LIMIT", "SET_PRESSURE_ADVANCE", "SET_FAN_SPEED", "TURN_OFF_HEATERS", "SET_PRINT_STATS_INFO", "EXCLUDE_OBJECT_DEFINE", "EXCLUDE_OBJECT_START",
        "EXCLUDE_OBJECT_END", "SET_RETRACTION", "SET_IDLE_TIMEOUT", "Z_TILT_ADJUST", "QUAD_GANTRY_LEVEL", "SET_EXTRUDER_ROTATION_DISTANCE", "M117", "M73")

    private fun d(v: String?) = v?.toDoubleOrNull()

    /** "1d 2h 3m 4s" / "25m 3s" / "1h 2m" in seconds; null when it does not parse. */
    fun durationS(t: String): Long? {
        var total = 0L; var any = false
        for (m in Regex("(\\d+)\\s*([dhms])").findAll(t.lowercase())) {
            any = true
            val n = m.groupValues[1].toLong()
            total += when (m.groupValues[2]) { "d" -> n * 86400; "h" -> n * 3600; "m" -> n * 60; else -> n }
        }
        return if (any) total else null
    }

    fun read(f: File): JSONObject {
        var slicer: String? = null; var flav: String? = null
        var timeS: Long? = null; var timeSrc: String? = null
        var m73First: Int? = null
        var filM: Double? = null; var filMmV: Double? = null; var filGV: Double? = null; var filCm3V: Double? = null
        var layerH: Double? = null; var layers: Int? = null; var layersSrc: String? = null; var layerMarks = 0
        val header = JSONObject()
        var hotFirst: Double? = null; var hotMax: Double? = null; var bedFirst: Double? = null; var bedMax: Double? = null
        var commands = 0; var lineCount = 0
        // start code (before the first layer marker, or before the first extruding XY move when there is none)
        var inStart = true
        val firstCmds = JSONArray()
        var homeAt: Int? = null; var homeCmd: String? = null
        val leveling = JSONArray()
        var heatWaitAt: Int? = null; var bedWaitAt: Int? = null; var firstExtrudeAt: Int? = null
        val macros = LinkedHashMap<String, String>()
        // position tracking for the bounds of extruding moves
        var absXyz = true; var absE = true
        var x = 0.0; var y = 0.0; var z = 0.0; var e = 0.0
        var xMin = Double.MAX_VALUE; var xMax = -Double.MAX_VALUE; var yMin = Double.MAX_VALUE; var yMax = -Double.MAX_VALUE; var zMax = -Double.MAX_VALUE
        var anyExtrude = false; var g92Xyz = false

        f.bufferedReader().useLines { seq ->
            for (raw in seq) {
                lineCount++
                val line = raw.trim()
                if (line.isEmpty()) continue
                if (line.startsWith(";")) {
                    if (layerMark.containsMatchIn(line)) { layerMarks++; inStart = false }
                    if (slicer == null) genBy.find(line)?.let { slicer = it.groupValues[1].trim() }
                    if (slicer == null && line.startsWith(";Generated with ")) slicer = line.removePrefix(";Generated with ").trim()
                    if (flav == null) flavor.find(line)?.let { flav = it.groupValues[1] }
                    if (timeS == null) curaTime.find(line)?.let { timeS = it.groupValues[1].toLong(); timeSrc = "slicer header ;TIME:" }
                    if (timeS == null) prusaTime.find(line)?.let { m -> durationS(m.groupValues[1])?.let { timeS = it; timeSrc = "slicer header (estimated printing time)" } }
                    curaFil.find(line)?.let { filM = d(it.groupValues[1]) }
                    filMm.find(line)?.let { filMmV = d(it.groupValues[1]) }
                    filG.find(line)?.let { filGV = d(it.groupValues[1]) }
                    filCm3.find(line)?.let { filCm3V = d(it.groupValues[1]) }
                    if (layerH == null) (curaLayerH.find(line) ?: prusaLayerH.find(line))?.let { layerH = d(it.groupValues[1]) }
                    if (layers == null) curaLayers.find(line)?.let { layers = it.groupValues[1].toInt(); layersSrc = "slicer header ;LAYER_COUNT:" }
                    if (layers == null) orcaLayers.find(line)?.let { layers = it.groupValues[1].toInt(); layersSrc = "slicer header (total layers)" }
                    headerTemp.find(line)?.let { m -> if (!header.has(m.groupValues[1])) header.put(m.groupValues[1], d(m.groupValues[2])) }
                    continue
                }
                val code = line.substringBefore(';').trim()
                if (code.isEmpty()) continue
                commands++
                val words = code.split(Regex("\\s+"))
                val w = words[0].uppercase()
                fun p(k: Char): Double? = words.drop(1).firstOrNull { it.length > 1 && it[0].uppercaseChar() == k }?.substring(1)?.toDoubleOrNull()
                fun kv(k: String): Double? = words.drop(1).firstOrNull { it.uppercase().startsWith("$k=") }?.substringAfter('=')?.toDoubleOrNull()
                if (inStart && firstCmds.length() < 40) firstCmds.put(code.take(100))
                when (w) {
                    "M104", "M109" -> (p('S') ?: p('R'))?.let { t -> if (hotFirst == null && t > 0) hotFirst = t; hotMax = maxOf(hotMax ?: t, t) }
                    "M140", "M190" -> (p('S') ?: p('R'))?.let { t -> if (bedFirst == null && t > 0) bedFirst = t; bedMax = maxOf(bedMax ?: t, t) }
                    "SET_HEATER_TEMPERATURE" -> {
                        val h = words.drop(1).firstOrNull { it.uppercase().startsWith("HEATER=") }?.substringAfter('=')?.lowercase()
                        kv("TARGET")?.let { t -> if (h == "extruder") { if (hotFirst == null && t > 0) hotFirst = t; hotMax = maxOf(hotMax ?: t, t) } else if (h == "heater_bed") { if (bedFirst == null && t > 0) bedFirst = t; bedMax = maxOf(bedMax ?: t, t) } }
                    }
                    "M73" -> if (m73First == null) p('R')?.let { m73First = it.toInt() }
                    "G90" -> absXyz = true
                    "G91" -> absXyz = false
                    "M82" -> absE = true
                    "M83" -> absE = false
                    "G92" -> { p('E')?.let { e = it }; if (p('X') != null || p('Y') != null || p('Z') != null) g92Xyz = true; p('X')?.let { x = it }; p('Y')?.let { y = it }; p('Z')?.let { z = it } }
                    "G0", "G1", "G2", "G3" -> {
                        val nx = p('X')?.let { if (absXyz) it else x + it } ?: x
                        val ny = p('Y')?.let { if (absXyz) it else y + it } ?: y
                        val nz = p('Z')?.let { if (absXyz) it else z + it } ?: z
                        val ev = p('E')
                        val extrudes = ev != null && (if (absE && absXyz) ev > e else ev > 0)
                        if (ev != null) e = if (absE && absXyz) ev else e + ev
                        if (extrudes && (nx != x || ny != y)) {
                            anyExtrude = true
                            xMin = minOf(xMin, x, nx); xMax = maxOf(xMax, x, nx); yMin = minOf(yMin, y, ny); yMax = maxOf(yMax, y, ny); zMax = maxOf(zMax, nz)
                            if (inStart) { firstExtrudeAt = firstExtrudeAt ?: commands; if (layerMarks == 0) inStart = false }
                        }
                        x = nx; y = ny; z = nz
                    }
                }
                if (inStart) {
                    if (w == "G28" && homeAt == null) { homeAt = commands; homeCmd = code }
                    if (w in LEVELING) leveling.put(JSONObject().put("command", code.take(80)).put("at", commands))
                    if ((w == "M109" || (w == "TEMPERATURE_WAIT" && code.uppercase().contains("EXTRUDER"))) && heatWaitAt == null) heatWaitAt = commands
                    if ((w == "M190" || (w == "TEMPERATURE_WAIT" && code.uppercase().contains("HEATER_BED"))) && bedWaitAt == null) bedWaitAt = commands
                    if (!Regex("^[GMTF]\\d+$").matches(w) && w !in KLIPPER_BUILTINS && w !in LEVELING && !macros.containsKey(w)) macros[w] = code.take(120)
                }
            }
        }
        if (layers == null && layerMarks > 0) { layers = layerMarks; layersSrc = "counted layer markers" }
        if (timeS == null && m73First != null) { timeS = m73First!! * 60L; timeSrc = "first M73 R (minutes)" }
        // macro arguments that look like temperatures (PRINT_START BED=60 EXTRUDER=210 ...)
        val macroArr = JSONArray()
        var macroHot: Double? = null; var macroBed: Double? = null
        for ((name, cmd) in macros) {
            val params = JSONObject()
            for (wd in cmd.split(Regex("\\s+")).drop(1)) if (wd.contains('=')) params.put(wd.substringBefore('=').uppercase(), wd.substringAfter('=').toDoubleOrNull() ?: wd.substringAfter('='))
            for (k in params.keys()) {
                val v = params.opt(k) as? Double ?: continue
                if (k.contains("BED")) macroBed = maxOf(macroBed ?: v, v)
                else if (k.contains("EXTRUDER") || k.contains("HOTEND") || k.contains("NOZZLE")) macroHot = maxOf(macroHot ?: v, v)
            }
            macroArr.put(JSONObject().put("name", name).put("call", cmd).put("params", params))
        }
        fun n(v: Any?) = v ?: JSONObject.NULL
        val levelingCmds = (0 until leveling.length()).map { leveling.getJSONObject(it).getString("command").uppercase() }
        val levelingSummary = when {
            levelingCmds.any { it.startsWith("G29") || it.startsWith("BED_MESH_CALIBRATE") } -> "builds a fresh mesh"
            levelingCmds.any { it.startsWith("M420") && Regex("S1").containsMatchIn(it) || it.startsWith("BED_MESH_PROFILE") && it.contains("LOAD=") } -> "loads the stored mesh"
            levelingCmds.any { it.startsWith("M420") && Regex("S0").containsMatchIn(it) || it.startsWith("BED_MESH_CLEAR") } -> "switches leveling off"
            else -> "none"
        }
        return JSONObject().put("file", f.name).put("bytes", f.length()).put("modified", f.lastModified())
            .put("slicer", n(slicer)).put("flavor", n(flav))
            .put("estimated_time_s", n(timeS)).put("estimated_time_source", n(timeSrc))
            .put("filament", JSONObject().put("mm", n(filMmV ?: filM?.let { it * 1000 })).put("g", n(filGV)).put("cm3", n(filCm3V)))
            .put("layer_height", n(layerH)).put("layers", n(layers)).put("layers_source", n(layersSrc))
            .put("temperatures", JSONObject().put("hotend_first", n(hotFirst)).put("hotend_max", n(hotMax)).put("bed_first", n(bedFirst)).put("bed_max", n(bedMax))
                .put("macro_hotend_max", n(macroHot)).put("macro_bed_max", n(macroBed)).put("header", header))
            .put("start", JSONObject().put("homes", homeAt != null).put("home_command", n(homeCmd))
                .put("leveling", leveling).put("leveling_summary", levelingSummary)
                .put("calls_m420", levelingCmds.any { it.startsWith("M420") })
                .put("waits_for_nozzle", heatWaitAt != null).put("waits_for_bed", bedWaitAt != null)
                .put("heats_before_extruding", firstExtrudeAt == null || (heatWaitAt != null && heatWaitAt!! < firstExtrudeAt!!))
                .put("macros", macroArr).put("first_commands", firstCmds)
                .put("ends_at", if (layerMarks > 0) "the first layer marker" else "the first extruding move"))
            .put("bounds", if (!anyExtrude) JSONObject.NULL else JSONObject().put("x_min", r3(xMin)).put("x_max", r3(xMax)).put("y_min", r3(yMin)).put("y_max", r3(yMax)).put("z_max", r3(zMax))
                .put("note", "extruding moves only" + if (g92Xyz) "; the file uses G92 on X/Y/Z, so these are in its own shifted coordinates" else ""))
            .put("commands", commands).put("lines", lineCount).put("m73_progress", m73First != null)
    }

    private fun r3(v: Double) = String.format(Locale.US, "%.3f", v).toDouble()
}
