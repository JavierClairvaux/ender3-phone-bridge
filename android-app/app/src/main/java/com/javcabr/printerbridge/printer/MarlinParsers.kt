package com.javcabr.printerbridge.printer

import org.json.JSONArray
import org.json.JSONObject

/**
 * Parsers for the Marlin reports MCP batch 1 reads: `M503` (settings), `M119` (endstops) and `M114` (position). Pure functions, lenient
 * about Marlin 1.1 vs 2.x wording: a field that is not in the text is `null`, never a guess.
 *
 * The result of [m503] uses the same keys as the Klipper `get_settings` (`steps_per_mm`, `home_offset`, `probe_offset`, `pid`, `leveling`,
 * `mesh` ...) so a caller does not branch on the firmware.
 */
object MarlinParsers {
    private val cmdRe = Regex("^(?:echo:)?\\s*([GM]\\d+)(?:\\s+(.*))?$")
    private val paramRe = Regex("(?<![A-Za-z])([A-Za-z])\\s*(-?\\d+(?:\\.\\d+)?)")
    private val endstopRe = Regex("^(?:echo:)?\\s*([A-Za-z0-9_]+):\\s*(open|TRIGGERED)\\s*$", RegexOption.IGNORE_CASE)
    private val posRe = Regex("X:(-?\\d+(?:\\.\\d+)?)\\s+Y:(-?\\d+(?:\\.\\d+)?)\\s+Z:(-?\\d+(?:\\.\\d+)?)\\s+E:(-?\\d+(?:\\.\\d+)?)")

    /** Letter parameters of one command line, e.g. `X80.00 Y80.00 E93` -> {X: 80.0, Y: 80.0, E: 93.0}; text after `;` is a comment. */
    fun params(rest: String?): Map<Char, Double> {
        val out = LinkedHashMap<Char, Double>()
        if (rest == null) return out
        for (m in paramRe.findAll(rest.substringBefore(';'))) out[m.groupValues[1][0].uppercaseChar()] = m.groupValues[2].toDouble()
        return out
    }

    private fun n(v: Double?): Any = v ?: JSONObject.NULL
    private fun obj(p: Map<Char, Double>?, vararg keys: Char) = JSONObject().also { o -> for (k in keys) o.put(k.lowercaseChar().toString(), n(p?.get(k))) }
    private fun triple(p: Map<Char, Double>?) = obj(p, 'X', 'Y', 'Z')

    fun m503(lines: List<String>): JSONObject {
        val first = HashMap<String, Map<Char, Double>>()
        val mesh = ArrayList<Triple<Int, Int, Double>>()
        var recognised = 0
        for (l in lines) {
            val m = cmdRe.find(l.trim()) ?: continue
            val code = m.groupValues[1]
            val p = params(m.groupValues[2])
            if (code == "G29") {
                if (Regex("\\bW\\b").containsMatchIn(m.groupValues[2].substringBefore(';')) && p.containsKey('I') && p.containsKey('J') && p.containsKey('Z'))
                    mesh.add(Triple(p['I']!!.toInt(), p['J']!!.toInt(), p['Z']!!))
                continue
            }
            if (code !in first) { first[code] = p; recognised++ }
        }
        val o = JSONObject()
        o.put("recognised_lines", recognised)
        o.put("steps_per_mm", obj(first["M92"], 'X', 'Y', 'Z', 'E'))
        o.put("max_feedrate", obj(first["M203"], 'X', 'Y', 'Z', 'E'))
        o.put("max_accel", obj(first["M201"], 'X', 'Y', 'Z', 'E'))
        val m204 = first["M204"]
        o.put("accel", JSONObject().put("print", n(m204?.get('P') ?: m204?.get('S'))).put("retract", n(m204?.get('R'))).put("travel", n(m204?.get('T'))))
        val m205 = first["M205"]
        o.put("jerk", obj(m205, 'X', 'Y', 'Z', 'E'))
        o.put("junction_deviation", n(m205?.get('J')))
        o.put("home_offset", triple(first["M206"]))
        o.put("probe_offset", triple(first["M851"]))
        fun pid(code: String) = first[code]?.let { JSONObject().put("p", n(it['P'])).put("i", n(it['I'])).put("d", n(it['D'])) } ?: JSONObject.NULL
        o.put("pid", JSONObject().put("hotend", pid("M301")).put("bed", pid("M304")))
        val m420 = first["M420"]
        o.put("leveling", JSONObject().put("on", m420?.get('S')?.let { it == 1.0 } ?: JSONObject.NULL).put("fade_height", n(m420?.get('Z')))
            .put("type", if (mesh.isNotEmpty()) "bilinear" else JSONObject.NULL))
        o.put("mesh", if (mesh.isEmpty()) JSONObject().put("loaded", false) else JSONObject().put("loaded", true)
            .put("grid", JSONArray(listOf(mesh.maxOf { it.first } + 1, mesh.maxOf { it.second } + 1)))
            .put("points", mesh.size).put("z_min", mesh.minOf { it.third }).put("z_max", mesh.maxOf { it.third })
            .put("matrix", run {
                val cols = mesh.maxOf { it.first } + 1; val rows = mesh.maxOf { it.second } + 1
                val grid = Array(rows) { arrayOfNulls<Double>(cols) }
                for ((i, j, z) in mesh) grid[j][i] = z
                JSONArray(grid.map { r -> JSONArray(r.map { it ?: JSONObject.NULL }) })       // rows = Y index j, columns = X index i
            }))
        o.put("motor_current", obj(first["M906"], 'X', 'Y', 'Z', 'E'))
        o.put("pressure_advance", JSONObject().put("advance", n(first["M900"]?.get('K'))))
        return o
    }

    /**
     * `M119`: `x_min: open`, `z_probe: TRIGGERED` ... Returns `x`, `y`, `z` (the `_min` line, else the `_max` one), `z_probe` (null when the
     * firmware has no such line), `raw` (every line) and `parsed` (false when no state line was found, e.g. a bare `ok`).
     */
    fun m119(lines: List<String>): JSONObject {
        val raw = LinkedHashMap<String, String>()
        for (l in lines) endstopRe.find(l.trim())?.let { raw[it.groupValues[1].lowercase()] = if (it.groupValues[2].equals("open", true)) "open" else "TRIGGERED" }
        fun axis(a: String): Any = raw["${a}_min"] ?: raw["${a}_max"] ?: JSONObject.NULL
        return JSONObject().put("parsed", raw.isNotEmpty()).put("x", axis("x")).put("y", axis("y")).put("z", axis("z"))
            .put("z_probe", raw["z_probe"] ?: JSONObject.NULL).put("raw", JSONObject(raw as Map<*, *>))
    }

    /** `M114`: [x, y, z, e], or null when the reply has no position (the old CH340 board sometimes answers only `ok`). */
    fun m114(lines: List<String>): DoubleArray? {
        for (l in lines) posRe.find(l)?.let { m -> return DoubleArray(4) { m.groupValues[it + 1].toDouble() } }
        return null
    }
}
