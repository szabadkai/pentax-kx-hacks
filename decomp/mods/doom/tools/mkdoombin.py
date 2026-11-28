#!/usr/bin/env python3
"""mkdoombin.py OUTDIR: two links of the same objects (a.bin/a.map at base A, b.bin/b.map at base B) -> OUTDIR/DOOM.BIN.

Softune has no position-independent code, so the image is relocated by the loader: every 32-bit word that differs
between the two links by exactly B - A (LDI:32 immediates, pointer tables, ...) is an address and gets the load
address - A added.  Words may be halfword-aligned (LDI:32's immediate follows a 16-bit opcode).  Every differing byte
must belong to such a word, or the build stops.

DOOM.BIN = 64-byte header | image (CODE, CONST, INIT as linked at A; DATA = bss is not stored) | relocations.
Header (big-endian words): 'KXDM', 1 (format), 2 (app API version needed), image bytes, image + bss bytes, entry
offset, reloc count, reloc bytes, link base A, checksum (32-bit sum of the big-endian words after the header, the last
one zero-padded), 0 x 6.
Relocations: offsets from the image start in halfwords as deltas, one 16-bit value each; 0 = escape, followed by the
absolute halfword offset as two 16-bit values (high, low).
"""
import re, struct, sys, os, hashlib

out = sys.argv[1]


def sections(mapf):
    t = open(mapf, errors='replace').read()
    secs = {}
    for m in re.finditer(r'^([0-9A-F]{8})-([0-9A-F]{8})\s+([0-9A-F]{8})\s+(\w+)\s+\w\s+\S+\s+\w+\s+\w+\s+(\w+)\s*$', t, re.M):
        secs[m.group(5)] = (int(m.group(1), 16), int(m.group(2), 16) + 1)
    syms = {m.group(2): int(m.group(1), 16) for m in re.finditer(r'^ ([0-9A-F]{8})\(ABS\)\s+Addr\.\s+\S+\s+@?(\w+)', t, re.M)}
    return secs, syms


sa, syma = sections(os.path.join(out, 'a.map'))
sb, symb = sections(os.path.join(out, 'b.map'))
A = min(s for s, e in sa.values())
B = min(s for s, e in sb.values())
delta = (B - A) & 0xFFFFFFFF
assert (delta >> 16) not in (0, 0xFFFF), 'pick bases whose difference has a non-trivial high halfword'
for k in sa:
    assert sa[k][0] - A == sb[k][0] - B and sa[k][1] - sa[k][0] == sb[k][1] - sb[k][0], 'layouts differ: ' + k
init_end = max(e for k, (s, e) in sa.items() if k != 'DATA') - A
total = max(e for s, e in sa.values()) - A
if 'DATA' in sa:
    assert sa['DATA'][0] - A >= init_end, 'bss (DATA) must be the last section'
entry = syma['_kxdoom_main'] - A
assert symb['_kxdoom_main'] - B == entry

a = open(os.path.join(out, 'a.bin'), 'rb').read()
b = open(os.path.join(out, 'b.bin'), 'rb').read()
img_a, img_b = a[:init_end], b[:init_end]
assert a[init_end:total] == bytes(total - init_end) and b[init_end:total] == bytes(total - init_end), 'bytes beyond INIT'

rel = []
o = 0
while o < init_end - 1:
    if img_a[o:o + 2] == img_b[o:o + 2]:
        o += 2
        continue
    va = struct.unpack('>I', img_a[o:o + 4])[0]
    vb = struct.unpack('>I', img_b[o:o + 4])[0]
    if (vb - va) & 0xFFFFFFFF != delta:
        sys.exit('difference at image offset 0x%X (0x%08X vs 0x%08X) is not an address: not relocatable' % (o, va, vb))
    if not (A <= va < A + total + 0x100):
        print('warning: relocated word at 0x%X = 0x%08X points outside the image' % (o, va))
    rel.append(o)
    o += 4
assert init_end % 4 == 0, "image size must be a multiple of 4 (checksum words)"

enc = bytearray()
prev = 0
for r in rel:
    d = (r - prev) // 2
    if 0 < d < 0x10000:
        enc += struct.pack('>H', d)
    else:
        enc += struct.pack('>HHH', 0, (r // 2) >> 16, (r // 2) & 0xFFFF)
    prev = r
img_a = bytearray(img_a)
if '_kx_self' in syma:   # kx_cache.c's stage 1 needs the layout: magic, own offset, image, image + bss, reloc bytes/count
    so = syma['_kx_self'] - A
    assert 0 <= so <= init_end - 24 and img_a[so:so + 4] == b'KXSL', 'kx_self not found in the image'
    assert not any(so <= r < so + 24 for r in rel), 'kx_self must not contain addresses'
    img_a[so:so + 24] = struct.pack('>4s5I', b'KXSL', so, init_end, total, len(enc), len(rel))
body = img_a + enc
pad = body + bytes(-len(body) % 4)
csum = sum(struct.unpack('>%dI' % (len(pad) // 4), pad)) & 0xFFFFFFFF
hdr = struct.pack('>4s9I6I', b'KXDM', 1, 2, init_end, total, entry, len(rel), len(enc), A, csum, *([0] * 6))
assert len(hdr) == 64
data = hdr + body
open(os.path.join(out, 'DOOM.BIN'), 'wb').write(data)
for k in ('CODE_4', 'CODE', 'CONST', 'INIT', 'DATA'):
    if k in sa:
        print('%-6s 0x%06X bytes' % (k, sa[k][1] - sa[k][0]))
print('image 0x%X bytes (+ bss 0x%X = 0x%X in RAM), entry +0x%X, %d relocations (%d bytes)' % (
    init_end, total - init_end, total, entry, len(rel), len(enc)))
print('DOOM.BIN %d bytes, SHA-1 %s' % (len(data), hashlib.sha1(data).hexdigest()))
