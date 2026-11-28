#!/usr/bin/env python3
"""img.py: tiny image helpers for the xpan tests (no PIL on this Mac): decode via sips to BMP.
  img.py rows PNG X            rows where pixel (X, y) is not black, as runs
  img.py hline PNG Y X0 X1     mean RGB of row Y between X0..X1
  img.py bars JPG              for a JPEG (e.g. a screennail): first/last non-black row at the centre column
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

def runs(ys):
    out, s = [], None
    for i, y in enumerate(ys):
        if s is None: s = y
        if i + 1 == len(ys) or ys[i + 1] != y + 1: out.append((s, y)); s = None
    return out

if __name__ == '__main__':
    cmd = sys.argv[1]
    w, h, px = load(sys.argv[2])
    if cmd == 'rows':
        x = int(sys.argv[3]); th = int(sys.argv[4]) if len(sys.argv) > 4 else 12
        print(runs([y for y in range(h) if max(px(x, y)) > th]))
    elif cmd == 'hline':
        y, x0, x1 = map(int, sys.argv[3:6])
        v = [px(x, y) for x in range(x0, x1)]
        print([round(sum(c[i] for c in v) / len(v), 1) for i in range(3)])
    elif cmd == 'bars':
        x = w // 2
        ys = [y for y in range(h) if max(px(x, y)) > 24 or max(px(x // 2, y)) > 24 or max(px(x + x // 2, y)) > 24]
        print('%dx%d content rows %d..%d' % (w, h, ys[0], ys[-1]) if ys else 'all black')
