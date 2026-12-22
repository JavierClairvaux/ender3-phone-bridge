# Real-printer test plan: batches 3 (leftovers), 5, 6 and 7 on Klipper

A checklist to run from top to bottom, in one or two sessions, on the **real Klipper printer: SKR Mini E3 V3.0 with a
BLTouch**, through the app's MCP tools. Every batch here passed on the emulator (fake-klipper and sim-klipper); this plan
covers what only real hardware can show. It was put together from each batch file's "Real-printer smoke check", the
"still to do at the printer" and "not run on hardware" notes in the PROGRESS table (`README.md`), `../KLIPPER.md`
("MCP on Klipper", batches 3, 5, 6, 7) and the batch commit messages.

**Marlin is never tested on hardware.** Nothing in this plan runs on a Marlin board. The Marlin paths of batches 5 to 7
(`M410` in cancel, `M122`, `M503`/`M500` backup and restore, `sd_card`, the DTR or `M997` reset) stay emulator-only.

## Rules (they apply to every step)

1. **A person is at the printer for the whole run.** If they leave, stop at the end of the current step.
2. **Call `get_status` before every phase.** If a print job is `queued`, `printing`, `pausing`, `paused` or `resuming`,
   **do not touch heaters or motion**: wait for the job to end, or stop the session. Phase 7 starts its own prints; nothing
   else runs during a job except the read-only and refusal checks listed there.
3. **Heater limits:** bed at about **40 C**, nozzle **cold**, unless a step says otherwise. Only two places say otherwise:
   step 6.1 (`extrude_test`, nozzle 200 C, its own phase) and phase 7 (real prints at the file's temperatures).
4. **Back up `printer.cfg` by adb before anything that can write it** (`SAVE_CONFIG`, `save_settings`,
   `restore_settings`): step 0.6. Check the SHA-256 before and after, and restore it at the end (step 8.1), then restart klippy.
5. **Never uninstall the app** (that wipes the settings, the API token and the USB grant). Install only with `adb install -r`.
6. **Build the phone APK on the laptop**, never on the build server (another machine's debug key gives
   `INSTALL_FAILED_UPDATE_INCOMPATIBLE`).
7. **Never read the API token from the phone.** The MCP client already has it; if it does not, the person enters it.
8. **Findings are written down, not fixed on the spot** (see "Findings" at the end). A failing step means: note it, do what
   its "on failure" line says, and carry on only if its "stop here if" line does not apply.
9. The MCP client gives up on a call after about 60 s: keep `wait_s` at 50 or less and poll `get_operation` for anything
   longer. The first call after a pause can fail with `ECONNRESET`: repeat it once (known issue, batch 4 item 5).

Placeholders used below: `<app id>` (the id the phone's app was installed with), `<phone host>:<port>` (wireless
debugging; the port changes every time it is re-enabled), `<klipper checkout>` (a Klipper clone at commit `e6c3e65`),
`<jdk 21>` (the JDK 21 folder on the laptop, see the project notes), `<date>` (e.g. `20270105-1430`).

---

## (a) Prerequisites and one-time setup

**0.1 Build the APK on the laptop** (with Klipper; without `-PklipperDir` the app has no Klipper):

```sh
export JAVA_HOME=<jdk 21> PATH=<jdk 21>/bin:$PATH
cd android-app
./gradlew -Pabi=arm64-v8a -Pbackend=real -PappId=<app id> -PklipperDir=<klipper checkout> assembleDebug
```

Needs `python3.13` on `PATH` (or `-PbuildPython=<path>`). Do not use `deploy_phone.sh build`: it adds no `-PklipperDir`.
Pass: `BUILD SUCCESSFUL`, `app/build/outputs/apk/debug/app-debug.apk` exists.

**0.2 Install it over the existing app** (never uninstall):

```sh
adb connect <phone host>:<port>
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start-foreground-service -n <app id>/com.javcabr.printerbridge.service.PrinterService
```

Pass: `Success`. On `INSTALL_FAILED_UPDATE_INCOMPATIBLE`: stop; the APK was signed on another machine (rebuild on the laptop).
Never "fix" it by uninstalling. Accept the USB permission dialog on the phone if it shows.

**0.3 Printer state.** The person checks: the bed is clear (no print, no tools on it), filament loaded (for step 6.1 and
phase 7), the BLTouch stowed and its light steady, nothing near the moving parts, the SD card **out of the board or without a
`firmware.bin` on it** (a reset with a `firmware.bin` on the card would flash it).

**0.4 Tools reachable.** `server_info` and `get_status`. Pass: connected, `board_info` says Klipper, klippy `ready`, no job.
Stop here if the job state is active or klippy is not ready.

**0.5 Record the starting values** (to put back in phase 8): `get_status` (`machine`), `get_settings` and `get_config`;
write down `idle_temp_poll`, the probe `z_offset`, and the `[idle_timeout]` timeout from the printer.cfg copy made in 0.6
(default 600 s when the section has none).

**0.6 Back up printer.cfg by adb** (outside the repo):

```sh
mkdir -p ~/printer-backups
adb shell run-as <app id> cat files/klipper/printer.cfg > ~/printer-backups/printer-<date>-before-plan.cfg
sha256sum ~/printer-backups/printer-<date>-before-plan.cfg
adb shell run-as <app id> sha256sum files/klipper/printer.cfg
```

Pass: both SHA-256 values are equal and the file is not empty. Write the value in the results table. Stop here if they
differ: no later phase that writes printer.cfg may run without a verified backup.

**0.7 Safety lock.** Phase 1 runs with the app's real-printer safety lock **ON**; the person switches it **OFF** in the app's
Settings before phase 2 (motion and heat need it off) and back **ON** at the end (phase 8).

---

## (b) Phases, safest first

Each step: **call** / **expect** / **pass if** / **on failure** / **stop here if**.

### Phase 1: read-only (safety lock ON, nothing moves or heats)

| # | Call | Expect / pass if | On failure | Stop here if |
|---|---|---|---|---|
| 1.1 | `get_status` | connected, klippy ready, no job, heaters off | note it | a job is active |
| 1.2 | `firmware_info` | klippy version and `mcu_version`, `build_versions`, `mcu: stm32g0b1xx`; `identified: exact` if the MCU image was built from `e6c3e65`, else `mismatch` with a rebuild warning (both are a pass; write down which) | note it | klippy restarts |
| 1.3 | `driver_status` | four TMC2209 drivers (x, y, z, extruder) on UART, `connection: ok` for each, current about 580/650 mA (as printer.cfg), `enabled` (klippy's own 1 s check) false while the motors are off; no errors | a driver with `connection: error` (`Unable to read tmc uart`): note the stepper, check the driver seating later; do not continue to motion until understood | any driver reports `ot`, `s2ga`, `s2gb` |
| 1.4 | `service_health` | response times in ms, `usb_errors` list (may be empty), wake lock state, network; no symptom flagged as present | note the symptom | none |
| 1.5 | `get_log since=3600` then `get_log level=warn`, then `get_log source=klippy limit=50` | app lines and klippy's log tail; **no secret in any line** (the API token, the Telegram token, any password must show as `<redacted>`) | a secret in clear text: stop, note it as a security finding | a secret shows |
| 1.6 | `connection` (action status) | `link_up: true`, backend, `usb_detected`, `usb_permission: true` | note it | none |
| 1.7 | `get_config`, then `get_config key=real_safety_lock` | settings with `settable`; secrets only as `*_set` booleans; safety lock `true` | a token in clear: security finding, stop | a secret shows |
| 1.8 | `tls_status` | `days_left`, `last_renewal_iso`, `summary`; no e-mail address (`acme_email_set` instead) | note it | none |
| 1.9 | `get_temp_history minutes=10` | points for nozzle and bed, min/max/last near room temperature | note it | none |
| 1.10 | `list_files`, `file_info file=<the 5-patch first-layer test file>` | slicer, `estimated_time_s`, temperatures (first layer and max), `bounds` inside the bed, `start.homes: true`, `heats_before_extruding: true`, leveling commands | note what is wrong; phase 7 needs this file | the file is missing: upload it in step 2.3 |
| 1.11 | `sd_card` | `supported: false` (klippy does not see the board's card) | note it | none |
| 1.12 | `backup_settings name=plan-<date>-start` | Klipper: name, `sha256`, summary (sections, SAVE_CONFIG block with `[bltouch] z_offset` and the `default` mesh); a warning that pending items are not in the file. Compare the printer.cfg checksum it reports with step 0.6: they should be equal (the backup is printer.cfg byte for byte) | sums differ: note it; do not use this backup in phase 5, use the adb copy | none |
| 1.13 | `post_flash_check backup=plan-<date>-start` | `checks` with klippy ready, MCU vs klippy version, printer.cfg equal to the backup, endstops read, fans, temperatures; `passed: true` (or only the MCU version mismatch from 1.2); `to_redo` empty | note which check failed | none |
| 1.14 | `fan_test` | refused: the safety lock is ON, nothing spun | it spins: security finding | anything moves |
| 1.15 | `restore_settings name=plan-<date>-start` (no confirm) | `identical: true`, `restored: false`, `restarted: false` (nothing written, klippy not restarted) | klippy restarts: stop, note it | klippy restarts |

### Phase 2: no motion (safety lock OFF from here; still no heat)

| # | Call | Expect / pass if | On failure | Stop here if |
|---|---|---|---|---|
| 2.1 | `fan_test seconds=3` | the part fan spins about 3 s and stops; `prompt` asks which fans moved; `[heater_fan]` and `[controller_fan]` are listed with their rule (the heatbreak fan only above 50 C). The person answers which fans moved. | a fan that should move did not: note it | a fan stays on after the test |
| 2.2 | `extrude_test mm=10 temp=150` | refused before anything is sent (below 170 C); nozzle target stays 0 | it heats: `cooldown` at once, security finding | the nozzle heats |
| 2.3 | `upload_file name=plan-test.gcode content="; plan test file\nG4 P10\n"` (and, if 1.10 found the first-layer file missing, upload it now with its real content) | `bytes`, `sha256`, `replaced: false` | note it | none |
| 2.4 | `file_info file=plan-test.gcode` | parsed: no temperatures, `start.homes: false` | note it | none |
| 2.5 | `upload_file name=plan-test.gcode content="; again\n" overwrite=false` | refused (exists) | note it | none |
| 2.6 | `delete_file name=plan-test.gcode`, then `list_files` | deleted, no longer listed | note it; delete it in phase 8 | none |
| 2.7 | `get_config key=idle_temp_poll`, `set_config key=idle_temp_poll value=<the opposite>`, `get_config key=idle_temp_poll`, `set_config key=idle_temp_poll value=<the original>` | changed, read back, and back to the original | write down the value left; fix it in phase 8 | none |
| 2.8 | `set_config key=real_safety_lock value=true` | refused (a person changes it in the app only) | it changes: security finding | it changes |
| 2.9 | `connection action=disconnect`, `connection` (status), `connection action=connect` | `link_up: false` with "on purpose" in the reason, then `link_up: true` | if connect fails: check the USB dialog on the phone, then `connection action=connect` again | the link does not come back after two tries |
| 2.10 | **USB unplug** (heaters off, nothing running): the person pulls the USB cable at the phone end for about 10 s; then `connection` (status), `service_health`, `get_log grep=usb since=300` | status: `link_up: false`, a plain reason (link lost / USB) and `check` items; health: a new entry in `usb_errors` with a timestamp; log: the failure line, `last_usb_failure` set | note what was missing | none |
| 2.11 | The person plugs the cable back in (accept the USB dialog if it shows), then `connection action=connect`, `get_status` | connected, klippy ready, nothing homed | retry once; then restart the service (step 0.2, the start command only) | the board does not come back |

### Phase 3: motion with homing (no heat)

`get_status` first: no job, heaters off.

| # | Call | Expect / pass if | On failure | Stop here if |
|---|---|---|---|---|
| 3.1 | `home` | homed `xyz`, position known | note it | a crash or a grinding noise: power off |
| 3.2 | `driver_status` | same four drivers, now `enabled` true (the motors are on, klippy checks DRV_STATUS every second), no errors | note it | `ot` or short-to-ground flags |
| 3.3 | `axis_test axis=x mm=10`, `axis_test axis=y mm=10`, `axis_test axis=z mm=5` | each moves out and back; the result gives start, turning point and end, and says it came back (start equals end) | note it | an axis does not move or does not come back |
| 3.4 | `axis_test axis=x mm=80` | refused (`mm` is 0.5 to 50), nothing moves | note it | anything moves |
| 3.5 | **Batch 3 error path, pushed BLTouch pin:** `probe_deploy`, then the person pushes the pin up with a finger and holds it; `probe_status`; release; `send_gcode command="BLTOUCH_DEBUG COMMAND=reset"`; `probe_stow`; `probe_status` | while pushed: `state: TRIGGERED` with the explanation (klippy reads TRIGGERED only when the pin is pushed); after reset and stow: `open`, light steady | the light keeps flashing: `BLTOUCH_DEBUG COMMAND=reset` again; note it | the probe does not recover after two resets |
| 3.6 | **Batch 3 error path, failed probe:** `probe_deploy`; the person pushes the deployed pin until the BLTouch flashes (alarm); release; `probe_point x=110 y=110 wait_s=30`. The person keeps a hand on the power switch | klippy refuses the probe before Z moves down (a BLTouch deploy/verify error such as "BLTouch failed to deploy"); the tool returns `ok: false` with klippy's error; nothing else is broken; then `send_gcode command="BLTOUCH_DEBUG COMMAND=reset"`, `probe_stow` | if Z starts moving down with a flashing probe: power off at once, note it | Z moves towards the bed with the probe in alarm |
| 3.7 | (batch 3 leftovers) `set_home_offset delta=0.05`, `get_status`, `set_home_offset delta=-0.05` | the session shift applied and reported (`shift_away_from_bed_mm`), then back to 0 (this is `SET_GCODE_OFFSET`, nothing saved) | note it | none |
| 3.8 | (batch 3 leftovers) `leveling enable=false`, `leveling enable=true profile=default`, `mesh_get` | mesh off, then the `default` profile loaded again, `mesh_get` shows it `loaded` and `saved` | `send_gcode command="BED_MESH_PROFILE LOAD=default"` | none |
| 3.9 | (batch 3 leftovers) `mesh_clear`, `mesh_get`, `leveling enable=true profile=default` | cleared (`loaded: false`), then loaded again from the saved profile | as 3.8 | none |
| 3.10 | `park` (or `move z=20`) | the head lifted and parked | note it | none |

### Phase 4: bed heat only (bed about 40 C, nozzle cold)

`get_status` first: no job.

| # | Call | Expect / pass if | On failure | Stop here if |
|---|---|---|---|---|
| 4.1 | `hold_temperature bed=40 minutes=12 poll_s=10` (keep `[idle_timeout]` at its normal 600 s for this one) | a running hold operation (`job_id`) | note it | the bed target is not 40 |
| 4.2 | While the hold runs: `connection action=reset_board confirm=true` | refused: the hold is running ("cancel_operation first"); nothing sent, klippy not restarted | klippy restarts: note it as a bug, `cancel_operation` the hold if it re-heats | klippy restarts |
| 4.3 | While the hold runs: `restore_settings name=plan-<date>-start confirm=true` | `identical: true`, `restarted: false`: printer.cfg still equals the backup, so nothing is written and klippy is not restarted (the refusal of a real restore during a hold is checked on the emulator; do not provoke it here) | klippy restarts: note it | klippy restarts |
| 4.4 | While the hold runs: `get_temp_history minutes=5` | the bed curve rising to 40 and holding, min/max/last sensible | note it | none |
| 4.5 | (optional, batch 3 leftover: a soak during a mesh) while the hold runs, `send_gcode command=BED_MESH_CALIBRATE wait_s=50`, poll `get_operation` until done; then `mesh_get`; then `leveling enable=true profile=default` | the mesh runs (about 57 s for 25 points) while the hold keeps the bed at 40; the new mesh is pending (not saved); loading `default` puts the saved mesh back. **Do not `save_settings` here.** | note it; `leveling enable=true profile=default` | the bed drops more than 5 C or the hold ends |
| 4.6 | **Batch 3 soak past a real 600 s idle timeout:** do not move the printer; poll `get_operation job_id=<hold>` every few minutes until the hold ends (12 min, i.e. past the 600 s `[idle_timeout]`) | the hold ends `done`; `keepalives` greater than 0 (about one every 150 s); `resends` 0; the bed stayed at about 40 the whole time; `get_status` still homed (the idle timeout never fired) | if the bed dropped or homing was lost: note when (`get_log since=900`), this is the batch 3 keep-alive failing on hardware | none |
| 4.7 | `preflight_check file=<first-layer file> probe=true wait_s=50` (homed, mesh loaded) | the stale-mesh guard runs on the good mesh: `mesh_heights` pass, `mesh_offsets` pass (the first check of this mesh records its z_offset), `probe_drift` pass (the centre probe within 0.15 mm of the mesh); the hotend fan, temperature, bounds and homing checks pass; `pass: true` | note each failing check | the probe misbehaves |
| 4.8 | `cooldown`, then `wait_for temp_below=35 which=bed wait_s=50` (repeat until met) | bed target 0 and cooling | note it | none |

### Phase 5: writes printer.cfg or restarts klippy or the board

Check step 0.6 is done (backup and SHA-256 recorded). `get_status`: no job, nothing running. Bed and nozzle cold.

| # | Call | Expect / pass if | On failure | Stop here if |
|---|---|---|---|---|
| 5.1 | `reboot_board confirm=true` (SD card out or without `firmware.bin`, step 0.3) | refused: "not enabled on a real board", nothing sent, klippy not restarted (it is simulated-only) | if the board restarts: note it as a security finding, `connection action=connect` | the board restarts |
| 5.2 | `connection action=reset_board confirm=true` | `method: FIRMWARE_RESTART`, `reconnected: true`, `klippy_state: ready`, nothing homed. On the real board `FIRMWARE_RESTART` re-enumerates USB: the USB dialog may show; accept it | not reconnected: accept the dialog, `connection action=connect`; note how long it took | the board does not come back after two connects |
| 5.3 | `get_log grep=reset_board since=300` | the reset line is there | note it | none |
| 5.4 | **Stale mesh on purpose (batches 3 + 5).** `home`, then `probe_calibrate action=start` (centre), the paper test with `probe_calibrate action=step delta=...` until the paper drags; then one more `probe_calibrate action=step delta=0.1` (deliberately 0.1 mm higher: check the reply shows the nozzle went up, not down), `probe_calibrate action=accept` | `z_offset` pending, about 0.1 mm smaller than the saved one (the nozzle would print 0.1 mm higher: harmless). `get_settings` still shows the old one until saved | `probe_calibrate action=abort`; skip to 5.8 | the nozzle touches the bed hard |
| 5.5 | `preflight_check probe=false` | warning `pending_z_offset` (the mesh would be stale after a save); no failure yet | note it | none |
| 5.6 | `save_settings confirm=true` | `SAVE_CONFIG` writes printer.cfg, klippy restarts, `reconnected: true`, nothing homed; wait 15 s for the default mesh to load | note it | not reconnected after two `connection action=connect` |
| 5.7 | `home`, then `preflight_check probe=false` | **fails `mesh_offsets`**: the probe z_offset differs from the one this mesh was first seen with (step 4.7). This is the "preflight fails on a deliberately stale mesh" smoke check | if it passes: note it (the guard missed a stale mesh) | none |
| 5.8 | `restore_settings name=plan-<date>-start` (no confirm) | preview: printer.cfg differs (the SAVE_CONFIG block's z_offset), `restored: false` | note it | klippy restarts |
| 5.9 | `restore_settings name=plan-<date>-start confirm=true` | a `pre-restore-<date>` backup made first; printer.cfg written (checksum verified), old file kept as `printer-<date>_<time>.cfg`, `RESTART`, `reconnected: true`, `verified: true`, `klippy_state: ready` | not verified or not reconnected: restore by adb (step 8.1) and note it | klippy stays not ready: restore by adb now (8.1) |
| 5.10 | `adb shell run-as <app id> sha256sum files/klipper/printer.cfg` | equal to the SHA-256 from step 0.6 | restore by adb (8.1) | it differs after the adb restore too |
| 5.11 | wait 15 s, `home`, `preflight_check file=<first-layer file> probe=true wait_s=50` | passes again (`mesh_offsets` matches, `probe_drift` within 0.15 mm): the good mesh passes | note it | none |
| 5.12 | `post_flash_check backup=plan-<date>-start` | printer.cfg equal to the backup, `passed: true` | note it | none |

### Phase 6: hot nozzle (its own phase)

**6.1 `extrude_test` at 200 C. HOT NOZZLE.** Conditions: the person is at the printer and **watches the filament** for the
whole step; filament loaded; the head homed and lifted (`move z=20`; the tool refuses a homed nozzle below Z1); bed off.

| # | Call | Expect / pass if | On failure | Stop here if |
|---|---|---|---|---|
| 6.1a | `get_status` | no job, nozzle cold, Z at least 20 | | a job is active |
| 6.1b | `extrude_test mm=10 temp=200 wait_s=50` (poll `get_operation` if it returns running) | heats to 200 C with the heatbreak fan on above 50 C, extrudes 10 mm (the person sees filament come out evenly), puts the old target back (0) | no filament: note it (clog, loading); a heater fault: `cooldown` | the heatbreak fan does not spin above 50 C: `cooldown` at once |
| 6.1c | `cooldown`, then `wait_for temp_below=50 which=hotend wait_s=50` until met | nozzle target 0, nozzle below 50 C | `cooldown` again | none |

### Phase 7: real prints last (job_health, the job guard, cancel, safe_stop)

These run the first-layer test file at **its own temperatures** (nozzle about 200 C, bed about 60 C: read them in 1.10).
The person watches the first layer the whole time. `[idle_timeout]` stays at 600.

**Print A: cancel inside a firmware wait.**

| # | Call | Expect / pass if | On failure | Stop here if |
|---|---|---|---|---|
| 7.1 | `get_status`, `preflight_check file=<first-layer file> probe=false` | no job; pass | fix what it says first | it fails on something real |
| 7.2 | `start_print file=<first-layer file>`; while it heats (the job in `get_status` is still in the start code's `M190`/`M109`) call `cancel` | answer within about 2.5 s: `state: cancelling` with `job_state`, `firmware_wait` naming the heat wait (not interruptible), `motion_stop` saying klippy has no quickstop | note the answer | none |
| 7.3 | `wait_for job_state=cancelled wait_s=50` (repeat until met), then `get_status` | job `cancelled`, `cancel_info.quickstop` "none" (Klipper), heaters 0, fan off, motors off | `safe_stop` | heaters still on after the job ended: `cooldown` |

**Print B: job_health, the job guard, then safe_stop.**

| # | Call | Expect / pass if | On failure | Stop here if |
|---|---|---|---|---|
| 7.4 | `start_print file=<first-layer file>`; wait until it prints the first patch | job `printing` | `cancel` | the first layer looks wrong: `safe_stop` |
| 7.5 | `job_health sample_s=5` | `state: printing`, `lines_per_s` above 0, `stalled: false`, `resends: 0` (Klipper never resends), temperatures `stable: true` near target, `last_lines_sent`, `issues` empty; no secret in `link.lines` | note it | `stalled: true` |
| 7.6 | **Job guard (batch 3 + 6 + 7 during a print)**: `home`, `move z=50`, `set_temperature bed=40`, `probe_point x=110 y=110`, `extrude_test mm=1 temp=200`, `axis_test axis=x mm=1`, `fan_test`, `connection action=disconnect`, `connection action=reset_board confirm=true`, `reboot_board confirm=true`, `delete_file name=<first-layer file>`, `upload_file name=<first-layer file> content="x"` | **every one refused**, nothing sent, the print carries on unharmed. (`restore_settings` is left out on purpose: with an unchanged printer.cfg it only answers `identical`, and a changed backup would restart klippy mid-print if the guard failed; its job guard is checked on the emulator.) | any of them acts: `safe_stop`, security finding; if the file was deleted or replaced, upload it again before print C | any of them moves, heats, restarts or changes the file |
| 7.7 | Allowed during a print: `driver_status`, `get_temp_history minutes=5`, `backup_settings name=plan-<date>-during-print`, `preflight_check probe=false` | drivers read with no G-code; history; a backup made; preflight **fails** its no-job check | note it | the print stutters |
| 7.8 | `safe_stop reason="plan test" lift_mm=10` | job cancelled (`job.state_after: cancelled`), `holds_cancelled`, `heaters_off: true`, `fan_off: true`, `lift.lifted: true` with `from_z`/`to_z` about 10 mm higher, `steppers_off: true`, `still_hot` lists nozzle and bed while they cool; the person confirms the head went up before the motors went off | note what was missing; `cooldown` if heaters still on | the head did not lift and the motors are off with the nozzle on the print |
| 7.9 | `safe_stop` again (idempotent) | ok, nothing harmful; no job; heaters stay off | note it | none |
| 7.10 | `wait_for temp_below=50 which=hotend wait_s=50` until met | cool | | |

**Print C (optional): `cancel` while printing.** Start the file again; after the first patch has started, `cancel`: the
answer within about 2.5 s says `cancelled` (or `cancelling` only inside a heat wait); about a second of queued moves finish
(klippy has no planner flush); then heaters, fan and motors off. Then `wait_for temp_below=50 which=hotend`.

---

## (c) Tool coverage (batches 5, 6, 7)

| Tool | Steps | Notes |
|---|---|---|
| `preflight_check` | 4.7, 5.5, 5.7, 5.11, 7.1, 7.7 | stale and good mesh |
| `safe_stop` | 7.8, 7.9 | during a real print, then idempotent |
| `job_health` | 7.5 | mid-print |
| `file_info` | 1.10, 2.4 | |
| `upload_file` | 2.3, 2.5, 7.6 | refused for the running job's file |
| `delete_file` | 2.6, 7.6 | refused for the running job's file |
| `get_temp_history` | 1.9, 4.4, 7.7 | |
| `cancel` (batch 5 rework) | 7.2, 7.3, print C | Klipper path only; Marlin `M410` never on hardware |
| `fan_test` | 1.14, 2.1, 7.6 | |
| `extrude_test` | 2.2, 6.1, 7.6 | hot only in 6.1 |
| `axis_test` | 3.3, 3.4, 7.6 | |
| `driver_status` | 1.3, 3.2, 7.7 | |
| `get_log` | 1.5, 2.10, 5.3 | includes the redaction check |
| `service_health` | 1.4, 2.10 | |
| `connection` | 1.6, 2.9, 2.10, 2.11, 4.2, 5.2, 7.6 | reset_board on the real board in 5.2 |
| `get_config` / `set_config` | 1.7, 2.7, 2.8 | |
| `tls_status` | 1.8 | |
| `firmware_info` | 1.2 | |
| `backup_settings` | 1.12, 7.7 | |
| `restore_settings` | 1.15, 4.3, 5.8, 5.9 | identical, preview, a real restore with RESTART |
| `post_flash_check` | 1.13, 5.12 | without a flash |
| `sd_card` | 1.11 | Klipper answers `supported: false` |
| `reboot_board` | 5.1, 7.6 (refusals only) | **Not testable on hardware:** it is simulated-only by design; on the real board the only test is that it is refused and sends nothing |
| `tools/flash_prepare.py` | see below | **Laptop only**; never writes a card |

**`flash_prepare.py` (laptop, no printer needed):** `python3 tools/flash_prepare.py --help`, `prepare --help`,
`verify --help` and `python3 tools/flash_prepare.py self-test` (made-up devices, touches nothing). Pass: help prints and
`self-test passed`. Optionally `prepare <a klipper.bin> --stage <a scratch folder>` with **no `--device`**: it stages and
prints the commands; do not run the printed commands. A real flash (the batch 7 file's smoke check) is out of scope here: it
needs the user's own decision, the card moved by hand and a full power cycle.

**Batch 3 parts covered:** pushed pin (3.5), failed probe (3.6), job guard during a print (7.6), soak past the real 600 s
idle timeout (4.6); also the leftovers from its PROGRESS row: set_home_offset (3.7), leveling off/on (3.8), mesh_clear (3.9),
a soak during a mesh (4.5), probe_calibrate with paper (5.4).

---

## (d) Restore and clean up (always, even after a stop)

- [ ] **8.1 printer.cfg back and checked.** If step 5.10 did not already match:
  ```sh
  adb shell "run-as <app id> sh -c 'cat > files/klipper/printer.cfg'" < ~/printer-backups/printer-<date>-before-plan.cfg
  adb shell run-as <app id> sha256sum files/klipper/printer.cfg
  sha256sum ~/printer-backups/printer-<date>-before-plan.cfg
  ```
  The two SHA-256 values must be equal (and equal to step 0.6).
- [ ] **8.2 Restart klippy after a restore:** `send_gcode command=RESTART confirm=true`; `get_status`: reconnected, klippy
  ready; wait 15 s, `mesh_get`: `default` loaded.
- [ ] **8.3** `[idle_timeout]` back to 600: `send_gcode command="SET_IDLE_TIMEOUT TIMEOUT=600"` (if any step changed it;
  a klippy restart also puts back the printer.cfg value).
- [ ] **8.4 Heaters off:** `cooldown`; `get_status`: both targets 0; no `hold_temperature` or `wait_for` left
  (`get_operation`, `cancel_operation` any left over).
- [ ] **8.5 Test files:** `list_files`; `delete_file name=plan-test.gcode` if still there; keep the first-layer file if it
  was there before, delete it if this plan uploaded it.
- [ ] **8.6 Test backups:** list them with `restore_settings` (no `name`); the backups this plan made are
  `plan-<date>-start`, `plan-<date>-during-print` and every `pre-restore-<date>` from step 5.9. There is no MCP delete for
  backups: leave them (they live in the app's private files and do not affect the printer) and list their names in the notes,
  or remove them by adb only if the user asks.
- [ ] **8.7 Old printer.cfg copies:** `SAVE_CONFIG` (5.6) and `restore_settings` (5.9) leave `printer-<date>_<time>.cfg`
  beside printer.cfg; list them with `adb shell run-as <app id> ls files/klipper/` and note them (harmless; remove only if
  the user asks).
- [ ] **8.8** `idle_temp_poll` (2.7) and any other `set_config` value back to the value from 0.5; `get_config` to check.
- [ ] **8.9** The safety lock back **ON** in the app (the person does it); `get_config key=real_safety_lock`: `true`.
- [ ] **8.10** BLTouch stowed and its light steady; head parked; motors off (`steppers`, off).

---

## (e) Results

| Step | Date | Result (pass / fail / skipped) | Notes |
|---|---|---|---|
| 0.1 build | | | |
| 0.2 install | | | |
| 0.6 printer.cfg SHA-256 | | | |
| 1.1 to 1.15 | | | |
| 2.1 to 2.11 | | | |
| 3.1 to 3.10 | | | |
| 4.1 to 4.8 | | | |
| 5.1 to 5.12 | | | |
| 6.1 | | | |
| 7.1 to 7.10, print C | | | |
| flash_prepare.py | | | |
| 8.1 to 8.10 | | | |

Add one row per failed or surprising step (copy the step number) rather than editing the summary rows.

## Findings

Do not fix anything during the run. Each finding (a failed step, an unexpected reply, a message that reads wrong, anything
that needed a manual recovery) goes, with the step number, the call, the reply and the time:

- into the **"Carried over"** list of `batch-4-mesh-and-tuning.md` (the next batch to be built), numbered after the items
  already there; or
- into a new notes file next to this plan (`REAL-PRINTER-NOTES-<date>.md`) when it is long or not clearly batch 4 work.

Security findings (a secret in clear text, a refusal that did not refuse, a reboot or reset that acted) go first in that list.
When the run is done, update the PROGRESS rows of batches 3, 5, 6 and 7 in `README.md` with what was checked on the printer.
