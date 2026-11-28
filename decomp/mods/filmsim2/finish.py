#!/usr/bin/env python3
"""finish.py ORIG_DEC LINKED_MAIN PATCHES[,PATCHES2...] HOLES OUT_DEC

Take the linked main image (0xA00000 bytes) from the mod build, apply the byte patches (old bytes
must match), set the checksum fix-up word so the main section sums to 0, append the original
body-CPU section from ORIG_DEC, and refuse to write anything if a byte changed outside the ranges
this mod is allowed to touch.
"""
import struct, sys

BASE, MAIN = 0x10000000, 0xA00000
FIXUP = 0x107FFFF0          # spare 0xFF word in free flash, just before the 0x107FFFF8 block trailer
FREE = (0x1064FFD2, 0x107FFFF0)   # compiled mod sections must lie inside free flash


def main():
    orig_p, linked_p, patches_p, holes_p, out_p = sys.argv[1:6]
    orig = open(orig_p, 'rb').read()
    # Allowed changes: exactly the compiled sections (all new, in free flash), the patched bytes,
    # and the checksum word. Anything else -- even a shifted 0xFF -- fails the build.
    allowed = [(FIXUP, FIXUP + 4, 'checksum fix-up word')]
    for l in open(holes_p):
        p = l.split()
        lo, n = int(p[0], 0), int(p[1], 0)
        assert FREE[0] <= lo and lo + n <= FREE[1], 'section %s outside free flash' % l.strip()
        allowed.append((lo, lo + n, 'C section ' + ' '.join(p[3:])))
    img = bytearray(open(linked_p, 'rb').read())
    assert len(img) == MAIN, hex(len(img))
    for raw in (l for f in patches_p.split(',') for l in open(f)):
        l = raw.split('#')[0].split()
        if not l:
            continue
        a, old, new = int(l[0], 0) - BASE, bytes.fromhex(l[1]), bytes.fromhex(l[2])
        assert len(old) == len(new), l
        if img[a:a + len(old)] != old:
            sys.exit('patch at 0x%08X: expected %s, found %s' % (a + BASE, old.hex(), img[a:a + len(old)].hex()))
        img[a:a + len(new)] = new
        allowed.append((a + BASE, a + BASE + len(new), 'patch: ' + (raw.split('#', 1)[1].strip() if '#' in raw else '')))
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
    open(out_p, 'wb').write(bytes(img) + orig[MAIN:])
    print('%d bytes changed, all inside the ranges above; main checksum fixed (word 0x%08X = %s)' % (len(diff), FIXUP, img[f:f + 4].hex()))


if __name__ == '__main__':
    main()
