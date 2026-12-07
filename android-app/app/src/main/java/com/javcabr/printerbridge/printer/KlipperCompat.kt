package com.javcabr.printerbridge.printer

/**
 * What differs for MCP tools when the board runs Klipper (klippy inside the app, Marlin-dialect G-code port).
 * Pure data and helpers; the Marlin code paths never read it.
 */
object KlipperCompat {
    /**
     * Marlin commands klippy does not have, each with the Klipper way to get the same thing. The text is advice only:
     * a tool returns it as `alternative` and never runs it. Seeds `known_missing_commands` of a Klipper profile
     * (more are learned from `// Unknown command:"X"` replies, as on Marlin).
     */
    val MARLIN_ONLY: Map<String, String> = linkedMapOf(
        "M500" to "SAVE_CONFIG: writes the pending changes into printer.cfg and RESTARTS klippy (heaters go off, the link has to come back); send_gcode needs confirm:true",
        "M501" to "RESTART (klippy re-reads printer.cfg); there is no EEPROM to load from",
        "M502" to "edit printer.cfg back to defaults and RESTART; there is no EEPROM to reset",
        "M503" to "read printer.cfg (not exposed over MCP yet); board_info shows the loaded values (offsets, limits, mesh, heaters)",
        "M211" to "board_info shows the soft limits (stepper position_min/max); change them in printer.cfg",
        "M420" to "BED_MESH_PROFILE LOAD=default to switch a saved mesh on, BED_MESH_CLEAR to switch it off",
        "M421" to "BED_MESH_CALIBRATE (Klipper has no per-point mesh edit); saved meshes are listed in board_info bed_mesh.profiles",
        "G29" to "BED_MESH_CALIBRATE (then BED_MESH_PROFILE SAVE=<name>; SAVE_CONFIG restarts klippy)",
        "G30" to "PROBE (reads the Z at one point), or PROBE_ACCURACY to repeat it",
        "G31" to "no equivalent: the probe is configured in printer.cfg (x_offset, y_offset, z_offset)",
        "G32" to "no equivalent: use BED_MESH_CALIBRATE or Z_TILT_ADJUST if the config has it",
        "M401" to "no equivalent needed: PROBE deploys and stows the BLTouch itself (BLTOUCH_DEBUG COMMAND=pin_down|pin_up for a manual test)",
        "M402" to "no equivalent needed: PROBE deploys and stows the BLTouch itself (BLTOUCH_DEBUG COMMAND=pin_up)",
        "M206" to "SET_GCODE_OFFSET Z=<mm> (Z_ADJUST for a relative change); the permanent value is the probe z_offset in printer.cfg (PROBE_CALIBRATE then SAVE_CONFIG)",
        "M851" to "the probe z_offset in printer.cfg (PROBE_CALIBRATE then SAVE_CONFIG); SET_GCODE_OFFSET Z=<mm> for this session only",
        "M290" to "SET_GCODE_OFFSET Z_ADJUST=<mm> MOVE=1",
        "M900" to "SET_PRESSURE_ADVANCE ADVANCE=<value>",
        "M85" to "none: Klipper has no inactivity heater cutoff over G-code; the idle_timeout in printer.cfg turns the heaters off",
        "M48" to "PROBE_ACCURACY",
        "M123" to "QUERY_ENDSTOPS",
    )

    /** Marlin `Cap:` names that have no Klipper counterpart, with the Klipper way. */
    val CAP_ALTERNATIVES: Map<String, String> = mapOf(
        "EEPROM" to "settings live in printer.cfg: SAVE_CONFIG writes them and restarts klippy",
        "AUTOLEVEL" to "BED_MESH_CALIBRATE / BED_MESH_PROFILE (needs a [bed_mesh] section)",
        "Z_PROBE" to "a [bltouch] or [probe] section in printer.cfg",
        "SDCARD" to "none over this link; the app prints from its own file folder",
        "AUTOREPORT_TEMP" to "poll M105",
    )

    /** Commands that need `confirm: true` on Klipper: they restart or stop klippy. */
    val NEEDS_CONFIRM = setOf("FIRMWARE_RESTART", "RESTART", "SAVE_CONFIG", "M112", "EMERGENCY_STOP")

    /** Still sent when klippy is not `ready` (a report, or the way out of the fault). Everything else is refused. */
    val ALLOWED_WHEN_NOT_READY = setOf("M105", "M114", "M115", "M119", "STATUS", "GET_POSITION", "HELP",
        "FIRMWARE_RESTART", "RESTART", "M112", "EMERGENCY_STOP")

    fun alternativeFor(word: String): String? = MARLIN_ONLY[word.uppercase()]
}
