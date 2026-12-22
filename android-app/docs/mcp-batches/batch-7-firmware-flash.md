# Batch 7: firmware flashing support

**Status: done (Marlin and Klipper, emulator-tested; see PROGRESS in `README.md`).** Built: `firmware_info`, `backup_settings`, `restore_settings`,
`post_flash_check`, `reboot_board` (simulated backends only), `sd_card` (`server/mcp/FirmwareTools.kt`, `SettingsBackups.kt`), and the laptop helper
`tools/flash_prepare.py` (`prepare`, `verify`, `self-test`; it prints the card commands and never writes a card or flashes). Not built: the
`flash_firmware` prompt (the server has no MCP prompts yet: batch 8). Klipper: see `../KLIPPER.md` "MCP on Klipper (batch 7)".

**Goal:** make a firmware flash a guided, checked procedure. Read `README.md` first. Needs batches 0, 1.
Spec: `../MCP-ROADMAP.md` section 3b.

**What cannot be automated:** the board reports `BINARY_FILE_TRANSFER:0` and `M28` is text only, so the app
cannot write `firmware.bin` to the board's SD card. The user moves the card (laptop, then board) and does a full
power cycle (24 V off, USB unplugged if the SW_USB cap is on).

## Phone MCP tools
| Tool | Args | Does |
|---|---|---|
| `firmware_info` | none | `M115` parsed plus the **known image** it matches (table: shipped Oct 11 2022 build; BTT `firmware-ender3`, `-bltouch`, `-bltouch-for-z-homing`, Mar 2022, with what each supports) |
| `backup_settings` | `name?` | snapshot of `M503` (steps, `M206`, `M851`, PID, `M92`, `M906`, `M710`, `M420`, mesh) tagged with the firmware build |
| `restore_settings` | `name`, `confirm` | re-apply and `M500`; warn when the snapshot came from a different build (re-measure offsets) |
| `post_flash_check` | `expected_build?`, `expected_capabilities?` | build changed, `Z_PROBE`/`AUTOLEVEL` as expected, EEPROM survived?, endstops, fans, temps; lists what to redo |
| `reboot_board` | `confirm` | software restart so the bootloader reads the card; says if it did not restart |
| `sd_card` | `action` (status, list) | `M21`/`M20` (lists only G-code, not `firmware.bin` or `FIRMWARE.CUR`) |

## Laptop helper (a local script or MCP server, not the app)
`flash_prepare(image, device?)`: find the removable card (`lsblk`), refuse anything not removable, check FAT32 and
32 GB or less, copy the image as `firmware.bin`, verify the checksum, leave other files alone, sync, unmount.
`flash_verify`: re-mount and report whether `firmware.bin` became `FIRMWARE.CUR`. Image library:
`~/Projects/3dprinting/firmware/skr-mini-e3-v3/`.

## Prompt `flash_firmware`
backup, `firmware_info`, confirm target image, `flash_prepare`, user: card into the board and full power cycle,
`flash_verify` or `post_flash_check`, restore or re-measure offsets and rebuild the mesh, update the knowledge base.
Traps: not FAT32 or over 32 GB; the file must be `firmware.bin` in the root; USB kept the board alive (no real
restart); a BLTouch image halts on a probe error; an older image than the one on the board is a downgrade.

## Real-printer smoke check
`backup_settings`, flash the same image again, `post_flash_check`, `restore_settings` returns the same `M503`.
