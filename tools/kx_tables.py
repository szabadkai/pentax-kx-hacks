#!/usr/bin/env python3
"""Dump the image tables identified in decrypted K-x 1.03 firmware.

  kx_tables.py DECRYPTED.bin [--csv OUTDIR]

DECRYPTED.bin comes from `kx_fw.py decrypt`. Addresses are CPU addresses
(file offset + 0x10000000). See notes/kx-fw-tables.md for how each was found.
"""
import os
import struct
import sys

BASE = 0x10000000

# Cross-process per-channel tone curves (u8 x 256), the three the recipes permute.
XP_CURVES = {'X': 0x1064BED4, 'Y': 0x1064BFD4, 'Z': 0x1064C0D4}

# Preset recipe slots written by the constructor at 0x1054B7B2.
# bytes = [Matrix, Saturation, Hue, Hue2, Contrast, Sharpness]; curves = (R, G, B).
# Decoded by hand from the immediates; kept here so a patch tool can diff against it.
XP_PRESETS = {
    0x24: ([5, 4, 4, 8, 1, 2], ('Z', 'Y', 'X')),
    0x3C: ([4, 4, 4, 4, 4, 4], ('Y', 'X', 'Z')),
    0x54: ([0, 4, 4, 4, 4, 3], ('X', 'Z', 'Y')),
    0x6C: ([5, 0, 0, 8, 7, 2], ('X', 'Z', 'Y')),
    0x84: ([3, 7, 7, 5, 8, 3], ('X', 'Y', 'Z')),
    0x9C: ([5, 8, 8, 6, 0, 6], ('X', 'Y', 'Z')),  # mode 1
    0xB4: ([5, 4, 4, 8, 1, 2], ('Z', 'Y', 'X')),  # mode 2
    0xCC: ([5, 5, 2, 5, 3, 3], ('Z', 'X', 'Y')),  # mode 3
}

# Random-mode channel permutation jump table (7 x u32 code pointers).
XP_PERM_JUMPTABLE = 0x1064C290

# Colour matrices: 3x3 s16 BE, 8192 = 1.0. Look matrix per "Matrics" index
# (descriptor [4] filled by 0x104E869C; selector 0x103C41FE).
LOOK_MATRICES = {0: 0x10621B5C, 1: 0x10621B6E, 2: 0x10621B80, 3: 0x10621B92,
                 4: 0x10621BA4, 5: 0x10621BDA, 6: 0x10621BB6}
BASE_CAM_MATRIX = 0x10621B38
SAT_LADDER = [0x10621BEC + 0x12 * i for i in range(9)]  # saturation -4..+4

# Retro digital filter curves.
RETRO_U16 = [0x106428AC, 0x106429AC]          # u16 x 128
RETRO_U8 = [0x10642BAC, 0x10642CAC, 0x10642DAC]  # u8 x 256

# HDR combine curves (u8 x 256).
HDR_U8 = [0x1064608C + 0x100 * i for i in range(7)]

# WB-gain-dependent highlight roll-off, 9 x (u16 x 4096, 12-bit), selected at 0x103C4C02.
HL_ROLLOFF = [0x1062D542 + 0x2000 * i for i in range(9)]

# Four 80-knot base curves (u16, 0..4095) and the 26-entry pointer table that selects them.
BASE80 = {'A': 0x1062B2C2, 'B': 0x1062B362, 'C': 0x1062B402, 'D': 0x1062B4A2}
BASE80_PTRS = 0x105E5414


def u8(d, a, n=256):
    return list(d[a - BASE:a - BASE + n])


def u16(d, a, n):
    return list(struct.unpack_from('>%dH' % n, d, a - BASE))


def main():
    if len(sys.argv) < 2:
        sys.exit(__doc__)
    d = open(sys.argv[1], 'rb').read()
    if d[0x24:0x2D] != b'Copyright' or b'Version 1.03' not in d[:0x80]:
        sys.exit('expected decrypted K-x 1.03 image')

    print('Cross-process curves (every 32nd sample):')
    curves = {k: u8(d, a) for k, a in XP_CURVES.items()}
    for k, c in curves.items():
        print('  %s @0x%08x  %s' % (k, XP_CURVES[k], c[::32] + [c[255]]))

    print('Random-mode permutation jump table @0x%08x:' % XP_PERM_JUMPTABLE)
    print('  ', [hex(x) for x in struct.unpack_from('>7I', d, XP_PERM_JUMPTABLE - BASE)])

    print('Preset recipes [Mtx Sat Hue Hue2 Con Shp] (R,G,B curves):')
    for off, (p, rgb) in XP_PRESETS.items():
        print('  obj+0x%02X  %s  %s' % (off, p, rgb))

    def mat(a):
        m = struct.unpack_from('>9h', d, a - BASE)
        return ' / '.join(' '.join('%6.3f' % (v / 8192) for v in m[r * 3:r * 3 + 3]) for r in range(3))

    print('Base camera matrix @0x%08x:  %s' % (BASE_CAM_MATRIX, mat(BASE_CAM_MATRIX)))
    print('Look matrices by Matrix index:')
    for i, a in LOOK_MATRICES.items():
        print('  %d @0x%08x  %s' % (i, a, mat(a)))
    print('Saturation ladder -4..+4:')
    for i, a in enumerate(SAT_LADDER):
        print('  %+d @0x%08x  %s' % (i - 4, a, mat(a)))

    lab = {v: k for k, v in BASE80.items()}
    ptrs = struct.unpack_from('>26I', d, BASE80_PTRS - BASE)
    print('Base-80 curve selector @0x%08x: %s' % (BASE80_PTRS, ''.join(lab.get(p, '?') for p in ptrs)))

    if '--csv' in sys.argv:
        out = sys.argv[sys.argv.index('--csv') + 1]
        os.makedirs(out, exist_ok=True)
        with open(os.path.join(out, 'xp_curves.csv'), 'w') as f:
            f.write('in,X,Y,Z\n')
            for i in range(256):
                f.write('%d,%d,%d,%d\n' % (i, curves['X'][i], curves['Y'][i], curves['Z'][i]))
        with open(os.path.join(out, 'retro_curves.csv'), 'w') as f:
            cs = [u8(d, a) for a in RETRO_U8]
            f.write('in,' + ','.join('r%d' % i for i in range(len(cs))) + '\n')
            for i in range(256):
                f.write('%d,%s\n' % (i, ','.join(str(c[i]) for c in cs)))
        with open(os.path.join(out, 'hl_rolloff.csv'), 'w') as f:
            cs = [u16(d, a, 4096) for a in HL_ROLLOFF]
            f.write('in,' + ','.join('c%d' % i for i in range(9)) + '\n')
            for i in range(0, 4096, 16):
                f.write('%d,%s\n' % (i, ','.join(str(c[i]) for c in cs)))
        print('CSV written to', out)


if __name__ == '__main__':
    main()
