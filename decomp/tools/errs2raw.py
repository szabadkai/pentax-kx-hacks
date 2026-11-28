#!/usr/bin/env python3
"""errs2raw.py ASMDIR ERRFILE RAWFILE: add the source address of every assembler error line to RAWFILE."""
import re, sys
asmdir, errf, rawf = sys.argv[1:]
raw = set(open(rawf).read().split()) if __import__('os').path.exists(rawf) else set()
cache = {}
n0 = len(raw)
for l in open(errf):
    m = re.match(r'\*\*\* (\w+)\.asm\((\d+)\)', l)
    if not m: continue
    f, ln = m.group(1), int(m.group(2))
    if f not in cache: cache[f] = open('%s/%s.asm' % (asmdir, f)).read().split('\n')
    src = cache[f][ln - 1]
    a = re.search(r';\s*([0-9A-F]{8})', src)
    if a: raw.add(a.group(1))
    else: print('no address:', f, ln, src)
open(rawf, 'w').write('\n'.join(sorted(raw)) + '\n')
print('raw addresses %d (+%d)' % (len(raw), len(raw) - n0))
