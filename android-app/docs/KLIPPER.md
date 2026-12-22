# Klipper backend

The app can drive a printer that runs Klipper. klippy (Klipper's host software) runs **inside the app**, in the
embedded Python, and the app talks to it in the Marlin G-code dialect klippy offers on its G-code port (the way
OctoPrint drives Klipper). So the controller, job streaming, pause/resume/cancel, the dashboard, Telegram, REST and
MCP all work unchanged.

Status: built and tested against klippy's own fake MCU, and against Klipper's real firmware (host build) over the
USB relay on the emulator. **Running on the phone against a real SKR Mini E3 V3.0 with a BLTouch** since December 2026:
MCP batches 1 and 2 were smoke-checked on it (heating, moves, settings, soaks, waits, unplugging the USB cable, a
25-point `BED_MESH_CALIBRATE`); see the PROGRESS table in `mcp-batches/README.md` for the dates.

## Detection

| Layer | What it looks at | Result |
|---|---|---|
| USB ids and descriptor strings (`UsbCatalog`) | `1d50:614e`, or manufacturer/product containing "Klipper" | `FirmwareHint.KLIPPER` -> `KlipperConnection` |
| `M115` reply (`BoardInfo`) | `FIRMWARE_NAME:Klipper` | `board.kind = klipper` |

A Marlin board never takes the Klipper branch: the CH340 Ender 3 board and the Marlin SKR Mini E3 V3.0 go through
exactly the code they always did. A CH340 board cannot be told apart by USB id, so a CH340 board running Klipper is
**not** detected (it would need a probe at connect time); the SKR Mini E3 V3.0 is the target.

## Build

The default build is unchanged and has no Klipper in it. Klipper is GPLv3 and stays out of this repository: pass a
checkout.

```
./gradlew assembleDebug -PklipperDir=~/klipper [-PklipperSimDict=/path/to/klipper.dict] [-Pabi=arm64-v8a]
```

* `-PklipperDir` bundles `klippy/**/*.py` as assets, builds klippy's C helper with the NDK (`src/klipper/Android.mk`,
  needs NDK 27.2.12479018, no CMake) and installs `greenlet cffi jinja2 markupsafe pyserial` for Python 3.13.
  Without it a board that reports Klipper is refused with "this build does not include Klipper".
* `-PklipperSimDict` adds a `klipper.dict` (Klipper built with `test/configs/linuxprocess.config`) for `sim-klipper`.
* Klipper revision tested: `e6c3e65`. If its `chelper/__init__.py` SOURCE_FILES list changes, update `Android.mk`.

On first use klippy is copied to `files/klipper/klippy` and `files/klipper/printer.cfg` is seeded from
`assets/klipper/printer.cfg`. That config is a **starting point for the SKR Mini E3 V3.0 + BLTouch, not tuned**: run
`PID_CALIBRATE`, `PROBE_CALIBRATE`, check the part-fan polarity, then `SAVE_CONFIG`. It homes Z on the probe, which
fixes "G28 Z presses the nozzle into the plate". The nozzle `max_temp` is 240 (the PTFE hotend limit).

## Backends for testing

| Backend | What it is |
|---|---|
| `sim-klipper` | klippy with its built-in fake MCU (`-o`/`-d` debug output). The whole app path, no board. Temperatures stay at 0 (the fake ADC), so a job must not wait for heat. |
| `sim-klipper-usb` | the real relay to Klipper's own firmware: `tools/klipper_sim_mcu_bridge.py klipper.elf` runs it on the laptop, `SimKlipperUsbIo` reaches it over TCP (`--es sim_mcu_addr 10.0.2.2:28555` from the emulator). No GPIO, so it uses the pin-less `sim-usb-printer.cfg` (it can run dwells and `M400`, not moves). |

A firmware built for Android with clang does **not** work as the simulated board (it never answers `identify`; Klipper
relies on GNU ld section handling), so the simulated MCU runs on the laptop.

## How it fits together (`python/klipper_link.py`)

* G-code: a socketpair whose klippy end is klippy's `gcode_fd`. Replies are `ok`, `ok T:.. /.. B:.. /..`, `// ..`, `!! ..`;
  klippy acks every command, errors included.
* Board: a pty pair. klippy gets the slave side; a relay thread pair moves bytes between the master side and the Kotlin
  `UsbIo` (the same userspace USB as the Marlin CDC backend; the phone kernel has no CDC-ACM driver).
* `open()` waits until klippy reports `Ready` (`STATUS`). klippy answers `M115` before it has reached the MCU, so an
  `M115` reply alone is not "connected".
* Patches applied from Python, klippy's files are not edited: `signal.signal` is a no-op off the main thread; klippy's
  C helper is the packaged `.so`; `util.create_pty` and `SerialReader.connect_uart` use our fds; `util.get_git_version`
  returns the bundled revision (no git on the phone); `os.getloadavg` is provided (missing in Chaquopy's Python, and
  klippy's statistics timer shuts the printer down without it); `klippy.Printer` is subclassed to keep a handle.
  `os.openpty()` fails in Chaquopy's Python, so `/dev/ptmx` is opened directly.

## Differences from Marlin that the app handles or knows about

* A Klipper fault (`// Klipper state: Shutdown` / `Disconnect`) halts the controller and fails the job, like Marlin's
  "Printer halted". Reconnecting starts a fresh klippy. `resetBoard` is refused: use `FIRMWARE_RESTART` (the USB
  device re-enumerates, then reconnect) or power-cycle.
* Temperatures: Klipper prints `T0:` (and `B:` first); the parser accepts `T:` and `T0:`.
* No `busy:` lines: a long `G28` delays the answer to a queued `M105`. No `M85` (Klipper answers "Unknown command",
  which the controller learns); the Pico/relay cutoff is still the last line of defence.
* The safety lock allows Marlin's read-only set (`M115 M105 M503 M114 M119`, `M211` without arguments) plus Klipper's `STATUS` and
  `GET_POSITION`, both only without arguments. Everything else is refused, including Klipper commands that look read-only
  (`QUERY_ENDSTOPS`, `HELP`) and all of `FIRMWARE_RESTART`, `SAVE_CONFIG`, `SET_*`, so the lock holds.
* Not supported in Chaquopy: features that fork with `multiprocessing` (delta calibration, input shaper, accelerometers).
  Bed mesh, probing and PID calibration do not.
* MCP batch 0 is adapted (see "MCP on Klipper" below). The Marlin-specific tools of later batches (3, 4, 7) are not.

## MCP on Klipper (batch 0)

`board_info` is built from klippy itself, not from M115/M211/M503: `KlipperHost.profile_json()` (Python) collects, on klippy's
reactor thread, the state and message, version, probe type and x/y/z offsets, bed_mesh profiles and grid, heater min/max temperature,
stepper limits, `max_velocity`/`max_accel`, `safe_z_home` and the MCU. `PrinterConnection.klipperProfile()` hands it to
`CapabilityProfile`, which answers with the same keys as on Marlin (`firmware: "klipper"`, `backend: "klipper"`, `host: "in-app"`,
`limits`, `mesh_grid`, `probe_present` ...) plus a `klippy` block. It is refreshed on every `board_info`, `server_info` and `send_gcode`
call, because klippy's state changes after connect.

`send_gcode` on Klipper (`FoundationTools.klipperGate`): a Marlin-only command (`KlipperCompat.MARLIN_ONLY`: M500 M501 M502 M503 M211 M420
M421 G29 G30 G31 G32 M401 M402 M206 M851 M290 M900 M85 M48 M123) is not sent. It returns
`{"ok": false, "supported": false, "reason", "needs": "command:M500", "alternative": "SAVE_CONFIG ..."}`; the alternative is text only. `!! ...` replies
become `ok: false, error: "Error:..."`; `// Unknown command:"X"` is learned into `known_missing_commands` like on Marlin. `FIRMWARE_RESTART`,
`RESTART`, `SAVE_CONFIG` and `M112` need `confirm: true`. While klippy's state is not `ready` only reports (M105 M114 M115 STATUS GET_POSITION
HELP) and `FIRMWARE_RESTART`/`RESTART`/`M112` are sent. The job guard and the safety lock are unchanged (STATUS and GET_POSITION without
arguments count as read-only). Test backend: `fake-klipper` (`printer/FakeKlipper.kt`, no Python), suite `tools/e2e_klipper_fake.py`.

Known bug (still true for the REST `/api/gcode`; fixed for the MCP, which reconnects by itself after `RESTART`, `FIRMWARE_RESTART` and `SAVE_CONFIG`, see "MCP on Klipper"): after a klippy restart the controller stays `halted` until `POST /api/connection` disconnect + connect. Only
`FIRMWARE_RESTART`/`RESTART` are let through the halted check so the way out exists.

## MCP on Klipper (batch 1)

Same tools and result shapes as Marlin; what is different underneath (`printer/MachineBackend.kt`, `server/mcp/HeatMotionTools.kt`):

* **State is read in-process, not parsed.** `klipper_link.status_json()` runs on klippy's reactor thread and returns temperatures, toolhead position and `homed_axes`, `gcode_move` (homing origin), fans, probe, `bed_mesh`, stepper enables, stepper `rotation_distance`/`microsteps`, PID values from the loaded config and `save_config_pending`. `endstops_json()` does what `QUERY_ENDSTOPS` does (under klippy's G-code mutex, so it queues behind a G28) plus `probe.cmd_helper.query_endstop`. klippy names endstops after the steppers (`stepper_x`); the tool reports `x`, `y`, `z`, `z_probe` and keeps the klippy names in `raw`. With Z homing on the probe, `z` is the probe pin itself. The BLTouch polarity (stowed vs deployed) is reported as klippy reads it, not assumed. `get_status` shows the cached `machine` block; the in-process queries never touch the G-code port, so they work during a print (the endstop query is refused during a job).
* **Limits.** `move`/`park` use klippy's `axis_minimum/maximum` shifted by the gcode homing origin (Z min is -3 here, so the app's "no Z below 0.1" rule is what protects the bed). `set_temperature` refuses above printer.cfg `max_temp` minus 10 C (max_temp is a shutdown trip point; PID overshoot would reach it). Nothing sends `G28` and the Marlin nozzle-into-the-plate workaround is not used: Z homes on the probe.
* **Not the same as Marlin** (verified against the bundled klippy, `e6c3e65`): no `M17` (`steppers enable` is `supported:false`, alternative `SET_STEPPER_ENABLE`); `M84`/`M18` take no axes and switch off every motor, after which klippy forgets the homing (the app clears `position.known`); `M106` has no `P` (only the `[fan]` section, index 0; heater_fan and controller_fan are automatic and listed from the config); there is no `M503`/`M500`/`M502`/`M206`/`M851`.
* **Settings.** `get_settings` fills the same keys as Marlin's (`steps_per_mm` from `rotation_distance` and `microsteps`, `home_offset` from the homing origin, `probe_offset`, `pid`, `mesh`, `accel`, `motor_current`) and adds `rotation_distance`, `microsteps`, `square_corner_velocity`, `save_config_pending`; keys with no Klipper equivalent are `null`. `set_setting` changes only this klippy session: `gcode_offset_z` (SET_GCODE_OFFSET), `max_accel`, `max_velocity` (SET_VELOCITY_LIMIT), `pressure_advance`, `extruder_rotation_distance`. **Sign:** `gcode_offset_z` is positive when the nozzle moves away from the bed, the opposite of Marlin's `M206 Z`; the probe `z_offset` is positive where `M851 Z` was negative (1.71 = M851 Z-1.71). Probe `z_offset` and PID are read from printer.cfg at start: only editing printer.cfg or `PID_CALIBRATE`/`PROBE_CALIBRATE` + `SAVE_CONFIG` change them, and `set_setting` says so (`supported:false` + `alternative`).
* **`save_settings`** needs `confirm: true`. If `save_config_pending` is false it sends nothing (SAVE_CONFIG would write nothing and not restart). Otherwise it sends `SAVE_CONFIG`, waits, reconnects through the app (the "stays halted" bug is avoided because the link is rebuilt) and reports `restarted`, `reconnected`, `klippy_state`; afterwards `position.known` is false and `move` refuses until `home`. `reset_settings` is `supported:false` (restore printer.cfg from the dated backup SAVE_CONFIG leaves beside it, then `RESTART`).
* **Safety.** Heating, motion and settings are refused while klippy is not ready, during a job and with the safety lock on, before anything is sent. `unhomed_ok` is refused on Klipper (klippy rejects every move until homed).
* **Temperatures, restarts and the mesh (checked on the real printer).** `get_status` takes the nozzle and bed temperatures from klippy's heater objects when it refreshes, so they are current even with "Poll temperatures while idle" off (a newer `M105` reading still wins). `send_gcode` with `RESTART`, `FIRMWARE_RESTART` or `SAVE_CONFIG` waits, reconnects and returns `restarted`, `reconnected` and `klippy_state`, so the app is not left `halted`. `save_settings` also reports `mesh_loaded`: printer.cfg's `load_default_mesh` startup script loads the saved mesh about 10 to 15 s after klippy is ready, so read leveling no earlier than that. BLTouch on Klipper: `open` stowed and deployed, `TRIGGERED` only when the pin is pushed in (a pushed deployed pin leaves the probe flashing red until `BLTOUCH_DEBUG COMMAND=reset`).
* **Telegram on a planned restart.** When the app itself sends `RESTART`, `FIRMWARE_RESTART` or `SAVE_CONFIG` (MCP, REST or the dashboard), the "Disconnect" klippy reports and the dropped link are not a fault: no "Printer error" notice. One message goes out when the link is back, e.g. `Klipper restarted on purpose: RESTART (klippy was restarted, the board kept running). Back after 9 s, klippy state ready. Heaters were off. The saved bed mesh loads about 10 s after klippy is ready.` It names the command, for `SAVE_CONFIG` what was written to printer.cfg, how long it took, the klippy state, what the heaters were doing, and whether the printer was homed. If the printer is not back after 75 s a second message says so (check the USB dialog, the cable, `POST /api/connection`). A `SAVE_CONFIG` with nothing pending restarts nothing and sends nothing. A restart outside the app (power cycle, a klippy crash, a real fault) still reports as an error. Notification kinds: `klipper_restart`, `klipper_restart_failed`.
* `sim-printer.cfg` now has a `[fan]`, a `[heater_fan]` and a `[controller_fan]` so the real-klippy run covers the fan collector. Tests: `tools/e2e_klipper_fake.py` (`fake-klipper`, 90 checks, and `--backend sim-klipper`, 61 checks, no heat waits because the fake MCU's temperatures stay 0).

## MCP on Klipper (batch 2)

Operations, `hold_temperature`, `wait_for`, notifications, disconnect notices and phone alerts behave the same as on Marlin (see [API.md](API.md#operations)). What is Klipper-specific (`printer/MachineBackend.kt` `hostLossCutoff()`, `printer/Operations.kt` `SlowCommands`, `python/klipper_link.py`):

* **Slow commands.** klippy queues commands and answers an `ok` only when it has run them, so a long one blocks every later command (an `M105` behind it waits too). The slow list covers both dialects: the Marlin names the app translates (`G28`, `M109`, `M190`, `M400`, `G4`, `M116`) and klippy's own `BED_MESH_CALIBRATE`, `PID_CALIBRATE`, `PROBE_ACCURACY`, `PROBE_CALIBRATE`, `Z_TILT_ADJUST`, `QUAD_GANTRY_LEVEL`, `SCREWS_TILT_CALCULATE`, `TEMPERATURE_WAIT`, `BED_SCREWS_ADJUST`, `MANUAL_PROBE`, `DELTA_CALIBRATE`, `CALIBRATE_Z`. `G29`/`M303` are Marlin-only (refused with the alternative), so on Klipper the long commands are `BED_MESH_CALIBRATE` and `PID_CALIBRATE`. `G4` only queues the dwell; `M400` is what waits for it.
* **A klippy restart ends the operation.** `SAVE_CONFIG` and `RESTART` end klippy's reactor, so a running command cannot finish: the operation ends `failed` with the reason (link lost, klippy restarted). A restart the app asked for (`SAVE_CONFIG` in a list, `RESTART`) is the planned path of batch 1: it reconnects, is reported as `restarted`, and only the `klipper_restart` message goes out, never also a link-lost message. Anything else that makes klippy report `Disconnect` is a link loss and follows the notice rules.
* **What klippy does when the host is lost, read from the bundled klippy `e6c3e65`.** There is no countdown to report. (1) `extras/heaters.py` sets `MAX_HEAT_TIME = 3.0`: the heater's MCU-side `max_duration` is 3 s and klippy re-sends each PWM value within it, so a board that stops hearing klippy cuts the heaters in about 3 s. `get_status` and the notices give that as `mechanism: mcu_heater_max_duration`, `max_duration_s: 3`, read from klippy at runtime. (2) `[idle_timeout]` is always loaded (default `timeout: 600`, default action `TURN_OFF_HEATERS` + `M84`). It is a klippy-running rule: state `Idle`, `Ready` (counting down from the last move) or `Printing`, and it only counts **movement**. A long `hold_temperature` with no motion therefore gets cut by it after the timeout (the hold sees the targets vanish with no command from anyone, re-sends them and says so; a `set_temperature` or `cooldown` from you ends the hold instead); the hold result carries an `idle_timeout` warning with the state and `remaining_s` (known only in `Ready`). `idle_timeout: 60` in the example configs is a fan setting, not this section. The `M85` timer is Marlin-only and is `supported:false` on Klipper.
* **`hold_temperature`** re-sends targets with `M104`/`M140` through the batch 1 sender (`HeatMotionTools.applyTargets`), with the same limits (`max_temp` minus 10 C) and the hotend-fan refusal as `set_temperature`.
* **Tests.** `fake-klipper` has `G4`, `BED_MESH_CALIBRATE`, `PID_CALIBRATE`, `FAKE_SLOW MS=`, and `/api/sim/error` kinds `drop_targets` and `klippy_restart`. `sim-klipper` (real klippy against a fake MCU) never heats: it is the heating-timeout test, and its long command is `["G4 P3000", "M400"]`. Shared checks: `tools/e2e_batch2.py`.

## MCP on Klipper (batch 3)

The probe, paper test, offsets, leveling and mesh tools answer in the same shapes as on Marlin (`server/mcp/ProbeTools.kt`, the firmware part behind `MachineBackend`: `logicalZOffset()`, `mesh()`, `manualProbe()`, `pendingConfig()`). Every reading carries the native Z (what klippy prints) and the logical Z (what G-code uses: native minus the `SET_GCODE_OFFSET` shift).

* **Probe.** `probe_point` moves the nozzle to probe XY minus the probe's x/y offset, then `PROBE` (one reading) or `PROBE_ACCURACY SAMPLES=n` (klippy's range, average, median and deviation come back as `firmware_stats`). `probe_five_point` is five of those, compared with klippy's own mesh interpolation at each point (`klipper_link.mesh_json`, in-process, no console parsing). klippy `e6c3e65` prints `probe: at X,Y bed will contact at z=` for every sample (and `Result: at X,Y estimate contact at z=` for `PROBE`): that z is the **bed height** (nozzle height at the trigger minus the z_offset), so a well-calibrated printer reads about 0, and the mesh holds the same kind of value. `PROBE` is on the slow list; a probing tool returns a running operation after `wait_s`.
* **Mesh.** `BED_MESH_CALIBRATE` needs homed axes, clears the active mesh first, probes the grid and keeps the new mesh in klippy's memory only; it ends with `save_profile`, so `bed_mesh <name>` is in the pending list until `SAVE_CONFIG`. `mesh_get` reports `saved`, `save_config_pending` and the pending items. Klipper mesh values are absolute heights (trigger minus z_offset), unlike Marlin's, which are relative. `SAVE_CONFIG` writes the mesh, restarts klippy and cuts the heaters (`save_settings` with `confirm`). A 25-point run took 57 s on the real printer.
* **Paper test.** `probe_calibrate`: `PROBE_CALIBRATE`, `TESTZ`, `ACCEPT` or `ABORT` (the manual probe state is read from klippy). The new z_offset is pending until `save_settings`; `get_settings` keeps showing the old one until then. `paper_step` is the plain guarded move (both firmwares). `set_home_offset` is `SET_GCODE_OFFSET Z=` (this session only; its sign is the opposite of Marlin's `M206`; the result's `shift_away_from_bed_mm` is the same on both).
* **No equivalent:** `probe_trigger_scan` (PROBE already prints the trigger), `mesh_set_point` (klippy has no per-point edit; `BED_MESH_OFFSET` shifts the whole mesh), `mesh_verify` (it checks Marlin's step counts). Each answers `supported: false` with an `alternative`.
* **BLTouch.** klippy reads `open` both stowed and deployed and `TRIGGERED` only when the pin is pushed in (reset with `BLTOUCH_DEBUG COMMAND=reset`); Marlin reads `TRIGGERED` when stowed. `probe_status` explains which.
* **Hold keep-alive.** `[idle_timeout]` (default 600 s) runs `TURN_OFF_HEATERS` and `M84` (un-homing the printer) after no motion, and a heater command counts as activity. `hold_temperature` therefore re-sends the same `M104`/`M140` every `idle_timeout / 4` (read live from klippy, at least 1 s) through `HeatMotionTools.applyTargets`, never while a firmware command blocks the link. They are counted as `keepalives`, are silent, and `resends` stays for real drops. "Soak done" says "N keep-alives".
* **Tests.** `fake-klipper` has `PROBE`, `PROBE_ACCURACY`, `QUERY_PROBE`, `BLTOUCH_DEBUG`, `PROBE_CALIBRATE`/`TESTZ`/`ACCEPT`/`ABORT`, a bed shape with `FAKE_BED TILT= NOISE= FAIL= MS=`, mesh profiles, `SET_IDLE_TIMEOUT` and an idle watcher that really cuts the heaters and un-homes. `sim-klipper` has no probe in its config, so it only checks the unsupported answers and the in-process reads.

## MCP on Klipper (batch 5)

`preflight_check`, `safe_stop`, `job_health`, `file_info`, `upload_file`, `delete_file` and `get_temp_history` answer as on Marlin (`server/mcp/PrintSafetyTools.kt`). The app streams the print to klippy itself, so pause, resume and cancel stay the app's (not klippy's `PAUSE`/`RESUME`/`CANCEL_PRINT` macros). What differs, read from the bundled klippy:

* **No quickstop.** klippy has no `M410`; only `M112` (a shutdown) flushes its queue (`toolhead.py` keeps up to `BUFFER_TIME_HIGH` = 1 s of moves ahead). `cancel` stops sending and those moves finish; `cancel_info.quickstop` and `motion_stop` say so. `TEMPERATURE_WAIT`, `M109`/`M190` and `G4` + `M400` cannot be interrupted either: `firmware_wait` names them.
* **Lift before the motors go off.** `M84` makes klippy forget the homing, after which no move is accepted, so `safe_stop` has the cancel lift the head before its `M84`; an idle `safe_stop` lifts before its own `M84`. It also sends `TURN_OFF_HEATERS` (`extras/heaters.py`), which covers any `heater_generic`.
* **Stale mesh.** klippy's mesh holds bed heights (trigger minus z_offset), the same thing `PROBE` prints, so `probe_drift` compares the reading with the mesh directly (base 0). A probe `z_offset` that differs from the one the mesh was first seen with fails `mesh_offsets`; a z_offset queued by `PROBE_CALIBRATE ACCEPT` (pending `bltouch`/`probe` section) is a warning, because it makes the mesh stale after `save_settings`. There is no `mesh_verify` on Klipper. A `SET_GCODE_OFFSET` is only reported (`offsets_saved`), as it is a deliberate session shift.
* **Bounds.** klippy stops a print with `Move out of range`, so extrusion outside the stepper limits fails the preflight (Marlin clamps: a warning).
* **Tests.** fake-klipper has `FAKE_BED SHIFT=` (the bed moved since the mesh), `FAKE_PROBE Z_OFFSET=`, `TURN_OFF_HEATERS`, and `/api/sim/error` kind `write_fail_once`. Shared checks: `tools/e2e_batch5.py`; sim-klipper runs the file, history, preflight (no mesh checks there) and idle `safe_stop` checks.

## MCP on Klipper (batch 6)

The diagnostics tools answer in the same shapes as on Marlin (`server/mcp/DiagnosticsTools.kt`). What is Klipper-specific:

* **`driver_status`** reads klippy's `[tmcXXXX]` objects in-process (`klipper_link.drivers_json`, on the reactor thread like the other reads), using only what klippy `e6c3e65` has: the object's `get_status()` (run and hold current, `drv_status`, `temperature`), its `FieldHelper` for the configured mode (`en_pwm_mode`, or `en_spreadcycle` on the TMC2208/2209) and microsteps (`mres`), and `mcu_tmc.get_register("DRV_STATUS")` (what `DUMP_TMC` uses) as the connection test; a UART that does not answer gives klippy's own `Unable to read tmc uart '<stepper>' register DRV_STATUS`. klippy runs its own DRV_STATUS check every second only while a stepper is enabled (`drv_status` is null otherwise), and shuts down on an error flag it sees; `enabled` reports that check. No live read while klippy is not ready. It works during a print (no G-code involved). No TMC sections in printer.cfg: `supported: false`.
* **`connection reset_board`** is `FIRMWARE_RESTART` (with `confirm`) and the same reconnect as `send_gcode FIRMWARE_RESTART`. On the real board `FIRMWARE_RESTART` re-enumerates USB (item 3 below), so the reconnect may need the USB dialog; the tool says so when it does not come back.
* **`extrude_test`** needs no homing: klippy checks homing only for a move that changes X, Y or Z (`Move.is_kinematic_move`), and the fake-klipper backend now does the same. It heats through `set_temperature`, so the `[heater_fan]` refusal and the `max_temp` minus 10 C limit apply. klippy refuses an extrusion below `min_extrude_temp` (default 170 C); the tool refuses below 170 C before sending anything.
* **`fan_test`** spins the `[fan]` part fan only (klippy's `M106` has no index); `[heater_fan]` and `[controller_fan]` are listed with their rule and the speed klippy reports.
* **`get_log source=klippy`** returns the tail of klippy's own log file (redacted, no timestamps).
* **Tests.** fake-klipper reports four TMC2209 like `drivers_json` (`FAKE_TMC STEPPER=<stepper> STATE=error|ot|ok`) and counts extruded millimetres (`sim_extruded_mm`); sim-klipper has no TMC sections and never heats, so it checks the unsupported driver answer, the fan and axis tests, the refusals and a real `FIRMWARE_RESTART` reset. Shared checks: `tools/e2e_batch6.py`.

## MCP on Klipper (batch 7)

Firmware and settings tools with the same shapes as on Marlin (`server/mcp/FirmwareTools.kt`, `SettingsBackups.kt`). On Klipper the board's firmware is the MCU image and the settings store is printer.cfg:

* **`firmware_info`** reads klippy's version and the MCU's own report in-process: `mcu_version`, `mcu_build_versions` and the `MCU` / `CLOCK_FREQ` constants (klippy `mcu.py` `get_status`, added to `klipper_link.profile_json`'s `mcu` block). The known image is "an MCU image built from the app's klippy revision": `identified: exact` when `mcu_version` equals klippy's version, `mismatch` (and a rebuild warning) when not.
* **Backup and restore.** `backup_settings` stores printer.cfg byte for byte (the file klippy reports as `config_file`, in the app's private files) with its sha256 and a summary of the regular sections and the SAVE_CONFIG block (klippy `configfile.py` `AUTOSAVE_HEADER`; `#*# key = value` lines, mesh points counted). Items still pending for SAVE_CONFIG and SET_* values are not in the file (a warning says so). `restore_settings` with `confirm: true` saves the current file as a `pre-restore-*` backup, writes the backup through `printer_restore.cfg` (checksum read back), renames the old file to `printer-<date>_<time>.cfg` the way SAVE_CONFIG names its backups, puts the restored one in place, then sends `RESTART` (confirm) and reconnects through the same path as `save_settings`: heaters off, nothing homed, the saved mesh loads about 10 s later. It works while klippy is not ready (a broken printer.cfg is what a restore repairs) and refuses during a print, with the safety lock on, and while an operation, hold or wait runs. An identical file is not rewritten and klippy is not restarted.
* **`post_flash_check`**: klippy ready, MCU version equal to klippy's (else: rebuild the image from the same revision), `expected_build` against the MCU version, capabilities from klippy's objects, printer.cfg against the backup's checksum (flashing the MCU never changes it), endstops, fans, temperatures.
* **`reboot_board`** sends `FIRMWARE_RESTART` and reconnects, but only on `fake-klipper` and `sim-klipper`; on a real board it is refused (on the SKR the bootloader runs at reset and would flash a firmware.bin left on the card). **`sd_card`** is `supported: false`: klippy does not see the board's card; a Klipper image (`klipper.bin`) goes on the card as `firmware.bin` from a laptop with `tools/flash_prepare.py`, then a full power cycle.
* **Tests.** `fake-klipper` now has a real printer.cfg in the app's cache dir, seeded when the app starts: klippy's start reads the probe z_offset from its SAVE_CONFIG block, `SAVE_CONFIG` rewrites the block and keeps `printer-<date>_<time>.cfg`, a file without `[printer]` leaves the fake in state `error`; `FAKE_MCU_VERSION V=` changes the MCU version it reports; `/api/connection` details add `sim_mcu_boots`, `sim_probe_z_offset`. Shared checks: `tools/e2e_batch7.py` (backup, preview, a z_offset changed by PROBE_CALIBRATE + SAVE_CONFIG and restored, a broken printer.cfg repaired by a restore, a damaged backup refused, reboot). `sim-klipper` checks firmware_info, backup, the identical restore, post_flash_check and reboot_board against real klippy.

## Not done / next

1. Run on a real Klipper board (flash Klipper, `SW_USB`/power rules as for Marlin), first with heaters off.
2. Timing on the phone under a real print (the planner measured about 45x real time at 200 segments/s on the phone).
3. USB reconnect after `FIRMWARE_RESTART` without a manual reconnect; an Android `hint` check on the real descriptor.
4. Klipper-aware MCP tools for tuning and the mesh rebuild (batch 4); batches 1 to 3 are done (above). Batch 3 has not been run on a real printer yet (see the smoke checks in the PROGRESS row).
5. Licence: this repo is GPLv2, Klipper is GPLv3. Bundling klippy in a distributed APK needs a decision.

## TODO: editing and reloading `printer.cfg` without adb and an app restart

(Noted 2026-12-02.) Today a config change means `adb push` into the app's private files dir (`run-as`, debug build only), then a
full service restart, then the USB permission dialog on the phone again. That is too much friction for tuning. Fix:
* `GET/PUT /api/klipper/config` (token, safety lock must be off for PUT) to read and replace `printer.cfg`, keeping a dated
  `.bak` on each write and validating that the file parses before replacing it;
* a reload that restarts only klippy inside the running service (klippy's own `RESTART` does this; `KlipperHost` needs to
  rebuild its reactor/pty and re-run `wait_ready`), so the app process keeps its USB permission;
* then `SAVE_CONFIG` (PID, probe offset, mesh) can write back and reload on its own.
