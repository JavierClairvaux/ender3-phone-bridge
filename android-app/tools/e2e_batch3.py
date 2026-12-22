"""MCP batch 3 checks (probe, paper test, offsets, leveling, the mesh) and the Klipper hold keep-alive.

Shared by tools/e2e_fake.py (Marlin fake, SKR profile) and tools/e2e_klipper_fake.py (fake-klipper and sim-klipper): both call
`await run(env)` once the app is connected to the backend under test, after batch 2. Same `env` as tools/e2e_batch2.py (mcp, tool, rest, check,
wait, flavor, reconnect, job_file, adb, telegram_configured). The fakes model a bed: the stored mesh is the bed's shape, `FAKE_BED TILT=` adds a
tilt the mesh does not know, `FAKE_BED MESH_SHIFT=` (Marlin) adds what the firmware applies on top of the listed mesh, `FAKE_BED FAIL=n` makes the next
n probes fail, `FAKE_BED MS=` makes a probe take that many real milliseconds. fake-klipper also models klippy's [idle_timeout] (`SET_IDLE_TIMEOUT TIMEOUT=`).
sim-klipper (real klippy, no probe or bed_mesh in its config) only checks the unsupported answers and the in-process reads that exist there.
"""
import asyncio
import time


async def run(env):
    tool, rest, check, wait = env.tool, env.rest, env.check, env.wait
    flavor = env.flavor
    klipper = flavor != "marlin"
    sim = flavor == "sim-klipper"
    fake_k = flavor == "fake-klipper"
    marlin = not klipper

    def D(r):
        return r.get("data", {}) if isinstance(r, dict) else {}

    async def g(cmd, **kw):
        return await tool("send_gcode", command=cmd, **kw)

    async def home():
        e, r = await tool("home")
        return r

    async def status():
        e, st = await tool("get_status")
        return st

    async def op(job_id):
        e, r = await tool("get_operation", job_id=job_id)
        return r["data"]["operation"] if r.get("ok") else {"state": "unknown", "error": r}

    async def wait_op(job_id, states, timeout, what):
        end = time.time() + timeout
        o = {}
        while time.time() < end:
            o = await op(job_id)
            if o["state"] in states:
                return o
            await asyncio.sleep(0.3)
        raise TimeoutError(f"{what}: {o.get('state')} {str(o)[:200]}")

    def det():
        return rest("GET", "/api/connection")[1].get("details", {})

    def targets():
        t = rest("GET", "/api/status")[1]["temps"]
        return t.get("hotend_target"), t.get("bed_target")

    def notes():
        return rest("GET", "/api/notifications")[1].get("notifications", [])

    async def idle_printer():
        st = await status()
        for o in ([st.get("operation")] if st.get("operation") else []) + (st.get("watches") or []):
            await tool("cancel_operation", job_id=o["job_id"])
        end = time.time() + 25
        while time.time() < end and (await status()).get("operation"):
            await asyncio.sleep(0.4)
        await tool("cooldown")

    names = {t.name for t in (await env.mcp.list_tools()).tools}
    b3 = {"probe_point", "probe_five_point", "probe_trigger_scan", "probe_deploy", "probe_stow", "probe_status", "paper_step", "probe_calibrate",
          "set_home_offset", "leveling", "mesh_get", "mesh_clear", "mesh_set_point", "mesh_verify"}
    check("b3_tools_listed_with_schemas", b3 <= names, sorted(b3 - names))

    # ================================================================== real klippy without a probe (sim-klipper)
    if sim:
        await home()
        e, x = await tool("probe_point", x=110, y=110)
        check("b3_sim_probe_point_unsupported_without_probe", x.get("ok") is False and x.get("supported") is False and x.get("needs") == "Cap:Z_PROBE" and x.get("alternative"), x)
        e, x = await tool("probe_five_point")
        check("b3_sim_five_point_unsupported_without_probe", x.get("supported") is False and x.get("needs") == "Cap:Z_PROBE", x)
        e, x = await tool("probe_trigger_scan", x=110, y=110)
        check("b3_sim_trigger_scan_unsupported_on_klipper_with_alternative", x.get("supported") is False and "probe_point" in x.get("alternative", ""), x)
        e, x = await tool("mesh_verify")
        check("b3_sim_mesh_verify_unsupported_on_klipper", x.get("supported") is False and "probe_five_point" in x.get("alternative", ""), x)
        e, x = await tool("mesh_set_point", i=0, j=0, z=0.1)
        check("b3_sim_mesh_set_point_unsupported_on_klipper", x.get("supported") is False and "BED_MESH_CALIBRATE" in x.get("alternative", ""), x)
        e, x = await tool("mesh_get")
        check("b3_sim_mesh_get_in_process_no_mesh", x.get("ok") is True and D(x).get("loaded") is False and D(x).get("matrix") == [], x)
        e, x = await tool("probe_calibrate", action="status")
        check("b3_sim_manual_probe_status_in_process", x.get("ok") is True and D(x)["manual_probe"]["is_active"] is False, x)
        e, x = await tool("leveling", enable=False)
        check("b3_sim_leveling_unsupported_without_bed_mesh", x.get("supported") is False and x.get("needs") == "Cap:AUTOLEVEL", x)
        e, x = await tool("set_home_offset", delta=0.1)
        check("b3_sim_set_home_offset_set_gcode_offset", x.get("ok") is True and abs(D(x)["current"] - 0.1) < 1e-6 and abs(D(x)["shift_away_from_bed_mm"] - 0.1) < 1e-6
              and "SET_GCODE_OFFSET Z=0.1" in D(x)["applied"], x)
        e, x = await tool("set_home_offset", z=0)
        check("b3_sim_set_home_offset_restored", x.get("ok") is True and abs(D(x)["current"]) < 1e-6, x)
        await idle_printer()
        return

    # ================================================================== Marlin: the board without a probe first, then the SKR profile
    if marlin:
        e, x = await tool("probe_point", x=110, y=110)
        check("b3_marlin_no_probe_board_unsupported", x.get("supported") is False and x.get("needs") == "Cap:Z_PROBE", x)
        rest("POST", "/api/sim/config", {"profile": "skr"})
        env.reconnect()
    await g("FAKE_BED TILT=0 NOISE=0.0005 FAIL=0 MS=0")
    if fake_k:
        await tool("send_gcode", command="SET_IDLE_TIMEOUT TIMEOUT=600")
        e, r = await tool("send_gcode", command="FIRMWARE_RESTART", confirm=True)     # clears whatever earlier batches left pending in the fake
        check("b3_setup_klippy_restarted", r.get("ok") is True, r)
    await home()
    e, x = await tool("probe_status")
    base = D(x)
    check("b3_probe_status_present", x.get("ok") is True and base.get("present") is True and base.get("state") in ("open", "TRIGGERED") and base.get("meaning"), x)

    # ---------------------------------------------------------------- probe_point
    e, x = await tool("probe_point", x=110, y=110, repeat=3)
    d = D(x)
    r0 = (d.get("readings") or [{}])[0]
    check("b3_probe_point_shape", x.get("ok") is True and len(d["readings"]) == 3 and d["summary"]["count"] == 3 and "z_native" in r0 and "z_logical" in r0
          and all(k in d for k in ("position", "temps", "leveling", "native_to_logical", "convention", "commands")), x)
    check("b3_probe_point_nozzle_xy_is_probe_minus_offset", d["nozzle_xy"] == {"x": 154.0, "y": 115.0} and d["probe_offset"]["x"] == -44.0 and d["probe_offset"]["y"] == -5.0, d)
    check("b3_probe_point_logical_is_native_plus_the_offset", all(abs(r["z_logical"] - (r["z_native"] + d["native_to_logical"])) < 1e-4 for r in d["readings"]), d)
    check("b3_probe_point_repeat_spread_small", d["summary"]["spread"] < 0.01 and d["summary"]["max_native"] >= d["summary"]["min_native"], d["summary"])
    if marlin:
        check("b3_marlin_g30_native_is_3_3_above_logical", abs(d["summary"]["mean_native"] - 3.3) < 0.01 and abs(d["summary"]["mean_logical"]) < 0.01 and abs(d["native_to_logical"] + 3.3) < 1e-6, d)
    else:
        check("b3_klipper_probe_accuracy_stats_and_native", d["summary"]["count"] == 3 and (d.get("firmware_stats") or {}).get("range") is not None and abs(d["summary"]["mean_native"] - 0.065) < 0.01, d)
        e, y1 = await tool("probe_point", x=110, y=110)
        check("b3_klipper_single_probe_uses_probe_command", y1.get("ok") is True and D(y1)["commands"][-1] == "PROBE" and len(D(y1)["readings"]) == 1 and "firmware_stats" not in D(y1), y1)
    check("b3_probe_point_lifts_before_and_after", d["position"]["known"] is True and d["position"]["z"] >= 4.99, d["position"])

    e, x = await tool("probe_point", x=200, y=110)
    check("b3_probe_point_unreachable_refused", x.get("ok") is False and x.get("refused") is True and "soft limits" in x.get("error", ""), x)
    e, x = await tool("probe_point", x=110, y=110, repeat=11)
    check("b3_probe_point_repeat_validated", x.get("ok") is False and "repeat" in x.get("error", ""), x)
    e, x = await tool("probe_point", y=110)
    check("b3_probe_point_needs_x", x.get("ok") is False and "x" in x.get("error", ""), x)

    # a probe that fails: a clear message, the printer left usable
    await g("FAKE_BED FAIL=1")
    e, x = await tool("probe_point", x=110, y=110)
    check("b3_probe_failure_is_explained", x.get("ok") is False and "did not give a reading" in x.get("error", ""), x)
    e, x = await tool("probe_point", x=110, y=110)
    check("b3_probe_works_after_a_failure", x.get("ok") is True, x)

    # the sign convention: the nozzle further from the bed moves logical Z0 and lowers every logical reading by the same amount
    e, p0 = await tool("probe_point", x=110, y=110)
    delta = -0.1 if marlin else 0.1                      # Marlin M206 Z: negative = further from the bed; Klipper SET_GCODE_OFFSET: positive
    e, h = await tool("set_home_offset", delta=delta)
    hd = D(h)
    check("b3_set_home_offset_shift_away_from_bed", h.get("ok") is True and abs(hd["shift_away_from_bed_mm"] - 0.1) < 1e-6 and abs(hd["current"] - hd["previous"] - delta) < 1e-6
          and hd["applied"][0].startswith("M206 Z" if marlin else "SET_GCODE_OFFSET Z="), h)
    check("b3_set_home_offset_reissues_z", hd.get("z_reissued") is True, hd)
    e, p1 = await tool("probe_point", x=110, y=110)
    check("b3_logical_reading_follows_the_offset_native_does_not", abs((D(p1)["summary"]["mean_logical"] - D(p0)["summary"]["mean_logical"]) + 0.1) < 0.01
          and abs(D(p1)["summary"]["mean_native"] - D(p0)["summary"]["mean_native"]) < 0.01, (D(p0)["summary"], D(p1)["summary"]))
    e, h = await tool("set_home_offset", delta=-delta)
    check("b3_set_home_offset_restored", h.get("ok") is True and abs(D(h)["shift_away_from_bed_mm"] + 0.1) < 1e-6, h)
    e, h = await tool("set_home_offset", z=0.1, delta=0.1)
    check("b3_set_home_offset_z_and_delta_exclusive", h.get("ok") is False and "exactly one" in h.get("error", ""), h)
    e, h = await tool("set_home_offset", delta=1.5)
    check("b3_set_home_offset_delta_limited", h.get("ok") is False and h.get("refused") is True, h)
    if klipper:
        e, h = await tool("set_home_offset", delta=0.1, save=True)
        check("b3_klipper_set_home_offset_not_storable", h.get("ok") is True and D(h)["persistent"] is False and any("not storable" in w for w in h["warnings"]), h)
        await tool("set_home_offset", delta=-0.1)
    else:
        w0 = det().get("eeprom_writes")
        e, h = await tool("set_home_offset", delta=-0.1, save=True)
        check("b3_marlin_set_home_offset_save_stores_m500", h.get("ok") is True and D(h)["persistent"] is True and "M500" in D(h)["applied"], h)
        await tool("set_home_offset", delta=0.1, save=True)

    # a probe that is not trustworthy refuses to probe (Marlin M851 Z0)
    if marlin:
        e, s = await tool("set_setting", name="probe_offset_z", value=0)
        e, x = await tool("probe_point", x=110, y=110)
        check("b3_marlin_g30_refused_with_m851_z0", x.get("ok") is False and x.get("refused") is True and "M851" in x.get("error", ""), x)
        await tool("set_setting", name="probe_offset_z", value=-1.71)
    else:
        e, st = await tool("steppers", enable=False)
        e, x = await tool("probe_point", x=110, y=110)
        check("b3_klipper_probe_refused_when_not_homed", x.get("ok") is False and x.get("refused") is True and "not homed" in x.get("error", ""), x)
        await home()

    # ---------------------------------------------------------------- a probe that outlives the call is an operation
    await g("FAKE_BED MS=600")
    e, x = await tool("probe_point", x=110, y=110, repeat=6, wait_s=0)
    pj = (D(x).get("operation") or {}).get("job_id")
    check("b3_probe_point_outlives_the_call_as_an_operation", x.get("ok") is True and D(x).get("running") is True and pj, x)
    e, t = await tool("set_temperature", bed=30)
    check("b3_other_tools_refused_while_probing", t.get("ok") is False and t.get("refused") is True and "probe_point" in t.get("error", ""), t)
    st = await status()
    check("b3_status_shows_the_probe_operation", (st.get("operation") or {}).get("kind") == "probe", st.get("operation"))
    o = await wait_op(pj, {"done", "failed"}, 40, "probe operation ends")
    check("b3_operation_result_is_the_tool_result", o["state"] == "done" and o["result"]["ok"] is True and len(o["result"]["data"]["readings"]) == 6, o)
    await g("FAKE_BED MS=0")

    # ---------------------------------------------------------------- five-point against the stored mesh
    e, x = await tool("probe_five_point")
    d = D(x)
    pts = {p["name"]: p for p in d.get("points", [])}
    check("b3_five_point_table", x.get("ok") is True and list(pts) == ["center", "front_left", "front_right", "back_right", "back_left"]
          and pts["front_left"]["probe_xy"] == {"x": 30.0, "y": 30.0} and pts["back_right"]["probe_xy"] == {"x": 190.0, "y": 190.0} and pts["center"]["probe_xy"] == {"x": 110.0, "y": 110.0}
          and all("z_native" in p and "z_logical" in p and "relative" in p for p in pts.values()), x)
    check("b3_five_point_matching_mesh_is_ok", d["mesh_loaded"] is True and d["rebuild"] is False and d["max_abs_drift"] < 0.05 and d["verdict"].startswith("ok") and abs(pts["center"]["relative"]) < 1e-9, d)
    check("b3_five_point_spread", (d["spread"] < 0.3) == d["level"] and d["spread"] > 0, d)
    e, y = await tool("probe_five_point", reference="base")
    check("b3_five_point_reference_base", y.get("ok") is True and D(y)["reference"]["mode"] == "base", y)
    e, y = await tool("probe_five_point", reference=1.5)
    check("b3_five_point_reference_number", y.get("ok") is True and D(y)["reference"]["mode"] == "number" and D(y)["reference"]["native_z"] == 1.5, y)
    await g("FAKE_BED TILT=0.4")
    e, x = await tool("probe_five_point")
    d = D(x)
    check("b3_five_point_tilt_says_rebuild", x.get("ok") is True and d["rebuild"] is True and 0.3 < d["max_abs_drift"] < 0.5 and d["verdict"].startswith("rebuild"), d)
    if marlin:
        e, r = await g("G29")
    else:
        e, r = await g("BED_MESH_CALIBRATE", wait_s=30)
    e, x = await tool("probe_five_point")
    check("b3_five_point_after_rebuild_is_ok", D(x)["rebuild"] is False and D(x)["max_abs_drift"] < 0.05, D(x))
    await g("FAKE_BED TILT=0")
    if marlin:
        await g("G29")
    else:
        await g("BED_MESH_CALIBRATE", wait_s=30)

    # ---------------------------------------------------------------- mesh_get, mesh_clear, leveling
    e, m = await tool("mesh_get")
    md = D(m)
    check("b3_mesh_get_shape", m.get("ok") is True and md["loaded"] is True and md["grid"] == [5, 5] and len(md["matrix"]) == 5 and all(len(r) == 5 for r in md["matrix"])
          and md["z_min"] <= md["z_max"] and abs(md["spread"] - (md["z_max"] - md["z_min"])) < 1e-5 and md["bounds"]["x_min"] == 30.0 and md["bounds"]["x_max"] == 190.0, m)
    if marlin:
        check("b3_marlin_mesh_bounds_are_flagged_as_assumed", md["bounds_source"].startswith("assumed") and any("assumed" in w for w in m["warnings"]), m)
    else:
        check("b3_klipper_mesh_is_in_memory_until_saved", md["saved"] is False and md["profile"] == "default" and md["save_config_pending"] is True and "bed_mesh default" in md["pending"]
              and any("only in klippy's memory" in w for w in m["warnings"]), m)

    e, l = await tool("leveling", enable=False)
    check("b3_leveling_off", l.get("ok") is True and D(l)["enabled"] is False, l)
    e, m = await tool("mesh_get")
    check("b3_leveling_off_visible_in_mesh_get", (D(m)["leveling_on"] is False) if marlin else (D(m)["loaded"] is False), D(m))
    if marlin:
        await home()
        e, m = await tool("mesh_get")
        check("b3_marlin_leveling_comes_back_on_after_g28", D(m)["leveling_on"] is True, D(m))
    else:
        e, l = await tool("leveling", enable=True, profile="nope")
        check("b3_klipper_leveling_unknown_profile_refused", l.get("ok") is False and "no profile" in l.get("error", ""), l)
        e, l = await tool("leveling", enable=True)
        check("b3_klipper_leveling_on_loads_the_profile", l.get("ok") is True and D(l)["enabled"] is True and D(l)["profile"] == "default" and "BED_MESH_PROFILE LOAD=default" in D(l)["applied"], l)
        e, c = await tool("mesh_clear")
        check("b3_klipper_mesh_clear_bed_mesh_clear", c.get("ok") is True and D(c)["cleared"] is True and "BED_MESH_CLEAR" in D(c)["applied"], c)
        e, c = await tool("mesh_clear")
        check("b3_klipper_mesh_clear_when_none_sends_nothing", c.get("ok") is True and D(c)["cleared"] is False, c)
        e, f = await tool("probe_five_point")
        check("b3_five_point_without_a_mesh_has_no_drift", f.get("ok") is True and D(f)["mesh_loaded"] is False and D(f)["rebuild"] is None and "no mesh loaded" in D(f)["verdict"], f)
        e, l = await tool("leveling", enable=True)
        check("b3_klipper_leveling_back_on", l.get("ok") is True and D(l)["enabled"] is True, l)

    # ---------------------------------------------------------------- mesh_set_point, mesh_verify, probe_trigger_scan (Marlin) and what Klipper answers
    if marlin:
        e, s = await tool("mesh_set_point", i=2, j=2, z=0.2)
        check("b3_marlin_mesh_set_point", s.get("ok") is True and abs(D(s)["current"] - 0.2) < 1e-4 and D(s)["applied"] == "M421 I2 J2 Z0.2", s)
        e, s = await tool("mesh_set_point", i=2, j=2, z=0.1, relative=True)
        check("b3_marlin_mesh_set_point_relative", s.get("ok") is True and abs(D(s)["current"] - 0.3) < 1e-4 and "Q0.1" in D(s)["applied"], s)
        e, s = await tool("mesh_set_point", i=2, j=2, z=1.5)
        check("b3_marlin_mesh_set_point_range", s.get("ok") is False and s.get("refused") is True, s)
        e, s = await tool("mesh_set_point", i=5, j=0, z=0.1)
        check("b3_marlin_mesh_set_point_outside_grid", s.get("ok") is False and "outside" in s.get("error", ""), s)
        e, c = await tool("mesh_clear")
        check("b3_marlin_mesh_clear_needs_confirm", c.get("ok") is False and c.get("refused") is True and "confirm" in c.get("error", ""), c)
        e, c = await tool("mesh_clear", confirm=True)
        e, m = await tool("mesh_get")
        check("b3_marlin_mesh_clear_zeros_every_point", c.get("ok") is True and D(c)["points"] == 25 and D(m)["z_min"] == 0 and D(m)["z_max"] == 0, (c, D(m)))
        await g("G29")

        e, v = await tool("mesh_verify")
        vd = D(v)
        check("b3_mesh_verify_passes_on_a_consistent_mesh", v.get("ok") is True and vd["pass"] is True and abs(vd["delta_steps"]) <= 10 and vd["z_steps_actual"] > 4000 and vd["mesh_holds_absolute_heights"] is False, v)
        await g("FAKE_BED MESH_SHIFT=0.5")
        e, v = await tool("mesh_verify")
        check("b3_mesh_verify_fails_on_an_uncorrected_mesh", v.get("ok") is True and D(v)["pass"] is False and abs(D(v)["delta_steps"] - 200) <= 10 and D(v)["verdict"].startswith("FAIL"), v)
        await g("G29")
        e, v = await tool("send_gcode", commands=[f"M421 I{i} J{j} Z3.3" for j in range(5) for i in range(5)])
        e, v = await tool("mesh_verify")
        check("b3_mesh_verify_flags_absolute_heights", D(v)["pass"] is False and D(v)["mesh_holds_absolute_heights"] is True and "absolute" in D(v)["verdict"], v)
        await g("G29")
        await tool("leveling", enable=False)
        e, v = await tool("mesh_verify")
        check("b3_mesh_verify_needs_leveling_on", v.get("ok") is False and "leveling is OFF" in v.get("error", ""), v)
        await tool("leveling", enable=True)

        e, sc = await tool("probe_trigger_scan", x=110, y=110)
        sd = D(sc)
        check("b3_trigger_scan_reproduces_m851", sc.get("ok") is True and abs(sd["trigger_z_logical"] - 1.7) < 0.011 and sd["matches_current_m851"] is True and abs(sd["implied_probe_z_offset"]["marlin_m851_z"] + sd["trigger_z_logical"]) < 1e-6
              and sd["resolution_mm"] == 0.05, sc)
        e, ps = await tool("probe_status")
        e, m = await tool("mesh_get")
        check("b3_trigger_scan_stows_restores_leveling_and_lifts", D(ps)["state"] == "TRIGGERED" and D(m)["leveling_on"] is True and sd["position"]["z"] >= 4.99, (D(ps), D(m).get("leveling_on"), sd.get("position")))
        e, sc = await tool("probe_trigger_scan", x=110, y=110, to_z=3.0)
        e, ps = await tool("probe_status")
        e2, m = await tool("mesh_get")
        check("b3_trigger_scan_failure_still_stows_and_restores", sc.get("ok") is False and "no trigger" in sc.get("error", "") and D(ps)["state"] == "TRIGGERED" and D(m)["leveling_on"] is True, (sc, D(ps)))
        e, sc = await tool("probe_trigger_scan", x=110, y=110, to_z=0.05)
        check("b3_trigger_scan_never_below_0_1", sc.get("ok") is False and sc.get("refused") is True, sc)
        e, sc = await tool("probe_trigger_scan", x=110, y=110, steps=[0.05, 0.5])
        check("b3_trigger_scan_steps_coarse_to_fine", sc.get("ok") is False and "coarse to fine" in sc.get("error", ""), sc)
        e, x = await tool("probe_calibrate", action="status")
        check("b3_marlin_probe_calibrate_unsupported", x.get("supported") is False and "paper_step" in x.get("alternative", ""), x)
    else:
        e, s = await tool("mesh_set_point", i=2, j=2, z=0.2)
        check("b3_klipper_mesh_set_point_unsupported", s.get("supported") is False and "BED_MESH_CALIBRATE" in s.get("alternative", ""), s)
        e, v = await tool("mesh_verify")
        check("b3_klipper_mesh_verify_unsupported", v.get("supported") is False and "probe_five_point" in v.get("alternative", ""), v)
        e, sc = await tool("probe_trigger_scan", x=110, y=110)
        check("b3_klipper_trigger_scan_unsupported", sc.get("supported") is False and "PROBE" in sc.get("alternative", ""), sc)

    # ---------------------------------------------------------------- deploy, stow, status
    e, dp = await tool("probe_deploy")
    e, ps = await tool("probe_status")
    check("b3_probe_deploy_reads_open", dp.get("ok") is True and D(dp)["deployed"] is True and D(ps)["state"] == "open" and any("probe_stow" in w for w in dp["warnings"]),
          (dp, D(ps)))
    e, sp = await tool("probe_stow")
    if marlin:
        check("b3_marlin_probe_stow_reads_triggered", sp.get("ok") is True and D(sp)["probe_state"] == "TRIGGERED" and D(sp)["applied"] == "M402" and "stowed" in D(sp)["meaning"], sp)
    else:
        check("b3_klipper_probe_stow_pin_up", sp.get("ok") is True and D(sp)["applied"] == "BLTOUCH_DEBUG COMMAND=pin_up" and D(sp)["probe_state"] == "open" and not any("reset" in w for w in sp["warnings"]), sp)
        await g("FAKE_PROBE STATE=TRIGGERED")
        e, sp = await tool("probe_stow")
        check("b3_klipper_probe_stow_warns_about_a_pushed_pin", sp.get("ok") is True and any("BLTOUCH_DEBUG COMMAND=reset" in w for w in sp["warnings"]), sp)
        await g("BLTOUCH_DEBUG COMMAND=reset")

    # ---------------------------------------------------------------- paper_step
    e, x = await tool("paper_step", z=0.05)
    check("b3_paper_step_never_below_0_1", x.get("ok") is False and x.get("refused") is True and "0.1" in x.get("error", ""), x)
    e, x = await tool("paper_step", z=-1.5, allow_low_z=True)
    check("b3_paper_step_hard_floor", x.get("ok") is False and x.get("refused") is True, x)
    e, x = await tool("paper_step", x=100, z=0.3)
    check("b3_paper_step_xy_needs_both", x.get("ok") is False and "both" in x.get("error", ""), x)
    e, x = await tool("paper_step", x=100, y=100, z=0.3)
    check("b3_paper_step_lifts_moves_and_descends", x.get("ok") is True and abs(x["data"]["position"]["z"] - 0.3) < 0.01 and abs(x["data"]["position"]["x"] - 100) < 0.01
          and x["data"]["commands"][:2] == ["G90", "G1 X100 Y100 F3000"] and x["data"]["safe"] is True, x)
    e, x = await tool("paper_step", z=0.05, allow_low_z=True)
    check("b3_paper_step_allow_low_z", x.get("ok") is True and abs(x["data"]["position"]["z"] - 0.05) < 0.01, x)
    e, x = await tool("park", z=30)

    # ---------------------------------------------------------------- Klipper: the paper test with klippy's own commands
    if fake_k:
        await home()
        e, x = await tool("probe_calibrate", action="step", delta=-0.1)
        check("b3_probe_calibrate_step_needs_a_manual_probe", x.get("ok") is False and "no manual probe" in x.get("error", ""), x)
        e, x = await tool("probe_calibrate", action="start", x=154, y=115)
        cd = D(x)
        check("b3_probe_calibrate_start", x.get("ok") is True and cd["manual_probe"]["is_active"] is True and abs(cd["trigger_z"] - 1.775) < 0.01 and abs(cd["z_offset_before"] - 1.71) < 1e-6
              and abs(cd["floor_z_native"] - (cd["trigger_z"] - 1.71 + 0.1)) < 1e-6, x)
        e, y = await tool("probe_calibrate", action="start")
        check("b3_probe_calibrate_start_twice_refused", y.get("ok") is False and "already running" in y.get("error", ""), y)
        e, y = await tool("probe_calibrate", action="step", delta=-1.0)
        check("b3_probe_calibrate_step_lowers", y.get("ok") is True and abs(D(y)["z_position"] - (cd["trigger_z"] - 1.0)) < 0.01 and D(y)["applied"] == "TESTZ Z=-1", y)
        e, y = await tool("probe_calibrate", action="step", delta=-1.0)
        check("b3_probe_calibrate_floor_protects_the_bed", y.get("ok") is False and y.get("refused") is True and "floor" in y.get("error", ""), y)
        e, y = await tool("probe_calibrate", action="step", delta=-1.0, allow_low_z=True)
        check("b3_probe_calibrate_allow_low_z_lowers_the_floor", y.get("ok") is True and abs(D(y)["would_set_z_offset"] - 2.0) < 0.02, y)
        e, y = await tool("probe_calibrate", action="accept")
        check("b3_probe_calibrate_accept_queues_the_offset", y.get("ok") is True and abs(D(y)["new_z_offset"] - 2.0) < 0.02 and D(y)["save_config_pending"] is True and any("NOT in printer.cfg" in w for w in y["warnings"]), y)
        e, y = await tool("probe_calibrate", action="status")
        check("b3_probe_calibrate_done_after_accept", D(y)["manual_probe"]["is_active"] is False and D(y)["save_config_pending"] is True, y)
        e, gs = await tool("get_settings")
        check("b3_klipper_old_z_offset_until_saved", abs(D(gs)["probe_offset"]["z"] - 1.71) < 1e-6, D(gs).get("probe_offset"))
        e, sv = await tool("save_settings", confirm=True)
        check("b3_klipper_save_settings_writes_the_new_z_offset_and_mesh", sv.get("ok") is True and D(sv)["restarted"] is True and D(sv)["reconnected"] is True, sv)
        e, gs = await tool("get_settings")
        e, m = await tool("mesh_get")
        check("b3_klipper_saved_offset_and_mesh_after_restart", abs(D(gs)["probe_offset"]["z"] - 2.0) < 0.02 and D(m)["saved"] is True and D(m)["save_config_pending"] is False, (D(gs).get("probe_offset"), D(m).get("saved")))
        await home()
        e, y = await tool("probe_calibrate", action="start", x=154, y=115)
        e, y = await tool("probe_calibrate", action="abort")
        e, z = await tool("probe_calibrate", action="status")
        check("b3_probe_calibrate_abort", y.get("ok") is True and D(y)["aborted"] is True and D(z)["manual_probe"]["is_active"] is False and D(z)["save_config_pending"] is False, (y, z))
    elif klipper:
        pass

    # ---------------------------------------------------------------- during a print job
    c, rs = rest("POST", "/api/print", {"file": env.job_file})
    wait(lambda: (rest("GET", "/api/status")[1].get("job") or {}).get("state") in ("printing", "queued"), 30, "job active b3")
    outs = []
    calls = [("probe_point", {"x": 110, "y": 110}), ("probe_five_point", {}), ("probe_deploy", {}), ("probe_stow", {}), ("paper_step", {"z": 1}), ("set_home_offset", {"delta": 0.1}),
             ("leveling", {"enable": False}), ("mesh_clear", {"confirm": True}), ("probe_calibrate", {"action": "start"}), ("mesh_verify", {}), ("probe_trigger_scan", {"x": 110, "y": 110})]
    for name, a in calls:
        e, x = await tool(name, **a)
        outs.append((name, x.get("ok") is False and (x.get("refused") is True or x.get("supported") is False)))
    check("b3_job_guard_refuses_probing_and_writers", all(o for _, o in outs), outs)
    e, x = await tool("mesh_get")
    check("b3_mesh_get_allowed_during_a_job", x.get("ok") is True, x)
    e, x = await tool("probe_status")
    check("b3_probe_status_during_a_job", (x.get("ok") is False and x.get("refused") is True) if klipper else x.get("ok") is True, x)
    rest("POST", "/api/cancel", {})
    wait(lambda: (rest("GET", "/api/status")[1].get("job") or {}).get("state") not in ("printing", "queued", "pausing", "paused", "cancelling"), 90, "job ended b3")
    await home()

    # ================================================================== the Klipper hold keep-alive ([idle_timeout])
    if marlin:
        e, r = await tool("hold_temperature", bed=40, minutes=0.05, poll_s=1)
        hj = r["data"]["operation"]["job_id"]
        o = await wait_op(hj, {"done", "failed", "cancelled"}, 20, "marlin hold")
        check("b3_marlin_hold_has_no_keepalives", o["state"] == "done" and o["result"]["keepalives"] == 0 and o["result"]["resends"] == 0, o)
        await idle_printer()
        rest("POST", "/api/sim/config", {"profile": "ender3"})
        env.reconnect()
        return

    # the default timeout is far off: no keep-alive in a short soak
    e, r = await tool("hold_temperature", bed=40, minutes=0.05, poll_s=1)
    o = await wait_op(r["data"]["operation"]["job_id"], {"done", "failed", "cancelled"}, 20, "short hold")
    check("b3_klipper_hold_default_timeout_no_keepalive_in_a_short_soak", o["state"] == "done" and o["result"]["keepalives"] == 0, o)
    await idle_printer()

    # control: the fake really cuts the heaters and un-homes after the idle timeout (so the next check is not vacuous)
    await home()
    await g("SET_IDLE_TIMEOUT TIMEOUT=4")
    fired0 = det().get("sim_idle_fired", 0)
    await tool("set_temperature", bed=40)
    await asyncio.sleep(6.5)
    st = await status()
    h, b = targets()
    check("b3_fake_idle_timeout_cuts_heaters_and_unhomes", (b or 0) == 0 and det().get("sim_idle_fired", 0) == fired0 + 1 and st["machine"]["homed"] is False, (h, b, det().get("sim_idle_fired"), st["machine"]["homed"]))

    # the soak: the idle timeout (6 s) is shorter than the soak; the hold keeps it from firing, silently
    await home()
    await g("SET_IDLE_TIMEOUT TIMEOUT=6")
    fired0 = det().get("sim_idle_fired", 0)
    before = {n["queued_at"] for n in notes()}
    e, r = await tool("hold_temperature", hotend=60, bed=40, minutes=0.25, poll_s=30)
    hj = r["data"]["operation"]["job_id"]
    check("b3_klipper_hold_warning_names_the_keepalive", any("keep-alive" in w or "keepalive" in w for w in r["warnings"]) and any("idle_timeout" in w for w in r["warnings"]), r["warnings"])
    drops = 0
    end = time.time() + 12
    while time.time() < end:
        h, b = targets()
        if (h or 0) < 59 or (b or 0) < 39:
            drops += 1
        await asyncio.sleep(0.4)
    o = await wait_op(hj, {"done", "failed", "cancelled"}, 40, "soak ends")
    st = await status()
    res = o.get("result") or {}
    check("b3_klipper_hold_keepalive_beats_the_idle_timeout", o["state"] == "done" and res.get("keepalives", 0) >= 4 and res.get("resends") == 0 and drops == 0
          and det().get("sim_idle_fired", 0) == fired0 and st["machine"]["homed"] is True, (o["state"], res, drops, det().get("sim_idle_fired"), st["machine"]["homed"]))
    kinds = [n for n in notes() if n["queued_at"] not in before]
    check("b3_klipper_keepalives_are_silent_and_counted_in_the_done_message",
          not any(n["kind"] == "soak_trouble" for n in kinds) and any(n["kind"] == "soak_done" and "keep-alives" in n["text"] for n in kinds), [(n["kind"], n["text"][:90]) for n in kinds])
    await idle_printer()

    # a soak running while a mesh is probed: the hold waits, the idle timeout still never fires, the hold finishes afterwards
    await home()
    await g("SET_IDLE_TIMEOUT TIMEOUT=6")
    fired0 = det().get("sim_idle_fired", 0)
    e, r = await tool("hold_temperature", bed=40, minutes=0.2, poll_s=1)
    hj = r["data"]["operation"]["job_id"]
    for _ in range(60):
        if (await op(hj)).get("progress", {}).get("phase") == "soaking":
            break
        await asyncio.sleep(0.4)
    e, mr = await g("BED_MESH_CALIBRATE FAKE_MS=160000", wait_s=1)
    mj = (D(mr).get("operation") or {}).get("job_id")
    check("b3_mesh_starts_during_a_soak", mr.get("ok") is True and D(mr).get("running") is True and mj, mr)
    await asyncio.sleep(2.5)
    ho = await op(hj)
    check("b3_soak_waits_through_the_mesh", ho["state"] == "running" and "firmware command" in str(ho["progress"].get("phase")), ho)
    mo = await wait_op(mj, {"done", "failed"}, 40, "mesh ends")
    ho = await wait_op(hj, {"done", "failed", "cancelled"}, 40, "soak ends after the mesh")
    check("b3_soak_survives_the_mesh_and_the_idle_timeout_never_fires", mo["state"] == "done" and ho["state"] == "done" and ho["result"]["resends"] == 0 and det().get("sim_idle_fired", 0) == fired0
          and ho["result"]["keepalives"] >= 1, (mo["state"], ho))
    await idle_printer()

    # restore the fake
    await g("SET_IDLE_TIMEOUT TIMEOUT=600")
    await g("FAKE_BED TILT=0 NOISE=0.0005 FAIL=0 MS=0")
