# Printer Bridge: Android app

A native Android app that runs on the phone attached to the printer and does everything for everyday printing. It embeds the unmodified `ch340_serial.py` driver through [Chaquopy](https://chaquo.com/chaquopy/) (CPython 3.13 inside the app) and talks to the printer through Android's USB Host API. It drives Marlin boards (the stock Ender 3 and the SKR Mini E3 V3.0) and Klipper (klippy runs inside the app).

Features:

- A foreground service that owns the USB connection and the print job, and survives backgrounding and screen-off.
- A native status UI, a web dashboard, a REST API and an MCP server (for Claude Code and other MCP clients). The MCP tools are the same on Marlin and Klipper: raw G-code, temperatures, moves, fans, settings, phone status, long-running operations, soaks and waits (batches 0 to 2 of the plan in [`docs/mcp-batches/`](docs/mcp-batches/README.md); probe and leveling tools come next).
- Long commands never hold a request. A slow G-code command (homing, `M109`/`M190`, `G29`, `M303`, `BED_MESH_CALIBRATE`, `PID_CALIBRATE` ...) returns an operation with a `job_id` after `wait_s` (HTTP 202), and `hold_temperature`, `wait_for`, `notify` and `schedule_notification` run in the app, so a soak finishes even when no session is open.
- Pause with park, retract and reheat; resume restores the exact position and state.
- Telegram notifications for print done, print error, soaks and waits. Link-loss messages go out only when something was running (a print, a soak, a wait or a heater on), with the firmware's own heater cut-off stated honestly (Marlin: the `M85` seconds left; Klipper: no countdown, the board cuts the heaters about 3 s after losing klippy). An idle printer stays silent.
- Phone alerts while the printer is busy: low battery and not charging, thermal throttling, Wi-Fi or VPN drop, slow responses.
- Optional HTTPS: a self-signed certificate out of the box, or a Let's Encrypt certificate the app obtains and renews itself (DNS-01 through the GoDaddy API). Plain HTTP stays the default.
- Board detection: the stock Ender 3 board (CH340) and the SKR Mini E3 V3.0 (native USB CDC) are recognised from their USB ids, and the firmware identifies itself through `M115` (family, version, capabilities).
- A Klipper backend (klippy runs inside the app, detected from the board, see [`docs/KLIPPER.md`](docs/KLIPPER.md)).
- Built-in simulators for testing without a printer: a simulated Marlin (`fake`, `sim-usb` and `sim-cdc`), a text-level fake Klipper (`fake-klipper`) and real klippy against a fake MCU (`sim-klipper`).

## Status

Tested on a Redmi Note 9 Pro (LineageOS 22.2).

Verified on real hardware:
- **Stock Ender 3 (Marlin 1.1.6.2):** connecting and reconnecting without resetting the board; heating, homing and leveling moves from the API and MCP; full prints of 7,329, 147,423 and 352,009 lines (the longest took 4h23m), all with zero resends; dashboard, REST and MCP over Wi-Fi; Telegram to a real chat.
- **SKR Mini E3 V3.0 with a BLTouch, on Klipper** (MCP batches 1 and 2, December 2026): heating, safe moves, settings and fans; `hold_temperature` soaks, including klippy's idle timeout cutting a long soak and the hold putting the target back; `wait_for`, timers and `notify`; unplugging the USB cable while idle (silent) and during a soak (message with the heater cut-off); a 25-point `BED_MESH_CALIBRATE`.
- **SKR Mini E3 V3.0 on Marlin 2:** detected, identified from `M115`, two 5,003-line bench jobs (no heaters or motors), 0 resends, 0 stalls, 530 s each, and the MCP foundation tools (batch 0).
- **HTTPS:** the app obtained a production Let's Encrypt certificate on the phone (DNS-01 through GoDaddy) and serves REST and MCP over it, verified with the system trust store. No print has run over HTTPS yet.

Only tested against simulators so far:
- Marlin on the MCP batches 1 and 2 tools.
- Pause, park and resume on a real print, including pausing during heat-up.
- Unplug and replug during a print, the USB permission-denied path, and `/api/reset_board`.
- Doze and battery-optimization behavior on the phone over a long print.
- A VPN drop (the phone alert exists; it cannot be simulated).

Emulator test suites (`tools/e2e_fake.py`, `tools/e2e_klipper_fake.py`, which share `tools/e2e_batch2.py`): Marlin fake 248 checks, fake Klipper 218, real klippy on a fake MCU 96.

## Quick start

Needs JDK 21, the Android SDK, a **Python 3.13** interpreter for the build, and a phone with wireless ADB (the printer occupies the USB port).

The app embeds Python 3.13 (Chaquopy), and the build needs a matching 3.13 interpreter to precompile the Python sources. By default it looks for `python3.13` on `PATH`. One way to get it without touching the system Python: `uv python install 3.13` (puts `python3.13` in `~/.local/bin`). Or point the build at any 3.13 interpreter with `-PbuildPython=/path/to/python3.13`. The build stops with an explanatory error if none is found.

```bash
./gradlew -Pabi=arm64-v8a -Pbackend=real assembleDebug     # phone build
./gradlew -Pabi=x86_64 assembleDebug                        # emulator build
# add -PbuildPython=/path/to/python3.13 if python3.13 isn't on PATH
# add -PklipperDir=/path/to/klipper for Klipper support (GPLv3, not in this repo; revision tested: e6c3e65)
#   and -PklipperSimDict=<klipper.dict> for the sim-klipper backend (see docs/KLIPPER.md)
# add -PappId=<id> to build under a different application id
./deploy_phone.sh connect <phone-ip>:<adb-port>
./deploy_phone.sh install && ./deploy_phone.sh start
```

Then open `http://<phone-ip>:8080/`. Update with `adb install -r`; never uninstall, which wipes the settings, API token and USB permission.

## Docs

- [`docs/USAGE.md`](docs/USAGE.md): install, backends, the safety lock, printing, pause and resume, leveling, Telegram, HTTPS and Let's Encrypt, recovery and testing.
- [`docs/API.md`](docs/API.md): REST and MCP reference with request and response examples.
- [`docs/DESIGN.md`](docs/DESIGN.md): architecture, the hardware findings behind it, known limitations and the real-hardware test plan.
- [`docs/KLIPPER.md`](docs/KLIPPER.md): the Klipper backend, the differences from Marlin that the tools handle, and the host-loss behaviour of the board.
- [`docs/mcp-batches/README.md`](docs/mcp-batches/README.md): the MCP build plan, batch by batch, with the progress table. [`docs/MCP-ROADMAP.md`](docs/MCP-ROADMAP.md) is the full spec.

## Security notes

- Control endpoints and `/mcp` need an API token. Over plain HTTP the token travels in clear text: use a trusted LAN or Tailscale, or turn on HTTPS ([USAGE.md](docs/USAGE.md#https-tls-and-lets-encrypt)).
- The service no longer logs the API token, but logcat still shows other operational details, so share it with care.
- The Telegram bot token and chat ID are entered in the app and are never stored in this repo.
- GoDaddy API credentials (for Let's Encrypt DNS-01) are stored only on the phone, encrypted with an Android Keystore key, and are never returned by the API or logged. They can change every DNS record of the domain; see the threat model in [DESIGN.md](docs/DESIGN.md#tls-and-acme).

The CH340 driver has one source, `legacy/ch340_serial.py` at the repository root. The Gradle task `syncCh340` copies it into `app/src/main/python/` (git-ignored) before every build, and fails the build if the source is missing, so the app never embeds an edited or stale copy; edit only the `legacy/` file. `spike-archive/` holds the early Chaquopy spike code (including DTR-toggling test suites that must never ship) and `klipper-spike/` the Klipper feasibility spike; neither is compiled.
