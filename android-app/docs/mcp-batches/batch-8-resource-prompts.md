# Batch 8: operating-guide resource, prompts, quirks, changelog

**Goal:** a fresh session starts informed. Read `README.md` first. Needs batches 0 to 7 (content comes from them).

## Deliverables
1. **Resource `printer://operating-guide`** (plain text, served by `resources/read`; add the `resources`
   capability to `initialize`): units and conventions and the rules that cost time. Source text: `../MCP-ROADMAP.md`
   section 4, and the project `CLAUDE.md` "Leveling and mesh on the SKR". Includes: logical = native + `M206`; `G30`
   prints native; clockwise from below raises a corner; `TRIGGERED` stowed or pushed, `open` deployed; higher
   reading = higher bed; lift to Z30 before heating; home cold after a restart; a stale mesh ruins prints; fan map and
   the reversed fan plug; matte PLA 205 to 215 C; when the app is unresponsive the power switch is the only sure stop.
2. **Resource `printer://capabilities`** (the batch 0 profile) and **`printer://quirks`** (the registry, now with
   text for both known boards, e.g. SKR + Mar 2022 BLTouch image: homing 20 mm/s, leveling back ON after every
   `G28`, `G30` prints native Z, `G29` outlives the request limit, FAN1 automatic above 50 C, `M48`/`M123` unknown;
   old CH340 board: DTR reset on open, no probe, `M114` sometimes only "ok").
3. **Prompts** (`prompts/list`, `prompts/get`; add the `prompts` capability): `after_power_cycle`,
   `soak_and_level`, `rebuild_mesh`, `measure_probe_offset`, `first_layer_test`, `start_print_safely`,
   `safe_shutdown`, `diagnose_fans`, `diagnose_extrusion`, `flash_firmware`. Each is a short numbered recipe that
   names the tools of the earlier batches and the stop conditions.
4. **Resource `printer://changelog`** and the additive-only compatibility rule (renamed tools keep their old
   name as a deprecated alias for one release).

## Check
A new Claude Code session with only the MCP server attached does the `after_power_cycle` and `soak_and_level`
prompts end to end on the real printer with the user at the printer.
