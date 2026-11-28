#!/usr/bin/env python3
"""Decode and render the Pentax K-x (fw 1.03) built-in bitmap fonts.

  kx_font.py DECRYPTED_MAIN.bin OUT.png [font_index] [--raw OUT.bin]

DECRYPTED_MAIN.bin = decrypted main section (file offset 0 = CPU 0x10000000),
e.g. fw/kx103_main.bin. See notes/kx-font.md for the format.

Status: solved. The hardware block at 0x40090000 is a JPEG-DC-style
entropy decoder: Huffman code -> category k, then k magnitude bits ->
difference (JPEG EXTEND), accumulated into a predictor (left neighbour,
never reset); the output byte is the symbol-RAM LUT entry at that value.
Font 0 consumes exactly 33,801 of 33,801 stream bytes for 0x34E00 outputs;
the value stays in 0..2 -> LUT 00 (outline) / 7F (transparent) / FF (fill).
"""
import struct
import sys
import zlib

BASE = 0x10000000
FONT_TABLE = 0x1011E504        # 8 entries x 24 bytes (see notes/kx-font.md)
CELL_H = 0x1011CE28            # byte 0x30: glyph height (48 rows; drawn >>1 in one style)

# Hardware Huffman table as programmed into 0x40090000 (+0x1A+2k first codes, +0x38+2k lengths),
# also stored in ROM at 0x1011E4DE / 0x1011E4F0 (12-bit left-aligned first codes).
FIRST = [0x000, 0x800, 0xC00, 0xE00, 0xE80, 0xF00, 0xF80, 0xFC0, 0xFE0]
LENS = [1, 2, 3, 5, 5, 5, 6, 7, 7]
SYMS = [0x00, 0x7F, 0xFF] + [0x00] * 13      # symbol RAM 0x40090100.. as written by the firmware


def rd(d, a, n):
    return d[a - BASE:a - BASE + n]


def font_entries(d):
    out = []
    for i in range(8):
        src, size, comp, pa, pb, cnt, _ = struct.unpack('>IIIIIHH', rd(d, FONT_TABLE + 24 * i, 24))
        if not (BASE <= pa < BASE + len(d)):
            break
        out.append(dict(src=src, size=size, comp=comp, widthA=list(rd(d, pa, cnt)),
                        widthB=list(rd(d, pb, cnt)), count=cnt))
    return out


def zero_rle_expand(src, n):
    """Software stage (0x101B8CBC): byte b!=0 -> copy; 00 k -> k zero bytes; stop after n output bytes."""
    out = bytearray(); i = 0
    while len(out) < n and i < len(src):
        if src[i]:
            out.append(src[i]); i += 1
        else:
            out += bytes(src[i + 1]); i += 2
    return bytes(out[:n])


def huffman_dpcm(stream, nout, lut=SYMS):
    """Hardware stage (0x40090000). MSB-first bit reader.
    1. Huffman: symbol k = largest k with 12-bit lookahead >= FIRST[k]; consume LENS[k] bits.
       (Per-symbol table {left-aligned code, length}; the firmware's default when the request
       has no table is the standard JPEG DC luminance table, see notes.)
    2. Category k: read k more bits e; diff = e if top bit set else e - (2^k - 1)  (JPEG EXTEND).
    3. pred += diff (pred starts at 0, carried across rows and glyphs, never reset).
    4. out = lut[pred & 0xFF]."""
    bits = int.from_bytes(stream + b'\0' * 8, 'big')
    nbits = len(stream) * 8 + 64
    pos = 0; pred = 0; out = bytearray(); vals = bytearray()
    while len(out) < nout:
        v = (bits >> (nbits - pos - 12)) & 0xFFF
        k = 0
        for i in range(len(FIRST)):
            if v >= FIRST[i]:
                k = i
        pos += LENS[k]
        if k:
            e = (bits >> (nbits - pos - k)) & ((1 << k) - 1); pos += k
            pred += e if e >> (k - 1) else e - (1 << k) + 1
        vals.append(pred & 0xFF)
        out.append(lut[pred & 0xFF] if (pred & 0xFF) < len(lut) else 0)
    return bytes(out), bytes(vals), (pos + 7) // 8


def write_png(path, w, h, pix):
    raw = b''.join(b'\0' + bytes(pix[y * w:(y + 1) * w]) for y in range(h))
    def chunk(t, b):
        return struct.pack('>I', len(b)) + t + b + struct.pack('>I', zlib.crc32(t + b) & 0xFFFFFFFF)
    open(path, 'wb').write(b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', struct.pack('>IIBBBBB', w, h, 8, 0, 0, 0, 0))
                           + chunk(b'IDAT', zlib.compress(raw, 9)) + chunk(b'IEND', b''))


def main():
    if len(sys.argv) < 3:
        sys.exit(__doc__)
    d = open(sys.argv[1], 'rb').read()
    fi = int(sys.argv[3]) if len(sys.argv) > 3 and sys.argv[3].isdigit() else 0
    f = font_entries(d)[fi]
    H = rd(d, CELL_H, 1)[0]                                  # 48
    stream = zero_rle_expand(rd(d, f['src'], f['comp'] + 0x400), f['comp'])
    px, vals, used = huffman_dpcm(stream, f['size'])
    print('font %d: %d glyphs, out %d bytes, decoder consumed %d of %d stream bytes, value range %d..%d' %
          (fi, f['count'], f['size'], used, len(stream), min(vals), max(vals)))
    if '--raw' in sys.argv:
        open(sys.argv[sys.argv.index('--raw') + 1], 'wb').write(px)
    # layout: glyph g at sum(A[<g]) * H/2 bytes; stride A bytes; H/2 = 24 rows; B pixels visible.
    # The renderer (0x101B96DC) draws each source row twice vertically -> 48-row cell.
    A, Bw = f['widthA'], f['widthB']; offs = [0]
    for w in A:
        offs.append(offs[-1] + w * (H // 2))
    spill = sum(1 for g in range(f['count']) for y in range(H // 2) for x in range(Bw[g], A[g])
                if px[offs[g] + y * A[g] + x] != 0x7F)
    print('non-7F pixels outside visible width B:', spill)
    per, Z = 16, 2
    cw = max(A) + 4
    rows = (f['count'] + per - 1) // per
    W, Hh = per * cw * Z, rows * (H + 4) * Z
    pal = {0x00: 0, 0x7F: 100, 0xFF: 255}
    img = bytearray([60]) * (W * Hh)
    for g in range(f['count']):
        gx, gy = (g % per) * cw, (g // per) * (H + 4)
        for y in range(H):
            for x in range(Bw[g]):
                c = pal.get(px[offs[g] + (y >> 1) * A[g] + x], 180)
                for dy in range(Z):
                    p = ((gy + y) * Z + dy) * W + (gx + x) * Z
                    img[p:p + Z] = bytes([c]) * Z
    write_png(sys.argv[2], W, Hh, img)
    print('wrote', sys.argv[2], W, 'x', Hh)


if __name__ == '__main__':
    main()
