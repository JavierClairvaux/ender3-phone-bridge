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

## Real-printer smoke check
`mesh_rebuild` on the levelled bed gives deviations between -0.1 and +0.4 and a step count within 10 of
expected; `pid_autotune hotend 200 8` returns values near `P21 I1.4 D80` without a 409.
