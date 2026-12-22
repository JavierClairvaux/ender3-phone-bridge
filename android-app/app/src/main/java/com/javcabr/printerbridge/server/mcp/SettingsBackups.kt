package com.javcabr.printerbridge.server.mcp

import com.javcabr.printerbridge.server.mcp.HeatMotionTools.Fail
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.fail
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Batch 7: the settings backups `backup_settings` writes and `restore_settings` reads. One JSON file per backup in the app's private files dir
 * (`settings-backups/<name>.json`, next to the G-code folder, never listed as a print file):
 *
 * ```
 * {"format": "printer-bridge-settings-backup", "format_version": 1, "name", "created_at", "created_at_ms", "reason": "manual" | "pre-restore",
 *  "firmware": "marlin" | "klipper", "kind": "m503" | "printer.cfg", "build": {...}, "summary": {...},
 *  "payload": "<the settings text>", "sha256": "<sha256 of payload, UTF-8>", "bytes": n}
 * ```
 * Marlin's payload is the M503 reply reduced to its G/M-code lines (one per line, `echo:` and comments removed); Klipper's is printer.cfg, byte for
 * byte. A backup whose payload does not match its sha256 is refused, never restored. A name that exists is never overwritten.
 */
internal object SettingsBackups {
    const val FORMAT = "printer-bridge-settings-backup"
    const val FORMAT_VERSION = 1
    private val NAME_RE = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")

    /** filesDir/settings-backups: the controller's G-code folder is filesDir/gcode. */
    fun dir(ctx: ToolContext): File = File(ctx.ctl().safeFile("probe").parentFile!!.parentFile, "settings-backups").apply { mkdirs() }

    fun sha256(s: String): String = sha256(s.toByteArray(Charsets.UTF_8))
    fun sha256(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    fun checkName(n: String): String {
        if (!NAME_RE.matches(n) || n.contains("..")) throw fail("`name` must be 1 to 64 letters, digits, '.', '_' or '-', starting with a letter or digit (got \"$n\")")
        return n
    }

    fun stamp(): String = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
    private fun iso(ms: Long): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(ms))

    private fun file(ctx: ToolContext, name: String) = File(dir(ctx), "${checkName(name)}.json")

    /** A free name: [base], or base-2, base-3 ... (only for names the tool makes up itself). */
    fun freeName(ctx: ToolContext, base: String): String {
        var n = base; var i = 2
        while (file(ctx, n).exists()) n = "$base-${i++}"
        return n
    }

    /** Write a new backup; refuses an existing name. Returns the stored JSON (as read back and verified from disk). */
    fun save(ctx: ToolContext, name: String, firmware: String, kind: String, payload: String, build: JSONObject, summary: JSONObject, reason: String): JSONObject {
        val f = file(ctx, name)
        if (f.exists()) throw fail("a backup named \"$name\" already exists: backups are never overwritten; pick another name", true)
        val now = System.currentTimeMillis()
        val o = JSONObject().put("format", FORMAT).put("format_version", FORMAT_VERSION).put("name", name)
            .put("created_at", iso(now)).put("created_at_ms", now).put("reason", reason)
            .put("firmware", firmware).put("kind", kind).put("build", build).put("summary", summary)
            .put("sha256", sha256(payload)).put("bytes", payload.toByteArray(Charsets.UTF_8).size).put("payload", payload)
        val tmp = File(f.parentFile, ".${f.name}.tmp")
        tmp.writeText(o.toString(1))
        if (!tmp.renameTo(f)) { tmp.delete(); throw fail("could not write the backup file for \"$name\"") }
        return load(ctx, name)       // what is on disk must verify
    }

    /** Read and verify a backup: right format, payload matches its sha256. Throws a shaped refusal otherwise. */
    fun load(ctx: ToolContext, name: String): JSONObject {
        val f = file(ctx, name)
        if (!f.isFile) throw Fail(McpResults.failed("there is no backup named \"$name\"").put("backups", list(ctx)))
        val o = try { JSONObject(f.readText()) } catch (e: Exception) { throw Fail(McpResults.failed("backup \"$name\" is not readable JSON (${e.message}): damaged; nothing was restored").put("checksum_ok", false)) }
        if (o.optString("format") != FORMAT) throw fail("\"$name\" is not a settings backup made by this app (format ${o.optString("format")})")
        if (o.optInt("format_version") > FORMAT_VERSION) throw fail("backup \"$name\" has format version ${o.optInt("format_version")}, newer than this app understands ($FORMAT_VERSION)")
        val want = o.optString("sha256"); val got = sha256(o.optString("payload"))
        if (want.isEmpty() || want != got) throw Fail(McpResults.failed("backup \"$name\" failed its checksum (stored sha256 ${want.take(16)}..., content ${got.take(16)}...): it was changed or damaged after it was made; nothing was restored")
            .put("checksum_ok", false).put("name", name))
        return o
    }

    /** All backups, newest first, without their payloads; one that does not verify is listed with `checksum_ok: false`. */
    fun list(ctx: ToolContext): JSONArray {
        val out = ArrayList<JSONObject>()
        for (f in dir(ctx).listFiles() ?: emptyArray()) {
            if (!f.isFile || !f.name.endsWith(".json") || f.name.startsWith(".")) continue
            val name = f.name.removeSuffix(".json")
            val o = try { JSONObject(f.readText()) } catch (_: Exception) { null }
            if (o == null || o.optString("format") != FORMAT) { out.add(JSONObject().put("name", name).put("checksum_ok", false).put("created_at_ms", f.lastModified())); continue }
            out.add(JSONObject().put("name", name).put("firmware", o.optString("firmware")).put("kind", o.optString("kind")).put("reason", o.optString("reason"))
                .put("created_at", o.optString("created_at")).put("created_at_ms", o.optLong("created_at_ms")).put("sha256", o.optString("sha256")).put("bytes", o.optInt("bytes"))
                .put("build", o.optJSONObject("build") ?: JSONObject()).put("checksum_ok", o.optString("sha256") == sha256(o.optString("payload"))))
        }
        return JSONArray(out.sortedByDescending { it.optLong("created_at_ms") })
    }

    /** The newest verified backup for [firmware]: a manual one if there is any, else a pre-restore one. Null when there is none. */
    fun latest(ctx: ToolContext, firmware: String): JSONObject? {
        val l = list(ctx)
        val all = (0 until l.length()).map { l.getJSONObject(it) }.filter { it.optBoolean("checksum_ok") && it.optString("firmware") == firmware }
        val pick = all.firstOrNull { it.optString("reason") == "manual" } ?: all.firstOrNull() ?: return null
        return try { load(ctx, pick.getString("name")) } catch (_: Exception) { null }
    }

    // ------------------------------------------------------------------ Marlin: M503 lines

    private val CODE_LINE = Regex("^[GM]\\d+(\\s|$)")

    /** The M503 reply reduced to its command lines: `echo:` and `;` comments removed, spaces collapsed. */
    fun m503Lines(reply: List<String>): List<String> = reply.map { it.trim().removePrefix("echo:").substringBefore(';').trim().replace(Regex("\\s+"), " ") }
        .filter { CODE_LINE.containsMatchIn(it) }

    /** M503 lines restore_settings re-applies (G29 W mesh points become M421, M420 goes last); everything else is listed as skipped. */
    val RESTORE_CODES = setOf("M92", "M145", "M200", "M201", "M203", "M204", "M205", "M206", "M207", "M208", "M209", "M301", "M304", "M851", "M900", "M906", "M913", "M914", "M710")

    fun word(line: String) = line.substringBefore(' ').uppercase()
    private fun param(line: String, k: Char): String? = line.split(' ').drop(1).firstOrNull { it.length > 1 && it[0].uppercaseChar() == k }?.substring(1)

    /** (commands to send, skipped lines with why). */
    fun marlinRestorePlan(lines: List<String>): Pair<List<String>, List<JSONObject>> {
        val cmds = ArrayList<String>(); val mesh = ArrayList<String>(); val last = ArrayList<String>(); val skipped = ArrayList<JSONObject>()
        for (l in lines) {
            val w = word(l)
            when {
                w == "G29" && l.split(' ').any { it.uppercase() == "W" } -> {
                    val i = param(l, 'I'); val j = param(l, 'J'); val z = param(l, 'Z')
                    if (i != null && j != null && z != null) mesh.add("M421 I$i J$j Z$z") else skipped.add(JSONObject().put("line", l).put("why", "mesh point without I, J and Z"))
                }
                w == "M420" -> last.add(l)
                w in RESTORE_CODES -> cmds.add(l)
                else -> skipped.add(JSONObject().put("line", l).put("why", "not a setting restore_settings re-applies (units, modes and commands that act are left alone)"))
            }
        }
        return (cmds + mesh + last) to skipped
    }

    /** The key two M503 lines are compared by: the code, plus I/J for a mesh point and S for a material preset. */
    private fun key(l: String): String = when (word(l)) {
        "G29" -> "G29 I${param(l, 'I')} J${param(l, 'J')}"
        "M145" -> "M145 S${param(l, 'S')}"
        else -> word(l)
    }

    fun restorable(l: String) = word(l) in RESTORE_CODES || word(l) == "M420" || (word(l) == "G29" && l.split(' ').any { it.uppercase() == "W" })

    /** Differences between a backup's lines and the current ones, paired by [key]: `[{key, backup, now}]` (null where a side has no such line). */
    fun diff(backup: List<String>, now: List<String>, onlyRestorable: Boolean): JSONArray {
        val b = LinkedHashMap<String, String>(); backup.filter { !onlyRestorable || restorable(it) }.forEach { b[key(it)] = it }
        val n = LinkedHashMap<String, String>(); now.filter { !onlyRestorable || restorable(it) }.forEach { n[key(it)] = it }
        val out = JSONArray()
        for (k in (b.keys + n.keys).distinct()) if (b[k] != n[k]) out.put(JSONObject().put("key", k).put("backup", b[k] ?: JSONObject.NULL).put("now", n[k] ?: JSONObject.NULL))
        return out
    }

    /** A short summary of the M503 lines for the backup listing. */
    fun marlinSummary(lines: List<String>): JSONObject {
        val o = JSONObject().put("lines", lines.size).put("mesh_points", lines.count { word(it) == "G29" })
        for (code in listOf("M92", "M206", "M851", "M301", "M304", "M420", "M906", "M900")) lines.firstOrNull { word(it) == code }?.let { o.put(code, it) }
        return o
    }

    // ------------------------------------------------------------------ Klipper: printer.cfg

    const val AUTOSAVE_HEADER = "\n#*# <---------------------- SAVE_CONFIG ---------------------->\n#*# DO NOT EDIT THIS BLOCK OR BELOW. The contents are auto-generated.\n#*#\n"

    /** The regular sections and the SAVE_CONFIG block of a printer.cfg (klippy configfile.py's AUTOSAVE_HEADER); mesh points are counted, not copied. */
    fun klipperSummary(text: String): JSONObject {
        val i = text.indexOf(AUTOSAVE_HEADER)
        val regular = if (i < 0) text else text.substring(0, i)
        val auto = if (i < 0) "" else text.substring(i + AUTOSAVE_HEADER.length)
        val sections = Regex("(?m)^\\[([^\\]]+)\\]").findAll(regular).map { it.groupValues[1].trim() }.toList()
        val saved = JSONObject()
        var cur: JSONObject? = null; var lastKey: String? = null
        for (raw in auto.lines()) {
            if (!raw.startsWith("#*#")) continue
            val l = raw.removePrefix("#*#").removePrefix(" ")
            if (l.isBlank()) continue
            val sec = Regex("^\\[([^\\]]+)\\]").find(l.trim())
            if (sec != null) { cur = JSONObject(); saved.put(sec.groupValues[1].trim(), cur); lastKey = null; continue }
            if (l.first().isWhitespace()) { lastKey?.let { k -> cur?.put(k, "${(cur?.optString(k)?.substringBefore(' ')?.toIntOrNull() ?: 0) + 1} rows") }; continue }
            val m = Regex("^([A-Za-z0-9_]+)\\s*[=:]\\s*(.*)$").find(l) ?: continue
            lastKey = m.groupValues[1]; cur?.put(m.groupValues[1], m.groupValues[2].ifEmpty { "0 rows" })
        }
        return JSONObject().put("lines", text.lines().size).put("sections", JSONArray(sections)).put("save_config_block", i >= 0).put("saved", saved)
    }
}
