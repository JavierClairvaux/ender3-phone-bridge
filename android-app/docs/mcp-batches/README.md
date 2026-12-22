# MCP build batches: how to use these files

The full spec is `../MCP-ROADMAP.md` (about 270 lines). **Do not load it for a build session.** Load this file
plus **one** batch file (`batch-N-*.md`, each self-contained, about 1 page). Build in order; each batch leaves the
app working and shippable.

| Batch | File | Adds | Depends on | Size |
|---|---|---|---|---|
| 0 | batch-0-foundation.md | capability profile (version awareness), `send_gcode`, `board_info`, `server_info`, `unsupported` convention, instructions rewrite | none | M |
| 1 | batch-1-heat-motion-settings.md | temperatures, moves, steppers, fans, endstops, settings read/write/save, richer status, **phone status (battery, thermal, network)** | 0 | M |
| 2 | batch-2-async-timers.md | async operations, `hold_temperature`, `wait_for`, notifications, **phone alerts (low battery, throttling, network)**, **disconnect notices only when a print or soak is active (silent when idle)**, the 140 s limit | 0 | M |
| 3 | batch-3-probe-leveling.md | probe, paper test, offsets, leveling switch, mesh read/edit/verify | 0, 1 | M |
| 4 | batch-4-mesh-and-tuning.md | `mesh_rebuild`, `level_step` (direction and remaining error, no turn counts), `pid_autotune` | 2, 3 | M |
| 5 | batch-5-print-safety-files.md | `preflight_check`, `safe_stop`, `job_health`, files, `file_info`, temp history, cancel fix | 0, 1, 3 | M |
| 6 | batch-6-diagnostics-ops.md | fan/extrusion/axis tests, driver status, logs, service health, config, TLS, connection | 0, 1 | S |
| 7 | batch-7-firmware-flash.md | `firmware_info`, settings backup/restore, `post_flash_check`, `reboot_board`, laptop `flash_prepare` | 0, 1 | M |
| 8 | batch-8-resource-prompts.md | operating-guide resource, workflow prompts, quirks registry content, changelog | 0 to 7 | S |
| 9 | batch-9-extras.md | babystep, print overrides, local slicer MCP (optional) | 5 | S |

Size: S = under 5 tools, M = 5 to 10 tools. A session builds one batch; if it runs long, stop at a tool boundary
and tick what is done in `PROGRESS` below.

## Shared rules (apply to every batch)

- **Code:** tools are registered in `McpHandler.kt` (`tools` list, each `Tool(name, description, schema, run)`);
  the behaviour lives in `PrinterController` (`ctl()`), REST routes in `ApiServer.kt`. Add the controller
  method first, then the REST route if useful, then the MCP tool. Keep tool results as JSON text.
- **Result shape:** `{"ok": true, "data": {...}, "warnings": []}`; unsupported by this firmware:
  `{"ok": false, "supported": false, "reason": "...", "needs": "Cap:Z_PROBE"}`; never send an unknown command.
  Motion tools also return `position`, `temps`, `leveling` (on/off).
- **Safety (server-side, not the caller's job):** keep the existing job guard (no home, motion, heater
  commands during a print) and the real-printer safety lock; clamp to soft limits; lift to Z5 before an XY move
  near the bed; paper-test moves never below logical Z0.1; nozzle heating only with the hotend fan able to run;
  `confirm: true` for `M502`, `reset_board`, EEPROM-wide changes.
- **Printer facts every tool must respect** (full list: `../MCP-ROADMAP.md` section 4): logical Z = native Z +
  `M206`; `G30` prints native; leveling adds the mesh to every Z move and comes back ON after every `G28`;
  clockwise from below raises a bed corner; `z_probe: TRIGGERED` when stowed or pushed, `open` when deployed.
- **Tests:** `tools/e2e_fake.py` runs the API and MCP against the fake backend (extend it with each tool);
  add one real-printer smoke check per batch, listed in the batch file. Instrumented tests live in
  `app/src/androidTest/.../PrinterBridgeInstrumentedTest.kt`.
- **Build and deploy** (the live phone app id is `com.example.chaquopyspike`, not `com.javcabr.printerbridge`;
  never uninstall the live app): `./deploy_phone.sh build com.example.chaquopyspike`, then
  `APP_ID=com.example.chaquopyspike ./deploy_phone.sh install` and `start`. Wireless-debugging port changes;
  connect with `adb connect <phone-ip>:<port>`.
- **Docs to update per batch:** the MCP table in `../API.md`, the tool list in `../USAGE.md` if user-facing, the
  `PROGRESS` table below, and the knowledge-base note "Printer Bridge MCP Roadmap". Do not commit or push
  without being asked.
- **Definition of done for a batch:** every tool in the batch has a schema, a description that says what it
  refuses and why, a fake-backend test, and (where it moves or heats) a real-printer smoke check run with a
  person at the printer.

## PROGRESS (tick when done; add date and commit)

| Batch | Status | Date | Commit | Notes |
|---|---|---|---|---|
| 0 | done | 2026-10-30 | 22477ea | Branch `mcp-batch-0`, not merged. Fake-backend e2e 83/83; real SKR checked over MCP (board_info, send_gcode batch + wait_for_moves, learning of missing commands, newline rejection). Not run on the real printer: `send_gcode G28` refused during a print. Also fixed: unread body on 401/403/404 poisoned kept-alive connections. |
| 0 (Klipper) | done | 2026-12-05 | 41264f8 | **Klipper support, batch 0**, branch `klipper-mcp-batch-0` (on `klipper-feasibility`). `board_info` built from klippy (`klipper_link.profile_json`), `send_gcode` Klipper gate (Marlin-only refusal with `alternative`, `!!` mapping, `confirm`, not-ready refusal), `server_info`, instructions, quirks entry. Tested on the text-level `fake-klipper` backend (`tools/e2e_klipper_fake.py`) and klippy's fake MCU. Not run on a real Klipper board. **Batches 3, 4 and 7 assume Marlin and need a Klipper rewrite** (see below). |
| 1 (Marlin and Klipper) | done; Klipper smoke-checked on the real printer 2026-12-09, Marlin not run on hardware | 2026-12-07 | 240a8b6 | Branch `klipper-mcp-batch-1` (from main 41264f8), merged into main. `set_temperature cooldown move park steppers endstops fan get_settings set_setting save_settings reset_settings phone_status`, richer `get_status` (`machine`, `service.phone`). Same result shapes on both firmwares; firmware parts behind `printer/MachineBackend.kt` (Marlin: parsers for M503/M119/M114 in `MarlinParsers.kt`; Klipper: klippy's objects in-process via `klipper_link.status_json` / `endstops_json`). Tests: `tools/e2e_fake.py` 139/139 (Marlin, batch 0 + 1), `tools/e2e_klipper_fake.py` 103/103 on `fake-klipper` and 65/65 on `sim-klipper` (real klippy, fake MCU; no heat waits). **Real Klipper (SKR Mini E3 V3 + BLTouch), with a person at the printer:** get_status/get_settings/endstops/phone_status, heat to 60 C with the heatbreak fan on above 50 C, part fan 0/255/0, cooldown, home, safe move to the centre, low-Z refusal, park. Fixed from that run: park command list, home position read-back, a false hotend-fan warning. Second run, same day: BLTouch reads `open` stowed and deployed and `TRIGGERED` only when the pin is pushed (a pushed deployed pin then needs `BLTOUCH_DEBUG COMMAND=reset`), bed to 50 C, nozzle 200 C, extrude 5 mm and retract 5 mm, cold-extrusion refusal at 39 C, and two real `save_settings` runs (a throwaway `BED_MESH_PROFILE SAVE` then `REMOVE`): klippy restarted, the app reconnected on its own, `halted` stayed false, the position went unknown. After a restart the default mesh is not loaded at once (load it with `BED_MESH_PROFILE LOAD=default`). Also on the real Klipper: `set_setting` max_accel, pressure_advance and gcode_offset_z (applied, read back, restored), the probe z_offset and PID refusals with their alternatives, the range check, and the over-limit heater refusal. Telegram: a restart the app asked for (RESTART, FIRMWARE_RESTART, SAVE_CONFIG) sends one specific `klipper_restart` message instead of a generic printer error (checked on the real printer). Hotend fan: on Klipper `set_temperature` refuses a nozzle target above 50 C when printer.cfg has no `[heater_fan]` for the extruder (or klippy did not report its fans), nothing sent; on Marlin the fan state cannot be read, so it stays a warning. Tested on the fakes; on the real printer the fan is commanded on at 70 C (klippy reports 255). **Not run on real hardware:** Marlin of any kind. |
| 2 (Marlin and Klipper) | built and tested on the emulator; Klipper smoke-checked on the real printer 2026-12-14 (bed and nozzle soaks, target takeover, idle-timeout re-send, USB unplug idle and during a soak, wait_for, timers, notify, a 25-point BED_MESH_CALIBRATE); Marlin not run on hardware | 2026-12-10 | 248d89e | Branch `klipper-mcp-batch-2` (from main). Operation registry (one exclusive op: an async G-code command; `hold_temperature`, `wait_for` and timers are watchers and never block, and a heater command from anyone else ends a hold for that heater instead of being fought), `get_operation`, `cancel_operation`, `hold_temperature`, `wait_for`, `notify`, `schedule_notification`; `/api/gcode` and `send_gcode` return an operation (202) instead of a 120 s timeout and 409; REST `/api/operations*`. Disconnect notices rewritten (`notify_disconnect` active_only/always/off, debounce, follow-ups, idle-long) and the cut-off is stated honestly (Marlin `M85` seconds left; Klipper 3 s heater `max_duration`, no countdown, `[idle_timeout]` reported separately). Phone alerts (battery, throttling, Wi-Fi/VPN, slow). Tests (emulator): Marlin 248/248, fake-klipper 218/218, sim-klipper 96/96; checks in `tools/e2e_batch2.py`, shared by `e2e_fake.py` and `e2e_klipper_fake.py`. Not run on hardware: everything (Marlin never; Klipper not in this session). Not simulated: VPN drop. |
| 3 (Marlin and Klipper) | built and tested on the emulator; Klipper smoke-checked on the real printer 2026-12-16 (probe_point repeat, probe_five_point, a BED_MESH_CALIBRATE past wait_s, other tools refused meanwhile); not yet on hardware: the soak during a mesh, probe_calibrate, set_home_offset, leveling, mesh_clear; Marlin never | 2026-12-15 | 9fa66d2 | Branch `klipper-mcp-batch-3` (from main 4e5d547). `probe_point probe_five_point probe_trigger_scan probe_deploy probe_stow probe_status paper_step probe_calibrate set_home_offset leveling mesh_get mesh_clear mesh_set_point mesh_verify` (`server/mcp/ProbeTools.kt`), same result shapes on both firmwares, native and logical Z on every reading; no-equivalent cases answer `supported:false` + `alternative` (Klipper: trigger_scan, mesh_set_point, mesh_verify; Marlin: probe_calibrate). The mesh is rebuilt through `send_gcode` (`G29` / `BED_MESH_CALIBRATE`, slow commands); `PROBE` joined the slow list. **Carried over, done:** item 5 Klipper hold keep-alive (`keepalives`, every idle_timeout/4, through `applyTargets`, silent, `resends` untouched); item 6 one source for `ch340_serial.py` (`legacy/`, copied by Gradle `syncCh340`, app copy git-ignored). Tests: `tools/e2e_batch3.py` shared by both suites; Marlin 313, fake-klipper 296, sim-klipper 107 checks. **Found on the real printer:** klippy e6c3e65 prints `probe: at X,Y bed will contact at z=` (a bed height, about 0 when calibrated), not the trigger height the fake first printed; fixed in the parser and the fake. **Still to do at the printer:** a soak running during a mesh (needs heaters), probe_calibrate with paper, set_home_offset, leveling off/on, mesh_clear. |
| 4 | todo | | | |
| 5 | todo | | | |
| 6 | todo | | | |
| 7 (Marlin and Klipper) | built and tested on the emulator; not run on hardware (nothing in it flashes or reboots a real board) | 2026-12-22 | uncommitted | Branch `klipper-mcp-batch-7`. `firmware_info backup_settings restore_settings post_flash_check reboot_board sd_card` (`server/mcp/FirmwareTools.kt`, `SettingsBackups.kt`), same shapes on both firmwares; laptop helper `tools/flash_prepare.py` (prepares and prints the card commands, never writes a card or flashes; `self-test`). Backups: JSON in the app's private files with a sha256 of the payload (Marlin `M503` lines, Klipper printer.cfg byte for byte); restore previews without `confirm`, refuses a bad checksum or the other firmware, saves a `pre-restore-*` backup first; Marlin re-sends the lines (mesh as `M421`), checks `M503`, then `M500`; Klipper writes printer.cfg atomically (old file kept as `printer-<date>_<time>.cfg`), `RESTART`, reconnects, verifies. `reboot_board` acts only on the simulated backends. `sd_card` is Marlin only. Not built: the `flash_firmware` prompt (no MCP prompts yet, batch 8). Fakes: FakeMarlin `M21`/`M20`/`M906`; FakeKlipper a real printer.cfg read at start and rewritten by SAVE_CONFIG, `FAKE_MCU_VERSION`; `klipper_link` reports the MCU's build versions and type. Tests: `tools/e2e_batch7.py`; Marlin 337, fake-klipper 314, sim-klipper 115 checks. **Still to do at the printer (Klipper, the real board):** `firmware_info`, `backup_settings`, `post_flash_check` (read-only), then `restore_settings` of an unchanged backup (identical, no restart) and of a backup after a throwaway change (RESTART, reconnect, `verified`), with printer.cfg backed up by adb first; `sd_card` on Marlin never. A real flash with `flash_prepare.py` is the batch file's smoke check and needs the user. |
| 8 | todo | | | |
| 9 | todo | | | |

## Klipper notes for the later batches (added with Klipper support, batch 0)

Tools must work through `ctx.requireCap(...)` / `ctx.requireCommand(...)` (both know Klipper) and branch on `ctx.ctl().profile?.isKlipper`.
A Klipper profile comes from klippy (`board_info`), not from M115/M211/M503; Marlin-only commands are refused with an `alternative`.
- **Batch 1** (heat, motion, settings): done for both firmwares, see `../KLIPPER.md` ("MCP on Klipper (batch 1)") and the PROGRESS row.
- **Batch 3 (probe, leveling): needs a Klipper rewrite.** Use PROBE, PROBE_ACCURACY, BED_MESH_CALIBRATE / BED_MESH_PROFILE / BED_MESH_CLEAR, PROBE_CALIBRATE and TESTZ; `G30`, `M401/M402`, `M420`, `M206/M851` do not exist.
- **Batch 4 (mesh rebuild, tuning): needs a Klipper rewrite.** BED_MESH_CALIBRATE + BED_MESH_PROFILE SAVE, PID_CALIBRATE; SAVE_CONFIG restarts klippy (heaters off, link re-established); no base-height subtraction (the mesh is relative).
- **Batch 7 (firmware flash): needs a Klipper rewrite.** A Klipper MCU image from an SD card (or `make flash`), `firmware_info` from klippy's `mcu_version`, no Marlin M-codes (M115 capabilities, M502, M500).
