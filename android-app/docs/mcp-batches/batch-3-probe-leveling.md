# Batch 3: probe, paper test, offsets, mesh basics

**Goal:** everything we did by hand to level the bed. Read `README.md` first. Needs batches 0 and 1.

## Tools
| Tool | Args | Does |
|---|---|---|
| `probe_point` | `x`, `y` (probe XY), `repeat` 1 to 10 | `G30`; each reading plus mean and spread; lifts first; says which nozzle XY it used (probe XY minus `M851` X/Y) |
| `probe_five_point` | `reference` (`center` or a number) | four corners (30/190) and centre; table, spread, drift against the stored mesh, "rebuild?" verdict (threshold 0.15 mm) |
| `probe_trigger_scan` | `x`, `y`, `from_z`, `to_z`, `steps[]` (0.5, 0.2, 0.05) | deploy, step down reading `M119` until `TRIGGERED`; returns the trigger Z; stows |
| `probe_deploy` / `probe_stow` / `probe_status` | | `M401` / `M402` / `M119`; `open` = deployed and free |
| `paper_step` | `x`, `y`, `z` | lift to Z5, move, descend; never below 0.1 unless `allow_low_z`; returns position |
| `set_home_offset` | `z` or `delta`, `save?` | `M206 Z` then re-issue a safe Z; negative moves the nozzle away from the bed |
| `leveling` | `enable` | `M420 S0/S1` (the firmware turns it back ON after every `G28`) |
| `mesh_get` / `mesh_clear` / `mesh_set_point` | `i`, `j`, `z` | `M420 V` parsed, clear, `M421` |
| `mesh_verify` | none | step-count test at the centre at Z8: expected (8 + base + centre) x 400 within 10 steps; flags a mesh holding absolute heights |

## Work items
1. Parse `G30` replies (`Bed X: .. Y: .. Z: ..`, native Z) and `Probing Failed`; refuse `G30` with `M851 Z0`.
2. `probe_five_point` compares with the stored mesh (base = -`M206 Z`).
3. Return native and logical Z for every reading, so nobody mixes them.
4. `mesh_verify` is the guard used later by `preflight_check` (batch 5).

## Real-printer smoke check
Five-point on the levelled bed (spread under 0.3 mm); `probe_trigger_scan` at the centre reproduces
`M851 Z-1.71`; `probe_point repeat 5` at the centre spreads under 0.02; `mesh_verify` passes on the saved mesh and
fails on a deliberately uncorrected one.
