#!/usr/bin/env python3
"""a6check.py TRACE [EXPECT ...]   (test helper)

Read a -DcpucomTrace file and list every A6 the DSP sent (step, signed um) and every 48/46 the body sent.
EXPECT items are "FROM-TO:V1,V2,..": the A6 values sent with FROM <= step < TO (steps with K/M suffixes) must be
exactly V1, V2, ... in order ("FROM-TO:" = none).  Exit 1 if any expectation fails.
"""
import re, sys


def num(s):
    s = s.strip().upper()
    return int(float(s[:-1]) * 1e6) if s.endswith('M') else int(float(s[:-1]) * 1e3) if s.endswith('K') else int(s)


def frames(path):
    step = 0
    for l in open(path, errors='replace'):
        m = re.match(r'#\d+ step=(\d+)', l)
        if m:
            step = int(m.group(1))
            continue
        m = re.match(r'\s+(DSP>CPU|CPU>DSP) ([0-9A-F]{2}) [^:\[]*(?:\[\d+\])?:?\s*(.*)', l)
        if m:
            data = [int(x, 16) for x in re.findall(r'\b[0-9A-F]{2}\b', m.group(3))]
            yield step, m.group(1), m.group(2), data


def main():
    tr = list(frames(sys.argv[1]))
    a6 = []
    for step, d, c, data in tr:
        if d == 'DSP>CPU' and c == 'A6' and len(data) >= 2:
            v = data[0] << 8 | data[1]
            v = v - 0x10000 if v & 0x8000 else v
            a6.append((step, v))
            print('  %11d  A6 %+d um' % (step, v))
        elif d == 'CPU>DSP' and c in ('48', '46') and data:
            extra = ' lens %d/%d' % (data[0] & 15, data[2] << 8 | data[3]) if c == '48' and len(data) >= 4 else ''
            print('  %11d  body %s%s' % (step, c, extra))
    rc = 0
    for e in sys.argv[2:]:
        rng, vals = e.split(':')
        lo, hi = (num(x) for x in rng.split('-'))
        want = [int(v) for v in vals.split(',')] if vals else []
        got = [v for s, v in a6 if lo <= s < hi]
        ok = got == want
        rc |= not ok
        print('%s A6 in [%s): got %s, expected %s' % ('ok  ' if ok else 'FAIL', rng, got, want))
    sys.exit(rc)


if __name__ == '__main__':
    main()
