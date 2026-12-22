# Batch 6: diagnostics and operations

**Status: done (2026-12-22), Marlin and Klipper, tested on the emulator; the real-printer smoke check below is still to do.** See the PROGRESS row in `README.md`, `../API.md` (MCP batch 6) and `../KLIPPER.md` (batch 6).

**Goal:** the checks and recovery steps we did through logs and shell. Read `README.md` first. Needs batches 0, 1.

## Tools
| Tool | Args | Does |
|---|---|---|
| `fan_test` | none | cycle fans, ask the user which one moved (returns the prompt text) |
| `extrude_test` | `mm`, `speed`, `temp` | heat if needed, `M83`, `G1 E<mm>`; refuses below the minimum extrusion temperature |
| `axis_test` | `axis`, `mm` | relative jog and back |
| `driver_status` | none | parsed `M122`: per-driver connection test, current, mode |
| `get_log` | `since`, `level`, `grep` | app log, last USB failure, HTTP errors, heartbeat (the `ssh logcat` equivalent) |
| `service_health` | none | app response time, last USB error, uptime, wake lock, Wi-Fi/Tailscale |
| `connection` | `action` (connect, disconnect, reset_board), `confirm?` | plus a plain reason when the link is down and what the user should check |
| `get_config` / `set_config` | key, value | allow-listed keys; never expose the token, GoDaddy credentials or the Telegram token |
| `tls_status` | none | certificate days left, last renewal |

## Work items
1. A ring buffer of recent log lines readable by `get_log` (no secrets).
2. `service_health` measures its own response time and records the last 10 USB errors with timestamps.
3. `connection reset_board`: on a CH340 board it pulses DTR; on a CDC board use `M997` if built in, else say so.
4. Known symptom to detect: responses of about 20 s per call after a Wi-Fi drop or an app restart.

## Real-printer smoke check
`driver_status` shows all four drivers OK; `extrude_test 10 mm` at 200 C; `get_log grep USB` after unplugging the
cable shows the failure; `fan_test` walks the three fans.
