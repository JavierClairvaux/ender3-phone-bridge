# Batch 9: extras (optional)

Read `README.md` first. Needs batch 5.

- `live_z_adjust` (`delta`): `M290` babystep during the first layer; return the total applied.
- `print_overrides` (`speed?`, `flow?`, `fan?`, temperatures): `M220`/`M221`/`M106`/`M104` during a job.
- **Local slicer MCP** (a separate server on the laptop, not the app): slice an STL with OrcaSlicer CLI using the
  validated profile in `~/Projects/3dprinting/print-profiles/under-desk-mount/next/`, per-part overrides, hardcoded
  bed temperature in the start G-code (see the project `CLAUDE.md` "Slicing via OrcaSlicer CLI"), return time,
  filament, and warnings (floating regions); then `upload_file` and `preflight_check` from the phone MCP.
- Possible later: a guided leveling wizard in the app UI using `probe_five_point` and `level_step`.
