# Klipper backend

The app can drive a printer that runs Klipper. klippy (Klipper's host software) runs **inside the app**, in the
embedded Python, and the app talks to it in the Marlin G-code dialect klippy offers on its G-code port (the way
OctoPrint drives Klipper). So the controller, job streaming, pause/resume/cancel, the dashboard, Telegram, REST and
MCP all work unchanged.

Status: built and tested against klippy's own fake MCU, and against Klipper's real firmware (host build) over the
USB relay on the emulator. **Not yet run on a real Klipper board, nor on the phone.**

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

Known bug (unchanged): after a klippy restart the controller stays `halted` until `POST /api/connection` disconnect + connect. Only
`FIRMWARE_RESTART`/`RESTART` are let through the halted check so the way out exists.

## Not done / next

1. Run on a real Klipper board (flash Klipper, `SW_USB`/power rules as for Marlin), first with heaters off.
2. Timing on the phone under a real print (the planner measured about 45x real time at 200 segments/s on the phone).
3. USB reconnect after `FIRMWARE_RESTART` without a manual reconnect; an Android `hint` check on the real descriptor.
4. Klipper-aware MCP tools (offsets, probing, mesh) once batches 1 to 4 are written against backend-neutral operations.
5. Licence: this repo is GPLv2, Klipper is GPLv3. Bundling klippy in a distributed APK needs a decision.

## TODO: editing and reloading `printer.cfg` without adb and an app restart

(Noted 2026-12-02.) Today a config change means `adb push` into the app's private files dir (`run-as`, debug build only), then a
full service restart, then the USB permission dialog on the phone again. That is too much friction for tuning. Fix:
* `GET/PUT /api/klipper/config` (token, safety lock must be off for PUT) to read and replace `printer.cfg`, keeping a dated
  `.bak` on each write and validating that the file parses before replacing it;
* a reload that restarts only klippy inside the running service (klippy's own `RESTART` does this; `KlipperHost` needs to
  rebuild its reactor/pty and re-run `wait_ready`), so the app process keeps its USB permission;
* then `SAVE_CONFIG` (PID, probe offset, mesh) can write back and reload on its own.
