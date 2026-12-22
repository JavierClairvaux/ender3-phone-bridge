# Using Printer Bridge

For endpoint details see [API.md](API.md). This page covers the everyday workflows.

## Install and update

Build and install with the [Quick start](../README.md#quick-start). Notes:

- The printer occupies the phone's only USB port, so use wireless debugging (Settings > Developer options). The port changes every time it's re-enabled; read it from that screen or with `su -c getprop service.adb.tls.port`. Android also switches it off when Wi-Fi changes.
- `-Pbackend=` only sets the default backend on first launch. `-PappId=<id>` overrides the package id; reusing an id that already has the USB "use by default" grant avoids one permission tap.
- **Update the app that is already installed.** The default package id is `com.javcabr.printerbridge`. If the phone runs the app under another id (the author's phone still uses `com.example.chaquopyspike`), a plain build and install adds a second, empty app. It can't bind the ports while the first one runs, so the old version keeps being served. Check which id is installed with `adb shell pm list packages | grep -i -E "printerbridge|chaquopy"`, then build and install with that id: `./deploy_phone.sh build <id>`, `APP_ID=<id> ./deploy_phone.sh install` and `APP_ID=<id> ./deploy_phone.sh start`. If you did create a stray copy, remove it with `adb uninstall <stray-id>`, never the one that holds your settings.
- The first time the app sees the printer, Android shows a USB permission dialog. Tap OK and tick "use by default". If the LAN API can't open its socket, check the per-app Network access toggle (LineageOS: Settings > Apps > Printer Bridge).
- Exempt the app from battery optimization for long prints. `deploy_phone.sh` has more commands (`stop`, `forward`, `logcat`); see its header.

Start the foreground service from adb with `am start-foreground-service -n <pkg>/com.javcabr.printerbridge.service.PrinterService`. Extras: `--es backend fake|real|sim-usb`, `--ez auto_connect false`, `--ez idle_temp_poll false`, `--el real_settle_ms 4000`, `--ez connect true`, `--ez disconnect true`, `--ez stop true`. The service accepts these only from callers holding `android.permission.DUMP` (adb shell and the system).

## Backends

| Backend | What it is |
|---|---|
| `real` | The printer, over USB. The board is detected from its USB ids: a CH340 (stock Ender 3 board) goes through the unmodified Python driver, a CDC-ACM board (SKR Mini E3 V3.0, `0483:5740`) goes through the native CDC connection. See "Board detection" below |
| `fake` | A built-in simulated Marlin: temperature ramps, position, resends, thermal-runaway and disconnect errors. Safe for testing everything |
| `sim-usb` | The full real Chaquopy and driver path over a simulated CH340 (a Marlin 1.1.6 board) |
| `sim-cdc` | The native CDC path over a simulated SKR Mini E3 V3.0 (Marlin 2, a port that stays silent until DTR is raised) |
| `sim-klipper` | klippy (Klipper's host software) against its own fake MCU: the whole Klipper path with no board. Needs a build with `-PklipperDir` and `-PklipperSimDict` (docs/KLIPPER.md) |

Switch with the Backend button in the app or `POST /api/connection {"backend": "fake"}`.

### Board detection

Detection has two layers, and both show up in `GET /api/connection` (and `usb_detected` in the service info of `/api/status`).

1. **USB ids** (`usb/UsbCatalog.kt`, mirrored in `res/xml/device_filter.xml`): `1a86:7523` is the CH340 of the stock board, `0483:5740` is the SKR Mini E3 V3.0's native USB. Any other device that has a CDC communications interface plus a data interface is used as a generic CDC-ACM serial device. A known id wins over the generic fallback.
2. **The board's own answer to `M115`** (`printer/BoardInfo.kt`), sent once on connect: firmware name and version, machine type, UUID and every `Cap:` line. `connection.board` reports `family` (`marlin-1.1`, `marlin-2.x`, `marlin`, `unknown`) and the capabilities that matter (`emergency_parser`, `eeprom`, `autolevel`, `z_probe`, `thermal_protection`, `sd_card`). This identifies the firmware regardless of how it is attached.

The SKR profile raises DTR and RTS after opening the port (a native-USB Marlin only talks to a host that has opened it), which does not reset that board. The generic CDC profile never raises them, because an Arduino-style USB-serial bridge reboots its board on a DTR edge. `/api/reset_board` is not available on a native-USB board. Plugging in a listed board starts the app's auto-connect, as for the CH340.

## Safety lock

The real backend starts with a safety lock that allows only `M115`, `M105`, `M503`, `M114` and `M119`. That keeps stray API or MCP calls from heating or moving the printer. Turn it off in Settings or with `POST /api/config {"real_safety_lock": false}` for heating, homing, leveling moves and printing, and turn it back on afterwards. Park-on-pause needs it off too.

## Printing

1. Slice for the printer. Put the bed temperature directly into `machine_start_gcode` (`M140 S60` / `M190 S60`); OrcaSlicer's CLI resolves the bed-temperature placeholder wrongly for this profile.
2. Upload: `curl -T part.gcode -H "$H" $B/api/files/part.gcode`.
3. Start: `POST /api/print {"file": "part.gcode"}` (or the dashboard, or the MCP `start_print`). The sliced start G-code homes the printer, so no separate home is needed.

While a job is active (queued, printing, pausing, paused or resuming) the printer belongs to the job: Home, starting another print, motion or heater G-code and board reset are refused by the server (409, or `isError` over MCP), and the dashboard greys out its Home and Start buttons (hover for the reason). This matters most when **paused**: the head is parked and will travel back to the saved position on resume, so a manual home or move in between would ruin the print. Read-only commands (`M105`, `M114`, `M115`, `M119`, `M503`) still work. The buttons come back once the job is done, cancelled or failed.

## MCP tools

The same tools work on Marlin and on Klipper (details and arguments: [API.md](API.md#mcp)). Reports: `get_status` (connection, temperatures, position, job, `machine` block with homed, leveling, offsets, fans, endstops and probe, and `service.phone`), `check_temps`, `board_info`, `server_info`, `get_settings`, `endstops`, `phone_status`, `list_files`, `list_print_history`. Hands-on: `set_temperature`, `cooldown`, `move`, `park`, `steppers`, `fan`, `home`, `set_setting`, `save_settings`, `reset_settings`, `send_gcode`. Print control: `start_print`, `pause`, `resume`, `cancel`.

Rules the server applies for you: heating, motion and settings changes are refused during a print job, with the real-printer safety lock on, and (Klipper) while klippy is not ready; `move` and `park` refuse until the printer is homed (after any restart, `position.known` is false), lift to Z5 before XY moves, never go below Z0.1 without `allow_low_z` and clamp to the soft limits; `set_temperature` refuses a target above the maximum (Klipper: printer.cfg `max_temp` minus 10 C). A tool the connected firmware cannot do answers `supported: false` with a `reason` and, on Klipper, the Klipper way as `alternative`. On Klipper `save_settings` restarts klippy (needs `confirm: true`, the app reconnects, the printer is unhomed afterwards) and probe `z_offset` and PID change only through printer.cfg.
4. Watch the first layer, then monitor from the dashboard (`http://<phone-ip>:8080/`), the API, or Telegram.

The laptop isn't involved once the job starts: it runs entirely on the phone. If the phone loses the printer or the app dies, the printer halts itself after 5 minutes of silence (the `M85` cutoff) with the heaters off.

### Long commands, soaks and waits

A slow command (homing, `M109`/`M190`, `M400`, `G29`, `M303`, Klipper `BED_MESH_CALIBRATE`, `PID_CALIBRATE` ...) no longer holds the request until it times out. `send_gcode` and `POST /api/gcode` return after `wait_s` (default 60 s) with an **operation** (`job_id`); `get_operation` shows its progress and the firmware's output, `get_status` shows it as `operation`. While a firmware command runs every other printer tool is refused with a message naming it (a hold, a wait or a timer never blocks anything). `cancel_operation` cannot interrupt a command the firmware is running: it ends by itself, then the heaters are switched off.

* `hold_temperature` (hotend/bed, minutes): heats, soaks, re-sends a target that vanished by itself, and sends a Telegram message when done and when something goes wrong. The heaters stay on afterwards. It does not block the printer (move, probe, fan as usual); setting any heater target yourself ends the hold for that heater and is never overridden. Mute with `notify: false` or the setting `notify_on_soak`.
* `wait_for` a temperature (`temp_below` / `temp_above`), a job state or a number of seconds; Telegram when it is met or times out. It never blocks other tools.
* `notify` sends a message now; `schedule_notification` sends it later (the timer is lost if the app restarts).
* **Probe and leveling** (same tools on Marlin and Klipper, each reading in native Z and logical Z): `probe_point` (x, y of the *probe*, optional `repeat`), `probe_five_point` (four corners and the centre, compared with the stored mesh: says `ok` or `rebuild`), `probe_status`, `probe_deploy` / `probe_stow`, `paper_step` (a guarded move for the paper test), `set_home_offset` (shift Z0), `leveling` (mesh on or off), `mesh_get`, `mesh_clear`. Marlin only: `probe_trigger_scan`, `mesh_set_point`, `mesh_verify`. Klipper only: `probe_calibrate` (PROBE_CALIBRATE, TESTZ, ACCEPT, then `save_settings`). A tool that has no equivalent on your firmware answers `supported: false` with an `alternative`. Rebuild the mesh with `send_gcode` (`G29` or `BED_MESH_CALIBRATE`); on Klipper the new mesh and z_offset live in klippy's memory until `save_settings` (which restarts klippy and cuts the heaters).
* **Print safety and files** (same on Marlin and Klipper): `preflight_check` before `start_print` (file temperatures and bounds, homing, leveling, and the stale-mesh guard: a mesh holding absolute heights, offsets changed since the mesh was made, and a probe at the mesh centre compared with the mesh); `safe_stop` stops whatever runs (cancels the job, lifts the head, heaters, fan and motors off; safe to call twice); `job_health` while printing (rate, resends, stalls, link errors, temperature stability, last lines); `file_info` reads a file's header and start code; `upload_file` / `delete_file`; `get_temp_history`. `cancel` now stops motion at once on Marlin (`M410`) and says plainly when the printer is inside a heat wait it cannot interrupt.

* **Diagnostics** (same tools on Marlin and Klipper): `fan_test` (spins the part fan and asks which fans moved), `extrude_test` (heats if needed, extrudes, puts the old target back), `axis_test` (one axis out and back with the guarded move), `driver_status` (Marlin `M122`, Klipper's TMC objects: connection, current, mode, errors), `get_log` (the app's log without a shell, `grep` and `level` filters; secrets are replaced by `<redacted>`), `service_health` (response times, USB errors, wake lock, Wi-Fi/VPN and the known symptoms such as about 20 s per call after a Wi-Fi drop), `connection` (why the link is down and what to check; `connect`, `disconnect`, `reset_board` with `confirm`), `get_config` / `set_config` (a short allow-list: the safety lock, the heater limits, the listeners and all secrets stay with you in the app), `tls_status`.
* **Firmware and flashing** (same tools on Marlin and Klipper): `firmware_info` (which build and which known image), `backup_settings` (Marlin `M503`, Klipper printer.cfg; kept in the app with a checksum), `restore_settings` (a preview first; with `confirm: true` it saves the current settings as a `pre-restore-*` backup, then re-applies and stores them; on Klipper it writes printer.cfg and restarts klippy, which turns the heaters off), `post_flash_check` (new build there, capabilities, settings survived, endstops, fans, temperatures, and what to redo), `sd_card` (Marlin: the board's card, G-code only). `reboot_board` works only on the test backends. To flash: `backup_settings`, prepare the card on a laptop with `tools/flash_prepare.py prepare <image>` (it prints the commands; it never writes the card itself), put the card in the board, switch the 24 V off and pull the USB cable if the board is powered over USB, power on, then `post_flash_check` and, if the settings did not survive, `restore_settings` (same build) or re-measure the offsets and rebuild the mesh.
* On Klipper a `hold_temperature` soak re-sends its targets every quarter of `[idle_timeout]` (counted as `keep-alives`, no message each time), so a long soak does not lose its heaters or its homing.

If the printer link drops, the app only messages you when something was running (a print, a soak, a wait, a long command, or a heater on); an idle printer stays silent (it is in the log and the dashboard) unless it stays down for 30 minutes. A running print or soak says what the printer will do on its own: Marlin shows the seconds left on the `M85` timer; **Klipper has no countdown** (the board cuts the heaters about 3 s after it loses klippy, and klippy's `[idle_timeout]` is separate). Settings: `notify_disconnect` (`active_only`, `always`, `off`). Phone alerts while the printer is busy (low battery and not charging, thermal throttling, Wi-Fi or VPN drop, slow responses): `phone_alerts`, `phone_alert_battery_pct`. See [API.md](API.md#operations).

## Pause and resume

Pause is for deliberate use: swapping filament or inspecting a part. The head retracts, lifts and parks at the back-left (the bed comes toward you), the bed stays hot and the nozzle turns off after 5 minutes. Resume reheats, purges and returns to the exact spot, usually leaving a small blob or seam. If the printer wasn't homed on this connection, or the safety lock is on, the head doesn't move at all and the status says why. The exact sequence is in [DESIGN.md](DESIGN.md#pause-design) and the tunable `pause_*` settings are in the [config table](API.md#config).

## Leveling through the API

With the lock off and the printer homed, send each point (10 mm in from the edges, Z = 0.1 for the paper-drag test):

```bash
for c in "G90" "G1 Z5 F600" "M400" "G1 X10 Y10 F3000" "M400" "G1 Z0.1 F300" "M400" "M114"; do
  curl -s -X POST -H "$H" -H 'Content-Type: application/json' -d "{\"command\":\"$c\"}" $B/api/gcode; echo
done
```

Points: front-left (10,10), front-right (210,10), back-right (210,210), back-left (10,210), center (110,110). Always lift to Z5 before moving. If you heat the nozzle to clean it, raise it well above the bed first and let it cool below about 60 °C before lowering it onto paper. Idle shutdown applies only during a job, so turn heaters off yourself with `M104 S0` and `M140 S0`.

## Telegram notifications

Enter the bot token and chat ID in Settings, or `POST /api/config/telegram`, then `POST /api/config/telegram/test`. You get one message when a print finishes and one on an error. Cancel messages are off by default.

For a one-shot setup from the laptop, put `{"telegram_token": "...", "telegram_chat_id": "..."}` in `tools/telegram_config.local.json` (git-ignored) and `adb push` it to `/sdcard/Android/data/<pkg>/files/config.json`. The service applies it on its next start and deletes it.

## HTTPS (TLS) and Let's Encrypt

Plain HTTP on port 8080 is the default (`tls_enabled=false`): no HTTPS listener, no certificate work, no ACME network traffic. Everything below is opt-in and can be switched at runtime from Settings or `POST /api/config`, without restarting the service or disturbing a print.

**1. HTTPS with a self-signed certificate.** Set `tls_enabled: true` and `tls_domain` (the host name clients will use). The app creates a local CA plus a server certificate for that name (and `localhost`) and serves HTTPS on `https_port` (8443). Clients that should verify it download the CA once and trust it:

```bash
curl -o printer-ca.pem http://<ip>:8080/api/tls/ca.pem
curl --cacert printer-ca.pem https://<tls_domain>:8443/api/status
```

Regenerating the self-signed certificate (`POST /api/tls/self_signed`) creates a new CA, so clients must fetch it again.

**2. Let's Encrypt via GoDaddy DNS-01.** The app proves control of `tls_domain` by publishing a temporary `_acme-challenge` TXT record through the GoDaddy API, so the phone needs no inbound internet access. It needs:
- `tls_domain` (for example `printer.example.com`) inside a GoDaddy-managed domain (`tls_dns_zone`, default: the last two labels);
- `acme_email` (Let's Encrypt account contact; agreeing to the Let's Encrypt terms is implied);
- `acme_directory`: `staging` (default, untrusted test certificates) or `production`;
- the GoDaddy API credentials `KEY:SECRET` (write-only; stored encrypted).

Supply the credentials without printing them, from a file such as an `.env` holding `GODADDY_API_TOKEN=KEY:SECRET`:

```bash
python3 tools/godaddy_secret.py push --env-file /path/to/.env --base http://<ip>:8080 --token TOKEN
# prints only: push: HTTP 200, godaddy_credentials_set=True
```

They can also be typed into Settings (the field is write-only). `POST /api/config {"godaddy_credentials": ""}` deletes them.

Then `POST /api/tls/issue` and poll `GET /api/tls` until `issuance.state` is `succeeded` or `failed`. A run takes about a minute: account, order, TXT record, DNS propagation check (DNS-over-HTTPS), validation, certificate install, TXT cleanup. The new certificate is served at once (the HTTPS listener reloads). Existing TXT records at `_acme-challenge.<host>` are preserved, and the name is restored afterwards, also when issuance fails; `issuance.result.cleanup` reports it. `tools/godaddy_secret.py txt` checks the name read-only.

**Staging first, then production.** Staging certificates are signed by "(STAGING)" intermediates that browsers don't trust; verify them with the [staging root](https://letsencrypt.org/certs/staging/letsencrypt-stg-root-x1.pem) (`curl --cacert letsencrypt-stg-root-x1.pem ...`). When staging looks right, set `acme_directory: production` and issue again (or wait for the scheduler, which treats a directory change as due). Production has strict rate limits; don't loop on failures.

**Renewal.** A scheduler checks 60 s after the service starts and then daily. It renews when the certificate is missing, self-signed, from the other directory, for a different `tls_domain`, or has fewer than 30 days left. It waits while a print job is active and backs off (1 h up to 24 h) after failures. Success and failure are sent to Telegram (no secrets in the messages). Nothing runs while TLS is off or ACME isn't fully configured.

**Listener modes.** `http_enabled: false` makes the app HTTPS-only; `http_bind: "127.0.0.1"` keeps plain HTTP for on-phone use only. Turning off both HTTP and HTTPS is refused (400) and changes nothing.

**Recovery.** If HTTPS is broken (for example a bad keystore), `POST /api/tls/self_signed {"confirm": true}` over HTTP installs a fresh self-signed certificate; `tls_enabled: false` turns HTTPS off. If HTTP is off and HTTPS is unreachable, use adb: `adb forward tcp:8443 tcp:8443` reaches the HTTPS listener on the phone's loopback; the app's data (`files/tls/`) can be cleared by uninstalling only as a last resort (that also wipes the settings and USB permission).

## Restricting who can connect

By default any address that can reach the phone can talk to the API (control still needs the token). To accept only tailnet clients, set `restrict_to_tailnet: true`: connections from outside 100.64.0.0/10 (the Tailscale/headscale range) get 403 on both listeners, for every route including the dashboard and `/mcp`, before authentication. `allowed_cidrs` (a list such as `["192.168.1.0/24"]`) adds more ranges, or on its own restricts to just those. Loopback is always allowed. The active rule shows in `/api/status` under `service.access`.

With the restriction on, the phone's Wi-Fi LAN address stops answering for LAN clients, while its tailnet address (100.64.x.x) keeps working.

A change that would block the address making it is refused (409) and changes nothing. If a restriction still locks you out, clear it over adb:

```bash
adb shell am start-foreground-service -n <pkg>/com.javcabr.printerbridge.service.PrinterService --ez restrict_to_tailnet false
adb shell am start-foreground-service -n <pkg>/com.javcabr.printerbridge.service.PrinterService --es allowed_cidrs ,
```

`adb forward tcp:8080 tcp:8080` also reaches the API on the phone's loopback, which is always allowed.

## Recovering from a halt

If the printer shows KILLED (thermal runaway, an `M85` timeout, an error), power-cycle it. The app reconnects on its own and clears the halted state. The printer's position is unknown after any reboot: home before moving.

## Testing without a printer

Use the `fake` or `sim-usb` backend and the scripts in `tools/`:

- `tools/e2e_fake.py`: drives the REST API, MCP (with the official `mcp` SDK), the dashboard and a mock Telegram server on an emulator.
- `tools/fake_telegram.py`: a local fake of the Telegram Bot API (set the base URL to it).
- `tools/doze_test.sh`: runs a long simulated print with the screen off and deep Doze forced.
- `tools/phone_smoke.sh`: a read-only (`M115`) smoke test on the real phone; set `PHONE_ADB=<phone-ip>:<adb-port>`.

The instrumented tests (`./gradlew connectedDebugAndroidTest`, needs an emulator or device) cover the driver path, resends, pause/resume, the `M85` timer, the disconnect handling, and that homing, motion, heater and reset commands are refused (with nothing sent) in every active job state. `tools/e2e_access.py` checks the source restriction (403 vs 200 on both listeners and `/mcp`, the lock-out guard and the adb escape hatch). `tools/e2e_tls.py` checks the HTTP/HTTPS listener modes, the self-signed certificate (verified with curl and the MCP SDK), hot reload during a print and the ACME guards. `tools/e2e_fake.py` also checks the REST/MCP refusals and, with headless chromium, that the dashboard's Home and Start buttons are disabled mid-print and while paused and enabled again when idle.
