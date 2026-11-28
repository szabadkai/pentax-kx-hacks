#!/usr/bin/env python3
"""img.py: image helpers for the app tests (no PIL on this Mac; decoded through sips to BMP).
  img.py bbox PNG R G B [TOL [Y0 Y1]]    bounding box (rows Y0..Y1-1 only) "x0 y0 x1 y1" of the pixels within TOL of colour (R,G,B), or "none"
  img.py count PNG R G B [TOL]   number of such pixels
  img.py crc PNG Y0 Y1 [Y0 Y1 ...]   CRC32 of the RGB bytes of the rows Y0..Y1-1 (several ranges allowed)
"""
import os, struct, subprocess, sys, tempfile


def load(p):
    t = tempfile.mktemp(suffix='.bmp')
    subprocess.run(['sips', '-s', 'format', 'bmp', p, '--out', t], capture_output=True, check=True)
    b = open(t, 'rb').read(); os.remove(t)
    off = struct.unpack('<I', b[10:14])[0]; w, h = struct.unpack('<ii', b[18:26]); bpp = struct.unpack('<H', b[28:30])[0] // 8
    rs = (w * bpp + 3) & ~3
    def px(x, y):
        row = y if h < 0 else abs(h) - 1 - y
        o = off + row * rs + x * bpp
        return b[o + 2], b[o + 1], b[o]
    return w, abs(h), px


if __name__ == '__main__':
    cmd, path = sys.argv[1], sys.argv[2]
    if cmd == 'crc':
        import zlib
        w, h, px = load(path); a = list(map(int, sys.argv[3:])); c = 0
        for y0, y1 in zip(a[0::2], a[1::2]):
            c = zlib.crc32(bytes(v for y in range(y0, y1) for x in range(w) for v in px(x, y)), c)
        print('%08X' % c); sys.exit(0)
    r, g, b = map(int, sys.argv[3:6]); tol = int(sys.argv[6]) if len(sys.argv) > 6 else 24
    w, h, px = load(path)
    y0, y1 = (int(sys.argv[7]), int(sys.argv[8])) if len(sys.argv) > 8 else (0, h)
    pts = [(x, y) for y in range(y0, y1) for x in range(w) if all(abs(c - k) <= tol for c, k in zip(px(x, y), (r, g, b)))]
    if cmd == 'count':
        print(len(pts))
    elif cmd == 'bbox':
        print('%d %d %d %d' % (min(p[0] for p in pts), min(p[1] for p in pts), max(p[0] for p in pts), max(p[1] for p in pts)) if pts else 'none')
