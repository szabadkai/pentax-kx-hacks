#!/bin/bash
# Run the CCrossProcess constructor in the FR emulator on the original and the modded image and
# check: it returns this in R4 with the stack balanced, only Preset 1-3 (+0x9C..+0xE3) change, the
# vptrs stay, and each recipe matches looks.py (parameters and all 9 curves).
set -e
T=$(cd "$(dirname "$0")" && pwd); MOD=$(dirname "$T"); XP=$(cd "$MOD/../../.." && pwd)
J=${JAVA_HOME:-/opt/homebrew/opt/openjdk@17}/bin; NH=$XP/ext/nikon-firmware-tools/Java/Emulator
CP="$T/build:$XP/sim/build/nhemu:$NH/lib/*"; W=$(mktemp -d)
mkdir -p "$T/build"; "$J/javac" -nowarn -cp "$CP" -d "$T/build" "$T/KxCtorTest.java"
head -c $((0xA00000)) "$XP/decomp/build/filmsim-v2/kx_dec.bin" > "$W/mod.bin"
"$J/java" -cp "$CP" KxCtorTest "$XP/fw/kx103_main.bin" > "$W/orig.txt"
"$J/java" -cp "$CP" KxCtorTest "$W/mod.bin" > "$W/mod.txt"
python3 - "$W" "$MOD" <<'PY'
import importlib.util, struct, sys
W, MOD = sys.argv[1:3]
spec = importlib.util.spec_from_file_location('looks', MOD + '/looks.py'); L = importlib.util.module_from_spec(spec); spec.loader.exec_module(L)
def run(n):
    t = open('%s/%s.txt' % (W, n)).read().split('\n')
    return t[0], bytes.fromhex([x for x in t if x.startswith('OBJ ')][0][4:])
(sa, a), (sb, b) = run('orig'), run('mod')
img = open(W + '/mod.bin', 'rb').read()
G, ok = 0x20, True
def check(c, msg):
    global ok
    print(('ok   ' if c else 'FAIL ') + msg); ok &= c
for s in (sa, sb):
    check('R4=C0F00000 SP=C0F80000' in s, 'returns this, stack balanced: ' + s)
check(b[:G] == b'\xaa' * G and b[-G:] == b'\xaa' * G, 'nothing written outside the object')
slots = [(0x9C + 0x18 * k, 0x9C + 0x18 * k + 0x14) for k in range(3)]
check(all(any(lo <= i - G < hi for lo, hi in slots) for i in range(len(a)) if a[i] != b[i]), 'only Preset 1-3 fields differ')
for k, look in enumerate(L.LOOKS):
    r = b[G + 0x9C + 0x18 * k: G + 0xB4 + 0x18 * k]
    want = bytes(look[f] for f in ('matrix', 'saturation', 'hue', 'hue2', 'contrast', 'sharpness'))
    curves = all(list(img[p - 0x10000000:p - 0x10000000 + 256]) == L.curve(look[c]) for c, p in zip('rgb', struct.unpack('>3I', r[8:20])))
    check(r[:6] == want and curves and r[20:24] == bytes.fromhex('1064C1D4'), 'Preset %d = %s (params, 3 curves, vptr)' % (k + 1, look['name']))
sys.exit(0 if ok else 1)
PY
