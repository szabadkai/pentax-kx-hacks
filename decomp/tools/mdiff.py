#!/usr/bin/env python3
"""mdiff.py OURS_BIN ADDR: instruction diff of a linked function against the firmware.

The firmware side is the whole function at ADDR (size from analysis/functions.txt), so a size
difference shows up as extra or missing instructions. Both sides are disassembled with objdump at
the same address, so branch targets and absolute operands compare directly.
"""
import os, subprocess, sys, tempfile, difflib, re

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OBJDUMP = os.environ.get('OBJDUMP', '/opt/homebrew/opt/binutils/bin/objdump')
BASE = 0x10000000


def dis(data, addr):
    with tempfile.NamedTemporaryFile(suffix='.bin', delete=False) as f:
        f.write(data); p = f.name
    out = subprocess.run([OBJDUMP, '-D', '-b', 'binary', '-m', 'fr30', '-EB', '--adjust-vma=0x%X' % addr, p],
                         stdout=subprocess.PIPE, text=True).stdout
    os.unlink(p)
    rows, last = [], None
    for l in out.split('\n'):
        m = re.match(r'\s*([0-9a-f]+):\t([0-9a-f ]+?)\s*(\t(.*))?$', l)
        if not m:
            continue
        if not (m.group(4) or '').strip():
            if rows:
                rows[-1][1] += ' ' + m.group(2).strip()
            continue
        rows.append([int(m.group(1), 16), m.group(2).strip(), m.group(4).strip()])
    return rows


def main():
    ours_p, addr = sys.argv[1], int(sys.argv[2], 0)
    ours = open(ours_p, 'rb').read()
    img = open(os.path.join(ROOT, '..', 'fw', 'kx103_main.bin'), 'rb').read()
    fsize = None
    for l in open(os.path.join(ROOT, 'analysis', 'functions.txt')):
        p = l.split()
        if int(p[0], 16) == addr:
            fsize = int(p[2]); break
    fsize = max(fsize or 0, len(ours))         # a file may cover several consecutive functions
    fw = img[addr - BASE:addr - BASE + fsize]
    a, b = dis(fw, addr), dis(ours, addr)
    ta, tb = [r[2] for r in a], [r[2] for r in b]
    same = ours == fw
    print('firmware %d bytes / %d insns, ours %d bytes / %d insns: %s' % (
        len(fw), len(a), len(ours), len(b), 'BYTE MATCH' if same else 'differs'))
    if same:
        return
    sm = difflib.SequenceMatcher(None, ta, tb, autojunk=False)
    print('instruction similarity %.1f%%' % (100 * sm.ratio()))
    for tag, i1, i2, j1, j2 in sm.get_opcodes():
        if tag == 'equal':
            for k in range(i1, i2):
                if i2 - i1 <= 6 or k < i1 + 2 or k >= i2 - 2:
                    print('   %08X  %-34s %s' % (a[k][0], ta[k], ta[k]))
                elif k == i1 + 2:
                    print('   ...       (%d equal)' % (i2 - i1 - 4))
            continue
        n = max(i2 - i1, j2 - j1)
        for k in range(n):
            x = ta[i1 + k] if i1 + k < i2 else ''
            y = tb[j1 + k] if j1 + k < j2 else ''
            ad = a[i1 + k][0] if i1 + k < i2 else (b[j1 + k][0] if j1 + k < j2 else 0)
            print(' ! %08X  %-34s %s' % (ad, x, y))


if __name__ == '__main__':
    main()
