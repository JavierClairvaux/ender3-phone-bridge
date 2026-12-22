"""MCP batch 7 checks: firmware_info, backup_settings, restore_settings, post_flash_check, reboot_board, sd_card.

Shared by tools/e2e_fake.py (Marlin fake: the Ender 3 profile, then the SKR profile) and tools/e2e_klipper_fake.py (fake-klipper and sim-klipper): both
call `await run(env)` after batch 3. Same `env` as tools/e2e_batch2.py (mcp, tool, rest, check, wait, flavor, reconnect, job_file, adb, ...).
Nothing here flashes or reboots real hardware: reboot_board acts only on the simulated backends, and these suites only run against them.
`env.adb` (the emulator's serial) is used to damage a backup file and to break the fake's printer.cfg through `run-as` (debug build).
"""
import asyncio
import shlex
import subprocess
import time

PKG = "com.javcabr.printerbridge"


async def run(env):
    tool, rest, check = env.tool, env.rest, env.check
    flavor = env.flavor
    klipper = flavor != "marlin"
    sim = flavor == "sim-klipper"
    fake_k = flavor == "fake-klipper"
    marlin = not klipper

    def D(r):
        return r.get("data", {}) if isinstance(r, dict) else {}

    async def g(cmd, **kw):
        e, r = await tool("send_gcode", command=cmd, **kw)
        return r

    async def status():
        e, st = await tool("get_status")
        return st

    def det():
        return rest("GET", "/api/connection")[1].get("details", {})

    def run_as(cmd):
        """Run a shell command as the app (its private files); adb shell joins its arguments, so the command is quoted as one string."""
        if not env.adb:
            return None
        return subprocess.run(["adb", "-s", env.adb, "shell", f"run-as {PKG} sh -c {shlex.quote(cmd)}"], capture_output=True, text=True, timeout=30)

    async def idle_printer():
        st = await status()
        for o in ([st.get("operation")] if st.get("operation") else []) + (st.get("watches") or []):
            await tool("cancel_operation", job_id=o["job_id"])
        end = time.time() + 25
        while time.time() < end and (await status()).get("operation"):
            await asyncio.sleep(0.4)
        await tool("cooldown")

    names = {t.name for t in (await env.mcp.list_tools()).tools}
    b7 = {"firmware_info", "backup_settings", "restore_settings", "post_flash_check", "reboot_board", "sd_card"}
    check("b7_tools_listed_with_schemas", b7 <= names, sorted(b7 - names))
    await idle_printer()
    tag = str(int(time.time()))[-6:]

    # ================================================================== Marlin
    if marlin:
        rest("POST", "/api/sim/config", {"profile": "ender3"})
        env.reconnect()
        e, x = await tool("firmware_info")
        d = D(x)
        check("b7_marlin_firmware_info_unknown_build", x.get("ok") is True and d.get("firmware") == "marlin" and d.get("identified") == "unknown" and d.get("known_image") is None
              and d.get("capabilities", {}).get("Z_PROBE") is False and d.get("klippy") is None and d.get("mcu") is None, x)
        e, x = await tool("sd_card")
        check("b7_marlin_sd_status_no_card", x.get("ok") is True and D(x).get("present") is False and "init fail" in str(D(x).get("reply")), x)

        rest("POST", "/api/sim/config", {"profile": "skr"})
        env.reconnect()
        e, x = await tool("firmware_info")
        d = D(x)
        check("b7_marlin_firmware_info_btt_bltouch_ambiguous", x.get("ok") is True and d.get("identified") == "ambiguous" and len(d.get("candidates", [])) == 2
              and all("bltouch" in c["key"] for c in d["candidates"]) and d.get("build_date") == "Mar 11 2022 16:29:50" and "home" in d.get("how_to_tell", ""), x)
        e, x = await tool("sd_card", action="list")
        d = D(x)
        fn = [f["name"] for f in d.get("files", [])]
        check("b7_marlin_sd_list_gcode_only", x.get("ok") is True and d.get("present") is True and d.get("command") == "M20 L" and fn == ["cube.gcode", "benchy.gcode"]
              and d.get("firmware_cur_present") is True and d.get("firmware_bin_present") is False and d.get("other_files_not_listed") == 1, x)
        e, x = await tool("sd_card", action="format")
        check("b7_sd_card_bad_action_refused", x.get("ok") is False and "status or list" in x.get("error", ""), x)

        # ---------------------------------------------------------------- backup
        name = f"b7-marlin-{tag}"
        e, s0 = await tool("get_settings")
        hz0 = D(s0)["home_offset"]["z"]
        e, x = await tool("backup_settings", name=name)
        d = D(x)
        check("b7_marlin_backup_m503", x.get("ok") is True and d.get("name") == name and d.get("kind") == "m503" and len(d.get("sha256", "")) == 64
              and d["summary"].get("mesh_points") == 25 and d["summary"].get("M851", "").startswith("M851") and "Mar 11 2022" in d["build"].get("firmware_name", ""), x)
        e, x = await tool("backup_settings", name=name)
        check("b7_backup_never_overwrites", x.get("ok") is False and "already exists" in x.get("error", ""), x)
        e, x = await tool("backup_settings", name="../escape")
        check("b7_backup_bad_name_refused", x.get("ok") is False and "`name`" in x.get("error", ""), x)
        e, x = await tool("backup_settings", name=name + "-cmp")
        check("b7_marlin_second_backup", x.get("ok") is True, x)

        # ---------------------------------------------------------------- change, preview, restore
        await tool("set_setting", name="home_offset_z", value=hz0 - 0.2)
        await g("M421 I0 J0 Z0.25")
        e, x = await tool("restore_settings", name=name)
        d = D(x)
        keys = {k["key"] for k in d.get("differences_before", [])}
        check("b7_marlin_restore_without_confirm_is_a_preview", x.get("ok") is False and x.get("preview") is True and {"M206", "G29 I0 J0"} <= keys and d.get("restored") is False
              and not any(c.startswith("G29") for c in d.get("commands", [])) and any(c.startswith("M421 I0 J0 Z") for c in d.get("commands", [])) and d["commands"][-1].startswith("M420"), x)
        e, s = await tool("get_settings")
        check("b7_marlin_preview_changed_nothing", abs(D(s)["home_offset"]["z"] - (hz0 - 0.2)) < 1e-6, D(s).get("home_offset"))
        e, x = await tool("restore_settings")
        check("b7_restore_without_name_lists_backups", x.get("ok") is False and any(b["name"] == name for b in x.get("backups", [])), x)
        w0 = det().get("sim_eeprom_writes", 0)
        e, x = await tool("restore_settings", name=name, confirm=True)
        d = D(x)
        check("b7_marlin_restore_verified_and_saved", x.get("ok") is True and d.get("restored") is True and d.get("verified") is True and d.get("saved") is True
              and d.get("previous_backup", "").startswith("pre-restore-") and d.get("differences_after") == [] and det().get("sim_eeprom_writes", 0) == w0 + 1, x)
        e, s = await tool("get_settings")
        check("b7_marlin_restore_put_the_values_back", abs(D(s)["home_offset"]["z"] - hz0) < 1e-6, (D(s).get("home_offset"), hz0))
        e, x = await tool("restore_settings", name=D(x).get("previous_backup", "x"))
        check("b7_marlin_pre_restore_backup_is_restorable", x.get("preview") is True and any(k["key"] == "M206" for k in D(x).get("differences_before", [])), x)

        # ---------------------------------------------------------------- post_flash_check
        e, x = await tool("post_flash_check", expected_build="Mar 11 2022", expected_capabilities=["Z_PROBE", "AUTOLEVEL"], backup=name + "-cmp")
        d = D(x)
        by = {c["check"]: c for c in d.get("checks", [])}
        check("b7_marlin_post_flash_check_passes_same_build", x.get("ok") is True and d.get("passed") is True and d.get("build_changed") is False
              and by.get("build_is_expected", {}).get("ok") is True and by.get("capability_Z_PROBE", {}).get("ok") is True and by.get("settings_match_backup", {}).get("ok") is True
              and by.get("endstops_read", {}).get("ok") is True and by.get("temperatures_plausible", {}).get("ok") is True and d.get("to_redo") == [], x)
        e, x = await tool("post_flash_check", expected_build="Oct 11 2022", expected_capabilities={"Z_PROBE": False})
        by = {c["check"]: c for c in D(x).get("checks", [])}
        check("b7_marlin_post_flash_check_wrong_build_fails", x.get("ok") is True and D(x).get("passed") is False and by["build_is_expected"]["ok"] is False and by["capability_Z_PROBE"]["ok"] is False, x)
        # a "flash" to another build: the board now reports the stock Marlin 1.1.6 fake and its settings are not the backup's
        rest("POST", "/api/sim/config", {"profile": "ender3"})
        e, x = await tool("post_flash_check", backup=name + "-cmp")
        d = D(x)
        by = {c["check"]: c for c in d.get("checks", [])}
        check("b7_marlin_post_flash_check_new_build_lists_what_to_redo", x.get("ok") is True and d.get("build_changed") is True and d.get("passed") is False
              and by["settings_match_backup"]["ok"] is False and any("reconnect" in r for r in d["to_redo"]) and any("re-measure" in r for r in d["to_redo"]), x)
        e, x = await tool("restore_settings", name=name)
        check("b7_marlin_restore_preview_warns_on_another_build", x.get("preview") is True and any("different firmware build" in w for w in x.get("warnings", [])), x)
        rest("POST", "/api/sim/config", {"profile": "skr"})
        env.reconnect()

        # ---------------------------------------------------------------- damaged backup
        if env.adb:
            r = run_as(f"sed -i 's/M92 X80.00/M92 X81.00/' files/settings-backups/{name}.json")
            e, x = await tool("restore_settings", name=name, confirm=True)
            check("b7_marlin_damaged_backup_refused_by_checksum", x.get("ok") is False and x.get("checksum_ok") is False and "checksum" in x.get("error", ""), (x, r.returncode if r else None))
            e, x = await tool("restore_settings")
            check("b7_damaged_backup_flagged_in_the_list", any(b["name"] == name and b.get("checksum_ok") is False for b in x.get("backups", [])), x.get("backups"))

        # ---------------------------------------------------------------- reboot_board (fake only)
        e, x = await tool("reboot_board")
        check("b7_reboot_needs_confirm", x.get("ok") is False and x.get("refused") is True and "confirm" in x.get("error", ""), x)
        boots = det().get("sim_boot_count", 0)
        await tool("set_setting", name="home_offset_z", value=hz0 - 0.3)       # RAM only: the reboot brings back the EEPROM value
        e, x = await tool("reboot_board", confirm=True)
        d = D(x)
        e, s = await tool("get_settings")
        st = await status()
        check("b7_marlin_reboot_board_restarts_the_fake", x.get("ok") is True and d.get("restarted") is True and "External Reset" in d.get("evidence", "")
              and det().get("sim_boot_count", 0) == boots + 1 and st["machine"]["homed"] is False and abs(D(s)["home_offset"]["z"] - hz0) < 1e-6, (x, det().get("sim_boot_count"), D(s).get("home_offset")))
        rest("POST", "/api/sim/config", {"profile": "ender3"})
        env.reconnect()
        return

    # ================================================================== Klipper: fake-klipper and sim-klipper
    e, x = await tool("firmware_info")
    d = D(x)
    check("b7_klipper_firmware_info", x.get("ok") is True and d.get("firmware") == "klipper" and d.get("klippy", {}).get("version") and d.get("klippy", {}).get("host") == "in-app"
          and isinstance(d.get("mcu"), dict) and d.get("identified") in ("exact", "mismatch", "unknown") and "Z_PROBE" in d.get("capabilities", {}), x)
    if fake_k:
        check("b7_fake_klipper_mcu_matches_klippy", d.get("identified") == "exact" and d["mcu"].get("matches_host") is True and d["mcu"].get("mcu") == "stm32g0b1xx"
              and d.get("known_image", {}).get("key") == "klipper-mcu-same-revision", d)
    e, x = await tool("sd_card", action="list")
    check("b7_klipper_sd_card_unsupported_with_alternative", x.get("ok") is False and x.get("supported") is False and "flash_prepare" in x.get("alternative", ""), x)

    name = f"b7-klipper-{tag}"
    e, x = await tool("backup_settings", name=name)
    d = D(x)
    check("b7_klipper_backup_printer_cfg", x.get("ok") is True and d.get("kind") == "printer.cfg" and len(d.get("sha256", "")) == 64 and d["build"].get("klippy_version")
          and d["build"].get("config_file_name", "").endswith(".cfg") and "printer" in d["summary"].get("sections", []), x)
    e, x = await tool("restore_settings", name=name)
    check("b7_klipper_restore_identical_does_nothing", x.get("ok") is True and D(x).get("identical") is True and D(x).get("restarted") is False, x)
    e, x = await tool("backup_settings", name=name)
    check("b7_klipper_backup_never_overwrites", x.get("ok") is False and "already exists" in x.get("error", ""), x)
    e, x = await tool("post_flash_check", backup=name)
    by = {c["check"]: c for c in D(x).get("checks", [])}
    check("b7_klipper_post_flash_check_reads", x.get("ok") is True and by.get("klippy_ready", {}).get("ok") is True and by.get("settings_match_backup", {}).get("ok") is True
          and "mcu_matches_klippy" in by and "temperatures_plausible" in by, x)

    if sim:
        e, x = await tool("reboot_board", confirm=True)
        st = await status()
        check("b7_sim_klipper_reboot_board_firmware_restart", x.get("ok") is True and D(x).get("restarted") is True and D(x).get("command") == "FIRMWARE_RESTART"
              and D(x).get("klippy_state") == "ready" and st["machine"]["homed"] is False, x)
        await idle_printer()
        return

    # ---------------------------------------------------------------- fake-klipper: an MCU from another revision
    await g("FAKE_MCU_VERSION V=v0.11.0-old")
    e, x = await tool("firmware_info")
    check("b7_fake_klipper_mcu_mismatch", D(x).get("identified") == "mismatch" and D(x)["mcu"].get("matches_host") is False and any("rebuild" in w for w in x.get("warnings", [])), x)
    e, x = await tool("post_flash_check", expected_build="v0.12")
    by = {c["check"]: c for c in D(x).get("checks", [])}
    check("b7_fake_klipper_post_flash_mcu_mismatch_to_redo", D(x).get("passed") is False and by["mcu_matches_klippy"]["ok"] is False and by["build_is_expected"]["ok"] is False
          and any("same Klipper revision" in r for r in D(x).get("to_redo", [])), x)
    await g("FAKE_MCU_VERSION")

    # ---------------------------------------------------------------- change the saved z_offset (PROBE_CALIBRATE, SAVE_CONFIG), then restore
    z0 = det().get("sim_probe_z_offset")
    await tool("home")
    r1 = await g("PROBE_CALIBRATE")
    r2 = await g("TESTZ Z=-0.3")
    r3 = await g("ACCEPT")
    e, sv = await tool("save_settings", confirm=True)
    z1 = det().get("sim_probe_z_offset")
    check("b7_fake_klipper_save_config_changed_z_offset", sv.get("ok") is True and z1 is not None and z0 is not None and abs(z1 - z0) > 0.2, (z0, z1, sv, r1.get("ok"), r2.get("ok"), r3.get("ok")))
    e, x = await tool("restore_settings", name=name)
    d = D(x)
    check("b7_fake_klipper_restore_preview_shows_the_z_offset", x.get("ok") is False and x.get("preview") is True
          and any(c.get("section") == "bltouch" and c.get("key") == "z_offset" for c in d.get("save_config_changes", [])), x)
    await tool("home")
    e, x = await tool("restore_settings", name=name, confirm=True)
    d = D(x)
    st = await status()
    check("b7_fake_klipper_restore_restart_and_verify", x.get("ok") is True and d.get("restored") is True and d.get("verified") is True and d.get("restarted") is True
          and d.get("reconnected") is True and d.get("klippy_state") == "ready" and d.get("previous_backup", "").startswith("pre-restore-") and d.get("previous_copy", "").startswith("printer-")
          and abs((d.get("probe_z_offset") or 0) - z0) < 1e-6 and abs(det().get("sim_probe_z_offset") - z0) < 1e-6 and st["machine"]["homed"] is False, (x, det().get("sim_probe_z_offset"), z0))
    e, x = await tool("restore_settings", name=name, confirm=True)
    check("b7_fake_klipper_second_restore_identical", x.get("ok") is True and D(x).get("identical") is True and D(x).get("restarted") is False, x)

    # ---------------------------------------------------------------- a broken printer.cfg: klippy not ready, the restore is the way out
    if env.adb:
        r = run_as("echo broken > cache/fake-klipper/printer.cfg")
        e, rr = await tool("send_gcode", command="RESTART", confirm=True)
        st = await status()
        e, bi = await tool("board_info")
        state = D(bi).get("klippy", {}).get("state")
        check("b7_fake_klipper_broken_config_not_ready", state == "error", (state, rr, r.returncode if r else None))
        e, x = await tool("restore_settings", name=name, confirm=True)
        d = D(x)
        check("b7_fake_klipper_restore_fixes_a_broken_config", x.get("ok") is True and d.get("verified") is True and d.get("klippy_state") == "ready", x)
        # a damaged backup is refused
        run_as(f"sed -i s/kinematics/kinematicz/ files/settings-backups/{name}.json")
        e, x = await tool("restore_settings", name=name, confirm=True)
        check("b7_fake_klipper_damaged_backup_refused_by_checksum", x.get("ok") is False and x.get("checksum_ok") is False, x)

    # ---------------------------------------------------------------- reboot_board (fake only)
    boots = det().get("sim_mcu_boots", 0)
    e, x = await tool("reboot_board", confirm=True)
    st = await status()
    check("b7_fake_klipper_reboot_board_firmware_restart", x.get("ok") is True and D(x).get("restarted") is True and D(x).get("command") == "FIRMWARE_RESTART"
          and det().get("sim_mcu_boots", 0) == boots + 1 and st["machine"]["homed"] is False, (x, det().get("sim_mcu_boots")))
    await idle_printer()
