package com.javcabr.printerbridge.server.mcp

import com.javcabr.printerbridge.printer.CapabilityProfile
import com.javcabr.printerbridge.printer.MachineBackend
import com.javcabr.printerbridge.printer.PrinterController
import com.javcabr.printerbridge.printer.opt0
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Batch 1: heat, motion, steppers, fans, endstops, settings and the phone's own status. The same tools and result shapes on Marlin and on
 * Klipper: what differs (where settings, endstops and limits come from, which command sets a value) is behind [MachineBackend] and the
 * `isKlipper` branches below. Every command goes through [FoundationTools.sendOne], so the job guard, the real-printer safety lock, the
 * Klipper not-ready refusal and the learned missing-command list apply to each of them. Nothing here sends `G28` (use `home`): a move
 * refuses until the printer is homed, so Klipper's probe homing and Marlin's Z switch homing are never second-guessed.
 *
 * Result shapes: `{"ok": true, "data": {...}, "warnings": []}`; refused or failed `{"ok": false, "error": "...", "refused": true?}`; not possible
 * on this firmware `{"ok": false, "supported": false, "reason", "needs", "alternative"?}`.
 */
object HeatMotionTools : ToolGroup {
    private const val LIFT_Z = 5.0
    private const val MIN_Z = 0.1
    private const val MIN_EXTRUDE_C = 170.0
    private const val COLD_C = 50.0

    /** Aborts a tool with a result that is already shaped. */
    internal class Fail(val result: JSONObject) : Exception(result.optString("error", result.optString("reason")), null, false, false)

    internal fun fail(msg: String, refused: Boolean = false) = Fail(McpResults.failed(msg).also { if (refused) it.put("refused", true) })
    internal fun unsupported(reason: String, needs: String, alt: String?) = Fail(McpResults.unsupported(reason, needs, alt))
    internal fun guarded(f: () -> JSONObject): JSONObject = try { f() } catch (e: Fail) { e.result } catch (e: Exception) { McpResults.failed(e.message ?: e.javaClass.simpleName) }

    internal fun num(a: JSONObject, key: String): Double? {
        if (!a.has(key) || a.isNull(key)) return null
        val v = try { a.getDouble(key) } catch (e: Exception) { throw fail("`$key` must be a number") }
        if (v.isNaN() || v.isInfinite()) throw fail("`$key` must be a finite number")
        return v
    }
    internal fun flag(a: JSONObject, key: String, default: Boolean) = if (a.has(key) && !a.isNull(key)) a.optBoolean(key, default) else default
    internal fun fmt(v: Double): String = String.format(Locale.US, "%.3f", v).trimEnd('0').trimEnd('.').ifEmpty { "0" }

    /** What `hold_temperature` uses to heat and to re-send a dropped target: [setTemperature] with its limits, fan refusal and gates, as a shaped result. */
    internal fun applyTargets(ctx: ToolContext, a: JSONObject): JSONObject = guarded { setTemperature(ctx, a) }

    override fun tools(ctx: ToolContext): List<McpTool> = listOf(
        McpTool("set_temperature",
            "Set the hotend and/or bed target (M104/M140; with `wait: true` M109/M190, which block the printer link until the temperature is reached, at most 120 s per heater: after that the call fails with `heating_continues: true` and the target stays set, poll check_temps). " +
                "0 switches a heater off. Refuses a target above the maximum (Klipper: printer.cfg max_temp of [extruder]/[heater_bed] minus a 10 C margin, because max_temp is klippy's shutdown trip point and PID overshoot would reach it; Marlin does not report its limits, so the app settings `nozzle_max_c` / `bed_max_c` apply: set them for your hotend, defaults 240 C / 120 C), a negative target, " +
                "heating while a print job is active, with the real-printer safety lock on, or while Klipper is not ready. Returns the applied commands and fresh temperatures.",
            Schema.obj("hotend" to Schema.num("Nozzle target in C (0 = off)"), "bed" to Schema.num("Bed target in C (0 = off)"),
                "wait" to Schema.bool("Wait until the target is reached (M109/M190), default false"))) { a -> guarded { setTemperature(ctx, a) } },
        McpTool("cooldown",
            "The safe-shutdown sequence: hotend and bed off (M104 S0, M140 S0), part fan off (M107), then an optional lift and optional motors off (M84). `lift_z` is the Z height to raise to (never lowers; skipped with a warning when the printer is not homed); " +
                "`steppers: true` disables the motors last (Klipper then forgets the homing). Refused during a print job (use cancel), with the safety lock on, or while Klipper is not ready (its shutdown already switched the heaters off).",
            Schema.obj("steppers" to Schema.bool("Disable the motors at the end (M84), default false"), "lift_z" to Schema.num("Raise the nozzle to this Z (mm) before the motors are disabled"))) { a -> guarded { cooldown(ctx, a) } },
        McpTool("move",
            "Guarded move. `x y z` in mm (`mode` absolute or relative), `e` is filament to extrude in mm (always relative, negative retracts, at most 100, refused below 170 C), `feedrate` in mm/min. " +
                "`safe` (default true) lifts to Z5 first, moves XY, then descends to the requested Z (or back to the original one). With `safe: false` an XY move is refused unless both the current and the target Z are at least 5. " +
                "Refuses: until the printer is homed since it started or restarted (use home; `unhomed_ok: true` allows only a cold relative upward Z move of at most 50 mm on Marlin, never on Klipper, which refuses every move before homing), a target Z below 0.1 unless `allow_low_z`, " +
                "during a print job, with the safety lock on, or while Klipper is not ready. Targets outside the soft limits (Marlin M211, Klipper stepper limits) are clamped with a warning. The tool restores G90/G91 and M82/M83 afterwards. " +
                "`wait` (default true) adds M400 so the returned `position` (M114) is the finished one. Never sends G28. Returns position, temps and leveling (on/off; leveling adds the mesh to every Z move).",
            Schema.obj("x" to Schema.num("X (mm)"), "y" to Schema.num("Y (mm)"), "z" to Schema.num("Z (mm)"), "e" to Schema.num("Filament to extrude (mm, relative)"),
                "feedrate" to Schema.num("mm/min (default 3000 for XY, 600 for Z, 300 for E; capped at 12000 / 1500 / 1500)"), "mode" to Schema.str("absolute (default) or relative"),
                "safe" to Schema.bool("Lift to Z5 before XY and descend after (default true)"), "wait" to Schema.bool("M400 so the position is final (default true)"),
                "allow_low_z" to Schema.bool("Allow a target Z below 0.1 (paper test shifts the offset instead; default false)"), "unhomed_ok" to Schema.bool("Marlin only: cold relative upward Z move while not homed"))) { a -> guarded { move(ctx, a) } },
        McpTool("park", "Lift the nozzle to `z` (default 30; never lowers) and optionally park at `x`/`y` (XY travel happens after the lift). Same refusals as move (not homed, print job, safety lock, Klipper not ready).",
            Schema.obj("z" to Schema.num("Height to lift to (mm, default 30)"), "x" to Schema.num("Park X (mm)"), "y" to Schema.num("Park Y (mm)"))) { a -> guarded { park(ctx, a) } },
        McpTool("steppers",
            "Enable or disable the stepper motors. Disable: M84 (Marlin may name `axes`, e.g. [\"x\",\"y\"]; Klipper's M84/M18 always disables every motor, so `axes` there is unsupported with the SET_STEPPER_ENABLE alternative) and Klipper forgets what is homed. " +
                "Enable: Marlin M17; on Klipper unsupported (there is no M17: motors switch on by themselves with the next move or homing; alternative SET_STEPPER_ENABLE STEPPER=stepper_x ENABLE=1). Refused during a print job, with the safety lock on, or while Klipper is not ready.",
            Schema.obj("enable" to Schema.bool("true = M17, false = M84"), "axes" to Schema.strArray("Marlin only: x, y, z, e (default all)"), required = listOf("enable"))) { a -> guarded { steppers(ctx, a) } },
        McpTool("endstops",
            "Read the endstops and the probe: x, y, z and z_probe as open/TRIGGERED. Marlin: M119 parsed (retried once when only \"ok\" comes back); the BLTouch reads TRIGGERED when stowed or pushed and open when deployed. " +
                "Klipper: queried in-process (QUERY_ENDSTOPS plus probe.query_endstop); with Z homing on the probe the `z` endstop is the probe itself, and the reading is reported as klippy gives it, without assuming the BLTouch polarity. " +
                "On Klipper it waits for klippy's G-code queue and is refused while a print job runs.",
            Schema.obj()) { guarded { endstops(ctx) } },
        McpTool("fan",
            "Set the part fan: `speed` 0-255 (0 = off). Marlin: M106 S<v> (index 0) or M106 P<n> S<v>; indexes of fans the board runs by itself (the SKR's FAN1 hotend and FAN2 controller) are refused. " +
                "Klipper: M106/M107 drive only the [fan] section (klippy's M106 ignores P, so another index is unsupported, with SET_FAN_SPEED FAN=<name> as the alternative for fan_generic fans). " +
                "The result lists the automatic fans (hotend fan on above its heater_temp, controller fan with the motors): Klipper from the printer.cfg sections, Marlin from the quirks registry for this board. Refused during a print job, with the safety lock on, or while Klipper is not ready.",
            Schema.obj("index" to Schema.int("Fan index (default 0, the part fan)"), "speed" to Schema.int("0-255"), required = listOf("speed"))) { a -> guarded { fan(ctx, a) } },
        McpTool("get_settings",
            "The printer's settings in one shape for both firmwares: steps_per_mm, max_feedrate, max_accel, accel, jerk / junction_deviation, home_offset, probe_offset, pid.hotend / pid.bed, leveling (on, type), mesh (loaded, grid, z_min, z_max), motor_current, pressure_advance. " +
                "Marlin: parsed from M503 (a fresh read; read-only, allowed during a print). Klipper has no M503: the values come from klippy's loaded config and runtime objects (stepper rotation_distance and microsteps give steps_per_mm, toolhead limits, the probe's x/y/z offsets, gcode_move's homing origin, the bed_mesh profile); " +
                "keys Klipper has no equivalent for are null, and it adds rotation_distance, microsteps, square_corner_velocity and save_config_pending. Notes in the result explain the sign conventions.",
            Schema.obj()) { guarded { getSettings(ctx) } },
        McpTool("set_setting",
            "Change one setting. `name`: home_offset_z (Marlin M206 Z; negative = nozzle further from the bed), gcode_offset_z (Klipper SET_GCODE_OFFSET Z; positive = nozzle further from the bed, the OPPOSITE sign of M206: M206 Z-0.1 is gcode_offset_z 0.1), " +
                "probe_offset_z (Marlin M851 Z), e_steps (Marlin M92 E), extruder_rotation_distance (Klipper SET_EXTRUDER_ROTATION_DISTANCE), pid_hotend / pid_bed (Marlin M301 / M304, `values` {p,i,d}), max_accel (M204 / SET_VELOCITY_LIMIT ACCEL), max_velocity (Klipper SET_VELOCITY_LIMIT VELOCITY), pressure_advance (M900 K / SET_PRESSURE_ADVANCE). " +
                "A name the connected firmware cannot set comes back supported:false with the firmware's own way (Klipper: probe z_offset and PID only change by editing printer.cfg or PID_CALIBRATE / PROBE_CALIBRATE followed by SAVE_CONFIG). " +
                "Values are range-checked. Marlin `save: true` follows with M500; on Klipper runtime changes are never stored (the result says persistent:false and SAVE_CONFIG would not save them). Returns previous and current (read back) values. Refused during a print job, with the safety lock on, or while Klipper is not ready.",
            Schema.obj("name" to Schema.str("Setting name (see the description)"), "value" to Schema.num("New value"),
                "values" to JSONObject().put("type", "object").put("description", "pid_hotend / pid_bed: {\"p\": .., \"i\": .., \"d\": ..}"),
                "save" to Schema.bool("Marlin: store in EEPROM afterwards (M500)"), required = listOf("name"))) { a -> guarded { setSetting(ctx, a) } },
        McpTool("save_settings",
            "Marlin: M500 (store the settings in EEPROM). Klipper: SAVE_CONFIG, which writes only what PID_CALIBRATE / PROBE_CALIBRATE / BED_MESH_PROFILE SAVE queued (never SET_* changes) and RESTARTS klippy: the heaters go off, the link drops, the tool reconnects afterwards, and the printer is unhomed (position.known false) until you home. " +
                "Klipper needs `confirm: true` and does nothing when nothing is pending. Refused during a print job, with the safety lock on, or while Klipper is not ready.",
            Schema.obj("confirm" to Schema.bool("Klipper: required, because klippy restarts"))) { a -> guarded { saveSettings(ctx, a) } },
        McpTool("reset_settings",
            "Marlin: M502, load the firmware's factory defaults (steps, offsets M206/M851, PID, leveling, mesh) into RAM; needs `confirm: true` and warns that the mesh and offsets are erased; save_settings (M500) makes it permanent, a reboot without it brings back the stored values. " +
                "Klipper: unsupported (there is no EEPROM); the alternative is restoring printer.cfg from the dated backup SAVE_CONFIG leaves beside it and RESTART. Refused during a print job, with the safety lock on, or while Klipper is not ready.",
            Schema.obj("confirm" to Schema.bool("Marlin: required"))) { a -> guarded { resetSettings(ctx, a) } },
        McpTool("phone_status",
            "The phone running this bridge: battery (level, charging, plugged source, temperature, health), thermal status, power-save and Doze, network (Wi-Fi or mobile, signal, VPN up), free storage in the G-code folder, free memory, screen state and the app's uptime. " +
                "A value the system does not give is null (never guessed). Read-only; also returned as `service.phone` in get_status.",
            Schema.obj()) { McpResults.ok(ctx.phone()) },
    )

    // ------------------------------------------------------------------ shared helpers

    /** The profile of a connected printer; with [writes] also refuses what must not run now: halted, safety lock on, a print job, Klipper not ready. */
    internal fun gate(ctx: ToolContext, writes: Boolean = true): CapabilityProfile {
        val ctl = ctx.ctl()
        val c = ctl.connection()
        val p = ctl.profile
        if (c == null || !c.isOpen || p == null) throw fail("printer not connected (connection state: ${ctl.connState})")
        if (!writes) return p
        if (ctl.halted) throw fail(if (p.isKlipper) "the controller saw a Klipper fault: send FIRMWARE_RESTART with send_gcode (confirm: true), then reconnect through POST /api/connection" else "the printer is halted: power-cycle it and reconnect", true)
        if (!c.allowsMotion()) throw fail("real-printer safety lock is ON: heating, motion and settings changes are refused (only reports are sent); nothing was sent. Turn the lock off in the app's Settings for a hardware pass", true)
        if (ctl.jobActive) throw fail("refused: a print job is ${ctl.currentJobState}; heating, motion and settings changes would ruin it (use cancel first)", true)
        ctl.operationRefusal("this heating, motion, probing or settings request")?.let { throw Fail(McpResults.failed(it.message ?: "an operation is running").put("refused", true).put("operation", it.operation)) }
        if (p.isKlipper) {
            ctl.refreshKlipperProfile()
            if (p.klipperState != "ready") throw fail("klippy is not ready (state ${p.klipperState}: ${p.klipper?.optString("state_message")}): refused; send FIRMWARE_RESTART or RESTART with send_gcode (confirm: true) first", true)
        }
        return p
    }

    internal fun machine(ctx: ToolContext): MachineBackend = ctx.ctl().machine ?: throw fail("no machine state yet: the printer is not connected")

    /** Send through every batch-0 gate; a refusal, an error or an unsupported answer aborts the tool with a shaped result. */
    internal fun run(ctx: ToolContext, cmd: String, confirm: Boolean = false): JSONObject {
        val r = FoundationTools.sendOne(ctx, cmd, confirm)
        if (r.optBoolean("ok")) return r
        if (r.has("supported")) throw Fail(r)
        throw Fail(McpResults.failed(r.optString("error").ifEmpty { "$cmd failed" }).put("command", cmd).put("sent", r.optBoolean("sent", true))
            .also { o -> if (r.optBoolean("refused")) o.put("refused", true); r.optJSONArray("reply")?.let { o.put("reply", it) } })
    }

    internal fun levelingLabel(ctl: PrinterController): Any = when (ctl.machine?.statusJson()?.optJSONObject("leveling")?.opt0("on") as? Boolean) {
        true -> "on"; false -> "off"; null -> JSONObject.NULL
    }

    internal fun homedNow(ctl: PrinterController, m: MachineBackend): Boolean {
        m.refreshQuick()
        val axes = m.homedAxes()
        return if (axes != null) "xyz".all { it in axes } else ctl.homed
    }

    internal fun withState(ctx: ToolContext, data: JSONObject): JSONObject {
        val ctl = ctx.ctl()
        return data.put("position", ctl.posJson()).put("temps", try { ctl.checkTemps() } catch (e: Exception) { ctl.tempsJson() }).put("leveling", levelingLabel(ctl))
    }

    // ------------------------------------------------------------------ heat

    private fun setTemperature(ctx: ToolContext, a: JSONObject): JSONObject {
        val h = num(a, "hotend"); val b = num(a, "bed"); val wait = flag(a, "wait", false)
        if (h == null && b == null) throw fail("give `hotend` and/or `bed`")
        val p = gate(ctx)
        val m = machine(ctx)
        val lim = m.heaterLimits()
        fun check(name: String, v: Double?, key: String) {
            if (v == null) return
            if (v < 0) throw fail("$name target $v is negative", true)
            val setting = if (key == "nozzle_max") "nozzle_max_c" else "bed_max_c"
            val mx = (lim.opt0(key) as? Number)?.toDouble() ?: if (v > 0) throw fail("the $name limit is unknown (klippy did not report max_temp): refusing to heat", true) else return
            if (v > mx) throw fail("$name target ${fmt(v)} C is above the maximum ${fmt(mx)} C (${lim.optString("source")})" +
                (if (p.isKlipper) "" else ". To change it for this hotend a person sets the app setting $setting with POST /api/config {\"$setting\": <C>}; it is deliberately not settable over MCP"), true)
        }
        check("hotend", h, "nozzle_max"); check("bed", b, "bed_max")
        val warnings = ArrayList<String>()
        val applied = JSONArray()
        if (h != null && h > COLD_C) {
            if (p.isKlipper) {
                val fans = ctx.ctl().connection()?.klipperStatus()?.optJSONArray("fans")
                val has = fans != null && (0 until fans.length()).any { fans.getJSONObject(it).optString("kind") == "heater_fan" && fans.getJSONObject(it).opt("heater")?.toString()?.contains("extruder") != false }
                if (!has) throw fail("refused: " + (if (fans == null) "klippy did not report its fans, so the hotend fan is unknown" else "printer.cfg has no [heater_fan] for the extruder, so nothing runs the hotend fan automatically") +
                    "; the heatbreak is not cooled above ${fmt(COLD_C)} C. Add a [heater_fan] section, or keep the nozzle target at ${fmt(COLD_C)} C or lower", true)
            } else warnings.add("Marlin does not report the hotend fan: on the SKR build FAN1 starts by itself above 50 C (see the fan tool); check that it spins")
        }
        try {
            if (b != null) { run(ctx, "M140 S${fmt(b)}"); applied.put("M140 S${fmt(b)}") }
            if (h != null) { run(ctx, "M104 S${fmt(h)}"); applied.put("M104 S${fmt(h)}") }
            if (wait) {
                if (b != null && b > 0) { run(ctx, "M190 S${fmt(b)}"); applied.put("M190 S${fmt(b)}") }
                if (h != null && h > 0) { run(ctx, "M109 S${fmt(h)}"); applied.put("M109 S${fmt(h)}") }
            }
        } catch (e: Fail) {
            if (e.result.optString("error").contains("timed out")) throw Fail(e.result.put("heating_continues", true).put("temps", ctx.ctl().tempsJson())
                .put("hint", "the target is set and the heater keeps heating; the wait ran into the 120 s per-command limit: poll check_temps"))
            throw e
        }
        val d = JSONObject().put("applied", applied).put("waited", wait && ((b ?: 0.0) > 0 || (h ?: 0.0) > 0))
            .put("limits", JSONObject().put("hotend_max", lim.opt("nozzle_max")).put("bed_max", lim.opt("bed_max")).put("source", lim.optString("source")))
            .put("temps", try { ctx.ctl().checkTemps() } catch (e: Exception) { ctx.ctl().tempsJson() })
        return McpResults.ok(d, warnings)
    }

    private fun cooldown(ctx: ToolContext, a: JSONObject): JSONObject {
        val steppers = flag(a, "steppers", false); val liftZ = num(a, "lift_z")
        gate(ctx)
        val ctl = ctx.ctl()
        val warnings = ArrayList<String>()
        val applied = JSONArray()
        run(ctx, "M104 S0"); applied.put("M104 S0")
        run(ctx, "M140 S0"); applied.put("M140 S0")
        val fanR = FoundationTools.sendOne(ctx, "M107")
        if (fanR.optBoolean("ok")) applied.put("M107") else warnings.add("fan off (M107) was not accepted: ${fanR.optString("error", fanR.optString("reason"))}")
        var lifted = false
        if (liftZ != null) {
            if (homedNow(ctl, machine(ctx))) {
                val cz = ctl.refreshPosition().let { if (it.optBoolean("known")) it.getDouble("z") else null }
                if (cz != null && liftZ > cz) { moveImpl(ctx, JSONObject().put("z", liftZ).put("safe", true), warnings); lifted = true; applied.put("lift to Z${fmt(liftZ)}") }
                else if (cz != null) warnings.add("already at Z${fmt(cz)}, above the requested lift: not lowering")
            } else warnings.add("not homed: the lift was skipped")
        }
        if (steppers) { run(ctx, "M84"); applied.put("M84"); warnings.add("motors are off: ${if (ctl.profile?.isKlipper == true) "klippy forgot the homing, home before moving" else "home again if the carriage was moved by hand"}") }
        return McpResults.ok(JSONObject().put("applied", applied).put("heaters_off", true).put("fan_off", fanR.optBoolean("ok")).put("lifted", lifted).put("steppers_disabled", steppers)
            .put("temps", try { ctl.checkTemps() } catch (e: Exception) { ctl.tempsJson() }), warnings)
    }

    // ------------------------------------------------------------------ motion

    private fun move(ctx: ToolContext, a: JSONObject): JSONObject {
        val warnings = ArrayList<String>()
        val d = moveImpl(ctx, a, warnings)
        return McpResults.ok(withState(ctx, d), warnings)
    }

    /** One guarded move. Returns the data block (without the final position/temps); warnings are appended to [warnings]. */
    internal fun moveImpl(ctx: ToolContext, a: JSONObject, warnings: MutableList<String>): JSONObject {
        val ctl = ctx.ctl()
        val x = num(a, "x"); val y = num(a, "y"); val z = num(a, "z"); val e = num(a, "e")
        if (x == null && y == null && z == null && e == null) throw fail("give at least one of x, y, z, e")
        val mode = a.optString("mode", "absolute").lowercase()
        if (mode != "absolute" && mode != "relative") throw fail("`mode` is \"absolute\" or \"relative\"")
        val relative = mode == "relative"
        val safe = flag(a, "safe", true); val wait = flag(a, "wait", true)
        val allowLowZ = flag(a, "allow_low_z", false); val unhomedOk = flag(a, "unhomed_ok", false)
        val feedArg = num(a, "feedrate")
        if (feedArg != null && feedArg <= 0) throw fail("`feedrate` must be positive")
        val p = gate(ctx)
        val m = machine(ctx)
        if (e != null) {
            if (abs(e) > 100) throw fail("e: at most 100 mm of filament per call", true)
            val t = ctl.hotend ?: throw fail("hotend temperature unknown: run check_temps before an extruder move", true)
            if (t < MIN_EXTRUDE_C) throw fail("cold extrusion refused: hotend is ${fmt(t)} C, below ${fmt(MIN_EXTRUDE_C)} C", true)
        }
        val homed = homedNow(ctl, m)
        val pre = ArrayList<String>(); val seq = ArrayList<String>(); val post = ArrayList<String>()
        val prevRel = ctl.relativeXyz; val prevRelE = ctl.relativeE
        fun f(vararg caps: Double) = fmt(min(feedArg ?: caps[0], caps[1]))

        if (!homed) {
            if (!unhomedOk) throw fail("not homed since the printer started or restarted: use home first (position is unknown and soft limits do not apply)", true)
            if (p.isKlipper) throw fail("Klipper refuses every move until it is homed, even upward Z: use home", true)
            if (x != null || y != null || e != null || z == null || !relative || z <= 0 || z > 50) throw fail("unhomed_ok allows only a relative upward Z move of at most 50 mm (mode: relative, z between 0 and 50)", true)
            val hot = ctl.hotend; val bed = ctl.bed
            if (hot == null || bed == null || hot > COLD_C || bed > COLD_C) throw fail("unhomed_ok needs a cold printer (hotend and bed at most ${fmt(COLD_C)} C, and known: run check_temps)", true)
            pre += "G91"; seq += "G1 Z${fmt(z)} F${f(300.0, 600.0)}"
            if (!prevRel) post += "G90"
            warnings.add("moved up ${fmt(z)} mm without homing: soft limits did not apply")
        } else {
            val pos = ctl.refreshPosition()
            if (!pos.optBoolean("known")) throw fail("the position is unknown (M114 returned none): try again or home", true)
            val cx = pos.getDouble("x"); val cy = pos.getDouble("y"); val cz = pos.getDouble("z")
            val lim = m.softLimits()
            if (lim.isEmpty() && (x != null || y != null || z != null)) throw fail("the soft limits are unknown (M211 / klippy limits not read): refusing to move", true)
            fun clamp(axis: String, t: Double?): Double? {
                if (t == null) return null
                var r = t
                lim["${axis}_max"]?.let { if (r!! > it) { warnings.add("$axis ${fmt(t)} is above the soft limit ${fmt(it)}: clamped"); r = it } }
                lim["${axis}_min"]?.let { if (r!! < it) { warnings.add("$axis ${fmt(t)} is below the soft limit ${fmt(it)}: clamped"); r = it } }
                return r
            }
            val tx = clamp("x", x?.let { if (relative) cx + it else it })
            val ty = clamp("y", y?.let { if (relative) cy + it else it })
            val tz = clamp("z", z?.let { if (relative) cz + it else it })
            if (tz != null && tz < MIN_Z && !allowLowZ) throw fail("target Z ${fmt(tz)} is below ${fmt(MIN_Z)}: refused (pass allow_low_z for a deliberate paper test, or shift the offset instead)", true)
            val liftTo = min(LIFT_Z, lim["z_max"] ?: LIFT_Z)
            val moveXY = (tx != null && abs(tx - cx) > 0.001) || (ty != null && abs(ty - cy) > 0.001)
            val finalZ = tz ?: cz
            val xyFeed = f(3000.0, 12000.0)
            if (moveXY) {
                if (!safe) {
                    if (cz < liftTo - 0.001 || finalZ < liftTo - 0.001) throw fail("an XY move with the nozzle (now Z${fmt(cz)}, target Z${fmt(finalZ)}) below Z${fmt(liftTo)} is refused: use safe: true, which lifts first", true)
                    seq += "G1 X${fmt(tx ?: cx)} Y${fmt(ty ?: cy)}${if (tz != null && abs(tz - cz) > 0.001) " Z${fmt(tz)}" else ""} F$xyFeed"
                } else {
                    var travelZ = cz
                    if (cz < liftTo - 0.001) { seq += "G1 Z${fmt(liftTo)} F${f(600.0, 1500.0)}"; travelZ = liftTo; warnings.add("lifted to Z${fmt(liftTo)} before the XY move (nozzle was at Z${fmt(cz)})") }
                    seq += "G1 X${fmt(tx ?: cx)} Y${fmt(ty ?: cy)} F$xyFeed"
                    if (abs(finalZ - travelZ) > 0.001) seq += "G1 Z${fmt(finalZ)} F${f(600.0, if (finalZ < travelZ) 600.0 else 1500.0)}"
                }
            } else if (tz != null && abs(tz - cz) > 0.001) seq += "G1 Z${fmt(tz)} F${f(600.0, if (tz < cz) 600.0 else 1500.0)}"
            pre += "G90"; if (prevRel) post += "G91"
        }
        if (e != null) {
            pre += "M83"; seq += "G1 E${fmt(e)} F${f(300.0, 1500.0)}"
            if (!prevRelE) post.add(0, "M82")
        }
        if (feedArg != null && feedArg > 12000) warnings.add("feedrate capped at 12000 mm/min")
        if (seq.isEmpty()) return JSONObject().put("commands", JSONArray()).put("note", "already at the target: nothing sent")
        val sent = JSONArray()
        var failure: Fail? = null
        try {
            for (c in pre + seq) { run(ctx, c); sent.put(c) }
            if (wait) { run(ctx, "M400"); sent.put("M400") } else warnings.add("wait is false: the position below is where the last queued move ends, the machine may still be moving")
        } catch (ex: Fail) { failure = ex }
        for (c in post) try { FoundationTools.sendOne(ctx, c); sent.put(c) } catch (_: Exception) {}
        failure?.let { throw Fail(it.result.put("commands_sent", sent)) }
        try { ctl.refreshPosition() } catch (e: Exception) { warnings.add("could not re-read the position after the move: ${e.message}") }
        return JSONObject().put("commands", sent).put("mode", mode).put("safe", safe)
    }

    private fun park(ctx: ToolContext, a: JSONObject): JSONObject {
        val zr = num(a, "z") ?: 30.0; val x = num(a, "x"); val y = num(a, "y")
        gate(ctx)
        val ctl = ctx.ctl()
        val m = machine(ctx)
        if (!homedNow(ctl, m)) throw fail("not homed: park needs a known position, use home first", true)
        val warnings = ArrayList<String>()
        val cur = ctl.refreshPosition()
        val cz = if (cur.optBoolean("known")) cur.getDouble("z") else throw fail("the position is unknown (M114 returned none)", true)
        val zt = max(zr, cz)
        if (zr < cz) warnings.add("already at Z${fmt(cz)}, above the requested Z${fmt(zr)}: not lowering")
        val d = moveImpl(ctx, JSONObject().put("z", zt).put("safe", true), warnings)
        if (x != null || y != null) {
            val b = JSONObject().put("safe", true); x?.let { b.put("x", it) }; y?.let { b.put("y", it) }
            val d2 = moveImpl(ctx, b, warnings)
            val all = JSONArray(); d.optJSONArray("commands")?.let { for (i in 0 until it.length()) all.put(it.get(i)) }
            d2.optJSONArray("commands")?.let { for (i in 0 until it.length()) all.put(it.get(i)) }
            d2.put("commands", all)
            return McpResults.ok(withState(ctx, d2.put("parked", true)), warnings)
        }
        return McpResults.ok(withState(ctx, d.put("parked", false)), warnings)
    }

    private fun steppers(ctx: ToolContext, a: JSONObject): JSONObject {
        if (!a.has("enable") || a.isNull("enable")) throw fail("`enable` (true or false) is required")
        val enable = a.optBoolean("enable")
        val axes = ArrayList<String>()
        a.optJSONArray("axes")?.let { arr -> for (i in 0 until arr.length()) { val s = arr.optString(i).lowercase(); if (s !in setOf("x", "y", "z", "e")) throw fail("axes: x, y, z or e (got \"$s\")"); axes.add(s) } }
        val p = gate(ctx)
        val ctl = ctx.ctl()
        val warnings = ArrayList<String>()
        val cmd: String
        if (!enable) {
            if (p.isKlipper) {
                if (axes.isNotEmpty()) throw unsupported("Klipper's M84/M18 disable every motor: they take no axis arguments", "command:M84 with axes", "SET_STEPPER_ENABLE STEPPER=stepper_x ENABLE=0 (one call per stepper, via send_gcode)")
                cmd = "M84"; warnings.add("klippy forgets what is homed when the motors go off: home before the next move")
            } else { cmd = "M84" + axes.joinToString("") { " ${it.uppercase()}" }; warnings.add("the motors are off: home again if the carriage or the bed was moved by hand") }
        } else {
            if (p.isKlipper) throw unsupported("M17 does not exist in klippy: motors switch on by themselves with the next move or homing", "command:M17",
                "SET_STEPPER_ENABLE STEPPER=stepper_x ENABLE=1 (one call per stepper, via send_gcode), or home")
            cmd = "M17" + axes.joinToString("") { " ${it.uppercase()}" }
        }
        run(ctx, cmd)
        val d = JSONObject().put("enabled", enable).put("applied", cmd).put("axes", JSONArray(axes))
        if (p.isKlipper) { ctl.machine?.refreshQuick(); d.put("homed", ctl.machine?.homedAxes()?.let { ax -> "xyz".all { it in ax } } ?: false) } else d.put("homed", ctl.homed)
        return McpResults.ok(d, warnings)
    }

    // ------------------------------------------------------------------ endstops and fans

    private fun endstops(ctx: ToolContext): JSONObject {
        val p = gate(ctx, writes = false)
        val ctl = ctx.ctl()
        if (p.isKlipper && ctl.jobActive) throw fail("refused: a print job is ${ctl.currentJobState}; the in-process endstop query would wait for klippy's G-code queue (the cached values are in get_status machine.endstops)", true)
        val j = machine(ctx).endstops()
        val note = if (p.isKlipper) "as klippy reads them: with Z homing on the probe the z endstop is the probe pin itself; the BLTouch polarity (stowed vs deployed) is not assumed here"
            else "x/y/z are the min endstops; z_probe (BLTouch): TRIGGERED when stowed or pushed, open when deployed and free"
        return McpResults.ok(j.put("note", note))
    }

    private fun fan(ctx: ToolContext, a: JSONObject): JSONObject {
        val speed = num(a, "speed") ?: throw fail("`speed` (0-255) is required")
        val index = num(a, "index")?.toInt() ?: 0
        if (speed % 1.0 != 0.0 || speed < 0 || speed > 255) throw fail("`speed` is a whole number from 0 to 255")
        if (index < 0 || index > 3) throw fail("`index` is 0 to 3")
        val p = gate(ctx)
        val m = machine(ctx)
        val s = speed.toInt()
        val cmd: String
        if (p.isKlipper) {
            if (index != 0) throw unsupported("klippy's M106 has no P index: it drives only the [fan] section (index 0)", "command:M106 P$index",
                "SET_FAN_SPEED FAN=<name> SPEED=<0..1> for a [fan_generic] section (via send_gcode); heater_fan and controller_fan sections are automatic and cannot be set")
            cmd = if (s == 0) "M107" else "M106 S$s"
        } else {
            val auto = m.fans().optJSONArray("fans")?.let { arr -> (0 until arr.length()).map { arr.getJSONObject(it) }.filter { it.optBoolean("automatic") }.map { it.optInt("index") } } ?: emptyList()
            if (index in auto) throw fail("fan $index is run by the firmware itself on this board (automatic): it is not set from the host", true)
            cmd = if (index == 0) (if (s == 0) "M107" else "M106 S$s") else (if (s == 0) "M107 P$index" else "M106 P$index S$s")
        }
        run(ctx, cmd)
        if (p.isKlipper) m.refreshQuick()
        val d = m.fans().put("applied", cmd).put("index", index).put("speed", s)
        return McpResults.ok(d)
    }

    // ------------------------------------------------------------------ settings

    private fun getSettings(ctx: ToolContext): JSONObject {
        gate(ctx, writes = false)
        val j = machine(ctx).settings()
        val notes = ArrayList<String>()
        j.optJSONArray("notes")?.let { for (i in 0 until it.length()) notes.add(it.getString(i)) }
        if (ctx.ctl().profile?.isKlipper != true) notes.add("M206 Z: negative = nozzle further from the bed (logical Z = native Z + M206). M851 Z: negative on this printer's BLTouch. Klipper's equivalents have the opposite sign.")
        return McpResults.ok(j, notes)
    }

    private class Plan(val commands: List<String>, val read: (JSONObject) -> Any?, val persistent: Boolean, val persistence: String, val note: String? = null)

    private fun range(v: Double, lo: Double, hi: Double, what: String): Double {
        if (v < lo || v > hi) throw fail("$what $v is outside the allowed range $lo..$hi", true)
        return v
    }

    private fun plan(p: CapabilityProfile, name: String, value: Double?, values: JSONObject?): Plan {
        val k = p.isKlipper
        fun need(): Double = value ?: throw fail("`value` is required for $name")
        fun sub(o: JSONObject?, a: String, b: String): Any? = o?.optJSONObject(a)?.opt0(b)
        return when (name) {
            "home_offset_z" -> {
                if (k) throw unsupported("home_offset_z is Marlin's M206 Z; klippy's equivalent has the opposite sign and its own name", "setting:home_offset_z",
                    "gcode_offset_z (SET_GCODE_OFFSET Z=<v>): positive = nozzle further from the bed, so M206 Z-0.1 is gcode_offset_z 0.1; the permanent value is the probe z_offset in printer.cfg")
                val v = range(need(), -10.0, 10.0, "home_offset_z")
                Plan(listOf("M206 Z${fmt(v)}"), { sub(it, "home_offset", "z") }, false, "RAM until the board restarts; save: true (M500) stores it in EEPROM",
                    "Marlin M206 Z: negative = nozzle further from the bed (logical Z = native Z + M206)")
            }
            "gcode_offset_z" -> {
                if (!k) throw unsupported("gcode_offset_z is Klipper's SET_GCODE_OFFSET; on Marlin the home offset is M206 Z with the opposite sign", "setting:gcode_offset_z",
                    "home_offset_z (M206 Z<v>): negative = nozzle further from the bed, so a Klipper gcode_offset_z 0.1 is M206 Z-0.1")
                val v = range(need(), -10.0, 10.0, "gcode_offset_z")
                Plan(listOf("SET_GCODE_OFFSET Z=${fmt(v)}"), { sub(it, "home_offset", "z") }, false, "this klippy session only: lost at the next klippy restart; SAVE_CONFIG does not store it. The permanent value is z_offset under [bltouch] in printer.cfg",
                    "Klipper SET_GCODE_OFFSET Z: positive = nozzle further from the bed, the OPPOSITE sign of Marlin's M206 Z; no move happens until the next Z move")
            }
            "probe_offset_z" -> {
                if (k) throw unsupported("klippy reads the probe z_offset from printer.cfg when it starts", "setting:probe_offset_z",
                    "edit z_offset under [bltouch] (or [probe]) in printer.cfg and RESTART, or PROBE_CALIBRATE then SAVE_CONFIG (restarts klippy; the sign is positive where Marlin's M851 Z was negative: M851 Z-1.71 = z_offset 1.71); gcode_offset_z for this session only")
                val v = range(need(), -10.0, 10.0, "probe_offset_z")
                Plan(listOf("M851 Z${fmt(v)}"), { sub(it, "probe_offset", "z") }, false, "RAM until the board restarts; save: true (M500) stores it in EEPROM",
                    "Marlin M851 Z: negative on this printer (the nozzle is above the probe's trigger point). Klipper's probe z_offset has the opposite sign")
            }
            "e_steps" -> {
                if (k) throw unsupported("klippy has no steps/mm: the extruder is set by rotation_distance", "setting:e_steps",
                    "extruder_rotation_distance (SET_EXTRUDER_ROTATION_DISTANCE DISTANCE=<mm>): rotation_distance = full_steps_per_rotation(200) * microsteps(16) / steps_per_mm, e.g. 3200 / 93 = 34.409")
                val v = range(need(), 10.0, 2000.0, "e_steps")
                Plan(listOf("M92 E${fmt(v)}"), { sub(it, "steps_per_mm", "e") }, false, "RAM until the board restarts; save: true (M500) stores it in EEPROM")
            }
            "extruder_rotation_distance" -> {
                if (k.not()) throw unsupported("extruder_rotation_distance is Klipper's; Marlin sets steps/mm", "setting:extruder_rotation_distance", "e_steps (M92 E<steps/mm>): steps_per_mm = 200 * 16 / rotation_distance")
                val v = range(need(), 5.0, 100.0, "extruder_rotation_distance")
                Plan(listOf("SET_EXTRUDER_ROTATION_DISTANCE DISTANCE=${fmt(v)}"), { sub(it, "rotation_distance", "e") }, false,
                    "this klippy session only; the permanent value is rotation_distance under [extruder] in printer.cfg (edit it and RESTART)")
            }
            "pid_hotend", "pid_bed" -> {
                if (k) throw unsupported("klippy loads PID values from printer.cfg; they are not set at run time", "setting:$name",
                    "edit pid_Kp / pid_Ki / pid_Kd under [${if (name == "pid_hotend") "extruder" else "heater_bed"}] in printer.cfg and RESTART, or PID_CALIBRATE HEATER=${if (name == "pid_hotend") "extruder" else "heater_bed"} TARGET=<C> then SAVE_CONFIG (restarts klippy)")
                val v = values ?: throw fail("`values` {p, i, d} is required for $name")
                fun g(key: String): Double = try { v.getDouble(key) } catch (e: Exception) { throw fail("`values.$key` must be a number") }.let { range(it, 0.0, 2000.0, "pid $key") }
                val (pp, ii, dd) = Triple(g("p"), g("i"), g("d"))
                val code = if (name == "pid_hotend") "M301" else "M304"
                val sect = if (name == "pid_hotend") "hotend" else "bed"
                Plan(listOf("$code P${fmt(pp)} I${fmt(ii)} D${fmt(dd)}"), { s -> s.optJSONObject("pid")?.optJSONObject(sect)?.let { JSONObject().put("p", it.opt("p")).put("i", it.opt("i")).put("d", it.opt("d")) } },
                    false, "RAM until the board restarts; save: true (M500) stores it in EEPROM")
            }
            "max_accel" -> {
                val v = range(need(), 50.0, 20000.0, "max_accel")
                if (k) Plan(listOf("SET_VELOCITY_LIMIT ACCEL=${fmt(v)}"), { sub(it, "accel", "print") ?: it.opt0("max_accel") }, false, "this klippy session only; printer.cfg max_accel is the permanent value")
                else Plan(listOf("M204 P${fmt(v)} T${fmt(v)}"), { sub(it, "accel", "print") }, false, "RAM until the board restarts; save: true (M500) stores it in EEPROM")
            }
            "max_velocity" -> {
                if (!k) throw unsupported("Marlin limits speed per axis (M203)", "setting:max_velocity", "send_gcode M203 X<mm/s> Y<mm/s> (not wrapped here)")
                val v = range(need(), 10.0, 1000.0, "max_velocity")
                Plan(listOf("SET_VELOCITY_LIMIT VELOCITY=${fmt(v)}"), { sub(it, "max_feedrate", "x") }, false, "this klippy session only; printer.cfg max_velocity is the permanent value")
            }
            "pressure_advance" -> {
                val v = range(need(), 0.0, 2.0, "pressure_advance")
                if (k) Plan(listOf("SET_PRESSURE_ADVANCE ADVANCE=${fmt(v)}"), { sub(it, "pressure_advance", "advance") }, false, "this klippy session only; the permanent value is pressure_advance under [extruder] in printer.cfg")
                else Plan(listOf("M900 K${fmt(v)}"), { sub(it, "pressure_advance", "advance") }, false, "RAM until the board restarts; save: true (M500) stores it in EEPROM; needs Linear Advance in the firmware (unknown command otherwise)")
            }
            else -> throw fail("unknown setting \"$name\"; one of home_offset_z, gcode_offset_z, probe_offset_z, e_steps, extruder_rotation_distance, pid_hotend, pid_bed, max_accel, max_velocity, pressure_advance")
        }
    }

    private fun setSetting(ctx: ToolContext, a: JSONObject): JSONObject {
        val name = a.optString("name").trim()
        if (name.isEmpty()) throw fail("`name` is required")
        val value = num(a, "value"); val values = a.optJSONObject("values"); val save = flag(a, "save", false)
        val p = gate(ctx)
        val pl = plan(p, name, value, values)
        val m = machine(ctx)
        if (save && !p.isKlipper) ctx.requireCap("EEPROM")?.let { throw Fail(it) }
        val warnings = ArrayList<String>()
        val before = try { pl.read(m.settings()) } catch (e: Exception) { warnings.add("could not read the previous value: ${e.message}"); null }
        val applied = JSONArray()
        for (c in pl.commands) { run(ctx, c); applied.put(c) }
        var saved = false
        if (save) {
            if (p.isKlipper) warnings.add("save is not available for a Klipper runtime change: $name is ${pl.persistence}")
            else { run(ctx, "M500"); applied.put("M500"); saved = true }
        }
        val after = try { pl.read(m.settings()) } catch (e: Exception) { warnings.add("could not read the value back: ${e.message}"); null }
        if (after != null && value != null && after is Number && abs(after.toDouble() - value) > 0.0006 + abs(value) * 1e-4) warnings.add("read back $after, not the requested ${fmt(value)}: check the firmware reply")
        pl.note?.let { warnings.add(it) }
        val d = JSONObject().put("name", name).put("applied", applied).put("previous", nul(before)).put("current", nul(after))
            .put("persistent", saved).put("persistence", if (saved) "stored in EEPROM (M500)" else pl.persistence).put("saved", saved)
        value?.let { d.put("value", it) }
        return McpResults.ok(d, warnings)
    }

    private fun nul(v: Any?): Any = v ?: JSONObject.NULL

    private fun saveSettings(ctx: ToolContext, a: JSONObject): JSONObject {
        val confirm = flag(a, "confirm", false)
        val p = gate(ctx)
        val ctl = ctx.ctl()
        if (!p.isKlipper) {
            ctx.requireCap("EEPROM")?.let { throw Fail(it) }
            run(ctx, "M500")
            return McpResults.ok(JSONObject().put("saved", true).put("applied", "M500").put("note", "offsets, steps, PID, leveling state and the mesh in RAM are now in EEPROM"))
        }
        if (!confirm) throw fail("SAVE_CONFIG restarts klippy (the heaters go off, the board link drops and the app reconnects, nothing stays homed): repeat with confirm: true", true)
        val m = machine(ctx)
        val pending = m.settings().optBoolean("save_config_pending")
        if (!pending) return McpResults.ok(JSONObject().put("saved", false).put("restarted", false).put("reason", "nothing is pending: SAVE_CONFIG writes only what PID_CALIBRATE, PROBE_CALIBRATE or BED_MESH_PROFILE SAVE queued, never SET_GCODE_OFFSET / SET_VELOCITY_LIMIT / SET_PRESSURE_ADVANCE changes; nothing was sent"),
            listOf("to keep a runtime value, edit printer.cfg"))
        run(ctx, "SAVE_CONFIG", confirm = true)
        // klippy restarts itself after the command; wait, then rebuild the link (retried: klippy can still be connecting to the board)
        val err: String? = FoundationTools.reconnectWithRetry(ctx)
        val reconnected = err == null
        val p2 = ctl.profile
        if (p2?.isKlipper == true) ctl.refreshKlipperProfile()
        val d = JSONObject().put("saved", true).put("restarted", true).put("reconnected", reconnected).put("klippy_state", nul(p2?.klipperState))
            .put("position", ctl.posJson()).put("homed", false).put("note", "klippy restarted: heaters are off, nothing is homed (position.known is false until home); printer.cfg's startup script loads the saved bed mesh about 10 s after klippy is ready (mesh_loaded says whether it has); if it has not, BED_MESH_PROFILE LOAD=<name>")
        err?.let { d.put("reconnect_error", it) }
        // the startup script loads the saved mesh a few seconds after klippy is ready: say what it looks like now
        Thread.sleep(8000)
        try { ctl.refreshKlipperProfile(); m.refresh(); d.put("mesh_loaded", m.statusJson().optJSONObject("leveling")?.opt("mesh_loaded") ?: JSONObject.NULL) } catch (_: Exception) {}
        return if (reconnected && p2?.klipperState == "ready") McpResults.ok(d) else JSONObject().put("ok", false).put("error", "SAVE_CONFIG was sent but the printer is not back: ${err ?: "klippy state ${p2?.klipperState}"}; reconnect through POST /api/connection").put("data", d)
    }

    private fun resetSettings(ctx: ToolContext, a: JSONObject): JSONObject {
        val confirm = flag(a, "confirm", false)
        val p = gate(ctx)
        if (p.isKlipper) throw unsupported("there is no EEPROM to reset on Klipper: settings live in printer.cfg", "command:M502",
            "restore printer.cfg from the dated backup SAVE_CONFIG leaves next to it (printer-<date>_<time>.cfg), then RESTART (send_gcode, confirm: true)")
        ctx.requireCap("EEPROM")?.let { throw Fail(it) }
        if (!confirm) throw fail("M502 loads the firmware defaults: the offsets (M206, M851), the steps/mm, the PID values and the leveling mesh are erased from RAM (and from EEPROM if you then save). Repeat with confirm: true", true)
        run(ctx, "M502")
        val warnings = listOf("offsets (M206, M851), the mesh, steps and PID are now the firmware defaults in RAM: re-enter them, then save_settings (M500); a reboot without saving brings back the stored values")
        val fresh = try { machine(ctx).settings() } catch (e: Exception) { null }
        return McpResults.ok(JSONObject().put("applied", "M502").put("settings", nul(fresh)), warnings)
    }
}
