package com.javcabr.printerbridge.server.mcp

import com.javcabr.printerbridge.printer.PrinterController
import com.javcabr.printerbridge.printer.RealPrinterConnection

/** The MCP `instructions` text, built from the connected board's capability profile at `initialize`. */
object McpInstructions {
    fun build(ctl: PrinterController): String {
        val sb = StringBuilder("Controls a 3D printer through an Android phone bridge (the app on the phone talks USB to the board). ")
        val p = if (ctl.profile?.isKlipper == true) ctl.refreshKlipperProfile() else ctl.profile
        if (p == null) {
            sb.append("No printer is connected right now (connection: ${ctl.connState}), so the board is unknown: call get_status, and board_info once it connects. ")
        } else if (p.isKlipper) {
            sb.append("Active firmware: KLIPPER (klippy runs inside the app; the app speaks its Marlin-dialect G-code port, there is no Moonraker). ")
            sb.append("Connected board: ${p.quirk?.name ?: "Klipper (not in the quirks registry)"}. ")
            val k = p.klipper
            sb.append("klippy state: ${p.klipperState ?: "unknown"}${k?.optString("version")?.takeIf { it.isNotEmpty() }?.let { ", version $it" } ?: ""}. ")
            if (p.klipperState != "ready") sb.append("klippy is NOT ready: motion and heating are refused, only reports and FIRMWARE_RESTART/RESTART (confirm: true) are sent. ")
            val l = p.limits
            if (l.isNotEmpty()) sb.append("Stepper limits: X ${fmt(l["x_min"] ?: 0.0)}..${fmt(l["x_max"] ?: 0.0)}, Y ${fmt(l["y_min"] ?: 0.0)}..${fmt(l["y_max"] ?: 0.0)}, Z ${fmt(l["z_min"] ?: 0.0)}..${fmt(l["z_max"] ?: 0.0)} mm. ")
            sb.append(if (p.probePresent) "A Z probe is present (${k?.optJSONObject("probe")?.optString("type") ?: "probe"}); " else "There is no probe in printer.cfg; ")
            sb.append(if (p.hasCap("AUTOLEVEL")) "bed_mesh is configured${k?.optJSONObject("bed_mesh")?.optString("profile_name")?.takeIf { it.isNotEmpty() && it != "null" }?.let { " (profile $it loaded)" } ?: " (no profile loaded)"}. " else "no bed mesh. ")
            sb.append("Marlin-only commands (M500, M503, M211, M420, M421, G29, G30, M206, M851, M290, M900 ...) do not exist here: they come back supported:false with an `alternative` (the Klipper command, text only). ")
            sb.append("Klipper errors (`!! ...`) come back as ok:false. SAVE_CONFIG, RESTART and FIRMWARE_RESTART restart klippy and need confirm: true. ")
        } else {
            sb.append("Active firmware: ${p.board.kind.replaceFirstChar { it.uppercase() }} (the app's own Marlin protocol layer talks to the board). ")
            sb.append("Connected board: ${p.quirk?.name ?: "${p.board.firmwareName ?: "unknown firmware"} (not in the quirks registry)"}. ")
            val bed = p.limits.let { l -> if (l.containsKey("x_max") && l.containsKey("y_max")) "Soft limits (M211, not necessarily the physical bed): X ${fmt(l["x_min"] ?: 0.0)}..${fmt(l["x_max"]!!)}, Y ${fmt(l["y_min"] ?: 0.0)}..${fmt(l["y_max"]!!)}, Z up to ${fmt(l["z_max"] ?: 0.0)} mm. " else "" }
            sb.append(bed)
            sb.append(if (p.probePresent) "A Z probe is present (Cap:Z_PROBE)" else "There is no Z probe (Cap:Z_PROBE is 0): bed leveling is manual")
            sb.append(when (p.levelingOn) {
                true -> if (p.hasCap("AUTOLEVEL")) "; mesh leveling is ON (${p.meshType ?: "type not reported"}) and corrects every Z move. " else "; leveling is ON. "
                false -> "; leveling is OFF. "
                null -> if (p.hasCap("AUTOLEVEL")) "; automatic leveling is available. " else ". "
            })
            if (p.settings.containsKey("m206_z")) sb.append("Home offset M206 Z${fmt(p.settings["m206_z"]!!)}. ")
        }
        val lock = ctl.connection()?.let { if (it.allowsMotion()) "OFF (motion and heaters allowed)" else "ON (only read-only commands are sent: ${RealPrinterConnection.READ_ONLY.joinToString()}, M211 without arguments${if (p?.isKlipper == true) ", STATUS and GET_POSITION without arguments" else ""})" }
        if (lock != null) sb.append("Real-printer safety lock: $lock. ")
        sb.append("While a print is queued, printing or paused, home, motion and heater commands are refused. ")
        sb.append("Start with get_status. board_info lists the capabilities; a tool that the firmware cannot support returns {\"ok\": false, \"supported\": false, \"reason\", \"needs\"} (on Klipper also \"alternative\") instead of sending the command. ")
        sb.append("send_gcode runs raw G-code. start_print needs a file from list_files. ")
        sb.append("Hands-on tools (same on both firmwares): set_temperature, cooldown, move, park, steppers, endstops, fan, get_settings, set_setting, save_settings, reset_settings, phone_status. ")
        sb.append("Probing, the paper test, offsets and the mesh (same tools on both firmwares; a tool the firmware cannot do returns supported:false with an alternative): probe_point, probe_five_point, probe_trigger_scan (Marlin), probe_deploy, probe_stow, probe_status, paper_step, probe_calibrate (Klipper), set_home_offset, leveling, mesh_get, mesh_clear, mesh_set_point (Marlin), mesh_verify (Marlin). Every reading comes as native Z and logical Z; probe x/y are the PROBE's position on the bed and the result says which nozzle XY it used. A probing tool that outlives wait_s returns a running operation whose result you read with get_operation. The mesh is built with send_gcode ${if (p?.isKlipper == true) "BED_MESH_CALIBRATE (it clears the active mesh first, keeps the new one in klippy's memory only, and SAVE_CONFIG writes it and restarts klippy)" else "G29"}. ")
        sb.append("get_status returns `machine` (homed, leveling, offsets, fans, endstops, probe) and `service.phone` in one call. move and park refuse until the printer is homed (position.known is false after any restart), lift to Z5 before XY moves, never go below Z0.1 without allow_low_z and clamp to the soft limits. ")
        if (p?.isKlipper == true) sb.append("On Klipper: settings come from klippy's config (there is no M503); probe z_offset and PID change only by editing printer.cfg or PID_CALIBRATE/PROBE_CALIBRATE + SAVE_CONFIG (restarts klippy, confirm: true); set_setting changes are for this klippy session; gcode_offset_z has the opposite sign of Marlin's M206 Z; there is no M17 (steppers enable is unsupported) and M106 has no fan index; heater targets stay 10 C under the printer.cfg max_temp. ")
        else if (p != null) sb.append("On Marlin: get_settings parses M503; set_setting writes RAM (M206, M851, M92, M301/M304, M204, M900) and save: true or save_settings stores it (M500); reset_settings (M502) needs confirm. ")
        sb.append("Long work never holds a call: a slow send_gcode (G28, M109/M190, M400, G4, G29, M303, BED_MESH_CALIBRATE, PID_CALIBRATE ...) returns after wait_s with data.running and an operation job_id; get_operation shows progress and output, and while a firmware command runs every other printer tool is refused with a message that names it (get_status shows it under `operation`). A hold_temperature does not block anything: moves, fans and probing carry on, and a set_temperature or cooldown from anyone ends the hold for that heater. " +
            "hold_temperature (heat and soak, re-sends a dropped target, Telegram when done or in trouble), wait_for (a temperature, job state or time), notify and schedule_notification are the timer tools; cancel_operation stops them (a firmware command cannot be interrupted: it ends by itself, then heaters go off). ")
        sb.append("The app messages on Telegram when the link to the printer drops only if something was running (a print, a soak, a wait, an async command or a heater on): idle outages stay in the log (setting notify_disconnect). ")
        sb.append("Print safety and files (same on both firmwares): preflight_check before start_print (stale-mesh guard, temperatures, homing, leveling, offsets; pass or fail with reasons), safe_stop to stop anything safely (cancel, lift, heaters, fan and motors off), job_health while printing, file_info, upload_file, delete_file, get_temp_history. ")
        sb.append("Diagnostics and operations (same tools on both firmwares): fan_test, extrude_test, axis_test (guarded like move and set_temperature), driver_status (Marlin M122, Klipper's TMC objects), get_log (secrets redacted), service_health, connection (status with a plain reason when the link is down, connect, disconnect, reset_board with confirm), get_config / set_config (allow-listed, never secrets), tls_status. ")
        sb.append("Firmware and flashing (same tools on both firmwares): firmware_info (build and the known image it matches), backup_settings / restore_settings (Marlin M503 + M500, Klipper printer.cfg + RESTART; checksummed, restore needs confirm and keeps the previous settings as a pre-restore backup), post_flash_check, reboot_board (simulated backends only), sd_card (Marlin); the app never writes firmware: the laptop helper tools/flash_prepare.py prepares the SD card. ")
        sb.append("An operating guide resource (printer://operating-guide) is planned but not available yet.")
        return sb.toString()
    }

    private fun fmt(v: Double) = if (v == Math.rint(v)) v.toLong().toString() else String.format(java.util.Locale.US, "%.2f", v)
}
