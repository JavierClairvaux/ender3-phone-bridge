# Batch 1: heat, motion, steppers, fans, settings, status

**Goal:** the basic hands-on set. Read `README.md` first. Needs batch 0.

## Tools
| Tool | Args | Does |
|---|---|---|
| `set_temperature` | `hotend?`, `bed?`, `wait?` | `M104`/`M140` (or `M109`/`M190`); refuse above the configured maximum; returns temps |
| `cooldown` | `steppers?`, `lift_z?` | heaters off, fan off, optional `M84`, optional lift (the safe-shutdown sequence) |
| `move` | `x? y? z? e?`, `feedrate`, `mode`, `safe?`, `wait?` | guarded move; `safe` = lift to Z5, XY, descend; returns position |
| `park` | `z` (30), `x? y?` | lift (and park) |
| `steppers` | `enable`, `axes?` | `M17`/`M84` |
| `endstops` | none | parsed `M119` (x, y, z, z_probe as `open`/`TRIGGERED`) |
| `fan` | `index`, `speed` | `M106 P<n> S<v>`; report which fans are automatic (hotend above 50 C, controller with motors) |
| `get_settings` | none | parsed `M503`: steps, feedrates, accel, junction deviation, `M206`, `M301`, `M304`, `M851`, `M420`, mesh (`G29 W` lines), `M906`, `M710` |
| `set_setting` | `name`, `value`, `save?` | `M206 Z`, `M851 Z`, `M92 E`, PID, ... ; direction note for `M206` (negative = nozzle away from bed) |
| `phone_status` | none | the phone itself: battery (level, charging, plugged source, temperature, health), thermal status, power-save and Doze, network (Wi-Fi or mobile, signal strength, VPN up), free storage, free memory, screen state, app uptime. Also returned under `service.phone` in `get_status` |
| `save_settings` | none | `M500`; `reset_settings` (`M502`) requires `confirm` and warns that the mesh and offsets are erased |

## Work items
1. Extend `statusJson()`: `homed` (since boot), `leveling` (on/off, mesh loaded, min/max), `offsets` (`m206`,
   `m851`, `e_steps`), `fans`, `endstops`, `probe` state. A fresh session should not need seven commands.
2. Parsers for `M503`, `M119`, `M114` (the old board sometimes returns only "ok": retry once).
3. Safety clamps in `move`: soft limits from `M211`, lift first for XY near the bed, no Z below 0.1 unless
   `allow_low_z`, nozzle heating refused if the hotend fan state is unknown on boards that need it.
4. After any restart `position.known` is false: `move` refuses until `home` unless `unhomed_ok` (cold, up only).

5. **Phone status** (`PrinterService`, next to the existing `wake_lock_held`/`device_idle_mode` fields): battery from the
   sticky `ACTION_BATTERY_CHANGED` intent (`level`, `scale`, `status`, `plugged`, `temperature`, `health`);
   `PowerManager.getCurrentThermalStatus()` (API 29+) and `isPowerSaveMode`; `ConnectivityManager`
   `NetworkCapabilities` (Wi-Fi, cellular, VPN) plus `WifiManager` RSSI; `StatFs` on the G-code folder;
   `ActivityManager.MemoryInfo`. No special permissions beyond `ACCESS_NETWORK_STATE`/`ACCESS_WIFI_STATE`
   (normal permissions). Unknown values are `null`, never guessed. Batch 2 adds alerts on these.

## Real-printer smoke check
Heat the nozzle to 60 C and see FAN1 start above 50 C; `move safe` to the centre and back with `position`
returned; `get_settings` matches `M503` by eye; `fan 0 255` then `0`; `phone_status` shows the real battery level and whether the phone is charging while the printer is attached.
