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
- `temps` readings belong to a live connection. While the link is down (or before the first poll) `hotend`, `bed` and both targets are `null`, `temps.stale` is `true`, and the readings from just before the link dropped are under `temps.last_known` (`hotend`, `hotend_target`, `bed`, `bed_target`, `at`). They are not shown as current because a board that lost its host cuts the heaters: the last target is not what the heater is doing now.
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
| `GET /api/notifications` | `{"notifications": [{"kind": "job_done", "text": "...", "result": "sent", ...}]}`. `result` is `sent`, `pending`, `failed`, `skipped: ...` (Telegram off or not configured) or `silent: ...` (an event that deliberately sends no message, such as an idle disconnect) |
| `GET /api/operations` | `{"active": [...], "recent": [...]}`: long operations (see [Operations](#operations)) |
| `GET /api/operations/<job_id>` | One operation: `state`, `progress`, partial `output`, `result`, `error`, `reason` |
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
curl -X POST -H "$H" $B/api/cancel    # -> job object, state "cancelled" (or "cancelling" during a firmware wait, see MCP batch 5)
```

All three return within about 1.5 s with the true state; poll `/api/status` for the final one. 409 if there is no job or it's in the wrong state.

- **Pause** parks the head (retract, raise Z, move to the park point) when the position is known and the safety lock allows motion; otherwise it only stops sending lines and `job.pause.park_skipped` says why. **Resume** reheats if needed and restores the position and state. The full sequences are in [DESIGN.md](DESIGN.md#pause-design).
- **Cancel** works in any state and ends with heaters, fan and steppers off. A firmware heat wait (`M109`/`M190`) can't be interrupted, so it waits for it.

## Direct control (refused during a print)

| Route | Body | Does |
|---|---|---|
| `POST /api/home` | none | `G28`, then `M114`; returns `{"ok": true, "reply": [...], "position": {...}}` |
| `POST /api/check_temps` | none | fresh `M105`; returns the temps object |
| `POST /api/gcode` | `{"command": "M114", "wait_s": 60}` | sends one line; returns `{"command": "M114", "reply": ["X:0.00 ...", "ok"]}`. A slow command answers **202** `{"command", "running": true, "operation": {...}}` instead (see [Operations](#operations)) |
| `POST /api/operations/<job_id>/cancel` | none | same as the MCP `cancel_operation` |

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

## Operations

No HTTP request is held past about 100 s. A command that takes long runs on the service as an **operation** and the request returns its `job_id`:

- `POST /api/gcode` (and MCP `send_gcode`) waits at most `wait_s` (default 60, at most 90). A command that finishes in that time answers as before. A command from the slow list (`G28`, `M109`, `M190`, `M400`, `G4`, `M116`; Marlin `G29`, `G30`, `G32`, `G33`, `G34`, `M303`, `M48`, `M600`; Klipper `BED_MESH_CALIBRATE`, `PID_CALIBRATE`, `PROBE_ACCURACY`, `PROBE_CALIBRATE`, `Z_TILT_ADJUST`, `QUAD_GANTRY_LEVEL`, `TEMPERATURE_WAIT` ...) is registered as an operation from its first moment; any other command that runs past `wait_s` is adopted while it runs. The answer is **202** with `"running": true` and the operation (it used to be a 409 after 120 s, with the board still working and every other call refused).
- `GET /api/operations/<job_id>`: `state` (`running`, `done`, `failed`, `cancelled`), `progress`, `output` (the lines the firmware sent so far), `result` when it ended, `error` and `reason` when it did not succeed. The app keeps the last 30 and forgets them when it restarts.
- **One exclusive operation at a time: an async G-code command** (the firmware is busy with it, so nothing else can reach the printer). While it runs it shows in `GET /api/status` as `operation`, and every other caller (REST and MCP) is refused with `409` / `ok: false, refused: true` and a message that names it and says what to do, instead of a bare 409. Reads (`GET`s, `check_temps`) still work from the cache. **Watchers** never block anything: `wait_for`, `schedule_notification` and **`hold_temperature`**. They show under `watches` (and as `operation` when no firmware command runs). A hold does not own the printer: moves, fans, probing and the rest keep working while it runs.
- **A heater command from anyone else ends the hold** for that heater (`M104`, `M109`, `M140`, `M190`, `SET_HEATER_TEMPERATURE`, `TURN_OFF_HEATERS`, through `set_temperature`, `cooldown`, `send_gcode`, REST or the dashboard): the operation becomes `cancelled` with `result.superseded: true` and a reason that names the command, a `soak_superseded` Telegram message says so, and the heaters stay as that command left them. So a target can be turned up and down freely during a soak, and a second hold on the same heater takes over from the first. A print job starting also ends it. Only a target that vanishes without any such command (klippy's `[idle_timeout]`, a firmware reset, a person at the printer) is re-sent.
- A firmware command cannot be interrupted from the host. `cancel_operation` on it marks the operation cancel-requested; it ends by itself, becomes `cancelled`, and any heater that is on is switched off. A heat hold stops at once and switches its heaters off. The emergency stop is `M112`.
- An operation ends `failed` with the reason when the link drops, the printer halts or klippy restarts underneath it. A `SAVE_CONFIG` inside a list that the app asked for is a planned restart: the operation carries on, reconnects and reports `restarted`.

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
| `notify_on_soak` | `true` | Telegram message when a `hold_temperature` soak ends or hits trouble (a call can mute it with `notify: false`) |
| `notify_disconnect` | `active_only` | When the link to the printer drops: `active_only` (message only if a print, soak, wait, async command or a heater was running), `always`, `off`. See [Disconnect notices](#disconnect-notices) |
| `disconnect_debounce_s` | `10` | An idle disconnect that returns within this is ignored |
| `disconnect_idle_notice_s` | `1800` | An idle printer that stays disconnected this long gets one single notice |
| `disconnect_followup_s` | `300` | While disconnected with something running: "still disconnected after N min" this often |
| `phone_alerts` | `true` | Phone alerts while the printer is busy (see [Phone alerts](#phone-alerts)) |
| `phone_alert_battery_pct` | `20` | Alert when the phone is below this and not charging |
| `phone_alert_slow_ms` | `3000` | Alert when the smoothed temperature poll takes longer than this |

### Telegram

```bash
curl -X POST -H "$H" -H 'Content-Type: application/json' \
  -d '{"telegram_token": "<bot token>", "telegram_chat_id": "<chat id>"}' $B/api/config/telegram
curl -X POST -H "$H" $B/api/config/telegram/test
```

`/api/config/telegram` accepts `telegram_token`, `telegram_chat_id`, `telegram_base_url`, `telegram_enabled` and `notify_on_cancel`, and returns the masked settings (`{"enabled": true, "configured": true, "token": "1234...abcd", "chat_id": "...", ...}`). `GET` returns the same. The test route sends a message and returns its delivery result. Notifications fire on print done and print error, once each, plus the ones below.

### Disconnect notices

The old behaviour sent a "Printer error" on every dropped link, even for an idle printer. Now (`notify_disconnect`, default `active_only`):

- **Something was running** (a print job, a `hold_temperature` soak, a `wait_for`, an async G-code command, or a heater target above 0): one message at once, `PRINTER LINK LOST while busy`, with what was running, the last temperatures and targets, how long ago the last data came, and what the firmware does with the heaters (below); then `still disconnected after N min` every `disconnect_followup_s`, and `Printer reconnected after X s`. An active print also gets its usual `PRINT ERROR` message.
- **Idle**: no message. The event is in the app log and in `GET /api/notifications` with `result: "silent: ..."` (`kind: link_lost_idle`). One that comes back within `disconnect_debounce_s` is just a log line. One that stays down past `disconnect_idle_notice_s` sends a single `link_idle_long` message, then nothing more; `reconnected after` follows only if a message had been sent.
- `always` also tells about an idle outage (after the debounce); `off` never messages.
- A restart the app asked for (`RESTART`, `FIRMWARE_RESTART`, `SAVE_CONFIG` on Klipper) is not a disconnect: only its own `klipper_restart` message goes out. A fault the printer reports itself (halt, thermal runaway, Klipper shutdown) always notifies; it is not a lost link.
- **The heater cut-off, stated honestly.** Marlin: only while a print job runs, the M85 inactivity timer the app armed (`M85 S<idle_shutdown_s>`): the message gives the seconds left, counted from the last non-`M105` command the app sent; with no job nothing is armed and it says so (the heaters stay at their last targets). Klipper: there is **no countdown**. klippy has to refresh each heater's output within its `max_duration` (3 s in the bundled klippy), so a board that stops hearing klippy switches the heaters off within about that time. klippy's own `[idle_timeout]` (default 600 s, then `TURN_OFF_HEATERS` and `M84`) is a different thing: it fires while klippy runs and nothing moves, and the message and `hold_temperature` report its state.

### Phone alerts

While the printer is busy (same definition as above), a Telegram message when: the phone's battery is below `phone_alert_battery_pct` and not charging (`phone_battery`); it is thermally throttled, status `moderate` or worse (`phone_thermal`); Wi-Fi or the VPN went from up to down (`phone_wifi`, `phone_vpn`, plus a `back after N s` message, which is the one certain to arrive); the temperature poll answers slower than `phone_alert_slow_ms` (`phone_slow`). Each alerts once per episode (not again within 10 min). `phone_alerts: false` turns them all off. An idle printer gets none.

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
{"enabled": true, "https_port": 8443, "https_running": true, "domain": "printer.example.com",
 "source": "acme", "acme_directory_setting": "staging", "cert_directory": "staging",
 "issuer": "(STAGING) Baloney Bulgur YE2 (Let's Encrypt)", "subject": "printer.example.com",
 "san": ["printer.example.com"], "not_before": "2026-10-06T02:56:11+00:00",
 "not_after": "2027-01-04T02:56:10+00:00", "days_left": 90.0, "serial": "2cfb...", "sha256": "...",
 "last_renewal": 1791258885000, "last_error": null, "godaddy_credentials_set": true,
 "acme_email": "you@example.com", "dns_zone": "example.com", "acme_configured": true,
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
| `get_status` | none | `GET /api/status` (with `operation` and `watches`) plus a `machine` block (homed, leveling, offsets, fans, endstops, probe: read from the firmware when idle, cached during a job) and `service` (with `phone`). `position.known` is false until homed and after any Klipper restart |
| `list_files` | none | `GET /api/files` |
| `start_print` | `file` (string, required) | `POST /api/print` |
| `pause` | none | `POST /api/pause` |
| `resume` | none | `POST /api/resume` |
| `cancel` | none | `POST /api/cancel` |
| `home` | none | `POST /api/home`; `isError: true` with a `refused: ...` message in any active job state, including paused |
| `check_temps` | none | `POST /api/check_temps` |
| `list_print_history` | `limit` (integer, default 20) | `GET /api/history` |
| `send_gcode` | `command` (string) or `commands` (list, up to 200), `wait_for_moves` (bool, default false), `stop_on_error` (bool, default true), `confirm` (bool, Klipper only), `wait_s` (default 60, at most 90) | `POST /api/gcode` for each line, same guard (during a print only `M105`, `M114`, `M115`, `M119`, `M503` and `M211` with no arguments). Result `{ok, data: {results: [{command, ok, reply, ...}], skipped: []}}`; a refused line has `ok: false, refused: true, sent: false`. Commands in `known_missing_commands`, and probe commands (`G29 G30 G31 G32 M401 M402`) on a board with `Cap:Z_PROBE:0`, are not sent and come back `supported: false`. **Klipper:** Marlin-only commands (`M500 M501 M502 M503 M211 M420 M421 G29 G30 M206 M851 M290 M900 M85 ...`) come back `supported: false` with `alternative` (the Klipper command, text only, never run); `!! ...` replies become `ok: false, error: "Error:..."`; the guard also lets `STATUS` and `GET_POSITION` through during a print; while klippy is not `ready` only reports and `FIRMWARE_RESTART`/`RESTART` are sent; `FIRMWARE_RESTART`, `RESTART`, `SAVE_CONFIG` and `M112` need `confirm: true` |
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
| `get_operation` | `job_id` (optional) | State of a long operation (`running`/`done`/`failed`/`cancelled`) with `progress`, partial `output`, `result`, `error`, `reason`; without `job_id` the running one, else the latest. Same as `GET /api/operations/<job_id>` |
| `cancel_operation` | `job_id` | Heat hold: heaters off, `cancelled`. Wait or timer: stopped. A firmware command cannot be interrupted: cancel-requested, it ends by itself, becomes `cancelled` and heaters go off (the answer says so). Ended already: `already_ended: true` |
| `hold_temperature` | `hotend`, `bed`, `minutes` (required, 0 to 1440), `notify` (default true), `heat_timeout_min` (default 10), `poll_s` (default 30) | Heats through the `set_temperature` checks (limits, Klipper hotend-fan refusal, job guard, safety lock), then a loop (that does not block other tools) polls the temperatures, **re-sends a target that dropped** (`M104`/`M140`), counts `minutes` only while at temperature, and sends Telegram messages when done (`Soak done: 15 min at bed 60 / nozzle 140 C, nozzle 140.0, bed 60.1, 0 target re-sends. Heaters are still on.`) and on trouble (re-send, heater not at target within `heat_timeout_min`, printer halted, link lost). Returns at once with `operation.job_id` and `heater_cutoff_if_host_lost` (firmware specific, see [Disconnect notices](#disconnect-notices)); on Klipper a warning when `[idle_timeout]` can cut a long hold. Heaters stay on after the soak |
| `wait_for` | one of `temp_below` / `temp_above` (+ `which`: hotend or bed), `job_state` (printing, paused, done, cancelled, error, idle, finished, active), `seconds`; `timeout` (3600), `wait_s` (60), `notify` (true), `poll_s` (5) | Waits `wait_s`, then returns the running operation. A Telegram message when met or timed out; the timeout is `failed`. A watcher: never blocks other tools. Temperature waits fail when the link drops or the printer halts |
| `notify` | `message` | Telegram message now; `ok: false` with the reason when Telegram is off or unconfigured |
| `schedule_notification` | `message`, `minutes` (fractions allowed, up to 10080) | A timer operation that sends the message later; cancellable; lost when the app restarts |
| `phone_status` | none | The phone: `battery` (level, charging, plugged, temperature, health), `thermal`, `power` (power save, Doze), `network` (transports, VPN, Wi-Fi RSSI), `storage`, `memory`, `screen`, `app` uptime; unknown values are `null`. Also `service.phone` in `get_status` and `GET /api/status` |
| `probe_point` | `x`, `y` (the probe's position on the bed), `repeat` (1 to 10, default 1), `wait_s` | Nozzle goes to probe XY minus the probe offsets (lifts to Z5 first and after). Marlin `G30` per reading (refused with `M851 Z0`); Klipper `PROBE` or `PROBE_ACCURACY SAMPLES=n` (klippy's own statistics as `firmware_stats`). Each reading has `z_native` (what the probe prints) and `z_logical` (what G-code uses), plus `summary` (mean, min, max, spread), `nozzle_xy`, `probe_offset`, `native_to_logical`, `position`, `temps`, `leveling`. A slow probe returns a running **operation** after `wait_s` (other printer tools are refused meanwhile) |
| `probe_five_point` | `reference` (`center` default, `base`, or a native Z), `min`, `max` (corner probe XY, default 30 and 190), `mesh_min`, `mesh_max` (Marlin: the grid's probe XY, default 30 and 190), `wait_s` | Four corners and the centre: readings (native and logical), `spread` (under 0.3 mm = `level`), height relative to the reference, and `drift` against the stored mesh. `rebuild: true` and a `rebuild` verdict when any drift is above 0.15 mm. Same preconditions and operation behaviour as `probe_point` |
| `probe_trigger_scan` | `x`, `y`, `from_z`, `to_z`, `steps` (coarse to fine), `wait_s` | Marlin only: steps the nozzle down and reads `M119` to find the logical Z where the probe triggers (`M851 Z` is its negative). Leveling off during the scan and restored, probe stowed even on failure, never below logical Z0.1. Klipper: `supported: false`, alternative `probe_point` |
| `probe_deploy`, `probe_stow` | none | Marlin `M401` / `M402`; Klipper `BLTOUCH_DEBUG COMMAND=pin_down` / `pin_up` (unsupported with an alternative for a probe that is not a BLTouch). The result says what the probe reads and what that means |
| `probe_status` | none | `present`, `state` (`open` / `TRIGGERED`), `meaning` for a BLTouch (Marlin reads TRIGGERED when stowed; klippy reads open when stowed and TRIGGERED only when the pin is pushed), `deployed` |
| `paper_step` | `x`, `y` (both or neither), `z`, `allow_low_z` | A guarded move for the paper test: lifts to Z5, moves XY, descends to logical `z`. Never below Z0.1 (to -1 with `allow_low_z`); clamped to the soft limits |
| `probe_calibrate` | `action` (`start`, `step`, `accept`, `abort`, `status`), `x`, `y`, `delta`, `allow_low_z`, `wait_s` | Klipper only: `PROBE_CALIBRATE`, `TESTZ`, `ACCEPT`, `ABORT`. `step` stops at a floor 0.1 mm above the bed as the current z_offset puts it. `accept` queues the new z_offset: `save_settings` with `confirm` writes it and restarts klippy. Marlin: `supported: false` (`paper_step`, `set_home_offset`, `set_setting probe_offset_z`) |
| `set_home_offset` | `z` or `delta` (at most 1 mm per call), `save`, `reissue_z` | Marlin `M206 Z` (negative = nozzle further from the bed; `save` stores with `M500`). Klipper `SET_GCODE_OFFSET Z` (positive = further; this klippy session only). The result's `shift_away_from_bed_mm` has the same meaning on both. The tool re-issues the current logical Z so the nozzle moves |
| `leveling` | `enable`, `profile` (Klipper) | Marlin `M420 S`. Klipper `BED_MESH_PROFILE LOAD=` / `BED_MESH_CLEAR`. `supported: false` (`Cap:AUTOLEVEL`) without a bed mesh |
| `mesh_get` | none | The mesh in one shape: `loaded`, `grid`, `matrix` (rows = Y), `z_min`, `z_max`, `spread`, `bounds` (Marlin: assumed 30..190, `bounds_source` says so), `leveling_on`. Klipper adds `profile`, `profiles`, `saved`, `save_config_pending`, `pending` (a mesh is in klippy's memory only until `save_settings`). Works during a print |
| `mesh_clear` | `confirm` (Marlin) | Marlin: every point to 0 (`M421`, needs `confirm`). Klipper `BED_MESH_CLEAR` (nothing sent when no mesh is loaded) |
| `mesh_set_point` | `i`, `j`, `z`, `relative` | Marlin `M421` (within ±1 mm). Klipper: `supported: false`, alternative `BED_MESH_CALIBRATE` |
| `mesh_verify` | `wait_s` | Marlin only: compares the Z steps `M114` reports at the centre with what the stored mesh and home offset predict (within 10 steps = pass); flags a mesh that holds absolute heights. Klipper: `supported: false`, alternative `probe_five_point` |

The mesh itself is rebuilt with `send_gcode` (`G29` on Marlin, `BED_MESH_CALIBRATE` on Klipper): both are slow commands and come back as an operation after `wait_s`. `hold_temperature` now also reports `keepalives` (Klipper: it re-sends `M104`/`M140` with the same values every quarter of `[idle_timeout]`, silently, so a soak longer than the timeout does not get its heaters cut; `resends` still counts only real drops).

**Batch 5: print safety, files, monitoring** (`server/mcp/PrintSafetyTools.kt`, same result shapes on Marlin and Klipper):

| Tool | Arguments | What it does |
|---|---|---|
| `preflight_check` | `file` (optional), `probe` (default: when homed, a probe exists and nothing blocks motion), `wait_s` | Pass or fail with reasons (`pass`, `verdict`, `failures`, `checks` [{check, status pass/fail/warn/skip, detail}]); nothing printed. Checks: connection (klippy ready), no job or operation, safety lock, the file (exists, temperatures within the heater limits, extrusion bounds inside the soft limits, heats before extruding, homes), hotend fan (Klipper `[heater_fan]`), homed, leveling, and the **stale-mesh guard** (skipped when the file builds a fresh mesh): `mesh_heights` fails a mesh whose mean is above 1 mm (absolute heights); `mesh_offsets` fails when the offsets differ from those this mesh was first seen with (Marlin `M206 Z`/`M851 Z`, Klipper the probe `z_offset`; the first check of a mesh records them in `mesh_fingerprints.json`); `probe_drift` probes the mesh centre and fails above 0.15 mm (`drift = (native Z - base) - mesh`, base `-M206 Z` on Marlin, 0 on Klipper); Marlin also `mesh_verify`. Warnings: `offsets_saved` (Marlin: changed since connect, maybe not `M500`ed; Klipper: `save_config_pending`, a session `SET_GCODE_OFFSET`), `pending_z_offset`, low phone battery, macros in the start code |
| `safe_stop` | `reason`, `lift_mm` (default 10, 0 to 50), `wait_s` | Idempotent. Cancels heat holds, waits for a running firmware command, cancels a job and waits for its end (the cancel lifts `lift_mm` before `M84`), then `M104 S0`, `M140 S0` (Klipper also `TURN_OFF_HEATERS`), `M107`, a lift when no job did one (only when homed and below `lift_mm`), `M84`. Returns `stopped`, `heaters_off`, `lift`, `steppers_off`, `still_hot`, `job` (state before/after, `cancel_info`), `holds_cancelled`. Halted Marlin or klippy not ready: nothing sent (the firmware already cut the heaters). Runs as an operation past `wait_s` (a firmware wait ahead of it) |
| `job_health` | `job_id`, `sample_s` (0 to 10, default 2) | State, progress, `lines_per_s`, resends, pauses, `stalled` (no ok for 30 s outside a firmware wait), `firmware_wait`, `link` errors from the app log during the job, temperature stability (`max_dev`, `mean_dev` over the last 5 min at target; limits 5 C nozzle, 3 C bed), `last_lines_sent`, `issues`, `verdict`. An earlier `job_id`: its history summary (`live: false`) |
| `file_info` | `file` | Slicer, flavor, `estimated_time_s`, filament (mm, g, cm3), layer height and count, temperatures (first, max, macro arguments, header), extrusion `bounds`, `start` (homes, leveling commands and summary, waits, `heats_before_extruding`, macros, first commands) |
| `upload_file` | `name`, `content`, `encoding` (`text` or `base64`), `overwrite` (default true) | Same as `PUT /api/files/<name>` up to about 900 kB; returns `bytes`, `replaced`, `sha256`. Refused for the running job's file |
| `delete_file` | `name` | Same as `DELETE /api/files/<name>`; refused for the running job's file |
| `get_temp_history` | `minutes` (default 10, at most 60), `max_points` (default 300) | The `GET /api/temps` log, thinned, with min/max/last per heater |

**Cancel (batch 5 fix):** `cancel` (MCP and `POST /api/cancel`) waits up to about 2.5 s for the stop sequence and answers `state: "cancelled"`; when it cannot yet, `state: "cancelling"` with the raw state in `job_state`. Marlin sends `M410` first (empties the planner, so the head stops at once); Klipper has no planner flush short of `M112`, so about a second of queued moves finish (`motion_stop` says which, `cancel_info.quickstop` what was sent). Inside a firmware wait (`M109`, `M190`, `M400`, `G4`, `G28` ...) `firmware_wait` names it: it cannot be interrupted and the stop follows it. The job object gains `cancelling`, `cancel_info` and, when the first write of a job failed and was retried once, `first_write_retry`.

**Batch 6: diagnostics and operations.** Same tools and result shapes on Marlin and Klipper (`server/mcp/DiagnosticsTools.kt`). The tests that move, heat or spin go through the batch 1 gates (job guard, safety lock, running operation, Klipper not ready) and the batch 1 paths (`move`'s guarded move, `set_temperature`'s limits and hotend-fan rule). Logs and config never carry the API token, the Telegram bot token, the GoDaddy credentials, the keystore password or private keys (`service/DiagLog.kt` redacts every line when it is written and again when it is read).

| Tool | Args | Does |
|---|---|---|
| `fan_test` | `seconds` (1 to 10, default 3) | Each fan the host can command (Marlin `M106` index 0, Klipper `[fan]`) at full speed for `seconds`, then back to its previous speed. Automatic fans (hotend, controller) are listed with their rule and, on Klipper, their reported speed. Returns `prompt`: the question for the person at the printer (which fans moved) |
| `extrude_test` | `mm` (default 10, at most 50), `speed` (mm/s, default 2, at most 10), `temp` (default 200, at least 170), `keep_hot`, `wait_s` | Heats if needed through the `set_temperature` path and waits, then `M83`, `G1 E<mm> F<speed*60>`, `M400` (and `M82` back), then puts the previous target back unless `keep_hot`. Refuses `temp` below 170 C and a homed nozzle below Z1; homing is not needed. Heating past `wait_s` returns a running operation (its `result` is the tool's result; `cancel_operation` stops the heat wait) |
| `axis_test` | `axis` (x, y, z), `mm` (0.5 to 50, either sign, default 10) | The guarded move out and back: needs homing, clamps to the soft limits, lifts to Z5 before X/Y, never below Z0.1. Returns `start`, `turning_point`, `end`, `moved_mm`, `returned` |
| `driver_status` | none | Per driver: `axis`, `connection` (ok, error, suspect, unknown) and `connection_detail`, `enabled`, `current_ma`, `mode` (stealthchop / spreadcycle), `microsteps`, `errors` (ot, s2ga, s2gb, s2vsa, s2vsb), `warnings` (otpw, temperature pre-warnings), `ok`; plus `all_ok` and a one-line `summary`. Marlin: `M122` parsed (`Testing X connection... OK` or `Error: All LOW/HIGH`, and the `TMC_DEBUG` table when the build has it); refused during a job and with the safety lock on (M122 is not read-only); no Trinamic drivers gives `supported: false` (`needs: command:M122`). Klipper: klippy's `[tmcXXXX]` objects in-process (`klipper_link.drivers_json`: `get_status()`, the configured fields, one live `DRV_STATUS` read per driver as the connection test); works during a print; no TMC sections gives `supported: false` |
| `get_log` | `since` (seconds back, default 3600, or epoch ms), `level` (debug, info, warn, error), `grep`, `limit` (default 100, at most 500), `source` (`app` or `klippy`) | `app`: this process's logcat merged with the app's own ring (HTTP errors and slow requests, USB/link failures, connect failures, connection actions), newest last, plus `last_usb_failure`, `usb_failure_now` and `heartbeat`. `klippy`: the tail of klippy's log (Klipper only, no timestamps). Secrets come back as `<redacted>` |
| `service_health` | none | `response_time_ms` (service info, status build, a printer `M105` round trip, this call), `http` (requests in the last 10 min as the server saw them: count, median and max ms, 4xx/5xx, slowest), `usb_errors` (last 10 with timestamps), `connection`, uptimes, wake lock, Wi-Fi lock, Doze, battery optimisation, `network` (Wi-Fi, VPN, `tailscale.tailnet_address_present`), `heartbeat`, and `symptoms` (id, detected, detail): `slow_responses_about_20s`, `recent_app_restart`, `slow_printer_link`, `recent_usb_failures`, `no_wifi_lock`, `doze`, `battery_optimisation`, `no_wake_lock_during_job`, `vpn_down_while_restricted`. `status` is `ok` or `degraded` |
| `connection` | `action` (`status` default, `connect`, `disconnect`, `reset_board`), `confirm` | `link_up`, `state`, `reason` in plain words and `check` (what the person should look at) when the link is down, `usb_detected`, `usb_permission`, `last_usb_failure`. `reset_board` needs `confirm`: CH340 board a DTR pulse; native-USB Marlin board `M997` (unsupported when the build lacks it: power-cycle); Klipper `FIRMWARE_RESTART` and a reconnect. `disconnect` and `reset_board` are refused during a print job; `reset_board` also while an operation, a hold or a wait runs (the same rule as `restore_settings` and `reboot_board`) |
| `get_config` | `key` (optional) | The app settings on the allow-list with `settable`; secrets only as `api_token_set`, `telegram_token_set`, `telegram_chat_id_set`, `godaddy_credentials_set`, `acme_email_set` |
| `set_config` | `key`, `value` | Only: `keep_awake`, `auto_connect`, `idle_temp_poll`, `idle_shutdown_s`, the notification settings, `telegram_enabled`, the pause/park settings. Refused with the reason: `real_safety_lock`, `nozzle_max_c`, `bed_max_c`, `backend`, listeners, TLS, access restrictions and every secret. Returns `previous` and `current` |
| `tls_status` | none | `GET /api/tls` without the e-mail (`acme_email_set` instead), `days_left` rounded, `last_renewal_iso` and a one-line `summary` |

**Batch 7: firmware and flashing** (`server/mcp/FirmwareTools.kt`, backups in `SettingsBackups.kt`; same shapes on both firmwares). The app never writes firmware: the board cannot receive a file over USB (`BINARY_FILE_TRANSFER:0`), so the SD card goes through a laptop (`tools/flash_prepare.py`, below).

| Tool | Arguments | What it does |
|---|---|---|
| `firmware_info` | none | Marlin: a fresh `M115` (`firmware_name`, `version`, `build_date`, `machine_type`, `capabilities`) matched against the known images (Ender 3 stock Marlin 1.1.6.2; SKR Mini E3 V3.0 as shipped, Oct 11 2022; BTT `firmware-ender3`, `-bltouch`, `-bltouch-for-z-homing`, Mar 2022): `identified` `exact` (`known_image`), `ambiguous` (`candidates`, `how_to_tell`) or `unknown`. Klipper: `klippy` (version, state) and `mcu` (`version` = klippy's `mcu_version`, `build_versions`, `mcu` type, `clock_freq`, `matches_host`); `identified` `exact` when the MCU image comes from the app's klippy revision, `mismatch` otherwise (with a rebuild warning). Read-only |
| `backup_settings` | `name` (default `<firmware>-<yyyyMMdd-HHmmss>`; letters, digits, `.`, `_`, `-`) | Marlin: the `M503` command lines; Klipper: printer.cfg byte for byte (its SAVE_CONFIG block holds the saved calibration; SET_* values and items still pending for SAVE_CONFIG are not in it, a warning says so). Stored in the app's private files as `settings-backups/<name>.json` with `sha256`, `build`, `summary`. An existing name is refused (never overwritten). Read-only on the printer |
| `restore_settings` | `name`, `confirm` | Without `confirm`: a preview (`preview: true`, `refused: true`; Marlin `commands`, `skipped`, `differences_before`; Klipper `save_config_changes`), nothing changes. Refuses a backup that fails its checksum (`checksum_ok: false`), one from the other firmware, and runs nothing during a print, with the safety lock on, or while an operation (a firmware command, a hold, a wait) runs. Before changing anything it saves the current settings as `pre-restore-<date>` (`previous_backup`). Marlin: re-sends the lines (mesh points as `M421`, `M420` last), reads `M503` back and only when it matches sends `M500` (`verified`, `saved`); a different build is a warning (re-measure the offsets). Klipper: writes printer.cfg through a temporary file (checksum checked), keeps the old file as `printer-<date>_<time>.cfg` (`previous_copy`), then `RESTART` and reconnect (heaters off, nothing homed); `verified` = printer.cfg matches the backup after the restart, `klippy_state`, `probe_z_offset`. A file already identical is not written and klippy is not restarted (`identical: true`). Works while klippy is not ready. Without `name`: the list of `backups` |
| `post_flash_check` | `expected_build`, `expected_capabilities` (list of names, or `{name: bool}`), `backup` (default: the newest backup of this firmware) | `checks` `[{check, ok, detail}]` (`ok: null` = not checkable): `build_is_expected`, `capability_<NAME>` (Marlin default: the identified image's), `settings_match_backup` (Marlin `M503` lines, Klipper printer.cfg checksum), Klipper `klippy_ready` and `mcu_matches_klippy`, `endstops_read`, `fans_read`, `temperatures_plausible`; plus `build_now`, `build_then`, `build_changed`, `passed`, `to_redo` (reconnect for the new build, restore or re-measure offsets and the mesh, rebuild the MCU image ...). Read-only |
| `reboot_board` | `confirm` | Only on the simulated backends (`fake`, `sim-usb`, `sim-cdc`, `fake-klipper`, `sim-klipper`): on a real board it is refused, nothing sent, with the power-cycle alternative. Marlin: the controller's deliberate reset, then it watches for the boot banner (`restarted`, `evidence`); Klipper: `FIRMWARE_RESTART` and reconnect. Refused during a print, with the safety lock on and while an operation runs |
| `sd_card` | `action` (`status` default, `list`) | Marlin: `M21`, then `M20` (`M20 L` when the board reports `LONG_FILENAME`); lists only G-code (`files`), and says `firmware_bin_present` / `firmware_cur_present` (firmware.bin still there after a power cycle = not flashed). Refused during a print and with the safety lock on. Klipper: `supported: false` (klippy does not see the board's card), alternative `list_files` and the laptop helper |

**Laptop helper `tools/flash_prepare.py`** (not part of the app; it never flashes and never writes to a card): `prepare IMAGE [--device /dev/sdX1] [--stage DIR]` checks the image (a `.bin`, its size, an STM32 vector table with the bootloader offset), stages it as `firmware.bin` with its sha256, lists the removable cards from `lsblk`, refuses a device that is not removable, not FAT32 or over 32 GB, and prints the mount, copy, `sha256sum`, sync and unmount commands for you to run. `verify --mount DIR [--sha256 HEX]` says whether firmware.bin became FIRMWARE.CUR. `self-test` checks itself without any device.

**Result convention (new tools):** `{"ok": true, "data": {...}, "warnings": []}`; not possible on this firmware `{"ok": false, "supported": false, "reason": "...", "needs": "Cap:Z_PROBE"}`; on Klipper the unsupported result also carries `"alternative": "BED_MESH_CALIBRATE ..."` (text, the tool does not run it); refused or failed `{"ok": false, "error": "..."}`. The nine older tools keep their original shapes. Tools live one file per group in `app/src/main/java/com/javcabr/printerbridge/server/mcp/`, listed in `McpRegistry.kt`. The server `instructions` are built from the capability profile at each `initialize`, and `serverInfo` carries `schema_version`. Board and firmware build quirks are in `app/src/main/assets/quirks.json`.

Tool results come back as a text block containing the same JSON as REST. Errors set `isError: true` and put `ExceptionName: message` in the text. Raw G-code is available through `send_gcode`; config, moves, temperatures, probing and mesh are still REST only until later batches.
