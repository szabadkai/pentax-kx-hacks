#!/bin/bash
# trace.sh SEED: per-instruction trace of a fuzz program, native vs interpreter; prints the first difference.
set -e
cd "$(dirname "$0")/.."
[ "$(uname)" = Darwin ] && : "${SDKROOT:=$(xcode-select -p)/Platforms/MacOSX.platform/Developer/SDKs/MacOSX.sdk}" && export SDKROOT
W=${TMPDIR:-/tmp}/nestrace; mkdir -p "$W"
python3 -I test/fuzzrom.py "$1" "$W/t.nes"
python3 -I tools/recomp.py --trace "$W/t.nes" "$W/gen" > /dev/null
cc -O0 -w -DRC_TRACE -I src -I "$W/gen" -o "$W/run" src/*.c "$W"/gen/*.c host/host_main.c
NES_TRACE=$W/n.txt "$W/run" "$W/t.nes" -n 1 -q || true
NES_TRACE=$W/i.txt "$W/run" "$W/t.nes" -n 1 -q -interp || true
diff "$W/n.txt" "$W/i.txt" | head -${LINES_:-6} || true
l=$(cmp "$W/n.txt" "$W/i.txt" | sed -n 's/.*line \([0-9]*\).*/\1/p')
[ -n "$l" ] && sed -n "$((l > 6 ? l - 6 : 1)),$((l))p" "$W/i.txt"
echo "gen: $W/gen"
