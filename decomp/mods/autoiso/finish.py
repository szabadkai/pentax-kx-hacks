#!/usr/bin/env python3
"""finish.py STOCK_MAIN PATCHES OUT_MAIN [STOCK_DEC OUT_DEC]

Pure byte-patch mod (no compiled C): apply PATCHES to the stock 1.03 main image (0xA00000 bytes; old bytes must
match), set the checksum fix-up word 0x107FFFF0 so the main section sums to 0 (as filmsim/aflens do), and refuse
to write anything if a byte changed outside the patch ranges and the fix-up word. Optionally also write the
decrypted update body (main + the stock body-CPU section from STOCK_DEC) for kx_fw.py encrypt.
"""
import struct, sys

BASE, MAIN, FIXUP = 0x10000000, 0xA00000, 0x107FFFF0


def main():
    stock_p, patches_p, out_p = sys.argv[1:4]
    orig = open(stock_p, 'rb').read()[:MAIN]
    assert len(orig) == MAIN
    img = bytearray(orig)
    allowed = [(FIXUP, FIXUP + 4, 'checksum fix-up word')]
    for raw in open(patches_p):
        l = raw.split('#')[0].split()
        if not l:
            continue
        a, old, new = int(l[0], 0) - BASE, bytes.fromhex(l[1]), bytes.fromhex(l[2])
        assert len(old) == len(new), raw
        if img[a:a + len(old)] != old:
            sys.exit('patch at 0x%08X: expected %s, found %s' % (a + BASE, old.hex(), img[a:a + len(old)].hex()))
        img[a:a + len(new)] = new
        allowed.append((a + BASE, a + BASE + len(new), raw.split('#', 1)[1].strip()[:70] if '#' in raw else ''))
    f = FIXUP - BASE
    if orig[f:f + 4] != b'\xff' * 4:
        sys.exit('fix-up word 0x%08X is not free in the original' % FIXUP)
    s0 = sum(struct.unpack('>%dI' % (MAIN // 4), bytes(orig))) & 0xFFFFFFFF
    img[f:f + 4] = b'\0' * 4
    s = sum(struct.unpack('>%dI' % (MAIN // 4), bytes(img))) & 0xFFFFFFFF
    img[f:f + 4] = struct.pack('>I', (s0 - s) & 0xFFFFFFFF)
    s1 = sum(struct.unpack('>%dI' % (MAIN // 4), bytes(img))) & 0xFFFFFFFF
    assert s1 == s0, (hex(s1), hex(s0))
    diff = [i for i in range(MAIN) if img[i] != orig[i]]
    bad = [i + BASE for i in diff if not any(lo <= i + BASE < hi for lo, hi, _ in allowed)]
    for lo, hi, what in sorted(allowed):
        print('  0x%08X-0x%08X %4d bytes  %s' % (lo, hi, hi - lo, what))
    if bad:
        sys.exit('refusing: %d change(s) outside the allowed ranges, first 0x%08X' % (len(bad), bad[0]))
    open(out_p, 'wb').write(bytes(img))
    secs = sorted({(i + BASE) & ~0xFFFF for i in diff})
    print('%d bytes changed; main word sum = 0x%08X (same as stock); fix-up word = %s' % (len(diff), s1, img[f:f + 4].hex()))
    print('flash sectors changed (%d): %s' % (len(secs), ' '.join('0x%08X' % x for x in secs)))
    if len(sys.argv) > 5:
        dec = open(sys.argv[4], 'rb').read()
        open(sys.argv[5], 'wb').write(bytes(img) + dec[MAIN:])
        print('wrote %s (main + stock body-CPU section)' % sys.argv[5])


if __name__ == '__main__':
    main()
