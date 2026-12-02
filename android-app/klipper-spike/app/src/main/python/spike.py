"""Klippy feasibility checks inside Chaquopy (no printer, no MCU).

run(files_dir, native_dir, checks) -> JSON string. Checks: env, import, chelper, batch, stress.
Everything runs klippy exactly as `klippy.py printer.cfg -i gcode -o out.serial -d klipper.dict` would,
i.e. the real planner, kinematics and step compression, with the host-MCU dictionary and output to a file.
"""
import json, logging, os, signal, sys, threading, time, traceback

# klippy's util.py calls signal.signal(SIGINT, SIG_DFL) at import; Python only allows that on the main
# thread, which in Android is the UI thread. Off the main thread, make it a no-op (the only fix needed).
_real_signal = signal.signal


def _signal_off_main_thread_is_noop(sig, handler):
    if threading.current_thread() is threading.main_thread():
        return _real_signal(sig, handler)
    return signal.SIG_DFL


signal.signal = _signal_off_main_thread_is_noop


class _Capture(logging.Handler):
    def __init__(self):
        super().__init__(logging.INFO)
        self.lines = []

    def emit(self, rec):
        self.lines.append(rec.getMessage())


def _run_klippy(argv):
    """Run klippy.main() in-process; returns (seconds, log lines, exit code)."""
    import klippy
    cap = _Capture()
    logging.getLogger().addHandler(cap)
    old_argv, code = sys.argv, 0
    sys.argv = ["klippy.py"] + argv
    t0 = time.monotonic()
    try:
        klippy.main()
    except SystemExit as e:
        code = e.code or 0
    finally:
        sys.argv = old_argv
        logging.getLogger().removeHandler(cap)
    return time.monotonic() - t0, cap.lines, code


def _print_time(lines):
    for ln in lines:
        if ln.startswith("Exiting (print time"):
            return float(ln.split("print time")[1].split("s")[0])
    return None


def run(files_dir, native_dir, checks="all"):
    want = set(["env", "import", "chelper", "batch", "stress"] if checks == "all" else checks.split(","))
    res = {"ok": True, "checks": {}}
    base = os.path.join(files_dir, "spike")
    kdir = os.path.join(base, "klippy")
    sys.path.insert(0, kdir)
    os.environ["LD_LIBRARY_PATH"] = native_dir + ":" + os.environ.get("LD_LIBRARY_PATH", "")

    def step(name, fn):
        if name not in want:
            return
        t0 = time.monotonic()
        try:
            out = fn() or {}
            out["pass"] = out.get("pass", True)
        except BaseException as e:  # noqa
            out = {"pass": False, "error": "%s: %s" % (type(e).__name__, e), "trace": traceback.format_exc()[-1500:]}
        out["seconds"] = round(time.monotonic() - t0, 2)
        res["checks"][name] = out
        if not out["pass"]:
            res["ok"] = False

    def env():
        import platform, cffi, greenlet, jinja2, serial, markupsafe
        return {"python": sys.version.split()[0], "machine": platform.machine(), "thread": threading.current_thread().name,
                "main_thread": threading.current_thread() is threading.main_thread(), "cffi": cffi.__version__,
                "greenlet": greenlet.__version__, "jinja2": jinja2.__version__, "pyserial": serial.VERSION,
                "markupsafe": markupsafe.__version__, "cpus": os.cpu_count(),
                "klipper": open(os.path.join(base, "klipper.version")).read().strip()}

    def chelper_load():
        import chelper
        chelper.check_build_c_library = lambda: "libklipper_chelper.so"  # packaged by Gradle, not built by gcc
        ffi, lib = chelper.get_ffi()
        return {"loaded": "libklipper_chelper.so", "serialqueue_alloc": hasattr(lib, "serialqueue_alloc"),
                "stepcompress_alloc": hasattr(lib, "stepcompress_alloc")}

    def import_all():
        chelper_load()
        secs, lines, code = _run_klippy(["--import-test"])
        return {"pass": code == 0, "exit": code, "tail": lines[-3:]}

    def batch(name, gcode, min_print_time, min_bytes):
        chelper_load()
        out = os.path.join(base, name + ".serial")
        secs, lines, code = _run_klippy([os.path.join(base, "printer.cfg"), "-i", os.path.join(base, gcode),
                                         "-o", out, "-d", os.path.join(base, "klipper.dict")])
        pt, size = _print_time(lines), (os.path.getsize(out) if os.path.exists(out) else 0)
        r = {"exit": code, "klippy_seconds": round(secs, 2), "print_seconds": pt, "serial_bytes": size,
             "realtime_factor": round(pt / secs, 1) if pt and secs else None,
             "errors": [l for l in lines if "error" in l.lower() or "Traceback" in l][:5],
             "tail": lines[-6:] if code else []}
        r["pass"] = code == 0 and pt is not None and pt >= min_print_time and size >= min_bytes
        return r

    os.makedirs(base, exist_ok=True)
    step("env", env)
    step("import", import_all)
    step("chelper", chelper_load)
    step("batch", lambda: batch("basic", "test.gcode", 100.0, 25000))     # laptop: 101.6 s, 29,202 bytes
    step("stress", lambda: batch("stress", "stress.gcode", 300.0, 1000000))  # laptop: 301.7 s
    return json.dumps(res)
