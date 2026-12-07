package com.javcabr.printerbridge.printer

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentSkipListSet

/**
 * What this printer can do, built once per connection from `M115` ([BoardInfo]), `M211` (soft limits)
 * and `M503` (settings) plus the matching entry of the quirks registry. MCP tools consult it before
 * sending anything ([hasCap], [isMissing]); a command the firmware answered with `echo:Unknown command`
 * is remembered in [knownMissing] for the rest of the connection.
 *
 * `M211` and `M503` are parsed leniently: Marlin 1.1 and 2.x word these lines differently, so a field
 * that is not found is null (never a guess).
 */
class CapabilityProfile(
    val board: BoardInfo,
    val quirk: Quirk?,
    m211: List<String>,
    m503: List<String>,
    val notes: List<String>,
    /** Klipper only: what klippy reported about itself (`klipper_link.profile_json`); null on Marlin. */
    klipper: JSONObject? = null,
) {
    /** True when the board runs Klipper: the profile then comes from klippy, not from M115 capabilities, M211 and M503. */
    val isKlipper: Boolean = board.kind == "klipper"
    /** Latest klippy report; replaced by [updateKlipper] because the state changes (ready -> shutdown) after connect. */
    @Volatile var klipper: JSONObject? = klipper; private set
    fun updateKlipper(j: JSONObject) { klipper = j }

    val knownMissing: MutableSet<String> = ConcurrentSkipListSet((quirk?.knownMissing ?: emptySet()) +
        if (board.kind == "klipper") KlipperCompat.MARLIN_ONLY.keys else emptySet())

    /** Soft endstop limits from `M211`, e.g. `x_max` = 235.0; empty if the reply had none. */
    val limits: Map<String, Double> = parseLimits(m211)
    /** Marlin 1.1 prints "Soft endstops: ON"; Marlin 2 prints "M211 S1 ; ON". */
    val softEndstopsOn: Boolean? = m211.firstNotNullOfOrNull {
        Regex("Soft endstops:\\s*(ON|OFF)", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1)?.let { v -> v.uppercase() == "ON" }
            ?: Regex("M211\\s+S([01])").find(it)?.groupValues?.get(1)?.let { v -> v == "1" }
    }
    /** Values read from `M503` (`m206_z`, `m851_z`, `m92_e` ...). */
    val settings: Map<String, Double> = parseSettings(m503)
    /** Leveling state stored in `M503` (`M420 S1`), null if not shown. */
    val levelingOn: Boolean? = m503.firstNotNullOfOrNull { Regex("M420\\s+S([01])").find(it)?.groupValues?.get(1) }?.let { it == "1" }
    /** Stored bilinear mesh: M503 lists it as `G29 W I<i> J<j> Z<height>` lines (heights relative to the leveling base, in mm). */
    val meshPoints: List<Triple<Int, Int, Double>> = m503.mapNotNull { l ->
        Regex("G29\\s+W\\s+I(\\d+)\\s+J(\\d+)\\s+Z$num").find(l)?.let { Triple(it.groupValues[1].toInt(), it.groupValues[2].toInt(), it.groupValues[3].toDouble()) }
    }
    /** Grid size as [columns, rows] from the stored points, or null if M503 showed no mesh. */
    val meshGrid: List<Int>? = if (meshPoints.isEmpty()) null else listOf(meshPoints.maxOf { it.first } + 1, meshPoints.maxOf { it.second } + 1)
    /** "bilinear" (stored `G29 W` points), "ubl", "mesh" or null (no mesh text in M503). */
    val meshType: String? = m503.joinToString("\n").lowercase().let { t ->
        when {
            meshPoints.isNotEmpty() || "bilinear" in t -> "bilinear"
            "unified bed" in t || Regex("\\bubl\\b").containsMatchIn(t) -> "ubl"
            "mesh bed" in t -> "mesh"
            else -> null
        }
    }

    /** True/false when M115 reported `Cap:<name>`; null when the capability list does not mention it (a short list). */
    fun cap(name: String): Boolean? = if (isKlipper) klipperCap(name) else board.capabilities[name]

    /** Klipper has no `Cap:` lines: the Marlin names a tool asks for are answered from klippy's objects. */
    private fun klipperCap(name: String): Boolean? = when (name) {
        "Z_PROBE" -> kProbe?.optBoolean("present", false) ?: false
        "AUTOLEVEL" -> kMesh?.optBoolean("present", false) ?: false
        "EMERGENCY_PARSER" -> true            // klippy handles M112 out of order
        "THERMAL_PROTECTION" -> true          // klippy's verify_heater / max_temp
        "EEPROM", "SDCARD", "AUTOREPORT_TEMP" -> false
        else -> board.capabilities[name]
    }
    private val kProbe get() = klipper?.optJSONObject("probe")
    private val kMesh get() = klipper?.optJSONObject("bed_mesh")
    /** `ready`, `startup`, `shutdown`, `error` (klippy's own words), `unknown`/`stopped` if it did not answer; null on Marlin or before the first report. */
    val klipperState: String? get() = if (isKlipper) klipper?.optString("state")?.takeIf { it.isNotEmpty() } else null
    fun hasCap(name: String) = cap(name) == true
    fun isMissing(word: String) = word.uppercase() in knownMissing
    fun learnMissing(word: String) { if (word.isNotEmpty()) knownMissing.add(word.uppercase()) }

    val probePresent get() = hasCap("Z_PROBE")
    val boardKey get() = quirk?.key

    fun toJson(): JSONObject = if (isKlipper) klipperJson() else marlinJson()

    /** Same keys as the Marlin profile where they mean the same, plus `backend`, `host` and a `klipper` block with klippy's details. */
    private fun klipperJson(): JSONObject {
        val k = klipper ?: JSONObject()
        val probe = k.optJSONObject("probe")
        val mesh = k.optJSONObject("bed_mesh")
        val lim = k.optJSONObject("limits")
        val limits = JSONObject().also { o -> lim?.keys()?.forEach { key -> if (!lim.isNull(key)) o.put(key, lim.get(key)) } }
        val grid = mesh?.optJSONArray("grid")
        fun d(o: JSONObject?, key: String): Any = if (o != null && !o.isNull(key)) o.get(key) else JSONObject.NULL
        val sx = if (limits.has("x_max") && limits.has("x_min")) limits.getDouble("x_max") - limits.getDouble("x_min") else null
        val sy = if (limits.has("y_max") && limits.has("y_min")) limits.getDouble("y_max") - limits.getDouble("y_min") else null
        val settings = JSONObject().also {
            if (probe != null) for (a in "xyz") if (!probe.isNull("${a}_offset")) it.put("probe_${a}_offset", probe.get("${a}_offset"))
            if (!k.isNull("max_velocity")) it.put("max_velocity", k.get("max_velocity"))
            if (!k.isNull("max_accel")) it.put("max_accel", k.get("max_accel"))
        }
        val state = klipperState ?: "unknown"
        val caps = JSONObject().also { for (n in listOf("Z_PROBE", "AUTOLEVEL", "EMERGENCY_PARSER", "EEPROM", "SDCARD", "AUTOREPORT_TEMP", "THERMAL_PROTECTION")) it.put(n, cap(n) == true) }
        return JSONObject()
            .put("board_key", boardKey ?: JSONObject.NULL)
            .put("board_name", quirk?.name ?: JSONObject.NULL)
            .put("firmware", "klipper")
            .put("version", k.optString("version").takeIf { it.isNotEmpty() } ?: board.version ?: JSONObject.NULL)
            .put("family", "klipper")
            .put("backend", "klipper")
            .put("host", "in-app")
            .put("machine_type", JSONObject.NULL)
            .put("capabilities", caps)
            .put("probe_present", probePresent)
            .put("autolevel", hasCap("AUTOLEVEL"))
            .put("sd_card", false)
            .put("eeprom", false)
            .put("emergency_parser", true)
            .put("autoreport_temp", false)
            .put("soft_endstops", true)
            .put("limits", limits)
            .put("soft_limit_size", if (sx != null && sy != null) JSONObject().put("x", sx).put("y", sy) else JSONObject.NULL)
            .put("z_max", d(limits, "z_max"))
            .put("leveling_on", mesh?.takeIf { it.optBoolean("present") }?.let { !it.optString("profile_name").isNullOrEmpty() && it.optString("profile_name") != "null" } ?: JSONObject.NULL)
            .put("mesh_type", if (mesh?.optBoolean("present") == true) "bed_mesh" else JSONObject.NULL)
            .put("mesh_grid", grid ?: JSONObject.NULL)
            .put("mesh_z_min", d(mesh, "z_min"))
            .put("mesh_z_max", d(mesh, "z_max"))
            .put("settings", settings)
            .put("known_missing_commands", JSONArray(knownMissing.toList()))
            .put("quirks", quirk?.quirks ?: JSONArray())
            .put("notes", JSONArray(notes))
            .put("klippy", JSONObject()
                .put("state", state)
                .put("ready", state == "ready")
                .put("state_message", d(k, "state_message"))
                .put("mcu", d(k, "mcu"))
                .put("probe", d(k, "probe"))
                .put("bed_mesh", d(k, "bed_mesh"))
                .put("heaters", d(k, "heaters"))
                .put("safe_z_home", d(k, "safe_z_home"))
                .put("max_velocity", d(k, "max_velocity"))
                .put("max_accel", d(k, "max_accel"))
                .put("homed_axes", d(k, "homed_axes"))
                .put("config_file", d(k, "config_file"))
                .put("errors", d(k, "errors")))
    }

    private fun marlinJson(): JSONObject = JSONObject()
        .put("board_key", boardKey ?: JSONObject.NULL)
        .put("board_name", quirk?.name ?: JSONObject.NULL)
        .put("firmware", board.firmwareName ?: JSONObject.NULL)
        .put("version", board.version ?: JSONObject.NULL)
        .put("family", board.family)
        .put("machine_type", board.machineType ?: JSONObject.NULL)
        .put("capabilities", JSONObject(board.capabilities.mapValues { it.value }))
        .put("probe_present", probePresent)
        .put("autolevel", hasCap("AUTOLEVEL"))
        .put("sd_card", hasCap("SDCARD"))
        .put("eeprom", hasCap("EEPROM"))
        .put("emergency_parser", hasCap("EMERGENCY_PARSER"))
        .put("autoreport_temp", hasCap("AUTOREPORT_TEMP"))
        .put("soft_endstops", softEndstopsOn ?: JSONObject.NULL)
        .put("limits", JSONObject(limits.mapValues { it.value }))
        .put("soft_limit_size", if (limits.containsKey("x_max") && limits.containsKey("y_max"))
            JSONObject().put("x", limits["x_max"]!! - (limits["x_min"] ?: 0.0)).put("y", limits["y_max"]!! - (limits["y_min"] ?: 0.0)) else JSONObject.NULL)
        .put("z_max", limits["z_max"] ?: JSONObject.NULL)
        .put("leveling_on", levelingOn ?: JSONObject.NULL)
        .put("mesh_type", meshType ?: JSONObject.NULL)
        .put("mesh_grid", meshGrid?.let { JSONArray(it) } ?: JSONObject.NULL)
        .put("mesh_z_min", meshPoints.minOfOrNull { it.third } ?: JSONObject.NULL)
        .put("mesh_z_max", meshPoints.maxOfOrNull { it.third } ?: JSONObject.NULL)
        .put("settings", JSONObject(settings.mapValues { it.value }))
        .put("known_missing_commands", JSONArray(knownMissing.toList()))
        .put("quirks", quirk?.quirks ?: JSONArray())
        .put("notes", JSONArray(notes))

    companion object {
        private val num = "(-?[0-9]+(?:\\.[0-9]+)?)"

        fun parseLimits(lines: List<String>): Map<String, Double> {
            val out = LinkedHashMap<String, Double>()
            for (l in lines) {
                for (which in listOf("Min", "Max")) {
                    val m = Regex("$which:\\s*X$num\\s+Y$num\\s+Z$num").find(l) ?: continue
                    val p = which.lowercase()
                    out["x_$p"] = m.groupValues[1].toDouble(); out["y_$p"] = m.groupValues[2].toDouble(); out["z_$p"] = m.groupValues[3].toDouble()
                }
            }
            return out
        }

        fun parseSettings(lines: List<String>): Map<String, Double> {
            val out = LinkedHashMap<String, Double>()
            for (l in lines) {
                fun axes(code: String, prefix: String) {
                    if (!Regex("\\b$code\\b").containsMatchIn(l)) return
                    for (a in "XYZE") Regex("\\b$a$num").find(l.substringAfter(code))?.let { out["${prefix}_${a.lowercaseChar()}"] = it.groupValues[1].toDouble() }
                }
                axes("M92", "m92"); axes("M206", "m206"); axes("M851", "m851")
            }
            return out
        }
    }
}
