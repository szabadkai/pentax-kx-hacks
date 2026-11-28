#!/bin/bash
# Static checks of the built images (no simulator).  SIMULATION ONLY.
#  - FWDC206B.BIN decrypts to kx_dec.bin; main-section word sum 0; body-CPU section = stock
#  - every changed byte is inside the xpan ranges (patch sites + free flash 0x10680000 + checksum word) or, for the
#    combined images, the other mods' own ranges, and those bytes equal the other mods' own builds
#  - the patch sites hold the map addresses of the hook functions; boot/updater sectors untouched
source "$(dirname "$0")/lib.sh"
python3 -I - "$XP" <<'PY'
import os, re, struct, subprocess, sys, tempfile
xp = sys.argv[1]; B = xp + '/decomp/build'; BASE = 0x10000000; MAIN = 0xA00000
stock = open(xp + '/fw/kx103_dec.bin', 'rb').read()
fails = 0
def chk(c, m):
    global fails
    print(('ok   ' if c else 'FAIL ') + m); fails += 0 if c else 1
def syms(p):
    d = {}
    for l in open(p, errors='replace'):
        m = re.match(r'\s*([0-9A-Fa-f]{8})\(ABS\)\s+Addr\.\s+\S+\s+@?(_\w+)', l)
        if m: d[m.group(2)] = int(m.group(1), 16)
    return d
def patches(p, s):
    out = []
    for raw in open(p):
        l = raw.split('#')[0].split()
        if not l: continue
        a = int(l[0], 0); m = re.fullmatch(r'\{(_\w+)\}', l[2])
        new = struct.pack('>I', s[m.group(1)]) if m else bytes.fromhex(l[2])
        out.append((a, bytes.fromhex(l[1]), new))
    return out
def ranges(build):
    r = [(0x107FFFF0, 0x107FFFF4)]
    for l in open('%s/%s/holes.txt' % (B, build)):
        p = l.split(); r.append((int(p[0], 0), int(p[0], 0) + int(p[1], 0)))
    return r
mods = xp + '/decomp/mods'
for build, pfs in (('xpan', ['xpan']), ('filmsim-xpan', ['filmsim', 'xpan']), ('aflens-filmsim-xpan', ['filmsim', 'aflens', 'xpan'])):
    d = '%s/%s' % (B, build)
    if not os.path.exists(d + '/FWDC206B.BIN'): print('skip ' + build); continue
    print('== ' + build)
    t = tempfile.mktemp()
    subprocess.run(['python3', '-I', xp + '/tools/kx_fw.py', 'decrypt', d + '/FWDC206B.BIN', t], capture_output=True)
    dec = open(t, 'rb').read(); os.remove(t); img = open(d + '/kx_dec.bin', 'rb').read()
    chk(dec == img, 'decrypt(FWDC206B.BIN) == kx_dec.bin (%d bytes)' % len(dec))
    chk(sum(struct.unpack('>%dI' % (MAIN // 4), img[:MAIN])) & 0xFFFFFFFF == 0, 'main section word sum = 0 (checksum word 0x107FFFF0)')
    chk(img[MAIN:] == stock[MAIN:], 'body-CPU / second section identical to stock')
    s = syms(d + '/kx.map'); allowed = ranges(build); ok = True
    for m in pfs:
        for a, old, new in patches('%s/%s/patches.txt' % (mods, m), s):
            ok &= img[a - BASE:a - BASE + len(new)] == new and stock[a - BASE:a - BASE + len(old)] == old
            allowed.append((a, a + len(new)))
    chk(ok, 'all patch sites (%s) hold their new bytes, old bytes match stock' % '+'.join(pfs))
    diff = [i for i in range(MAIN) if img[i] != stock[i]]
    bad = [i for i in diff if not any(lo <= i + BASE < hi for lo, hi in allowed)]
    chk(not bad, '%d changed bytes, all inside the allowed ranges%s' % (len(diff), '' if not bad else ' (first stray 0x%08X)' % (bad[0] + BASE)))
    secs = sorted({(i + BASE) & ~0xFFFF for i in diff})
    print('     sectors: ' + ' '.join('0x%08X' % x for x in secs))
    chk(all(x >= 0x10010000 for x in secs) and 0x100F0000 not in secs, 'boot sectors (0x10000000 8 KB sectors 0-7, 0x100F0000 boot loader) untouched')
    for h, want in (('_xpan_gis_dflt', 0x103D24F4), ('_xpan_fres_crop', 0x103DD974), ('_xpan_tramp_jpeg', 0x103DDCB2), ('_xpan_lv_hook', 0x102DB2FC),
                    ('_xpan_m1_build', 0x10591450), ('_xpan_m1_focus', 0x10591460), ('_xpan_m1_fin', 0x10591468), ('_xpan_m1_fout', 0x10591470)):
        v = struct.unpack('>I', img[want - BASE:want - BASE + 4])[0]
        ok &= v == s[h] and 0x10680000 <= v < 0x10682000
    chk(ok, 'hook operands = map addresses of the xpan functions (in 0x10680000..0x10681FFF)')
    if build != 'xpan':
        x = open(B + '/xpan/kx_dec.bin', 'rb').read()
        chk(x[0x680000:0x684000] == img[0x680000:0x684000], 'xpan code/const bytes identical to the xpan-only build')
        f = open(B + '/filmsim/kx_dec.bin', 'rb').read()
        chk(f[0x650000:0x651000] == img[0x650000:0x651000] and f[0x54BA64:0x54BA6E] == img[0x54BA64:0x54BA6E], 'film-sim bytes identical to the film-sim build')
    if build == 'aflens-filmsim-xpan':
        a = open(B + '/aflens/kx_dec.bin', 'rb').read()
        chk(a[0x660000:0x664000] == img[0x660000:0x664000], 'aflens code/const bytes identical to the aflens build')
sys.exit(1 if fails else 0)
PY
