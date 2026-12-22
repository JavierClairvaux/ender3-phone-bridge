"""Runs Klipper's host software (klippy) inside the app and talks Marlin-style G-code to it.

This is the Klipper backend's Python half; `KlipperConnection.kt` is the Kotlin half. klippy runs unmodified:

* G-code goes in and out over a socketpair whose klippy end is handed over as klippy's `gcode_fd`
  (klippy normally gets a pty from `-I`). klippy answers in the Marlin dialect OctoPrint relies on:
  `ok`, `ok T:.. /.. B:.. /..`, `// ...` for messages, `!! ...` for errors. A Klipper `M115` reply says
  `FIRMWARE_NAME:Klipper`, which `BoardInfo` already recognises.
* The board link is a pty pair. klippy gets the slave side as its serial device; a relay moves the raw
  bytes between the master side and a Kotlin `UsbIo` (the same userspace-USB layer the Marlin CDC backend
  uses; the phone kernel has no CDC-ACM driver). klippy's C helper is built with the NDK and found by name.
* `sim=<dict>` runs klippy against its built-in fake MCU instead (klippy's `-o`/`-d` debug output), so the
  whole app path can be tested without a board.

Patches, all applied from here (klippy's files are not edited):
1. `signal.signal` is a no-op off the main thread (klippy's util.py registers SIGINT at import; Android's
   main thread is the UI thread).
2. `chelper.check_build_c_library` returns the packaged `libklipper_chelper.so` instead of running gcc.
3. `util.create_pty` returns the socketpair fd, and `SerialReader.connect_uart` starts its session on our
   pty instead of opening a serial port.
4. `util.get_git_version` reports the bundled Klipper revision (there is no git on the phone).
5. `os.getloadavg` is provided if missing (klippy's statistics timer needs it).
6. `klippy.Printer` is subclassed only to keep a handle on the running printer so it can be stopped.

Limits worth knowing: klippy acks a command when it is queued, like Marlin; a long `G28` delays the answer to
a queued `M105` until it finishes (Klipper has no `busy:` lines). `FIRMWARE_RESTART` resets the MCU, the USB
device re-enumerates, and the link has to be reopened by the app.
"""
import logging
import os
import signal
import socket
import sys
import threading
import time
import traceback

# --- patch 1: klippy's util.py calls signal.signal(SIGINT, SIG_DFL) at import; Python allows that only on the
# main thread, which in Android is the UI thread. Off it, make the call a no-op.
_real_signal = signal.signal


def _signal_off_main_thread_is_noop(sig, handler):
    if threading.current_thread() is threading.main_thread():
        return _real_signal(sig, handler)
    return signal.SIG_DFL


signal.signal = _signal_off_main_thread_is_noop

# --- patch: os.getloadavg does not exist in Chaquopy's CPython; klippy's statistics timer calls it every few
# seconds and its failure shuts the printer down. /proc/loadavg may be unreadable for an app, so fall back to zeros.
if not hasattr(os, "getloadavg"):
    def _getloadavg():
        try:
            with open("/proc/loadavg") as f:
                a = f.read().split()
            return float(a[0]), float(a[1]), float(a[2])
        except (OSError, ValueError, IndexError):
            return 0.0, 0.0, 0.0
    os.getloadavg = _getloadavg

HELPER_LIB = "libklipper_chelper.so"
TAG = "klipper_link"


def _openpty():
    """(master_fd, slave_fd). os.openpty() fails in Chaquopy's CPython ("out of pty devices": the pty module's
    BSD fallback), so open /dev/ptmx and unlock it with the Linux ioctls, which bionic supports."""
    try:
        return os.openpty()
    except (AttributeError, OSError):
        pass
    import fcntl
    import struct
    master = os.open("/dev/ptmx", os.O_RDWR | os.O_NOCTTY)
    try:
        fcntl.ioctl(master, 0x40045431, struct.pack("i", 0))                     # TIOCSPTLCK: unlock
        n = struct.unpack("i", fcntl.ioctl(master, 0x80045430, b"\0\0\0\0"))[0]  # TIOCGPTN: slave number
        slave = os.open("/dev/pts/%d" % n, os.O_RDWR | os.O_NOCTTY)
    except BaseException:
        os.close(master)
        raise
    return master, slave


class KlipperHost:
    """One klippy instance plus the plumbing around it. Create, `start()`, then use the line API."""

    def __init__(self, klippy_dir, config_path, log_path, io=None, cdc=None, sim_dict=None, sim_out=None, version=None):
        self.klippy_dir = klippy_dir
        self.version = version            # Klipper revision bundled in the APK; the phone has no git to ask
        self.config_path = config_path
        self.log_path = log_path
        self.io = io                      # Kotlin UsbIo (bulkRead/bulkWrite/close); None in sim mode
        self.cdc = cdc                    # Kotlin CdcControl (setLineCoding/setControlLines) or None
        self.sim_dict = sim_dict
        self.sim_out = sim_out or os.devnull
        self.state = "new"                # new -> starting -> running -> stopped | failed
        self.error = None
        self.exit_code = None
        self._printer = None
        self._thread = None
        self._stop = threading.Event()
        self._gcode_app, self._gcode_klippy = socket.socketpair()
        self._rx = bytearray()
        self._rx_lock = threading.Lock()
        self._mcu_master = self._mcu_slave = None
        self.mcu_rx_bytes = 0
        self.mcu_tx_bytes = 0
        self.mcu_link_error = None
        self.log_tail = []
        self._last_endstops = None

    # ---------------------------------------------------------------- lifecycle
    def start(self):
        if self.state != "new":
            raise RuntimeError("already started")
        self.state = "starting"
        if self.sim_dict is None:
            self._open_mcu_link()
        self._thread = threading.Thread(target=self._run, name="klippy", daemon=True)
        self._thread.start()

    def stop(self, timeout_s=10.0):
        """Ask klippy to exit (it finishes the current reactor turn), then close the link."""
        self._stop.set()
        p = self._printer
        if p is not None:
            try:
                p.get_reactor().register_async_callback(lambda e: p.request_exit("exit"))
            except Exception:  # noqa
                logging.exception("%s: stop request failed", TAG)
        if self._thread is not None:
            self._thread.join(timeout_s)
        for s in (self._gcode_app, self._gcode_klippy):
            try:
                s.close()
            except OSError:
                pass
        for fd in (self._mcu_master, self._mcu_slave):
            if fd is not None:
                try:
                    os.close(fd)
                except OSError:
                    pass
        self._mcu_master = self._mcu_slave = None
        if self.io is not None:
            try:
                self.io.close()
            except Exception:  # noqa
                pass
        if self.state not in ("failed",):
            self.state = "stopped"

    def alive(self):
        return self._thread is not None and self._thread.is_alive()

    # ---------------------------------------------------------------- G-code side
    def write_line(self, line):
        self._gcode_app.sendall((line + "\n").encode("latin-1"))

    def read_line(self, timeout_s):
        """Next complete reply line from klippy, or None after `timeout_s`. Raises if klippy is gone."""
        end = time.monotonic() + timeout_s
        while True:
            nl = self._rx.find(b"\n")
            if nl >= 0:
                line = bytes(self._rx[:nl]).decode("latin-1").rstrip("\r")
                del self._rx[:nl + 1]
                return line
            left = end - time.monotonic()
            if left <= 0:
                return None
            if not self.alive() and self.state != "starting":
                raise IOError("klippy is not running (%s)" % (self.error or self.state))
            self._gcode_app.settimeout(min(left, 0.5))
            try:
                data = self._gcode_app.recv(4096)
            except socket.timeout:
                continue
            except OSError as e:
                raise IOError("klippy G-code link closed: %s" % e)
            if not data:
                raise IOError("klippy closed the G-code link (%s)" % (self.error or self.state))
            self._rx += data

    def _drain(self, quiet_s):
        """Discard output until klippy has been silent for `quiet_s`."""
        while self.read_line(quiet_s) is not None:
            pass

    def wait_ready(self, timeout_s=45.0):
        """Block until klippy reports `Ready`; raise IOError with klippy's own message if it lands in an error state
        (config error, MCU lost, shutdown) or does not get there in time. klippy answers M115 before it has reached
        the MCU, so a reply to M115 alone does not mean the printer is usable."""
        end = time.monotonic() + timeout_s
        text = ""
        while time.monotonic() < end:
            if not self.alive():
                raise IOError("klippy stopped while starting (%s)" % (self.error or self.state))
            self.write_line("STATUS")
            lines = []
            while True:
                line = self.read_line(10.0)
                if line is None:
                    break
                lines.append(line)
                if line.startswith("ok"):      # klippy acks every command, errors ("!!") included
                    break
            text = " | ".join(l.lstrip("/ ").strip() for l in lines if l.strip("/ ").strip() and l != "ok")
            if any(l.startswith("// Klipper state: Ready") for l in lines):
                self._drain(0.5)               # klippy's own unsolicited state lines must not answer the next command
                return True
            if ("Printer is halted" in text or "underlying issue" in text or "Klipper state: Shutdown" in text
                    or "Klipper state: Disconnect" in text):
                raise IOError("klippy is in an error state: %s" % text[:600])
            time.sleep(0.5)
        raise IOError("klippy did not become ready within %d s: %s" % (timeout_s, text[:400]))

    # ---------------------------------------------------------------- board link
    def _open_mcu_link(self):
        import tty
        master, slave = _openpty()
        tty.setraw(slave)
        self._mcu_master, self._mcu_slave = master, slave
        if self.cdc is not None:
            try:
                self.cdc.setLineCoding(250000)          # ignored by native USB, harmless
                self.cdc.setControlLines(True, True)    # what pyserial does on open: DTR + RTS up
            except Exception as e:  # noqa
                logging.warning("%s: CDC setup: %s", TAG, e)
        threading.Thread(target=self._relay_rx, name="mcu-rx", daemon=True).start()
        threading.Thread(target=self._relay_tx, name="mcu-tx", daemon=True).start()

    def _relay_rx(self):
        """board -> klippy"""
        master = self._mcu_master
        try:
            while not self._stop.is_set():
                data = self.io.bulkRead(4096, 50)
                if data:
                    b = bytes(data)
                    self.mcu_rx_bytes += len(b)
                    os.write(master, b)
        except Exception as e:  # noqa  (device gone, pty closed)
            if not self._stop.is_set():
                self.mcu_link_error = "USB read: %s" % e
                logging.error("%s: %s", TAG, self.mcu_link_error)
                self._close_master()

    def _relay_tx(self):
        """klippy -> board"""
        import select
        master = self._mcu_master
        try:
            while not self._stop.is_set():
                r, _, _ = select.select([master], [], [], 0.2)
                if not r:
                    continue
                data = os.read(master, 4096)
                if not data:
                    break
                n = self.io.bulkWrite(bytearray(data), 2000)
                if n < len(data):
                    raise IOError("USB write failed (%s of %d bytes)" % (n, len(data)))
                self.mcu_tx_bytes += len(data)
        except Exception as e:  # noqa
            if not self._stop.is_set():
                self.mcu_link_error = "USB write: %s" % e
                logging.error("%s: %s", TAG, self.mcu_link_error)
                self._close_master()

    def _close_master(self):
        fd, self._mcu_master = self._mcu_master, None
        if fd is not None:
            try:
                os.close(fd)     # klippy's reads on the slave then fail: "Lost communication with MCU"
            except OSError:
                pass

    # ---------------------------------------------------------------- klippy thread
    def _run(self):
        try:
            sys.path.insert(0, self.klippy_dir)
            os.environ["LD_LIBRARY_PATH"] = os.environ.get("LD_LIBRARY_PATH", "")
            import chelper
            import klippy
            import serialhdl
            import util

            chelper.check_build_c_library = lambda: HELPER_LIB                       # patch 2
            if self.version:                                                         # no git on the phone
                util.get_git_version = lambda from_file=True: {
                    "version": self.version, "file_status": [], "branch": "", "remote": "", "url": ""}
            gcode_fd = self._gcode_klippy.fileno()
            util.create_pty = lambda name: gcode_fd                                  # patch 3
            host = self

            if self.sim_dict is None:
                def connect_uart(reader, serialport, baud, rts=True):
                    deadline = reader.reactor.monotonic() + 90.0
                    while reader.reactor.monotonic() < deadline:
                        if host._mcu_slave is None:
                            reader._error("Unable to connect: the USB link is closed")
                        dev = os.fdopen(os.dup(host._mcu_slave), "rb+", 0)
                        if reader._start_session(dev):
                            return
                        reader.reactor.pause(reader.reactor.monotonic() + 1.0)
                    reader._error("Unable to connect")
                serialhdl.SerialReader.connect_uart = connect_uart

            class _Printer(klippy.Printer):                                          # patch 4
                def __init__(p, *a, **kw):
                    super().__init__(*a, **kw)
                    host._printer = p

            klippy.Printer = _Printer
            argv = ["klippy.py", self.config_path, "-I", "unused", "-l", self.log_path]
            if self.sim_dict is not None:
                argv += ["-o", self.sim_out, "-d", self.sim_dict]
            old_argv, sys.argv = sys.argv, argv
            self.state = "running"
            try:
                klippy.main()
            except SystemExit as e:
                self.exit_code = e.code
            finally:
                sys.argv = old_argv
            if self.exit_code not in (None, 0) and not self._stop.is_set():
                self.error = "klippy exited with code %s" % (self.exit_code,)
                self.state = "failed"
            elif self.state == "running":
                self.state = "stopped"
        except BaseException as e:  # noqa
            self.error = "%s: %s" % (type(e).__name__, e)
            self.log_tail = traceback.format_exc().splitlines()[-12:]
            self.state = "failed"
            logging.error("%s: %s\n%s", TAG, self.error, traceback.format_exc())
        finally:
            try:
                self._gcode_klippy.shutdown(socket.SHUT_RDWR)   # wakes read_line with EOF
            except OSError:
                pass

    # ---------------------------------------------------------------- reporting
    def info(self):
        return {"state": self.state, "error": self.error, "exit_code": self.exit_code,
                "mode": "sim" if self.sim_dict else "usb",
                "mcu_rx_bytes": self.mcu_rx_bytes, "mcu_tx_bytes": self.mcu_tx_bytes,
                "mcu_link_error": self.mcu_link_error, "log": self.log_path}


    def info_json(self):
        import json
        return json.dumps(self.info())

    # ---------------------------------------------------------------- capability profile (MCP board_info)
    def profile_json(self, timeout_s=5.0):
        """What klippy itself knows about this printer, as JSON: state and message, version, probe and offsets, bed
        mesh, heater limits, stepper limits, velocity/acceleration, safe_z_home, MCU. Collected on klippy's reactor
        thread (its objects are not thread safe); every part is optional and a failure is listed under "errors"
        instead of failing the whole report. Replaces the Marlin M115/M211/M503 probing, which Klipper does not have."""
        import json
        p = self._printer
        if p is None or not self.alive():
            return json.dumps({"state": "stopped", "state_message": self.error or "klippy is not running", "errors": ["klippy not running"]})
        box, done = {}, threading.Event()

        def collect(eventtime):
            try:
                box["r"] = _collect_profile(p, eventtime, self.version)
            except BaseException as e:  # noqa
                box["r"] = {"errors": ["%s: %s" % (type(e).__name__, e)]}
            done.set()
        try:
            p.get_reactor().register_async_callback(collect)
        except Exception as e:  # noqa
            return json.dumps({"state": "unknown", "state_message": str(e), "errors": ["reactor: %s" % e]})
        if not done.wait(timeout_s):
            return json.dumps({"state": "unknown", "state_message": "klippy did not answer within %.0f s" % timeout_s,
                               "errors": ["timeout"]})
        return json.dumps(box["r"], default=str)


    # ---------------------------------------------------------------- runtime status (MCP batch 1)
    def _on_reactor(self, fn, timeout_s, what):
        """Run `fn(eventtime)` on klippy's reactor thread (a greenlet, so it may wait on a mutex) and return its result as
        a dict, or {"error": ...}. klippy's objects are not thread safe; this is the only way the app may read them."""
        p = self._printer
        if p is None or not self.alive():
            return {"error": "klippy is not running", "state": "stopped"}
        box, done = {}, threading.Event()

        def run(eventtime):
            try:
                box["r"] = fn(p, eventtime)
            except BaseException as e:  # noqa
                box["r"] = {"error": "%s: %s: %s" % (what, type(e).__name__, e)}
            done.set()
        try:
            p.get_reactor().register_async_callback(run)
        except Exception as e:  # noqa
            return {"error": "reactor: %s" % e}
        if not done.wait(timeout_s):
            return {"error": "%s: klippy did not answer within %.0f s" % (what, timeout_s)}
        return box["r"]

    def status_json(self, timeout_s=3.0):
        """Live state from klippy's own objects (no G-code): temperatures, toolhead position and homed axes, fans, probe,
        bed mesh, stepper enables, gcode offsets and the settings that get_settings reports. Cheap; safe during a print."""
        import json
        r = self._on_reactor(_collect_status, timeout_s, "status")
        last = self._last_endstops
        if last is not None and "error" not in r:
            r["endstops"] = last
        return json.dumps(r, default=str)

    def mesh_json(self, points_json="[]", timeout_s=5.0):
        """The active bed mesh in full (matrix, bounds, saved profiles) and, for each [x, y] in `points_json`, klippy's own
        interpolated height there (ZMesh.calc_z, in the coordinates the mesh was probed at: the probe's bed XY). In-process, no G-code."""
        import json
        pts = json.loads(points_json or "[]")
        r = self._on_reactor(lambda p, ev: _collect_mesh(p, ev, pts), timeout_s, "mesh")
        return json.dumps(r, default=str)

    def endstops_json(self, timeout_s=10.0):
        """Query every endstop (what QUERY_ENDSTOPS/M119 do) and the probe, in-process. Waits for klippy's G-code mutex, so
        it queues behind a running command (a G28) instead of interleaving with it."""
        import json
        r = self._on_reactor(_query_endstops, timeout_s, "endstops")
        if "error" not in r:
            r["at"] = int(time.time() * 1000)
            self._last_endstops = r
        return json.dumps(r, default=str)


    def drivers_json(self, timeout_s=10.0):
        """MCP batch 6: every [tmcXXXX] stepper driver from klippy's own objects (run and hold current, mode, microsteps, the
        DRV_STATUS flags klippy's periodic check keeps) plus one live register read per driver as a connection test. In-process."""
        import json
        r = self._on_reactor(_collect_drivers, timeout_s, "drivers")
        if "error" not in r:
            r["at"] = int(time.time() * 1000)
        return json.dumps(r, default=str)

def _collect_profile(p, eventtime, bundled_version):
    """Runs on klippy's reactor thread. See KlipperHost.profile_json."""
    errors = []

    def part(name, fn, default=None):
        try:
            return fn()
        except Exception as e:  # noqa
            errors.append("%s: %s: %s" % (name, type(e).__name__, e))
            return default

    def num(v):
        return float(v) if isinstance(v, (int, float)) and not isinstance(v, bool) else None

    msg, category = p.get_state_message()
    out = {"state": category, "state_message": msg, "version": bundled_version}
    out["version"] = part("version", lambda: p.get_start_args().get("software_version") or bundled_version, bundled_version)
    cfg = part("config", lambda: p.lookup_object("configfile").get_status(eventtime)["settings"], {}) or {}
    out["config_file"] = part("config_file", lambda: p.get_start_args().get("config_file"))

    def pair(v):
        if isinstance(v, str):
            v = [x for x in v.replace(",", " ").split() if x]
        try:
            return [float(v[0]), float(v[1])]
        except Exception:  # noqa
            return None

    # --- probe
    def probe():
        for name in ("bltouch", "probe"):
            o = p.lookup_object(name, None)
            if o is not None:
                x, y, z = o.get_offsets()
                return {"present": True, "type": name, "x_offset": num(x), "y_offset": num(y), "z_offset": num(z),
                        "samples": num((cfg.get(name) or {}).get("samples"))}
        return {"present": False, "type": None}
    out["probe"] = part("probe", probe, {"present": False, "type": None})

    # --- bed mesh
    def mesh():
        bm = p.lookup_object("bed_mesh", None)
        if bm is None:
            return {"present": False}
        st = bm.get_status(eventtime)
        res = {"present": True, "profile_name": st.get("profile_name") or None,
               "profiles": sorted((st.get("profiles") or {}).keys()),
               "mesh_min": list(st.get("mesh_min") or []) or None, "mesh_max": list(st.get("mesh_max") or []) or None}
        mm = st.get("mesh_matrix") or [[]]
        flat = [v for row in mm for v in row]
        res["grid"] = [len(mm[0]), len(mm)] if flat else None
        res["z_min"] = min(flat) if flat else None
        res["z_max"] = max(flat) if flat else None
        c = cfg.get("bed_mesh") or {}
        res["probe_count"] = c.get("probe_count")
        res["algorithm"] = c.get("algorithm")
        return res
    out["bed_mesh"] = part("bed_mesh", mesh, {"present": False})

    # --- heaters
    heaters = {}
    for name in ("extruder", "heater_bed"):
        c = cfg.get(name)
        if c:
            heaters[name] = {"min_temp": num(c.get("min_temp")), "max_temp": num(c.get("max_temp"))}
    out["heaters"] = heaters

    # --- limits, speed
    def limits():
        th = p.lookup_object("toolhead")
        st = th.get_status(eventtime)
        lo, hi = st.get("axis_minimum"), st.get("axis_maximum")
        res = {}
        for i, a in enumerate("xyz"):
            res[a + "_min"] = num(lo[i]) if lo is not None else None
            res[a + "_max"] = num(hi[i]) if hi is not None else None
        out["max_velocity"] = num(st.get("max_velocity"))
        out["max_accel"] = num(st.get("max_accel"))
        out["square_corner_velocity"] = num(st.get("square_corner_velocity"))
        out["homed_axes"] = st.get("homed_axes")
        return res
    out["limits"] = part("limits", limits, {})
    if not out["limits"]:
        out["limits"] = {a + "_" + k: num((cfg.get("stepper_" + a) or {}).get("position_" + k)) for a in "xyz" for k in ("min", "max")}

    # --- safe_z_home, mcu
    szh = cfg.get("safe_z_home")
    out["safe_z_home"] = {"xy": pair(szh.get("home_xy_position")), "z_hop": num(szh.get("z_hop"))} if szh else None

    def mcu():
        m = p.lookup_object("mcu")
        st = m.get_status(eventtime)
        consts = st.get("mcu_constants") or {}
        return {"name": "mcu", "version": st.get("mcu_version"), "serial": (cfg.get("mcu") or {}).get("serial"),
                "baud": (cfg.get("mcu") or {}).get("baud"),
                # batch 7 (firmware_info): what the MCU image reports about its own build (klippy mcu.py get_status)
                "build_versions": st.get("mcu_build_versions"), "mcu": consts.get("MCU"),
                "clock_freq": consts.get("CLOCK_FREQ")}
    out["mcu"] = part("mcu", mcu, {"name": "mcu"})
    out["printer"] = {k: cfg.get("printer", {}).get(k) for k in ("kinematics", "max_velocity", "max_accel")} if cfg.get("printer") else None
    out["errors"] = errors
    return out


def _num(v):
    return float(v) if isinstance(v, (int, float)) and not isinstance(v, bool) else None


def _cfg_get(cfg, section, key):
    """configfile settings keys are lower case; section names keep the case of the file."""
    sec = cfg.get(section)
    if sec is None:
        for k in cfg:
            if k.lower() == section.lower():
                sec = cfg[k]
                break
    if not sec:
        return None
    if key in sec:
        return sec[key]
    for k in sec:
        if k.lower() == key.lower():
            return sec[k]
    return None


def _collect_status(p, eventtime):
    """Runs on klippy's reactor thread. See KlipperHost.status_json. Every part is optional; a failure is listed under
    "errors" instead of failing the report."""
    errors = []

    def part(name, fn, default=None):
        try:
            return fn()
        except Exception as e:  # noqa
            errors.append("%s: %s: %s" % (name, type(e).__name__, e))
            return default

    msg, category = p.get_state_message()
    out = {"state": category, "state_message": msg}
    cf = part("configfile", lambda: p.lookup_object("configfile").get_status(eventtime), {}) or {}
    cfg = cf.get("settings") or {}
    out["save_config_pending"] = bool(cf.get("save_config_pending"))
    out["save_config_pending_items"] = part("pending", lambda: sorted(str(k) for k in (cf.get("save_config_pending_items") or {}).keys()), [])

    def toolhead():
        st = p.lookup_object("toolhead").get_status(eventtime)
        pos = st.get("position")
        return {"position": [_num(v) for v in list(pos)[:4]] if pos is not None else None,
                "homed_axes": st.get("homed_axes") or "",
                "max_velocity": _num(st.get("max_velocity")), "max_accel": _num(st.get("max_accel")),
                "square_corner_velocity": _num(st.get("square_corner_velocity")),
                "minimum_cruise_ratio": _num(st.get("minimum_cruise_ratio")),
                "axis_minimum": [_num(v) for v in list(st.get("axis_minimum") or [])[:3]] or None,
                "axis_maximum": [_num(v) for v in list(st.get("axis_maximum") or [])[:3]] or None}
    out["toolhead"] = part("toolhead", toolhead, {})

    def idle_timeout():
        # [idle_timeout] (always loaded): after `timeout` s without movement it runs its gcode (default TURN_OFF_HEATERS + M84).
        # idle_s is what klippy itself measures: how far the MCU clock is past the end of the queued moves.
        st = p.lookup_object("idle_timeout").get_status(eventtime)
        print_time, est_print_time, lookahead_empty = p.lookup_object("toolhead").check_busy(eventtime)
        idle_s = max(0.0, est_print_time - print_time) if lookahead_empty else 0.0
        return {"state": st.get("state"), "timeout_s": _num(st.get("idle_timeout")), "printing_time": _num(st.get("printing_time")),
                "idle_s": _num(idle_s), "toolhead_busy": not lookahead_empty}
    out["idle_timeout"] = part("idle_timeout", idle_timeout, None)

    def heater_max_duration():
        import sys
        mod = sys.modules.get("extras.heaters") or sys.modules.get("heaters")
        return _num(getattr(mod, "MAX_HEAT_TIME", None)) if mod is not None else None
    out["heater_max_duration_s"] = part("heater_max_duration", heater_max_duration, None)

    def gcode_move():
        st = p.lookup_object("gcode_move").get_status(eventtime)
        return {"homing_origin": [_num(v) for v in list(st.get("homing_origin"))[:4]],
                "absolute_coordinates": bool(st.get("absolute_coordinates")),
                "absolute_extrude": bool(st.get("absolute_extrude")),
                "speed_factor": _num(st.get("speed_factor")), "extrude_factor": _num(st.get("extrude_factor"))}
    out["gcode_move"] = part("gcode_move", gcode_move, {})

    heaters = {}
    for name in ("extruder", "heater_bed"):
        o = p.lookup_object(name, None)
        if o is None:
            continue
        st = part(name, lambda o=o: o.get_status(eventtime), {}) or {}
        heaters[name] = {"temperature": _num(st.get("temperature")), "target": _num(st.get("target")),
                         "power": _num(st.get("power")), "can_extrude": st.get("can_extrude"),
                         "min_temp": _num(_cfg_get(cfg, name, "min_temp")), "max_temp": _num(_cfg_get(cfg, name, "max_temp")),
                         "pressure_advance": _num(st.get("pressure_advance")),
                         "pressure_advance_smooth_time": _num(st.get("smooth_time"))}
    out["heaters"] = heaters

    def fans():
        res = []
        for name, obj in p.lookup_objects():
            kind = name.split()[0]
            if kind not in ("fan", "heater_fan", "controller_fan", "fan_generic", "temperature_fan"):
                continue
            st = obj.get_status(eventtime) if hasattr(obj, "get_status") else {}
            speed = _num(st.get("speed"))
            f = {"name": name.split(None, 1)[1] if " " in name else name, "section": name, "kind": kind,
                 "speed": speed, "speed_255": int(round(speed * 255)) if speed is not None else None, "rpm": _num(st.get("rpm")),
                 "automatic": kind in ("heater_fan", "controller_fan", "temperature_fan"),
                 "gcode": {"fan": "M106 S<0-255> / M107", "fan_generic": "SET_FAN_SPEED FAN=<name> SPEED=<0-1>"}.get(kind)}
            if kind == "heater_fan":
                f["rule"] = "on while %s is above %s C" % (_cfg_get(cfg, name, "heater") or "extruder", _cfg_get(cfg, name, "heater_temp") or 50.0)
                f["heater"] = _cfg_get(cfg, name, "heater") or "extruder"
                f["heater_temp"] = _num(_cfg_get(cfg, name, "heater_temp")) if _cfg_get(cfg, name, "heater_temp") is not None else 50.0
            elif kind == "controller_fan":
                f["rule"] = "on while the motors or heaters are active, off %s s after they stop" % (_cfg_get(cfg, name, "idle_timeout") or 30)
                f["idle_timeout_s"] = _num(_cfg_get(cfg, name, "idle_timeout"))
            elif kind == "temperature_fan":
                f["rule"] = "regulated to a target temperature"
            res.append(f)
        return res
    out["fans"] = part("fans", fans, [])

    def probe():
        for name in ("bltouch", "probe"):
            o = p.lookup_object(name, None)
            if o is not None:
                x, y, z = o.get_offsets()
                return {"present": True, "type": name, "x_offset": _num(x), "y_offset": _num(y), "z_offset": _num(z)}
        return {"present": False, "type": None}
    out["probe"] = part("probe", probe, {"present": False, "type": None})

    def mesh():
        bm = p.lookup_object("bed_mesh", None)
        if bm is None:
            return {"present": False}
        st = bm.get_status(eventtime)
        mm = st.get("mesh_matrix") or [[]]
        flat = [v for row in mm for v in row]
        return {"present": True, "profile_name": st.get("profile_name") or None, "profiles": sorted((st.get("profiles") or {}).keys()),
                "mesh_min": list(st.get("mesh_min") or []) or None, "mesh_max": list(st.get("mesh_max") or []) or None,
                "grid": [len(mm[0]), len(mm)] if flat else None,
                "z_min": min(flat) if flat else None, "z_max": max(flat) if flat else None}
    out["bed_mesh"] = part("bed_mesh", mesh, {"present": False})

    def manual_probe():
        mp = p.lookup_object("manual_probe", None)
        st = mp.get_status(eventtime) if mp is not None and hasattr(mp, "get_status") else None
        if not st:
            return {"is_active": False}
        return {"is_active": bool(st.get("is_active")), "z_position": _num(st.get("z_position")),
                "z_position_lower": _num(st.get("z_position_lower")), "z_position_upper": _num(st.get("z_position_upper"))}
    out["manual_probe"] = part("manual_probe", manual_probe, {"is_active": False})

    out["steppers_enabled"] = part("stepper_enable", lambda: dict(p.lookup_object("stepper_enable").get_status(eventtime)["steppers"]), {})

    # ---- settings (what get_settings reports): steppers, velocity, PID, pressure advance, motor currents
    def steppers():
        res = {}
        th = p.lookup_object("toolhead")
        for st in th.get_kinematics().get_steppers():
            name = st.get_name()
            rd, spr = st.get_rotation_distance()
            res[name] = {"rotation_distance": _num(rd), "microsteps": _num(_cfg_get(cfg, name, "microsteps")),
                         "steps_per_mm": _num(spr / rd) if rd else None}
        ex = p.lookup_object("extruder", None)
        es = getattr(ex, "extruder_stepper", None)
        if es is not None:
            rd, spr = es.stepper.get_rotation_distance()
            res["extruder"] = {"rotation_distance": _num(rd), "microsteps": _num(_cfg_get(cfg, "extruder", "microsteps")),
                               "steps_per_mm": _num(spr / rd) if rd else None}
        return res
    pid = {}
    for name in ("extruder", "heater_bed"):
        if cfg.get(name):
            pid[name] = {"control": _cfg_get(cfg, name, "control"), "kp": _num(_cfg_get(cfg, name, "pid_kp")),
                         "ki": _num(_cfg_get(cfg, name, "pid_ki")), "kd": _num(_cfg_get(cfg, name, "pid_kd"))}
    currents = {}
    for sec in cfg:
        if sec.lower().startswith("tmc") and _cfg_get(cfg, sec, "run_current") is not None:
            currents[sec] = _num(_cfg_get(cfg, sec, "run_current"))
    out["settings"] = {"steppers": part("steppers", steppers, {}), "pid": pid, "run_current": currents,
                       "max_z_velocity": _num(_cfg_get(cfg, "printer", "max_z_velocity")),
                       "max_z_accel": _num(_cfg_get(cfg, "printer", "max_z_accel")),
                       "config_file": part("config_file", lambda: p.get_start_args().get("config_file"))}
    out["errors"] = errors
    return out


def _collect_mesh(p, eventtime, points):
    """Runs on klippy's reactor thread. See KlipperHost.mesh_json."""
    bm = p.lookup_object("bed_mesh", None)
    if bm is None:
        return {"present": False}
    st = bm.get_status(eventtime)
    name = st.get("profile_name") or None
    saved = sorted((st.get("profiles") or {}).keys())
    mm = [list(r) for r in (st.get("mesh_matrix") or [])]
    pm = [list(r) for r in (st.get("probed_matrix") or [])]
    flat = [v for row in mm for v in row]
    res = {"present": True, "profile_name": name, "profiles": saved, "saved": bool(name and name in saved),
           "mesh_min": list(st.get("mesh_min") or []) or None, "mesh_max": list(st.get("mesh_max") or []) or None,
           "mesh_matrix": mm if flat else [], "probed_matrix": pm if any(pm) else [],
           "grid": [len(mm[0]), len(mm)] if flat else None,
           "z_min": min(flat) if flat else None, "z_max": max(flat) if flat else None, "at": []}
    zmesh = getattr(bm, "z_mesh", None)
    if zmesh is not None and flat:
        for x, y in points:
            try:
                res["at"].append({"x": x, "y": y, "z": _num(zmesh.calc_z(float(x), float(y)))})
            except Exception as e:  # noqa
                res["at"].append({"x": x, "y": y, "z": None, "error": str(e)})
    return res


def _query_endstops(p, eventtime):
    """Runs on klippy's reactor thread: the same query QUERY_ENDSTOPS does, plus the probe's own state."""
    qe = p.lookup_object("query_endstops")
    gcode = p.lookup_object("gcode")
    toolhead = p.lookup_object("toolhead")
    res = {"endstops": {}, "z_probe": None, "z_probe_source": None}
    with gcode.get_mutex():
        print_time = toolhead.get_last_move_time()
        last = [(name, mcu_endstop.query_endstop(print_time)) for mcu_endstop, name in qe.endstops]
        qe.last_state = last
        res["endstops"] = {name: ("TRIGGERED" if t else "open") for name, t in last}
        probe = p.lookup_object("probe", None)
        cb = getattr(getattr(probe, "cmd_helper", None), "query_endstop", None)
        if cb is not None:
            res["z_probe"] = "TRIGGERED" if cb(print_time) else "open"
            res["z_probe_source"] = "probe.query_endstop"
    res["raw"] = " ".join("%s:%s" % (k, v) for k, v in res["endstops"].items())
    # klippy names an endstop after its stepper ("stepper_x"); report x, y, z as well
    res["axes"] = {}
    for k, v in res["endstops"].items():
        a = k[len("stepper_"):] if k.startswith("stepper_") else k
        if a in ("x", "y", "z"):
            res["axes"][a] = v
    return res


# DRV_STATUS flags (klippy extras/tmc.py TMCErrorCheck): errors stop the printer when klippy's own 1 s check sees them, warnings do not.
_TMC_ERR_FLAGS = ("ot", "s2ga", "s2gb", "s2vsa", "s2vsb")
_TMC_WARN_FLAGS = ("otpw", "t120", "t143", "t150", "t157")


def _collect_drivers(p, eventtime):
    """Runs on klippy's reactor thread. See KlipperHost.drivers_json. Uses only what klippy e6c3e65 has: the tmc object's
    get_status(), its FieldHelper (fields cached from the config: en_pwm_mode / en_spreadcycle, mres) and mcu_tmc.get_register()
    (what DUMP_TMC uses), so a UART that does not answer gives klippy's own "Unable to read tmc uart" message."""
    msg, category = p.get_state_message()
    out = {"state": category, "state_message": msg, "drivers": [], "errors": []}
    cf = {}
    try:
        cf = p.lookup_object("configfile").get_status(eventtime).get("settings") or {}
    except Exception as e:  # noqa
        out["errors"].append("configfile: %s" % e)
    for name, obj in sorted(p.lookup_objects(), key=lambda o: o[0]):
        parts = name.split()
        if len(parts) < 2 or not parts[0].startswith("tmc"):
            continue
        d = {"name": name, "chip": parts[0], "stepper": " ".join(parts[1:])}
        try:
            st = obj.get_status(eventtime)
            d["run_current"] = _num(st.get("run_current"))
            d["hold_current"] = _num(st.get("hold_current"))
            d["temperature"] = _num(st.get("temperature"))
            drv = st.get("drv_status")
            # klippy checks DRV_STATUS every second only while the stepper is enabled; disabled -> drv_status None
            d["checks_running"] = drv is not None
            d["drv_status"] = drv
        except Exception as e:  # noqa
            d["status_error"] = "%s: %s" % (type(e).__name__, e)
        fields = getattr(obj, "fields", None)
        if fields is not None:
            try:
                if fields.lookup_register("en_pwm_mode") is not None:
                    d["mode"] = "stealthchop" if fields.get_field("en_pwm_mode") else "spreadcycle"
                elif fields.lookup_register("en_spreadcycle") is not None:
                    d["mode"] = "spreadcycle" if fields.get_field("en_spreadcycle") else "stealthchop"
                if fields.lookup_register("mres") is not None:
                    d["microsteps"] = 256 >> fields.get_field("mres")
            except Exception as e:  # noqa
                d["fields_error"] = "%s: %s" % (type(e).__name__, e)
        d["stealthchop_threshold"] = _num(_cfg_get(cf, name, "stealthchop_threshold"))
        d["sense_resistor"] = _num(_cfg_get(cf, name, "sense_resistor"))
        mcu_tmc = getattr(obj, "mcu_tmc", None)
        d["interface"] = "uart" if mcu_tmc is not None and type(mcu_tmc).__name__.startswith("MCU_TMC_uart") else (
            "spi" if mcu_tmc is not None and "SPI" in type(mcu_tmc).__name__ else None)
        regs = getattr(mcu_tmc, "name_to_reg", {}) or {}
        reg = "DRV_STATUS" if "DRV_STATUS" in regs else None
        if category != "ready":
            d["connection"] = "unknown"
            d["connection_note"] = "klippy is not ready (%s): no live read" % category
        elif mcu_tmc is None or reg is None:
            d["connection"] = "unknown"
            d["connection_note"] = "this driver type has no DRV_STATUS read here"
        else:
            try:
                val = mcu_tmc.get_register(reg)
                d["register"] = {"name": reg, "value": "0x%08x" % val}
                if d["interface"] == "spi" and val in (0, 0xffffffff):
                    d["connection"] = "suspect"
                    d["connection_note"] = "DRV_STATUS read as all %s: the SPI line may be open" % ("LOW" if val == 0 else "HIGH")
                else:
                    d["connection"] = "ok"
                if fields is not None:
                    live = fields.get_reg_fields(reg, val)
                    d["live_flags"] = {k: v for k, v in live.items() if v}
            except Exception as e:  # noqa
                d["connection"] = "error"
                d["connection_note"] = str(e)
        flags = d.get("live_flags") or d.get("drv_status") or {}
        d["errors"] = [f for f in _TMC_ERR_FLAGS if flags.get(f)]
        d["warnings"] = [f for f in _TMC_WARN_FLAGS if flags.get(f)]
        out["drivers"].append(d)
    return out


def create(klippy_dir, config_path, log_path, io=None, cdc=None, sim_dict=None, sim_out=None, version=None):
    h = KlipperHost(klippy_dir, config_path, log_path, io, cdc, sim_dict, sim_out, version)
    h.start()
    return h
