#!/usr/bin/env python3
"""Turn a scenario's shots into regression checks: insert "expect-crc lcd CRC" after every
"shot NAME" line, using the CRCs a known-good run logged ("SCENARIO shot NAME -> ...  crc lcd X").

  scenarios/bless.py FILE.scn RUN.log      # rewrites FILE.scn in place (existing expect-crc lcd lines
                                           # directly after a shot are replaced)
Only bless a run whose screenshots you have looked at."""
import re
import sys

scn, log = sys.argv[1], sys.argv[2]
crc = {m.group(1): m.group(2) for m in re.finditer(r'^SCENARIO shot (\S+) -> .*?crc lcd ([0-9A-F]{8})', open(log).read(), re.M)}
out, lines, i, n = [], open(scn).read().split('\n'), 0, 0
while i < len(lines):
    l = lines[i]
    out.append(l)
    m = re.match(r'\s*(?:at \S+\s+)?shot (\S+)', l)
    if m and m.group(1) in crc:
        while i + 1 < len(lines) and lines[i + 1].strip().startswith('expect-crc lcd'):
            i += 1
        out.append('expect-crc lcd %s' % crc[m.group(1)])
        n += 1
    i += 1
open(scn, 'w').write('\n'.join(out))
print('%s: %d checks from %s' % (scn, n, log))
