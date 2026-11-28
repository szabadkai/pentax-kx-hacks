#!/bin/bash
# Static checks (offline, ~10 s) of decomp/build/aflens and decomp/build/aflens-filmsim:
#  - FWDC206B.BIN decrypts back to kx_dec.bin byte for byte (tools/kx_fw.py);
#  - main section word sum is 0, body-CPU section identical to stock;
#  - every changed byte vs stock 1.03 lies in an expected range (patch sites, the mods' free-flash sections,
#    the checksum word), every patch site holds the expected value (symbols from the build's map);
#  - aflens bytes are identical in the two builds; the film-sim bytes of the combined build match its own build.
source "$(dirname "$0")/lib.sh"
python3 -I - "$XP" <<'PY' || ok=1
import re, struct, subprocess, sys, os
XP = sys.argv[1]; D = XP + '/decomp/build'
stock = open(XP + '/fw/kx103_dec.bin', 'rb').read()
BASE, MAIN = 0x10000000, 0xA00000
def syms(p):
    s = {}
    for l in open(p, errors='replace'):
        m = re.match(r'\s*([0-9A-Fa-f]{8})\(ABS\)\s+Addr\.\s+\S+\s+@?(_\w+)', l)
        if m: s[m.group(2)] = int(m.group(1), 16)
    return s
AFL = [(0x104A11A8, 4), (0x104A459A, 4), (0x102F7D86, 4), (0x10660000, 0x4000)]
FILM = [(0x1054BA64, 10), (0x10650000, 0x1000)]
rc = 0
def chk(c, what):
    global rc
    print(('ok   ' if c else 'FAIL ') + what); rc |= not c
imgs = {}
for name, ranges in (('aflens', AFL), ('aflens-filmsim', AFL + FILM)):
    b = D + '/' + name
    dec = open(b + '/kx_dec.bin', 'rb').read(); imgs[name] = dec
    rt = b + '/static_roundtrip.bin'
    subprocess.run(['python3', '-I', XP + '/tools/kx_fw.py', 'decrypt', b + '/FWDC206B.BIN', rt], check=True, stdout=subprocess.DEVNULL)
    chk(open(rt, 'rb').read() == dec, '%s: FWDC206B.BIN decrypts to kx_dec.bin' % name); os.remove(rt)
    chk(sum(struct.unpack('>%dI' % (MAIN // 4), dec[:MAIN])) & 0xFFFFFFFF == 0, '%s: main section sums to 0' % name)
    chk(dec[MAIN:] == stock[MAIN:], '%s: body-CPU section identical to stock' % name)
    allowed = ranges + [(0x107FFFF0, 4)]
    diff = [i + BASE for i in range(MAIN) if dec[i] != stock[i]]
    bad = [a for a in diff if not any(lo <= a < lo + n for lo, n in allowed)]
    chk(not bad, '%s: %d changed bytes, all in the expected ranges%s' % (name, len(diff), '' if not bad else ' (outside: %s)' % [hex(a) for a in bad[:8]]))
    secs = sorted({a & ~0xFFFF for a in diff})
    print('     %s flash sectors changed (%d): %s' % (name, len(secs), ' '.join('0x%08X' % s for s in secs)))
    s = syms(b + '/kx.map')
    w = lambda a: struct.unpack('>I', dec[a - BASE:a - BASE + 4])[0]
    chk(w(0x104A11A8) == s['_afl_evt'] and w(0x104A459A) == s['_afl_boot'] and w(0x102F7D86) == s['_g_afl_s4_vt'],
        '%s: patch sites point at afl_evt / afl_boot / g_afl_s4_vt' % name)
    chk(set(secs) <= {0x102F0000, 0x104A0000, 0x10540000, 0x10650000, 0x10660000, 0x107F0000},
        '%s: only the expected flash sectors' % name)
r = lambda d, lo, n: d[lo - BASE:lo - BASE + n]
chk(r(imgs['aflens'], 0x10660000, 0x4000) == r(imgs['aflens-filmsim'], 0x10660000, 0x4000), 'aflens free-flash bytes identical in both builds')
fs = open(D + '/filmsim/kx_dec.bin', 'rb').read()
chk(all(r(fs, lo, n) == r(imgs['aflens-filmsim'], lo, n) for lo, n in FILM), 'film-sim bytes of the combined build = decomp/build/filmsim')
sys.exit(rc)
PY
exit $ok
