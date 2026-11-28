#!/bin/bash
# fuzz.sh [FIRST [COUNT]]: random programs (fuzzrom.py) recompiled and run natively and in the interpreter;
# final registers + RAM must match.  Work files in $TMPDIR/nesfuzz.
set -e
[ "$(uname)" = Darwin ] && : "${SDKROOT:=$(xcode-select -p)/Platforms/MacOSX.platform/Developer/SDKs/MacOSX.sdk}" && export SDKROOT
cd "$(dirname "$0")/.."
FIRST=${1:-1}; N=${2:-20}
W=${TMPDIR:-/tmp}/nesfuzz; mkdir -p "$W"
fail=0
for s in $(seq "$FIRST" $((FIRST + N - 1))); do
  python3 -I test/fuzzrom.py "$s" "$W/f.nes"
  python3 -I tools/recomp.py "$W/f.nes" "$W/gen" > "$W/recomp.log"
  cc -O1 -w -I src -I "$W/gen" -o "$W/nesrun" src/*.c "$W"/gen/*.c host/host_main.c
  "$W/nesrun" "$W/f.nes" -n 1 -q -state "$W/native.bin"
  "$W/nesrun" "$W/f.nes" -n 1 -q -interp -state "$W/interp.bin"
  if cmp -s "$W/native.bin" "$W/interp.bin"; then echo "seed $s ok  ($(cat "$W/recomp.log"))"
  else echo "seed $s DIFFERS"; cp "$W/f.nes" "$W/fail_$s.nes"; fail=1; fi
done
exit $fail
