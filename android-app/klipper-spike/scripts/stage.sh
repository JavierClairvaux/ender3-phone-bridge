#!/usr/bin/env bash
# Stage Klipper's host software into the spike app (nothing is committed; see .gitignore).
#   KLIPPER_DIR   a Klipper checkout (default ~/klipper)
#   KDICT         a built klipper.dict for the host-MCU ("linuxprocess" test config), see README
#   KTEST         directory with printer.cfg, test.gcode, stress.gcode
#   NDK           Android NDK root (default ~/Android/Sdk/ndk/27.2.12479018)
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
KLIPPER_DIR="${KLIPPER_DIR:-$HOME/klipper}"
NDK="${NDK:-$HOME/Android/Sdk/ndk/27.2.12479018}"
KDICT="${KDICT:?set KDICT=path/to/klipper.dict}"
KTEST="${KTEST:?set KTEST=dir with printer.cfg test.gcode stress.gcode}"
A="$HERE/app/src/main/assets"; rm -rf "$A/klippy" "$HERE/app/src/main/jniLibs"; mkdir -p "$A/klippy"
# klippy itself: Python only (the C helper is built below, not by chelper at run time)
( cd "$KLIPPER_DIR/klippy" && find . \( -name '*.py' -o -name '*.cfg' \) -not -path './chelper/*' -print0 | xargs -0 -I{} cp --parents {} "$A/klippy/" )
mkdir -p "$A/klippy/chelper" && cp "$KLIPPER_DIR/klippy/chelper/__init__.py" "$A/klippy/chelper/"
cp "$KDICT" "$A/klipper.dict"; cp "$KTEST"/{printer.cfg,test.gcode,stress.gcode} "$A/"
( cd "$KLIPPER_DIR" && git rev-parse --short HEAD ) > "$A/klipper.version"
# the C helper, with the NDK, one per ABI
SRC=(pyhelper.c serialqueue.c stepcompress.c steppersync.c itersolve.c trapq.c pollreactor.c msgblock.c trdispatch.c
     kin_cartesian.c kin_corexy.c kin_corexz.c kin_delta.c kin_deltesian.c kin_polar.c kin_rotary_delta.c kin_winch.c
     kin_extruder.c kin_shaper.c kin_idex.c kin_generic.c)
BIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
for t in aarch64-linux-android24:arm64-v8a x86_64-linux-android24:x86_64; do
  mkdir -p "$HERE/app/src/main/jniLibs/${t##*:}"
  ( cd "$KLIPPER_DIR/klippy/chelper" && "$BIN/${t%%:*}-clang" -O2 -shared -fPIC -w \
      -o "$HERE/app/src/main/jniLibs/${t##*:}/libklipper_chelper.so" "${SRC[@]}" -lm )
done
echo "staged klipper $(cat "$A/klipper.version")"
