#!/usr/bin/env python3
"""jpg.py FILE: print SOF size, EXIF PixelX/YDimension (A002/A003), and extract the makernote preview (screennail)
and the IFD1 thumbnail next to FILE as FILE.sn.jpg / FILE.th.jpg with their SOF sizes."""
import struct, sys

def sof(d, start=0):
    i = start + 2
    while i < len(d) - 4:
        if d[i] != 0xFF: i += 1; continue
        m = d[i + 1]
        if m in (0xC0, 0xC1, 0xC2):
            h, w = struct.unpack('>HH', d[i + 5:i + 9]); return w, h
        if m == 0xD8 or m == 0x01 or 0xD0 <= m <= 0xD7: i += 2; continue
        if m == 0xDA: return None
        i += 2 + struct.unpack('>H', d[i + 2:i + 4])[0]
    return None

def exif(d):
    t = d.index(b'Exif\0\0') + 6; be = d[t:t + 2] == b'MM'; E = '>' if be else '<'
    u16 = lambda o: struct.unpack(E + 'H', d[t + o:t + o + 2])[0]; u32 = lambda o: struct.unpack(E + 'I', d[t + o:t + o + 4])[0]
    def ifd(o):
        r = {}
        for k in range(u16(o)):
            e = o + 2 + 12 * k; tag, typ = u16(e), u16(e + 2)
            r[tag] = u16(e + 8) if typ == 3 else u32(e + 8)
        nxt = u32(o + 2 + 12 * u16(o)); return r, nxt
    i0, n1 = ifd(u32(4)); ex, _ = ifd(i0[0x8769]); i1, _ = ifd(n1) if n1 else ({}, 0)
    th = (t + i1[0x201], i1[0x202]) if 0x201 in i1 else None
    return ex.get(0xA002), ex.get(0xA003), th, t

d = open(sys.argv[1], 'rb').read()
w, h = sof(d); ew, eh, th, t = exif(d)
print('main %dx%d exif %sx%s' % (w, h, ew, eh))
# screennail: the first embedded SOI with a 640x480 frame
k = 2
while True:
    k = d.find(b'\xff\xd8\xff', k)
    if k < 0: break
    s = sof(d, k)
    if s == (640, 480):
        e = d.index(b'\xff\xd9', k) + 2; open(sys.argv[1] + '.sn.jpg', 'wb').write(d[k:e]); print('screennail 640x480 at 0x%X' % k); break
    k += 3
if th:
    open(sys.argv[1] + '.th.jpg', 'wb').write(d[th[0]:th[0] + th[1]]); print('thumbnail %dx%d' % sof(d[th[0]:th[0] + th[1]]))
