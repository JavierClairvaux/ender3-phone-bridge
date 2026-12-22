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

## Carried over from batch 2
5. **DONE (batch 3): hold keep-alive, see KLIPPER.md.** **Klipper hold keep-alive.** On Klipper, `hold_temperature` must re-send its targets (`M104` / `M140`, same values) every `idle_timeout / 4` (120 s at the default 600 s; read the live `idle_timeout` and use a shorter interval when it is shorter), as a silent keep-alive, so klippy's `[idle_timeout]` never fires during a soak. Why: klippy counts a heater command as toolhead activity (`heaters.set_temperature` calls `toolhead.register_lookahead_callback`, which resets the idle countdown; `M105` does not), so the old laptop soak that re-sent targets never hit the cut, while the batch 2 hold only re-sent after a drop. Seen on the real printer 2026-12-14: after 600 s without movement klippy switched both heaters off and ran `M84`, so **the steppers were off and the printer was un-homed** when the soak ended (`BED_MESH_CALIBRATE` refused with "Must home axis first"), and the hold sent one "target re-sent" message. Details:
   * Count keep-alives separately in the result (`keepalives: N`); `resends` stays for real drops, and the "target re-sent" message only for those.
   * Sent through `HeatMotionTools.applyTargets` like every hold send, and never while a firmware command blocks the link.
   * No Telegram message per keep-alive; the "Soak done" message may say "N keep-alives".
   * Test on fake-klipper with a short `SET_IDLE_TIMEOUT`: the heaters must never drop, `resends` must be 0.
   * The Marlin hold needs nothing (no idle timeout; its `M85` is armed only for a print job).

6. **DONE (batch 3): `legacy/ch340_serial.py` is the one source; Gradle task `syncCh340` copies it into the git-ignored `app/src/main/python/ch340_serial.py` before each build.** **One source for `ch340_serial.py`.** The CH340 driver exists twice: `legacy/ch340_serial.py` (the old command-line scripts import it) and `android-app/app/src/main/python/ch340_serial.py` (what the app embeds), and they are kept identical by hand. Find a better way to copy it, so there is one source and the build or a check enforces it: for example a Gradle task that copies it into the app's python source dir before the build (and the app copy ignored by git), or a CI/test check that fails when they differ, or drop the legacy copy. Check the USAGE.md and README mentions after the change.

## Real-printer smoke check
Five-point on the levelled bed (spread under 0.3 mm); `probe_trigger_scan` at the centre reproduces
`M851 Z-1.71`; `probe_point repeat 5` at the centre spreads under 0.02; `mesh_verify` passes on the saved mesh and
fails on a deliberately uncorrected one.
