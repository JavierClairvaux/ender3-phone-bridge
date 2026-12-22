package com.javcabr.printerbridge.server.mcp

import com.javcabr.printerbridge.printer.Bounded
import com.javcabr.printerbridge.printer.CapabilityProfile
import com.javcabr.printerbridge.printer.MachineBackend
import com.javcabr.printerbridge.printer.OpToken
import com.javcabr.printerbridge.printer.OperationBusyException
import com.javcabr.printerbridge.printer.opt0
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.Fail
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.fail
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.flag
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.fmt
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.gate
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.guarded
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.homedNow
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.machine
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.moveImpl
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.num
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.run
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.unsupported
import com.javcabr.printerbridge.server.mcp.HeatMotionTools.withState
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Batch 3: probing, the paper test, offsets and the bed mesh basics. The same tools and result shapes on Marlin and on Klipper; the firmware commands differ:
 *
 *  | tool | Marlin | Klipper (klippy) |
 *  |---|---|---|
 *  | probe_point | `G30 X Y` (probe XY), N times | move the nozzle to probe XY minus the probe offsets, `PROBE` (N = 1) or `PROBE_ACCURACY SAMPLES=N` |
 *  | probe_five_point | five probes, mesh read from `M503` | five probes, mesh heights from klippy's own mesh object (`calc_z`) |
 *  | probe_trigger_scan | `M401`, `G1 Z` steps, `M119` | unsupported: `PROBE` already prints the trigger Z |
 *  | probe_deploy / probe_stow / probe_status | `M401` / `M402` / `M119` | `BLTOUCH_DEBUG COMMAND=pin_down / pin_up`, in-process endstop query (a BLTouch only) |
 *  | paper_step | guarded move (never below logical Z0.1) | the same guarded move |
 *  | probe_calibrate | unsupported (paper_step + set_home_offset / set_setting probe_offset_z) | `PROBE_CALIBRATE`, `TESTZ`, `ACCEPT`, `ABORT` |
 *  | set_home_offset | `M206 Z` | `SET_GCODE_OFFSET Z` |
 *  | leveling | `M420 S0/S1` | `BED_MESH_CLEAR` / `BED_MESH_PROFILE LOAD=` |
 *  | mesh_get / mesh_clear / mesh_set_point | `M503` / `M421` x25 / `M421` | klippy's mesh / `BED_MESH_CLEAR` / unsupported |
 *  | mesh_verify | step-count test at the centre | unsupported (the mesh is relative to the probe's own readings; probe_five_point checks drift) |
 *
 * Every reading is given as native Z (what the probe prints) and logical Z (what G-code uses): logical = native + M206 Z on Marlin, native - the G-code offset on Klipper.
 * Every command goes through [FoundationTools.sendOne] (job guard, safety lock, Klipper not-ready refusal). A tool that can take long (several probes, a scan) runs as an
 * exclusive operation: the call returns after `wait_s` with a running operation whose `result` is the tool's result, and every other printer tool is refused while it runs.
 */
object ProbeTools : ToolGroup {
    private const val LIFT_Z = 5.0
    private const val MIN_Z = 0.1
    private const val HARD_FLOOR_Z = -1.0
    private const val DRIFT_REBUILD_MM = 0.15
    private const val VERIFY_Z = 8.0
    private const val VERIFY_TOLERANCE_STEPS = 10

    private val W = Schema.num("How long the call waits for the result before it returns a running operation to poll with get_operation (default 60, at most 90)")

    override fun tools(ctx: ToolContext): List<McpTool> = listOf(
        McpTool("probe_point",
            "Probe the bed at `x`, `y` (the PROBE's position on the bed, not the nozzle's) `repeat` times (1 to 10, default 1) and report every reading as native Z (what the probe prints) and logical Z (what G-code uses), with mean, min, max and spread (max - min). " +
                "The nozzle goes to probe XY minus the probe's x/y offsets (the result says which nozzle XY it used; the point is refused when the nozzle cannot reach it). It lifts to Z5 before moving and afterwards. " +
                "Marlin: `G30 X Y` per reading (refused when the probe Z offset M851 Z is 0). Klipper: the nozzle move, then `PROBE` (one reading) or `PROBE_ACCURACY SAMPLES=n`; klippy's own statistics come back as `firmware_stats`. " +
                "Needs a probe, a homed printer, no print job, the safety lock off and (Klipper) klippy ready. It can outlive the call: after `wait_s` it returns a running operation (get_operation shows the result when it ends); other printer tools are refused meanwhile.",
            Schema.obj("x" to Schema.num("Probe X on the bed (mm)"), "y" to Schema.num("Probe Y on the bed (mm)"), "repeat" to Schema.int("Readings at this point, 1 to 10 (default 1)"), "wait_s" to W,
                required = listOf("x", "y"))) { a -> probePoint(ctx, a) },
        McpTool("probe_five_point",
            "Probe the four corners (default 30 and 190 mm, probe XY) and the centre, report each reading (native and logical Z), the spread over the five, each point's height relative to the reference, " +
                "and the drift against the stored mesh: drift = (reading - reference) - (mesh at that point - mesh reference). Verdict `rebuild` when any drift is above 0.15 mm, `ok` otherwise; spread under 0.3 mm means a level bed. " +
                "`reference`: `center` (default: the centre reading and the mesh at the centre, so a uniform shift cancels), `base` (the firmware's own base: Marlin -M206 Z, Klipper 0, because klippy prints the bed height and its mesh holds bed heights; the mesh is assumed to hold heights above that), or a number (a native Z that corresponds to mesh value 0). " +
                "Mesh heights: Marlin reads M503 and assumes the 5 x 5 grid spans probe 30..190 mm (`mesh_min` / `mesh_max` override); Klipper asks klippy's mesh for its own interpolation at each point. With no mesh loaded the drift is null and the verdict says so. " +
                "Same preconditions and operation behaviour as probe_point. Each point is a full probe (about 8 s on a BLTouch).",
            Schema.obj("reference" to Schema.str("center (default), base, or a number (native Z)"), "min" to Schema.num("Corner low probe X/Y (default 30)"), "max" to Schema.num("Corner high probe X/Y (default 190)"),
                "mesh_min" to Schema.num("Marlin: probe XY of the first mesh point (default 30)"), "mesh_max" to Schema.num("Marlin: probe XY of the last mesh point (default 190)"), "wait_s" to W)) { a -> probeFivePoint(ctx, a) },
        McpTool("probe_trigger_scan",
            "Marlin only: find where the probe pin triggers by stepping the nozzle down, instead of trusting a probe: deploy (M401), at probe XY `x`,`y` step down from `from_z` (default 5) in the coarsest of `steps` (default [0.5, 0.2, 0.05] mm), reading M119 after each step, until z_probe reads TRIGGERED; then back up one step and repeat with the next finer step; down to `to_z` (default 0.5, never below 0.1 logical). " +
                "Returns the logical trigger Z (the probe offset M851 Z is its negative: a trigger at 1.71 reproduces M851 Z-1.71), the native Z, and the bracket. Leveling is switched off for the scan and restored; the probe is stowed afterwards even when the scan fails. " +
                "Klipper: unsupported, `PROBE` prints the trigger Z directly (probe_point) and probe_calibrate sets the z_offset. Same preconditions and operation behaviour as probe_point.",
            Schema.obj("x" to Schema.num("Probe X (mm)"), "y" to Schema.num("Probe Y (mm)"), "from_z" to Schema.num("Start height, logical mm (default 5)"), "to_z" to Schema.num("Lowest height to try, logical mm (default 0.5, at least 0.1)"),
                "steps" to JSONObject().put("type", "array").put("items", JSONObject().put("type", "number")).put("description", "Step sizes in mm, coarse to fine (default [0.5, 0.2, 0.05])"), "wait_s" to W,
                required = listOf("x", "y"))) { a -> probeTriggerScan(ctx, a) },
        McpTool("probe_deploy",
            "Deploy the probe pin. Marlin: M401. Klipper: BLTOUCH_DEBUG COMMAND=pin_down (a BLTouch only: klippy has no deploy for a fixed probe, supported:false). Stow it again with probe_stow. " +
                "Refused during a print job, with the safety lock on, or while Klipper is not ready.", Schema.obj()) { guarded { probeDeploy(ctx, true) } },
        McpTool("probe_stow",
            "Stow the probe pin. Marlin: M402. Klipper: BLTOUCH_DEBUG COMMAND=pin_up (a BLTouch only). Reads the probe state afterwards and warns when it still reads TRIGGERED (a pushed pin: BLTOUCH_DEBUG COMMAND=reset on Klipper). " +
                "Refused during a print job, with the safety lock on, or while Klipper is not ready.", Schema.obj()) { guarded { probeDeploy(ctx, false) } },
        McpTool("probe_status",
            "The probe's state, read now: Marlin M119 `z_probe`; Klipper the in-process endstop query (it waits for klippy's G-code queue and is refused during a print job). The result says what the reading means on this firmware: " +
                "Marlin's BLTouch reads TRIGGERED when stowed or pushed and `open` when deployed and free; klippy's reads `open` stowed and deployed and TRIGGERED only when the pin is pushed in (it then flashes red until BLTOUCH_DEBUG COMMAND=reset).",
            Schema.obj()) { guarded { probeStatus(ctx) } },
        McpTool("paper_step",
            "One guarded step of the paper test: lift to Z5, move to nozzle `x`,`y` (omit both to stay), descend to logical `z`. Never below logical Z0.1 unless `allow_low_z` (then never below -1). Returns the position. " +
                "Use it with set_home_offset (both firmwares: the offset shifts where logical Z0 is) or, on Klipper, with probe_calibrate, which sets the probe z_offset itself. Refused until the printer is homed, during a print job, with the safety lock on, or while Klipper is not ready.",
            Schema.obj("x" to Schema.num("Nozzle X (mm)"), "y" to Schema.num("Nozzle Y (mm)"), "z" to Schema.num("Logical Z to descend to (mm)"), "allow_low_z" to Schema.bool("Allow Z below 0.1 (to -1), default false"),
                required = listOf("z"))) { a -> guarded { paperStep(ctx, a) } },
        McpTool("probe_calibrate",
            "Klipper only: the probe z_offset by the paper test, with klippy's own commands. `action`: `start` (PROBE_CALIBRATE: probes at the nozzle's `x`,`y` (default: where it is), moves the nozzle over the probed point at the trigger height, and starts the manual probe), " +
                "`step` (TESTZ Z=`delta`, mm, negative lowers; refused below the floor: the bed as the current z_offset puts it plus 0.1 mm, or 1 mm below with `allow_low_z`), `accept` (ACCEPT: klippy computes the new z_offset and queues it; save_settings with confirm writes printer.cfg and restarts klippy), `abort` (ABORT), `status`. " +
                "Marlin: unsupported (paper_step + set_home_offset for a session shift, set_setting probe_offset_z for M851, then save_settings). `start` can outlive the call like probe_point. Refused during a print job, with the safety lock on, or while klippy is not ready.",
            Schema.obj("action" to Schema.str("start, step, accept, abort or status"), "x" to Schema.num("start: nozzle X"), "y" to Schema.num("start: nozzle Y"), "delta" to Schema.num("step: relative Z in mm (negative lowers)"),
                "allow_low_z" to Schema.bool("step: allow 1 mm below the bed as the current z_offset puts it"), "wait_s" to W, required = listOf("action"))) { a -> probeCalibrate(ctx, a) },
        McpTool("set_home_offset",
            "Shift where logical Z0 is, for the paper test: give `z` (absolute) or `delta` (relative, at most 1 mm per call). Marlin: `M206 Z` (negative = the nozzle further from the bed). Klipper: `SET_GCODE_OFFSET Z` (positive = further from the bed: the opposite sign; this klippy session only). " +
                "`z` and `delta` use the connected firmware's own sign; the result's `shift_away_from_bed_mm` says which way the nozzle moved on either firmware. Afterwards the tool re-issues the current logical Z (when the printer is homed and Z is at least 0.1) so the nozzle really moves. " +
                "`save: true` stores it with M500 on Marlin; on Klipper it is not storable (the permanent value is the probe z_offset: probe_calibrate, then save_settings). Refused during a print job, with the safety lock on, or while Klipper is not ready.",
            Schema.obj("z" to Schema.num("New offset (the firmware's own sign)"), "delta" to Schema.num("Change relative to the current offset"), "save" to Schema.bool("Marlin: M500 afterwards"),
                "reissue_z" to Schema.bool("Re-issue the current Z so the nozzle moves (default true)"))) { a -> guarded { setHomeOffset(ctx, a) } },
        McpTool("leveling",
            "Switch bed leveling on or off. Marlin: M420 S1 / S0 (the firmware turns it back ON after every G28). Klipper: off = BED_MESH_CLEAR (the profile stays stored), on = BED_MESH_PROFILE LOAD=`profile` (default: the last active profile, else `default`; refused when no profile exists: run send_gcode BED_MESH_CALIBRATE first). " +
                "Reads the state back. Refused during a print job, with the safety lock on, or while Klipper is not ready.",
            Schema.obj("enable" to Schema.bool("true = on, false = off"), "profile" to Schema.str("Klipper: the profile to load"), required = listOf("enable"))) { a -> guarded { leveling(ctx, a) } },
        McpTool("mesh_get",
            "The bed mesh, one shape on both firmwares: loaded, type, profile and profiles (Klipper), `saved` (Klipper: false while BED_MESH_CALIBRATE's mesh is only in klippy's memory: SAVE_CONFIG writes it and restarts klippy), grid [columns, rows], `matrix` (rows = Y index, columns = X index), z_min, z_max, spread, bounds. " +
                "Marlin: M503 (the bounds are an assumption, 30..190 mm, and say so). Klipper: klippy's mesh object, in-process. Read-only: works during a print job.", Schema.obj()) { guarded { meshGet(ctx) } },
        McpTool("mesh_clear",
            "Unload the mesh. Klipper: BED_MESH_CLEAR (the profile stays stored; leveling with enable true loads it again). Marlin: M421 Z0 on every point (the mesh in RAM is erased until M501 reloads the saved one), which needs `confirm: true`. " +
                "Refused during a print job, with the safety lock on, or while Klipper is not ready.", Schema.obj("confirm" to Schema.bool("Marlin: required"))) { a -> guarded { meshClear(ctx, a) } },
        McpTool("mesh_set_point",
            "Marlin only: set one mesh point, M421 I<i> J<j> Z<z> (`relative: true` adds with Q). The mesh heights are relative to the leveling base, so |z| above 1 mm is refused. Klipper: unsupported (the mesh is rebuilt with BED_MESH_CALIBRATE; BED_MESH_OFFSET shifts it). " +
                "Refused during a print job, with the safety lock on.",
            Schema.obj("i" to Schema.int("X index of the point (0 to grid columns - 1)"), "j" to Schema.int("Y index of the point"), "z" to Schema.num("Height in mm"), "relative" to Schema.bool("Add to the point instead of replacing it"),
                required = listOf("i", "j", "z"))) { a -> guarded { meshSetPoint(ctx, a) } },
        McpTool("mesh_verify",
            "Marlin only: check that the mesh the firmware applies is the one M503 lists, by counting steps: move the nozzle to the bed centre at Z8 with leveling on, read the Z step count from M114 and compare with (8 + base + mesh at the centre) x steps/mm, base = -M206 Z; within 10 steps passes. " +
                "Also flags a mesh that holds absolute heights (its mean is above 1 mm). Klipper: unsupported (klippy's mesh is made of its own probe readings and cannot hold absolute heights; probe_five_point reports the drift against it). Needs leveling on and a mesh, a homed printer, no print job. Operation behaviour as probe_point.",
            Schema.obj("wait_s" to W)) { a -> meshVerify(ctx, a) },
    )

    // ------------------------------------------------------------------ plumbing

    /** Runs [body] as an exclusive operation: the result when it ends within `wait_s`, else a running operation (its `result` is the tool's result). Preconditions are checked by the caller first, so a refusal never creates an operation. */
    private fun bounded(ctx: ToolContext, a: JSONObject, title: String, body: (OpToken) -> JSONObject): JSONObject {
        val ctl = ctx.ctl()
        val waitMs = FoundationTools.waitMs(a)
        val outcome = try {
            ctl.runBounded("probe", title, registerAtStart = true, waitMs = waitMs,
                discard = { r, t -> t != null || (r != null && !r.optBoolean("ok", true) && (r.optBoolean("refused") || r.has("supported"))) }) { token -> guarded { body(token) } }
        } catch (e: OperationBusyException) {
            return McpResults.failed(e.message ?: "an operation is running").put("refused", true).put("operation", e.operation)
        }
        return when (outcome) {
            is Bounded.Finished -> outcome.result ?: McpResults.failed(outcome.error?.message ?: "failed")
            is Bounded.Running -> McpResults.ok(JSONObject().put("running", true).put("operation", outcome.op.json()),
                listOf("still running after ${waitMs / 1000} s: it carries on. Poll get_operation job_id=${outcome.op.id}: its `result` is this tool's result when it ends. Other printer tools are refused until it ends; cancel_operation cannot stop a probe in progress."))
        }
    }

    private fun r6(v: Double) = Math.round(v * 1e6) / 1e6
    private fun nulD(v: Double?): Any = if (v == null || v.isNaN()) JSONObject.NULL else r6(v)

    private fun lines(r: JSONObject): List<String> = r.optJSONArray("reply")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()

    private class Env(val p: CapabilityProfile, val m: MachineBackend, val ox: Double, val oy: Double, val oz: Double?, val toLogical: Double, val limits: Map<String, Double>) {
        val klipper get() = p.isKlipper
        fun logical(native: Double) = native + toLogical
        fun nozzle(px: Double, py: Double) = (px - ox) to (py - oy)
    }

    /** The preconditions of every probing tool, then what they all need: the probe offsets, the native to logical shift and the soft limits. Throws a shaped refusal. */
    private fun probeEnv(ctx: ToolContext, needHomed: Boolean = true): Env {
        val p = gate(ctx)
        ctx.requireCap("Z_PROBE")?.let { throw Fail(it) }
        val m = machine(ctx)
        if (needHomed && !homedNow(ctx.ctl(), m)) throw fail("not homed: probing needs a known position, use home first", true)
        val s = m.settings()
        val po = s.optJSONObject("probe_offset")
        val ox = (po?.opt0("x") as? Number)?.toDouble(); val oy = (po?.opt0("y") as? Number)?.toDouble(); val oz = (po?.opt0("z") as? Number)?.toDouble()
        if (ox == null || oy == null) throw fail("the probe's x/y offsets are unknown (${if (p.isKlipper) "klippy did not report them" else "M503 did not list M851"}): refusing to move to a probe point", true)
        if (!p.isKlipper && (oz == null || oz == 0.0)) throw fail("refused: the probe Z offset (M851 Z) is ${if (oz == null) "unknown" else "0"}: G30 would not stop where the nozzle can be trusted. Set it first (set_setting probe_offset_z)", true)
        val toLogical = m.logicalZOffset() ?: throw fail("could not read the Z offset that turns native Z into logical Z (${if (p.isKlipper) "klippy's G-code offset" else "M206"})", true)
        return Env(p, m, ox, oy, oz, toLogical, m.softLimits())
    }

    private fun checkReach(env: Env, px: Double, py: Double, what: String = "probe point"): Pair<Double, Double> {
        if (px < 0 || py < 0) throw fail("$what ($px, $py) is off the bed: probe X and Y must be positive", true)
        val (nx, ny) = env.nozzle(px, py)
        val l = env.limits
        if (l.isEmpty()) throw fail("the soft limits are unknown: refusing to move to a probe point", true)
        val xo = l["x_min"]?.let { nx < it } == true || l["x_max"]?.let { nx > it } == true
        val yo = l["y_min"]?.let { ny < it } == true || l["y_max"]?.let { ny > it } == true
        if (xo || yo) throw fail("$what (${fmt(px)}, ${fmt(py)}) needs the nozzle at (${fmt(nx)}, ${fmt(ny)}), outside the soft limits X ${fmt(l["x_min"] ?: 0.0)}..${fmt(l["x_max"] ?: 0.0)}, Y ${fmt(l["y_min"] ?: 0.0)}..${fmt(l["y_max"] ?: 0.0)} (probe offsets ${fmt(env.ox)}, ${fmt(env.oy)}): refused", true)
        return nx to ny
    }

    private fun liftToSafe(ctx: ToolContext, warnings: MutableList<String>) {
        val cur = ctx.ctl().refreshPosition()
        if (!cur.optBoolean("known")) throw fail("the position is unknown (M114 returned none): try again or home", true)
        if (cur.getDouble("z") < LIFT_Z - 0.001) moveImpl(ctx, JSONObject().put("z", LIFT_Z).put("safe", true), warnings)
    }

    private class Reading(val probeX: Double, val probeY: Double, val nozzleX: Double, val nozzleY: Double, val native: Double, val logical: Double)

    private val marlinBed = Regex("""Bed X:\s*(-?\d+(?:\.\d+)?)\s+Y:\s*(-?\d+(?:\.\d+)?)\s+Z:\s*(-?\d+(?:\.\d+)?)""")
    private val klipperAt = Regex("""probe: at\s+(-?\d+(?:\.\d+)?),(-?\d+(?:\.\d+)?)\s+bed will contact at z=(-?\d+(?:\.\d+)?)""")
    private val klipperResult = Regex("""Result: at\s+-?\d+(?:\.\d+)?,-?\d+(?:\.\d+)?\s+estimate contact at z=(-?\d+(?:\.\d+)?)""")
    private val klipperStats = Regex("""probe accuracy results: maximum (-?[\d.]+), minimum (-?[\d.]+), range (-?[\d.]+), average (-?[\d.]+), median (-?[\d.]+), standard deviation (-?[\d.]+)""")

    /** Probes at probe XY ([px], [py]) [n] times. Marlin: n x `G30`. Klipper: one `PROBE`, or one `PROBE_ACCURACY` for n > 1 (klippy's own statistics in [stats]). */
    private fun probeAt(ctx: ToolContext, env: Env, px: Double, py: Double, n: Int, sent: JSONArray, warnings: MutableList<String>, stats: JSONObject? = null): List<Reading> {
        val (nx, ny) = checkReach(env, px, py)
        liftToSafe(ctx, warnings)
        val out = ArrayList<Reading>()
        if (env.klipper) {
            moveImpl(ctx, JSONObject().put("x", nx).put("y", ny).put("safe", true), warnings)
            val cmd = if (n == 1) "PROBE" else "PROBE_ACCURACY SAMPLES=$n"
            val r = try { run(ctx, cmd) } catch (e: Fail) { throw probeFailure(e, px, py) }
            sent.put(cmd)
            val ls = lines(r)
            val at = ls.mapNotNull { klipperAt.find(it) }
            if (n == 1) {
                val z = klipperResult.find(ls.joinToString("\n"))?.groupValues?.get(1)?.toDouble() ?: at.lastOrNull()?.groupValues?.get(3)?.toDouble()
                    ?: throw fail("PROBE answered without a result (reply: ${ls.take(4)})")
                out.add(Reading(px, py, nx, ny, z, env.logical(z)))
            } else {
                if (at.size != n) throw fail("PROBE_ACCURACY gave ${at.size} readings, expected $n (reply: ${ls.take(4)})")
                for (m in at) out.add(Reading(px, py, nx, ny, m.groupValues[3].toDouble(), env.logical(m.groupValues[3].toDouble())))
                ls.firstNotNullOfOrNull { klipperStats.find(it) }?.let { m -> stats?.apply { put("maximum", m.groupValues[1].toDouble()); put("minimum", m.groupValues[2].toDouble()); put("range", m.groupValues[3].toDouble())
                    put("average", m.groupValues[4].toDouble()); put("median", m.groupValues[5].toDouble()); put("standard_deviation", m.groupValues[6].toDouble()) } }
            }
        } else {
            for (i in 1..n) {
                val cmd = "G30 X${fmt(px)} Y${fmt(py)}"
                val r = try { run(ctx, cmd) } catch (e: Fail) { throw probeFailure(e, px, py) }
                sent.put(cmd)
                val m = lines(r).firstNotNullOfOrNull { marlinBed.find(it) } ?: throw fail("G30 answered without a `Bed X: Y: Z:` line (reply: ${lines(r).take(4)})")
                val z = m.groupValues[3].toDouble()
                out.add(Reading(m.groupValues[1].toDouble(), m.groupValues[2].toDouble(), nx, ny, z, env.logical(z)))
            }
        }
        liftToSafe(ctx, warnings)
        return out
    }

    private fun probeFailure(e: Fail, px: Double, py: Double): Fail {
        val msg = e.result.optString("error")
        if (msg.contains("Probing Failed", true) || msg.contains("triggered prior", true) || msg.contains("No trigger", true) || msg.contains("failed to trigger", true))
            return Fail(e.result.put("error", "the probe did not give a reading at (${fmt(px)}, ${fmt(py)}): $msg. Check the pin (probe_status), the start height and the wiring; the printer was left where it stopped"))
        return e
    }

    private fun stats(r: List<Reading>): JSONObject {
        val v = r.map { it.native }
        val mean = v.average()
        val sd = if (v.size > 1) sqrt(v.sumOf { (it - mean) * (it - mean) } / (v.size - 1)) else 0.0
        return JSONObject().put("count", v.size).put("mean_native", r6(mean)).put("mean_logical", r6(r.map { it.logical }.average())).put("min_native", r6(v.min())).put("max_native", r6(v.max()))
            .put("spread", r6(v.max() - v.min())).put("std_dev", r6(sd))
    }

    private fun readingJson(r: Reading, i: Int) = JSONObject().put("n", i).put("z_native", r6(r.native)).put("z_logical", r6(r.logical))

    private fun conventionNote(env: Env) = if (env.klipper) "logical Z = native Z - the G-code offset (SET_GCODE_OFFSET Z); klippy prints the bed height at the point (the nozzle height at the trigger minus the probe z_offset), about 0 on a calibrated printer"
        else "logical Z = native Z + M206 Z; G30 prints native Z"

    // ------------------------------------------------------------------ probe_point

    private fun probePoint(ctx: ToolContext, a: JSONObject): JSONObject = guarded {
        val px = num(a, "x") ?: throw fail("give `x` (probe X)"); val py = num(a, "y") ?: throw fail("give `y` (probe Y)")
        val rep = num(a, "repeat")?.let { if (it % 1.0 != 0.0 || it < 1 || it > 10) throw fail("`repeat` is a whole number from 1 to 10") else it.toInt() } ?: 1
        val env = probeEnv(ctx)
        checkReach(env, px, py)
        bounded(ctx, a, "probe_point ${fmt(px)},${fmt(py)} x$rep") { token ->
            token.progress = JSONObject().put("phase", "probing").put("x", px).put("y", py).put("repeat", rep)
            val warnings = ArrayList<String>(); val sent = JSONArray(); val fw = JSONObject()
            val readings = probeAt(ctx, env, px, py, rep, sent, warnings, fw)
            val d = JSONObject().put("probe_xy", JSONObject().put("x", px).put("y", py)).put("nozzle_xy", JSONObject().put("x", r6(readings[0].nozzleX)).put("y", r6(readings[0].nozzleY)))
                .put("probe_offset", JSONObject().put("x", env.ox).put("y", env.oy).put("z", nulD(env.oz)))
                .put("repeat", rep).put("readings", JSONArray(readings.mapIndexed { i, r -> readingJson(r, i + 1) })).put("summary", stats(readings))
                .put("native_to_logical", r6(env.toLogical)).put("convention", conventionNote(env)).put("commands", sent)
            if (fw.length() > 0) d.put("firmware_stats", fw)
            McpResults.ok(withState(ctx, d), warnings)
        }
    }

    // ------------------------------------------------------------------ probe_five_point

    private fun probeFivePoint(ctx: ToolContext, a: JSONObject): JSONObject = guarded {
        val lo = num(a, "min") ?: 30.0; val hi = num(a, "max") ?: 190.0
        if (lo >= hi) throw fail("`min` must be below `max`")
        val refArg = a.opt("reference")?.takeIf { !a.isNull("reference") }
        var refMode = "center"; var refNumber: Double? = null
        when (refArg) {
            null -> {}
            is Number -> { refMode = "number"; refNumber = refArg.toDouble() }
            else -> { val t = refArg.toString().trim().lowercase(); if (t == "center" || t == "centre" || t == "base") refMode = if (t == "base") "base" else "center" else { refNumber = t.toDoubleOrNull() ?: throw fail("`reference` is center, base or a number"); refMode = "number" } }
        }
        val mlo = num(a, "mesh_min") ?: 30.0; val mhi = num(a, "mesh_max") ?: 190.0
        val env = probeEnv(ctx)
        val c = (lo + hi) / 2
        val pts = listOf("center" to (c to c), "front_left" to (lo to lo), "front_right" to (hi to lo), "back_right" to (hi to hi), "back_left" to (lo to hi))
        for ((name, xy) in pts) checkReach(env, xy.first, xy.second, name)
        bounded(ctx, a, "probe_five_point") { token ->
            val warnings = ArrayList<String>(); val sent = JSONArray()
            val got = ArrayList<Pair<String, Reading>>()
            for ((i, e) in pts.withIndex()) {
                token.progress = JSONObject().put("phase", "probing").put("point", e.first).put("done", i).put("total", pts.size)
                got.add(e.first to probeAt(ctx, env, e.second.first, e.second.second, 1, sent, warnings)[0])
            }
            val mesh = try { env.m.mesh(pts.map { it.second.first to it.second.second }, if (env.klipper) null else doubleArrayOf(mlo, mhi, mlo, mhi)) } catch (ex: Exception) { warnings.add("could not read the mesh: ${ex.message}"); null }
            val at = mesh?.optJSONArray("at")
            val meshZ: List<Double?> = pts.indices.map { i -> (at?.optJSONObject(i)?.opt("z") as? Number)?.toDouble() }
            val haveMesh = mesh?.optBoolean("loaded") == true && meshZ.all { it != null }
            val centerNative = got[0].second.native
            val refNative: Double = when (refMode) {
                "number" -> refNumber!!
                "base" -> if (env.klipper) 0.0 else -(env.toLogical)
                else -> centerNative
            }
            val meshRef: Double = if (refMode == "center") (meshZ[0] ?: 0.0) else 0.0
            var maxDrift = 0.0
            val table = JSONArray()
            for ((i, e) in got.withIndex()) {
                val rd = e.second
                val rel = rd.native - refNative
                val o = JSONObject().put("name", e.first).put("probe_xy", JSONObject().put("x", rd.probeX).put("y", rd.probeY)).put("nozzle_xy", JSONObject().put("x", r6(rd.nozzleX)).put("y", r6(rd.nozzleY)))
                    .put("z_native", r6(rd.native)).put("z_logical", r6(rd.logical)).put("relative", r6(rel))
                if (haveMesh) {
                    val mrel = meshZ[i]!! - meshRef
                    val drift = rel - mrel
                    maxDrift = max(maxDrift, abs(drift))
                    o.put("mesh", r6(meshZ[i]!!)).put("mesh_relative", r6(mrel)).put("drift", r6(drift))
                } else o.put("mesh", JSONObject.NULL).put("mesh_relative", JSONObject.NULL).put("drift", JSONObject.NULL)
                table.put(o)
            }
            val nat = got.map { it.second.native }
            val spread = nat.max() - nat.min()
            val corners = got.drop(1).map { it.second.native }
            val d = JSONObject().put("points", table).put("spread", r6(spread)).put("corner_spread", r6(corners.max() - corners.min()))
                .put("level", spread < 0.3).put("reference", JSONObject().put("mode", refMode).put("native_z", r6(refNative)))
                .put("mesh_loaded", haveMesh).put("max_abs_drift", if (haveMesh) r6(maxDrift) else JSONObject.NULL).put("rebuild_threshold", DRIFT_REBUILD_MM)
                .put("rebuild", if (haveMesh) maxDrift > DRIFT_REBUILD_MM else JSONObject.NULL)
                .put("verdict", when {
                    !haveMesh -> "no mesh loaded to compare with: spread ${fmt(r6(spread))} mm over the five points (under 0.3 is level)"
                    maxDrift > DRIFT_REBUILD_MM -> "rebuild: the bed is ${fmt(r6(maxDrift))} mm away from the stored mesh at its worst point (threshold ${fmt(DRIFT_REBUILD_MM)}); ${if (env.klipper) "send_gcode BED_MESH_CALIBRATE" else "send_gcode G29"} to rebuild it"
                    else -> "ok: the stored mesh matches the bed within ${fmt(r6(maxDrift))} mm (threshold ${fmt(DRIFT_REBUILD_MM)})"
                })
                .put("mesh_bounds", mesh?.opt("bounds") ?: JSONObject.NULL).put("mesh_bounds_source", mesh?.opt("bounds_source") ?: JSONObject.NULL)
                .put("native_to_logical", r6(env.toLogical)).put("convention", conventionNote(env)).put("commands", sent)
            if (refMode == "number") warnings.add("reference ${fmt(refNative)} is taken as the native Z that mesh value 0 corresponds to")
            if (haveMesh && !env.klipper) warnings.add("Marlin does not report where its mesh points are: the grid is assumed to span probe ${fmt(mlo)}..${fmt(mhi)} mm")
            McpResults.ok(withState(ctx, d), warnings)
        }
    }

    // ------------------------------------------------------------------ probe_trigger_scan

    private fun probeTriggerScan(ctx: ToolContext, a: JSONObject): JSONObject = guarded {
        val px = num(a, "x") ?: throw fail("give `x`"); val py = num(a, "y") ?: throw fail("give `y`")
        val from = num(a, "from_z") ?: 5.0; val to = num(a, "to_z") ?: 0.5
        val steps = a.optJSONArray("steps")?.let { arr -> (0 until arr.length()).map { arr.optDouble(it) } } ?: listOf(0.5, 0.2, 0.05)
        if (steps.isEmpty() || steps.any { it.isNaN() || it < 0.01 || it > 2.0 }) throw fail("`steps` are 0.01 to 2 mm, coarse to fine")
        if (steps.zipWithNext().any { it.second > it.first }) throw fail("`steps` go from coarse to fine")
        if (to < MIN_Z) throw fail("`to_z` ${fmt(to)} is below ${fmt(MIN_Z)}: refused", true)
        if (from <= to) throw fail("`from_z` must be above `to_z`")
        val p = ctx.ctl().profile
        if (p?.isKlipper == true) throw unsupported("klippy's PROBE prints the trigger Z directly; there is no deploy-and-step scan", "command:M401",
            "probe_point at the same XY (PROBE reports the trigger height to 6 decimals, native and logical); probe_calibrate sets the z_offset with klippy's own paper test")
        val env = probeEnv(ctx)
        ctx.requireCommand("M401")?.let { throw Fail(it) }
        val (nx, ny) = checkReach(env, px, py)
        bounded(ctx, a, "probe_trigger_scan ${fmt(px)},${fmt(py)}") { token ->
            val warnings = ArrayList<String>(); val sent = JSONArray()
            val ctl = ctx.ctl()
            val wasOn = env.m.statusJson().optJSONObject("leveling")?.opt0("on") as? Boolean
            var levelingOff = false
            var result: JSONObject? = null
            var failure: Fail? = null
            try {
                if (wasOn == true) { run(ctx, "M420 S0"); sent.put("M420 S0"); levelingOff = true }
                liftToSafe(ctx, warnings)
                moveImpl(ctx, JSONObject().put("x", nx).put("y", ny).put("z", from).put("safe", true), warnings)
                run(ctx, "M401"); sent.put("M401"); run(ctx, "M400")
                val first = env.m.endstops().opt("z_probe")
                if (first == "TRIGGERED") throw fail("the probe reads TRIGGERED right after M401: the pin is not out or is stuck (probe_status, then M402 / a reset); nothing was lowered", true)
                var z = from
                var triggered: Double? = null; var above = from
                var moves = 0
                for ((si, s) in steps.withIndex()) {
                    triggered = null
                    while (true) {
                        val next = z - s
                        if (next < to - 1e-9) break
                        if (++moves > 200) throw fail("the scan needed more than 200 steps: narrow from_z / to_z")
                        token.progress = JSONObject().put("phase", "scanning").put("step_mm", s).put("z", r6(next))
                        run(ctx, "G1 Z${fmt(next)} F300"); sent.put("G1 Z${fmt(next)}"); run(ctx, "M400")
                        if (env.m.endstops().opt("z_probe") == "TRIGGERED") { triggered = next; break }
                        z = next; above = next
                    }
                    if (triggered == null) throw fail("no trigger down to Z${fmt(to)} (logical) with the ${fmt(s)} mm step: the probe pin did not touch the bed. Lower to_z (never below 0.1) or check the probe", false)
                    if (si < steps.size - 1) { run(ctx, "G1 Z${fmt(above)} F300"); sent.put("G1 Z${fmt(above)}"); run(ctx, "M400"); z = above }
                }
                val trig = triggered!!
                result = JSONObject().put("trigger_z_logical", r6(trig)).put("trigger_z_native", r6(trig - env.toLogical)).put("resolution_mm", steps.last())
                    .put("bracket", JSONObject().put("open_at", r6(trig + steps.last())).put("triggered_at", r6(trig)))
                    .put("implied_probe_z_offset", JSONObject().put("marlin_m851_z", r6(-trig)).put("klipper_z_offset", r6(trig)))
                    .put("current_m851_z", nulD(env.oz)).put("matches_current_m851", env.oz != null && abs(-trig - env.oz) <= steps.last() + 1e-9)
            } catch (e: Fail) { failure = e }
            finally {
                // stow, lift, restore leveling: always, so a failed scan never leaves the pin out or the leveling off
                try { liftToSafe(ctx, warnings) } catch (_: Exception) {}
                try { FoundationTools.sendOne(ctx, "M402"); sent.put("M402") } catch (_: Exception) {}
                if (levelingOff) try { FoundationTools.sendOne(ctx, "M420 S1"); sent.put("M420 S1") } catch (_: Exception) { warnings.add("could not switch leveling back on: send M420 S1") }
            }
            failure?.let { throw Fail(it.result.put("commands_sent", sent).put("note", "the probe was stowed and leveling restored")) }
            if (levelingOff) warnings.add("leveling was switched off for the scan and is on again")
            McpResults.ok(withState(ctx, result!!.put("probe_xy", JSONObject().put("x", px).put("y", py)).put("nozzle_xy", JSONObject().put("x", r6(nx)).put("y", r6(ny))).put("commands", sent)), warnings)
        }
    }

    // ------------------------------------------------------------------ deploy, stow, status

    private fun isBltouch(p: CapabilityProfile) = p.klipper?.optJSONObject("probe")?.optString("type") == "bltouch"

    private fun probeDeploy(ctx: ToolContext, deploy: Boolean): JSONObject {
        val p = gate(ctx)
        ctx.requireCap("Z_PROBE")?.let { throw Fail(it) }
        val m = machine(ctx)
        val cmd: String
        if (p.isKlipper) {
            if (!isBltouch(p)) throw unsupported("klippy has no deploy or stow for a probe that is not a BLTouch (a fixed probe has no pin)", "command:BLTOUCH_DEBUG", "probe_point probes by itself; nothing to deploy")
            cmd = "BLTOUCH_DEBUG COMMAND=${if (deploy) "pin_down" else "pin_up"}"
        } else cmd = if (deploy) "M401" else "M402"
        ctx.requireCommand(cmd.substringBefore(' '))?.let { throw Fail(it) }
        run(ctx, cmd)
        val warnings = ArrayList<String>()
        val st = try { if (!p.isKlipper || !ctx.ctl().jobActive) m.endstops().opt("z_probe") else null } catch (e: Exception) { warnings.add("could not read the probe state afterwards: ${e.message}"); null }
        if (!deploy && st == "TRIGGERED" && p.isKlipper) warnings.add("the probe still reads TRIGGERED after pin_up: the pin may be pushed in or in alarm: send_gcode BLTOUCH_DEBUG COMMAND=reset")
        if (deploy) warnings.add("the pin is out: probe_stow before anything moves the nozzle down onto the bed" + if (p.isKlipper) " (klippy deploys and stows it by itself for PROBE and BED_MESH_CALIBRATE)" else "")
        return McpResults.ok(JSONObject().put("applied", cmd).put("deployed", deploy).put("probe_state", st ?: JSONObject.NULL).put("meaning", stateMeaning(p, st)), warnings)
    }

    private fun stateMeaning(p: CapabilityProfile, st: Any?): Any = when {
        st == null -> JSONObject.NULL
        p.isKlipper -> if (st == "TRIGGERED") "the pin is pushed in (or the probe is in alarm): BLTOUCH_DEBUG COMMAND=reset" else "not triggered (klippy's BLTouch reads open both stowed and deployed)"
        else -> if (st == "TRIGGERED") "stowed, or pushed in (this printer's BLTouch)" else "deployed and free"
    }

    private fun probeStatus(ctx: ToolContext): JSONObject {
        val p = gate(ctx, writes = false)
        val ctl = ctx.ctl()
        if (p.isKlipper && ctl.jobActive) throw fail("refused: a print job is ${ctl.currentJobState}; the in-process endstop query would wait for klippy's G-code queue (get_status machine.probe has the cached state)", true)
        val j = machine(ctx).endstops()
        val st = j.opt0("z_probe")
        return McpResults.ok(JSONObject().put("present", p.probePresent).put("type", if (p.isKlipper) p.klipper?.optJSONObject("probe")?.opt0("type") ?: JSONObject.NULL else "bltouch/probe (Cap:Z_PROBE)")
            .put("state", st ?: JSONObject.NULL).put("meaning", stateMeaning(p, st)).put("source", j.opt("source") ?: JSONObject.NULL))
    }

    // ------------------------------------------------------------------ paper_step

    private fun paperStep(ctx: ToolContext, a: JSONObject): JSONObject {
        val z = num(a, "z") ?: throw fail("give `z`")
        val x = num(a, "x"); val y = num(a, "y")
        val low = flag(a, "allow_low_z", false)
        if (z < MIN_Z && !low) throw fail("target Z ${fmt(z)} is below ${fmt(MIN_Z)}: refused (allow_low_z for a deliberate step, or shift the offset with set_home_offset)", true)
        if (z < HARD_FLOOR_Z) throw fail("target Z ${fmt(z)} is below ${fmt(HARD_FLOOR_Z)}: refused even with allow_low_z", true)
        if ((x == null) != (y == null)) throw fail("give both `x` and `y`, or neither")
        val warnings = ArrayList<String>()
        val b = JSONObject().put("z", z).put("safe", true).put("allow_low_z", low)
        if (x != null && y != null) { b.put("x", x).put("y", y) }
        val d = moveImpl(ctx, b, warnings)
        warnings.add("paper test: when the paper drags, shift the offset by the missing height with set_home_offset (delta), not by pushing the nozzle further down")
        return McpResults.ok(withState(ctx, d.put("target_z", z)), warnings)
    }

    // ------------------------------------------------------------------ probe_calibrate (Klipper)

    @Volatile private var calTrigger: Double? = null
    @Volatile private var calOffset: Double? = null

    private val zPositionRe = Regex("""-->\s*(-?\d+(?:\.\d+)?)\s*<--""")
    private val zOffsetRe = Regex("""z_offset:\s*(-?\d+(?:\.\d+)?)""")

    private fun probeCalibrate(ctx: ToolContext, a: JSONObject): JSONObject = guarded {
        val action = a.optString("action").trim().lowercase()
        if (action !in setOf("start", "step", "accept", "abort", "status")) throw fail("`action` is start, step, accept, abort or status")
        val p = if (action == "status") gate(ctx, writes = false) else gate(ctx)
        if (!p.isKlipper) throw unsupported("PROBE_CALIBRATE is klippy's paper test; Marlin has no manual probe mode", "command:PROBE_CALIBRATE",
            "paper_step to descend, set_home_offset (M206 Z) to shift Z0 for the session, set_setting probe_offset_z (M851 Z) for the probe, then save_settings (M500)")
        val m = machine(ctx)
        fun manual(): JSONObject = m.manualProbe() ?: JSONObject().put("is_active", false)
        when (action) {
            "status" -> McpResults.ok(JSONObject().put("manual_probe", manual()).put("trigger_z", nulD(calTrigger)).put("z_offset_before", nulD(calOffset)).put("save_config_pending", m.pendingConfig().isNotEmpty()))
            "start" -> {
                ctx.requireCap("Z_PROBE")?.let { throw Fail(it) }
                if (manual().optBoolean("is_active")) throw fail("a manual probe is already running: probe_calibrate step / accept / abort", true)
                val x = num(a, "x"); val y = num(a, "y")
                if ((x == null) != (y == null)) throw fail("give both `x` and `y`, or neither")
                if (!homedNow(ctx.ctl(), m)) throw fail("not homed: PROBE_CALIBRATE needs a homed printer, use home first", true)
                val env = probeEnv(ctx)
                if (x != null && y != null) checkReach(env, x + env.ox, y + env.oy, "the nozzle point")
                val zOff = env.oz
                bounded(ctx, a, "probe_calibrate start") { token ->
                    token.progress = JSONObject().put("phase", "probing")
                    val warnings = ArrayList<String>(); val sent = JSONArray()
                    liftToSafe(ctx, warnings)
                    if (x != null && y != null) moveImpl(ctx, JSONObject().put("x", x).put("y", y).put("safe", true), warnings)
                    val r = try { run(ctx, "PROBE_CALIBRATE") } catch (e: Fail) { throw probeFailure(e, x ?: 0.0, y ?: 0.0) }
                    sent.put("PROBE_CALIBRATE")
                    val ls = lines(r)
                    calTrigger = ls.firstNotNullOfOrNull { klipperAt.find(it) }?.groupValues?.get(3)?.toDouble()?.let { b -> zOff?.let { b + it } }   // klippy prints the bed height; the nozzle height at the trigger is that plus the z_offset
                    calOffset = zOff
                    val zPos = ls.firstNotNullOfOrNull { zPositionRe.find(it) }?.groupValues?.get(1)?.toDouble() ?: (manual().opt0("z_position") as? Number)?.toDouble()
                    if (calTrigger == null) calTrigger = zPos
                    val floor = floorFor(false)
                    McpResults.ok(withState(ctx, JSONObject().put("manual_probe", JSONObject().put("is_active", true).put("z_position", nulD(zPos))).put("trigger_z", nulD(calTrigger)).put("z_offset_before", nulD(calOffset))
                        .put("floor_z_native", nulD(floor)).put("commands", sent)
                        .put("next", "probe_calibrate step with a negative delta (0.1 to 0.5 mm at a time, a sheet of paper under the nozzle) until the paper just drags, then accept, then save_settings (confirm: true) to write printer.cfg")), warnings)
                }
            }
            "step" -> {
                val delta = num(a, "delta") ?: throw fail("give `delta` (mm, negative lowers)")
                if (abs(delta) > 2.0) throw fail("`delta` is at most 2 mm per step", true)
                val mp = manual()
                if (!mp.optBoolean("is_active")) throw fail("no manual probe is running: probe_calibrate start first", true)
                val cur = (mp.opt0("z_position") as? Number)?.toDouble()
                val floor = floorFor(flag(a, "allow_low_z", false))
                if (cur != null && floor != null && cur + delta < floor - 1e-9)
                    throw fail("refused: Z would go to ${fmt(cur + delta)}, below the floor ${fmt(floor)} (the bed as the current z_offset puts it, plus ${if (flag(a, "allow_low_z", false)) "-1" else "0.1"} mm): the nozzle would press into the bed. ${if (flag(a, "allow_low_z", false)) "" else "allow_low_z lowers the floor by 1 mm"}", true)
                if (cur == null || floor == null) throw fail("the manual probe's height or the floor is unknown (probe_calibrate status): abort and start again", true)
                val r = run(ctx, "TESTZ Z=${fmt(delta)}")
                val z = lines(r).firstNotNullOfOrNull { zPositionRe.find(it) }?.groupValues?.get(1)?.toDouble() ?: cur + delta
                McpResults.ok(JSONObject().put("applied", "TESTZ Z=${fmt(delta)}").put("z_position", r6(z)).put("floor_z_native", r6(floor)).put("trigger_z", nulD(calTrigger))
                    .put("would_set_z_offset", nulD(calTrigger?.let { it - z })).put("z_offset_before", nulD(calOffset)))
            }
            "accept" -> {
                val mp = manual()
                if (!mp.optBoolean("is_active")) throw fail("no manual probe is running: probe_calibrate start first", true)
                val r = run(ctx, "ACCEPT")
                val new = lines(r).firstNotNullOfOrNull { zOffsetRe.find(it) }?.groupValues?.get(1)?.toDouble()
                val warnings = listOf("klippy queued the new z_offset: it is NOT in printer.cfg yet. save_settings (confirm: true) writes it and RESTARTS klippy (heaters off, the printer un-homed). Until then PROBE still uses the old value")
                McpResults.ok(JSONObject().put("applied", "ACCEPT").put("new_z_offset", nulD(new)).put("z_offset_before", nulD(calOffset)).put("change", nulD(if (new != null && calOffset != null) new - calOffset!! else null))
                    .put("save_config_pending", true).put("sign_note", "klippy's z_offset is positive where Marlin's M851 Z was negative"), warnings)
            }
            else -> {
                if (!manual().optBoolean("is_active")) return@guarded McpResults.ok(JSONObject().put("aborted", false).put("note", "no manual probe was running"))
                run(ctx, "ABORT")
                McpResults.ok(JSONObject().put("applied", "ABORT").put("aborted", true).put("note", "nothing was queued; the nozzle stays where it is, lift it with park or move"))
            }
        }
    }

    /** The lowest native Z a manual probe may go to: where the bed is by the current z_offset (trigger - z_offset), plus 0.1 mm (or minus 1 mm with allow_low_z). Null when unknown. */
    private fun floorFor(low: Boolean): Double? {
        val t = calTrigger ?: return null; val o = calOffset ?: return null
        return t - o + (if (low) HARD_FLOOR_Z else MIN_Z)
    }

    // ------------------------------------------------------------------ set_home_offset

    private fun setHomeOffset(ctx: ToolContext, a: JSONObject): JSONObject {
        val z = num(a, "z"); val delta = num(a, "delta")
        if ((z == null) == (delta == null)) throw fail("give exactly one of `z` and `delta`")
        if (delta != null && abs(delta) > 1.0) throw fail("`delta` is at most 1 mm per call", true)
        val save = flag(a, "save", false); val reissue = flag(a, "reissue_z", true)
        val p = gate(ctx)
        val m = machine(ctx)
        val k = p.isKlipper
        if (save && !k) ctx.requireCap("EEPROM")?.let { throw Fail(it) }
        val warnings = ArrayList<String>()
        val before = (m.settings().optJSONObject("home_offset")?.opt0("z") as? Number)?.toDouble() ?: throw fail("could not read the current home offset")
        val target = z ?: (before + delta!!)
        if (target < -10 || target > 10) throw fail("the offset ${fmt(target)} is outside -10..10", true)
        val homed = homedNow(ctx.ctl(), m)
        val posBefore = if (homed) ctx.ctl().refreshPosition().takeIf { it.optBoolean("known") } else null
        val zBefore = posBefore?.getDouble("z")
        val applied = JSONArray()
        val cmd = if (k) "SET_GCODE_OFFSET Z=${fmt(target)}" else "M206 Z${fmt(target)}"
        run(ctx, cmd); applied.put(cmd)
        var reissued = false
        if (reissue) {
            if (zBefore == null) warnings.add("the printer is not homed (or its position is unknown): the nozzle does not move until the next Z move")
            else if (zBefore < MIN_Z) warnings.add("the nozzle is at logical Z${fmt(zBefore)}, below ${fmt(MIN_Z)}: Z was not re-issued; use paper_step to move it")
            else { run(ctx, "G1 Z${fmt(zBefore)} F600"); applied.put("G1 Z${fmt(zBefore)}"); run(ctx, "M400"); reissued = true }
        }
        var saved = false
        if (save) { if (k) warnings.add("not storable on Klipper: SET_GCODE_OFFSET lasts this klippy session; the permanent value is the probe z_offset (probe_calibrate, then save_settings)") else { run(ctx, "M500"); applied.put("M500"); saved = true } }
        val after = (m.settings().optJSONObject("home_offset")?.opt0("z") as? Number)?.toDouble()
        if (after != null && abs(after - target) > 0.0006) warnings.add("read back ${fmt(after)}, not the requested ${fmt(target)}")
        val away = if (after != null) (if (k) after - before else before - after) else null
        try { ctx.ctl().refreshPosition() } catch (_: Exception) {}
        val d = JSONObject().put("previous", r6(before)).put("current", nulD(after)).put("shift_away_from_bed_mm", nulD(away)).put("applied", applied).put("z_reissued", reissued)
            .put("persistent", saved).put("convention", if (k) "SET_GCODE_OFFSET Z: positive = nozzle further from the bed (this session only)" else "M206 Z: negative = nozzle further from the bed (logical Z = native Z + M206)")
        return McpResults.ok(withState(ctx, d), warnings)
    }

    // ------------------------------------------------------------------ leveling and the mesh

    private fun leveling(ctx: ToolContext, a: JSONObject): JSONObject {
        if (!a.has("enable") || a.isNull("enable")) throw fail("`enable` (true or false) is required")
        val enable = a.optBoolean("enable")
        val p = gate(ctx)
        val m = machine(ctx)
        val warnings = ArrayList<String>(); val applied = JSONArray()
        if (p.isKlipper) {
            ctx.requireCap("AUTOLEVEL")?.let { throw Fail(it) }
            val mesh = m.mesh(emptyList())
            if (enable) {
                val profiles = mesh.optJSONArray("profiles")?.let { arr -> (0 until arr.length()).map { arr.getString(it) } } ?: emptyList()
                val want = a.optString("profile").trim().ifEmpty { null } ?: mesh.opt0("profile")?.toString() ?: if ("default" in profiles) "default" else profiles.singleOrNull()
                    ?: throw fail(if (profiles.isEmpty()) "there is no stored mesh profile to load: build one with send_gcode BED_MESH_CALIBRATE (then BED_MESH_PROFILE SAVE=<name> and save_settings to keep it)" else "several profiles exist (${profiles.joinToString()}): name one with `profile`", true)
                if (want !in profiles) throw fail("no profile \"$want\" (known: ${profiles.joinToString().ifEmpty { "none" }})", true)
                val cmd = "BED_MESH_PROFILE LOAD=$want"
                run(ctx, cmd); applied.put(cmd)
            } else {
                if (mesh.opt0("profile") == null) warnings.add("no mesh was loaded: nothing to clear")
                else if (mesh.opt("saved") == false) warnings.add("the active profile ${mesh.opt("profile")} was built this session and is not in printer.cfg: it stays in klippy's memory (leveling enable true loads it again) but is lost at a klippy restart unless save_settings writes it")
                run(ctx, "BED_MESH_CLEAR"); applied.put("BED_MESH_CLEAR")
            }
            m.refreshQuick()
            val on = m.statusJson().optJSONObject("leveling")?.opt0("on") as? Boolean
            if (on != enable) warnings.add("klippy reports the mesh ${if (on == true) "loaded" else "not loaded"} after the command")
            return McpResults.ok(withState(ctx, JSONObject().put("enabled", on ?: JSONObject.NULL).put("requested", enable).put("applied", applied)
                .put("profile", m.statusJson().optJSONObject("leveling")?.opt0("profile") ?: JSONObject.NULL)
                .put("note", "klippy keeps the mesh through G28; BED_MESH_CALIBRATE clears the active mesh before it probes")), warnings)
        }
        ctx.requireCommand("M420")?.let { throw Fail(it) }
        val cmd = "M420 S${if (enable) 1 else 0}"
        run(ctx, cmd); applied.put(cmd)
        val on = (m.settings().optJSONObject("leveling")?.opt0("on") as? Boolean)
        if (on != null && on != enable) warnings.add("M503 reports leveling ${if (on) "ON" else "OFF"} after the command")
        if (!enable) warnings.add("Marlin turns leveling back ON after every G28")
        return McpResults.ok(withState(ctx, JSONObject().put("enabled", on ?: JSONObject.NULL).put("requested", enable).put("applied", applied)
            .put("note", "this firmware turns leveling ON after every G28")), warnings)
    }

    private fun meshGet(ctx: ToolContext): JSONObject {
        val p = gate(ctx, writes = false)
        val m = machine(ctx)
        val j = m.mesh(emptyList())
        val warnings = ArrayList<String>()
        val zmin = (j.opt0("z_min") as? Number)?.toDouble(); val zmax = (j.opt0("z_max") as? Number)?.toDouble()
        j.put("spread", if (zmin != null && zmax != null) r6(zmax - zmin) else JSONObject.NULL)
        if (p.isKlipper) {
            val pending = m.pendingConfig()
            j.put("save_config_pending", pending.isNotEmpty()).put("pending", JSONArray(pending))
            if (j.opt("saved") == false) warnings.add("the active mesh (profile ${j.opt("profile")}) is only in klippy's memory: SAVE_CONFIG (save_settings, confirm: true) writes it to printer.cfg and RESTARTS klippy (heaters off, un-homed); a restart without it loses the mesh")
        } else if (j.optBoolean("loaded")) warnings.add("Marlin does not report where its mesh points are: bounds are assumed (${j.opt("bounds_source")})")
        if (!j.optBoolean("loaded")) warnings.add(if (p.isKlipper) "no mesh profile is loaded (send_gcode BED_MESH_CALIBRATE builds one; leveling enable true loads a stored one)" else "M503 lists no mesh")
        return McpResults.ok(j, warnings)
    }

    private fun meshClear(ctx: ToolContext, a: JSONObject): JSONObject {
        val confirm = flag(a, "confirm", false)
        val p = gate(ctx)
        val m = machine(ctx)
        val applied = JSONArray(); val warnings = ArrayList<String>()
        if (p.isKlipper) {
            ctx.requireCap("AUTOLEVEL")?.let { throw Fail(it) }
            val before = m.mesh(emptyList())
            if (before.opt0("profile") == null) return McpResults.ok(JSONObject().put("cleared", false).put("note", "no mesh was loaded: nothing sent"))
            run(ctx, "BED_MESH_CLEAR"); applied.put("BED_MESH_CLEAR")
            warnings.add("the mesh is unloaded; the profile ${before.opt("profile")} stays stored (leveling enable true loads it again)${if (before.opt("saved") == false) ", but it is only in klippy's memory until save_settings" else ""}")
            m.refreshQuick()
            return McpResults.ok(withState(ctx, JSONObject().put("cleared", true).put("applied", applied).put("profile_unloaded", before.opt("profile"))), warnings)
        }
        ctx.requireCommand("M421")?.let { throw Fail(it) }
        if (!confirm) throw fail("this sets every mesh point to 0 in RAM (the mesh the firmware applies): repeat with confirm: true. M501 reloads the stored one, unless it was saved over", true)
        val before = m.mesh(emptyList())
        val grid = before.optJSONArray("grid") ?: throw fail("M503 lists no mesh: nothing to clear")
        val cols = grid.getInt(0); val rows = grid.getInt(1)
        for (j in 0 until rows) for (i in 0 until cols) { val c = "M421 I$i J$j Z0"; run(ctx, c); applied.put(c) }
        warnings.add("the mesh in RAM is all zeros now; M501 (send_gcode) loads the stored one back, save_settings (M500) would store the zeros")
        val after = m.mesh(emptyList())
        return McpResults.ok(withState(ctx, JSONObject().put("cleared", true).put("points", cols * rows).put("z_min", after.opt("z_min") ?: JSONObject.NULL).put("z_max", after.opt("z_max") ?: JSONObject.NULL).put("applied", JSONArray().put("M421 I0 J0 Z0 ... M421 I${cols - 1} J${rows - 1} Z0 ($cols x $rows points)"))), warnings)
    }

    private fun meshSetPoint(ctx: ToolContext, a: JSONObject): JSONObject {
        val i = num(a, "i")?.toInt() ?: throw fail("give `i`"); val j = num(a, "j")?.toInt() ?: throw fail("give `j`"); val z = num(a, "z") ?: throw fail("give `z`")
        val rel = flag(a, "relative", false)
        val p = gate(ctx)
        if (p.isKlipper) throw unsupported("klippy has no per-point mesh edit", "command:M421", "send_gcode BED_MESH_CALIBRATE rebuilds the mesh; BED_MESH_OFFSET shifts the whole mesh in X/Y; a saved profile can be edited in printer.cfg ([bed_mesh default] points) and klippy RESTARTed")
        ctx.requireCommand("M421")?.let { throw Fail(it) }
        if (abs(z) > 1.0) throw fail("a mesh height of ${fmt(z)} mm is outside +-1 (the mesh holds heights relative to the leveling base)", true)
        val m = machine(ctx)
        val before = m.mesh(emptyList())
        val grid = before.optJSONArray("grid") ?: throw fail("M503 lists no mesh: build one first (G29)")
        if (i < 0 || j < 0 || i >= grid.getInt(0) || j >= grid.getInt(1)) throw fail("point ($i, $j) is outside the ${grid.getInt(0)} x ${grid.getInt(1)} grid", true)
        val prev = (before.optJSONArray("matrix")?.optJSONArray(j)?.opt(i) as? Number)?.toDouble()
        val cmd = "M421 I$i J$j ${if (rel) "Q" else "Z"}${fmt(z)}"
        run(ctx, cmd)
        val after = (m.mesh(emptyList()).optJSONArray("matrix")?.optJSONArray(j)?.opt(i) as? Number)?.toDouble()
        val warnings = ArrayList<String>()
        val want = if (rel) (prev ?: 0.0) + z else z
        if (after != null && abs(after - want) > 0.0006) warnings.add("read back ${fmt(after)}, expected ${fmt(want)}")
        return McpResults.ok(withState(ctx, JSONObject().put("i", i).put("j", j).put("previous", nulD(prev)).put("current", nulD(after)).put("applied", cmd)), warnings)
    }

    // ------------------------------------------------------------------ mesh_verify (Marlin)

    private val countZ = Regex("""Count X:\s*(-?\d+)\s+Y:\s*(-?\d+)\s+Z:\s*(-?\d+)""")

    private fun meshVerify(ctx: ToolContext, a: JSONObject): JSONObject = guarded {
        val p = ctx.ctl().profile
        if (p?.isKlipper == true) throw unsupported("klippy's mesh is made of its own probe readings (relative to the probe's z_offset) and cannot hold absolute heights, so there is no step-count check to run",
            "command:M114 Count", "probe_five_point reports how far the bed is from the stored mesh (drift, rebuild verdict); mesh_get shows the matrix")
        val env = probeEnv(ctx)
        ctx.requireCommand("M420")?.let { throw Fail(it) }
        val mesh0 = env.m.mesh(emptyList())
        if (!mesh0.optBoolean("loaded")) throw fail("no mesh is loaded (M503 lists none): nothing to verify", true)
        if (env.m.settings().optJSONObject("leveling")?.opt0("on") != true) throw fail("leveling is OFF: the test measures the mesh the firmware applies, so switch it on first (leveling enable true)", true)
        val l = env.limits
        val cx = ((l["x_min"] ?: throw fail("the soft limits are unknown", true)) + (l["x_max"] ?: 0.0)) / 2; val cy = ((l["y_min"] ?: 0.0) + (l["y_max"] ?: throw fail("the soft limits are unknown", true))) / 2
        bounded(ctx, a, "mesh_verify") { token ->
            token.progress = JSONObject().put("phase", "moving to the centre")
            val warnings = ArrayList<String>()
            val spmZ = (env.m.settings().optJSONObject("steps_per_mm")?.opt0("z") as? Number)?.toDouble() ?: 400.0
            val meshC = (env.m.mesh(listOf(cx to cy)).optJSONArray("at")?.optJSONObject(0)?.opt("z") as? Number)?.toDouble() ?: throw fail("could not read the mesh height at the centre")
            moveImpl(ctx, JSONObject().put("x", cx).put("y", cy).put("z", VERIFY_Z).put("safe", true).put("wait", true), warnings)
            val rep = ctx.ctl().sendGcode("M114").optJSONArray("reply")
            val text = (0 until (rep?.length() ?: 0)).joinToString("\n") { rep!!.getString(it) }
            val actual = countZ.find(text)?.groupValues?.get(3)?.toLong() ?: throw fail("M114 gave no step counts (`Count ... Z:`): reply ${text.take(120)}")
            val base = -env.toLogical
            val expected = Math.round((VERIFY_Z + base + meshC) * spmZ)
            val delta = actual - expected
            val matrix = mesh0.optJSONArray("matrix")
            val all = ArrayList<Double>(); if (matrix != null) for (r in 0 until matrix.length()) for (c in 0 until matrix.getJSONArray(r).length()) (matrix.getJSONArray(r).opt(c) as? Number)?.let { all.add(it.toDouble()) }
            val mean = if (all.isEmpty()) 0.0 else all.average()
            val absolute = abs(mean) > 1.0
            val within = abs(delta) <= VERIFY_TOLERANCE_STEPS
            val pass = within && !absolute
            val verdict = when {
                absolute -> "FAIL: the mesh holds absolute heights (mean ${fmt(r6(mean))} mm, a relative mesh sits within about +-0.5): the firmware would add them on top of the offsets. Rebuild the mesh (G29) after setting M206/M851"
                !within -> "FAIL: the Z step count is $actual, expected $expected ($delta steps, ${fmt(r6(delta / spmZ))} mm): the mesh the firmware applies is not the one M503 lists, or M206 changed after it was built"
                else -> "pass: $actual steps, expected $expected (within $VERIFY_TOLERANCE_STEPS)"
            }
            McpResults.ok(withState(ctx, JSONObject().put("pass", pass).put("verdict", verdict).put("z_steps_actual", actual).put("z_steps_expected", expected).put("delta_steps", delta)
                .put("tolerance_steps", VERIFY_TOLERANCE_STEPS).put("nozzle_xy", JSONObject().put("x", cx).put("y", cy)).put("z_logical", VERIFY_Z).put("base", r6(base)).put("mesh_at_center", r6(meshC)).put("steps_per_mm_z", spmZ)
                .put("mesh_mean", r6(mean)).put("mesh_holds_absolute_heights", absolute)
                .put("formula", "expected steps = (8 + base + mesh at the centre) x steps/mm, base = -M206 Z")), warnings)
        }
    }
}
