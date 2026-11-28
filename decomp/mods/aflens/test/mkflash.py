#!/usr/bin/env python3
"""mkflash.py IN OUT [param2=N] [KIND/LENSNO=UM ...]   (test helper; simulator flash images only)

Write a 64 KB simulator flash image (-Dflash) with the camera-log store (sector 1, 0x10002000) set the way
the aflens mod stores it: word 2 = param[2] (PINT OFFSET, um), word 20 = header 'A' 'F' 01 xsum,
words 21..28 = kind<<24 | lensNo<<8 | (u8)(um/10), in the order given (first = most recently adjusted).
`dump IN` prints the store and the decoded table.
"""
import struct, sys

S1 = 0x2000


def word(img, n):
    return struct.unpack('>I', img[S1 + 4 + 4 * n:S1 + 8 + 4 * n])[0]


def put(img, n, v):
    img[S1 + 4 + 4 * n:S1 + 8 + 4 * n] = struct.pack('>I', v & 0xFFFFFFFF)


def xsum(ws):
    x = 0x5A
    for w in ws:
        for b in struct.pack('>I', w):
            x ^= b
    return x


def dump(img):
    print('sector 1 header %08X trailer %08X' % (struct.unpack('>I', img[S1:S1 + 4])[0], struct.unpack('>I', img[S1 + 0x8C:S1 + 0x90])[0]))
    print('param[2] = %d' % struct.unpack('>i', struct.pack('>I', word(img, 2)))[0])
    ws = [word(img, 21 + i) for i in range(8)]
    h = word(img, 20)
    ok = (h & 0xFFFFFF00) == 0x41460100 and (h & 0xFF) == xsum(ws)
    print('table header %08X (%s)' % (h, 'valid' if ok else 'INVALID'))
    for i, w in enumerate(ws):
        if w:
            st = struct.unpack('b', bytes([w & 0xFF]))[0]
            print('  slot %d: lens %d/%d  %+d um' % (i, w >> 24, (w >> 8) & 0xFFFF, st * 10))


def main():
    if sys.argv[1] == 'dump':
        dump(bytearray(open(sys.argv[2], 'rb').read()))
        return
    img = bytearray(open(sys.argv[1], 'rb').read())
    assert len(img) == 0x10000
    ws = []
    for a in sys.argv[3:]:
        k, v = a.split('=')
        if k == 'param2':
            put(img, 2, int(v))
            continue
        kind, no = (int(x, 0) for x in k.split('/'))
        um = int(v)
        assert um % 10 == 0 and -200 <= um <= 200
        ws.append(kind << 24 | no << 8 | ((um // 10) & 0xFF))
    if ws:
        ws = (ws + [0] * 8)[:8]
        for i, w in enumerate(ws):
            put(img, 21 + i, w)
        put(img, 20, 0x41460100 | xsum(ws))
    open(sys.argv[2], 'wb').write(img)
    dump(img)


if __name__ == '__main__':
    main()
