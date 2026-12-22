package com.javcabr.printerbridge.printer

import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * What differs between Marlin and Klipper in the read-only half of MCP batch 1: where settings, endstops, fans, offsets, the leveling
 * state and the soft limits come from. Marlin asks `M503`, `M119`, `M114` (read-only commands, allowed during a job and with the safety
 * lock on); Klipper reads klippy's own objects in-process (`PrinterConnection.klipperStatus`), no text parsing. Both answer in the same
 * JSON shapes, so the tools and `statusJson()` do not branch on the firmware. Writing settings is the tools' job (they own the gates).
 */
interface MachineBackend {
    val firmware: String

    /** Pull fresh state from the firmware into the cache that [statusJson] shows. Never throws; skips what a running job must not be disturbed by. */
    fun refresh()

    /** Only what a move needs to know (which axes are homed): klippy's own state in-process; nothing to read on Marlin. Never throws, no G-code. */
    fun refreshQuick()

    /** The cached view for `statusJson()["machine"]`: homed, leveling, offsets, fans, endstops, probe. Cheap, no I/O. */
    fun statusJson(): JSONObject

    /** `get_settings`: a fresh read (Marlin: `M503`; Klipper: klippy's config and runtime objects). Throws when the firmware does not answer. */
    fun settings(): JSONObject

    /** `endstops`: a fresh read, `{x, y, z, z_probe, raw, note}`. */
    fun endstops(): JSONObject

    /** `fan`: the fans, which are automatic and which can be commanded. */
    fun fans(): JSONObject

    /** Soft limits in G-code (logical) coordinates, keys `x_min x_max y_min y_max z_min z_max`; empty when unknown. */
    fun softLimits(): Map<String, Double>

    /** Heater ceilings: `{nozzle_max, bed_max, source}`. A target above them is refused. */
    fun heaterLimits(): JSONObject

    /** True when the firmware itself reports that the axes are homed right now (Klipper); null when only the host's own bookkeeping exists. */
    fun homedAxes(): String?

    /**
     * Batch 3: add this to a native Z (what the probe prints) to get the logical Z that G-code uses. Marlin: `M206 Z` (logical = native + M206);
     * Klipper: minus the gcode homing origin (logical = native - origin). Null when the offset cannot be read.
     */
    fun logicalZOffset(): Double?

    /**
     * Batch 3: a fresh read of the active bed mesh, same shape on both firmwares: `{loaded, type, profile, profiles, saved, grid [columns, rows],
     * matrix (rows = Y index, columns = X index), bounds {x_min x_max y_min y_max} (the probe's bed XY of the first and last mesh point),
     * bounds_source, z_min, z_max, at: [{x, y, z}] for each of [points] (probe bed XY)}`. Marlin: M503 (the bounds are not reported: [bounds] is
     * the assumption the caller passes); Klipper: klippy's own mesh object, in-process, with klippy's interpolation at each point.
     */
    fun mesh(points: List<Pair<Double, Double>>, bounds: DoubleArray? = null): JSONObject

    /** Klipper: klippy's manual probe (PROBE_CALIBRATE ... ACCEPT) state `{is_active, z_position}`; null on Marlin. */
    fun manualProbe(): JSONObject? = null

    /** Klipper: the config items SAVE_CONFIG would write (`bed_mesh default`, `bltouch` ...); empty on Marlin. */
    fun pendingConfig(): List<String> = emptyList()

    /**
     * What happens to the heaters if the host goes away (the answer to "how long until the firmware cuts the heaters?"). Never invented:
     * `{mechanism, armed, note, ...}` with `remaining_s` only when the firmware really has a countdown that the app can compute.
     * Marlin: the M85 inactivity timer, armed only while a print job runs. Klipper: no countdown; the MCU stops the heaters within seconds of losing klippy.
     */
    fun hostLossCutoff(): JSONObject

    companion object {
        fun forProfile(ctl: PrinterController): MachineBackend? = when (ctl.profile?.isKlipper) {
            null -> null
            true -> KlipperMachine(ctl)
            false -> MarlinMachine(ctl)
        }

        const val ENDSTOP_MAX_AGE_MS = 5_000L
        const val SETTINGS_MAX_AGE_MS = 20_000L
    }
}

/** `opt` that maps JSON null to Kotlin null. */
internal fun JSONObject.opt0(k: String): Any? = if (isNull(k)) null else opt(k)
internal fun nul(v: Any?): Any = v ?: JSONObject.NULL

class MarlinMachine(private val ctl: PrinterController) : MachineBackend {
    override val firmware = "marlin"
    @Volatile private var settingsCache: JSONObject? = null
    @Volatile private var settingsAt = 0L
    @Volatile private var endstopsCache: JSONObject? = null
    @Volatile private var endstopsAt = 0L

    private fun read(cmd: String): List<String> {
        val r = ctl.sendGcode(cmd).optJSONArray("reply") ?: JSONArray()
        return List(r.length()) { r.getString(it) }
    }

    override fun refresh() {
        if (ctl.jobActive || ctl.halted || ctl.connection()?.isOpen != true || ctl.operations.linkBlocked()) return
        val now = SystemClock.elapsedRealtime()
        try {
            if (now - endstopsAt > MachineBackend.ENDSTOP_MAX_AGE_MS) endstops()
            if (now - settingsAt > MachineBackend.SETTINGS_MAX_AGE_MS && ctl.profile?.isMissing("M503") != true) settings()
        } catch (_: Exception) { /* the cache keeps the last good values; `updated_at` shows their age */ }
    }

    override fun refreshQuick() {}

    override fun settings(): JSONObject {
        val lines = read("M503")
        val j = MarlinParsers.m503(lines)
        if (j.optInt("recognised_lines") == 0) throw IOException("M503 returned no settings (reply: ${lines.take(3)})")
        j.put("firmware", "marlin").put("source", "M503").put("read_at", System.currentTimeMillis())
        settingsCache = j; settingsAt = SystemClock.elapsedRealtime()
        return j
    }

    override fun endstops(): JSONObject {
        var j = MarlinParsers.m119(read("M119"))
        if (!j.optBoolean("parsed")) j = MarlinParsers.m119(read("M119"))   // the old board sometimes answers only "ok"
        if (!j.optBoolean("parsed")) throw IOException("M119 returned no endstop states")
        j.put("source", "M119").put("at", System.currentTimeMillis())
        endstopsCache = j; endstopsAt = SystemClock.elapsedRealtime()
        return j
    }

    /** The auto fans of a known board. Marlin does not report them over G-code, so a board outside the registry gets none (null, never a guess). */
    private fun automaticFans(): JSONArray {
        val key = ctl.profile?.boardKey ?: return JSONArray()
        if (!key.startsWith("skr-mini-e3-v3-btt")) return JSONArray()
        return JSONArray().put(JSONObject().put("index", 1).put("name", "FAN1 hotend").put("automatic", true).put("rule", "on above 50 C (E0 auto fan)").put("commandable", false))
            .put(JSONObject().put("index", 2).put("name", "FAN2 controller/case").put("automatic", true).put("rule", "on while the motors are enabled (controller fan)").put("commandable", false))
    }

    override fun fans(): JSONObject {
        val arr = JSONArray().put(JSONObject().put("index", 0).put("name", "part fan").put("automatic", false).put("commandable", true)
            .put("speed", ctl.fanSpeed).put("speed_source", "last M106/M107 sent by this app (Marlin does not report fan speed)"))
        val auto = automaticFans()
        for (i in 0 until auto.length()) arr.put(auto.get(i))
        return JSONObject().put("fans", arr).put("automatic_known", auto.length() > 0)
            .put("note", if (auto.length() > 0) "automatic fans come from the quirks registry for this board (source: board key ${ctl.profile?.boardKey}); Marlin does not report them"
                else "this board is not in the quirks registry with automatic fans: Marlin does not report them, so none are listed (not the same as none existing)")
    }

    override fun logicalZOffset(): Double? = (settingsCache ?: try { settings() } catch (_: Exception) { null })?.optJSONObject("home_offset")?.opt0("z")?.let { (it as Number).toDouble() }

    override fun mesh(points: List<Pair<Double, Double>>, bounds: DoubleArray?): JSONObject {
        val s = settings()
        val m = s.optJSONObject("mesh") ?: JSONObject()
        val lv = s.optJSONObject("leveling")
        val loaded = m.optBoolean("loaded")
        val b = bounds ?: doubleArrayOf(30.0, 190.0, 30.0, 190.0)       // x_min x_max y_min y_max: M503 does not list where the mesh points are
        val out = JSONObject().put("loaded", loaded).put("type", nul(lv?.opt0("type"))).put("profile", JSONObject.NULL).put("profiles", JSONArray()).put("saved", JSONObject.NULL)
            .put("leveling_on", nul(lv?.opt0("on"))).put("grid", nul(m.opt0("grid"))).put("matrix", m.opt("matrix") ?: JSONArray())
            .put("z_min", nul(m.opt0("z_min"))).put("z_max", nul(m.opt0("z_max")))
            .put("bounds", JSONObject().put("x_min", b[0]).put("x_max", b[1]).put("y_min", b[2]).put("y_max", b[3]))
            .put("bounds_source", if (bounds != null) "caller" else "assumed: Marlin does not report where the mesh points are (30..190 mm, the printer's 5 x 5 grid)")
        val at = JSONArray()
        val mat = m.optJSONArray("matrix")
        if (loaded && mat != null && mat.length() >= 2) for ((x, y) in points) at.put(JSONObject().put("x", x).put("y", y).put("z", bilinear(mat, b, x, y)))
        return out.put("at", at)
    }

    private fun bilinear(mat: JSONArray, b: DoubleArray, x: Double, y: Double): Any {
        val rows = mat.length(); val cols = mat.getJSONArray(0).length()
        if (cols < 2) return JSONObject.NULL
        val fi = ((x - b[0]) / (b[1] - b[0]) * (cols - 1)).coerceIn(0.0, (cols - 1).toDouble()); val fj = ((y - b[2]) / (b[3] - b[2]) * (rows - 1)).coerceIn(0.0, (rows - 1).toDouble())
        val i0 = minOf(fi.toInt(), cols - 2); val j0 = minOf(fj.toInt(), rows - 2); val a = fi - i0; val c = fj - j0
        val v00 = (mat.getJSONArray(j0).opt(i0) as? Number)?.toDouble() ?: return JSONObject.NULL
        val v10 = (mat.getJSONArray(j0).opt(i0 + 1) as? Number)?.toDouble() ?: return JSONObject.NULL
        val v01 = (mat.getJSONArray(j0 + 1).opt(i0) as? Number)?.toDouble() ?: return JSONObject.NULL
        val v11 = (mat.getJSONArray(j0 + 1).opt(i0 + 1) as? Number)?.toDouble() ?: return JSONObject.NULL
        return v00 * (1 - a) * (1 - c) + v10 * a * (1 - c) + v01 * (1 - a) * c + v11 * a * c
    }

    override fun softLimits(): Map<String, Double> = ctl.profile?.limits ?: emptyMap()
    override fun heaterLimits(): JSONObject = JSONObject().put("nozzle_max", ctl.settings.nozzleMaxC).put("bed_max", ctl.settings.bedMaxC)
        .put("source", "app settings nozzle_max_c / bed_max_c (Marlin does not report its limits over G-code; set them for your hotend: the default 240 C is a stock PTFE-lined hotend)")
    override fun homedAxes(): String? = null

    override fun hostLossCutoff(): JSONObject {
        val total = ctl.marlinIdleKillSeconds()
        val left = ctl.marlinIdleKillRemainingS()
        if (left == null) return JSONObject().put("mechanism", "none").put("armed", false)
            .put("note", "no host-loss cut-off is armed (the app arms M85 only while a print job runs): the heaters stay at their last targets until a person, the firmware's thermal protection or a MINTEMP/MAXTEMP stop ends them")
        return JSONObject().put("mechanism", "M85").put("armed", true).put("timeout_s", total).put("remaining_s", left)
            .put("note", "Marlin's M85 inactivity timer, counted here from the last command this app sent that was not M105 (polls do not reset it on this firmware); when it runs out the board kill()s and the heaters go off")
    }

    override fun statusJson(): JSONObject {
        val s = settingsCache
        val p = ctl.profile
        val lv = s?.optJSONObject("leveling")
        val on: Any? = lv?.opt0("on") ?: p?.levelingOn
        val mesh = s?.optJSONObject("mesh")
        val loaded: Any? = if (mesh != null) mesh.optBoolean("loaded") else if (p != null) p.meshPoints.isNotEmpty() else null
        val e = endstopsCache
        return JSONObject().put("firmware", "marlin")
            .put("homed", ctl.homed).put("homed_axes", JSONObject.NULL)
            .put("leveling", JSONObject().put("on", nul(on)).put("mesh_loaded", nul(loaded))
                .put("type", nul(lv?.opt0("type") ?: p?.meshType))
                .put("z_min", nul(mesh?.opt0("z_min") ?: p?.meshPoints?.minOfOrNull { it.third }))
                .put("z_max", nul(mesh?.opt0("z_max") ?: p?.meshPoints?.maxOfOrNull { it.third })))
            .put("offsets", JSONObject()
                .put("home_offset", s?.optJSONObject("home_offset") ?: JSONObject().put("x", nul(p?.settings?.get("m206_x"))).put("y", nul(p?.settings?.get("m206_y"))).put("z", nul(p?.settings?.get("m206_z"))))
                .put("probe_offset", s?.optJSONObject("probe_offset") ?: JSONObject().put("x", nul(p?.settings?.get("m851_x"))).put("y", nul(p?.settings?.get("m851_y"))).put("z", nul(p?.settings?.get("m851_z"))))
                .put("extruder_steps_per_mm", nul(s?.optJSONObject("steps_per_mm")?.opt0("e") ?: p?.settings?.get("m92_e")))
                .put("convention", "M206 Z: negative = nozzle further from the bed (logical Z = native Z + M206); M851 Z: negative = the nozzle is above the probe's trigger point"))
            .put("fans", JSONArray().put(JSONObject().put("index", 0).put("name", "part fan").put("speed", ctl.fanSpeed).put("automatic", false)))
            .put("automatic_fans", automaticFans())
            .put("endstops", e?.let { JSONObject().put("x", it.opt("x")).put("y", it.opt("y")).put("z", it.opt("z")).put("at", it.opt("at")) } ?: JSONObject.NULL)
            .put("probe", JSONObject().put("present", p?.probePresent ?: false).put("type", if (p?.probePresent == true) "bltouch/probe (Cap:Z_PROBE)" else JSONObject.NULL)
                .put("state", e?.opt0("z_probe") ?: JSONObject.NULL)
                .put("state_note", "TRIGGERED when stowed or pushed, open when deployed and free (this printer's BLTouch)"))
            .put("updated_at", if (settingsAt > 0 || endstopsAt > 0) System.currentTimeMillis() - (SystemClock.elapsedRealtime() - maxOf(settingsAt, endstopsAt)) else JSONObject.NULL)
    }

}

class KlipperMachine(private val ctl: PrinterController) : MachineBackend {
    override val firmware = "klipper"
    @Volatile private var status: JSONObject? = null
    @Volatile private var statusAt = 0L          // wall clock ms

    private fun conn() = ctl.connection()?.takeIf { it.isOpen }

    override fun refresh() {
        val c = conn() ?: return
        val s = c.klipperStatus() ?: return
        if (!s.has("error")) { status = s; statusAt = System.currentTimeMillis(); ctl.adoptKlipperTemps(s.optJSONObject("heaters")) }
        if (!ctl.jobActive && !ctl.halted && System.currentTimeMillis() - lastEndstopAt() > MachineBackend.ENDSTOP_MAX_AGE_MS && s.optString("state") == "ready") {
            try { endstops() } catch (_: Exception) {}
        }
    }

    override fun refreshQuick() {
        val c = conn() ?: return
        val s = try { c.klipperStatus() } catch (_: Exception) { null } ?: return
        if (!s.has("error")) {
            // keep the endstop reading the full refresh took
            status?.optJSONObject("endstops")?.let { if (!s.has("endstops")) s.put("endstops", it) }
            status = s; statusAt = System.currentTimeMillis()
        }
    }

    private fun lastEndstopAt() = status?.optJSONObject("endstops")?.optLong("at", 0L) ?: 0L

    /** The latest status; asks klippy when there is none yet. */
    private fun st(): JSONObject {
        status?.let { return it }
        refresh()
        return status ?: throw IOException("klippy did not report its state")
    }

    private fun fresh(): JSONObject {
        val c = conn() ?: throw IOException("printer not connected")
        val s = c.klipperStatus() ?: throw IOException("this backend does not report klippy's state")
        s.optString("error").takeIf { it.isNotEmpty() }?.let { throw IOException(it) }
        status = s; statusAt = System.currentTimeMillis()
        return s
    }

    override fun settings(): JSONObject {
        val s = fresh()
        val th = s.optJSONObject("toolhead") ?: JSONObject()
        val gm = s.optJSONObject("gcode_move") ?: JSONObject()
        val set = s.optJSONObject("settings") ?: JSONObject()
        val steppers = set.optJSONObject("steppers") ?: JSONObject()
        fun perAxis(key: String): JSONObject = JSONObject().also { o ->
            for ((axis, name) in listOf("x" to "stepper_x", "y" to "stepper_y", "z" to "stepper_z", "e" to "extruder"))
                o.put(axis, nul(steppers.optJSONObject(name)?.opt0(key)))
        }
        val origin = gm.optJSONArray("homing_origin")
        fun origin(i: Int): Any = if (origin != null && i < origin.length() && !origin.isNull(i)) origin.get(i) else JSONObject.NULL
        val probe = s.optJSONObject("probe") ?: JSONObject()
        val pid = set.optJSONObject("pid") ?: JSONObject()
        fun pidOf(name: String): Any = pid.optJSONObject(name)?.let { JSONObject().put("p", nul(it.opt0("kp"))).put("i", nul(it.opt0("ki"))).put("d", nul(it.opt0("kd"))).put("control", nul(it.opt0("control"))) } ?: JSONObject.NULL
        val mesh = s.optJSONObject("bed_mesh") ?: JSONObject()
        val currents = set.optJSONObject("run_current") ?: JSONObject()
        val motor = JSONObject().also { o ->
            for ((axis, name) in listOf("x" to "stepper_x", "y" to "stepper_y", "z" to "stepper_z", "e" to "extruder"))
                o.put(axis, nul(currents.keys().asSequence().firstOrNull { it.endsWith(" $name") }?.let { currents.opt0(it) }))
        }
        val ex = s.optJSONObject("heaters")?.optJSONObject("extruder")
        val maxV = th.opt0("max_velocity"); val maxA = th.opt0("max_accel")
        return JSONObject()
            .put("firmware", "klipper").put("source", "klippy config and runtime objects (in-process; Klipper has no M503)")
            .put("read_at", System.currentTimeMillis())
            .put("steps_per_mm", perAxis("steps_per_mm"))
            .put("rotation_distance", perAxis("rotation_distance")).put("microsteps", perAxis("microsteps"))
            .put("max_feedrate", JSONObject().put("x", nul(maxV)).put("y", nul(maxV)).put("z", nul(set.opt0("max_z_velocity"))).put("e", JSONObject.NULL))
            .put("max_accel", JSONObject().put("x", nul(maxA)).put("y", nul(maxA)).put("z", nul(set.opt0("max_z_accel"))).put("e", JSONObject.NULL))
            .put("accel", JSONObject().put("print", nul(maxA)).put("retract", JSONObject.NULL).put("travel", nul(maxA)))
            .put("jerk", JSONObject().put("x", JSONObject.NULL).put("y", JSONObject.NULL).put("z", JSONObject.NULL).put("e", JSONObject.NULL))
            .put("junction_deviation", JSONObject.NULL)
            .put("square_corner_velocity", nul(th.opt0("square_corner_velocity")))
            .put("minimum_cruise_ratio", nul(th.opt0("minimum_cruise_ratio")))
            .put("home_offset", JSONObject().put("x", origin(0)).put("y", origin(1)).put("z", origin(2)))
            .put("probe_offset", JSONObject().put("x", nul(probe.opt0("x_offset"))).put("y", nul(probe.opt0("y_offset"))).put("z", nul(probe.opt0("z_offset"))))
            .put("pid", JSONObject().put("hotend", pidOf("extruder")).put("bed", pidOf("heater_bed")))
            .put("leveling", JSONObject().put("on", !mesh.optString("profile_name").isNullOrEmpty() && !mesh.isNull("profile_name")).put("fade_height", JSONObject.NULL)
                .put("type", if (mesh.optBoolean("present")) "bed_mesh" else JSONObject.NULL).put("profile", nul(mesh.opt0("profile_name"))).put("profiles", mesh.opt("profiles") ?: JSONArray()))
            .put("mesh", JSONObject().put("loaded", !mesh.isNull("profile_name") && mesh.optString("profile_name").isNotEmpty()).put("grid", nul(mesh.opt0("grid")))
                .put("z_min", nul(mesh.opt0("z_min"))).put("z_max", nul(mesh.opt0("z_max")))
                .put("min", nul(mesh.opt0("mesh_min"))).put("max", nul(mesh.opt0("mesh_max"))))
            .put("motor_current", motor)
            .put("pressure_advance", JSONObject().put("advance", nul(ex?.opt0("pressure_advance"))).put("smooth_time", nul(ex?.opt0("pressure_advance_smooth_time"))))
            .put("heaters", JSONObject().put("extruder_max_temp", nul(ex?.opt0("max_temp"))).put("bed_max_temp", nul(s.optJSONObject("heaters")?.optJSONObject("heater_bed")?.opt0("max_temp"))))
            .put("save_config_pending", s.optBoolean("save_config_pending")).put("config_file", nul(set.opt0("config_file")))
            .put("notes", JSONArray()
                .put("PID values and the probe z_offset are the ones loaded from printer.cfg; they change only by editing printer.cfg or PID_CALIBRATE / PROBE_CALIBRATE followed by SAVE_CONFIG (which restarts klippy)")
                .put("home_offset is klippy's gcode homing origin (SET_GCODE_OFFSET): positive = nozzle further from the bed, the OPPOSITE sign of Marlin's M206 Z")
                .put("probe_offset z: Klipper's probe z_offset is positive where Marlin's M851 Z was negative (a probe z_offset of 1.7 corresponds to M851 Z-1.7)"))
    }

    override fun endstops(): JSONObject {
        val c = conn() ?: throw IOException("printer not connected")
        val r = c.klipperEndstops() ?: throw IOException("this backend does not report klippy's endstops")
        r.optString("error").takeIf { it.isNotEmpty() }?.let { throw IOException(it) }
        val e = r.optJSONObject("axes") ?: JSONObject()
        val named = r.optJSONObject("endstops") ?: JSONObject()
        val out = JSONObject().put("parsed", true).put("x", nul(e.opt0("x"))).put("y", nul(e.opt0("y"))).put("z", nul(e.opt0("z")))
            .put("z_probe", nul(r.opt0("z_probe"))).put("raw", named).put("source", "klippy query_endstops" + (r.opt0("z_probe_source")?.let { " + $it" } ?: ""))
            .put("at", r.optLong("at", System.currentTimeMillis()))
        status = (status ?: JSONObject()).put("endstops", r)
        return out
    }

    override fun fans(): JSONObject {
        val s = fresh()
        val arr = s.optJSONArray("fans") ?: JSONArray()
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val f = arr.getJSONObject(i)
            val auto = f.optBoolean("automatic")
            out.put(JSONObject().put("index", if (f.optString("kind") == "fan") 0 else JSONObject.NULL).put("name", f.optString("name")).put("section", f.optString("section"))
                .put("kind", f.optString("kind")).put("automatic", auto).put("commandable", !auto && f.optString("kind") == "fan")
                .put("speed", nul(f.opt0("speed_255"))).put("rpm", nul(f.opt0("rpm"))).put("rule", nul(f.opt0("rule"))).put("gcode", nul(f.opt0("gcode"))))
        }
        return JSONObject().put("fans", out).put("automatic_known", true).put("note", "read from the klippy config: heater_fan and controller_fan sections are automatic and cannot be commanded; M106/M107 drive only the [fan] part fan (Klipper's M106 has no P index)")
    }

    override fun softLimits(): Map<String, Double> {
        val s = status ?: run { refresh(); status }
        val th = s?.optJSONObject("toolhead")
        val lo = th?.optJSONArray("axis_minimum"); val hi = th?.optJSONArray("axis_maximum")
        val origin = s?.optJSONObject("gcode_move")?.optJSONArray("homing_origin")
        val out = LinkedHashMap<String, Double>()
        if (lo != null && hi != null && lo.length() >= 3 && hi.length() >= 3) {
            // klippy's limits are native; G-code coordinates are native minus the gcode homing origin
            for ((i, a) in "xyz".withIndex()) {
                val o = if (origin != null && i < origin.length() && !origin.isNull(i)) origin.getDouble(i) else 0.0
                if (!lo.isNull(i)) out["${a}_min"] = lo.getDouble(i) - o
                if (!hi.isNull(i)) out["${a}_max"] = hi.getDouble(i) - o
            }
            return out
        }
        return ctl.profile?.limits ?: emptyMap()
    }

    override fun heaterLimits(): JSONObject {
        val h = (status ?: run { refresh(); status })?.optJSONObject("heaters")
        val prof = ctl.profile?.klipper?.optJSONObject("heaters")
        val nozzle = h?.optJSONObject("extruder")?.opt0("max_temp") ?: prof?.optJSONObject("extruder")?.opt0("max_temp")
        val bed = h?.optJSONObject("heater_bed")?.opt0("max_temp") ?: prof?.optJSONObject("heater_bed")?.opt0("max_temp")
        return JSONObject().put("nozzle_max", nul(nozzle?.let { (it as Number).toDouble() - TRIP_MARGIN }))
            .put("bed_max", nul(bed?.let { (it as Number).toDouble() - TRIP_MARGIN }))
            .put("nozzle_trip", nul(nozzle)).put("bed_trip", nul(bed))
            .put("source", "printer.cfg max_temp of [extruder] / [heater_bed] minus a $TRIP_MARGIN C margin: max_temp is klippy's shutdown trip point and PID overshoot would reach it")
    }

    override fun homedAxes(): String? = (status ?: run { refresh(); status })?.optJSONObject("toolhead")?.optString("homed_axes")

    override fun logicalZOffset(): Double? {
        val o = fresh().optJSONObject("gcode_move")?.optJSONArray("homing_origin") ?: return null
        return if (o.length() > 2 && !o.isNull(2)) -o.getDouble(2) else null
    }

    override fun mesh(points: List<Pair<Double, Double>>, bounds: DoubleArray?): JSONObject {
        val c = conn() ?: throw IOException("printer not connected")
        val r = c.klipperMesh(points) ?: throw IOException("this backend does not report klippy's bed mesh")
        r.optString("error").takeIf { it.isNotEmpty() }?.let { throw IOException(it) }
        if (!r.optBoolean("present")) return JSONObject().put("loaded", false).put("type", JSONObject.NULL).put("profile", JSONObject.NULL).put("profiles", JSONArray()).put("saved", JSONObject.NULL)
            .put("grid", JSONObject.NULL).put("matrix", JSONArray()).put("z_min", JSONObject.NULL).put("z_max", JSONObject.NULL).put("bounds", JSONObject.NULL).put("at", JSONArray())
            .put("note", "printer.cfg has no [bed_mesh] section")
        val name = if (r.isNull("profile_name")) null else r.optString("profile_name").ifEmpty { null }
        val mn = r.optJSONArray("mesh_min"); val mx = r.optJSONArray("mesh_max")
        val pending = pendingConfig()
        // BED_MESH_CALIBRATE and BED_MESH_PROFILE SAVE put the profile in klippy's memory and queue it for SAVE_CONFIG: on disk only after that
        val onDisk = name != null && pending.none { it == "bed_mesh $name" }
        return JSONObject().put("loaded", name != null).put("type", "bed_mesh").put("profile", nul(name)).put("profiles", r.optJSONArray("profiles") ?: JSONArray())
            .put("saved", if (name == null) JSONObject.NULL else onDisk).put("leveling_on", name != null)
            .put("grid", nul(r.opt0("grid"))).put("matrix", r.optJSONArray("mesh_matrix") ?: JSONArray()).put("probed_matrix", r.optJSONArray("probed_matrix") ?: JSONArray())
            .put("z_min", nul(r.opt0("z_min"))).put("z_max", nul(r.opt0("z_max")))
            .put("bounds", if (mn != null && mx != null && mn.length() >= 2 && mx.length() >= 2) JSONObject().put("x_min", mn.getDouble(0)).put("x_max", mx.getDouble(0)).put("y_min", mn.getDouble(1)).put("y_max", mx.getDouble(1)) else JSONObject.NULL)
            .put("bounds_source", "klippy bed_mesh mesh_min / mesh_max").put("at", r.optJSONArray("at") ?: JSONArray())
    }

    override fun manualProbe(): JSONObject? = fresh().optJSONObject("manual_probe")

    override fun pendingConfig(): List<String> = try {
        fresh().optJSONArray("save_config_pending_items")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
    } catch (_: Exception) { emptyList() }

    override fun hostLossCutoff(): JSONObject {
        // fresh when klippy answers quickly, else the cached block: this runs while a link is being lost
        val s = try { conn()?.klipperStatus()?.takeIf { !it.has("error") } } catch (_: Exception) { null } ?: status
        val heatersOn = ((ctl.hotendTarget ?: 0.0) > 0.0) || ((ctl.bedTarget ?: 0.0) > 0.0)
        val maxHeat = s?.opt0("heater_max_duration_s")
        val o = JSONObject().put("mechanism", "mcu_heater_max_duration").put("armed", heatersOn)
            .put("max_duration_s", nul(maxHeat))
            .put("note", "no countdown: klippy has to refresh every heater output within ${maxHeat?.let { "%.0f".format((it as Number).toDouble()) } ?: "a few"} s (the heater's max_duration in the MCU); if the MCU stops hearing from klippy it shuts down and the heaters go off within about that time")
        val it = s?.optJSONObject("idle_timeout")
        if (it != null) {
            val state = it.optString("state"); val timeout = it.opt0("timeout_s") as? Number; val idle = it.opt0("idle_s") as? Number
            val remaining = if (state == "Ready" && timeout != null && idle != null) maxOf(0.0, timeout.toDouble() - idle.toDouble()) else null
            o.put("idle_timeout", JSONObject().put("state", state).put("timeout_s", nul(timeout)).put("remaining_s", nul(remaining?.let { Math.round(it) }))
                .put("note", when (state) {
                    "Ready" -> "klippy's [idle_timeout] (default gcode TURN_OFF_HEATERS then M84) switches the heaters off after ${timeout?.let { "%.0f".format(it.toDouble()) }} s without movement while klippy is running, so a long soak with no moves is cut by it"
                    "Printing" -> "klippy is processing moves: [idle_timeout] does not run now"
                    else -> "[idle_timeout] is Idle: it has already fired (or no move has happened since klippy started) and does not fire again until the next move"
                }))
        }
        return o
    }

    override fun statusJson(): JSONObject {
        val s = status
        val j = JSONObject().put("firmware", "klipper")
        if (s == null) return j.put("homed", ctl.homed).put("homed_axes", JSONObject.NULL).put("leveling", JSONObject.NULL).put("offsets", JSONObject.NULL)
            .put("fans", JSONArray()).put("endstops", JSONObject.NULL).put("probe", JSONObject.NULL).put("updated_at", JSONObject.NULL)
        val axes = s.optJSONObject("toolhead")?.optString("homed_axes") ?: ""
        val mesh = s.optJSONObject("bed_mesh") ?: JSONObject()
        val profile = if (mesh.isNull("profile_name")) "" else mesh.optString("profile_name")
        val origin = s.optJSONObject("gcode_move")?.optJSONArray("homing_origin")
        fun o(i: Int): Any = if (origin != null && i < origin.length() && !origin.isNull(i)) origin.get(i) else JSONObject.NULL
        val probe = s.optJSONObject("probe") ?: JSONObject()
        val ep = s.optJSONObject("endstops")
        val ex = s.optJSONObject("settings")?.optJSONObject("steppers")?.optJSONObject("extruder")
        val fans = JSONArray(); val auto = JSONArray()
        val fa = s.optJSONArray("fans") ?: JSONArray()
        for (i in 0 until fa.length()) {
            val f = fa.getJSONObject(i)
            if (f.optBoolean("automatic")) auto.put(JSONObject().put("name", f.optString("name")).put("kind", f.optString("kind")).put("automatic", true).put("rule", nul(f.opt0("rule"))).put("speed", nul(f.opt0("speed_255"))).put("commandable", false))
            else fans.put(JSONObject().put("index", if (f.optString("kind") == "fan") 0 else JSONObject.NULL).put("name", f.optString("name")).put("speed", nul(f.opt0("speed_255"))).put("automatic", false))
        }
        return j.put("state", s.optString("state")).put("homed", axes.contains('x') && axes.contains('y') && axes.contains('z')).put("homed_axes", axes)
            .put("leveling", JSONObject().put("on", profile.isNotEmpty()).put("mesh_loaded", profile.isNotEmpty()).put("type", if (mesh.optBoolean("present")) "bed_mesh" else JSONObject.NULL)
                .put("profile", if (profile.isEmpty()) JSONObject.NULL else profile).put("z_min", nul(mesh.opt0("z_min"))).put("z_max", nul(mesh.opt0("z_max"))))
            .put("offsets", JSONObject()
                .put("home_offset", JSONObject().put("x", o(0)).put("y", o(1)).put("z", o(2)))
                .put("probe_offset", JSONObject().put("x", nul(probe.opt0("x_offset"))).put("y", nul(probe.opt0("y_offset"))).put("z", nul(probe.opt0("z_offset"))))
                .put("extruder_steps_per_mm", nul(ex?.opt0("steps_per_mm"))).put("extruder_rotation_distance", nul(ex?.opt0("rotation_distance")))
                .put("convention", "home_offset (SET_GCODE_OFFSET): positive = nozzle further from the bed, the opposite of Marlin's M206 Z; probe z_offset is positive where Marlin's M851 Z was negative"))
            .put("fans", fans).put("automatic_fans", auto)
            .put("endstops", ep?.let { r -> r.optJSONObject("axes")?.let { e -> JSONObject().put("x", nul(e.opt0("x"))).put("y", nul(e.opt0("y"))).put("z", nul(e.opt0("z"))).put("at", r.optLong("at")) } } ?: JSONObject.NULL)
            .put("probe", JSONObject().put("present", probe.optBoolean("present")).put("type", nul(probe.opt0("type"))).put("state", nul(ep?.opt0("z_probe")))
                .put("state_note", "as klippy reads the probe pin (probe.query_endstop); polarity of the stowed/deployed BLTouch is not assumed"))
            .put("save_config_pending", s.optBoolean("save_config_pending"))
            .put("updated_at", statusAt)
    }

    companion object { const val TRIP_MARGIN = 10.0 }
}
