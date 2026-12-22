# Project notes for Claude Code sessions

This repository is public. Nothing private goes into it: no IPs, hostnames, tokens, user names or private paths,
in code, docs, commits or this file.

## What this is

- `android-app/`: an Android app (Kotlin plus Chaquopy, CPython 3.13 embedded) that runs on a phone attached to a
  3D printer over USB and serves a dashboard, a REST API and an MCP server. Marlin: the stock Ender 3 (CH340) and the
  SKR Mini E3 V3.0. Klipper: klippy runs inside the app (`app/src/main/python/klipper_link.py`).
- `legacy/`: `ch340_serial.py` is the ONE source of the CH340 driver. The Gradle task `syncCh340` copies it into
  `android-app/app/src/main/python/ch340_serial.py` (git-ignored) before every build. Edit only the `legacy/` copy.
  The rest of `legacy/` is the old Termux scripts.
- `spike-archive/` and `klipper-spike/` (under `android-app/`) are old spikes, not compiled.

## Build

- The laptop has no `java` on PATH. Use the JDK at `~/.local/opt/jdk-21.0.12.1+1`:
  `export JAVA_HOME=~/.local/opt/jdk-21.0.12.1+1 PATH=~/.local/opt/jdk-21.0.12.1+1/bin:$PATH`
- The build needs Python 3.13: `python3.13` on PATH (`~/.local/bin/python3.13`) or `-PbuildPython=<path>`.
- Gradle flags (header of `android-app/app/build.gradle.kts`):
  - `-Pabi=arm64-v8a` (phone) or `-Pabi=x86_64` (emulator)
  - `-Pbackend=real` (the default backend on first launch; the default is `fake`)
  - `-PappId=<id>`
  - `-PklipperDir=<klipper checkout>`: commit `e6c3e65` is the tested one. **Without it the app has no Klipper.**
  - `-PklipperSimDict=<klipper.dict>`: for the `sim-klipper` test backend (needs `-PklipperDir` too)
- `deploy_phone.sh build [appId]` passes only the app id to Gradle (always arm64-v8a with backend real). It adds no
  `-PklipperDir`, so it builds an app with no Klipper, and it ignores any other flags. To build for the phone, run
  `./gradlew` yourself with the flags above.
- A changed Python file (e.g. `klipper_link.py`) needs a rebuild: Chaquopy packs the Python sources into the APK.

## The phone

- The app id installed on the author's phone is `com.example.chaquopyspike`, not the default
  `com.javcabr.printerbridge`. Build with `-PappId=com.example.chaquopyspike`.
- **NEVER uninstall it.** Uninstalling wipes the settings, the API token and the USB grant. Install only with
  `adb install -r` (or `APP_ID=com.example.chaquopyspike ./deploy_phone.sh install`).
- An APK signed with another machine's debug key fails with `INSTALL_FAILED_UPDATE_INCOMPATIBLE`. Build the phone
  APK on the laptop, never on the build server.
- The wireless-debugging port changes every time it is re-enabled. The user gives it to you:
  `adb connect <phone host>:<port>`.
- Never read the API token from the phone unless the user hands it over or explicitly allows it.

## Emulator tests

- `tools/e2e_fake.py`: Marlin fake. `tools/e2e_klipper_fake.py --backend fake-klipper|sim-klipper`. The shared
  batch checks are in `tools/e2e_batch2.py` and `tools/e2e_batch3.py` (`async def run(env)`); a new batch adds a
  file like those.
- Baselines after batch 3: Marlin 313, fake-klipper 296, sim-klipper 107 checks.
- They run on the build server: 3 emulators in parallel, run by a rig script (`start|setup|run|status|stop`).
  There is no sudo there.
- The server's copy is not a git repo. Rsync `android-app/` and `legacy/` to it before building, excluding `build`,
  `.gradle`, `.kotlin`, `local.properties`, `evidence`, `spike-archive`, `klipper-spike`, `__pycache__` and
  `.claude_session_id`.
- The laptop can run out of memory. Run emulators and Gradle one at a time. Do not poll in long loops or chain
  sleeps: use a wait or a monitor.

## Rules for sessions

- Do not commit or push unless the user asks. They usually ask separately for a commit, then a merge to main, then
  a push.
- No real-printer tests unless the user says they are at the printer. A print may be running: call `get_status`
  first, and never touch heaters or motion during a job. Marlin is never tested on hardware. Heater tests use a bed
  at about 40 C and a cold nozzle unless the user says otherwise.
- Before any test that can write the Klipper `printer.cfg` (`SAVE_CONFIG`, `save_settings`), back it up:
  `adb shell run-as <app id> cat files/klipper/printer.cfg > ~/printer-backups/<dated name>` (outside the repo),
  and check its SHA-256. Afterwards, restore it the same way, check the SHA-256 again and restart klippy.
- For a batch task, read only the docs it lists: `docs/mcp-batches/README.md`, the batch file and the named
  sections of `docs/KLIPPER.md`. `docs/MCP-ROADMAP.md` is large: load it only when asked.

## Learned the hard way

- klippy `e6c3e65` prints `probe: at X,Y bed will contact at z=` for each sample and
  `Result: at X,Y estimate contact at z=` for `PROBE`. That z is a BED HEIGHT (trigger height minus z_offset, about 0
  when calibrated), not the trigger height. Read klippy's source for any reply you parse, and make the fakes print
  exactly the same text.
- `BED_MESH_CALIBRATE` clears the active mesh and keeps the new one in memory only (`save_config_pending`).
  `SAVE_CONFIG` writes it and restarts klippy: heaters off, printer un-homed. A 25-point run takes about 57 s.
- Klipper `[idle_timeout]` (default 600 s) turns the heaters off and un-homes the printer after a period with no
  motion. A heater command counts as activity, so `hold_temperature` sends keep-alives every idle_timeout/4. For a
  quick real test, use `SET_IDLE_TIMEOUT TIMEOUT=60`, then set it back to 600.
- Z conventions:
  - Marlin: logical Z = native Z + `M206 Z`.
  - Klipper: logical Z = native Z minus the `SET_GCODE_OFFSET` shift.
  - Klipper's probe z_offset is positive where Marlin's `M851 Z` is negative.
- BLTouch: Marlin reads `TRIGGERED` when stowed. Klipper reads `open` stowed and deployed, and `TRIGGERED` only when
  the pin is pushed.
- The MCP client gives up on a call after about 60 s, but the tool schemas allow `wait_s` up to 90 (known issue,
  item 6 of batch 4). The first call after a pause can fail with `ECONNRESET` (item 5): repeat it.

## Where things live (under `android-app/app/src/main/`)

- `java/.../server/mcp/*Tools.kt`: the tool groups. `McpRegistry.kt` lists them (one line per group).
  `server/McpHandler.kt` is only the JSON-RPC layer.
- `java/.../printer/MachineBackend.kt`: the reads that depend on the firmware (Marlin parsers, klippy in-process).
- `java/.../printer/Operations.kt` (operations, the slow-command list) and `server/mcp/AsyncTools.kt` (holds,
  waits, timers).
- `java/.../printer/FakeMarlin.kt` and `FakeKlipper.kt`: the fake printers the emulator tests use.
- `python/klipper_link.py`: klippy in-process (status, endstops, profile, mesh).
- `android-app/docs/mcp-batches/`: the batch plans and the PROGRESS table. The next batch is 4.

## Open: sections the batch docs refer to

- `docs/mcp-batches/batch-4-mesh-and-tuning.md` and `batch-8-resource-prompts.md` cite a project CLAUDE.md
  section "Leveling and mesh on the SKR" (the 9-step mesh rebuild procedure).
- `batch-9-extras.md` cites a section "Slicing via OrcaSlicer CLI".
- Neither section is written yet. Ask the user for them; do not make them up.
