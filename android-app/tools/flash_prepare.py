#!/usr/bin/env python3
"""Laptop helper for a firmware flash from the board's SD card (MCP batch 7). It PREPARES and PRINTS; it never flashes.

The phone app cannot put a file on the board's SD card (the board reports BINARY_FILE_TRANSFER:0, M28 is text only), so the card goes
through a laptop. This script only reads (the image, `lsblk`, a mounted card) and writes into its own staging folder; the commands that
touch the card are printed for you to run yourself, and the flash itself is done by the board's bootloader at the next real power-on.

  flash_prepare.py prepare IMAGE [--device /dev/sdX1] [--stage DIR]
      checks the image (exists, .bin, size, looks like an ARM Cortex-M vector table), computes its sha256, copies it to DIR/firmware.bin
      (default ./flash-stage) with a firmware.bin.sha256 beside it, lists the removable cards (`lsblk`), refuses a --device that is not
      removable, not FAT32 or over 32 GB, and prints the mount / copy / verify / sync / unmount commands.
  flash_prepare.py verify --mount DIR [--sha256 HEX]
      after the board was powered on with the card in: looks (read-only) whether firmware.bin became FIRMWARE.CUR.
  flash_prepare.py self-test
      runs the checks against a made-up lsblk listing, image and card folder (no device is touched).

Works for a Marlin firmware.bin and for a Klipper klipper.bin (copied as firmware.bin). The image library is wherever you keep your
images: pass the path. Traps it reminds you of: the card must be FAT32 and 32 GB or less, the file must be firmware.bin in the root, the
board must really lose power (24 V off and the USB cable out when the board is powered over USB), a BLTouch image halts on a probe error,
and an image older than the one on the board is a downgrade.
"""
import argparse
import hashlib
import json
import os
import shutil
import struct
import subprocess
import sys
import tempfile

MAX_CARD_BYTES = 32 * 1024 ** 3 + 1024 ** 3 // 2     # "32 GB" cards are a little under 32 GiB; anything clearly larger is SDXC (exFAT)
MIN_IMAGE = 16 * 1024
MAX_IMAGE = 512 * 1024                                 # the SKR Mini E3 V3.0's STM32G0B1 has 512 KiB of flash (the bootloader takes the first part)


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for b in iter(lambda: f.read(1 << 16), b""):
            h.update(b)
    return h.hexdigest()


def check_image(path):
    """(problems that refuse, warnings) for a firmware image."""
    errs, warns = [], []
    if not os.path.isfile(path):
        return [f"{path}: no such file"], warns
    if not path.lower().endswith(".bin"):
        errs.append("the image must be a .bin file (firmware.bin / klipper.bin), not an .elf or .hex")
    size = os.path.getsize(path)
    if size < MIN_IMAGE:
        errs.append(f"the image is only {size} bytes: not a firmware image")
    elif size > MAX_IMAGE:
        warns.append(f"the image is {size} bytes, more than the 512 KiB flash of the SKR Mini E3 V3.0: is it for this board?")
    with open(path, "rb") as f:
        head = f.read(8)
    if len(head) == 8:
        sp, reset = struct.unpack("<II", head)
        # a Cortex-M image starts with the initial stack pointer (in RAM, 0x2000xxxx) and the reset handler (in flash, 0x0800xxxx, odd = Thumb)
        if not (0x20000000 <= sp < 0x20100000 and 0x08000000 <= reset < 0x08100000 and reset & 1):
            warns.append(f"the first words (SP 0x{sp:08x}, reset 0x{reset:08x}) do not look like an STM32 vector table: check that this is a board image")
        elif reset < 0x08002000:
            warns.append(f"the reset vector 0x{reset:08x} is at the very start of flash: an image built without the bootloader offset would overwrite the SD-card bootloader")
    return errs, warns


def lsblk():
    out = subprocess.run(["lsblk", "-J", "-b", "-o", "NAME,PATH,RM,HOTPLUG,SIZE,TYPE,FSTYPE,FSVER,LABEL,MOUNTPOINT,TRAN"],
                         capture_output=True, text=True, check=True).stdout
    return json.loads(out)


def flatten(devs, parent=None):
    for d in devs:
        d = dict(d)
        d["_disk"] = parent or d
        yield d
        yield from flatten(d.get("children") or [], parent or d)


def truthy(v):
    return v in (True, 1, "1", "true")


def judge(part):
    """Why this partition must not be used (empty = fine)."""
    disk = part["_disk"]
    why = []
    if part.get("type") != "part" and part is not disk:
        why.append("not a partition")
    if not (truthy(disk.get("rm")) or truthy(disk.get("hotplug"))):
        why.append("the disk is not removable")
    if (part.get("fstype") or "").lower() != "vfat":
        why.append(f"file system {part.get('fstype') or 'none'}, not FAT32")
    elif part.get("fsver") and part.get("fsver").upper() != "FAT32":
        why.append(f"{part.get('fsver')}, not FAT32")
    if int(disk.get("size") or 0) > MAX_CARD_BYTES:
        why.append(f"the card is {int(disk.get('size')) / 1e9:.0f} GB: over 32 GB (the bootloader reads only FAT32 cards up to 32 GB)")
    return why


def candidates(tree):
    out = []
    for d in flatten(tree.get("blockdevices", [])):
        if d.get("type") in ("part", "disk") and (d.get("fstype") or "") and (truthy(d["_disk"].get("rm")) or truthy(d["_disk"].get("hotplug"))):
            out.append(d)
    return out


def prepare(a, tree=None, out=sys.stdout):
    errs, warns = check_image(a.image)
    for w in warns:
        print("warning: " + w, file=out)
    if errs:
        for e in errs:
            print("refused: " + e, file=out)
        return 2
    digest = sha256_file(a.image)
    os.makedirs(a.stage, exist_ok=True)
    staged = os.path.join(a.stage, "firmware.bin")
    shutil.copyfile(a.image, staged)
    if sha256_file(staged) != digest:
        print("refused: the staged copy does not match the image", file=out)
        return 2
    with open(staged + ".sha256", "w") as f:
        f.write(f"{digest}  firmware.bin\n")
    print(f"image {a.image}: {os.path.getsize(a.image)} bytes, sha256 {digest}", file=out)
    print(f"staged as {staged} (+ firmware.bin.sha256)", file=out)

    tree = tree if tree is not None else lsblk()
    cards = candidates(tree)
    print("\nremovable devices:", file=out)
    for c in cards:
        why = judge(c)
        print(f"  {c.get('path')}: {int(c['_disk'].get('size') or 0) / 1e9:.1f} GB card, {c.get('fstype')} {c.get('fsver') or ''} label={c.get('label') or '-'} "
              f"mounted at {c.get('mountpoint') or '(not mounted)'}: {'OK' if not why else 'not usable: ' + '; '.join(why)}", file=out)
    if not cards:
        print("  none: insert the card (FAT32, 32 GB or less)", file=out)
    dev = None
    if a.device:
        dev = next((c for c in flatten(tree.get("blockdevices", [])) if c.get("path") == a.device), None)
        if dev is None:
            print(f"refused: {a.device} is not in the lsblk listing", file=out)
            return 2
        why = judge(dev)
        if why:
            print(f"refused: {a.device}: " + "; ".join(why), file=out)
            return 2
    else:
        ok = [c for c in cards if not judge(c)]
        dev = ok[0] if len(ok) == 1 else None
        if len(ok) > 1:
            print("several cards fit: pass --device to pick one", file=out)
    path = dev.get("path") if dev else "/dev/sdX1"
    mnt = (dev or {}).get("mountpoint") or "<mount point>"
    print("\nrun these yourself (nothing was written to any card):", file=out)
    if not (dev or {}).get("mountpoint"):
        print(f"  udisksctl mount -b {path}          # prints the mount point", file=out)
    print(f"  ls -la {mnt}/                      # firmware.bin already there? it is replaced; other files are left alone", file=out)
    print(f"  cp {staged} {mnt}/firmware.bin", file=out)
    print(f"  sha256sum {mnt}/firmware.bin        # must print {digest}", file=out)
    print(f"  sync && udisksctl unmount -b {path}", file=out)
    print("then: card into the board, 24 V off and the USB cable out (if the board is powered over USB), power on, wait about 30 s;", file=out)
    print(f"  {os.path.basename(sys.argv[0])} verify --mount <mount point> --sha256 {digest}    # after putting the card back in the laptop", file=out)
    print("  or, with the board connected to the phone again: post_flash_check (MCP)", file=out)
    return 0


def verify(a, out=sys.stdout):
    if not os.path.isdir(a.mount):
        print(f"refused: {a.mount} is not a folder (mount the card first)", file=out)
        return 2
    names = {n.upper(): n for n in os.listdir(a.mount)}
    has_bin = "FIRMWARE.BIN" in names
    has_cur = "FIRMWARE.CUR" in names
    if has_bin:
        print("NOT flashed: firmware.bin is still on the card (the bootloader renames it to FIRMWARE.CUR after flashing). "
              "Did the board really lose power (24 V off and USB out)? Is the card FAT32 and the file in the root?", file=out)
        return 1
    if not has_cur:
        print("no firmware.bin and no FIRMWARE.CUR on the card: nothing was flashed from it", file=out)
        return 1
    cur = os.path.join(a.mount, names["FIRMWARE.CUR"])
    digest = sha256_file(cur)
    if a.sha256 and digest != a.sha256.lower():
        print(f"FIRMWARE.CUR is there but its sha256 {digest} is not the image's {a.sha256}: an older flash?", file=out)
        return 1
    print(f"flashed: firmware.bin became FIRMWARE.CUR (sha256 {digest}{', matches' if a.sha256 else ''})", file=out)
    return 0


def self_test():
    ok = True

    def t(name, cond):
        nonlocal ok
        ok &= bool(cond)
        print(("PASS " if cond else "FAIL ") + name)

    with tempfile.TemporaryDirectory() as tmp:
        img = os.path.join(tmp, "firmware-test.bin")
        with open(img, "wb") as f:
            f.write(struct.pack("<II", 0x20024000, 0x08008131) + b"\0" * 200000)
        tree = {"blockdevices": [
            {"name": "nvme0n1", "path": "/dev/nvme0n1", "rm": False, "hotplug": False, "size": 512 * 10 ** 9, "type": "disk", "fstype": None,
             "children": [{"name": "nvme0n1p1", "path": "/dev/nvme0n1p1", "rm": False, "hotplug": False, "size": 10 ** 9, "type": "part", "fstype": "vfat", "fsver": "FAT32"}]},
            {"name": "sda", "path": "/dev/sda", "rm": True, "hotplug": True, "size": 8 * 10 ** 9, "type": "disk", "fstype": None,
             "children": [{"name": "sda1", "path": "/dev/sda1", "rm": True, "hotplug": True, "size": 8 * 10 ** 9, "type": "part", "fstype": "vfat", "fsver": "FAT32", "mountpoint": None}]},
            {"name": "sdb", "path": "/dev/sdb", "rm": True, "hotplug": True, "size": 64 * 10 ** 9, "type": "disk", "fstype": None,
             "children": [{"name": "sdb1", "path": "/dev/sdb1", "rm": True, "hotplug": True, "size": 64 * 10 ** 9, "type": "part", "fstype": "exfat"}]}]}

        class A:
            pass
        import io
        a = A(); a.image = img; a.stage = os.path.join(tmp, "stage"); a.device = "/dev/sda1"
        buf = io.StringIO(); rc = prepare(a, tree, buf); txt = buf.getvalue()
        t("prepare_ok_on_a_fat32_card", rc == 0 and os.path.isfile(os.path.join(a.stage, "firmware.bin")) and "cp " in txt and "sha256sum" in txt)
        a.device = "/dev/nvme0n1p1"; buf = io.StringIO()
        t("refuses_a_fixed_disk", prepare(a, tree, buf) == 2 and "not removable" in buf.getvalue())
        a.device = "/dev/sdb1"; buf = io.StringIO()
        t("refuses_exfat_over_32gb", prepare(a, tree, buf) == 2 and "not FAT32" in buf.getvalue() and "over 32 GB" in buf.getvalue())
        a.device = None; buf = io.StringIO()
        t("picks_the_only_usable_card", prepare(a, tree, buf) == 0 and "/dev/sda1" in buf.getvalue().split("run these yourself")[1])
        a.image = os.path.join(tmp, "x.hex"); open(a.image, "wb").write(b"\0" * 20000); buf = io.StringIO()
        t("refuses_a_non_bin_image", prepare(a, tree, buf) == 2)
        card = os.path.join(tmp, "card"); os.makedirs(card)
        shutil.copyfile(img, os.path.join(card, "firmware.bin"))
        v = A(); v.mount = card; v.sha256 = sha256_file(img); buf = io.StringIO()
        t("verify_not_flashed_while_firmware_bin_is_there", verify(v, buf) == 1 and "NOT flashed" in buf.getvalue())
        os.rename(os.path.join(card, "firmware.bin"), os.path.join(card, "FIRMWARE.CUR")); buf = io.StringIO()
        t("verify_flashed_when_renamed", verify(v, buf) == 0 and "matches" in buf.getvalue())
    print("self-test " + ("passed" if ok else "FAILED"))
    return 0 if ok else 1


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    sub = ap.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("prepare"); p.add_argument("image"); p.add_argument("--device"); p.add_argument("--stage", default="flash-stage")
    v = sub.add_parser("verify"); v.add_argument("--mount", required=True); v.add_argument("--sha256")
    sub.add_parser("self-test")
    a = ap.parse_args()
    if a.cmd == "prepare":
        return prepare(a)
    if a.cmd == "verify":
        return verify(a)
    return self_test()


if __name__ == "__main__":
    sys.exit(main())
