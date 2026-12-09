# MCP roadmap: what a fresh session needs to run the printer

Written 2026-10-24 after a long hands-on session (SKR Mini E3 V3.0 + BLTouch: leveling, mesh, offsets, PID,
fans, first-layer tests). Goal: **a new Claude session with no context can do everything below through the
MCP server alone**, without remembering any conversation, curl recipe or Marlin quirk.

Today the MCP server (`McpHandler.kt`) has 9 tools: `start_print`, `get_status`, `pause`, `resume`, `cancel`,
`home`, `check_temps`, `list_print_history`, `list_files`. Everything else in this session went through
`POST /api/gcode`, `PUT /api/files/...` or `POST /api/reset_board` by curl with a bearer token. MCP has **no raw
G-code, no moves, no temperature setting, no settings, no probing, no mesh, no upload**.

## 1. Things we do regularly (from this session and the earlier ones)

| # | Activity | How it went today | MCP coverage now |
|---|---|---|---|
| 1 | Check the printer is alive: connected, halted, firmware/board, temps, position known | `/api/status`, `M105`, `M114`, `M115` | partial (`get_status`) |
| 2 | Recover: board halted, USB lost, app unresponsive, board restarted (position and unsaved offsets lost) | `POST /api/reset_board`, ssh logcat, asking the user to replug | none |
| 3 | Heat bed and nozzle, **soak** 10 or 15 min with automatic re-send if targets drop, tell the user when done | background python `hold.py` polling `M105` every 30 s | none |
| 4 | Cool down and make safe (heaters, fan, steppers off, head lifted) | several raw commands | partial (`cancel` only for jobs) |
| 5 | Home, then lift to a safe height (Z30) before heating | `G28`, `G1 Z30` | `home` only |
| 6 | **Safe approach moves**: lift to Z5, move XY, step down Z3, 2, 1, 0.5, 0.3, 0.2, 0.1 for the paper test (never below Z0.1) | one `G1` per call, `M400` after each | none |
| 7 | **Paper test**: user answers "too tight / light drag / too loose", we step Z or shift `M206` | by hand | none |
| 8 | **Set/save offsets and settings**: `M206` (nozzle Z0), `M851` (probe), `M92` E steps, `M301`/`M304` PID, `M500`, read all with `M503` | raw G-code | none |
| 9 | **Probe operations**: deploy/stow (`M401`/`M402`), read trigger (`M119`), single probe (`G30`), five-point check, repeatability (5x `G30`) | raw G-code, parsing text by hand | none |
| 10 | **Measure the probe Z offset**: deploy, step the head down 0.5, 0.2, 0.05 mm reading `M119` until `TRIGGERED` | shell loop around the API | none |
| 11 | **Knob leveling with the probe**: probe a corner, say how many eighths to turn which way, re-probe, repeat; silicone spacers are nonlinear | by hand, one call per probe | none |
| 12 | **Mesh**: `G29` (about 2 min, outlives the app's request limit), read `M420 V`, subtract the base height from 25 points with `M421`, verify by step count, `M500` | 30 raw calls | none |
| 13 | **Upload a G-code file and start the print**, watch it, report health (progress, resends, errors) | `PUT /api/files`, `POST /api/print`, `/api/status` | `start_print`, `get_status`, `list_files` (no upload) |
| 14 | **Stop a bad print safely**: cancel, wait for it to end, lift the head, heaters/fan/steppers off | `POST /api/cancel`, then raw commands, once only the power switch worked | `cancel` (no lift) |
| 15 | **Extrusion test**: mark filament, extrude N mm slowly, measure | `M83`, `G1 E100 F120` | none |
| 16 | **Fan tests**: `M106 P0/P1/P2`, controller fan via `M17`, LEDs | raw G-code | none |
| 17 | **Axis and endstop tests**: relative `G91` jogs, `M119` while pressing switches, `M122` driver check | raw G-code | none |
| 18 | **Long jobs**: `M303` PID autotune (minutes), `G29` | HTTP 409 after about 140 s, board kept going, commands then refused | none |
| 19 | **Timers and notifications**: "tell me when the soak is done", "tell me when the nozzle is below 50 C" | background script plus the user reading my reply | none (app has Telegram, no tool) |
| 20 | **Read app logs** to see why it hung (NanoHTTPD errors, heartbeat, USB errors) | `ssh ... logcat` | none |
| 21 | **Firmware and board facts**: version, `Z_PROBE` capability, settings stored | `M115`, `M503` | partial |
| 22 | Config and TLS: token, safety lock, certificate days left | REST | none |
| 23 | **Flash firmware from the SD card** (BTT BLTouch image): find the card, FAT32 and 32 GB check, copy `firmware.bin`, unmount, user moves the card and power-cycles, then check the version, whether `Z_PROBE` appeared, and what the flash did to the saved offsets and mesh | laptop shell (`lsblk`, `udisksctl`, `cp`, `sha256sum`), then `M115`, `M503`; a first attempt failed because the board never fully restarted, a second because the first card was the wrong format | none |
| 25 | **Is the phone OK?** battery, charging, thermal throttling, Wi-Fi/VPN: the app reports only wake lock, Doze, screen and battery-optimization exemption today; we saw the phone drop off the network twice in one session | `ssh` and asking the user | partial (`service` block) |
| 24 | **Back up and restore the saved settings** around a flash or a bad session (offsets, probe offset, PID, E steps, mesh) | read `M503` by hand, retyped values | none |

Not phone-MCP material (stays on the laptop or with the user): slicing with OrcaSlicer, turning knobs, cleaning
the bed and nozzle, editing the knowledge base. **SD-card flashing is split** (section 3b): the physical steps
(card into the laptop, card into the board, power cycle) stay with the user, and the app and a laptop helper
do everything around them.

## 2. Design rules for the new tools

1. **Parsed JSON, not raw text.** Return numbers and a `warnings` list. Every motion tool returns the new
   position, the temperatures and whether leveling is on.
2. **Latency.** A call can take about 20 s when the app is struggling, so offer **batch** calls and tools that do
   a whole procedure server-side.
3. **Long operations are async jobs** (`G29`, `M303`, soak, waits): return a `job_id` at once, never hold the
   HTTP request past about 100 s (today it dies at about 140 s with a 409 while the board keeps working); poll
   with `get_operation`, stop with `cancel_operation`.
4. **Safety lives in the server**, not in the caller: refuse motion during a print (exists), never go below
   logical Z0.1 on a paper-test move, lift before changing XY near the bed, clamp to the soft limits, never
   heat the nozzle above a limit without the hotend fan, require `confirm: true` for `M502`, `reset_board`, firmware
   or EEPROM-wide changes, honor the existing safety lock.
5. **State awareness.** `get_status` should also say: homed since boot, leveling on/off, mesh loaded and its
   range, `M206`, `M851`, `M92 E`, current fan speeds, endstops, probe state. A fresh session should not need to
   run seven commands to learn this.
6. **Self-documenting.** Ship an operating guide as an MCP **resource** and the main workflows as MCP
   **prompts** (section 4), and rewrite the server `instructions` (currently says "Ender 3 (Marlin 1.1.6, no
   Z-probe)", which is out of date).

7. **Version aware** (section 3c): every tool checks the connected board's firmware and capabilities and either
   adapts or answers `unsupported` with a reason, instead of sending a command the firmware does not know.

## 3. Missing tools, by priority

P0 = needed to do today's whole session through MCP. P1 = we did it regularly or it removes real friction.
P2 = nice to have.

### Foundation (P0)

| Tool | Arguments | Does / returns | Notes |
|---|---|---|---|
| `send_gcode` | `command` (string) or `commands[]`, `wait_for_moves` (bool), `stop_on_error` | Sends G-code through the same guard as `POST /api/gcode`; returns reply lines per command | The master key. Batch removes most of the 20 s round trips |
| `set_temperature` | `hotend?`, `bed?`, `wait?` | `M104`/`M140` (or `M109`/`M190` if `wait`); returns temps | Refuse above the configured maximum |
| `cooldown` | `steppers?`, `lift_z?` | Heaters off, fan off, optional `M84`, optional lift | `safe_shutdown` = the sequence we did by hand |
| `hold_temperature` | `hotend`, `bed`, `minutes`, `notify` | Async: heats and holds, polls `M105`, re-sends targets if they drop, **sends a Telegram message when the soak is done** (and on trouble); `status` and `stop` variants | The soak. Replaces `hold.py` |
| `move` | `x? y? z? e?`, `feedrate`, `mode` (absolute/relative), `safe` (lift first), `wait` | Guarded move; returns position | `safe: true` = lift to Z5, move XY, descend |
| `park` | `z` (default 30), `x? y?` | Lift (and park) | |
| `steppers` | `enable` (bool), `axes?` | `M17`/`M84` | |
| `get_settings` | none | Parsed `M503`: steps, feedrates, accel, jerk/JD, `M206`, `M301`, `M304`, `M851`, `M420`, mesh, `M906`, `M710` | |
| `set_setting` / `save_settings` | name + value; none | e.g. `M206 Z`, `M851 Z`, `M92 E`; `M500` | `reset_settings` (`M502`) needs `confirm` |
| `board_info` | none | Parsed `M115`: firmware, build date, machine, capabilities incl. `Z_PROBE`, `AUTOLEVEL` | |
| `endstops` | none | Parsed `M119` | |
| `connection` | `action` (connect/disconnect/reset_board), `confirm?` | Plus a plain-language reason when the link is down and what the user should check | |
| `upload_file` / `delete_file` | name, content (base64) or text | Mirror of `PUT`/`DELETE /api/files` | |
| `get_operation` / `cancel_operation` | `job_id` | Poll or stop an async operation | |

### Probe, leveling and mesh (P0)

| Tool | Arguments | Does / returns | Notes |
|---|---|---|---|
| `probe_point` | `x`, `y`, `repeat` (1 to 10) | `G30` at a probe position; returns each reading plus mean and spread | Head lifted first; state which XY is probe XY and which is nozzle XY |
| `probe_five_point` | `reference` (center or a number) | The four corners and the center; table, spread, drift against the stored mesh, "rebuild?" verdict | The cheap per-session check of the mesh policy |
| `probe_trigger_scan` | `x`, `y`, `from_z`, `to_z`, `steps[]` | Deploy, step down reading `M119` until `TRIGGERED`, return the trigger Z, stow | Measures the `M851` Z offset |
| `set_home_offset` | `z` or `delta` | Sets `M206 Z`, re-issues a safe Z, optionally `M500` | Direction is easy to get wrong: negative moves the nozzle away from the bed |
| `paper_step` | `x`, `y`, `z` | Lift, move, step down to `z` (never below 0.1 unless allowed); returns position | One call per answer in the paper test |
| `probe_deploy` / `probe_stow` / `probe_status` | | `M401`/`M402`/`M119` | `open` means deployed and free; `TRIGGERED` is stowed or pushed |
| `mesh_rebuild` | `save?`, `base` (auto = minus `M206 Z`) | `G29`, then subtract the base from every point (`M421 Q`), verify, optionally `M500`; returns the grid and stats | Async (about 2 min); today 30 manual calls |
| `mesh_get` / `mesh_clear` / `mesh_set_point` | | `M420 V` parsed, clear, `M421` | |
| `mesh_verify` | none | Step-count test at the centre at Z8: expected (8 + base + centre) x 400 within 10 steps | Catches a mesh holding absolute heights |
| `leveling` | `enable` (bool) | `M420 S0/S1` | This firmware turns leveling ON after every `G28` |
| `level_step` | `corner`, `reading`, `target`, `history[]` | Direction (clockwise from below raises) and the remaining error in mm, **no turn count**: silicone spacers are not linear, so advise a small step and a re-probe; records what each reported step did | P1 |

### Printing and recovery

| Tool | Priority | Arguments | Does / returns |
|---|---|---|---|
| `preflight_check` | P0 | `file` | Checks the printer is connected, homed, leveling state, mesh range sane (no absolute values), `M206`/`M851` saved, nozzle and bed temps in the file against limits, hotend fan; returns pass/fail with reasons. **Stale-mesh guard.** |
| `safe_stop` | P0 | `reason?` | `cancel` if a job runs, wait until it ends, lift the head, heaters/fan/steppers off; returns what is still hot |
| `wait_for` | P0 | `temp_below` or `temp_above` or `job_state` or `seconds`, `timeout` | Async: returns when met, so a session can say "tell me when the nozzle is below 50 C" |
| `job_health` | P1 | `job_id?` | Resends, pauses, stalls, USB errors, last lines, temperature stability, per-layer notes |
| `file_info` | P1 | `file` | G-code header: estimated time, temperatures, layers, filament, start G-code contents (does it home? `M420`?) |
| `get_temp_history` | P1 | `minutes` | REST has it, MCP does not |
| `live_z_adjust` | P2 | `delta` | `M290` babystep during the first layer |
| `print_overrides` | P2 | `speed?`, `flow?`, `fan?`, temps | `M220`/`M221`/`M106`/`M104` during a job |

### Diagnostics and maintenance (P1)

| Tool | Arguments | Does |
|---|---|---|
| `fan` | `index`, `speed` | `M106 P<n> S<v>`; report which fans are automatic (hotend above 50 C, controller with motors) |
| `fan_test` | none | Cycle fans and ask the user which one moved |
| `extrude_test` | `mm`, `speed`, `temp` | Heat if needed, `M83`, `G1 E<mm>`, return; refuses below minimum extrusion temperature |
| `axis_test` | `axis`, `mm` | Relative jog and back |
| `driver_status` | none | Parsed `M122`: per-driver connection test, current, mode |
| `pid_autotune` | `target` (hotend/bed), `temp`, `cycles`, `apply`, `save` | Async `M303`; returns the new Kp/Ki/Kd |
| `get_log` | `since`, `level`, `grep` | App log, last USB failure, HTTP errors, heartbeat; the `ssh logcat` equivalent |
| `service_health` | none | Response time of the app, last USB error, uptime, wake lock, Wi-Fi/Tailscale |
| `phone_status` | none | The phone: battery (level, charging, source, temperature, health), thermal status, power-save/Doze, network (Wi-Fi/mobile, signal, VPN), free storage and memory, screen state. **P0-ish: the phone is the print's single point of failure**; moved into batch 1, alerts in batch 2 |
| `sd_card` | `action` (status/list) | `M21`/`M20` |
| `notify` / `schedule_notification` | `message`, `minutes` | Telegram message (app already has it) |
| `get_config` / `set_config` | | Allow-listed config keys; never expose the token, GoDaddy credentials or Telegram token |
| `tls_status` | none | Certificate days left, last renewal |

### 3b. Firmware flashing from the SD card

**What cannot be automated:** the firmware reaches the board only from its own SD slot at power-up. This board
reports `BINARY_FILE_TRANSFER:0`, and `M28` sends text lines, so the app cannot copy `firmware.bin` to the card
over USB. The card goes to the laptop and then to the board by hand, and the board needs a **full power cycle**
(24 V off, USB unplugged if the SW_USB cap is on) so the bootloader runs. Everything else can be a tool.

Phone MCP (app side):

| Tool | Priority | Arguments | Does |
|---|---|---|---|
| `firmware_info` | P0 | none | Parsed `M115` plus **which known image this is** (matched by build string against a table of the BTT images and the shipped build, with checksums and what each one supports) |
| `sd_card` | P1 | `action` (status/list) | `M21`/`M20`: is a card in the board's slot and readable. A card the running firmware can read is a good sign for the flash, but not a requirement (`M20` lists only G-code files, not `firmware.bin` or `FIRMWARE.CUR`) |
| `backup_settings` | P0 | `name?` | Snapshot of everything `M503` reports (steps, `M206`, `M851`, PID, `M92`, `M906`, `M710`, `M420`, mesh `G29 W` lines), stored in the app with the firmware build it came from |
| `restore_settings` | P0 | `name`, `confirm` | Re-applies a snapshot, then `M500`; warns when the snapshot came from a different firmware build, because probe and Z offsets may need re-measuring |
| `post_flash_check` | P0 | `expected_build?`, `expected_capabilities?` | After the user power-cycles: reconnects, checks the build string changed, `Z_PROBE`/`AUTOLEVEL` as expected, `M503` state (did the EEPROM survive? offsets? mesh?), endstops, fans, temps; says what to redo (home cold, offsets, mesh) |
| `reboot_board` | P1 | `confirm` | Software restart (`reset_board` today; on the SKR also `M997` if built in) so the bootloader reads the card without touching the power switch; says plainly if the board did not restart |

Laptop helper (a small local MCP server or a skill, **not** the phone app): `flash_prepare`, with arguments `image`
(name from a local image library, with checksums) and `device?`. It finds the removable card (`lsblk`), checks
**FAT32 and 32 GB or less** (a 947 MB FAT16 card was not read; a 29.7 GB FAT32 card was), refuses to
touch anything but a removable device, copies the image as `firmware.bin`, verifies the checksum, leaves the
other files alone, syncs and unmounts, and prints the next steps for the user. A second call `flash_verify`
re-mounts the card and reports whether `firmware.bin` became `FIRMWARE.CUR` (the sign that the bootloader
flashed it). Image library: `firmware/skr-mini-e3-v3/` in the project (BTT `firmware-ender3.bin`,
`-bltouch.bin`, `-bltouch-for-z-homing.bin`); the shipped Oct 2022 build is not available (cannot be read back
without DFU or SWD).

**Procedure the prompt `flash_firmware` should walk through:** (1) `backup_settings`; (2) `firmware_info` and
confirm the target image; (3) `flash_prepare`; (4) user: card into the board's slot, **full power cycle**; (5)
`flash_verify` on the card if it comes back out, or `post_flash_check`; (6) `restore_settings` or re-measure
offsets and rebuild the mesh; (7) update the knowledge base. Known traps: a card that is not FAT32 or is over
32 GB; the file must be named `firmware.bin` in the root; a restart that was not a real power cycle (USB kept the
board alive); a BLTouch image halts the printer on a probe error; an older image than the one on the board is a
downgrade.

### 3c. Version awareness

**Why:** today's session hit this repeatedly. `M851`, `G29`, `M420`, `M401` exist only on the BLTouch image (they
were "Unknown command" or absent before the flash); `M48` and `M123` are not compiled in; `M114` sometimes returns
only "ok" on the old board; `M503` prints the mesh as `G29 W` lines; opening the port resets a CH340 board and
not an SKR; the old board's M206 meaning was the same but its homing speed, acceleration and fan behaviour
differ; the Marlin 1.1.6 board has `Cap:Z_PROBE:0`. A fresh session should not need to learn this by trial.

**What "version aware" means:**
1. **A capability profile built at connect** (`board_info` / resource `printer://capabilities`): board family
   (Marlin 1.1.x CH340, Marlin 2.x SKR), firmware name and **build date**, the `M115` `Cap:` flags, the image
   identity (section 3b), bed size and Z limit (`M211`), probe present, mesh type and grid size (`M503`), SD,
   emergency parser, autoreport, and a list of commands **known to be missing** (found by `Unknown command`).
2. **Every tool checks the profile.** If a tool needs `Z_PROBE` and there is none, it returns
   `{"supported": false, "reason": "no probe in this firmware (Cap:Z_PROBE:0); flash a BLTouch image"}` and sends
   nothing. Tools adapt where they can (parse `M503` with or without mesh lines; use `M105` polling or
   `M155` autoreport; do not DTR-reset a CDC board; use the right fan indices).
3. **A quirks registry keyed by firmware build and board**, shipped with the app and shown in the operating-guide
   resource, so the printer's known behaviour travels with the server: e.g. (SKR, Mar 11 2022 BLTouch image) homing
   at 20 mm/s, leveling re-enabled after every `G28`, `G30` prints native Z, `G29` outlives the 140 s request limit,
   FAN1 automatic above 50 C, `M48` and `M123` unknown; (old CH340 board, Marlin 1.1.6.2) DTR reset on open, no probe,
   `M114` sometimes returns only "ok", `M206 Z-4.55` era values.
4. **Stored data is tagged with the firmware build it came from.** Settings snapshots, offsets and the mesh carry
   the build and the date; the server warns when they are applied to a different build or when the nozzle,
   probe, offsets or firmware changed since the mesh was built (the stale-mesh guard from `preflight_check`).
5. **The MCP server itself is versioned:** `serverInfo.version` plus a `schema_version`, an `app_version` and
   `git_commit` in `get_status`/`server_info`, and a `changelog` resource. Compatibility rule: **additive only**
   (new optional arguments, new tools, new fields); a renamed tool keeps its old name as a deprecated alias for
   at least one release, flagged in `tools/list`.
6. **Tool list follows the hardware where the transport allows:** hide probe and mesh tools when `Z_PROBE:0`
   (the stateless HTTP transport has no `listChanged` push, so the safe default is to keep them listed and
   return `unsupported`; revisit if the transport gets sessions).
7. **Per-printer profile:** a setting for which printer this is (old Ender 3 CH340, SKR + BLTouch), so the
   operating guide, prompts and defaults (park position, temperatures for the filament in use, offsets) are right
   without the caller saying so.

## 4. MCP resources and prompts (so a fresh session starts informed)

**Resource `printer://operating-guide`** (plain text, kept in sync with this repo): connection facts, units
and conventions, and the rules that cost time today:
- Z coordinates: **logical = native + `M206`**; `G30` prints native; leveling adds the mesh to every Z move.
- Never below Z0.1 in paper tests; shift `M206` instead (soft endstop at logical 0).
- Knob direction on this printer: **clockwise from below raises a corner, counterclockwise lowers it**;
  silicone spacers are nonlinear, size each step from the last probe.
- Probe reading: `z_probe: TRIGGERED` when stowed or pushed, `open` when deployed and free.
- Higher `G30` reading = higher bed.
- Lift the head to Z30 before any heating; home cold after a restart; position is unknown after a power
  cycle (`M114` shows a meaningless Z).
- A stale mesh ruins prints (leveling comes back ON after every home): rebuild after any change listed in the
  rebuild policy (see the knowledge base note "SKR Mini E3 V3.0 Mainboard" and the project `CLAUDE.md`).
- Fan map (FAN0 part, FAN1 hotend automatic above 50 C, FAN2 case/controller), reversed polarity on the
  stock fan plug, matte PLA at 205 to 215 C.
- When the app is unresponsive the power switch is the only sure stop.

**Prompts (workflows)**, each a short recipe that calls the tools above:
`after_power_cycle` (home cold, lift, leveling off, check offsets and mesh), `soak_and_level` (15 min soak,
five-point probe, knob steps), `rebuild_mesh` (the 9 steps in `CLAUDE.md`), `measure_probe_offset`,
`first_layer_test`, `start_print_safely` (preflight, clean bed and nozzle, start, watch first layer),
`safe_shutdown`, `diagnose_fans`, `diagnose_extrusion`.

**Server `instructions`:** replace the Marlin 1.1.6 / no-probe sentence with the current setup (SKR Mini E3 V3.0,
BLTouch, mesh leveling, safety lock status) and point at `printer://operating-guide`.

## 5. Suggested build order

**The build is split into 10 batches, one per session, each in its own short file: `mcp-batches/README.md`
(index, shared rules, progress table) and `mcp-batches/batch-N-*.md`. A build session loads only the README and
one batch file, not this whole document.** The list below is the original rough order; the batch files
supersede it (version awareness moved first, into batch 0).

1. `send_gcode` (+ batch), `set_temperature`, `cooldown`, `move`/`park`/`steppers`, `get_settings`,
   `set_setting`/`save_settings`: this alone covers most of today with fewer calls.
2. Async operation framework (`get_operation`, `cancel_operation`) with `hold_temperature`, `wait_for`,
   `mesh_rebuild`, `pid_autotune`.
3. Probe and leveling tools (`probe_point`, `probe_five_point`, `probe_trigger_scan`, `paper_step`,
   `set_home_offset`, `mesh_verify`, `leveling`).
4. `preflight_check`, `safe_stop`, `job_health`, status fields (leveling, offsets, homed, mesh).
5. Resource and prompts, `instructions` rewrite.
6. Diagnostics (`fan`, `extrude_test`, `get_log`, `service_health`, `driver_status`), notifications, config.
7. **Version awareness** (capability profile at connect, `unsupported` answers, quirks registry, tagged settings,
   `server_info`) should come **early**, right after step 1, because every later tool depends on it.
8. Firmware flashing support: `firmware_info`, `backup_settings`/`restore_settings`, `post_flash_check`,
   `reboot_board`, and the laptop helper `flash_prepare`/`flash_verify`.

Also fix while there: the HTTP request limit (about 140 s) that turns long commands into 409 conflicts; the 20 s
response time after a Wi-Fi drop or restart; a print job that failed at line 0 with `USB write failed`; and
`cancel` returning "printing" while it runs on (it should stop motion at once).

## 6. Related notes

- Knowledge base: "Printer Bridge App (Operating Guide)", "SKR Mini E3 V3.0 Mainboard" (the leveling and mesh
  procedure, with numbers), "Printer Maintenance".
- Project `CLAUDE.md` (`~/Projects/3dprinting`): "Leveling and mesh on the SKR + BLTouch" and "Future work:
  Printer Bridge app".
