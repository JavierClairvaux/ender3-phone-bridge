#!/usr/bin/env python3
"""A simulated Klipper board for the app's `sim-klipper-usb` backend.

Runs Klipper's own firmware built for the host (the "linux process" MCU) and relays its serial pty over TCP, so
the emulator (or a phone) can use it as a board through SimKlipperUsbIo. A fresh firmware process is started for
every TCP connection, so each app connect sees a freshly booted MCU.

  # in a Klipper checkout (needs a C compiler):
  cp test/configs/linuxprocess.config .config && make olddefconfig && make      # -> out/klipper.elf
  python3 klipper_sim_mcu_bridge.py /path/to/klipper/out/klipper.elf [--port 28555]
  # app side:  --es backend sim-klipper-usb --es sim_mcu_addr 10.0.2.2:28555   (10.0.2.2 = the laptop from the emulator)

The host MCU has no GPIO, so the klippy config used with it has no pins (assets/klipper/sim-usb-printer.cfg).
"""
import argparse
import os
import select
import socket
import subprocess
import tempfile
import threading
import time


def serve_one(conn, elf):
    tty = os.path.join(tempfile.mkdtemp(prefix="klipper_sim_"), "mcu")
    mcu = subprocess.Popen([elf, "-I", tty], stderr=subprocess.DEVNULL)
    for _ in range(100):
        if os.path.exists(tty):
            break
        time.sleep(0.05)
    fd = os.open(tty, os.O_RDWR | os.O_NOCTTY)
    print("connection: MCU pid %d on %s" % (mcu.pid, tty), flush=True)
    try:
        while True:
            r, _, _ = select.select([conn, fd], [], [], 0.5)
            if conn in r:
                d = conn.recv(4096)
                if not d:
                    break
                os.write(fd, d)
            if fd in r:
                conn.sendall(os.read(fd, 4096))
    except OSError:
        pass
    finally:
        mcu.kill(); conn.close(); os.close(fd)
        print("connection closed", flush=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("elf", help="klipper.elf built with test/configs/linuxprocess.config")
    ap.add_argument("--port", type=int, default=28555)
    ap.add_argument("--bind", default="127.0.0.1")
    a = ap.parse_args()
    srv = socket.socket(); srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((a.bind, a.port)); srv.listen(2)
    print("simulated Klipper MCU on %s:%d" % (a.bind, a.port), flush=True)
    while True:
        c, _ = srv.accept()
        threading.Thread(target=serve_one, args=(c, a.elf), daemon=True).start()


if __name__ == "__main__":
    main()
