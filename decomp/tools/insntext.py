#!/usr/bin/env python3
"""insntext.py MAIN_BIN STARTS OUT: objdump text for every reached instruction (from fsplit.py).

Each instruction is copied into its own 6-byte slot (padded with NOPs) so a single objdump pass
decodes it at the right boundary. Branch operands in the text are slot-relative and therefore
meaningless; fr2sft.py computes branch targets from the opcode itself.
Output lines: "ADDR LEN TEXT" (ADDR hex, LEN bytes).
"""
import re, subprocess, sys, tempfile, os

BASE, CODE_LO = 0x10000000, 0x100F0000
OBJDUMP = os.environ.get('OBJDUMP', '/opt/homebrew/opt/binutils/bin/objdump')


def ilen(op):
    if op >> 8 == 0x9B:
        return 4
    if op >> 8 == 0x9F:
        return 6 if (op & 0xF0) == 0x80 else (4 if (op & 0xF0) >= 0xC0 else 2)
    return 2


def main():
    binp, startsp, outp = sys.argv[1:4]
    img = open(binp, 'rb').read()
    starts = open(startsp, 'rb').read()
    addrs = [CODE_LO + 2 * i for i, v in enumerate(starts) if v]
    slot = bytearray()
    for a in addrs:
        o = a - BASE
        n = ilen(img[o] << 8 | img[o + 1])
        slot += img[o:o + n] + b'\x9f\xa0' * ((6 - n) // 2)
    with tempfile.TemporaryDirectory() as d:
        p = os.path.join(d, 'slots.bin')
        open(p, 'wb').write(slot)
        dis = subprocess.run([OBJDUMP, '-D', '-b', 'binary', '-m', 'fr30', '-EB', p],
                             stdout=subprocess.PIPE, text=True).stdout
    text = {}
    for l in dis.split('\n'):
        m = re.match(r'\s*([0-9a-f]+):\t([0-9a-f ]+?)\s*\t(.*)$', l)
        if m and int(m.group(1), 16) % 6 == 0:
            text[int(m.group(1), 16) // 6] = m.group(3).strip()
    with open(outp, 'w') as f:
        for i, a in enumerate(addrs):
            o = a - BASE
            f.write('%08X %d %s\n' % (a, ilen(img[o] << 8 | img[o + 1]), text.get(i, '*unknown*')))
    print('%d instructions' % len(addrs))


if __name__ == '__main__':
    main()
