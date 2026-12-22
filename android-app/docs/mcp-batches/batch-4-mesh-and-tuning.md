# Batch 4: mesh rebuild, level steps, PID tune

**Goal:** the multi-step procedures as single calls. Read `README.md` first. Needs batches 2 and 3.

## Tools
| Tool | Args | Does |
|---|---|---|
| `mesh_rebuild` | `save?`, `base` (auto = -`M206 Z`), `verify?` | async (about 2 min): `M420 S0`, lift, `G29`, read the grid, subtract the base from all 25 points (`M421 Q`), check each applied, `mesh_verify`, optional `M500`; returns before/after grid and stats |
| `level_step` | `corner`, `reading`, `target`, `history[]` | **direction and remaining error only, no turn count**: which way (clockwise from below raises), how many mm are left, and "take a small step, then probe again". It also records what each reported step did (`turns` the user says they made, `before`, `after`, mm moved) so the record builds up per corner |
| `pid_autotune` | `target` (hotend/bed), `temp`, `cycles`, `apply`, `save` | async `M303`; returns Kp/Ki/Kd |

## Work items
1. `mesh_rebuild` per the 9-step procedure in the project `CLAUDE.md` ("Leveling and mesh on the SKR"); one
   `M421` failed to apply once, so read back and re-set any point that differs by more than 0.01.
2. Mesh rebuild policy support: store the date, the offsets and the firmware build with the mesh; `get_status`
   reports `mesh_age` and whether `M206`/`M851` changed since.
3. **No turn-count predictions.** Silicone spacers are not linear: on 2026-10-24 the same kind of step moved
   back-right 0.47, 0.09 and 0.18 mm in a row (slack first, then compression, and neighbours drift 0.05 to
   0.13 mm). `level_step` therefore never says "turn N eighths". It says the direction, the remaining error, and
   asks for a small step and a re-probe; it may show the **observed** mm-per-step record for that corner as
   information, labelled as history, never as a forecast. It never moves the printer.
4. `pid_autotune` leaves the heater off at the end and never runs with the hotend fan unable to start.

## Carried over from batch 3
Found while testing batch 3 on the real printer (2026-12-21). Neither is a batch 3 bug; both are about the HTTP transport.

5. **`ECONNRESET` on the first call after a pause.** Two calls (a `set_home_offset` that never took effect, and a `cooldown`) failed with `ECONNRESET` and worked when repeated. Both followed a pause of several seconds. The likely cause (not reproduced) is NanoHTTPD's default 5 s idle read timeout: `PrinterService.doReconfigure` starts both listeners with `start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)`, so the server closes an idle keep-alive connection after 5 s, sends no `Keep-Alive` header, and a client that reuses the connection just then gets a reset. The phone log shows `SocketException: Broken pipe` ("Could not send response to the client") on the HTTPS path, but those may belong to item 6.
   * Fix to try: raise the idle read timeout to about 60 s for both listeners and send `Keep-Alive: timeout=55` so the client closes first. Keep it bounded (one thread per connection).
   * Verify first: with the API token, reuse one keep-alive connection with `curl` after 3 s, 6 s and 30 s idle, before and after the change (the reset should reproduce after about 5 s idle). Add a check to `tools/e2e_*.py` if it can be done reliably.
6. **Calls that wait longer than about 60 s time out on the client.** `wait_for` calls with `wait_s` of 70 to 90 returned "The operation timed out" in the MCP client, while calls up to about 58 s were fine. The server then answers into a closed socket (more `Broken pipe` lines). The tool schemas allow `wait_s` up to 90 (`send_gcode`, `wait_for`, the probe tools, `mesh_verify`, `probe_calibrate`).
   * Lower the maximum `wait_s` to about 55 everywhere (one shared constant if there is none: `W` in `ProbeTools.kt`, the async tools and `McpInstructions.kt`), and update the tool descriptions, `API.md` and the default (60 s is already near the limit: use 50).
   * Add a check that a `wait_s` above the cap is clamped or refused with a clear message.
   * Re-test with a mesh over the limit (`BED_MESH_CALIBRATE`, about 55 s) and a `wait_for` of 120 s: both must return a running operation, not a client timeout.
7. Two small wording leftovers from batch 3: the Klipper `mesh_verify` reason says the mesh is "relative to the probe's z_offset" (klippy's mesh holds bed heights: trigger minus z_offset); and the `hold_temperature` start warning says "klippy is processing moves: [idle_timeout] does not run now" right after a home, which reads like an error.

## Real-printer smoke check
`mesh_rebuild` on the levelled bed gives deviations between -0.1 and +0.4 and a step count within 10 of
expected; `pid_autotune hotend 200 8` returns values near `P21 I1.4 D80` without a 409.
