#!/usr/bin/env python3
"""MCP batch 0 on a KLIPPER printer, against the app's text-level Klipper fake (backend `fake-klipper`).

Covers board_info (profile built from klippy's report), server_info, the instructions text, send_gcode
(Klipper errors, stop_on_error, wait_for_moves, confirm), the unsupported convention with `alternative`
for Marlin-only commands, refusal while klippy is not ready, and the job guard. The Marlin side is
tools/e2e_fake.py (run it too: both must pass).

  python e2e_klipper_fake.py --base http://127.0.0.1:28080 --token <api token> [--file klong.gcode]

The app must be running; this script switches it to the fake-klipper backend and back to `fake`.
"""
import argparse
import asyncio
import json
import time
import urllib.request

from mcp import ClientSession
from mcp.client.streamable_http import create_mcp_http_client, streamable_http_client

ap = argparse.ArgumentParser()
ap.add_argument("--base", required=True)
ap.add_argument("--token", required=True)
ap.add_argument("--file", default="klong.gcode", help="a long G-code file in the app's folder (a job that stays active)")
ap.add_argument("--adb", default=None, help="emulator serial (e.g. emulator-5554): enables the phone alert checks (battery, thermal, Wi-Fi) of batch 2")
ap.add_argument("--backend", default="fake-klipper", help="fake-klipper (text fake) or sim-klipper (real klippy, fake MCU)")
args = ap.parse_args()
results = []


SIM_SKIP = {"b1_klipper_status_probe_mesh", "b1_klipper_settings_values", "b1_klipper_pid_in_settings", "klipper_probe_and_offsets", "klipper_bed_mesh", "klipper_mcu_and_safe_z_home", "klipper_capability_synthesized"}


def check(name, cond, detail=""):
    if args.backend != "fake-klipper" and name in SIM_SKIP:   # the sim config has no probe, mesh or safe_z_home
        print("SKIP " + name + " (sim-klipper config has no probe/bed_mesh/safe_z_home)")
        return
    results.append(bool(cond))
    print(("PASS " if cond else "FAIL ") + name + (" :: " + str(detail)[:400] if (detail and not cond) else ""), flush=True)


def notices():
    """The app's own notification log (kind, text), newest first; recorded even when Telegram is off."""
    return rest("GET", "/api/notifications")[1].get("notifications", [])


def rest(method, path, body=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(args.base + path, data=data, method=method)
    if data is not None:
        req.add_header("Content-Type", "application/json")
    req.add_header("Authorization", "Bearer " + args.token)
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            return r.status, json.loads(r.read() or b"{}")
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read() or b"{}")


def wait(pred, timeout, what, every=0.5):
    end = time.time() + timeout
    while time.time() < end:
        v = pred()
        if v:
            return v
        time.sleep(every)
    raise TimeoutError(what)


def connect(backend):
    rest("POST", "/api/connection", {"action": "disconnect"})
    rest("POST", "/api/connection", {"action": "connect", "backend": backend})
    wait(lambda: rest("GET", "/api/status")[1]["connection"]["state"] == "connected", 90, "connect " + backend)


def raw_initialize():
    req = urllib.request.Request(args.base + "/mcp", method="POST", data=json.dumps({
        "jsonrpc": "2.0", "id": 1, "method": "initialize",
        "params": {"protocolVersion": "2025-06-18", "capabilities": {}, "clientInfo": {"name": "e2e", "version": "1"}}}).encode(),
        headers={"Authorization": "Bearer " + args.token, "Content-Type": "application/json", "Accept": "application/json, text/event-stream"})
    return json.load(urllib.request.urlopen(req, timeout=20))["result"]


def lines_processed():
    return rest("GET", "/api/connection")[1].get("details", {}).get("sim_lines_processed")


async def main():
    client = create_mcp_http_client(headers={"Authorization": "Bearer " + args.token})
    async with client, streamable_http_client(args.base + "/mcp", http_client=client) as (rd, wr), ClientSession(rd, wr) as mcp:
        await mcp.initialize()

        async def tool(_tool_name, **a):
            r = await mcp.call_tool(_tool_name, a)
            txt = r.content[0].text if r.content else ""
            try:
                return r.is_error, json.loads(txt)
            except ValueError:
                return r.is_error, txt

        rest("POST", "/api/sim/config", {"line_delay_ms": 5, "time_scale": 20})
        connect(args.backend)
        fake = args.backend == "fake-klipper"

        # ---- board_info
        e, bi = await tool("board_info")
        d = bi.get("data", {})
        k = d.get("klippy", {})
        check("klipper_board_info_ok", not e and bi["ok"] is True, bi)
        check("klipper_firmware_backend_host", d.get("firmware") == "klipper" and d.get("backend") == "klipper" and d.get("host") == "in-app" and d.get("family") == "klipper", d)
        check("klipper_version_reported", bool(d.get("version")), d.get("version"))
        check("klipper_state_ready", k.get("state") == "ready" and k.get("ready") is True, k)
        check("klipper_probe_and_offsets", d.get("probe_present") is True and k["probe"]["type"] in ("bltouch", "probe")
              and all(isinstance(k["probe"].get(a), (int, float)) for a in ("x_offset", "y_offset", "z_offset")), k.get("probe"))
        check("klipper_bed_mesh", d.get("autolevel") is True and k["bed_mesh"]["present"] is True and isinstance(k["bed_mesh"].get("profiles"), list)
              and d.get("mesh_type") == "bed_mesh", k.get("bed_mesh"))
        check("klipper_heater_limits", k["heaters"]["extruder"]["max_temp"] is not None, k.get("heaters"))
        check("klipper_stepper_limits_and_bed", d["limits"].get("x_max") and d["limits"].get("y_max") and d["soft_limit_size"]["x"] > 100 and d.get("z_max"), d.get("limits"))
        check("klipper_speed_limits", k.get("max_accel") and k.get("max_velocity"), k)
        check("klipper_mcu_and_safe_z_home", k["mcu"].get("name") == "mcu" and (k.get("safe_z_home") or {}).get("xy"), k)
        km = set(d.get("known_missing_commands", []))
        check("klipper_known_missing_seeded", {"M500", "M503", "M211", "M420", "G29", "M206", "M851", "M290", "M900"} <= km, sorted(km))
        check("klipper_capability_synthesized", d["capabilities"].get("Z_PROBE") is True and d["capabilities"].get("EEPROM") is False and d.get("eeprom") is False, d.get("capabilities"))
        check("klipper_quirks_entry", d.get("board_key") == "skr-mini-e3-v3-klipper-bltouch" and len(d.get("quirks", [])) >= 5, d.get("board_key"))

        # ---- server_info and instructions
        e, si = await tool("server_info")
        sd = si.get("data", {})
        check("klipper_server_info", sd.get("backend") == args.backend and sd.get("firmware") == "klipper" and sd.get("host") == "in-app" and sd.get("klipper_version"), sd)
        ins = raw_initialize().get("instructions", "")
        check("klipper_instructions_name_backend", "KLIPPER" in ins and "Marlin" in ins and "ready" in ins and "alternative" in ins and "no Z-probe" not in ins and "no Z probe" not in ins.lower(), ins)

        # ---- send_gcode basics
        e, sg = await tool("send_gcode", commands=["M105", "M114"])
        r = sg["data"]["results"]
        check("klipper_send_gcode_m105_m114", sg["ok"] and any("T0:" in l for l in r[0]["reply"]) and any(l.startswith("X:") for l in r[1]["reply"]), sg)

        # ---- Marlin-only commands: refused with an alternative, nothing sent
        before = lines_processed() if fake else None
        expect = {"M500": "SAVE_CONFIG", "M503": "printer.cfg", "G29": "BED_MESH_CALIBRATE", "M420": "BED_MESH_PROFILE", "M206": "SET_GCODE_OFFSET",
                  "M851": "SET_GCODE_OFFSET", "M290": "SET_GCODE_OFFSET", "M900": "SET_PRESSURE_ADVANCE", "M211": "board_info", "G30": "PROBE"}
        ok_all, bad = True, []
        for cmd, alt in expect.items():
            e, x = await tool("send_gcode", command=cmd + (" Z0.1" if cmd in ("M206", "M851", "M290") else ""))
            rr = x["data"]["results"][0]
            good = (x["ok"] is False and rr.get("supported") is False and rr.get("sent") is False and alt in rr.get("alternative", "")
                    and rr.get("needs") == "command:" + cmd and rr.get("reason"))
            if not good:
                ok_all = False; bad.append((cmd, rr))
        check("klipper_marlin_only_refused_with_alternative", ok_all, bad)
        if fake:
            check("klipper_marlin_only_nothing_sent", lines_processed() == before, (before, lines_processed()))

        # ---- Klipper errors (!! ...) map to the error shape; stop_on_error
        e, x = await tool("send_gcode", commands=["G1 X10 F3000", "M105"])
        r0 = x["data"]["results"][0]
        check("klipper_bang_error_mapped", x["ok"] is False and r0["ok"] is False and r0["sent"] is True and r0["error"].startswith("Error:") and "home" in r0["error"].lower(), x)
        check("klipper_stop_on_error_skips_rest", x["data"]["skipped"] == ["M105"], x)
        e, x = await tool("send_gcode", commands=["G1 X10 F3000", "M105"], stop_on_error=False)
        check("klipper_stop_on_error_false_runs_all", len(x["data"]["results"]) == 2 and x["data"]["results"][1]["ok"] is True and x["data"]["skipped"] == [], x)

        # ---- moves and wait_for_moves (sim-klipper has no real motion needs; G28 then a move)
        e, x = await tool("send_gcode", commands=["G28", "G1 X50 Y50 Z5 F6000"], wait_for_moves=True)
        check("klipper_wait_for_moves_sends_m400", x["ok"] is True and x["data"]["results"][1].get("moves_finished") is True, x)

        # ---- unknown command learned, then not sent again
        e, x = await tool("send_gcode", command="FOO_BAR_NOT_A_COMMAND")
        rr = x["data"]["results"][0]
        check("klipper_unknown_command_flagged", x["ok"] is False and rr["sent"] is True and "Unknown command" in rr["error"], x)
        e, x = await tool("send_gcode", command="FOO_BAR_NOT_A_COMMAND")
        rr = x["data"]["results"][0]
        check("klipper_unknown_command_learned_then_refused", rr.get("supported") is False and rr.get("sent") is False, x)

        # ---- confirm for restarts
        e, x = await tool("send_gcode", commands=["SAVE_CONFIG", "FIRMWARE_RESTART", "RESTART", "M112"], stop_on_error=False)
        check("klipper_restarts_need_confirm", all(r["ok"] is False and r.get("sent") is False and "confirm" in r["error"] for r in x["data"]["results"]), x)

        if fake:
            # ---- klippy not ready: shutdown
            rest("POST", "/api/sim/error", {"kind": "shutdown"})
            time.sleep(1.5)
            e, bi = await tool("board_info")
            check("klipper_board_info_reports_shutdown", bi["data"]["klippy"]["state"] == "shutdown" and bi["data"]["klippy"]["ready"] is False
                  and any("not ready" in w for w in bi["warnings"]), bi)
            e, x = await tool("send_gcode", commands=["G28", "M104 S200", "G1 X10"], stop_on_error=False)
            check("klipper_motion_heating_refused_when_not_ready", all(r["ok"] is False and r.get("sent") is False and "not ready" in r["error"] for r in x["data"]["results"]), x)
            e, si = await tool("server_info")
            check("klipper_server_info_state_shutdown", si["data"].get("klippy_state") == "shutdown", si)
            ins = raw_initialize().get("instructions", "")
            check("klipper_instructions_say_not_ready", "NOT ready" in ins, ins)
            e, x = await tool("send_gcode", command="FIRMWARE_RESTART", confirm=True)
            check("klipper_firmware_restart_sent_with_confirm", x["data"]["results"][0].get("sent") is True, x)
            r0 = x["data"]["results"][0]
            check("b1_klipper_restart_reconnects_by_itself", r0.get("restarted") is True and r0.get("reconnected") is True and r0.get("klippy_state") == "ready", r0)
            e, st = await tool("get_status")
            check("b1_klipper_not_halted_after_restart", st["connection"]["halted"] is False and st["position"]["known"] is False, st["connection"]["halted"])
            ns = notices()
            rn = [n for n in ns if n["kind"] == "klipper_restart"]
            check("b1_klipper_planned_restart_notice_says_what_happened", len(rn) >= 1 and "on purpose" in rn[0]["text"] and "FIRMWARE_RESTART" in rn[0]["text"] and "Back after" in rn[0]["text"] and "klippy state ready" in rn[0]["text"], rn[:1])
            check("b1_klipper_planned_restart_is_not_reported_as_an_error", not any(n["kind"] == "printer_error" and ("Klipper state: Disconnect" in n["text"] or "connection lost" in n["text"]) for n in ns[:len(rn) + 1]), [n["text"] for n in ns[:3]])
            connect(args.backend)   # (the reconnect above makes this redundant; kept so the rest of the suite starts from a clean connection)
            e, bi = await tool("board_info")
            check("klipper_ready_again_after_restart", bi["data"]["klippy"]["state"] == "ready", bi)
            e, x = await tool("send_gcode", commands=["G28", "M105"])
            check("klipper_commands_work_after_restart", x["ok"] is True, x)
            e, x = await tool("send_gcode", command="SAVE_CONFIG", confirm=True)
            check("klipper_save_config_with_confirm_sent", x["data"]["results"][0].get("sent") is True, x)

        # ---- job guard
        s, r = rest("POST", "/api/print", {"file": args.file})
        check("klipper_job_started", s == 200, r)
        wait(lambda: rest("GET", "/api/status")[1].get("job", {}).get("state") in ("printing", "queued"), 20, "job active")
        e, x = await tool("send_gcode", commands=["G28", "M104 S0", "SET_VELOCITY_LIMIT ACCEL=1000", "G1 X10"], stop_on_error=False)
        check("klipper_job_guard_refuses_motion_heat_and_set", all(r["ok"] is False and r.get("refused") is True and r.get("sent") is False for r in x["data"]["results"]), x)
        e, x = await tool("send_gcode", commands=["M105", "STATUS", "GET_POSITION"])
        check("klipper_job_guard_allows_reports", x["ok"] is True, x)
        rest("POST", "/api/cancel", {})
        wait(lambda: rest("GET", "/api/status")[1].get("job", {}).get("state") not in ("printing", "queued", "pausing", "paused", "cancelling"), 60, "job ended")

        # ======================= batch 1 on Klipper =======================
        connect(args.backend)
        def D(r): return r.get("data", {})
        def det(): return rest("GET", "/api/connection")[1].get("details", {})
        # not homed: refuse; Klipper never allows unhomed_ok
        e, x = await tool("move", x=50, y=50)
        check("b1_klipper_move_refused_until_homed", x["ok"] is False and x.get("refused") is True and "home" in x["error"], x)
        e, x = await tool("move", z=5, mode="relative", unhomed_ok=True)
        check("b1_klipper_unhomed_ok_refused", x["ok"] is False and "Klipper" in x["error"], x)
        e, st = await tool("get_status")
        m = st["machine"]
        check("b1_klipper_status_machine_block", m["firmware"] == "klipper" and m["homed"] is False and st["position"]["known"] is False, (m, st["position"]))
        check("b1_klipper_status_probe_mesh", m["probe"]["present"] is True and m["probe"]["type"] == "bltouch" and m["leveling"]["on"] is True and m["leveling"]["z_min"] == -0.21
              and m["offsets"]["probe_offset"]["z"] == 1.71 and m["offsets"]["home_offset"]["z"] == 0.0, m)
        check("b1_klipper_fans_listed", any(f["kind"] == "heater_fan" for f in m["automatic_fans"]) and any(f["kind"] == "controller_fan" for f in m["automatic_fans"]) and (m["fans"] or [{}])[0].get("index") == 0, m["fans"])
        check("b1_status_service_phone_klipper", "battery" in st.get("service", {}).get("phone", {}), None)
        e, x = await tool("steppers", enable=True)
        check("b1_klipper_steppers_enable_unsupported_m17", x["ok"] is False and x["supported"] is False and "SET_STEPPER_ENABLE" in x["alternative"] and x["needs"] == "command:M17", x)
        e, x = await tool("steppers", enable=False, axes=["x"])
        check("b1_klipper_steppers_axes_unsupported", x["ok"] is False and x["supported"] is False and "SET_STEPPER_ENABLE" in x["alternative"], x)
        rest("POST", "/api/home", {})
        wait(lambda: rest("GET", "/api/status")[1]["position"].get("known"), 60, "homed klipper")
        e, st = await tool("get_status")
        check("b1_klipper_homed_known_after_g28", st["machine"]["homed"] is True and st["position"]["known"] is True, st["machine"])
        e, x = await tool("move", x=100, y=120, z=10)
        d = D(x)
        check("b1_klipper_move_safe_sequence_and_position", x["ok"] is True and d["position"]["x"] == 100 and d["position"]["y"] == 120 and d["position"]["z"] == 10 and d["commands"][0] == "G90" and d["commands"][-1] == "M400", x)
        e, x = await tool("move", x=300, z=0.05)
        check("b1_klipper_move_z_below_0_1_refused", x["ok"] is False and "0.1" in x["error"], x)
        e, x = await tool("move", x=300, y=300)
        check("b1_klipper_move_clamps_to_stepper_limits", x["ok"] is True and D(x)["position"]["x"] == 235 and D(x)["position"]["y"] == 235 and any("clamped" in w for w in x["warnings"]), x)
        if fake:
            e, x = await tool("move", x=10, y=10, safe=False, z=1)
            check("b1_klipper_move_unsafe_below_z5_refused", x["ok"] is False and "Z5" in x["error"], x)
        e, x = await tool("home")
        check("b1_klipper_home_tool_reads_position_back", x.get("position", {}).get("known") is True and x["position"]["homed"] is True, x)
        e, x = await tool("park", z=30, x=10, y=200)
        check("b1_klipper_park", x["ok"] is True and D(x)["position"]["z"] == 30 and D(x)["position"]["x"] == 10, x)
        check("b1_klipper_park_lists_the_xy_move", any(c.startswith("G1 X10") for c in D(x)["commands"]) and any(c.startswith("G1 Z30") for c in D(x)["commands"]), x)
        # heat (no waiting: sim-klipper's temperatures stay at 0)
        e, x = await tool("set_temperature", hotend=245)
        check("b1_klipper_set_temperature_above_cfg_max_minus_margin_refused", x["ok"] is False and "240" in x["error"] and "printer.cfg" in x["error"], x)
        e, x = await tool("set_temperature", bed=125)
        check("b1_klipper_bed_limit_from_cfg", x["ok"] is False and "120" in x["error"], x)
        e, x = await tool("set_temperature", hotend=200, bed=60)
        check("b1_klipper_set_temperature_ok", x["ok"] is True and D(x)["applied"] == ["M140 S60", "M104 S200"] and D(x)["limits"]["hotend_max"] == 240, x)
        check("b1_klipper_no_false_heater_fan_warning", not any("heater_fan" in w for w in x["warnings"]), x)
        # temperatures come from klippy's heater objects even with idle polling off
        rest("POST", "/api/config", {"idle_temp_poll": False})
        e, st = await tool("get_status")
        check("b1_klipper_status_temps_without_idle_poll", st["temps"]["hotend_target"] == 200 and st["temps"]["bed_target"] == 60 and st["temps"]["updated_at"] is not None, st["temps"])
        rest("POST", "/api/config", {"idle_temp_poll": True})
        if fake:
            # no [heater_fan] for the extruder: heating the nozzle above 50 C is refused and nothing is sent
            await tool("set_temperature", hotend=0, bed=0)
            await tool("send_gcode", command="FAKE_HOTEND_FAN PRESENT=0")
            e, x = await tool("set_temperature", hotend=200)
            check("b1_klipper_no_hotend_fan_heating_refused", x["ok"] is False and x.get("refused") is True and "heater_fan" in x["error"] and "50" in x["error"], x)
            e, st = await tool("get_status")
            check("b1_klipper_refused_heating_sent_nothing", st["temps"]["hotend_target"] == 0, st["temps"])
            e, x = await tool("set_temperature", hotend=50, bed=40)
            check("b1_klipper_no_hotend_fan_cold_and_bed_allowed", x["ok"] is True and "M104 S50" in D(x)["applied"] and "M140 S40" in D(x)["applied"], x)
            await tool("send_gcode", command="FAKE_HOTEND_FAN PRESENT=1")
            e, x = await tool("set_temperature", hotend=200)
            check("b1_klipper_hotend_fan_back_heating_ok", x["ok"] is True and "M104 S200" in D(x)["applied"], x)
            await tool("set_temperature", hotend=0, bed=0)
        if fake:
            e, x = await tool("set_temperature", hotend=60, wait=True)
            check("b1_klipper_set_temperature_wait_fake", x["ok"] is True and "M109 S60" in D(x)["applied"], x)
            e, x = await tool("move", e=-2)
            check("b1_klipper_extrude_when_hot_fake", x["ok"] is False and "cold" in x["error"], x)
            e, x = await tool("set_temperature", hotend=200)
            e, x = await tool("move", e=3)
            check("b1_klipper_extrude_hot_ok", x["ok"] is True and "M83" in D(x)["commands"], x)
        e, x = await tool("cooldown", lift_z=40)
        check("b1_klipper_cooldown", x["ok"] is True and D(x)["heaters_off"] and D(x)["lifted"], x)
        e, x = await tool("endstops")
        check("b1_klipper_endstops_in_process", x["ok"] is True and "stepper_x" in D(x)["raw"] and D(x)["x"] in ("open", "TRIGGERED") and D(x)["source"].startswith("klippy"), x)
        if fake:
            await tool("send_gcode", command="FAKE_PROBE STATE=TRIGGERED")
            e, x = await tool("endstops")
            check("b1_klipper_probe_state_reported_as_klippy_says", D(x)["z_probe"] == "TRIGGERED", x)
            await tool("send_gcode", command="FAKE_PROBE STATE=open")
        # fan
        e, x = await tool("fan", speed=255)
        check("b1_klipper_fan_on", x["ok"] is True and D(x)["applied"] == "M106 S255" and (not fake or det()["sim_fan"] == 255), x)
        e, x = await tool("fan", speed=0)
        check("b1_klipper_fan_off_m107", x["ok"] is True and D(x)["applied"] == "M107" and (not fake or det()["sim_fan"] == 0), x)
        fl = {f["kind"]: f for f in D(x)["fans"]}
        check("b1_klipper_fan_reports_automatic_from_config", fl["heater_fan"]["automatic"] is True and fl["controller_fan"]["automatic"] is True and fl["fan"]["commandable"] is True
              and fl["fan"]["automatic"] is False and "50" in fl["heater_fan"]["rule"] and fl["fan"]["speed"] == 0, fl)
        e, x = await tool("fan", speed=100, index=1)
        check("b1_klipper_fan_index_unsupported", x["ok"] is False and x["supported"] is False and "SET_FAN_SPEED" in x["alternative"], x)
        # settings
        e, x = await tool("get_settings")
        d = D(x)
        check("b1_klipper_get_settings_shape", x["ok"] is True and all(k in d for k in ("steps_per_mm", "max_feedrate", "max_accel", "accel", "home_offset", "probe_offset", "pid", "leveling", "mesh", "motor_current", "pressure_advance"))
              and d["firmware"] == "klipper" and d["steps_per_mm"]["x"] == 80.0 and d["rotation_distance"]["z"] == 8.0 and d["microsteps"]["x"] == 16.0, x)
        check("b1_klipper_settings_values", d["probe_offset"]["z"] == 1.71 and d["probe_offset"]["x"] == -44.0 and d["mesh"]["grid"] == [5, 5] and d["leveling"]["profile"] == "default" and d["max_accel"]["x"] == 3000.0, d)
        check("b1_klipper_pid_in_settings", d["pid"]["hotend"]["p"] == 21.03 and d["pid"]["bed"]["d"] == 948.182 and d["motor_current"]["x"] == 0.58, d)
        e, x = await tool("set_setting", name="gcode_offset_z", value=0.1)
        check("b1_klipper_set_gcode_offset", x["ok"] is True and D(x)["applied"] == ["SET_GCODE_OFFSET Z=0.1"] and D(x)["previous"] == 0.0 and D(x)["current"] == 0.1 and D(x)["persistent"] is False
              and any("OPPOSITE" in w for w in x["warnings"]), x)
        e, x = await tool("set_setting", name="home_offset_z", value=-0.1)
        check("b1_klipper_m206_name_unsupported_with_sign_note", x["ok"] is False and x["supported"] is False and "gcode_offset_z" in x["alternative"] and "positive" in x["alternative"], x)
        e, x = await tool("set_setting", name="probe_offset_z", value=1.8)
        check("b1_klipper_probe_offset_only_via_cfg", x["ok"] is False and x["supported"] is False and "printer.cfg" in x["alternative"] and "SAVE_CONFIG" in x["alternative"], x)
        e, x = await tool("set_setting", name="pid_hotend", values={"p": 1, "i": 1, "d": 1})
        check("b1_klipper_pid_only_via_cfg", x["ok"] is False and x["supported"] is False and "PID_CALIBRATE" in x["alternative"], x)
        e, x = await tool("set_setting", name="e_steps", value=93)
        check("b1_klipper_e_steps_alternative_rotation_distance", x["supported"] is False and "extruder_rotation_distance" in x["alternative"], x)
        e, x = await tool("set_setting", name="max_accel", value=1500)
        check("b1_klipper_set_max_accel", x["ok"] is True and D(x)["applied"] == ["SET_VELOCITY_LIMIT ACCEL=1500"] and D(x)["current"] == 1500.0, x)
        e, x = await tool("set_setting", name="max_velocity", value=200)
        check("b1_klipper_set_max_velocity", x["ok"] is True and D(x)["current"] == 200.0, x)
        e, x = await tool("set_setting", name="pressure_advance", value=0.04)
        check("b1_klipper_set_pressure_advance", x["ok"] is True and abs(D(x)["current"] - 0.04) < 1e-6, x)
        if fake:
            e, x = await tool("set_setting", name="extruder_rotation_distance", value=34.0)
            check("b1_klipper_set_rotation_distance", x["ok"] is True and D(x)["current"] == 34.0, x)
        e, x = await tool("set_setting", name="gcode_offset_z", value=0.2, save=True)
        check("b1_klipper_save_flag_is_not_persistence", x["ok"] is True and D(x)["saved"] is False and any("not available" in w for w in x["warnings"]), x)
        e, x = await tool("set_setting", name="max_accel", value=10)
        check("b1_klipper_set_setting_range", x["ok"] is False, x)
        # save / reset
        e, x = await tool("save_settings")
        check("b1_klipper_save_needs_confirm", x["ok"] is False and "confirm" in x["error"], x)
        n0 = det().get("sim_save_config_count")
        e, x = await tool("save_settings", confirm=True)
        check("b1_klipper_save_nothing_pending_sends_nothing", x["ok"] is True and D(x)["saved"] is False and D(x)["restarted"] is False and det().get("sim_save_config_count") == n0, x)
        e, x = await tool("reset_settings", confirm=True)
        check("b1_klipper_reset_unsupported_with_backup_alternative", x["ok"] is False and x["supported"] is False and "backup" in x["alternative"], x)
        if fake:
            await tool("send_gcode", command="FAKE_PENDING")
            e, x = await tool("save_settings", confirm=True)
            check("b1_klipper_save_restarts_and_reconnects", x["ok"] is True and D(x)["saved"] and D(x)["restarted"] and D(x)["reconnected"] and D(x)["klippy_state"] == "ready" and D(x)["homed"] is False, x)
            ns = notices()
            rn = [n for n in ns if n["kind"] == "klipper_restart"]
            check("b1_klipper_save_config_notice_lists_what_was_saved", len(rn) >= 1 and "SAVE_CONFIG" in rn[0]["text"] and "wrote extruder to printer.cfg" in rn[0]["text"] and "backup" in rn[0]["text"], rn[:1])
            e, st = await tool("get_status")
            check("b1_klipper_position_unknown_after_restart", st["position"]["known"] is False and st["machine"]["homed"] is False and st["connection"]["halted"] is False, (st["position"], st["machine"]["homed"]))
            e, x = await tool("move", x=10, y=10)
            check("b1_klipper_move_refused_after_restart", x["ok"] is False and "home" in x["error"], x)
            # steppers off clears homing
            rest("POST", "/api/home", {})
            wait(lambda: rest("GET", "/api/status")[1]["position"].get("known"), 60, "homed again")
            e, x = await tool("steppers", enable=False)
            check("b1_klipper_steppers_disable_m84_unhomes", x["ok"] is True and D(x)["applied"] == "M84" and D(x)["homed"] is False and any("homed" in w for w in x["warnings"]), x)
            e, st = await tool("get_status")
            check("b1_klipper_status_unknown_position_after_m84", st["position"]["known"] is False, st["position"])
            # klippy not ready: heating and motion refused
            rest("POST", "/api/sim/error", {"kind": "shutdown"})
            time.sleep(1.5)
            outs = []
            for name, a in [("set_temperature", {"hotend": 100}), ("cooldown", {}), ("move", {"x": 1}), ("park", {}), ("steppers", {"enable": False}), ("fan", {"speed": 10}),
                            ("set_setting", {"name": "max_accel", "value": 1000}), ("save_settings", {"confirm": True})]:
                e, x = await tool(name, **a)
                outs.append((name, x["ok"] is False and x.get("refused") is True))
            check("b1_klipper_not_ready_refuses_heat_motion_settings", all(o for _, o in outs), outs)
            e, x = await tool("phone_status")
            check("b1_phone_status_works_when_klippy_down", x["ok"] is True, x)
            e, x = await tool("send_gcode", command="FIRMWARE_RESTART", confirm=True)
            connect(args.backend)
        # job guard on batch 1
        connect(args.backend)
        s_, r_ = rest("POST", "/api/print", {"file": args.file})
        wait(lambda: rest("GET", "/api/status")[1].get("job", {}).get("state") in ("printing", "queued"), 20, "job active b1")
        outs = []
        for name, a in [("set_temperature", {"hotend": 100}), ("cooldown", {}), ("move", {"x": 1}), ("park", {}), ("steppers", {"enable": False}), ("fan", {"speed": 10}),
                        ("set_setting", {"name": "max_accel", "value": 1000}), ("save_settings", {"confirm": True}), ("endstops", {})]:
            e, x = await tool(name, **a)
            outs.append((name, x["ok"] is False and x.get("refused") is True))
        check("b1_klipper_job_guard_refuses_writers_and_endstops", all(o for _, o in outs), outs)
        e, x = await tool("get_settings"); check("b1_klipper_get_settings_during_job", x["ok"] is True, x)
        e, x = await tool("phone_status"); check("b1_klipper_phone_status_during_job", x["ok"] is True, x)
        rest("POST", "/api/cancel", {})
        wait(lambda: rest("GET", "/api/status")[1].get("job", {}).get("state") not in ("printing", "queued", "pausing", "paused", "cancelling"), 60, "job ended b1")

        # ---- batch 2: async operations, hold_temperature, wait_for, notices, disconnect rules, phone alerts
        import types
        import e2e_batch2
        connect(args.backend)
        tg = rest("GET", "/api/config/telegram")[1]
        env = types.SimpleNamespace(mcp=mcp, tool=tool, rest=rest, check=check, wait=wait, flavor=args.backend, reconnect=lambda: connect(args.backend),
                                    job_file=args.file, adb=args.adb, telegram_configured=bool(tg.get("configured") and tg.get("enabled")))
        await e2e_batch2.run(env)

        # ---- batch 3: probe, paper test, offsets, leveling, the mesh, and the hold keep-alive
        import e2e_batch3
        await e2e_batch3.run(env)

        # ---- batch 6: diagnostics and operations (fan/extrude/axis tests, drivers, logs, health, connection, config, TLS)
        import e2e_batch6
        env.token = args.token
        await e2e_batch6.run(env)

        # ---- batch 7: firmware_info, settings backup and restore, post_flash_check, reboot_board (fake only), sd_card
        import e2e_batch7
        await e2e_batch7.run(env)

        # ---- batch 5: print safety, files, monitoring
        import e2e_batch5
        await e2e_batch5.run(env)

        connect("fake")
    ok = sum(results)
    print(f"{ok}/{len(results)} checks passed")
    raise SystemExit(0 if ok == len(results) else 1)


asyncio.run(main())
