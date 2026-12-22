"""MCP batch 6 checks (diagnostics and operations): fan_test, extrude_test, axis_test, driver_status, get_log, service_health, connection,
get_config / set_config, tls_status.

Shared by tools/e2e_fake.py (Marlin fake) and tools/e2e_klipper_fake.py (fake-klipper and sim-klipper): both call `await run(env)` after batch 3.
Same `env` as tools/e2e_batch3.py, plus `env.token` (the API token: the redaction checks look for it in every log and config answer).
The Marlin fake answers M122 like Marlin 2.0.9 with TMC2209 and TMC_DEBUG on its SKR profile (`/api/sim/error` kind `tmc_y_low` makes the Y
driver fail the connection test) and `Unknown command` on its Ender 3 profile. fake-klipper reports four TMC2209 (`FAKE_TMC STEPPER= STATE=error|ot|ok`).
sim-klipper (real klippy, no TMC sections, temperatures stay 0) checks the unsupported driver answer, the fan and axis tests and the refusals, never heating.
"""
import asyncio
import json
import time


async def run(env):
    tool, rest, check, wait = env.tool, env.rest, env.check, env.wait
    flavor = env.flavor
    klipper = flavor != "marlin"
    sim = flavor == "sim-klipper"
    fake_k = flavor == "fake-klipper"
    marlin = not klipper
    token = getattr(env, "token", None)

    def D(r):
        return r.get("data", {}) if isinstance(r, dict) else {}

    def det():
        return rest("GET", "/api/connection")[1].get("details", {})

    def st():
        return rest("GET", "/api/status")[1]

    def no_token(obj):
        return token is None or token not in json.dumps(obj)

    async def op(job_id):
        e, r = await tool("get_operation", job_id=job_id)
        return r["data"]["operation"] if r.get("ok") else {"state": "unknown", "error": r}

    async def finish(r, timeout=120):
        """A tool result, or the result of the operation it handed back."""
        if not (r.get("ok") and D(r).get("running")):
            return r
        jid = D(r)["operation"]["job_id"]
        end = time.time() + timeout
        while time.time() < end:
            o = await op(jid)
            if o["state"] != "running":
                return o.get("result") or {"ok": False, "error": o.get("error"), "state": o["state"]}
            await asyncio.sleep(0.5)
        return {"ok": False, "error": "timeout"}

    async def idle_printer():
        s = (await tool("get_status"))[1]
        for o in ([s.get("operation")] if s.get("operation") else []) + (s.get("watches") or []):
            await tool("cancel_operation", job_id=o["job_id"])
        end = time.time() + 25
        while time.time() < end and (await tool("get_status"))[1].get("operation"):
            await asyncio.sleep(0.4)
        await tool("cooldown")

    names = {t.name for t in (await env.mcp.list_tools()).tools}
    b6 = {"fan_test", "extrude_test", "axis_test", "driver_status", "get_log", "service_health", "connection", "get_config", "set_config", "tls_status"}
    check("b6_tools_listed_with_schemas", b6 <= names, sorted(b6 - names))
    await idle_printer()

    # ================================================================== connection status, service_health
    e, r = await tool("connection")
    check("b6_connection_status_link_up", r.get("ok") and D(r).get("link_up") is True and D(r).get("reason") == "connected" and D(r).get("state") == "connected", r)
    e, r = await tool("service_health")
    d = D(r)
    ids = {s["id"] for s in d.get("symptoms", [])}
    check("b6_service_health_shape", r.get("ok") and isinstance(d.get("response_time_ms", {}).get("this_call"), int) and d.get("http", {}).get("requests", 0) > 0
          and {"slow_responses_about_20s", "recent_usb_failures", "slow_printer_link", "recent_app_restart"} <= ids and d.get("uptime_s", 0) > 0
          and d.get("status") in ("ok", "degraded") and "tailscale" in d.get("network", {}), r)
    check("b6_service_health_measures_a_printer_round_trip", isinstance(d.get("response_time_ms", {}).get("printer_round_trip"), int), d.get("response_time_ms"))
    check("b6_service_health_no_secret", no_token(r), "token in service_health")

    # ================================================================== get_log and its redaction
    e, r = await tool("get_log", since=3600, limit=50)
    check("b6_get_log_returns_lines", r.get("ok") and isinstance(D(r).get("lines"), list) and D(r).get("shown", 0) <= 50 and len(D(r)["lines"]) > 0, str(r)[:400])
    check("b6_get_log_reads_this_process_logcat", "logcat (this process)" in D(r).get("sources", []), D(r).get("sources"))
    e, r = await tool("get_log", level="error", since=3600)
    check("b6_get_log_level_filter", r.get("ok") and all(x["level"] in ("E", "F", "A") for x in D(r).get("lines", [])), [x["level"] for x in D(r).get("lines", [])][:20])
    e, r = await tool("get_log", level="loud")
    check("b6_get_log_bad_level_refused", r.get("ok") is False, r)
    if token:
        c, _ = rest("POST", "/api/files/bad.." + token + "-probe", {})
        e, r = await tool("get_log", grep="bad file name", since=120)
        lines = D(r).get("lines", [])
        check("b6_get_log_http_error_recorded_and_token_redacted", c == 400 and r.get("ok") and lines and no_token(r) and "<redacted>" in json.dumps(lines), (c, str(r)[:500]))
        e, r = await tool("get_log", since=3600, limit=500)
        check("b6_get_log_never_contains_the_api_token", r.get("ok") and no_token(r), "token found in get_log")
    e, r = await tool("get_log", grep="HEARTBEAT", since=3600)
    check("b6_get_log_grep_heartbeat", r.get("ok") and all("heartbeat" in (x["msg"] + x["tag"]).lower() for x in D(r).get("lines", [])), str(r)[:300])
    e, r = await tool("get_log", source="klippy", limit=5)
    if marlin:
        check("b6_get_log_klippy_unsupported_on_marlin", r.get("supported") is False, r)
    elif sim:
        check("b6_get_log_klippy_tail_on_sim", r.get("ok") and len(D(r).get("lines", [])) > 0, str(r)[:300])
    else:
        check("b6_get_log_klippy_fake_has_no_file", r.get("ok") and D(r).get("lines") == [], r)

    # ================================================================== get_config / set_config / tls_status
    e, r = await tool("get_config")
    s = D(r).get("settings", {})
    check("b6_get_config_allow_list_no_secrets", r.get("ok") and s.get("api_token_set") is True and "api_token" not in s and "telegram_token" not in s
          and "godaddy_credentials" not in s and "telegram_chat_id" not in s and no_token(r) and "keep_awake" in D(r).get("settable", []), str(r)[:400])
    e, r = await tool("get_config", key="real_safety_lock")
    check("b6_get_config_one_key_not_settable", r.get("ok") and D(r).get("settable") is False and D(r).get("why_not"), r)
    e, r = await tool("get_config", key="api_token")
    check("b6_get_config_secret_key_refused", r.get("ok") is False and no_token(r), r)
    refused = []
    for k, v in [("real_safety_lock", False), ("nozzle_max_c", 300), ("api_token", "x"), ("telegram_token", "x"), ("backend", "fake"), ("restrict_to_tailnet", True), ("godaddy_credentials", "a:b")]:
        e, x = await tool("set_config", key=k, value=v)
        refused.append((k, x.get("ok") is False and x.get("refused") is True))
    check("b6_set_config_refuses_safety_and_secret_keys", all(o for _, o in refused), refused)
    before = s.get("idle_shutdown_s")
    e, r = await tool("set_config", key="idle_shutdown_s", value=(before or 300) + 7)
    after = rest("GET", "/api/config")[1].get("idle_shutdown_s")
    check("b6_set_config_applies_an_allowed_key", r.get("ok") and D(r).get("previous") == before and D(r).get("current") == (before or 300) + 7 and after == (before or 300) + 7, (r, after))
    await tool("set_config", key="idle_shutdown_s", value=before or 300)
    e, r = await tool("set_config", key="notify_disconnect", value="bogus")
    check("b6_set_config_validates_the_value", r.get("ok") is False and rest("GET", "/api/config")[1]["notifications"]["notify_disconnect"] != "bogus", r)
    e, r = await tool("tls_status")
    check("b6_tls_status", r.get("ok") and "summary" in D(r) and "acme_email" not in D(r) and "days_left" in D(r) and "enabled" in D(r) and no_token(r), str(r)[:400])

    # ================================================================== driver_status
    if marlin:
        rest("POST", "/api/sim/config", {"profile": "skr"})
        env.reconnect()
        e, r = await tool("driver_status")
        dr = {x["axis"]: x for x in D(r).get("drivers", [])}
        check("b6_marlin_driver_status_parses_m122", r.get("ok") and set(dr) == {"x", "y", "z", "e"} and D(r).get("all_ok") is True
              and dr["x"]["current_ma"] == 580 and dr["e"]["current_ma"] == 650 and dr["x"]["mode"] == "stealthchop" and dr["e"]["mode"] == "spreadcycle"
              and dr["x"]["microsteps"] == 16 and dr["x"]["connection"] == "ok" and dr["x"]["errors"] == [], str(r)[:600])
        rest("POST", "/api/sim/error", {"kind": "tmc_y_low"})
        e, r = await tool("driver_status")
        dr = {x["axis"]: x for x in D(r).get("drivers", [])}
        check("b6_marlin_driver_status_connection_failure", r.get("ok") and D(r).get("all_ok") is False and dr.get("y", {}).get("connection") == "error"
              and "LOW" in str(dr["y"].get("connection_detail")) and dr["x"]["ok"] is True and "PROBLEM" in D(r).get("summary", ""), str(r)[:600])
        rest("POST", "/api/sim/error", {"kind": "tmc_ok"})
        rest("POST", "/api/sim/config", {"profile": "ender3"})
        env.reconnect()
        e, r = await tool("driver_status")
        e, r2 = await tool("driver_status")
        check("b6_marlin_driver_status_unsupported_without_tmc", r.get("supported") is False and r.get("needs") == "command:M122" and r2.get("supported") is False, (r, r2))
    elif fake_k:
        e, r = await tool("driver_status")
        dr = {x["axis"]: x for x in D(r).get("drivers", [])}
        check("b6_klipper_driver_status_from_klippy_objects", r.get("ok") and set(dr) == {"x", "y", "z", "e"} and D(r).get("all_ok") is True
              and dr["x"]["current_ma"] == 580 and dr["x"]["mode"] == "stealthchop" and dr["e"]["mode"] == "spreadcycle" and dr["x"]["chip"] == "tmc2209", str(r)[:600])
        await tool("send_gcode", command="FAKE_TMC STEPPER=stepper_y STATE=error")
        await tool("send_gcode", command="FAKE_TMC STEPPER=extruder STATE=ot")
        e, r = await tool("driver_status")
        dr = {x["axis"]: x for x in D(r).get("drivers", [])}
        check("b6_klipper_driver_status_uart_error_and_overtemp", r.get("ok") and D(r).get("all_ok") is False and dr["y"]["connection"] == "error"
              and "Unable to read tmc uart" in str(dr["y"]["connection_detail"]) and dr["e"]["errors"] == ["ot"] and dr["x"]["ok"] is True, str(r)[:600])
        await tool("send_gcode", command="FAKE_TMC STEPPER=stepper_y STATE=ok")
        await tool("send_gcode", command="FAKE_TMC STEPPER=extruder STATE=ok")
    else:
        e, r = await tool("driver_status")
        check("b6_sim_driver_status_unsupported_without_tmc_sections", r.get("supported") is False and r.get("alternative"), r)

    # ================================================================== fan_test
    fan0 = det().get("sim_fan")
    e, r = await tool("fan_test", seconds=1)
    tested = D(r).get("tested", [])
    check("b6_fan_test_spins_and_restores", r.get("ok") and tested and tested[0]["on"] == "M106 S255" and tested[0]["restored"] in ("M107", "M106 S%d" % (fan0 or 0))
          and "which fans" in D(r).get("prompt", "") and (sim or det().get("sim_fan") == fan0), str(r)[:500])
    if klipper:
        auto = D(r).get("automatic", [])
        check("b6_klipper_fan_test_lists_the_automatic_fans", any("extruder" in a["rule"] for a in auto) and all("reported_speed" in a for a in auto)
              and "klippy reports speed" in D(r).get("prompt", ""), auto)
    e, r = await tool("fan_test", seconds=20)
    check("b6_fan_test_seconds_range", r.get("ok") is False, r)

    # ================================================================== axis_test
    await tool("home")
    await tool("move", z=10)
    e, r = await tool("axis_test", axis="x", mm=10)
    check("b6_axis_test_jogs_and_returns", r.get("ok") and D(r).get("returned") is True and abs(D(r).get("moved_mm", 0) - 10) < 0.05 and D(r).get("commands"), str(r)[:500])
    e, r = await tool("axis_test", axis="z", mm=-30)
    check("b6_axis_test_never_below_min_z", r.get("ok") is False and r.get("refused") is True, r)
    e, r = await tool("axis_test", axis="q")
    check("b6_axis_test_bad_axis", r.get("ok") is False, r)
    if klipper:
        await tool("steppers", enable=False)
        e, r = await tool("axis_test", axis="y", mm=5)
        check("b6_klipper_axis_test_refused_unhomed", r.get("ok") is False and "home" in r.get("error", ""), r)
        await tool("home")
        await tool("move", z=10)

    # ================================================================== extrude_test
    e, r = await tool("extrude_test", mm=5, temp=150)
    check("b6_extrude_test_refuses_below_min_temp", r.get("ok") is False and r.get("refused") is True and "minimum extrusion" in r.get("error", ""), r)
    e, r = await tool("extrude_test", mm=80)
    check("b6_extrude_test_mm_range", r.get("ok") is False, r)
    await tool("move", z=0.5)
    e, r = await tool("extrude_test", mm=5, temp=200)
    check("b6_extrude_test_refuses_nozzle_on_the_bed", r.get("ok") is False and r.get("refused") is True and "lift" in r.get("error", "") and (st()["temps"].get("hotend_target") or 0) == 0, r)
    await tool("move", z=10)
    if not sim:
        e0 = det().get("sim_e" if marlin else "sim_extruded_mm") or 0
        e, r = await tool("extrude_test", mm=5, temp=200, speed=5, wait_s=60)
        r = await finish(r)
        e1 = det().get("sim_e" if marlin else "sim_extruded_mm") or 0
        check("b6_extrude_test_heats_extrudes_and_restores", r.get("ok") and D(r).get("extruded_mm") == 5 and D(r).get("heated") is True and D(r).get("restored_target") == 0
              and abs((e1 - e0) - 5) < 0.01 and (st()["temps"].get("hotend_target") or 0) == 0 and "G1 E5 F300" in D(r).get("commands", []), (str(r)[:500], e0, e1))
        e, r = await tool("extrude_test", mm=2, temp=200, keep_hot=True, wait_s=60)
        r = await finish(r)
        check("b6_extrude_test_keep_hot", r.get("ok") and D(r).get("restored_target") is None and abs((st()["temps"].get("hotend_target") or 0) - 200) < 0.5, str(r)[:400])
        await tool("cooldown")

    # ================================================================== the job guard
    if not sim:
        c, rs = rest("POST", "/api/print", {"file": env.job_file})
        wait(lambda: st().get("job", {}).get("state") in ("printing", "queued"), 30, "job started b6")
        outs = []
        for name, a in [("fan_test", {"seconds": 1}), ("extrude_test", {"mm": 2, "temp": 200}), ("axis_test", {"axis": "x", "mm": 5}),
                        ("connection", {"action": "reset_board", "confirm": True}), ("connection", {"action": "disconnect"})]:
            e, x = await tool(name, **a)
            outs.append((name, a.get("action"), x.get("ok") is False and x.get("refused") is True))
        check("b6_job_guard_refuses_tests_reset_and_disconnect", all(o for *_, o in outs), outs)
        e, x = await tool("driver_status")
        if marlin:
            check("b6_marlin_driver_status_unsupported_or_refused_during_job", x.get("ok") is False, x)
        else:
            check("b6_klipper_driver_status_works_during_job", x.get("ok") is True, str(x)[:300])
        e, x = await tool("service_health")
        check("b6_service_health_during_job", x.get("ok") is True, str(x)[:300])
        rest("POST", "/api/cancel", {})
        wait(lambda: st().get("job", {}).get("state") not in ("printing", "queued", "pausing", "paused", "cancelling", "resuming"), 60, "job ended b6")
        await idle_printer()

    # ================================================================== connection: disconnect, a lost link, reset_board
    e, r = await tool("connection", action="disconnect")
    check("b6_connection_disconnect", r.get("ok") and D(r).get("link_up") is False and "on purpose" in D(r).get("reason", ""), r)
    e, r = await tool("connection", action="status")
    check("b6_connection_status_when_disconnected_says_what_to_check", r.get("ok") and D(r).get("link_up") is False and D(r).get("check"), r)
    e, r = await tool("connection", action="connect")
    check("b6_connection_connect", r.get("ok") and D(r).get("link_up") is True, r)
    e, r = await tool("connection", action="connect")
    check("b6_connection_connect_when_up_does_nothing", r.get("ok") and "already connected" in D(r).get("note", ""), r)
    if not sim:
        rest("POST", "/api/sim/error", {"kind": "disconnect"})
        wait(lambda: st()["connection"]["state"] != "connected", 15, "link down b6")
        e, r = await tool("connection")
        e, h = await tool("service_health")
        e, lg = await tool("get_log", grep="usb", since=120)
        check("b6_lost_link_reported_by_connection_health_and_log", D(r).get("link_up") is False and ("dropped" in D(r).get("reason", "") or "lost" in D(r).get("reason", ""))
              and len(D(h).get("usb_errors", [])) >= 1 and D(lg).get("last_usb_failure") and D(lg).get("matched", 0) >= 1, (D(r).get("reason"), D(h).get("usb_errors"), str(lg)[:300]))
        e, r = await tool("connection", action="connect")
        check("b6_connection_reconnects_after_a_lost_link", r.get("ok") and D(r).get("link_up") is True, r)
    e, r = await tool("connection", action="reset_board")
    check("b6_reset_board_needs_confirm", r.get("ok") is False and r.get("refused") is True and "confirm" in r.get("error", ""), r)
    e, r = await tool("connection", action="bogus")
    check("b6_connection_bad_action", r.get("ok") is False, r)
    # integration (batches 5-7): like restore_settings / reboot_board, reset_board refuses while a watcher (hold, wait) runs
    e, w = await tool("wait_for", seconds=60, wait_s=0)
    wj = (D(w).get("operation") or {}).get("job_id")
    e, r = await tool("connection", action="reset_board", confirm=True)
    check("b6_reset_board_refused_while_a_wait_runs", r.get("ok") is False and r.get("refused") is True and "cancel_operation" in r.get("error", ""), r)
    if wj:
        await tool("cancel_operation", job_id=wj)
    boots = det().get("sim_boot_count")
    e, r = await tool("connection", action="reset_board", confirm=True)
    if marlin:
        check("b6_marlin_reset_board_dtr_pulse", r.get("ok") and D(r).get("method") == "DTR pulse" and det().get("sim_boot_count") == (boots or 0) + 1, (r, det().get("sim_boot_count")))
    else:
        check("b6_klipper_reset_board_firmware_restart_and_reconnect", r.get("ok") and D(r).get("method") == "FIRMWARE_RESTART" and D(r).get("reconnected") is True
              and D(r).get("klippy_state") == "ready" and D(r).get("link_up") is True, r)
    e, lg = await tool("get_log", grep="reset_board", since=120)
    check("b6_reset_board_in_the_log", lg.get("ok") and D(lg).get("matched", 0) >= 1, str(lg)[:300])
    wait(lambda: st()["connection"]["state"] == "connected", 30, "connected after b6")
    await asyncio.sleep(1.0)
    await idle_printer()
