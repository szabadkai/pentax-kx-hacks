#!/usr/bin/env python3
"""infersyms.py NAME [--write]: propose addresses for a C file's external symbols from the firmware.

Reads build/c/NAME.lst (assembled with a source listing), finds every import relocation ('I' flag)
on an LDI:32, and reads the 32-bit value the firmware has at that spot. If a symbol is seen several
times the values must agree. --write appends new symbols to symbols.txt.
Only meaningful when the function already matches instruction for instruction.
"""
import os, re, sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
BASE = 0x10000000


def main():
    name = sys.argv[1]
    img = open(os.path.join(ROOT, 'fw', 'kx103_main.bin'), 'rb').read()
    cands = [os.path.join(ROOT, 'build', d, name + '.lst') for d in ('m/' + name, 'c')]
    cands = [c for c in cands if os.path.exists(c)]
    lst = open(max(cands, key=os.path.getmtime), errors='replace').read().split('\n')   # newest: match or full build
    fsec = re.search(r'\.section\s+F_([0-9A-F]{8})', '\n'.join(lst))
    base = int(fsec.group(1), 16)
    found, pending = {}, None
    for l in lst:
        src = l[50:] if len(l) > 50 else ''
        mac = re.search(r'\b(CALL32|BRA32|B[A-Z]+32)(:D)?\s+(\w+)', src)
        if mac:
            pending = mac.group(3)                         # macro: the LDI:32 comes on the next lines
        m = re.match(r'^F_ ([0-9A-F]{8}) (9F8[0-9A-F])([0-9A-F]{8})\s+I', l)
        if not m:
            continue
        own = re.search(r'LDI:32\s+#(\w+)', src)
        sym = own.group(1) if own else pending
        pending = None
        if not sym or not sym.startswith('_') or '__L' in sym:
            continue                                       # compiler-local / function-static: pinned by "@fw ram" 
        a = base + int(m.group(1), 16)
        val = int.from_bytes(img[a - BASE + 2:a - BASE + 6], 'big')
        found.setdefault(sym, set()).add(val)
    syms_path = os.path.join(ROOT, 'symbols.txt')
    have = {}
    if os.path.exists(syms_path):
        for l in open(syms_path):
            f = l.split('#')[0].split()
            if len(f) >= 2:
                have[f[0]] = int(f[1], 0)
    new = []
    for s, vals in sorted(found.items()):
        if len(vals) != 1:
            print('%-40s CONFLICT %s' % (s, ' '.join('0x%08X' % v for v in vals))); continue
        v = vals.pop()
        state = 'have' if have.get(s) == v else ('DIFFERS from 0x%08X' % have[s] if s in have else 'new')
        print('%-40s 0x%08X  %s' % (s, v, state))
        if s not in have:
            new.append((s, v))
    if '--write' in sys.argv and new:
        with open(syms_path, 'a') as f:
            for s, v in new:
                f.write('%s 0x%08X  # inferred from %s\n' % (s, v, name))
        print('wrote %d symbols' % len(new))


if __name__ == '__main__':
    main()
