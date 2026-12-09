# Batch 2: async operations and timers

**Goal:** long things stop dying at the app's request limit. Read `README.md` first. Needs batch 0.

**The problem:** `G29` (about 2 min) and `M303` (minutes) outlive the app's roughly 140 s request limit: the call
returns HTTP 409 while the board keeps working, and other calls are refused until it ends.

## Tools
| Tool | Args | Does |
|---|---|---|
| `get_operation` | `job_id` | state (`running`, `done`, `failed`, `cancelled`), progress, partial output, result |
| `cancel_operation` | `job_id` | stop the operation (and make the printer safe: for a heat hold, heaters off) |
| `hold_temperature` | `hotend`, `bed`, `minutes`, `notify?` (default **true**) | async soak: heats, polls `M105`, re-sends targets if they drop, **sends a Telegram message when the soak is done** (and on any problem); `status`/`stop` via `get_operation`/`cancel_operation` |
| `wait_for` | `temp_below` or `temp_above` (`which`) or `job_state` or `seconds`, `timeout` | async; returns when the condition holds |
| `notify` / `schedule_notification` | `message`, `minutes?` | Telegram (already in the app) |

## Work items
1. **Operation registry** in the service: id, kind, state, started/ended, result, owner command; one active
   long operation at a time; `get_status` shows it (`operation`), and other tools refuse with a clear message
   instead of a bare 409.
2. **Never hold an HTTP request past about 100 s:** long commands run on the service, the request returns the
   `job_id`. Also fix the existing 409 behaviour for `/api/gcode` of slow commands (return the operation).
3. `hold_temperature` replaces the `hold.py` polling script used in every soak (poll every 30 s, notify at the
   end, heaters stay on until told). **Telegram notification when the soak is done** (reuse the app's existing
   Telegram sender and the `notify_*` settings; add a `notify_on_soak` setting, default on): message like
   "Soak done: 15 min at bed 60 / nozzle 140 C, nozzle 140.0, bed 60.1, 0 target re-sends. Heaters are still on."
   Also send on trouble: a target had to be re-sent, the heater could not reach its target within a timeout
   (default 10 min), the printer halted, or the app lost the printer. Include the elapsed time and the final
   temperatures, and say that the heaters are still on. The user can mute it per call with `notify: false`.
4. `wait_for` supports "tell me when the nozzle is below 50 C" and sends the same kind of Telegram message when the
   condition is met (or when it times out), if `notify` is true.

5. **Phone alerts** (uses `phone_status` from batch 1): during a job, Telegram/notification when the battery is
   below a threshold (default 20 percent) **and not charging**, when it is thermally throttled, when Wi-Fi or the
   VPN drops, or when the app's own response time degrades; configurable (`phone_alert_battery_pct`, off switch).
   Optional later: pause the job at a very low battery with the head parked, instead of letting the board's
   300 s idle timeout cut the heaters mid-print.

6. **Context-aware disconnection notices.** The user reports that the app messages on **every** disconnect, even
   when the printer is idle. Change it so the notice depends on what is happening:
   - **Something active** (a print job, a `hold_temperature` soak, a heating or `wait_for` operation, an async
     operation such as `G29` or `M303`, or either heater target above 0): send at once, with what was running, the
     last known temperatures and targets, how long ago the last data arrived, and **the board's `M85` idle-timeout
     countdown** (how long until the firmware cuts the heaters if the host does not come back). Follow up with
     "reconnected after X s" or "still disconnected after N min" (default every 5 min while active).
   - **Idle** (no job, no operation, heaters off): **stay silent.** Write it to the app log and the dashboard only.
     If it stays down longer than a threshold (default 30 min), send one single notice, then no more.
   - **Debounce:** ignore a disconnect that comes back within about 10 s when idle (USB re-enumeration, Wi-Fi blip).
   - Setting `notify_disconnect`: `active_only` (default), `always`, or `off`; thresholds configurable.
   First step: find where the current disconnect message is sent (not yet checked in the code; the API docs only
   list notifications for print done and print error, so it may come from another component such as a Telegram
   relay or a monitor on the phone, not the app itself) and put the new rule there.

## Real-printer smoke check
Disconnection notices: unplug the USB cable while idle (no Telegram message, entry in the log); unplug it during a
`hold_temperature` soak (message at once with the idle-timeout countdown, then "reconnected after X s").

`hold_temperature` 60/140 for 2 minutes with a deliberate target drop (set the target to 0 by hand) shows the
re-send and a Telegram message arrives at the end (with the final temperatures and "heaters are still on"); `wait_for` nozzle below 50 after a heat-up; a 3-minute `G29`-length `send_gcode` no longer ends in 409.
