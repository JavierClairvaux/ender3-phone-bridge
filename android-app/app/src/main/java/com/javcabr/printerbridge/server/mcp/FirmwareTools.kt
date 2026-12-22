package com.javcabr.printerbridge.server.mcp

import com.javcabr.printerbridge.printer.BoardInfo
import com.javcabr.printerbridge.printer.CapabilityProfile
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.Fail
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.fail
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.flag
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.gate
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.guarded
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.machine
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.run
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.unsupported
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Batch 7: firmware identity, settings backup and restore, the check after a flash, a board reboot and the board's SD card. The same tools and
 * result shapes on Marlin and on Klipper:
 *
 *  | tool | Marlin | Klipper (klippy in the app) |
 *  |---|---|---|
 *  | firmware_info | fresh `M115`, matched against the known images | klippy's version and the MCU image's `mcu_version` (in-process), matched against klippy's own revision |
 *  | backup_settings | `M503` command lines, tagged with the M115 build | printer.cfg byte for byte (the SAVE_CONFIG block holds the saved calibration), tagged with klippy and MCU versions |
 *  | restore_settings | re-send the M503 lines (mesh points as `M421`), compare `M503`, then `M500` | write printer.cfg (atomically, old file kept), then `RESTART` and reconnect |
 *  | post_flash_check | build, capabilities, settings vs the last backup, endstops, fans, temperatures | the same with the MCU version and printer.cfg |
 *  | reboot_board | the controller's deliberate reset (`resetBoard`) and the boot banner | `FIRMWARE_RESTART`, reconnect |
 *  | sd_card | `M21`, `M20` (G-code only) | unsupported: klippy does not see the board's card |
 *
 * Safety: nothing here writes firmware. reboot_board runs only on the simulated backends in this build (never on a real board). restore_settings
 * needs `confirm` (without it the result is a preview), keeps the previous settings as a `pre-restore-*` backup before it changes anything, and
 * refuses a backup whose checksum does not match, from the other firmware, during a print, with the safety lock on or while an operation runs.
 */
object FirmwareTools : ToolGroup {
    /** Backends that are simulators (no board behind them): the only ones reboot_board acts on. */
    private val SIM_BACKENDS = setOf("fake", "sim-usb", "sim-cdc", "fake-klipper", "sim-klipper")
    /** Lines Marlin prints with `echo:` while it boots (the controller logs them). */
    private val BOOT_ECHO = listOf("External Reset", "Power-Up", "Brown out", "Watchdog Reset", "Software Reset", "Last Updated", "Free Memory")
    private val CAP_NAMES = listOf("Z_PROBE", "AUTOLEVEL", "EEPROM", "EMERGENCY_PARSER", "THERMAL_PROTECTION", "SDCARD")

    override fun tools(ctx: ToolContext): List<McpTool> = listOf(
        McpTool("firmware_info",
            "What firmware the board runs and which known image it is. Marlin: a fresh M115 (name, version, build date, machine type, Cap: list) matched against the known images " +
                "(Ender 3 stock Marlin 1.1.6.2; SKR Mini E3 V3.0 as shipped, Oct 11 2022; BTT firmware-ender3, -bltouch and -bltouch-for-z-homing, Mar 2022); `identified` is exact, ambiguous (candidates listed with how to tell them apart) or unknown. " +
                "Klipper: klippy's version and the MCU image's own version (mcu_version, build_versions, MCU type), read in-process; `identified: exact` when the MCU image was built from the same Klipper revision as the app's klippy, `mismatch` when not (rebuild and flash the MCU). Read-only, allowed during a print.",
            Schema.obj()) { guarded { firmwareInfo(ctx) } },
        McpTool("backup_settings",
            "Snapshot the printer's settings into the app (private files, never overwritten), tagged with the firmware build, with a sha256 checksum a restore verifies. " +
                "Marlin: the M503 command lines (steps M92, feedrates, accelerations, home offset M206, probe offset M851, PID M301/M304, motor currents M906, linear advance M900, leveling M420 and the mesh points). " +
                "Klipper: printer.cfg byte for byte (its SAVE_CONFIG block holds the saved z_offset, PID and meshes; values changed with SET_* or still pending for SAVE_CONFIG are not in it). " +
                "`name` (letters, digits, . _ -) defaults to <firmware>-<date>-<time>; an existing name is refused. Returns the name, checksum, a summary and the build. Read-only on the printer, allowed during a print.",
            Schema.obj("name" to Schema.str("Backup name (default <firmware>-<yyyyMMdd-HHmmss>)"))) { a -> guarded { backupSettings(ctx, a) } },
        McpTool("restore_settings",
            "Put back a backup from backup_settings. Without `confirm: true` it only previews (what would be sent or written and what differs now) and changes nothing. " +
                "Refuses a backup whose checksum does not match (changed or damaged), one from the other firmware, and runs nothing during a print, with the safety lock on or while an operation runs. " +
                "Before it changes anything it saves the current settings as a `pre-restore-<date>` backup (restore that to undo). " +
                "Marlin: re-sends the M503 lines (mesh points as M421, M420 last), reads M503 back and only if it matches stores it with M500 (`verified`, `saved`); warns when the backup came from a different firmware build (re-measure the offsets then). " +
                "Klipper: writes printer.cfg from the backup (temporary file, checksum checked, the old file kept as printer-<date>_<time>.cfg like SAVE_CONFIG does), then RESTARTs klippy: heaters off, nothing homed, the app reconnects; `verified` means printer.cfg matches the backup after the restart. " +
                "Works while klippy is not ready (a broken printer.cfg is what a restore fixes). Called without `name` it lists the backups.",
            Schema.obj("name" to Schema.str("Backup name (from backup_settings)"), "confirm" to Schema.bool("Required to change anything; without it the result is a preview"))) { a -> guarded { restoreSettings(ctx, a) } },
        McpTool("post_flash_check",
            "After flashing: is the new firmware there and did the settings survive? Checks the build (`expected_build`, a part of the Marlin firmware name or of the Klipper MCU version), " +
                "`expected_capabilities` (e.g. [\"Z_PROBE\", \"AUTOLEVEL\"], or {\"Z_PROBE\": true}; Marlin default: what the identified known image has), whether the build changed since the backup, " +
                "the settings against `backup` (default the newest backup of this firmware: Marlin M503 lines, Klipper printer.cfg checksum), Klipper MCU vs klippy version, endstops, fans and temperatures. " +
                "Returns `checks` [{check, ok, detail}] (ok null = could not be checked), `passed` and `to_redo` (what to restore or re-measure). Read-only.",
            Schema.obj("expected_build" to Schema.str("Text the new build must contain (Marlin firmware name, e.g. \"Mar 11 2022\"; Klipper MCU version)"),
                "expected_capabilities" to JSONObject().put("description", "Capabilities the new build must report: a list of names (all expected on) or an object {name: true|false}"),
                "backup" to Schema.str("Backup to compare the settings with (default: the newest one of this firmware)"))) { a -> guarded { postFlashCheck(ctx, a) } },
        McpTool("reboot_board",
            "Restart the board so its bootloader runs (and reads a firmware.bin from the SD card). Needs `confirm: true`. In this build it acts ONLY on the simulated backends (fake, fake-klipper, sim-*): on a real board it is refused and nothing is sent; " +
                "power-cycle instead (24 V off, and the USB cable out when the board is powered over USB). Marlin: the controller's deliberate reset, then it watches for the boot banner and says if the board did not restart; " +
                "Klipper: FIRMWARE_RESTART, then reconnect (heaters off, nothing homed). Refused during a print, with the safety lock on and while an operation runs.",
            Schema.obj("confirm" to Schema.bool("Required"))) { a -> guarded { rebootBoard(ctx, a) } },
        McpTool("sd_card",
            "The board's own SD card. `action`: status (M21: is a card there) or list (M20, `M20 L` for long names when the board reports LONG_FILENAME): lists only G-code files; firmware.bin and FIRMWARE.CUR are not listed, " +
                "but `firmware_bin_present` / `firmware_cur_present` say whether they are there (firmware.bin still there after a power cycle = it was not flashed). The app cannot write the card (BINARY_FILE_TRANSFER:0): " +
                "the laptop helper tools/flash_prepare.py prepares it. Marlin only; Klipper: unsupported (klippy does not see the board's card). Refused during a print and with the safety lock on (M21 is not a report).",
            Schema.obj("action" to Schema.str("status (default) or list"))) { a -> guarded { sdCard(ctx, a) } },
    )

    // ------------------------------------------------------------------ helpers

    private fun lines(r: JSONObject): List<String> = r.optJSONArray("reply")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()

    private fun marlinM115(ctx: ToolContext): BoardInfo {
        val r = FoundationTools.sendOne(ctx, "M115")
        return BoardInfo.parse(lines(r)) ?: ctx.ctl().profile?.board?.takeIf { it.firmwareName != null }
            ?: throw fail("M115 did not answer with FIRMWARE_NAME (${r.optString("error").ifEmpty { lines(r).take(3).toString() }})")
    }

    private fun marlinM503(ctx: ToolContext): List<String> {
        val r = FoundationTools.sendOne(ctx, "M503")
        if (!r.optBoolean("ok")) { if (r.has("supported")) throw Fail(r); throw fail("M503 failed: ${r.optString("error")}") }
        val l = SettingsBackups.m503Lines(lines(r))
        if (l.isEmpty()) throw fail("M503 returned no settings lines (reply: ${lines(r).take(3)})")
        return l
    }

    private val BUILD_DATE = Regex("\\(([A-Z][a-z]{2} +\\d{1,2} \\d{4} \\d{2}:\\d{2}:\\d{2})\\)")

    private fun marlinBuild(b: BoardInfo, p: CapabilityProfile): JSONObject = JSONObject().put("firmware_name", b.firmwareName ?: JSONObject.NULL)
        .put("version", b.version ?: JSONObject.NULL).put("build_date", BUILD_DATE.find(b.firmwareName ?: "")?.groupValues?.get(1) ?: JSONObject.NULL)
        .put("machine_type", b.machineType ?: JSONObject.NULL).put("board_key", p.boardKey ?: JSONObject.NULL)
        .put("known_image", identify(b).opt("known_image").let { if (it is JSONObject) it.optString("key") else JSONObject.NULL })

    private fun klipperBuild(p: CapabilityProfile, f: File): JSONObject {
        val k = p.klipper ?: JSONObject(); val mcu = k.optJSONObject("mcu") ?: JSONObject()
        return JSONObject().put("klippy_version", k.optString("version").ifEmpty { null } ?: JSONObject.NULL)
            .put("mcu_version", mcu.optString("version").takeIf { it.isNotEmpty() && it != "null" } ?: JSONObject.NULL)
            .put("mcu", mcu.optString("mcu").takeIf { it.isNotEmpty() && it != "null" } ?: JSONObject.NULL).put("config_file_name", f.name)
    }

    /** printer.cfg as klippy reports it (profile, else the status' settings); it lives in the app's private files. */
    private fun klipperConfig(ctx: ToolContext, p: CapabilityProfile): File {
        fun ok(s: String?) = s?.takeIf { it.isNotEmpty() && it != "null" }
        val path = ok(p.klipper?.optString("config_file")) ?: ok(try { machine(ctx).settings().optString("config_file") } catch (_: Exception) { null })
            ?: throw fail("klippy did not report its config file (printer.cfg)")
        val f = File(path)
        if (!f.isFile) throw fail("printer.cfg was not found where klippy reports it (${f.name})")
        return f
    }

    /** Refusals for anything that writes settings or restarts: not connected, safety lock, a print job, an exclusive operation, a hold or wait still running. Not "klippy ready". */
    private fun writeGate(ctx: ToolContext, what: String): CapabilityProfile {
        val ctl = ctx.ctl(); val c = ctl.connection(); val p = ctl.profile
        if (c == null || !c.isOpen || p == null) throw fail("printer not connected (connection state: ${ctl.connState})")
        if (!c.allowsMotion()) throw fail("real-printer safety lock is ON: $what is refused; nothing was changed. Turn the lock off in the app's Settings first", true)
        if (ctl.jobActive) throw fail("refused: a print job is ${ctl.currentJobState}; $what would ruin it (use cancel first)", true)
        ctl.operationRefusal(what)?.let { throw Fail(McpResults.failed(it.message ?: "an operation is running").put("refused", true).put("operation", it.operation)) }
        val busy = ctl.operations.running().filter { it.kind != "timer" }
        if (busy.isNotEmpty()) throw fail("refused: ${busy.joinToString { "${it.title} (operation ${it.id})" }} is running and $what would cut it off; cancel_operation first", true)
        return p
    }

    // ------------------------------------------------------------------ known images

    private class KnownImage(val key: String, val name: String, val match: List<String>, val caps: Map<String, Boolean>, val supports: JSONObject, val note: String) {
        fun json() = JSONObject().put("key", key).put("name", name).put("supports", supports).put("expected_capabilities", JSONObject(caps.mapValues { it.value })).put("note", note)
    }

    private fun sup(probe: Boolean, mesh: Boolean, zHoming: String, sdFlash: Boolean) =
        JSONObject().put("probe", probe).put("mesh", mesh).put("z_homing", zHoming).put("flash_from_sd_card", sdFlash)

    private val KNOWN_IMAGES = listOf(
        KnownImage("ender3-stock-marlin-1.1.6.2", "Ender 3 stock board (CH340), Marlin 1.1.6.2", listOf("Marlin 1.1.6.2"),
            mapOf("Z_PROBE" to false, "AUTOLEVEL" to false), sup(false, false, "Z endstop switch", false),
            "the stock 8-bit board: no probe, manual leveling; it is not flashed from an SD card"),
        KnownImage("skr-mini-e3-v3-shipped-2022-10-11", "SKR Mini E3 V3.0 as shipped: Marlin bugfix-2.0.x built Oct 11 2022 14:32:21", listOf("bugfix-2.0.x", "Oct 11 2022 14:32:21"),
            mapOf("Z_PROBE" to false, "AUTOLEVEL" to false), sup(false, false, "Z endstop switch", true),
            "the build the board came with: no probe support"),
        KnownImage("btt-firmware-ender3-2022-03", "BTT firmware-ender3 (Marlin bugfix-2.0.x, Mar 2022): no probe", listOf("bugfix-2.0.x", "Mar 11 2022"),
            mapOf("Z_PROBE" to false, "AUTOLEVEL" to false), sup(false, false, "Z endstop switch", true), "BTT's image for the stock Ender 3 without a probe"),
        KnownImage("btt-firmware-ender3-bltouch-2022-03", "BTT firmware-ender3-bltouch (Marlin bugfix-2.0.x, Mar 2022): BLTouch for the mesh, Z homes on the Z endstop switch", listOf("bugfix-2.0.x", "Mar 11 2022"),
            mapOf("Z_PROBE" to true, "AUTOLEVEL" to true), sup(true, true, "Z endstop switch", true), "a BLTouch image halts on a probe error (wiring, a stuck pin)"),
        KnownImage("btt-firmware-ender3-bltouch-for-z-homing-2022-03", "BTT firmware-ender3-bltouch-for-z-homing (Marlin bugfix-2.0.x, Mar 2022): BLTouch for the mesh and for Z homing", listOf("bugfix-2.0.x", "Mar 11 2022"),
            mapOf("Z_PROBE" to true, "AUTOLEVEL" to true), sup(true, true, "the probe", true), "a BLTouch image halts on a probe error (wiring, a stuck pin)"),
    )

    /** `{identified: exact|ambiguous|unknown, known_image, candidates, how_to_tell?}` for a Marlin M115. */
    private fun identify(b: BoardInfo): JSONObject {
        val name = b.firmwareName ?: ""
        val c = KNOWN_IMAGES.filter { img -> img.match.all { it in name } && img.caps.all { (k, v) -> b.capabilities[k] == null || b.capabilities[k] == v } }
        val o = JSONObject().put("candidates", JSONArray(c.map { it.json() }))
        return when (c.size) {
            0 -> o.put("identified", "unknown").put("known_image", JSONObject.NULL).put("note", "this build is not in the known-image table: its capabilities are what M115 reports")
            1 -> o.put("identified", "exact").put("known_image", c[0].json())
            else -> o.put("identified", "ambiguous").put("known_image", JSONObject.NULL)
                .put("how_to_tell", if (c.all { it.caps["Z_PROBE"] == true }) "M115 cannot tell these apart: home Z (home) and watch: the -for-z-homing image deploys the probe and homes Z with it at the bed, the other uses the Z endstop switch"
                    else "M115 cannot tell these apart")
        }
    }

    // ------------------------------------------------------------------ firmware_info

    private fun firmwareInfo(ctx: ToolContext): JSONObject {
        val p = gate(ctx, writes = false)
        val warnings = ArrayList<String>()
        if (!p.isKlipper) {
            val b = marlinM115(ctx)
            val id = identify(b)
            if (b.firmwareName != p.board.firmwareName) warnings.add("the board now reports a different build than when the app connected (${p.board.firmwareName}): reconnect (POST /api/connection) so the app re-reads its capabilities")
            val d = JSONObject().put("firmware", "marlin").put("firmware_name", b.firmwareName ?: JSONObject.NULL).put("version", b.version ?: JSONObject.NULL).put("family", b.family)
                .put("build_date", BUILD_DATE.find(b.firmwareName ?: "")?.groupValues?.get(1) ?: JSONObject.NULL)
                .put("machine_type", b.machineType ?: JSONObject.NULL).put("uuid", b.uuid ?: JSONObject.NULL)
                .put("capabilities", JSONObject(b.capabilities.mapValues { it.value })).put("board_key", p.boardKey ?: JSONObject.NULL)
                .put("klippy", JSONObject.NULL).put("mcu", JSONObject.NULL)
            for (k in id.keys()) d.put(k, id.get(k))
            return McpResults.ok(d, warnings)
        }
        ctx.ctl().refreshKlipperProfile()
        val k = p.klipper ?: JSONObject(); val mcu = k.optJSONObject("mcu") ?: JSONObject()
        fun s(o: JSONObject, key: String): Any = o.optString(key).takeIf { it.isNotEmpty() && it != "null" } ?: JSONObject.NULL
        val host = k.optString("version"); val mv = mcu.optString("version").takeIf { it != "null" } ?: ""
        val match = mv.isNotEmpty() && mv == host
        val caps = JSONObject(); for (c in CAP_NAMES) caps.put(c, p.cap(c) ?: JSONObject.NULL)
        val img = JSONObject().put("key", "klipper-mcu-same-revision").put("name", "Klipper MCU image built from the app's klippy revision ($host)")
            .put("supports", JSONObject().put("probe", p.probePresent).put("mesh", p.hasCap("AUTOLEVEL")).put("z_homing", "as printer.cfg says").put("flash_from_sd_card", true))
            .put("note", "what the MCU can do is set by printer.cfg, not by the image: the image only has to match klippy's revision")
        if (p.klipperState != "ready") warnings.add("klippy is not ready (state ${p.klipperState}): the MCU version may be missing until it is")
        if (mv.isNotEmpty() && !match) warnings.add("the MCU image ($mv) was not built from the app's klippy revision ($host): rebuild it from Klipper $host (make menuconfig for the board, make) and flash it, or klippy may refuse the MCU")
        val d = JSONObject().put("firmware", "klipper").put("firmware_name", "Klipper").put("version", host.ifEmpty { null } ?: JSONObject.NULL).put("family", JSONObject.NULL)
            .put("build_date", JSONObject.NULL).put("machine_type", JSONObject.NULL).put("uuid", JSONObject.NULL).put("capabilities", caps).put("board_key", p.boardKey ?: JSONObject.NULL)
            .put("klippy", JSONObject().put("version", host.ifEmpty { null } ?: JSONObject.NULL).put("state", p.klipperState ?: JSONObject.NULL).put("host", "in-app"))
            .put("mcu", JSONObject().put("name", s(mcu, "name")).put("version", s(mcu, "version")).put("build_versions", s(mcu, "build_versions")).put("mcu", s(mcu, "mcu"))
                .put("clock_freq", mcu.opt("clock_freq") ?: JSONObject.NULL).put("matches_host", if (mv.isEmpty()) JSONObject.NULL else match))
            .put("identified", if (mv.isEmpty()) "unknown" else if (match) "exact" else "mismatch")
            .put("known_image", if (match) img else JSONObject.NULL).put("candidates", JSONArray().put(img))
        return McpResults.ok(d, warnings)
    }

    // ------------------------------------------------------------------ backup_settings

    private fun backupSettings(ctx: ToolContext, a: JSONObject): JSONObject {
        val p = gate(ctx, writes = false)
        val fw = if (p.isKlipper) "klipper" else "marlin"
        val asked = a.optString("name").trim()
        val name = if (asked.isEmpty()) SettingsBackups.freeName(ctx, "$fw-${SettingsBackups.stamp()}") else SettingsBackups.checkName(asked)
        val warnings = ArrayList<String>()
        val o = if (!p.isKlipper) {
            val b = marlinM115(ctx)
            val l = marlinM503(ctx)
            warnings.add("M503 lists the settings in RAM: if something was changed without M500 since the last boot, the backup has the changed value (that is what a restore puts back)")
            SettingsBackups.save(ctx, name, "marlin", "m503", l.joinToString("\n"), marlinBuild(b, p), SettingsBackups.marlinSummary(l), "manual")
        } else {
            ctx.ctl().refreshKlipperProfile()
            val f = klipperConfig(ctx, p)
            val text = f.readText()
            val pending = try { machine(ctx).pendingConfig() } catch (_: Exception) { emptyList() }
            if (pending.isNotEmpty()) warnings.add("SAVE_CONFIG has pending items (${pending.joinToString()}): they are in klippy's memory only, not in printer.cfg, so not in this backup (save_settings first to include them)")
            warnings.add("values changed with SET_* commands (gcode_offset_z, max_accel ...) live only in this klippy session and are not in printer.cfg")
            SettingsBackups.save(ctx, name, "klipper", "printer.cfg", text, klipperBuild(p, f), SettingsBackups.klipperSummary(text), "manual")
        }
        return McpResults.ok(JSONObject().put("name", name).put("firmware", fw).put("kind", o.optString("kind")).put("sha256", o.optString("sha256")).put("bytes", o.optInt("bytes"))
            .put("created_at", o.optString("created_at")).put("build", o.optJSONObject("build")).put("summary", o.optJSONObject("summary"))
            .put("stored_in", "the app's private files (settings-backups/$name.json)").put("backups", SettingsBackups.list(ctx).length()), warnings)
    }

    // ------------------------------------------------------------------ restore_settings

    private fun restoreSettings(ctx: ToolContext, a: JSONObject): JSONObject {
        val name = a.optString("name").trim()
        if (name.isEmpty()) return McpResults.failed("`name` is required: one of the backups listed here").put("backups", SettingsBackups.list(ctx))
        val bk = SettingsBackups.load(ctx, name)
        val p = gate(ctx, writes = false)
        val fw = if (p.isKlipper) "klipper" else "marlin"
        if (bk.optString("firmware") != fw) throw fail("backup \"$name\" was made on a ${bk.optString("firmware")} printer and this one runs $fw: refused, nothing was changed", true)
        val confirm = flag(a, "confirm", false)
        return if (p.isKlipper) restoreKlipper(ctx, p, bk, confirm) else restoreMarlin(ctx, p, bk, confirm)
    }

    private fun preview(msg: String, d: JSONObject, warnings: List<String>): JSONObject =
        McpResults.failed(msg).put("refused", true).put("preview", true).put("data", d.put("restored", false)).put("warnings", JSONArray(warnings))

    private fun restoreMarlin(ctx: ToolContext, p: CapabilityProfile, bk: JSONObject, confirm: Boolean): JSONObject {
        val name = bk.getString("name")
        val b = marlinM115(ctx)
        val then = bk.optJSONObject("build")?.optString("firmware_name") ?: ""
        val warnings = ArrayList<String>()
        if (then != (b.firmwareName ?: "")) warnings.add("this backup was made on a different firmware build (\"$then\", now \"${b.firmwareName}\"): the offsets (M206 Z, M851 Z) and the mesh may not fit the new build; re-measure them (probe_point, the paper test, G29) rather than trust the old values")
        val lines = bk.getString("payload").lines().filter { it.isNotBlank() }
        val (cmds, skipped) = SettingsBackups.marlinRestorePlan(lines)
        val current = marlinM503(ctx)
        val before = SettingsBackups.diff(lines, current, true)
        val d = JSONObject().put("name", name).put("build_then", then).put("build_now", b.firmwareName ?: JSONObject.NULL).put("commands", JSONArray(cmds))
            .put("skipped", JSONArray(skipped)).put("differences_before", before)
        if (!confirm) return preview("restore_settings would re-send ${cmds.size} settings lines and store them in EEPROM (M500); ${before.length()} differ from the printer now. Repeat with confirm: true", d, warnings)
        gate(ctx)
        ctx.requireCap("EEPROM")?.let { throw Fail(it) }
        val pre = SettingsBackups.save(ctx, SettingsBackups.freeName(ctx, "pre-restore-${SettingsBackups.stamp()}"), "marlin", "m503", current.joinToString("\n"), marlinBuild(b, p), SettingsBackups.marlinSummary(current), "pre-restore")
        val preName = pre.getString("name")
        d.put("previous_backup", preName)
        val applied = JSONArray()
        for (c in cmds) {
            try { run(ctx, c) } catch (e: Fail) {
                return McpResults.failed("$c failed (${e.result.optString("error", e.result.optString("reason"))}): ${applied.length()} of ${cmds.size} lines were applied to RAM and nothing was stored (no M500); M501 or a reboot brings back the stored settings, and backup $preName has the state before")
                    .put("data", d.put("applied", applied).put("restored", false).put("saved", false))
            }
            applied.put(c)
        }
        val after = marlinM503(ctx)
        val diff = SettingsBackups.diff(lines, after, true)
        d.put("applied", applied).put("differences_after", diff)
        if (diff.length() > 0) return McpResults.failed("after re-applying, M503 still differs from the backup in ${diff.length()} line(s): not stored (no M500); M501 or a reboot brings back the stored settings (backup $preName has the state before)")
            .put("data", d.put("restored", false).put("verified", false).put("saved", false)).put("warnings", JSONArray(warnings))
        run(ctx, "M500")
        try { machine(ctx).settings() } catch (_: Exception) {}
        return McpResults.ok(d.put("restored", true).put("verified", true).put("saved", true).put("note", "the settings are back in RAM and stored in EEPROM (M500); M503 matches the backup"), warnings)
    }

    private fun restoreKlipper(ctx: ToolContext, p: CapabilityProfile, bk: JSONObject, confirm: Boolean): JSONObject {
        val name = bk.getString("name")
        val ctl = ctx.ctl()
        val f = klipperConfig(ctx, p)
        val cur = f.readText()
        val want = bk.getString("sha256")
        val curSha = SettingsBackups.sha256(f.readBytes())
        val warnings = ArrayList<String>()
        val thenV = bk.optJSONObject("build")?.optString("klippy_version") ?: ""
        val nowV = p.klipper?.optString("version") ?: ""
        if (thenV.isNotEmpty() && thenV != nowV) warnings.add("this backup was made with klippy $thenV and the app now runs $nowV: a config option that changed between versions can stop klippy from starting")
        val d = JSONObject().put("name", name).put("sha256", want).put("current_sha256", curSha).put("config_file_name", f.name)
            .put("save_config_changes", savedDiff(bk.optJSONObject("summary")?.optJSONObject("saved"), SettingsBackups.klipperSummary(cur).optJSONObject("saved")))
        if (curSha == want) return McpResults.ok(d.put("restored", false).put("identical", true).put("restarted", false)
            .put("note", "printer.cfg is already byte for byte the backup: nothing was written and klippy was not restarted"))
        if (!confirm) return preview("restore_settings would write printer.cfg from the backup and RESTART klippy (heaters off, nothing homed, the app reconnects). Repeat with confirm: true", d, warnings)
        writeGate(ctx, "restore_settings")
        if ((ctl.hotendTarget ?: 0.0) > 0 || (ctl.bedTarget ?: 0.0) > 0) warnings.add("a heater was on: the RESTART switches it off")
        val pre = SettingsBackups.save(ctx, SettingsBackups.freeName(ctx, "pre-restore-${SettingsBackups.stamp()}"), "klipper", "printer.cfg", cur, klipperBuild(p, f), SettingsBackups.klipperSummary(cur), "pre-restore")
        val preName = pre.getString("name")
        d.put("previous_backup", preName)
        // write next to it, check, then swap the way klippy's SAVE_CONFIG does: the old file becomes printer-<date>_<time>.cfg
        val dirF = f.parentFile ?: throw fail("printer.cfg has no folder")
        val bytes = bk.getString("payload").toByteArray(Charsets.UTF_8)
        val tmp = File(dirF, f.nameWithoutExtension + "_restore.cfg")
        tmp.writeBytes(bytes)
        if (SettingsBackups.sha256(tmp.readBytes()) != want) { tmp.delete(); throw fail("the restored file did not read back with the backup's checksum: nothing was replaced") }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        var old = File(dirF, "${f.nameWithoutExtension}-$stamp.cfg"); var n = 1
        while (old.exists()) old = File(dirF, "${f.nameWithoutExtension}-$stamp-${n++}.cfg")
        if (!f.renameTo(old)) { tmp.delete(); throw fail("could not keep the current printer.cfg aside: nothing was replaced") }
        if (!tmp.renameTo(f)) { old.renameTo(f); throw fail("could not put the restored printer.cfg in place: the old one is back") }
        d.put("previous_copy", old.name)
        val written = SettingsBackups.sha256(f.readBytes()) == want
        // the existing restart path: RESTART (confirm), then the link is rebuilt; heaters off, nothing homed
        val r = FoundationTools.sendOne(ctx, "RESTART", confirm = true)
        if (!r.optBoolean("ok")) return McpResults.failed("printer.cfg was restored (checksum ${if (written) "verified" else "NOT verified"}) but RESTART did not go through (${r.optString("error")}): klippy still runs the old config until it restarts (send_gcode RESTART with confirm: true)")
            .put("data", d.put("restored", true).put("restarted", false))
        val err = FoundationTools.reconnectWithRetry(ctx)
        ctl.profile?.takeIf { it.isKlipper }?.let { ctl.refreshKlipperProfile() }
        val p2 = ctl.profile
        val state = p2?.klipperState
        val verified = SettingsBackups.sha256(f.readBytes()) == want
        d.put("restored", true).put("verified", verified).put("restarted", true).put("reconnected", err == null).put("klippy_state", state ?: JSONObject.NULL)
            .put("homed", false).put("position", ctl.posJson())
            .put("probe_z_offset", try { machine(ctx).settings().optJSONObject("probe_offset")?.opt("z") ?: JSONObject.NULL } catch (_: Exception) { JSONObject.NULL })
            .put("note", "klippy restarted with the restored printer.cfg: heaters are off and nothing is homed (home before moving); the saved bed mesh loads about 10 s after klippy is ready")
        err?.let { d.put("reconnect_error", it) }
        if (err == null && state == "ready" && verified) return McpResults.ok(d, warnings)
        val why = when {
            err != null -> "the app did not reconnect ($err)"
            state != "ready" -> "klippy is not ready with it (state $state: ${p2?.klipper?.optString("state_message")})"
            else -> "printer.cfg no longer matches the backup after the restart"
        }
        return McpResults.failed("printer.cfg was restored but $why; to undo: restore_settings name=$preName confirm=true").put("data", d).put("warnings", JSONArray(warnings))
    }

    /** SAVE_CONFIG block differences between a backup's summary and now: `[{section, key, backup, now}]`. */
    private fun savedDiff(a: JSONObject?, b: JSONObject?): JSONArray {
        val out = JSONArray(); val x = a ?: JSONObject(); val y = b ?: JSONObject()
        for (sec in (x.keys().asSequence() + y.keys().asSequence()).toSet().sorted()) {
            val sa = x.optJSONObject(sec); val sb = y.optJSONObject(sec)
            val keys = ((sa?.keys()?.asSequence() ?: emptySequence()) + (sb?.keys()?.asSequence() ?: emptySequence())).toSet().sorted()
            if (sa == null || sb == null) { out.put(JSONObject().put("section", sec).put("backup", sa ?: JSONObject.NULL).put("now", sb ?: JSONObject.NULL)); continue }
            for (k in keys) if (sa.opt(k)?.toString() != sb.opt(k)?.toString()) out.put(JSONObject().put("section", sec).put("key", k).put("backup", sa.opt(k) ?: JSONObject.NULL).put("now", sb.opt(k) ?: JSONObject.NULL))
        }
        return out
    }

    // ------------------------------------------------------------------ post_flash_check

    private fun expectedCaps(a: JSONObject): Map<String, Boolean> {
        val m = LinkedHashMap<String, Boolean>()
        a.optJSONArray("expected_capabilities")?.let { arr -> for (i in 0 until arr.length()) arr.optString(i).trim().uppercase().takeIf { it.isNotEmpty() }?.let { m[it] = true } }
        a.optJSONObject("expected_capabilities")?.let { o -> for (k in o.keys()) m[k.uppercase()] = o.optBoolean(k, true) }
        return m
    }

    private fun postFlashCheck(ctx: ToolContext, a: JSONObject): JSONObject {
        val p = gate(ctx, writes = false)
        val ctl = ctx.ctl()
        val fw = if (p.isKlipper) "klipper" else "marlin"
        val expected = a.optString("expected_build").trim()
        val asked = a.optString("backup").trim()
        val bk = if (asked.isNotEmpty()) SettingsBackups.load(ctx, asked) else SettingsBackups.latest(ctx, fw)
        if (bk != null && bk.optString("firmware") != fw) throw fail("backup \"$asked\" is from a ${bk.optString("firmware")} printer; this one runs $fw")
        val checks = JSONArray(); val redo = ArrayList<String>(); val warnings = ArrayList<String>()
        fun chk(name: String, ok: Boolean?, detail: Any?) { checks.put(JSONObject().put("check", name).put("ok", ok ?: JSONObject.NULL).put("detail", detail ?: JSONObject.NULL)) }
        var caps = expectedCaps(a)
        val buildNow: String?; val buildThen: String?
        if (!p.isKlipper) {
            val b = marlinM115(ctx)
            buildNow = b.firmwareName; buildThen = bk?.optJSONObject("build")?.optString("firmware_name")
            if (expected.isNotEmpty()) chk("build_is_expected", buildNow?.contains(expected) == true, JSONObject().put("expected", expected).put("reported", buildNow ?: JSONObject.NULL))
            val id = identify(b)
            if (caps.isEmpty()) id.optJSONObject("known_image")?.optJSONObject("expected_capabilities")?.let { o -> caps = o.keys().asSequence().associateWith { o.getBoolean(it) } }
            for ((c, want) in caps) chk("capability_$c", b.capabilities[c]?.let { it == want }, JSONObject().put("expected", want).put("reported", b.capabilities[c] ?: JSONObject.NULL))
            if (b.firmwareName != p.board.firmwareName) redo.add("reconnect (POST /api/connection disconnect, then connect) so the app re-reads M115, M211 and M503 for the new build")
            if (bk != null) {
                val bl = bk.getString("payload").lines().filter { it.isNotBlank() }
                try {
                    val diff = SettingsBackups.diff(bl, marlinM503(ctx), true)
                    chk("settings_match_backup", diff.length() == 0, JSONObject().put("backup", bk.getString("name")).put("differences", diff))
                    if (diff.length() > 0) redo.add(if (buildThen == buildNow) "restore_settings name=${bk.getString("name")} confirm=true (same build) to put the settings back"
                        else "the new build did not keep the settings (a new build often resets the EEPROM to its defaults): re-measure the home offset M206 Z and probe offset M851 Z (paper test, probe_point), rebuild the mesh (G29) and run PID (M303), or restore_settings name=${bk.getString("name")} confirm=true if the values still fit")
                } catch (e: Fail) { chk("settings_match_backup", null, e.result.optString("error")) }
            } else chk("settings_match_backup", null, "no Marlin backup to compare with: run backup_settings before flashing")
        } else {
            ctl.refreshKlipperProfile()
            val k = p.klipper ?: JSONObject(); val host = k.optString("version"); val mv = k.optJSONObject("mcu")?.optString("version")?.takeIf { it.isNotEmpty() && it != "null" }
            buildNow = mv; buildThen = bk?.optJSONObject("build")?.optString("mcu_version")
            chk("klippy_ready", p.klipperState == "ready", JSONObject().put("state", p.klipperState ?: JSONObject.NULL).put("message", k.optString("state_message")))
            chk("mcu_matches_klippy", mv?.let { it == host }, JSONObject().put("mcu_version", mv ?: JSONObject.NULL).put("klippy_version", host))
            if (mv != null && mv != host) redo.add("build the MCU image from the same Klipper revision as the app's klippy ($host) and flash it again")
            if (expected.isNotEmpty()) chk("build_is_expected", mv?.contains(expected), JSONObject().put("expected", expected).put("reported", mv ?: JSONObject.NULL))
            for ((c, want) in caps) chk("capability_$c", p.cap(c)?.let { it == want }, JSONObject().put("expected", want).put("reported", p.cap(c) ?: JSONObject.NULL))
            if (bk != null) {
                try {
                    val f = klipperConfig(ctx, p)
                    val same = SettingsBackups.sha256(f.readBytes()) == bk.getString("sha256")
                    chk("settings_match_backup", same, JSONObject().put("backup", bk.getString("name"))
                        .put("save_config_changes", savedDiff(bk.optJSONObject("summary")?.optJSONObject("saved"), SettingsBackups.klipperSummary(f.readText()).optJSONObject("saved"))))
                    if (!same) redo.add("printer.cfg changed since backup ${bk.getString("name")} (flashing the MCU does not touch it): look at save_config_changes, and restore_settings name=${bk.getString("name")} confirm=true if the change is unwanted")
                } catch (e: Fail) { chk("settings_match_backup", null, e.result.optString("error")) }
            } else chk("settings_match_backup", null, "no Klipper backup to compare with: run backup_settings before flashing")
        }
        val changed: Any = if (bk == null || buildThen.isNullOrEmpty()) JSONObject.NULL else buildThen != buildNow
        // the machine itself
        val m = try { machine(ctx) } catch (_: Fail) { null }
        if (ctl.jobActive) chk("endstops_read", null, "skipped: a print job is running")
        else try { val e = m?.endstops(); chk("endstops_read", e != null, e) } catch (e: Exception) { chk("endstops_read", false, e.message) }
        try { chk("fans_read", m != null, m?.fans()) } catch (e: Exception) { chk("fans_read", false, e.message) }
        val t = try { ctl.checkTemps() } catch (_: Exception) { ctl.tempsJson() }
        fun plausible(cur: String, tgt: String): Boolean? {
            val v = t.opt(cur) as? Number ?: return null
            val target = (t.opt(tgt) as? Number)?.toDouble() ?: 0.0
            val limit = if (target > 0) target + 30.0 else 80.0
            val now = v.toDouble()
            return now > 0.0 && now < limit
        }
        val tp = listOf(plausible("hotend", "hotend_target"), plausible("bed", "bed_target"))
        chk("temperatures_plausible", if (tp.any { it == null }) null else tp.all { it == true }, t)
        if (tp.any { it == false }) redo.add("a temperature reading is implausible: check the thermistor wiring and that the new build has the right thermistor type before heating")
        val okAll = (0 until checks.length()).all { checks.getJSONObject(it).opt("ok") != false }
        if (p.probePresent && changed == true) redo.add("the build changed: check the probe (probe_status, probe_point) before trusting the mesh")
        return McpResults.ok(JSONObject().put("firmware", fw).put("build_now", buildNow ?: JSONObject.NULL).put("build_then", buildThen?.takeIf { it.isNotEmpty() } ?: JSONObject.NULL)
            .put("build_changed", changed).put("backup_compared", bk?.optString("name") ?: JSONObject.NULL)
            .put("checks", checks).put("passed", okAll).put("to_redo", JSONArray(redo)), warnings)
    }

    // ------------------------------------------------------------------ reboot_board

    private fun rebootBoard(ctx: ToolContext, a: JSONObject): JSONObject {
        val ctl = ctx.ctl()
        val c = ctl.connection()
        if (c == null || !c.isOpen || ctl.profile == null) throw fail("printer not connected (connection state: ${ctl.connState})")
        val kind = c.kind
        if (kind !in SIM_BACKENDS) return McpResults.failed("reboot_board is not enabled on a real board in this build (backend $kind): nothing was sent")
            .put("refused", true).put("sent", false)
            .put("alternative", "power-cycle the printer: 24 V off, and the USB cable out when the board is powered over USB (SW_USB), then power on" +
                if (ctl.profile?.isKlipper == true) "; or send_gcode FIRMWARE_RESTART with confirm: true (on a board whose bootloader reads the SD card at reset that also flashes a firmware.bin on the card)" else "")
        if (!flag(a, "confirm", false)) throw fail("reboot_board restarts the board: heaters go off, nothing stays homed, RAM settings not stored are lost. Repeat with confirm: true", true)
        val p = writeGate(ctx, "reboot_board")
        val warnings = ArrayList<String>()
        if ((ctl.hotendTarget ?: 0.0) > 0 || (ctl.bedTarget ?: 0.0) > 0) warnings.add("a heater was on: the reboot switches it off")
        if (p.isKlipper) {
            val r = FoundationTools.sendOne(ctx, "FIRMWARE_RESTART", confirm = true)
            if (!r.optBoolean("ok")) return McpResults.failed("FIRMWARE_RESTART did not go through: ${r.optString("error")}").put("data", JSONObject().put("restarted", false).put("backend", kind))
            val err = FoundationTools.reconnectWithRetry(ctx)
            ctl.profile?.takeIf { it.isKlipper }?.let { ctl.refreshKlipperProfile() }
            val state = ctl.profile?.klipperState
            val d = JSONObject().put("restarted", err == null && state == "ready").put("backend", kind).put("command", "FIRMWARE_RESTART").put("reconnected", err == null)
                .put("klippy_state", state ?: JSONObject.NULL).put("homed", false)
                .put("evidence", if (err == null) "klippy reported Disconnect, the link was rebuilt and klippy is $state" else "the link did not come back: $err")
                .put("note", "the MCU and klippy restarted: heaters are off and nothing is homed (home before moving)")
            return if (err == null && state == "ready") McpResults.ok(d, warnings) else McpResults.failed("the board did not come back ready after FIRMWARE_RESTART (${err ?: "klippy state $state"})").put("data", d)
        }
        val t0 = System.currentTimeMillis()
        try { ctl.resetBoard() } catch (e: Exception) {
            return McpResults.failed("the board was not restarted: ${e.message}").put("data", JSONObject().put("restarted", false).put("backend", kind))
                .put("alternative", "power-cycle the printer: 24 V off, and the USB cable out when the board is powered over USB, then power on")
        }
        var evidence: String? = null
        val end = t0 + 8000
        while (evidence == null && System.currentTimeMillis() < end) {
            Thread.sleep(300)
            val log = ctl.recentLog()
            for (i in 0 until log.length()) {
                val l = log.optString(i); val ts = l.substringBefore(' ').toLongOrNull() ?: continue
                if (ts >= t0 && l.contains("echo:") && BOOT_ECHO.any { l.contains(it) }) { evidence = l.substringAfter(' '); break }
            }
        }
        val d = JSONObject().put("restarted", evidence != null).put("backend", kind).put("command", "reset (the controller's deliberate board reset)").put("homed", false)
            .put("evidence", evidence ?: "no boot banner within 8 s")
            .put("note", "the board booted: heaters off, nothing homed (home before moving); the settings are the EEPROM's again (RAM changes without M500 are gone)")
        return if (evidence != null) McpResults.ok(d, warnings)
        else McpResults.failed("the board did not print a boot banner within 8 s after the reset: it probably did not restart; power-cycle it (24 V off, USB out)").put("data", d)
    }

    // ------------------------------------------------------------------ sd_card

    private val GCODE_EXT = setOf("gcode", "gco", "g")

    private fun sdCard(ctx: ToolContext, a: JSONObject): JSONObject {
        val action = a.optString("action").trim().lowercase().ifEmpty { "status" }
        if (action !in setOf("status", "list")) throw fail("`action` is status or list")
        val p = gate(ctx, writes = false)
        if (p.isKlipper) throw unsupported("klippy does not see the board's SD card: on a Klipper board the card is read only by the bootloader at power-on", "Cap:SDCARD",
            "list_files for the app's own G-code; a Klipper MCU image (klipper.bin) goes on the card as firmware.bin from a laptop (tools/flash_prepare.py), then a full power cycle")
        if (p.cap("SDCARD") == false) ctx.requireCap("SDCARD")?.let { throw Fail(it) }
        val r = run(ctx, "M21")
        val init = lines(r)
        val present = init.any { it.contains("SD card ok", true) }
        val d = JSONObject().put("action", action).put("present", present).put("reply", JSONArray(init))
        if (action == "status" || !present) {
            if (!present) d.put("note", "no card, or the board could not read it (M21: ${init.firstOrNull { it.startsWith("echo:") } ?: "no answer"})")
            return McpResults.ok(d)
        }
        val long = p.cap("LONG_FILENAME") == true
        val cmd = if (long) "M20 L" else "M20"
        val list = lines(run(ctx, cmd))
        val files = JSONArray(); var hidden = 0; var bin = false; var cur = false
        var inList = false
        for (l in list) {
            if (l.startsWith("Begin file list")) { inList = true; continue }
            if (l.startsWith("End file list")) break
            if (!inList || l.isBlank()) continue
            val parts = l.trim().split(' ')
            val short = parts[0]; val size = parts.getOrNull(1)?.toLongOrNull(); val longName = if (parts.size > 2) parts.drop(2).joinToString(" ") else null
            val shown = longName ?: short
            val base = shown.substringAfterLast('/').uppercase()
            if (base == "FIRMWARE.BIN") bin = true
            if (base == "FIRMWARE.CUR") cur = true
            if (shown.substringAfterLast('.', "").lowercase() in GCODE_EXT) files.put(JSONObject().put("name", shown).put("short_name", short).put("bytes", size ?: JSONObject.NULL))
            else hidden++
        }
        return McpResults.ok(d.put("command", cmd).put("files", files).put("other_files_not_listed", hidden).put("firmware_bin_present", bin).put("firmware_cur_present", cur)
            .put("note", "firmware.bin on the card is flashed by the bootloader at the next real power-on and renamed FIRMWARE.CUR; firmware.bin still there after a power cycle means it was not flashed"))
    }
}
