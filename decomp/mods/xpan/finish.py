#!/usr/bin/env python3
"""finish.py ORIG_DEC LINKED_MAIN MAP HOLES OUT_DEC PATCHES [PATCHES ...]

Like mods/filmsim/finish.py, for one or more mods: take the linked main image (0xA00000 bytes), apply every
patch file (old bytes must match; NEWHEX may be {_symbol}, resolved from the linker map), set the checksum
fix-up word so the main section sums to 0, append the original body-CPU section, and refuse to write
anything if a byte changed outside the compiled sections, the patches and the fix-up word.
Prints the changed 64 KB flash sectors.
"""
import re, struct, sys

BASE, MAIN = 0x10000000, 0xA00000
FIXUP = 0x107FFFF0
FREE = (0x1064FFD2, 0x107FFFF0)


def load_map(p):
    syms = {}
    for l in open(p, errors='replace'):
        m = re.match(r'\s*([0-9A-Fa-f]{8})\(ABS\)\s+Addr\.\s+\S+\s+@?(_\w+)', l)
        if m:
            syms[m.group(2)] = int(m.group(1), 16)
    return syms


def main():
    orig_p, linked_p, map_p, holes_p, out_p = sys.argv[1:6]
    patch_files = sys.argv[6:]
    orig = open(orig_p, 'rb').read()
    syms = load_map(map_p)
    allowed = [(FIXUP, FIXUP + 4, 'checksum fix-up word')]
    for l in open(holes_p):
        p = l.split()
        lo, n = int(p[0], 0), int(p[1], 0)
        assert FREE[0] <= lo and lo + n <= FREE[1], 'section %s outside free flash' % l.strip()
        allowed.append((lo, lo + n, 'C section ' + ' '.join(p[3:])))
    img = bytearray(open(linked_p, 'rb').read())
    assert len(img) == MAIN, hex(len(img))
    for pf in patch_files:
        for raw in open(pf):
            l = raw.split('#')[0].split()
            if not l:
                continue
            a, old = int(l[0], 0) - BASE, bytes.fromhex(l[1])
            m = re.fullmatch(r'\{(_\w+)\}', l[2])
            if m:
                if m.group(1) not in syms:
                    sys.exit('%s: symbol %s not in the map' % (pf, m.group(1)))
                new = struct.pack('>I', syms[m.group(1)])
            else:
                new = bytes.fromhex(l[2])
            assert len(old) == len(new), l
            if img[a:a + len(old)] != old:
                sys.exit('patch at 0x%08X: expected %s, found %s' % (a + BASE, old.hex(), img[a:a + len(old)].hex()))
            img[a:a + len(new)] = new
            what = raw.split('#', 1)[1].strip() if '#' in raw else ''
            allowed.append((a + BASE, a + BASE + len(new), 'patch %s -> %s: %s' % (old.hex(), new.hex(), what[:60])))
    f = FIXUP - BASE
    if orig[f:f + 4] != b'\xff' * 4:
        sys.exit('fix-up word 0x%08X is not free in the original' % FIXUP)
    img[f:f + 4] = b'\0' * 4
    s = sum(struct.unpack('>%dI' % (MAIN // 4), bytes(img))) & 0xFFFFFFFF
    img[f:f + 4] = struct.pack('>I', (-s) & 0xFFFFFFFF)
    assert sum(struct.unpack('>%dI' % (MAIN // 4), bytes(img))) & 0xFFFFFFFF == 0

    diff = [i for i in range(MAIN) if img[i] != orig[i]]
    bad = sorted({i + BASE for i in diff if not any(lo <= i + BASE < hi for lo, hi, _ in allowed)})
    for lo, hi, what in sorted(allowed):
        n = sum(1 for i in range(lo - BASE, hi - BASE) if img[i] != orig[i])
        print('  0x%08X-0x%08X %5d bytes, %5d changed  %s' % (lo, hi, hi - lo, n, what))
    for a in bad[:20]:
        print('  *** NOT ALLOWED: 0x%08X  %02X -> %02X' % (a, orig[a - BASE], img[a - BASE]))
    if bad:
        sys.exit('refusing: %d change(s) outside the allowed ranges' % len(bad))
    secs = sorted({(i + BASE) & ~0xFFFF for i in diff})
    open(out_p, 'wb').write(bytes(img) + orig[MAIN:])
    print('%d bytes changed, all inside the ranges above; main checksum fixed (word 0x%08X = %s)' % (len(diff), FIXUP, img[f:f + 4].hex()))
    print('flash sectors changed (%d): %s' % (len(secs), ' '.join('0x%08X' % s for s in secs)))
    for k in sorted(syms):
        if k.startswith('_xpan_') or k.startswith('_g_xpan'):
            print('  symbol %-22s 0x%08X' % (k, syms[k]))


if __name__ == '__main__':
    main()
