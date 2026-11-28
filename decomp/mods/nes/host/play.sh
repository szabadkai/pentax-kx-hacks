#!/bin/bash
# play.sh ROM.nes [-interp]: recompile ROM, build the SDL player, run it (Mac: brew sdl2).  Work files in build/nes-host.
set -e
cd "$(dirname "$0")/.."
[ "$(uname)" = Darwin ] && : "${SDKROOT:=$(xcode-select -p)/Platforms/MacOSX.platform/Developer/SDKs/MacOSX.sdk}" && export SDKROOT
W=../../build/nes-host; mkdir -p "$W"
python3 -I tools/recomp.py "$1" "$W/gen" ${HINTS:+--hints "$HINTS"}
cc -O2 -w -I src -I "$W/gen" $(sdl2-config --cflags) -o "$W/nesplay" src/*.c "$W"/gen/*.c host/host_sdl.c $(sdl2-config --libs)
shift_args=("${@:2}")
exec "$W/nesplay" "$1" "${shift_args[@]}"
