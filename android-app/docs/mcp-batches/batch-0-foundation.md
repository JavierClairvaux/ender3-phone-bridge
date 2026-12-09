# Batch 0: foundation and version awareness

**Goal:** the plumbing every later tool needs. Read `README.md` first. Spec background: `../MCP-ROADMAP.md`
sections 2 and 3c.

## Tools
| Tool | Args | Returns |
|---|---|---|
| `send_gcode` | `command` or `commands[]`, `wait_for_moves?`, `stop_on_error?` | reply lines per command; goes through the same guard as `POST /api/gcode` |
| `board_info` | none | parsed `M115`: firmware, build date, machine, `capabilities` map, bed size and Z limit (`M211`), probe present, mesh type and grid size, SD, emergency parser, autoreport, `known_missing_commands[]` |
| `server_info` | none | app version, git commit, MCP `schema_version`, protocol versions, printer profile name |

## Work items
1. **Capability profile:** build at connect in `PrinterController` from `M115` plus `M211` and `M503`; keep
   `known_missing_commands` (learn from `echo:Unknown command`); expose in `statusJson()` under `connection.board`
   (partly there) and via `board_info`.
2. **`unsupported` convention:** one helper `requireCap(name)` returning the `supported:false` result; use it in
   every later tool. Never send a command the profile says is missing.
3. **`send_gcode`:** reuse the REST guard; batch with `stop_on_error`; optional `M400` after moves.
4. **`McpHandler`:** keep tools in one list; add `schema_version` to `serverInfo`; **rewrite `instructions`**
   (currently says "Marlin 1.1.6, no Z-probe"): state the current setup from the profile, point at the future resource
   `printer://operating-guide`.
5. **Quirks registry skeleton:** a small JSON asset keyed by board and firmware build (start with the two known
   boards: old CH340 Marlin 1.1.6.2; SKR + BTT BLTouch image Mar 11 2022). Batch 8 fills the text.

## Real-printer smoke check
`board_info` on the SKR shows `Z_PROBE:1`, `known_missing_commands` includes `M48` and `M123` after they are tried;
`send_gcode` with `["M105","M114"]` returns both; during a print `send_gcode "G28"` is refused.
