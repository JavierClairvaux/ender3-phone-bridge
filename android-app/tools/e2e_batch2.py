"""MCP batch 2 checks (async operations, hold_temperature, wait_for, notifications, disconnect notices, phone alerts).

Shared by tools/e2e_fake.py (Marlin fake) and tools/e2e_klipper_fake.py (fake-klipper and sim-klipper): both call
`await run(env)` once the app is connected to the backend under test. Messages are read from the app's own notification log
(GET /api/notifications: kind, text, result), which records every message whether or not a Telegram server is configured, so
the checks do not depend on a fake Telegram being up. Durations are short (seconds): the settings `disconnect_*_s` are
seconds on purpose, and `hold_temperature` takes fractions of a minute.

`env` is a namespace with: mcp (ClientSession), tool(name, **args) -> (is_error, parsed), rest(method, path, body) -> (code, json),
check(name, cond, detail), wait(pred, timeout, what), flavor ("marlin" | "fake-klipper" | "sim-klipper"), reconnect() (disconnect and connect the
backend under test again), job_file (a long G-code file that keeps a job active), adb (emulator serial or None) and telegram_configured (bool).
"""
import asyncio
import subprocess
import time


async def run(env):
    tool, rest, check, wait = env.tool, env.rest, env.check, env.wait
    flavor = env.flavor
    klipper = flavor != "marlin"
    sim = flavor == "sim-klipper"          # real klippy against its fake MCU: no heat (temperatures stay 0)
    fake_k = flavor == "fake-klipper"
    heats = not sim

    def cfg(**kw):
        return rest("POST", "/api/config", kw)

    seen = set()

    def notes():
        return rest("GET", "/api/notifications")[1].get("notifications", [])

    def key(n):
        return (n["queued_at"], n["kind"], n["text"])

    def mark():
        seen.update(key(n) for n in notes())

    def new(kind=None, contains=None):
        return [n for n in notes() if key(n) not in seen and (kind is None or n["kind"] == kind) and (contains is None or contains in n["text"])]

    def loud():
        """New messages that were really queued for Telegram (not the silent log entries)."""
        return [n for n in new() if not n.get("result", "").startswith("silent")]

    def sim_cfg(**kw):
        rest("POST", "/api/sim/config", kw)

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
            await asyncio.sleep(0.4)
        raise TimeoutError(f"{what}: {o.get('state')} {str(o)[:200]}")

    async def idle_printer():
        """No operation, heaters off."""
        st = await status()
        for o in ([st.get("operation")] if st.get("operation") else []) + (st.get("watches") or []):
            await tool("cancel_operation", job_id=o["job_id"])
        end = time.time() + 25
        while time.time() < end and (await status()).get("operation"):
            await asyncio.sleep(0.4)
        await tool("cooldown")

    def targets():
        t = rest("GET", "/api/status")[1]["temps"]
        return t.get("hotend_target"), t.get("bed_target")

    # ------------------------------------------------------------------ tools exist
    names = {t.name for t in (await env.mcp.list_tools()).tools}
    check("b2_tools_registered", {"get_operation", "cancel_operation", "hold_temperature", "wait_for", "notify", "schedule_notification"} <= names, sorted(names))
    await idle_printer()
    sim_cfg(time_scale=1, line_delay_ms=5)
    cfg(notify_on_soak=True, notify_disconnect="active_only", phone_alerts=False, disconnect_debounce_s=2, disconnect_idle_notice_s=6, disconnect_followup_s=3)
    st = await status()
    check("b2_status_has_operation_keys", "operation" in st and "watches" in st and st["operation"] is None, {k: st.get(k) for k in ("operation", "watches")})

    # ------------------------------------------------------------------ async G-code: no request is held, others are refused with a message
    if sim:
        # klippy against the fake MCU has no real time: G4/M400 return at once and nothing blocks, so only the registration of a slow-listed command is checked here
        e, r = await tool("send_gcode", command="G28")
        c, ro = rest("GET", "/api/operations")
        check("b2_sim_slow_listed_command_recorded_as_operation", r.get("ok") is True and any(x["kind"] == "gcode" and x["state"] == "done" and "G28" in x["title"] for x in ro["recent"]), (r, ro))
        check("b2_sim_status_has_no_stuck_operation", (await status()).get("operation") is None)
    else:
        slow_cmds = ["G4 P4000", "M400"] if sim else ["G4 P5000"]       # klippy's G4 only queues the dwell: M400 is what blocks
        t0 = time.time()
        e, r = await tool("send_gcode", commands=slow_cmds, wait_s=1)
        took = time.time() - t0
        jid = (r.get("data", {}).get("operation") or {}).get("job_id")
        check("b2_slow_gcode_returns_operation", r.get("ok") is True and r["data"].get("running") is True and jid and took < 6, (took, r))
        st = await status()
        check("b2_status_shows_operation", (st.get("operation") or {}).get("job_id") == jid and st["operation"]["state"] == "running" and st["operation"]["kind"] == "gcode", st.get("operation"))
        t0 = time.time()
        e, ct = await tool("check_temps")
        check("b2_reads_do_not_hang_during_op", time.time() - t0 < 5 and not e, (time.time() - t0, ct))
        e, r1 = await tool("set_temperature", hotend=40)
        check("b2_other_tool_refused_with_message", r1.get("ok") is False and r1.get("refused") is True and jid in r1.get("error", "") and "owns the printer" in r1.get("error", ""), r1)
        e, r2 = await tool("send_gcode", command="M105")
        res = (r2.get("data") or {}).get("results") or [r2]
        check("b2_send_gcode_refused_during_op", r2.get("ok") is False and jid in str(res), r2)
        c, rj = rest("POST", "/api/home", {})
        check("b2_rest_home_409_names_operation", c == 409 and jid in rj.get("error", ""), (c, rj))
        c, rj = rest("POST", "/api/gcode", {"command": "G4 P100"})
        check("b2_rest_gcode_409_names_operation", c == 409 and jid in rj.get("error", ""), (c, rj))
        e, r3 = await tool("send_gcode", commands=slow_cmds, wait_s=1)
        check("b2_second_slow_start_refused", r3.get("ok") is False and r3.get("refused") is True and jid in r3.get("error", ""), r3)
        e, go = await tool("get_operation", job_id=jid)
        o = go["data"]["operation"]
        check("b2_get_operation_running", go["ok"] and o["state"] == "running" and o["elapsed_s"] >= 0 and "progress" in o, o)
        c, ro = rest("GET", "/api/operations")
        check("b2_rest_operations_lists_active", c == 200 and any(x["job_id"] == jid for x in ro["active"]), ro)
        o = await wait_op(jid, {"done", "failed", "cancelled"}, 40, "slow op ends")
        check("b2_op_done_with_result", o["state"] == "done" and (o["result"] or {}).get("ok") is True and o["result"]["data"]["results"][0]["ok"], o)
        e, r4 = await tool("set_temperature", hotend=0)
        check("b2_tools_work_again_after_op", r4.get("ok") is True, r4)

        # REST: a slow command answers 202 with the operation instead of holding the request into a 409
        t0 = time.time()
        c, r = rest("POST", "/api/gcode", {"command": "M400" if sim else "G4 P5000", "wait_s": 1})
        if sim:       # G4 returns at once on klippy; M400 right after it waits for the dwell
            c0, r0 = rest("POST", "/api/gcode", {"command": "G4 P4000"})
            t0 = time.time(); c, r = rest("POST", "/api/gcode", {"command": "M400", "wait_s": 1})
        check("b2_rest_gcode_slow_is_202_operation", c == 202 and r.get("running") is True and r["operation"]["job_id"] and time.time() - t0 < 6, (c, r))
        rid = (r.get("operation") or {}).get("job_id")
        if rid:
            o = await wait_op(rid, {"done", "failed", "cancelled"}, 40, "rest op ends")
            c, ro = rest("GET", f"/api/operations/{rid}")
            check("b2_rest_operation_done", o["state"] == "done" and c == 200 and ro["state"] == "done" and ro["output"] is not None, ro)
        c, rf = rest("POST", "/api/gcode", {"command": "M105"})
        check("b2_rest_fast_gcode_unchanged", c == 200 and rf.get("command") == "M105" and any("T" in l for l in rf.get("reply", [])), (c, rf))

        if not sim:
            # a command that is not on the known-slow list is adopted when it outlives the call
            e, r = await tool("send_gcode", command="FAKE_SLOW MS=5000", wait_s=1)
            aj = (r.get("data", {}).get("operation") or {}).get("job_id")
            check("b2_unlisted_slow_command_adopted", r.get("ok") is True and r["data"].get("running") is True and aj, r)
            st = await status()
            check("b2_adopted_op_in_status", (st.get("operation") or {}).get("job_id") == aj, st.get("operation"))
            e, r1 = await tool("set_temperature", hotend=40)
            check("b2_adopted_op_refuses_others", r1.get("ok") is False and aj in r1.get("error", ""), r1)
            o = await wait_op(aj, {"done", "failed"}, 40, "adopted op ends")
            check("b2_adopted_op_done", o["state"] == "done", o)

        # cancel: a firmware command cannot be interrupted; it ends by itself, then heaters go off
        if heats:
            await tool("set_temperature", hotend=60)
        e, r = await tool("send_gcode", commands=slow_cmds, wait_s=1)
        cj = r["data"]["operation"]["job_id"]
        e, cr = await tool("cancel_operation", job_id=cj)
        check("b2_cancel_gcode_says_cannot_interrupt", cr.get("ok") is True and cr["data"].get("cancel") == "requested" and any("cannot be interrupted" in w for w in cr.get("warnings", [])), cr)
        o = await wait_op(cj, {"cancelled", "done", "failed"}, 40, "cancelled gcode op ends")
        check("b2_cancelled_gcode_op_state", o["state"] == "cancelled", o)
        h, b = None, None
        try:
            wait(lambda: targets() == (0, 0) or targets() == (0.0, 0.0), 15, "heaters off after cancel")
            h, b = targets()
        except TimeoutError:
            h, b = targets()
        check("b2_cancel_gcode_turns_heaters_off", (h or 0) == 0 and (b or 0) == 0, (h, b))
        e, cr = await tool("cancel_operation", job_id=cj)
        check("b2_cancel_ended_op_is_a_no_op", cr.get("ok") is True and cr["data"].get("already_ended") is True, cr)
        e, nf = await tool("get_operation", job_id="deadbeef")
        check("b2_unknown_job_id_clear_error", nf.get("ok") is False and "no operation" in nf.get("error", ""), nf)

    if fake_k:
        # Klipper's own long commands, and a klippy restart inside an operation
        await tool("home")
        e, r = await tool("send_gcode", command="BED_MESH_CALIBRATE FAKE_MS=4000", wait_s=1)
        bj = (r.get("data", {}).get("operation") or {}).get("job_id")
        check("b2_bed_mesh_calibrate_is_async", r.get("ok") is True and r["data"].get("running") is True and bj, r)
        o = await wait_op(bj, {"done", "failed"}, 40, "mesh op ends")
        check("b2_bed_mesh_calibrate_output_and_done", o["state"] == "done" and any("probe at" in l for l in o["output"]), o)
        e, r = await tool("send_gcode", command="PID_CALIBRATE HEATER=extruder TARGET=200 FAKE_MS=4000", wait_s=1)
        pj = (r.get("data", {}).get("operation") or {}).get("job_id")
        check("b2_pid_calibrate_is_async", r.get("ok") is True and r["data"].get("running") is True and pj, r)
        o = await wait_op(pj, {"done", "failed"}, 40, "pid op ends")
        check("b2_pid_calibrate_done", o["state"] == "done" and any("sample:" in l for l in o["output"]), o)
        # SAVE_CONFIG inside a long list: planned restart, the operation ends done with the restart noted, no error or link notice
        mark()
        e, r = await tool("send_gcode", commands=["FAKE_PENDING", "G4 P3000", "SAVE_CONFIG"], confirm=True, wait_s=1)
        sj = (r.get("data", {}).get("operation") or {}).get("job_id")
        o = await wait_op(sj, {"done", "failed", "cancelled"}, 60, "save_config op ends") if sj else {}
        rr = ((o.get("result") or {}).get("data") or {}).get("results", [{}, {}, {}])[-1]
        check("b2_save_config_in_operation_ends_with_restart", o.get("state") == "done" and rr.get("restarted") is True and rr.get("reconnected") is True, o)
        time.sleep(2)
        kinds = [n["kind"] for n in new()]
        check("b2_planned_restart_no_disconnect_notice", "klipper_restart" in kinds and not any(k in kinds for k in ("link_lost", "link_lost_idle", "printer_error")), kinds)
        # klippy restarted by something else while a long command runs: the operation fails with the reason
        await tool("home")
        mark()
        e, r = await tool("send_gcode", command="G4 P8000", wait_s=1)
        kj = r["data"]["operation"]["job_id"]
        rest("POST", "/api/sim/error", {"kind": "klippy_restart"})
        o = await wait_op(kj, {"failed", "cancelled", "done"}, 20, "op fails on klippy restart")
        check("b2_klippy_restart_ends_op_failed_with_reason", o["state"] == "failed" and ("Disconnect" in str(o) or "klippy" in str(o).lower()), o)
        m = wait(lambda: new("link_lost"), 15, "link lost notice for an active op")
        check("b2_klippy_restart_while_busy_notifies", "PRINTER LINK LOST" in m[0]["text"], m[0]["text"])
        env.reconnect()
        await idle_printer()
    elif not klipper:
        # the link drops during a long command: the operation fails with the reason (and the printer can reconnect afterwards)
        e, r = await tool("send_gcode", command="G4 P8000", wait_s=1)
        dj = r["data"]["operation"]["job_id"]
        rest("POST", "/api/sim/error", {"kind": "disconnect"})
        o = await wait_op(dj, {"failed", "cancelled", "done"}, 20, "op fails on link loss")
        check("b2_link_loss_ends_op_failed_with_reason", o["state"] == "failed" and ("lost" in str(o.get("error", "")).lower() or "usb" in str(o.get("error", "")).lower()), o)
        env.reconnect()
        await idle_printer()
    sim_cfg(time_scale=20, line_delay_ms=5)

    # ------------------------------------------------------------------ hold_temperature
    await idle_printer()
    e, r = await tool("hold_temperature", hotend=400, minutes=1)
    check("b2_hold_over_limit_refused_no_op", r.get("ok") is False and (await status()).get("operation") is None, r)
    e, r = await tool("hold_temperature", minutes=1)
    check("b2_hold_needs_a_target", r.get("ok") is False, r)
    if heats:
        mark()
        e, r = await tool("hold_temperature", hotend=60, bed=40, minutes=0.1, poll_s=1)
        hj = (r.get("data", {}).get("operation") or {}).get("job_id")
        cut = r.get("data", {}).get("heater_cutoff_if_host_lost", {})
        check("b2_hold_starts_and_returns_job_id", r.get("ok") is True and hj and r["data"]["operation"]["state"] == "running" and r["data"]["operation"]["kind"] == "hold_temperature", r)
        if klipper:
            check("b2_hold_reports_klipper_cutoff_no_countdown", cut.get("mechanism") == "mcu_heater_max_duration" and cut.get("max_duration_s") is not None and "no countdown" in cut.get("note", ""), cut)
        else:
            check("b2_hold_reports_marlin_cutoff_none_armed", cut.get("mechanism") == "none" and cut.get("armed") is False, cut)
        # a hold does not own the printer: fan, reads and the rest keep working
        e, r1 = await tool("fan", speed=50)
        check("b2_hold_does_not_block_fan", r1.get("ok") is True, r1)
        e, r1 = await tool("send_gcode", command="M105")
        check("b2_hold_allows_read_only_gcode", r1.get("ok") is True, r1)
        e, r1 = await tool("send_gcode", command="G4 P10")
        check("b2_hold_allows_other_gcode", r1.get("ok") is True, r1)
        await tool("fan", speed=0)
        st = await status()
        check("b2_hold_shown_in_status_as_watcher", (st.get("operation") or {}).get("job_id") == hj and st["operation"]["exclusive"] is False, st.get("operation"))
        o = await wait_op(hj, {"done", "failed", "cancelled"}, 60, "hold ends")
        check("b2_hold_done", o["state"] == "done" and o["result"]["resends"] == 0 and o["result"]["held_s"] >= 5, o)
        m = wait(lambda: new("soak_done"), 20, "soak done message")
        check("b2_hold_done_message", "Soak done: 0.1 min at bed 40 / nozzle 60 C" in m[0]["text"] and "0 target re-sends" in m[0]["text"] and "Heaters are still on." in m[0]["text"], m[0]["text"])
        h, b = targets()
        check("b2_hold_leaves_heaters_on", h == 60 and b == 40, (h, b))

        # a target that drops (set to 0 by hand) is re-sent, with a message
        mark()
        e, r = await tool("hold_temperature", hotend=60, minutes=0.25, poll_s=1)
        dj = r["data"]["operation"]["job_id"]
        for _ in range(60):          # until it is at temperature and soaking
            if (await op(dj)).get("progress", {}).get("phase") == "soaking":
                break
            await asyncio.sleep(0.5)
        await asyncio.sleep(2)
        rest("POST", "/api/sim/error", {"kind": "drop_targets"})
        m = wait(lambda: new("soak_trouble", "re-sent"), 20, "re-send message")
        check("b2_hold_resends_dropped_target_and_says_so", "nozzle target is 0 instead of 60" in m[0]["text"] and "Heaters are still on." in m[0]["text"], m[0]["text"])
        o = await wait_op(dj, {"done", "failed", "cancelled"}, 60, "hold with drop ends")
        check("b2_hold_survives_drop", o["state"] == "done" and o["result"]["resends"] >= 1, o)
        h, b = targets()
        check("b2_hold_target_restored", h == 60, (h, b))

        # a heater command from anyone else ends the hold for that heater and is never fought: turn up, then down
        mark()
        e, r = await tool("hold_temperature", hotend=60, bed=40, minutes=5, poll_s=1)
        uj = r["data"]["operation"]["job_id"]
        await asyncio.sleep(1.5)
        e, r1 = await tool("set_temperature", hotend=70)
        check("b2_set_temperature_allowed_during_hold", r1.get("ok") is True, r1)
        o = await wait_op(uj, {"cancelled", "done", "failed"}, 15, "hold superseded")
        check("b2_hold_superseded_by_set_temperature", o["state"] == "cancelled" and o["result"].get("superseded") is True and "nozzle target was changed" in str(o["reason"]) and "M104" in str(o["reason"]), o)
        m = wait(lambda: new("soak_superseded"), 10, "superseded message")
        check("b2_hold_superseded_message", "Soak ended early" in m[0]["text"] and "as that command left them" in m[0]["text"], m[0]["text"])
        time.sleep(2.5)
        h, b = targets()
        check("b2_hold_did_not_fight_the_new_target", h == 70 and b == 40, (h, b))
        e, r1 = await tool("set_temperature", hotend=0)
        check("b2_turn_down_after_hold_works", r1.get("ok") is True and targets()[0] == 0, r1)
        e, r = await tool("hold_temperature", hotend=60, minutes=5, poll_s=1)
        dj2 = r["data"]["operation"]["job_id"]
        await asyncio.sleep(1.5)
        e, r1 = await tool("cooldown")
        o = await wait_op(dj2, {"cancelled", "done", "failed"}, 15, "hold superseded by cooldown")
        check("b2_hold_superseded_by_cooldown", r1.get("ok") is True and o["state"] == "cancelled" and o["result"].get("superseded") is True, o)
        # a second hold on the same heater takes over from the first
        e, r = await tool("hold_temperature", hotend=60, minutes=5, poll_s=1); a1 = r["data"]["operation"]["job_id"]
        await asyncio.sleep(1.2)
        e, r = await tool("hold_temperature", hotend=65, minutes=5, poll_s=1); a2 = r["data"]["operation"]["job_id"]
        o = await wait_op(a1, {"cancelled", "done", "failed"}, 15, "first hold superseded")
        check("b2_second_hold_supersedes_first", o["state"] == "cancelled" and (await op(a2))["state"] == "running", o)
        await tool("cancel_operation", job_id=a2)
        await idle_printer()

        # cancel: heaters off
        e, r = await tool("hold_temperature", hotend=60, bed=40, minutes=5, poll_s=1)
        cj = r["data"]["operation"]["job_id"]
        await asyncio.sleep(1.5)
        e, cr = await tool("cancel_operation", job_id=cj)
        check("b2_hold_cancel_stops_and_heaters_off", cr.get("ok") is True and cr["data"]["operation"]["state"] == "cancelled" and cr["data"]["cancel"] == "stopped", cr)
        h, b = targets()
        check("b2_hold_cancel_targets_zero", (h or 0) == 0 and (b or 0) == 0, (h, b))

        # a firmware command (BED_MESH_CALIBRATE, G28 ...) during a soak: the hold waits, stays alive and finishes afterwards
        if not sim:
            e, r = await tool("hold_temperature", bed=40, minutes=0.1, poll_s=1)
            fj = r["data"]["operation"]["job_id"]
            for _ in range(80):
                if (await op(fj)).get("progress", {}).get("phase") == "soaking":
                    break
                await asyncio.sleep(0.5)
            e, r = await tool("send_gcode", command="M303 S120000" if not klipper else "G4 P120000", wait_s=1)   # on the slow list (registered at start, so the hold knows the board is busy); the fakes run 20x faster: about 6 s
            gj = (r.get("data", {}).get("operation") or {}).get("job_id")
            check("b2_firmware_command_starts_during_hold", r.get("ok") is True and r["data"].get("running") is True and gj, r)
            await asyncio.sleep(3)
            o = await op(fj)
            check("b2_hold_waits_through_firmware_command", o["state"] == "running" and "firmware command" in str(o["progress"].get("phase")), o)
            og = await wait_op(gj, {"done", "failed"}, 30, "firmware command ends")
            o = await wait_op(fj, {"done", "failed", "cancelled"}, 40, "hold ends after the command")
            check("b2_hold_finishes_after_firmware_command", og["state"] == "done" and o["state"] == "done" and o["result"]["resends"] == 0, o)
            await idle_printer()

        # notify: false and the notify_on_soak setting
        mark()
        e, r = await tool("hold_temperature", hotend=50, minutes=0.03, poll_s=1, notify=False)
        await wait_op(r["data"]["operation"]["job_id"], {"done", "failed"}, 40, "hold notify false")
        time.sleep(1.5)
        check("b2_hold_notify_false_sends_nothing", not new("soak_done"), new())
        cfg(notify_on_soak=False)
        e, r = await tool("hold_temperature", hotend=50, minutes=0.03, poll_s=1)
        await wait_op(r["data"]["operation"]["job_id"], {"done", "failed"}, 40, "hold setting off")
        time.sleep(1.5)
        check("b2_notify_on_soak_setting_off_sends_nothing", not new("soak_done"), new())
        cfg(notify_on_soak=True)
        await idle_printer()

    if not klipper:
        # heater that cannot reach its target: the trouble message and a failed operation (the Marlin fake heats very slowly)
        sim_cfg(time_scale=0.05)
        mark()
        e, r = await tool("hold_temperature", hotend=120, minutes=1, poll_s=1, heat_timeout_min=0.05)
        tj = r["data"]["operation"]["job_id"]
        o = await wait_op(tj, {"failed", "done", "cancelled"}, 40, "heat timeout")
        check("b2_hold_heat_timeout_fails", o["state"] == "failed" and "did not reach" in str(o.get("error")), o)
        m = wait(lambda: new("soak_trouble", "did not reach"), 15, "trouble message")
        check("b2_hold_heat_timeout_message", "Heaters are still on." in m[0]["text"], m[0]["text"])
        sim_cfg(time_scale=20)
        await idle_printer()
    if sim:
        mark()
        e, r = await tool("hold_temperature", hotend=100, minutes=1, poll_s=1, heat_timeout_min=0.05)
        tj = r.get("data", {}).get("operation", {}).get("job_id")
        check("b2_sim_hold_starts", r.get("ok") is True and tj, r)
        o = await wait_op(tj, {"failed", "done", "cancelled"}, 40, "sim heat timeout")
        check("b2_sim_hold_heat_timeout_fails", o["state"] == "failed" and "did not reach" in str(o.get("error")), o)
        m = wait(lambda: new("soak_trouble", "did not reach"), 15, "trouble message")
        check("b2_sim_hold_heat_timeout_message", "Heaters are still on." in m[0]["text"], m[0]["text"])
        await idle_printer()
    if fake_k:
        await tool("send_gcode", command="FAKE_HOTEND_FAN PRESENT=0")
        e, r = await tool("hold_temperature", hotend=100, minutes=0.1)
        check("b2_hold_klipper_hotend_fan_refusal_applies", r.get("ok") is False and "heater_fan" in r.get("error", "") and (await status()).get("operation") is None, r)
        await tool("send_gcode", command="FAKE_HOTEND_FAN PRESENT=1")

    # ------------------------------------------------------------------ wait_for
    await idle_printer()
    e, r = await tool("wait_for")
    check("b2_wait_for_needs_a_condition", r.get("ok") is False, r)
    e, r = await tool("wait_for", seconds=1, job_state="done")
    check("b2_wait_for_one_condition_only", r.get("ok") is False and "exactly one" in r.get("error", ""), r)
    e, r = await tool("wait_for", temp_below=50, which="chamber")
    check("b2_wait_for_which_checked", r.get("ok") is False, r)
    mark()
    e, r = await tool("wait_for", seconds=2, wait_s=10)
    o = r["data"]["operation"]
    check("b2_wait_for_seconds_returns_done_inline", r.get("ok") is True and r["data"]["finished"] is True and o["state"] == "done" and o["result"]["condition_met"] is True, r)
    m = wait(lambda: new("wait_for", "Wait over"), 15, "wait over message")
    check("b2_wait_for_met_message", "2 s" in m[0]["text"], m[0]["text"])
    e, r = await tool("wait_for", job_state="idle", wait_s=5)
    check("b2_wait_for_job_idle", r["data"]["finished"] is True and r["data"]["operation"]["state"] == "done", r)
    mark()
    e, r = await tool("wait_for", temp_above=500, which="hotend", timeout=2, wait_s=8)
    o = r["data"]["operation"]
    check("b2_wait_for_timeout_fails_with_reason", o["state"] == "failed" and "timed out" in str(o["error"]), o)
    m = wait(lambda: new("wait_for", "timed out"), 15, "timeout message")
    check("b2_wait_for_timeout_message", "Wait timed out" in m[0]["text"], m[0]["text"])
    # a watcher never blocks anything
    e, r = await tool("wait_for", temp_above=500, which="hotend", timeout=60, wait_s=0)
    wj = r["data"]["operation"]["job_id"]
    st = await status()
    check("b2_watcher_listed_in_status", (st.get("operation") or {}).get("job_id") == wj and len(st.get("watches", [])) == 1 and st["operation"]["exclusive"] is False, st.get("operation"))
    e, r1 = await tool("set_temperature", hotend=0)
    check("b2_watcher_does_not_block_other_tools", r1.get("ok") is True, r1)
    mark()
    e, cr = await tool("cancel_operation", job_id=wj)
    check("b2_cancel_wait_for", cr.get("ok") is True and cr["data"]["operation"]["state"] == "cancelled", cr)
    time.sleep(1.5)
    check("b2_cancelled_wait_sends_nothing", not new("wait_for"), new())
    if heats:
        e, r = await tool("set_temperature", hotend=80)
        await asyncio.sleep(0.5)
        e, r = await tool("wait_for", which="hotend", temp_above=70, wait_s=60)
        check("b2_wait_for_temp_above_met", r["data"]["operation"]["state"] == "done", r)
        await tool("set_temperature", hotend=0)
        mark()
        e, r = await tool("wait_for", which="hotend", temp_below=50, wait_s=60, poll_s=1)
        o = r["data"]["operation"]
        if o["state"] == "running":
            o = await wait_op(o["job_id"], {"done", "failed"}, 90, "cooling")
        check("b2_wait_for_nozzle_below_50", o["state"] == "done" and o["result"]["condition_met"] is True, o)
        m = wait(lambda: new("wait_for", "nozzle below 50 C"), 15, "below message")
        check("b2_wait_for_below_message", "Wait over" in m[0]["text"], m[0]["text"])
        mark()
        e, r = await tool("wait_for", which="hotend", temp_below=50, wait_s=5, notify=False)
        time.sleep(1.2)
        check("b2_wait_for_notify_false", r["data"]["operation"]["state"] == "done" and not new("wait_for"), new())
    else:
        e, r = await tool("wait_for", which="hotend", temp_below=50, wait_s=10)
        check("b2_wait_for_nozzle_below_50", r["data"]["operation"]["state"] == "done", r)

    # ------------------------------------------------------------------ notify / schedule_notification
    mark()
    e, r = await tool("notify", message="batch two hello")
    if env.telegram_configured:
        check("b2_notify_queued", r.get("ok") is True and r["data"]["queued"] is True, r)
        m = wait(lambda: new("custom"), 10, "custom message")
        check("b2_notify_text", "batch two hello" in m[0]["text"], m[0]["text"])
    else:
        check("b2_notify_reports_not_configured", r.get("ok") is False and "not sent" in r.get("error", ""), r)
    e, r = await tool("notify", message="  ")
    check("b2_notify_rejects_empty", r.get("ok") is False, r)
    mark()
    e, r = await tool("schedule_notification", message="timer hello", minutes=0.04)
    tj = r["data"]["operation"]["job_id"]
    check("b2_schedule_returns_timer_op", r.get("ok") is True and r["data"]["operation"]["kind"] == "timer" and r["data"]["operation"]["exclusive"] is False, r)
    e, r1 = await tool("set_temperature", hotend=0)
    check("b2_timer_does_not_block", r1.get("ok") is True, r1)
    o = await wait_op(tj, {"done", "failed"}, 15, "timer fires")
    if env.telegram_configured:
        check("b2_schedule_fires", o["state"] == "done" and new("timer") and "timer hello" in new("timer")[0]["text"], o)
    else:
        check("b2_schedule_reports_failure_when_unconfigured", o["state"] == "failed" and "not sent" in str(o.get("error")), o)
    mark()
    e, r = await tool("schedule_notification", message="never", minutes=0.05)
    sj = r["data"]["operation"]["job_id"]
    e, cr = await tool("cancel_operation", job_id=sj)
    time.sleep(4)
    check("b2_cancelled_timer_never_fires", cr["data"]["operation"]["state"] == "cancelled" and not new("timer"), new())

    # ------------------------------------------------------------------ disconnect notices
    await idle_printer()
    cfg(notify_disconnect="active_only", disconnect_debounce_s=2, disconnect_idle_notice_s=6, disconnect_followup_s=3)

    def link_down():
        rest("POST", "/api/sim/error", {"kind": "disconnect"})
        wait(lambda: rest("GET", "/api/status")[1]["connection"]["state"] != "connected", 10, "link down")

    def link_up():
        env.reconnect()

    link_kinds = ("link_lost", "link_followup", "link_restored", "link_idle_long", "printer_error")
    can_drop = flavor != "sim-klipper"       # the simulated link drop exists on the fakes only (klippy against its fake MCU has no cable to pull)
    if can_drop:
        # idle, comes back inside the debounce: nothing is sent, the log has it
        mark()
        link_down(); time.sleep(0.6); link_up(); time.sleep(3.5)
        sent = [n for n in loud() if n["kind"] in link_kinds]
        check("b2_idle_blip_sends_nothing", not sent, sent)
        check("b2_idle_blip_in_notification_log", any(n["kind"] == "link_lost_idle" and n["result"].startswith("silent") for n in new()), new())
        check("b2_idle_blip_in_app_log", any("connection lost" in l for l in rest("GET", "/api/log")[1]["log"]))
        # idle, stays down: one notice after the threshold, then nothing, then "reconnected"
        mark()
        link_down(); time.sleep(4); n1 = [n for n in loud() if n["kind"] in link_kinds]
        check("b2_idle_outage_silent_before_threshold", not n1, n1)
        m = wait(lambda: new("link_idle_long"), 10, "idle long notice")
        time.sleep(4)
        check("b2_idle_outage_one_notice_only", len([n for n in new() if n["kind"] in ("link_idle_long", "link_followup", "link_lost")]) == 1 and "only notice" in m[0]["text"], new())
        link_up()
        m = wait(lambda: new("link_restored"), 10, "restored notice")
        check("b2_idle_outage_reconnected_notice", "reconnected after" in m[0]["text"], m[0]["text"])
        # active (a heater target above 0): at once, with what was running, temperatures, the cut-off
        if heats:
            await tool("set_temperature", hotend=60, bed=40)
            mark()
            link_down()
            m = wait(lambda: new("link_lost"), 8, "active link notice")
            t = m[0]["text"]
            check("b2_active_outage_message_content", "PRINTER LINK LOST" in t and "heater target above 0" in t and "nozzle" in t and "Last data" in t and "(target 60)" in t and "Heater cut-off:" in t, t)
            if klipper:
                check("b2_active_outage_klipper_cutoff_no_countdown", "Klipper has no countdown" in t, t)
            else:
                check("b2_active_outage_marlin_cutoff_none_armed", "no host-loss cut-off is armed" in t, t)
            tt = rest("GET", "/api/status")[1]["temps"]
            check("b2_temps_unknown_while_link_down_last_known_kept", tt["hotend"] is None and tt["bed"] is None and tt["bed_target"] is None and tt.get("stale") is True
                  and tt.get("last_known", {}).get("bed_target") == 40 and tt["last_known"]["hotend_target"] == 60, tt)
            m2 = wait(lambda: new("link_followup"), 10, "followup")
            check("b2_active_outage_followup", "still disconnected after" in m2[0]["text"], m2[0]["text"])
            link_up()
            m3 = wait(lambda: new("link_restored"), 10, "restored")
            check("b2_active_outage_reconnected", "reconnected after" in m3[0]["text"], m3[0]["text"])
            await idle_printer()
            # during a hold: the operation fails, with the soak trouble message too
            mark()
            e, r = await tool("hold_temperature", hotend=60, minutes=5, poll_s=1)
            hj = r["data"]["operation"]["job_id"]
            await asyncio.sleep(1.5)
            link_down()
            m = wait(lambda: new("link_lost"), 8, "hold link notice")
            check("b2_hold_outage_message_names_operation", "hold_temperature" in m[0]["text"], m[0]["text"])
            o = await wait_op(hj, {"failed", "cancelled", "done"}, 20, "hold fails on link loss")
            check("b2_hold_fails_when_link_lost", o["state"] == "failed" and "lost" in str(o.get("error", "")).lower(), o)
            mt = wait(lambda: new("soak_trouble"), 10, "soak trouble message")
            check("b2_hold_outage_trouble_message_does_not_claim_heaters_on", "Heaters are still on" not in mt[0]["text"] and "link-lost message" in mt[0]["text"], mt[0]["text"])
            link_up()
            await idle_printer()
        # notify_disconnect: off and always
        cfg(notify_disconnect="off")
        if heats:
            await tool("set_temperature", hotend=60)
        mark()
        link_down(); time.sleep(4); link_up(); time.sleep(1.5)
        check("b2_notify_disconnect_off_sends_nothing", not [n for n in loud() if n["kind"] in link_kinds], new())
        await idle_printer()
        cfg(notify_disconnect="always")
        mark()
        link_down()
        m = wait(lambda: new("link_lost"), 10, "always mode idle notice")
        check("b2_notify_disconnect_always_tells_idle_outage", "it was idle" in m[0]["text"], m[0]["text"])
        link_up()
        wait(lambda: new("link_restored"), 10, "restored")
        cfg(notify_disconnect="active_only")
        e, r = await tool("get_status")
        c, rj = rest("POST", "/api/config", {"notify_disconnect": "sometimes"})
        check("b2_notify_disconnect_validated", c == 400, (c, rj))

        # a print job: the existing "PRINT ERROR" notice still comes, and the link notice adds the cut-off
        mark()
        sim_cfg(line_delay_ms=40, time_scale=5)
        c, rs = rest("POST", "/api/print", {"file": env.job_file})
        wait(lambda: rest("GET", "/api/status")[1].get("job", {}) and rest("GET", "/api/status")[1]["job"]["state"] == "printing" and rest("GET", "/api/status")[1]["job"]["lines_done"] > 3, 60, "printing")
        link_down()
        m = wait(lambda: new("link_lost"), 8, "job link notice")
        check("b2_job_outage_message_names_print", "print job" in m[0]["text"] and "PRINTER LINK LOST" in m[0]["text"], m[0]["text"])
        if not klipper:
            check("b2_job_outage_marlin_m85_countdown", "M85 inactivity timer is armed" in m[0]["text"] and "until the board stops" in m[0]["text"], m[0]["text"])
        wait(lambda: [n for n in new() if n["kind"].startswith("job_")], 10, "job error notice")
        link_up()
        wait(lambda: new("link_restored"), 10, "restored")
        sim_cfg(line_delay_ms=5, time_scale=20)
        await idle_printer()

    # klippy: a restart the app asked for is not a disconnect; an unplanned one is
    if klipper:
        mark()
        e, r = await tool("send_gcode", command="RESTART", confirm=True)
        time.sleep(3)
        kinds = [n["kind"] for n in new()]
        check("b2_planned_restart_sends_only_the_restart_notice", kinds.count("klipper_restart") == 1 and not any(k in kinds for k in ("link_lost", "link_lost_idle", "link_restored", "printer_error")), kinds)
        if fake_k:
            mark()
            rest("POST", "/api/sim/error", {"kind": "klippy_restart"})
            m = wait(lambda: new("link_lost_idle"), 8, "idle klippy disconnect logged")
            time.sleep(3)
            check("b2_unplanned_klippy_disconnect_idle_is_silent", m[0]["result"].startswith("silent") and not [n for n in loud() if n["kind"] in link_kinds], new())
            env.reconnect()

    # ------------------------------------------------------------------ phone alerts (emulator only)
    if env.adb:
        def adb(*a):
            return subprocess.run(["adb", "-s", env.adb, "shell", *a], capture_output=True, text=True, timeout=30).stdout

        await idle_printer()
        cfg(phone_alerts=True, phone_alert_battery_pct=20)
        try:
            adb("dumpsys", "battery", "unplug"); adb("dumpsys", "battery", "set", "status", "3"); adb("dumpsys", "battery", "set", "level", "15")
            mark()
            time.sleep(13)
            check("b2_phone_alert_silent_when_idle", not new("phone_battery"), new())
            if heats:
                await tool("set_temperature", hotend=60)
                m = wait(lambda: new("phone_battery"), 25, "battery alert")
                check("b2_phone_alert_low_battery_when_busy", "15%" in m[0]["text"] and "not charging" in m[0]["text"] and "PHONE ALERT" in m[0]["text"], m[0]["text"])
                time.sleep(12)
                check("b2_phone_alert_only_once_per_episode", len(new("phone_battery")) == 1, new("phone_battery"))
                cfg(phone_alerts=False)
                adb("dumpsys", "battery", "set", "level", "80"); time.sleep(12); adb("dumpsys", "battery", "set", "level", "10")
                mark(); time.sleep(14)
                check("b2_phone_alert_off_switch", not new("phone_battery"), new())
                cfg(phone_alerts=True)
                adb("dumpsys", "battery", "set", "level", "80"); time.sleep(12)
                adb("dumpsys", "battery", "set", "level", "90"); adb("dumpsys", "battery", "set", "ac", "1"); adb("dumpsys", "battery", "set", "status", "2")
                mark(); adb("dumpsys", "battery", "set", "level", "10"); time.sleep(14)
                check("b2_phone_alert_not_when_charging", not new("phone_battery"), new())
                adb("dumpsys", "battery", "unplug"); adb("dumpsys", "battery", "set", "status", "3")
                mark()
                adb("cmd", "thermalservice", "override-status", "3")
                m = wait(lambda: new("phone_thermal"), 25, "thermal alert")
                check("b2_phone_alert_thermal_throttling", "thermally throttled" in m[0]["text"], m[0]["text"])
                adb("cmd", "thermalservice", "reset")
                mark()
                adb("svc", "wifi", "disable")
                m = wait(lambda: new("phone_wifi"), 25, "wifi alert")
                check("b2_phone_alert_wifi_drop", "Wi-Fi dropped" in m[0]["text"], m[0]["text"])
                adb("svc", "wifi", "enable")
                m = wait(lambda: new("phone_wifi_back"), 60, "wifi back")
                check("b2_phone_alert_wifi_back_message", "Wi-Fi is back after" in m[0]["text"], m[0]["text"])
                rest("POST", "/api/sim/error", {"kind": "slow_reports"})
                cfg(phone_alert_slow_ms=300)
                mark()
                m = wait(lambda: new("phone_slow"), 45, "slow alert")
                check("b2_phone_alert_slow_responses", "slowly" in m[0]["text"], m[0]["text"])
                rest("POST", "/api/sim/error", {"kind": "fast_reports"})
                cfg(phone_alert_slow_ms=3000)
        finally:
            adb("dumpsys", "battery", "reset"); adb("cmd", "thermalservice", "reset"); adb("svc", "wifi", "enable")
            cfg(phone_alerts=False)
        await idle_printer()
    else:
        print("SKIP phone alert checks (no --adb serial)")
