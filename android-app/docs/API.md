# API reference

The app serves a dashboard, a REST API and an MCP endpoint on plain HTTP (default port `8080`) and, when TLS is enabled, on HTTPS (default port `8443`) with the same routes and auth, from inside its foreground service. Examples below use `<ip>` for the phone's address and `TOKEN` for the API token.

```bash
export B=http://<ip>:8080 H="Authorization: Bearer TOKEN"
curl $B/api/status                                           # reads need no token
curl -X POST -H "$H" $B/api/check_temps                      # everything else does
```

## Basics

- **Auth:** `GET` requests (dashboard, status, temps, history, files, log, notifications, config) are open. Every `POST`, `PUT` and `DELETE`, and every `/mcp` call, needs the token as `Authorization: Bearer TOKEN` (also accepted: `X-Api-Token: TOKEN` or `?token=TOKEN`). If the token is cleared in Settings, auth is off. The transport is plain HTTP unless TLS is enabled (see [TLS](#tls)).
- **Bodies:** JSON in, JSON out (`Content-Type: application/json`, 1 MB limit). File uploads are raw bytes.
- **Errors:** always `{"error": "<message>", "type": "<ExceptionName>"}` with one of these codes:

| Code | Meaning | Typical cause |
|---|---|---|
| 202 | Accepted | `POST /api/tls/issue` started a background issuance |
| 400 | Bad request | Missing or invalid field, unknown config key |
| 401 | Unauthorized | Missing or wrong token |
| 403 | Forbidden | Real-printer safety lock refused the command; or the source address is not allowed (`restrict_to_tailnet`/`allowed_cidrs`, checked before auth on every route) |
| 404 | Not found | Unknown route; deleting a file that doesn't exist |
| 405 | Method not allowed | Wrong HTTP verb for the route |
| 409 | Conflict | Wrong state: job already running, printer halted or not connected, `home` or a motion command during a print |
| 502 | Bad gateway | USB or I/O failure talking to the printer |
| 500 | Server error | Unexpected; check logcat |

- Error messages never echo a malformed request body and never contain the stored GoDaddy credentials.
- **Timestamps** are Unix milliseconds. Temperatures are °C, positions mm.

## Job states

`queued` → `printing` ⇄ `pausing` → `paused` → `resuming` → `printing` → `done`. A job can also end as `cancelled` or `error`.

- `pausing`: pause requested; the in-flight command (maybe a heat-up wait) is still finishing. `paused` is reported only once the head has actually stopped (and parked).
- `resuming`: reheating and restoring position; becomes `printing` when the next line streams.
- A cancel request returns immediately with `cancel_requested: true` and takes effect after the in-flight command completes.

## Status and monitoring (no token needed)

### `GET /api/status`

Everything at once.

```json
{
  "connection": {"state": "connected", "backend": "real", "error": null, "firmware": "Marlin Creality 3D",
                 "machine_type": "Ender-3", "board": {"family": "marlin-1.1", "version": "1.1.6.2", "emergency_parser": false, "...": "..."},
                 "halted": false, "lines_sent_total": 10, "last_rx": "ok", "details": {}},
  "temps":    {"hotend": 200.1, "hotend_target": 200, "bed": 60.5, "bed_target": 60, "updated_at": 1791052861640},
  "position": {"known": true, "x": 111.5, "y": 123.2, "z": 1.4, "e": 0, "updated_at": 1791052983687},
  "job": {"id": "576c3e4c", "file": "part.gcode", "state": "printing", "progress_pct": 3.1,
          "lines_done": 10923, "lines_total": 352009, "elapsed_s": 826, "remaining_s": 15480,
          "remaining_source": "slicer_m73", "resends": 0, "error": null, "backend": "real",
          "in_flight": "G1 X115.5 Y121.9 E.01377", "pause": null, "pause_requested": false,
          "cancel_requested": false, "pauses": 0, "queued_at": 0, "started_at": 0, "ended_at": null},
  "service": {"uptime_s": 1821, "backend_setting": "real", "http_port": 8080, "urls": ["http://<ip>:8080/"],
              "real_safety_lock": true, "wake_lock_held": true, "ignoring_battery_optimizations": true, "usb_permission": null}
}
```

- `job` is `null` before the first job. `position.known` is false until the printer has been homed on this connection.
- `connection.state`: `connected`, `connecting`, `error` or `disconnected` (before the first connect and after a disconnect) (with `error` text, for example `no supported printer board attached (looking for a CH340 ... or a CDC-ACM board ...)`). `connection.board` is read from the board's `M115` reply on connect: `firmware`, `version`, `family` (`marlin-1.1`, `marlin-2.x`, `marlin`, `unknown`), `machine_type`, `uuid`, the flags `emergency_parser`, `eeprom`, `autolevel`, `z_probe`, `thermal_protection`, `sd_card`, `kind` (`marlin`, `klipper`, `repetier`, `prusa`, `reprapfirmware`, `malyan`, `unknown`) with a `warning` when it is not Marlin, and the full `capabilities` map; it is `null` until connected. `connection.details.transport` is `cdc-acm` for a native-USB board. `halted: true` means Marlin killed itself and needs a power-cycle.
- `remaining_source` is `slicer_m73` (from the slicer's `M73 R` lines), `linear_estimate` or `none`.
- While paused, `job.pause` holds `stage`, `parked`, `park_skipped` (reason), `retracted_mm`, `nozzle_cooled`, `nozzle_standby_in_s`, `reheated` and the `saved` position, targets, fan and feedrate.

### Other reads

| Route | Returns |
|---|---|
| `GET /api/temps` | `{"current": {...}, "history": [[t_ms, hotend, hotend_target, bed, bed_target], ...], "history_format": "..."}` |
| `GET /api/history?limit=50` | `{"history": [job, ...]}`, newest first; each entry has the job fields above |
| `GET /api/files` | `{"files": [{"name": "part.gcode", "bytes": 234663, "modified": 1790814747701}]}` |
| `GET /api/log` | `{"log": ["<t_ms> <message>", ...]}`: recent connection and job events |
| `GET /api/notifications` | `{"notifications": [{"kind": "job_done", "text": "...", "result": "sent", ...}]}` |
| `GET /api/connection` | The `connection` object from status |
| `GET /api/config` | Current settings (see [Config](#config)) |

## Printing

### Files

```bash
curl -T part.gcode -H "$H" $B/api/files/part.gcode      # upload (PUT, raw body, up to 64 MB)
curl -X DELETE -H "$H" $B/api/files/part.gcode          # delete
```

Upload returns `{"saved": "part.gcode", "bytes": 234663}`. Uploading over the file that is currently printing is refused with 409.

### `POST /api/print`

```bash
curl -X POST -H "$H" -H 'Content-Type: application/json' -d '{"file": "part.gcode"}' $B/api/print
```

Returns the new job object (`state: "queued"`, `lines_total`). 409 if the printer isn't connected, is halted, or another job is active. The job starts with `M110 N0`, arms `M85 S300` (a firmware heater cutoff if the host dies), then streams the file with line numbers and checksums, waiting for `ok` per line and honoring `Resend`.

### Pause, resume, cancel

```bash
curl -X POST -H "$H" $B/api/pause     # -> job object; state "paused" or "pausing"
curl -X POST -H "$H" $B/api/resume    # -> state "resuming" (reheating) or "printing"
curl -X POST -H "$H" $B/api/cancel    # -> job object with cancel_requested: true
```

All three return within about 1.5 s with the true state; poll `/api/status` for the final one. 409 if there is no job or it's in the wrong state.

- **Pause** parks the head (retract, raise Z, move to the park point) when the position is known and the safety lock allows motion; otherwise it only stops sending lines and `job.pause.park_skipped` says why. **Resume** reheats if needed and restores the position and state. The full sequences are in [DESIGN.md](DESIGN.md#pause-design).
- **Cancel** works in any state and ends with heaters, fan and steppers off. A firmware heat wait (`M109`/`M190`) can't be interrupted, so it waits for it.

## Direct control (refused during a print)

| Route | Body | Does |
|---|---|---|
| `POST /api/home` | none | `G28`, then `M114`; returns `{"ok": true, "reply": [...], "position": {...}}` |
| `POST /api/check_temps` | none | fresh `M105`; returns the temps object |
| `POST /api/gcode` | `{"command": "M114"}` | sends one line; returns `{"command": "M114", "reply": ["X:0.00 ...", "ok"]}` |

- While a job is active (state `queued`, `printing`, `pausing`, `paused` or `resuming`), `/api/home`, `/api/reset_board` and any motion or heater command through `/api/gcode` return 409 with an `error` starting `refused: a print job is <state>; ...`. Only `M105`, `M114`, `M115`, `M119` and `M503` are allowed then. The refusal is immediate even while the printer is busy with a heat wait or a park move, and nothing is sent to the printer. Paused counts as active: the head is parked and returns to the saved position on resume.
- The dashboard disables its Home and Start buttons in those states (and while disconnected); the server check above is the real guard.
- With the **real-printer safety lock on** (the default), `/api/home` is also refused (403), and `/api/gcode` allows only `M115`, `M105`, `M503`, `M114` and `M119` (plus `STATUS` and `GET_POSITION` on a Klipper board); anything else returns 403 `SafetyLockException`.
- Replies can include `echo:busy: processing` lines during long commands such as `G28`.

## Connection

```bash
curl -X POST -H "$H" -H 'Content-Type: application/json' \
  -d '{"action": "connect", "backend": "fake"}' $B/api/connection
```

- `action`: `connect` (default) or `disconnect`. `backend` is optional: `real`, `fake`, `sim-usb`, `sim-cdc` or `sim-klipper`; it switches backends (and saves the choice).
- `POST /api/reset_board` with `{"confirm": true}` deliberately pulses DTR to reboot the printer board. It's the only code path that ever toggles DTR, and it has not been tested on real hardware.

## Config

`GET /api/config` returns the settings; `POST /api/config` with any of these keys changes them and returns the config plus `"applied": [keys]`. Unknown keys are ignored. Settings persist across restarts.

| Key | Default | Notes |
|---|---|---|
| `backend` | `real` | `real`, `fake`, `sim-usb`, `sim-cdc` or `sim-klipper` |
| `real_safety_lock` | `true` | Allow only read-only commands on the real printer |
| `idle_shutdown_s` | `300` | `M85` timeout armed at job start (0 disables) |
| `idle_temp_poll` | `false` | Poll `M105` while idle so temperatures refresh |
| `auto_connect` | `true` | Connect on service start and on USB attach |
| `keep_awake` | `true` | Hold a wake lock continuously, not just during jobs |
| `api_token` | generated | Empty string turns authentication off |
| `http_port` | `8080` | Restart the service for it to take effect |
| `pause_park_enabled` | `true` | Park on pause |
| `pause_park_x`, `pause_park_y` | `10`, `210` | Clamped to 0–220 |
| `pause_z_raise_mm` | `10` | Z is capped at 250 |
| `pause_retract_mm` | `5` | Only retracts if the nozzle is at least 170 °C |
| `pause_extra_purge_mm` | `1.5` | Extra extrusion on resume |
| `pause_nozzle_standby_s` | `300` | Nozzle turns off this long after parking (0 or less = never) |
| `real_settle_ms` | `4000` | Post-connect listen/drain window |
| `http_enabled` | `true` | Plain HTTP listener on/off (can't be off while `tls_enabled` is off: 400, nothing changed) |
| `http_bind` | `0.0.0.0` | `0.0.0.0` or `127.0.0.1` (plain HTTP on the phone's loopback only) |
| `tls_enabled` | `false` | HTTPS listener; `false` also means no certificate work and no ACME traffic |
| `https_port` | `8443` | HTTPS port (always bound to all interfaces) |
| `tls_domain` | empty | Host name for the certificate (self-signed and ACME) |
| `tls_dns_zone` | empty | GoDaddy domain holding `tls_domain`; empty = its last two labels |
| `acme_directory` | `staging` | `staging` or `production` (Let's Encrypt) |
| `acme_email` | empty | ACME account contact |
| `restrict_to_tailnet` | `false` | Accept connections only from 100.64.0.0/10 (plus `allowed_cidrs` and loopback) |
| `allowed_cidrs` | `[]` | Extra allowed source ranges (list or comma string; numeric CIDRs only, 400 otherwise). With `restrict_to_tailnet` off, a non-empty list restricts to just these. A change that would block the requesting address returns 409 and changes nothing |
| `godaddy_credentials` | (none) | **Secret, write-only.** `"KEY:SECRET"`; `""` deletes. Stored encrypted; reads only show `godaddy_credentials_set` |
| `fake_line_delay_ms`, `fake_time_scale`, `fake_inject_resend_every` | `15`, `1`, `0` | Simulator tuning |

### Telegram

```bash
curl -X POST -H "$H" -H 'Content-Type: application/json' \
  -d '{"telegram_token": "<bot token>", "telegram_chat_id": "<chat id>"}' $B/api/config/telegram
curl -X POST -H "$H" $B/api/config/telegram/test
```

`/api/config/telegram` accepts `telegram_token`, `telegram_chat_id`, `telegram_base_url`, `telegram_enabled` and `notify_on_cancel`, and returns the masked settings (`{"enabled": true, "configured": true, "token": "1234...abcd", "chat_id": "...", ...}`). `GET` returns the same. The test route sends a message and returns its delivery result. Notifications fire on print done and print error, once each.

## TLS

| Route | Auth | Does |
|---|---|---|
| `GET /api/tls` | no | Certificate and issuance status (no secrets) |
| `GET /api/tls/cert.pem` | no | The served certificate chain (public) |
| `GET /api/tls/ca.pem` | no | Last certificate of the chain: the local CA for self-signed certificates (what clients trust) |
| `POST /api/tls/issue` | yes | Start a Let's Encrypt issuance in the background; returns `202` and the job; `409` if TLS is off, ACME isn't configured, a print job is active or one is already running |
| `POST /api/tls/self_signed` | yes | Replace the certificate with a new self-signed one; needs `{"confirm": true}` if the current one came from ACME |

`GET /api/tls`:

```json
{"enabled": true, "https_port": 8443, "https_running": true, "domain": "printer.theconsortio.xyz",
 "source": "acme", "acme_directory_setting": "staging", "cert_directory": "staging",
 "issuer": "(STAGING) Baloney Bulgur YE2 (Let's Encrypt)", "subject": "printer.theconsortio.xyz",
 "san": ["printer.theconsortio.xyz"], "not_before": "2026-10-06T02:56:11+00:00",
 "not_after": "2027-01-04T02:56:10+00:00", "days_left": 90.0, "serial": "2cfb...", "sha256": "...",
 "last_renewal": 1791258885000, "last_error": null, "godaddy_credentials_set": true,
 "acme_email": "javcabr@gmail.com", "dns_zone": "theconsortio.xyz", "acme_configured": true,
 "renewal_due": null, "next_check_at": 1791345285000,
 "issuance": {"state": "succeeded", "trigger": "manual", "steps": ["<ms> TXT record added ...", "..."],
              "result": {"cert": {...}, "cleanup": {"restored": true, "records_now": 0}, "seconds": 55}}}
```

`source` is `none`, `self-signed` or `acme`; `issuance.state` is `idle`, `running`, `succeeded` or `failed` (with `error`). `/api/status` carries a short version under `service.tls`, and `service.urls` lists the HTTPS URLs.

## Simulator controls (fake, sim-usb and sim-cdc backends only)

- `POST /api/sim/error` with `{"kind": "thermal_runaway"}`, `"mintemp"` or `"disconnect"` triggers a simulated printer error.
- `POST /api/sim/config` with `line_delay_ms`, `time_scale`, `inject_resend_every` and/or `profile` (`ender3` or `skr`, applies at the next connect) tunes the simulator.

## MCP

`POST /mcp` speaks JSON-RPC 2.0 over MCP's Streamable HTTP transport, statelessly: every POST gets a single JSON response, with no SSE stream and no session id (`GET /mcp` returns 405). Protocol versions `2025-06-18`, `2025-03-26` and `2024-11-05` are accepted. Send the token as a bearer header.

Claude Code:

```bash
claude mcp add --transport http printer http://<ip>:8080/mcp --header "Authorization: Bearer TOKEN"
```

Raw example:

```bash
curl -X POST $B/mcp -H "$H" -H 'Content-Type: application/json' -H 'Accept: application/json, text/event-stream' \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"get_status","arguments":{}}}'
```

| Tool | Arguments | Same as |
|---|---|---|
| `get_status` | none | `GET /api/status` plus a `machine` block (homed, leveling, offsets, fans, endstops, probe: read from the firmware when idle, cached during a job) and `service` (with `phone`). `position.known` is false until homed and after any Klipper restart |
| `list_files` | none | `GET /api/files` |
| `start_print` | `file` (string, required) | `POST /api/print` |
| `pause` | none | `POST /api/pause` |
| `resume` | none | `POST /api/resume` |
| `cancel` | none | `POST /api/cancel` |
| `home` | none | `POST /api/home`; `isError: true` with a `refused: ...` message in any active job state, including paused |
| `check_temps` | none | `POST /api/check_temps` |
| `list_print_history` | `limit` (integer, default 20) | `GET /api/history` |
| `send_gcode` | `command` (string) or `commands` (list, up to 200), `wait_for_moves` (bool, default false), `stop_on_error` (bool, default true), `confirm` (bool, Klipper only) | `POST /api/gcode` for each line, same guard (during a print only `M105`, `M114`, `M115`, `M119`, `M503` and `M211` with no arguments). Result `{ok, data: {results: [{command, ok, reply, ...}], skipped: []}}`; a refused line has `ok: false, refused: true, sent: false`. Commands in `known_missing_commands`, and probe commands (`G29 G30 G31 G32 M401 M402`) on a board with `Cap:Z_PROBE:0`, are not sent and come back `supported: false`. **Klipper:** Marlin-only commands (`M500 M501 M502 M503 M211 M420 M421 G29 G30 M206 M851 M290 M900 M85 ...`) come back `supported: false` with `alternative` (the Klipper command, text only, never run); `!! ...` replies become `ok: false, error: "Error:..."`; the guard also lets `STATUS` and `GET_POSITION` through during a print; while klippy is not `ready` only reports and `FIRMWARE_RESTART`/`RESTART` are sent; `FIRMWARE_RESTART`, `RESTART`, `SAVE_CONFIG` and `M112` need `confirm: true` |
| `board_info` | none | The capability profile built at connect (also in `GET /api/status` under `connection.board`, plus `connection.profile`): firmware, build, `capabilities`, `probe_present`, `soft_limit_size` (M211 limits, not the physical bed), `limits`, `soft_endstops`, `z_max`, `leveling_on`, `mesh_type`, `mesh_grid`, `mesh_z_min`/`mesh_z_max` (stored bilinear mesh from M503), `settings` (`m206_z`, `m851_z` ...), `known_missing_commands`, matching `quirks`. `supported: false` when no printer is connected. **Klipper:** built from klippy itself and refreshed on every call, with `firmware: "klipper"`, `backend: "klipper"`, `host: "in-app"`, the same keys where they mean the same (`limits` = stepper position limits, `leveling_on` = a bed_mesh profile is loaded, `mesh_grid`, `settings.probe_*_offset`, `max_velocity`, `max_accel`) and a `klippy` block: `state` (`ready`/`startup`/`shutdown`/`error`), `state_message`, `mcu`, `probe` (type, offsets), `bed_mesh` (profiles, grid, bounds), `heaters` (min/max temp), `safe_z_home`, `homed_axes`; `capabilities` are synthesized (Z_PROBE, AUTOLEVEL ...) |
| `server_info` | none | App `version_name`, `version_code`, `git_commit`, `git_dirty`, MCP `schema_version` and protocol versions, backend (connection kind), `firmware` (`marlin`/`klipper`), printer profile name; Klipper adds `klipper_version`, `host: "in-app"`, `klippy_state` |
| `set_temperature` | `hotend`, `bed` (C, 0 = off), `wait` (bool) | `M104`/`M140`, with `wait` `M109`/`M190` (blocks the link, 120 s per heater, then `heating_continues: true`). Refuses a target above the maximum (Klipper: printer.cfg `max_temp` minus 10 C; Marlin: app settings `nozzle_max_c` / `bed_max_c`, set per hotend via `POST /api/config`, default 240 / 120 C), negative targets, a nozzle target above 50 C on Klipper when printer.cfg has no `[heater_fan]` for the extruder (or klippy did not report its fans), a print job, the safety lock, Klipper not ready |
| `cooldown` | `steppers` (bool), `lift_z` (mm) | `M104 S0`, `M140 S0`, `M107`, optional lift (skipped when not homed), optional `M84` |
| `move` | `x y z` (mm), `e` (relative mm), `feedrate`, `mode`, `safe`, `wait`, `allow_low_z`, `unhomed_ok` | Guarded move: refuses until homed, Z below 0.1, XY below Z5 with `safe: false`, cold extrusion; lifts to Z5 first when `safe` (default); clamps to the soft limits; restores G90/G91/M82/M83; returns `position`, `temps`, `leveling`. Never sends `G28` |
| `park` | `z` (30), `x`, `y` | Lift (never lowers) then park; same refusals as `move` |
| `steppers` | `enable` (bool, required), `axes` | Marlin `M17` / `M84 [axes]`; Klipper `M84` only (no axes), enabling is `supported:false` with the `SET_STEPPER_ENABLE` alternative |
| `endstops` | none | `x`, `y`, `z`, `z_probe` as `open`/`TRIGGERED`, `raw`, `source`. Marlin: parsed `M119` (retried once); Klipper: in-process query, refused during a job |
| `fan` | `speed` (0-255, required), `index` | Marlin `M106 [P] S` / `M107` (automatic fans refused); Klipper `M106 S` / `M107` only for index 0 (other indexes `supported:false`, alternative `SET_FAN_SPEED`). Lists the automatic fans (Klipper from printer.cfg, Marlin from the quirks registry) |
| `get_settings` | none | Same keys on both: `steps_per_mm`, `max_feedrate`, `max_accel`, `accel`, `jerk`, `junction_deviation`, `home_offset`, `probe_offset`, `pid.hotend/bed`, `leveling`, `mesh`, `motor_current`, `pressure_advance`. Marlin parses `M503`; Klipper reads klippy's config and runtime objects (adds `rotation_distance`, `microsteps`, `save_config_pending`) |
| `set_setting` | `name`, `value` or `values` ({p,i,d}), `save` | `home_offset_z` (M206), `gcode_offset_z` (Klipper, opposite sign), `probe_offset_z` (M851), `e_steps` (M92), `extruder_rotation_distance`, `pid_hotend`/`pid_bed` (M301/M304), `max_accel`, `max_velocity`, `pressure_advance`. Range-checked; returns `previous`, `current`, `persistent`. A name the firmware cannot set is `supported:false` with the firmware's own way (Klipper probe `z_offset` and PID: printer.cfg or `PID_CALIBRATE`/`PROBE_CALIBRATE` + `SAVE_CONFIG`) |
| `save_settings` | `confirm` | Marlin `M500`. Klipper `SAVE_CONFIG` (writes only queued calibration results, restarts klippy, reconnects, unhomes): needs `confirm: true`, does nothing when nothing is pending |
| `reset_settings` | `confirm` | Marlin `M502` (needs `confirm`, warns that offsets, mesh, steps and PID return to defaults); Klipper `supported:false` (restore printer.cfg from its dated backup) |
| `phone_status` | none | The phone: `battery` (level, charging, plugged, temperature, health), `thermal`, `power` (power save, Doze), `network` (transports, VPN, Wi-Fi RSSI), `storage`, `memory`, `screen`, `app` uptime; unknown values are `null`. Also `service.phone` in `get_status` and `GET /api/status` |

**Result convention (new tools):** `{"ok": true, "data": {...}, "warnings": []}`; not possible on this firmware `{"ok": false, "supported": false, "reason": "...", "needs": "Cap:Z_PROBE"}`; on Klipper the unsupported result also carries `"alternative": "BED_MESH_CALIBRATE ..."` (text, the tool does not run it); refused or failed `{"ok": false, "error": "..."}`. The nine older tools keep their original shapes. Tools live one file per group in `app/src/main/java/com/javcabr/printerbridge/server/mcp/`, listed in `McpRegistry.kt`. The server `instructions` are built from the capability profile at each `initialize`, and `serverInfo` carries `schema_version`. Board and firmware build quirks are in `app/src/main/assets/quirks.json`.

Tool results come back as a text block containing the same JSON as REST. Errors set `isError: true` and put `ExceptionName: message` in the text. Raw G-code is available through `send_gcode`; config, moves, temperatures, probing and mesh are still REST only until later batches.
