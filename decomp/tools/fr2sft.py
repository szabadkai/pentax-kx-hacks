#!/usr/bin/env python3
"""fr2sft.py: turn the K-x main image into Softune FR assembler source that rebuilds it byte for byte.

usage: fr2sft.py MAIN_BIN INSNS FUNCTIONS OUTDIR [--raw RAWLIST] [--holes HOLES]

MAIN_BIN   decrypted main section (0xA00000 bytes, loaded at 0x10000000)
INSNS      insntext.py output: every instruction reached by fsplit.py ("ADDR LEN TEXT")
FUNCTIONS  fsplit.py output ("START END SIZE SOURCES FLAGS")
OUTDIR     gets one .asm per module plus layout.txt ("SECTION 0xADDR" lines for the linker)
--raw      hex addresses whose instruction must be emitted as raw .DATA.H (assembler rejects it)
--holes    "0xSTART 0xSIZE" lines: ranges supplied by compiled C (not emitted here)

In the code range, reached instructions become Softune instructions where the conversion round-
trips; everything else (unreached bytes, unconvertible forms) is raw .DATA.H, so the output always
reassembles to the original bytes. Each function gets a header comment "; ==== fn_ADDR ...".
Branch targets inside the same module get labels L_ADDR; branches leaving the module are raw.
Modules break at holes and at the first function start past each 256 KB step.
"""
import re, sys, os, bisect

BASE = 0x10000000
CODE_LO, CODE_HI = 0x100F0000, 0x10580000
CHUNK = 0x40000

IMM_OPS = {'ldi:8', 'ldi:20', 'ldi:32', 'addn', 'add', 'cmp', 'lsl', 'lsr', 'asr', 'lsl2', 'lsr2',
           'asr2', 'add2', 'addn2', 'cmp2', 'enter', 'addsp', 'int', 'andccr', 'orccr', 'stilm'}
BIT_OPS = {'bandl', 'bandh', 'borl', 'borh', 'beorl', 'beorh', 'btstl', 'btsth'}
RAW_OPS = {'copop', 'copld', 'copst', 'copsv', 'ldres', 'stres', '*unknown*', '(bad)'}
BCC = ['BRA', 'BNO', 'BEQ', 'BNE', 'BC', 'BNC', 'BN', 'BP', 'BV', 'BNV', 'BLT', 'BGE', 'BLE', 'BGT', 'BLS', 'BHI']


def conv_operand(op, a):
    """objdump operand list -> Softune operand list, or None if not convertible."""
    if '???' in a:
        return None
    if op in ('ldm0', 'ldm1', 'stm0', 'stm1'):
        return None if a == '()' else a.upper()
    if op in BIT_OPS:                          # bandl 0x5,@r3 -> BANDL #5,@R3
        m = re.match(r'0x([0-9a-f]+),(@r\d+)$', a)
        return '#%d,%s' % (int(m.group(1), 16), m.group(2).upper()) if m else None
    merged, buf = [], None                     # keep @(rX,rY) / @(rX,disp) together
    for p in (a.split(',') if a else []):
        if buf is not None:
            buf += ',' + p
            if p.endswith(')'):
                merged.append(buf); buf = None
        elif p.startswith('@(') and not p.endswith(')'):
            buf = p
        else:
            merged.append(p)
    out = []
    for i, p in enumerate(merged):
        if re.match(r'^-?0x[0-9a-f]+$|^-?\d+$', p):
            v = int(p, 0)
            if op in IMM_OPS and i == 0:
                out.append('#0x%X' % v if v >= 0 else '#%d' % v)
                continue
            return None
        m = re.match(r'^@\((r\d+),(-?0x[0-9a-f]+|-?\d+)\)$', p)   # @(r14,-52)  @(r15,0x8)
        if m:
            out.append('@(%s,%d)' % (m.group(1).upper(), int(m.group(2), 0))); continue
        m = re.match(r'^@(0x[0-9a-f]+)$', p)                      # dmov @0x110
        if m:
            out.append('@0x%X' % int(m.group(1), 16)); continue
        if re.match(r'^(@-|@|@\()?(r\d+|rp|ps|tbr|ssp|usp|mdh|mdl)(,r\d+\))?\+?\)?$', p):
            out.append(p.upper()); continue
        return None
    return ','.join(out)


def branch(op, a):
    """(mnemonic, target) for a PC-relative branch/call opcode, else None."""
    hi = op >> 8
    if 0xE0 <= hi <= 0xFF:
        return BCC[hi & 0xF] + (':D' if hi >= 0xF0 else ''), a + 2 + ((op & 0xFF) ^ 0x80) * 2 - 0x100
    if 0xD0 <= hi <= 0xDF:
        return 'CALL' + (':D' if hi >= 0xD8 else ''), a + 2 + ((op & 0x7FF) ^ 0x400) * 2 - 0x800
    return None


def load_holes(path):
    holes = []
    if path:
        for l in open(path):
            p = l.split('#')[0].split()
            if len(p) >= 2:
                holes.append((int(p[0], 0), int(p[0], 0) + int(p[1], 0)))
    holes.sort()
    for (s1, e1), (s2, e2) in zip(holes, holes[1:]):
        if s2 < e1:
            sys.exit('overlapping holes 0x%X and 0x%X' % (s1, s2))
    return holes


def main():
    args = sys.argv[1:]
    opts = {}
    for k in ('--raw', '--holes'):
        if k in args:
            i = args.index(k); opts[k] = args[i + 1]; del args[i:i + 2]
    binp, insp, funcp, outdir = args
    raw_force = {int(x, 16) for x in open(opts['--raw']).read().split()} if '--raw' in opts else set()
    holes = load_holes(opts.get('--holes'))
    hole_starts = [h[0] for h in holes]
    img = open(binp, 'rb').read()
    ins = {}
    for l in open(insp):
        p = l.rstrip('\n').split(' ', 2)
        ins[int(p[0], 16)] = (int(p[1]), p[2])
    funcs = {}
    for l in open(funcp):
        p = l.split()
        funcs[int(p[0], 16)] = (int(p[2]), p[3])
    os.makedirs(outdir, exist_ok=True)
    for f in os.listdir(outdir):
        if f.endswith('.asm'):
            os.remove(os.path.join(outdir, f))

    def hole_at(a):
        i = bisect.bisect_right(hole_starts, a) - 1
        return holes[i] if i >= 0 and holes[i][0] <= a < holes[i][1] else None

    def next_hole(a):
        i = bisect.bisect_right(hole_starts, a)
        return holes[i][0] if i < len(holes) else 0xFFFFFFFF

    h16 = lambda a: img[a - BASE] << 8 | img[a - BASE + 1]

    # ---- code: stream of (addr, size, is_insn, break_before) ----
    stream, a, brk = [], CODE_LO, True
    while a < CODE_HI:
        h = hole_at(a)
        if h:
            a = h[1]; brk = True; continue
        if a in ins and a + ins[a][0] <= next_hole(a):
            stream.append((a, ins[a][0], True, brk)); a += ins[a][0]
        else:
            stream.append((a, 2, False, brk)); a += 2
        brk = False
    mod_starts, nxt = [], CODE_LO
    for (ad, n, isi, b) in stream:
        if b or (ad >= nxt and (ad in funcs or ad >= nxt + CHUNK // 4)):
            mod_starts.append(ad)
            while nxt <= ad:
                nxt += CHUNK
    mod_of = lambda x: bisect.bisect_right(mod_starts, x) - 1
    targets = set()
    walk = {ad for (ad, n, isi, b) in stream if isi}   # instruction starts as the walk actually sees them
    for (ad, n, isi, b) in stream:
        if isi:
            br = branch(h16(ad), ad)
            if br and br[1] in walk and mod_of(br[1]) == mod_of(ad):
                targets.add(br[1])

    layout, stats, f, cur = [], {'ins': 0, 'raw': 0}, None, None
    mset = set(mod_starts)
    pend = []                                           # consecutive raw halfwords: (addr, value)

    def flush():
        for k in range(0, len(pend), 8):
            grp = pend[k:k + 8]
            f.write('\t.DATA.H\t%s\t; %08X\n' % (','.join('0x%04X' % v for _, v in grp), grp[0][0]))
        pend.clear()

    for (ad, n, isi, b) in stream:
        if ad in mset or ad in funcs or ad in targets:
            if f:
                flush()
        if ad in mset:
            if f:
                f.write('\t.END\n'); f.close()
            sec = 'C_%08X' % ad
            f = open(os.path.join(outdir, sec + '.asm'), 'w')
            f.write('\t.PROGRAM\t%s\n\t.SECTION\t%s, CODE, ALIGN=2\n' % (sec, sec))
            layout.append((sec, ad)); cur = mod_of(ad)
        if ad in funcs:
            f.write('; ==== fn_%08X size %d %s\n' % (ad, funcs[ad][0], funcs[ad][1]))
        if ad in targets:
            f.write('L_%08X:\n' % ad)
        line = None
        if isi and ad not in raw_force:
            op16 = h16(ad)
            br = branch(op16, ad)
            if br:
                if br[1] in targets and mod_of(br[1]) == cur:
                    line = '\t%s\tL_%08X' % (br[0], br[1])
            else:
                p = ins[ad][1].split(None, 1)
                op, opr = p[0], (p[1].replace(' ', '') if len(p) > 1 else '')
                if op not in RAW_OPS:
                    o = conv_operand(op, opr)
                    if o is not None:
                        line = '\t%s\t%s' % (op.upper(), o) if o else '\t%s' % op.upper()
        if line is None:
            if isi:                                    # keep an instruction's halfwords on one line
                flush()
                f.write('\t.DATA.H\t%s\t; %08X\n' % (','.join('0x%04X' % h16(ad + k) for k in range(0, n, 2)), ad))
            else:
                pend.append((ad, h16(ad)))
            stats['raw'] += 1
            continue
        flush()
        stats['ins'] += 1
        f.write('%s\t; %08X\n' % (line, ad))
    if f:
        flush(); f.write('\t.END\n'); f.close()

    # ---- data: everything outside the code range, minus holes ----
    def data_range(lo, hi):
        a = lo
        while a < hi:
            h = hole_at(a)
            if h:
                a = h[1]; continue
            e = min(hi, next_hole(a), (a - lo) // CHUNK * CHUNK + lo + CHUNK)
            if a % 4:
                # fasm911s aligns .DATA.L relative to the section start, not the absolute address: an
                # unaligned start gets its own byte-only head module up to the next 4-byte boundary.
                e = min(e, (a + 3) & ~3)
            sec = 'D_%08X' % a
            with open(os.path.join(outdir, sec + '.asm'), 'w') as fd:
                fd.write('\t.PROGRAM\t%s\n\t.SECTION\t%s, CONST, ALIGN=1\n' % (sec, sec))
                x = a
                while x < e and x % 4:
                    fd.write('\t.DATA.B\t0x%02X\n' % img[x - BASE]); x += 1
                e4 = e - (e - x) % 4
                for w in range(x, e4, 32):
                    words = [int.from_bytes(img[y - BASE:y - BASE + 4], 'big') for y in range(w, min(w + 32, e4), 4)]
                    fd.write('\t.DATA.L\t' + ','.join('0x%08X' % v for v in words) + '\n')
                for y in range(e4, e):
                    fd.write('\t.DATA.B\t0x%02X\n' % img[y - BASE])
                fd.write('\t.END\n')
            layout.append((sec, a))
            a = e
    data_range(BASE, CODE_LO)
    data_range(CODE_HI, BASE + len(img))

    layout.sort(key=lambda x: x[1])
    with open(os.path.join(outdir, 'layout.txt'), 'w') as fl:
        for sec, ad in layout:
            fl.write('%s 0x%08X\n' % (sec, ad))
    print('instructions %d, raw units %d, modules %d, holes %d' % (stats['ins'], stats['raw'], len(layout), len(holes)))


if __name__ == '__main__':
    main()
