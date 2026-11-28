#!/usr/bin/env python3
"""Patch the K-x 1.03 DSP image (kx103_main.bin, loaded at 0x10000000) and keep it consistent.

  kx_patch.py apply IN.bin OUT.bin PATCHFILE [--spare ADDR]
  kx_patch.py fwfile MAIN.bin DEC.bin OUT_FWDC.BIN    # rebuild an update-format file (for comparison only)

PATCHFILE lines (# comments allowed):
  ADDR hex  0011AABB...          raw bytes at ADDR (hex address, e.g. 10198F5F)
  ADDR text "New text"           UI string: encoded as ASCII-9 like the firmware's own
                                 strings; must fit in the existing zero-terminated string
  ADDR u32  12345678             big-endian word

After patching, the main-section word sum (all 10 MB as big-endian u32) is brought back to 0 by
adjusting one spare word in free flash (default 0x107FFFF0, which must still be 0xFFFFFFFF in IN,
or already be the spare from an earlier patch). Both block trailers are checked to be unchanged.

This only builds images for the simulator. Nothing here makes an image safe to flash to a camera.
"""
import struct
import sys

BASE = 0x10000000
SIZE = 0xA00000
M = 0xFFFFFFFF
TRAILERS = {0x107FFFF8: bytes.fromhex('01EC01ECA55A5AA5'), 0x109FFFF8: bytes.fromhex('01EC01ECA55A5AA5')}
FREE = (0x1064FFD2, 0x107FFFF8)


def wsum(buf):
    return sum(struct.unpack('>%dI' % (SIZE // 4), bytes(buf))) & M


def parse(path):
    """Yield (line_no, addr, kind, value); text values are the first "quoted" string on the line."""
    import re
    out = []
    for n, line in enumerate(open(path, encoding='utf-8'), 1):
        t = line.strip()
        if not t or t.startswith('#'):
            continue
        a, kind, rest = t.split(None, 2)
        if kind == 'text':
            m = re.match(r'"([^"]*)"', rest)
            if not m:
                sys.exit('line %d: text needs "quotes"' % n)
            rest = '"%s"' % m.group(1)
        else:
            rest = rest.split('#', 1)[0].strip()
        out.append((n, int(a, 16), kind, rest))
    return out


def apply(src, dst, patchfile, spare=0x107FFFF0):
    buf = bytearray(open(src, 'rb').read())
    if len(buf) != SIZE:
        sys.exit('expected a 10 MB DSP image (kx103_main.bin)')
    orig_trailers = {a: bytes(buf[a - BASE:a - BASE + 8]) for a in TRAILERS}
    so = spare - BASE
    if not (FREE[0] <= spare < FREE[1] and spare % 4 == 0):
        sys.exit('spare word must be aligned and inside free flash %08X-%08X' % FREE)
    for n, a, kind, rest in parse(patchfile):
        o = a - BASE
        if not 0 <= o < SIZE:
            sys.exit('line %d: address %08X outside the image' % (n, a))
        if kind == 'hex':
            data = bytes.fromhex(rest.replace(' ', ''))
        elif kind == 'u32':
            data = struct.pack('>I', int(rest, 16))
        elif kind == 'text':
            s = rest.strip()
            if not (s.startswith('"') and s.endswith('"')):
                sys.exit('line %d: text needs "quotes"' % n)
            raw = s[1:-1].encode('latin-1')
            end = buf.index(0, o)
            room = end - o
            if len(raw) > room:
                sys.exit('line %d: "%s" is %d chars; the string at %08X has room for %d' % (n, s[1:-1], len(raw), a, room))
            data = bytes((c - 9) & 0xFF for c in raw) + b'\x00' * (room - len(raw))
        else:
            sys.exit('line %d: unknown kind %r' % (n, kind))
        if o <= so < o + len(data) + 4:
            sys.exit('line %d: patch overlaps the spare word' % n)
        buf[o:o + len(data)] = data
        print('patched %08X: %d bytes (%s)' % (a, len(data), kind))
    cur = struct.unpack('>I', bytes(buf[so:so + 4]))[0]
    buf[so:so + 4] = b'\0\0\0\0'
    fix = (-wsum(buf)) & M
    buf[so:so + 4] = struct.pack('>I', fix)
    assert wsum(buf) == 0
    for a, t in orig_trailers.items():
        if bytes(buf[a - BASE:a - BASE + 8]) != t:
            sys.exit('a patch changed the block trailer at %08X' % a)
    open(dst, 'wb').write(buf)
    print('spare word %08X: %08X -> %08X; main checksum OK; wrote %s' % (spare, cur, fix, dst))


def fwfile(main, dec, out):
    sys.path.insert(0, __file__.rsplit('/', 1)[0])
    import kx_fw
    m = open(main, 'rb').read()
    d = open(dec, 'rb').read()
    plain = bytearray(m + d[SIZE:])
    if kx_fw.main_sum(plain) or kx_fw.body_sum(plain):
        sys.exit('checksum not zero; run apply first')
    open(out, 'wb').write(kx_fw.transform(plain))
    print('wrote %s (update-file format, for comparison only; do not flash)' % out)


if __name__ == '__main__':
    a = sys.argv[1:]
    if len(a) >= 4 and a[0] == 'apply':
        sp = int(a[a.index('--spare') + 1], 16) if '--spare' in a else 0x107FFFF0
        apply(a[1], a[2], a[3], sp)
    elif len(a) == 4 and a[0] == 'fwfile':
        fwfile(a[1], a[2], a[3])
    else:
        sys.exit(__doc__)
