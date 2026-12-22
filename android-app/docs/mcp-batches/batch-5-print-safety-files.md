# Batch 5: print safety, files, monitoring

**Status: done (Marlin and Klipper, emulator-tested 2026-12-22; real-printer smoke check still to do). See the PROGRESS row in `README.md` and "MCP on Klipper (batch 5)" in `../KLIPPER.md`.**

**Goal:** start prints safely, watch them, stop them safely. Read `README.md` first. Needs batches 0, 1, 3.

## Tools
| Tool | Args | Does |
|---|---|---|
| `preflight_check` | `file` | connected, homed, leveling state, mesh sane (`mesh_verify`), `M206`/`M851` saved, temperatures in the file within limits, hotend fan, start G-code behaviour; pass/fail with reasons. **Stale-mesh guard** |
| `safe_stop` | `reason?` | `cancel` if a job runs, wait until it ends, lift the head, heaters/fan/steppers off; report what is still hot |
| `job_health` | `job_id?` | resends, pauses, stalls, USB errors, temperature stability, last lines |
| `file_info` | `file` | G-code header: estimated time, temperatures, layers, filament, whether the start code homes or calls `M420` |
| `upload_file` / `delete_file` | `name`, `content` (base64 or text) | mirror of `PUT`/`DELETE /api/files` |
| `get_temp_history` | `minutes` | what `GET /api/temps` already has |

## Work items
1. **Fix `cancel`:** it returns "printing" while the job runs on; it should stop motion at once (clear the
   planner, `M410` where the emergency parser exists) and say plainly when the printer is in a firmware wait.
2. **Job failure at line 0** (`USB write failed (-1 of 8 bytes)`, seen once): retry the first write once and
   report.
3. `preflight_check` must catch the two things that ruined prints: a mesh holding absolute heights, and offsets
   changed after the mesh was built.
4. `safe_stop` is idempotent and safe when no job runs.

## Real-printer smoke check
`preflight_check` fails on a deliberately stale mesh and passes on the good one; start the 5-patch first-layer
test, call `job_health` mid-print, then `safe_stop` and confirm heaters off and the head lifted.
