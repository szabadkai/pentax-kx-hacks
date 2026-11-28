#!/usr/bin/env python3
"""ppurom.py OUT.nes: a small NMI-driven test ROM shaped like a side-scroller's frame (our own data, no game).

Reset: wait two vblanks (BIT $2002 / BPL), palette, two nametables of tiles (a different pattern in each, so the
scroll is visible), a 4-row status bar, sprite 0 under the bar's bottom edge, JMP * with NMI on.  NMI: OAM DMA,
scroll 0 for the bar, wait for sprite 0 to clear and then to hit, then the playfield scroll; the scroll advances one
pixel per frame (Right held: 3), a ball sprite bounces, A changes its palette.  Run it with nesrun -shot.
"""
import os, struct, sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from fuzzrom import Asm


def tile(rows):
    """8 strings of '0'-'3' -> 16 bytes"""
    lo = bytes(sum(((int(c) & 1) << (7 - k)) for k, c in enumerate(r)) for r in rows)
    hi = bytes(sum(((int(c) >> 1) << (7 - k)) for k, c in enumerate(r)) for r in rows)
    return lo + hi


def chr_rom():
    t = [tile(['00000000'] * 8),
         tile(['11112222', '11112222', '11112222', '11112222', '22221111', '22221111', '22221111', '22221111']),
         tile(['33333333', '30000003', '30111103', '30122103', '30122103', '30111103', '30000003', '33333333']),
         tile(['12301230', '23012301', '30123012', '01230123', '12301230', '23012301', '30123012', '01230123']),
         tile(['33333333', '33333333', '11111111', '11111111', '33333333', '33333333', '11111111', '11111111']),
         tile(['33333333'] * 8),
         tile(['00333300', '03222230', '32211223', '32111123', '32111123', '32211223', '03222230', '00333300'])]
    c = bytearray(0x2000)
    for k, b in enumerate(t):
        c[k * 16:k * 16 + 16] = b
    return bytes(c)


PAL = [0x0F, 0x16, 0x27, 0x30, 0x0F, 0x1A, 0x2A, 0x3A, 0x0F, 0x11, 0x21, 0x31, 0x0F, 0x06, 0x17, 0x28,
       0x0F, 0x16, 0x27, 0x30, 0x0F, 0x02, 0x12, 0x22, 0x0F, 0x09, 0x19, 0x29, 0x0F, 0x05, 0x15, 0x25]


def build():
    a = Asm(0x8000)
    nl = [0]

    def lab():
        nl[0] += 1
        return 'p%d' % nl[0]

    def wait_vbl():
        t = lab()
        a.label(t)
        a.op('BIT', 'abs', 0x2002)
        a.op('BPL', 'rel', t)

    a.label('reset')
    a.op('SEI')
    a.op('CLD')
    a.op('LDX', 'imm', 0xFF)
    a.op('TXS')
    a.op('INX')
    a.op('STX', 'abs', 0x2000)
    a.op('STX', 'abs', 0x2001)
    wait_vbl()
    # clear RAM
    a.op('LDA', 'imm', 0)
    a.op('TAX')
    t = lab()
    a.label(t)
    for page in range(8):
        if page == 2:
            a.op('LDA', 'imm', 0xF8)    # OAM buffer: all sprites off screen
            a.op('STA', 'absx', 0x0200)
            a.op('LDA', 'imm', 0)
        else:
            a.op('STA', 'absx', page * 0x100)
    a.op('INX')
    a.op('BNE', 'rel', t)
    wait_vbl()
    # palette
    a.op('LDA', 'imm', 0x3F)
    a.op('STA', 'abs', 0x2006)
    a.op('LDA', 'imm', 0x00)
    a.op('STA', 'abs', 0x2006)
    a.op('LDX', 'imm', 0)
    t = lab()
    a.label(t)
    a.op('LDA', 'absx', 'paldata')
    a.op('STA', 'abs', 0x2007)
    a.op('INX')
    a.op('CPX', 'imm', 32)
    a.op('BNE', 'rel', t)
    # nametables 0 and 1: tile = f(column, row): in RAM loop counters $00 (row) $01 (col)
    for ntn, hi in ((0, 0x20), (1, 0x24)):
        a.op('LDA', 'imm', hi)
        a.op('STA', 'abs', 0x2006)
        a.op('LDA', 'imm', 0)
        a.op('STA', 'abs', 0x2006)
        a.op('LDY', 'imm', 0)              # row
        rl = lab()
        a.label(rl)
        a.op('LDX', 'imm', 0)              # col
        cl = lab()
        a.label(cl)
        a.op('CPY', 'imm', 4)
        st = lab()
        nx = lab()
        a.op('BCS', 'rel', st)
        a.op('LDA', 'imm', 4)              # status bar rows
        a.op('BNE', 'rel', nx)
        a.label(st)
        a.op('TXA')
        if ntn == 0:
            a.op('AND', 'imm', 3)          # columns: 0 1 2 3 0 1 ...
        else:
            a.op('TYA')
            a.op('AND', 'imm', 3)          # rows: 0 1 2 3 ...
        a.label(nx)
        a.op('STA', 'abs', 0x2007)
        a.op('INX')
        a.op('CPX', 'imm', 32)
        a.op('BNE', 'rel', cl)
        a.op('INY')
        a.op('CPY', 'imm', 30)
        a.op('BNE', 'rel', rl)
        # attributes: 64 bytes, palette = (index >> 1) & 3 spread
        a.op('LDX', 'imm', 0)
        al = lab()
        a.label(al)
        a.op('TXA')
        a.op('AND', 'imm', 0x03 if ntn == 0 else 0x0C)
        a.op('TAY')
        a.op('LDA', 'absy', 'attrdata')
        a.op('STA', 'abs', 0x2007)
        a.op('INX')
        a.op('CPX', 'imm', 64)
        a.op('BNE', 'rel', al)
    # sprite 0 under the bar's bottom edge, ball = sprite 1
    for k, v in enumerate((30, 5, 0x00, 120, 100, 6, 0x01, 60)):
        a.op('LDA', 'imm', v)
        a.op('STA', 'abs', 0x0200 + k)
    a.op('LDA', 'imm', 1)
    a.op('STA', 'zp', 0x12)                # ball dx
    a.op('STA', 'zp', 0x13)                # ball dy
    wait_vbl()
    a.op('LDA', 'imm', 0x80)
    a.op('STA', 'abs', 0x2000)
    a.op('LDA', 'imm', 0x1E)
    a.op('STA', 'abs', 0x2001)
    a.label('idle')
    a.op('JMP', 'abs', 'idle')

    a.label('nmi')
    a.op('PHA')
    a.op('TXA')
    a.op('PHA')
    a.op('TYA')
    a.op('PHA')
    a.op('LDA', 'imm', 0)
    a.op('STA', 'abs', 0x2003)
    a.op('LDA', 'imm', 2)
    a.op('STA', 'abs', 0x4014)
    a.op('LDA', 'abs', 0x2002)
    a.op('LDA', 'imm', 0)
    a.op('STA', 'abs', 0x2005)
    a.op('STA', 'abs', 0x2005)
    a.op('LDA', 'imm', 0x80)
    a.op('STA', 'abs', 0x2000)
    # controller
    a.op('LDA', 'imm', 1)
    a.op('STA', 'abs', 0x4016)
    a.op('LDA', 'imm', 0)
    a.op('STA', 'abs', 0x4016)
    a.op('LDX', 'imm', 8)
    t = lab()
    a.label(t)
    a.op('LDA', 'abs', 0x4016)
    a.op('LSR', 'acc')
    a.op('ROR', 'zp', 0x14)                # $14 = buttons, bit 0 = A after 8 reads... (bit 7 = Right)
    a.op('DEX')
    a.op('BNE', 'rel', t)
    # wait sprite 0 clear, then hit
    t = lab()
    a.label(t)
    a.op('BIT', 'abs', 0x2002)
    a.op('BVS', 'rel', t)
    t = lab()
    a.label(t)
    a.op('BIT', 'abs', 0x2002)
    a.op('BVC', 'rel', t)
    a.op('LDA', 'zp', 0x10)                # scroll x low
    a.op('STA', 'abs', 0x2005)
    a.op('LDA', 'imm', 0)
    a.op('STA', 'abs', 0x2005)
    a.op('LDA', 'zp', 0x11)                # nametable bit
    a.op('AND', 'imm', 1)
    a.op('ORA', 'imm', 0x80)
    a.op('STA', 'abs', 0x2000)
    # advance scroll (1, or 3 with Right)
    a.op('LDA', 'zp', 0x14)
    a.op('ASL', 'acc')                     # Right -> C
    a.op('LDA', 'imm', 0)
    a.op('ROL', 'acc')
    a.op('ASL', 'acc')
    a.op('ORA', 'imm', 1)                  # 1 or 3
    a.op('CLC')
    a.op('ADC', 'zp', 0x10)
    a.op('STA', 'zp', 0x10)
    t = lab()
    a.op('BCC', 'rel', t)
    a.op('INC', 'zp', 0x11)
    a.label(t)
    # ball
    for axis, pos, d, lo, hi in (('x', 0x0207, 0x12, 8, 240), ('y', 0x0204, 0x13, 40, 220)):
        a.op('LDA', 'abs', pos)
        a.op('CLC')
        a.op('ADC', 'zp', d)
        a.op('STA', 'abs', pos)
        a.op('CMP', 'imm', lo)
        fl = lab()
        ok = lab()
        a.op('BCC', 'rel', fl)
        a.op('CMP', 'imm', hi)
        a.op('BCC', 'rel', ok)
        a.label(fl)
        a.op('LDA', 'imm', 0)
        a.op('SEC')
        a.op('SBC', 'zp', d)
        a.op('STA', 'zp', d)
        a.label(ok)
    a.op('LDA', 'zp', 0x14)                # A (bit 0 after the reads... bit order: first read ends in bit 0)
    a.op('AND', 'imm', 0x01)
    a.op('STA', 'abs', 0x0206)
    a.op('PLA')
    a.op('TAY')
    a.op('PLA')
    a.op('TAX')
    a.op('PLA')
    a.op('RTI')
    a.label('paldata')
    for b in PAL:
        a.byte(b)
    a.label('attrdata')
    for b in (0x00, 0x55, 0xAA, 0xFF, 0xE4, 0x1B, 0x39, 0xC6, 0x00, 0x55, 0xAA, 0xFF, 0x00, 0x55, 0xAA, 0xFF):
        a.byte(b)
    code = a.build()
    prg = bytearray(0x4000)
    prg[:len(code)] = code
    struct.pack_into('<HHH', prg, 0x3FFA, a.labels['nmi'], a.labels['reset'], a.labels['nmi'])
    return b'NES\x1a' + bytes([1, 1, 1, 0]) + bytes(8) + bytes(prg) + chr_rom()


if __name__ == '__main__':
    open(sys.argv[1], 'wb').write(build())
