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
ap.add_argument("--backend", default="fake-klipper", help="fake-klipper (text fake) or sim-klipper (real klippy, fake MCU)")
args = ap.parse_args()
results = []


SIM_SKIP = {"klipper_probe_and_offsets", "klipper_bed_mesh", "klipper_mcu_and_safe_z_home", "klipper_capability_synthesized"}


def check(name, cond, detail=""):
    if args.backend != "fake-klipper" and name in SIM_SKIP:   # the sim config has no probe, mesh or safe_z_home
        print("SKIP " + name + " (sim-klipper config has no probe/bed_mesh/safe_z_home)")
        return
    results.append(bool(cond))
    print(("PASS " if cond else "FAIL ") + name + (" :: " + str(detail)[:400] if (detail and not cond) else ""), flush=True)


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
    return rest("GET", "/api/connection")[1].get("info", {}).get("sim_lines_processed")


async def main():
    client = create_mcp_http_client(headers={"Authorization": "Bearer " + args.token})
    async with client, streamable_http_client(args.base + "/mcp", http_client=client) as (rd, wr), ClientSession(rd, wr) as mcp:
        await mcp.initialize()

        async def tool(name, **a):
            r = await mcp.call_tool(name, a)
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
            connect(args.backend)   # known issue (docs/KLIPPER.md): the app stays halted until disconnect + connect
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

        connect("fake")
    ok = sum(results)
    print(f"{ok}/{len(results)} checks passed")
    raise SystemExit(0 if ok == len(results) else 1)


asyncio.run(main())
