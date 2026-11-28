#!/usr/bin/env python3
"""fuzzrom.py SEED OUT.nes: a random NROM test program for the recompiler.

Reset runs a main block that calls random subroutines (straight-line code with forward branches, counted loops, the
BIT-skip trick, flags returned in C, a jump engine with an inline table, RTS dispatch, a double return), then waits in
JMP *.  Run it natively and with -interp and compare the final registers and RAM (test/fuzz.sh).
"""
import random, struct, sys, os
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'tools'))
import recomp

CODE = {(n, m): c for c, (n, m) in recomp.OPS.items()}


class Asm:
    def __init__(self, org):
        self.org, self.items, self.labels = org, [], {}

    def op(self, n, m='imp', arg=None):
        self.items.append(('op', n, m, arg))

    def label(self, name):
        self.items.append(('label', name))

    def byte(self, *b):
        for x in b:
            self.items.append(('byte', x))

    def word(self, w):
        self.items.append(('word', w))

    def build(self):
        for pas in (0, 1):
            pc, out = self.org, bytearray()
            for it in self.items:
                if it[0] == 'label':
                    self.labels[it[1]] = pc
                elif it[0] == 'byte':
                    out.append(it[1])
                    pc += 1
                elif it[0] == 'word':
                    w = self.labels.get(it[1], 0) if isinstance(it[1], str) else it[1]
                    out += struct.pack('<H', w)
                    pc += 2
                else:
                    _, n, m, arg = it
                    out.append(CODE[(n, m)])
                    if isinstance(arg, str):
                        arg = self.labels.get(arg, pc) if pas else pc
                    size = recomp.MODES[m]
                    if m == 'rel':
                        d = arg - (pc + 2)
                        if pas and not -128 <= d <= 127:
                            raise ValueError('branch range')
                        out.append(d & 0xFF)
                    elif size == 2:
                        out.append(arg & 0xFF)
                    elif size == 3:
                        out += struct.pack('<H', arg & 0xFFFF)
                    pc += size
        return bytes(out)


def gen(seed):
    R = random.Random(seed)
    a = Asm(0x8000)
    nl = [0]

    def lab():
        nl[0] += 1
        return 'l%d' % nl[0]

    def rnd_zp():
        return R.randrange(0x10, 0xE0)

    def rnd_abs():
        return R.randrange(0x0300, 0x0700)

    def unit():
        """a stack-balanced instruction group"""
        k = R.randrange(24)
        if k < 5:
            n = R.choice(['LDA', 'LDX', 'LDY', 'ADC', 'SBC', 'AND', 'ORA', 'EOR', 'CMP', 'CPX', 'CPY', 'BIT'])
            modes = [m for (nn, m) in CODE if nn == n]
            m = R.choice(modes)
            if m == 'indx':
                a.op('LDX', 'imm', 2 * R.randrange(8))
                a.op(n, m, 0xE0)
            elif m == 'indy':
                a.op(n, m, R.choice([0xF0, 0xF2]))
            elif m in ('absx', 'absy'):
                a.op(n, m, R.choice([rnd_abs() & 0xFF00, 0x8800]))
            elif m == 'abs':
                a.op(n, m, R.choice([rnd_abs(), 0x8800 + R.randrange(256)]))
            elif m in ('zp', 'zpx', 'zpy'):
                a.op(n, m, rnd_zp())
            else:
                a.op(n, m, R.randrange(256))
        elif k < 8:
            n = R.choice(['STA', 'STX', 'STY'])
            m = R.choice([m for (nn, m) in CODE if nn == n])
            if m == 'indx':
                a.op('LDX', 'imm', 2 * R.randrange(8))
                a.op(n, m, 0xE0)
            elif m == 'indy':
                a.op(n, m, 0xF0)
            elif m in ('absx', 'absy'):
                a.op(n, m, rnd_abs() & 0xFF00)
            elif m == 'abs':
                a.op(n, m, rnd_abs())
            else:
                a.op(n, m, rnd_zp())
        elif k < 10:
            n = R.choice(['ASL', 'LSR', 'ROL', 'ROR', 'INC', 'DEC'])
            m = R.choice([m for (nn, m) in CODE if nn == n])
            if m == 'acc':
                a.op(n, m)
            elif m == 'absx':
                a.op(n, m, rnd_abs() & 0xFF00)
            elif m == 'abs':
                a.op(n, m, rnd_abs())
            else:
                a.op(n, m, rnd_zp())
        elif k < 13:
            a.op(R.choice(['INX', 'INY', 'DEX', 'DEY', 'TAX', 'TAY', 'TXA', 'TYA', 'TSX', 'CLC', 'SEC', 'CLV', 'NOP']))
        elif k == 13:
            a.op('PHA')
            for _ in range(R.randrange(3)):
                unit_simple()
            a.op('PLA')
        elif k == 14:
            a.op('PHP')
            for _ in range(R.randrange(3)):
                unit_simple()
            a.op('PLP')
        elif k < 18:
            # forward branch over 1-3 units
            br = R.choice(['BPL', 'BMI', 'BVC', 'BVS', 'BCC', 'BCS', 'BNE', 'BEQ'])
            t = lab()
            a.op(br, 'rel', t)
            for _ in range(R.randint(1, 3)):
                unit_simple()
            a.label(t)
        elif k == 18:
            # BIT skip trick
            t = lab()
            a.op(R.choice(['BCC', 'BCS', 'BNE', 'BEQ']), 'rel', t)
            a.op('LDA', 'imm', R.randrange(256))
            a.byte(0x2C)
            a.label(t)
            a.op('LDX', 'imm', R.randrange(3, 7))
        elif k == 19:
            # counted loop on $0F
            t = lab()
            a.op('LDA', 'imm', R.randint(1, 5))
            a.op('STA', 'zp', 0x0F)
            a.label(t)
            for _ in range(R.randint(1, 3)):
                unit_simple()
            a.op('DEC', 'zp', 0x0F)
            a.op('BNE', 'rel', t)
        else:
            unit_simple()

    def unit_simple():
        k = R.randrange(4)
        if k == 0:
            a.op(R.choice(['LDA', 'ADC', 'SBC', 'EOR', 'CMP']), 'zp', rnd_zp())
        elif k == 1:
            a.op(R.choice(['STA', 'STX', 'STY']), 'zp', rnd_zp())
        elif k == 2:
            a.op(R.choice(['ROL', 'ROR', 'ASL', 'LSR']), 'acc')
        else:
            a.op(R.choice(['INX', 'DEY', 'TAY', 'TXA', 'SEC', 'CLC']))

    nsub = 8
    # reset
    a.label('reset')
    a.op('SEI')
    a.op('LDX', 'imm', 0xFF)
    a.op('TXS')
    for k in range(8):                       # ($E0,X) pointers -> $0400 + k
        a.op('LDA', 'imm', k)
        a.op('STA', 'zp', 0xE0 + 2 * k)
        a.op('LDA', 'imm', 0x04)
        a.op('STA', 'zp', 0xE1 + 2 * k)
    for zp, w in ((0xF0, 0x0500), (0xF2, 0x8800)):
        a.op('LDA', 'imm', w & 0xFF)
        a.op('STA', 'zp', zp)
        a.op('LDA', 'imm', w >> 8)
        a.op('STA', 'zp', zp + 1)
    a.op('LDA', 'imm', R.randrange(256))
    for _ in range(R.randint(10, 25)):
        r = R.randrange(10)
        if r < 5:
            a.op('JSR', 'abs', 'sub%d' % R.randrange(nsub))
        elif r == 5:
            a.op('JSR', 'abs', 'dispatch')
        elif r == 6:
            a.op('JSR', 'abs', 'retc')
            t = lab()
            a.op('BCS', 'rel', t)
            a.op('INC', 'zp', 0x20)
            a.label(t)
        elif r == 7:
            a.op('JSR', 'abs', 'rtsdisp')
        elif r == 8:
            a.op('JSR', 'abs', 'outer' if R.random() < 0.5 else 'backsub')
        else:
            unit()
    a.label('idle')
    a.op('JMP', 'abs', 'idle')
    # subroutines
    for s in range(nsub):
        a.label('sub%d' % s)
        for _ in range(R.randint(3, 20)):
            unit()
        if R.random() < 0.3 and s + 1 < nsub:
            a.op('JSR', 'abs', 'sub%d' % (s + 1))
        if R.random() < 0.2 and s + 1 < nsub:
            a.op('JMP', 'abs', 'sub%d' % (s + 1))   # tail call
        else:
            a.op('RTS')
    # a loop whose body lies below the subroutine's entry
    a.label('backbody')
    a.op('INC', 'zp', 0x24)
    unit_simple()
    a.op('JMP', 'abs', 'backloop')
    a.label('backsub')
    a.op('LDA', 'imm', 3)
    a.op('STA', 'zp', 0x0E)
    a.label('backloop')
    a.op('DEC', 'zp', 0x0E)
    a.op('BNE', 'rel', 'backjmp')
    a.op('RTS')
    a.label('backjmp')
    a.op('LDA', 'zp', 0x0E)
    a.op('CMP', 'imm', 2)
    a.op('BEQ', 'rel', 'backbody2')
    a.op('JMP', 'abs', 'backloop')
    a.label('backbody2')
    a.op('JMP', 'abs', 'backbody')
    # flag in C
    a.label('retc')
    a.op('LDA', 'zp', rnd_zp())
    a.op('CMP', 'imm', 0x80)
    a.op('RTS')
    # jump engine (pulls its return address, table follows the JSR)
    a.label('dispatch')
    a.op('LDA', 'zp', rnd_zp())
    a.op('AND', 'imm', 3)
    a.op('JSR', 'abs', 'engine')
    for k in range(4):
        a.word('tgt%d' % k)
    for k in range(4):
        a.label('tgt%d' % k)
        for _ in range(R.randint(1, 6)):
            unit()
        a.op('RTS')
    a.label('engine')
    a.op('ASL', 'acc')
    a.op('TAY')
    a.op('PLA')
    a.op('STA', 'zp', 0x04)
    a.op('PLA')
    a.op('STA', 'zp', 0x05)
    a.op('INY')
    a.op('LDA', 'indy', 0x04)
    a.op('STA', 'zp', 0x06)
    a.op('INY')
    a.op('LDA', 'indy', 0x04)
    a.op('STA', 'zp', 0x07)
    a.op('JMP', 'ind', 0x06)
    # RTS dispatch: push target-1, RTS
    a.label('rtsdisp')
    a.op('LDA', 'imm', 0)
    rts_hi = len(a.items) - 1
    a.op('PHA')
    a.op('LDA', 'imm', 0)
    rts_lo = len(a.items) - 1
    a.op('PHA')
    a.op('RTS')
    # double return: inner drops outer's frame
    a.label('outer')
    a.op('INC', 'zp', 0x21)
    a.op('JSR', 'abs', 'inner')
    a.op('INC', 'zp', 0x22)                  # skipped
    a.op('RTS')
    a.label('inner')
    a.op('INC', 'zp', 0x23)
    a.op('PLA')
    a.op('PLA')
    a.op('RTS')
    a.label('nmi')
    a.op('RTI')
    a.build()
    t = a.labels['tgt2'] - 1
    a.items[rts_hi] = ('op', 'LDA', 'imm', t >> 8)
    a.items[rts_lo] = ('op', 'LDA', 'imm', t & 0xFF)
    code = a.build()
    prg = bytearray(R.randrange(256) for _ in range(0x8000))
    prg[:len(code)] = code
    assert len(code) < 0x800
    for k in range(256):
        prg[0x800 + k] = R.randrange(256)
    struct.pack_into('<HHH', prg, 0x7FFA, a.labels['nmi'], a.labels['reset'], a.labels['nmi'])
    hdr = b'NES\x1a' + bytes([2, 1, 1, 0]) + bytes(8)
    return hdr + bytes(prg) + bytes(0x2000)


if __name__ == '__main__':
    open(sys.argv[2], 'wb').write(gen(int(sys.argv[1])))
