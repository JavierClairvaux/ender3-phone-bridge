# Printer Bridge (ender3-phone-bridge)

An Android phone that sits next to a 3D printer and runs it: it holds the USB connection, streams the print, and
serves a web dashboard, a REST API, an **MCP server** (so Claude Code and other MCP clients can operate the printer)
and Telegram notifications. No Raspberry Pi, no OctoPrint, no Moonraker.

It works with two kinds of firmware:

- **Marlin**: the stock Ender 3 board (CH340 USB-serial, Marlin 1.1.6.2) and the SKR Mini E3 V3.0 (native USB CDC,
  Marlin 2).
- **Klipper**: klippy runs **inside the app** (embedded Python), so a Klipper printer needs nothing but the phone.
  Tested on an SKR Mini E3 V3.0 with a BLTouch.

The app detects the board: plug a printer in and it works out which firmware it is talking to (USB ids first, then the
board's own `M115` reply).

The phone does the whole print on its own. It has run long jobs end to end, up to a 352,009-line print that took
4 h 23 min with zero resends, while the laptop was closed. Nothing else has to stay connected once a job starts.

```
 printer  <--USB-->  phone (Printer Bridge app)  <--Wi-Fi / tailnet-->  browser, curl, Claude Code, Telegram
```

## How it works

1. **Install** the app on the phone and plug the printer into its USB port. Android asks for USB permission once.
   Control the phone over wireless ADB, since the printer uses the only USB port.
2. **Set an API token** in the app. The dashboard is at `http://<phone-ip>:8080/` (HTTPS on `:8443` if enabled).
3. **Unlock the printer.** The safety lock starts on and allows only read-only commands (`M115`, `M105`, `M503`,
   `M114`, `M119`). Turn it off in Settings or with `POST /api/config {"real_safety_lock": false}` to heat and move.
4. **Print.** Slice with the start G-code that homes and heats, upload with `PUT /api/files/<name>`, then start it from
   the dashboard, `POST /api/print` or the MCP `start_print`. The job runs entirely on the phone; nothing else needs to
   stay connected.
5. **Operate by hand or with an agent.** Heating, moves, fans, settings, soaks, waits and timers are MCP tools (or
   `POST /api/gcode` for raw G-code). While a print is running the printer belongs to the job: heating and motion are
   refused.
6. **Get told.** Telegram messages for print done, errors, soaks, waits and a lost link; the dashboard and `/api/status`
   show live state.

## What it does

| Area | Details |
|---|---|
| Printing | Streams G-code with line numbers, checksums and resend handling; pause with park, retract and reheat; resume restores position and state; cancel works in any state. Survives backgrounding and screen-off (foreground service). |
| Dashboard and API | Responsive web dashboard, REST API, native status screen. Every control call needs an API token. |
| MCP server | Streamable-HTTP MCP at `/mcp`, same tools on Marlin and Klipper (see below). |
| Operations and timers | Long commands (homing, mesh, PID, heat waits) never hold a request: they come back as an operation with a `job_id`. `hold_temperature` soaks, `wait_for`, `notify` and `schedule_notification` run in the app, so a soak finishes with no session open. |
| Notifications | Telegram for print done, print error, soaks and waits. Link-loss messages only when something was running (a print, a soak, a heater on): an idle printer stays silent. |
| Phone alerts | While the printer is busy: low battery and not charging, thermal throttling, Wi-Fi or VPN drop, slow responses. |
| Safety | Real-printer safety lock (read-only commands only, on by default), heater limits from the firmware config, motion refused until homed, Klipper hotend-fan check, heating and motion refused during a print, `M85` inactivity shutdown on Marlin during a print. |
| HTTPS | Optional: self-signed certificate, or Let's Encrypt (DNS-01 through the GoDaddy API) obtained and renewed by the app. |
| Testing without a printer | Built-in simulated Marlin, a text-level fake Klipper, and real klippy against a fake MCU. |

## MCP tools

The tool set is built in batches (see [`android-app/docs/mcp-batches/README.md`](android-app/docs/mcp-batches/README.md)
and the spec in [`android-app/docs/MCP-ROADMAP.md`](android-app/docs/MCP-ROADMAP.md)).

| Batch | Status | Adds |
|---|---|---|
| 0 | done | capability profile per board, `send_gcode`, `board_info`, `server_info`, the `supported:false` convention |
| 1 | done | `set_temperature`, `cooldown`, `move`, `park`, `steppers`, `endstops`, `fan`, `get_settings`, `set_setting`, `save_settings`, `reset_settings`, `phone_status`, richer `get_status` |
| 2 | done | `get_operation`, `cancel_operation`, `hold_temperature`, `wait_for`, `notify`, `schedule_notification`, async `send_gcode`, disconnect notices, phone alerts |
| 3 to 9 | planned | probe and leveling, mesh and tuning, print safety and files, diagnostics, firmware flashing, operating-guide resource and prompts, extras |

The nine original tools (`start_print`, `get_status`, `pause`, `resume`, `cancel`, `home`, `check_temps`,
`list_print_history`, `list_files`) are unchanged. Not available yet through MCP: uploading a G-code file (use
`PUT /api/files/<name>`, see the API reference).

## Status

Tested on a Redmi Note 9 Pro (LineageOS 22.2).

Verified on real hardware:

- **Long prints from the phone alone:** it streams the whole job over USB and finishes it with no other device
  attached.
- **Ender 3, Marlin 1.1.6.2:** full prints of 7,329, 147,423 and 352,009 lines (the longest 4 h 23 min) with zero
  resends; connect and reconnect without resetting the board; heating, homing and leveling moves; dashboard, REST and
  MCP over Wi-Fi; Telegram.
- **SKR Mini E3 V3.0 with BLTouch on Klipper** (MCP batches 1 and 2): heating, safe moves, settings, fans, soaks with
  `hold_temperature` (including klippy's idle timeout cutting a long soak and the hold putting the target back),
  `wait_for`, timers and Telegram messages, unplugging the USB cable idle (silent) and during a soak (message with what
  the board does with the heaters), and a 25-point `BED_MESH_CALIBRATE`.
- **SKR Mini E3 V3.0 on Marlin 2:** detection and two 5,003-line bench jobs (no heaters or motors), and the MCP
  foundation tools (batch 0).

Only tested against simulators so far: Marlin on the MCP batches 1 and 2 tools; pause, park and resume on a real print;
unplug and replug during a print; `/api/reset_board`; Doze and battery-optimization behaviour over a long print.

Test suites run on an emulator with the fake and simulated backends: Marlin 248 checks, fake Klipper 218, real klippy
on a fake MCU 96 (`android-app/tools/`).

## Quick start

You need JDK 21, the Android SDK, a Python 3.13 interpreter for the build (`uv python install 3.13` gives one without
touching the system Python), and a phone you can install on with `adb`. The printer takes the phone's USB port, so use
wireless ADB.

```bash
cd android-app
./gradlew -Pabi=arm64-v8a -Pbackend=real assembleDebug      # phone build
./gradlew -Pabi=x86_64 assembleDebug                         # emulator build
# Klipper support: add -PklipperDir=/path/to/klipper (Klipper is GPLv3 and is not part of this repository)
./deploy_phone.sh connect <phone-ip>:<adb-port>
./deploy_phone.sh install && ./deploy_phone.sh start
```

Then open `http://<phone-ip>:8080/`. Update with `adb install -r`; never uninstall, which wipes the settings, API
token and USB permission. The full guide is in [`android-app/README.md`](android-app/README.md).

## Repository layout

| Path | What |
|---|---|
| [`android-app/`](android-app/) | The Android app (Kotlin and embedded Python), its docs and its test tools |
| [`android-app/docs/USAGE.md`](android-app/docs/USAGE.md) | Install, backends, safety lock, printing, pause and resume, Telegram, HTTPS, recovery, testing |
| [`android-app/docs/API.md`](android-app/docs/API.md) | REST and MCP reference |
| [`android-app/docs/DESIGN.md`](android-app/docs/DESIGN.md) | Architecture, hardware findings, known limits |
| [`android-app/docs/KLIPPER.md`](android-app/docs/KLIPPER.md) | The Klipper backend: how klippy runs in the app, differences from Marlin, what the board does when the host is lost |
| [`android-app/docs/mcp-batches/`](android-app/docs/mcp-batches/) | The MCP build plan and progress table |
| [`legacy/`](legacy/) | `ch340_serial.py` (the CH340 userspace driver the app embeds a copy of, in `android-app/app/src/main/python/`) and the early command-line scripts built on it. No longer used; kept for reference ([notes](legacy/README.md)) |

## History

- **Sep 2026:** the starting point: a userspace CH340 driver, since the phone's kernel has no driver for the chip.
- **Oct 2026:** the native Android app (Chaquopy, Python 3.13), pause and resume with park, MCP server, Telegram,
  HTTPS with Let's Encrypt, a responsive dashboard, support for the SKR Mini E3 V3.0, and MCP batch 0.
- **Dec 2026:** Klipper backend (klippy inside the app), MCP batches 0 to 2 on both firmwares.

## Security

- Control endpoints and `/mcp` need an API token. Over plain HTTP the token travels in clear text: use a trusted LAN or
  a tailnet, or turn on HTTPS.
- The Telegram bot token and chat id are entered in the app and are never stored in this repository. GoDaddy
  credentials are kept on the phone only, encrypted with an Android Keystore key.
- Heating and motion go through the safety lock, the firmware heater limits and the job guard. A board that loses its
  host cuts the heaters on its own: Marlin through the `M85` timer the app arms during a print, Klipper through the
  MCU's own heater `max_duration` (about 3 s).

## License

GPL-2.0 (see [`LICENSE`](LICENSE)); the CH340 protocol logic is a close port of Linux's `ch341.c`. A build that bundles
Klipper contains GPLv3 code.
