#!/usr/bin/env python3
"""bincmp.py A B BASE: byte compare, print first differing addresses and the count."""
import sys
a, b, base = open(sys.argv[1], 'rb').read(), open(sys.argv[2], 'rb').read(), int(sys.argv[3], 0)
n = min(len(a), len(b)); diff = [i for i in range(n) if a[i] != b[i]]
print('sizes %d %d, differing bytes %d' % (len(a), len(b), len(diff)))
for i in diff[:20]: print('  0x%08X: rebuilt %02X original %02X' % (base + i, a[i], b[i]))
if not diff and len(a) == len(b): print('BYTE-IDENTICAL')
