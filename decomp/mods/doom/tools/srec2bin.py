#!/usr/bin/env python3
"""srec2bin.py SREC BASE SIZE OUT: S-record file to a flat binary (unwritten bytes stay 0x00 and are reported)."""
import sys
src, base, size, out = sys.argv[1], int(sys.argv[2], 0), int(sys.argv[3], 0), sys.argv[4]
buf = bytearray(size); seen = bytearray(size)
for l in open(src):
    l = l.strip()
    if not l.startswith('S') or l[1] not in '123': continue
    al = {'1': 2, '2': 3, '3': 4}[l[1]]
    n = int(l[2:4], 16); a = int(l[4:4 + 2 * al], 16)
    d = bytes.fromhex(l[4 + 2 * al:2 + 2 * (n + 1) - 2])
    o = a - base
    if o < 0 or o + len(d) > size: print('out of range record at 0x%X' % a); continue
    buf[o:o + len(d)] = d; seen[o:o + len(d)] = b'\1' * len(d)
missing = size - sum(seen)
open(out, 'wb').write(buf)
print('wrote %s, bytes not covered by records: %d' % (out, missing))
