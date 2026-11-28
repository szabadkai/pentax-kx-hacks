#!/usr/bin/env python3
"""recomp.py: static recompiler for NES (NROM) 6502 code -> C89 (Softune fcc911s and the host compiler).

    recomp.py ROM.nes OUTDIR [--hints hints.json] [--per-file N]

Writes OUTDIR/rc_fn.h, OUTDIR/rc_code_*.c (one C function per 6502 subroutine entry), OUTDIR/rc_table.c (address ->
function table, ROM CRC, vectors) and OUTDIR/analysis.txt.  The generated code is derived from the user's ROM and
stays local (gen/ is git-ignored); nothing of the ROM is checked in.

Model (see src/nes.h): every JSR target, vector and jump-table entry is a function entry.  A function's body is all
code reachable from its entry without passing another entry; a transfer to another entry becomes a tail call.  JSR
pushes the real return address and calls the function; RTS pops it and returns.  Code that moves the stack in ways
the static analysis cannot follow (jump engines that pull their return address, RTS dispatch, TXS) is "irregular":
after a call to such a function the caller compares S with its value before the JSR and returns if its own frame was
consumed.  Unknown targets go to the interpreter (rc_call), which logs them.
"""
import argparse, json, os, re, sys, zlib

MODES = {'imp': 1, 'acc': 1, 'imm': 2, 'zp': 2, 'zpx': 2, 'zpy': 2, 'abs': 3, 'absx': 3, 'absy': 3,
         'ind': 3, 'indx': 2, 'indy': 2, 'rel': 2}
OPS = {}


def _op(name, *pairs):
    for code, mode in pairs:
        OPS[code] = (name, mode)


G8 = ('imm', 'zp', 'zpx', 'abs', 'absx', 'absy', 'indx', 'indy')
for nm, codes in (('ORA', (0x09, 0x05, 0x15, 0x0D, 0x1D, 0x19, 0x01, 0x11)),
                  ('AND', (0x29, 0x25, 0x35, 0x2D, 0x3D, 0x39, 0x21, 0x31)),
                  ('EOR', (0x49, 0x45, 0x55, 0x4D, 0x5D, 0x59, 0x41, 0x51)),
                  ('ADC', (0x69, 0x65, 0x75, 0x6D, 0x7D, 0x79, 0x61, 0x71)),
                  ('LDA', (0xA9, 0xA5, 0xB5, 0xAD, 0xBD, 0xB9, 0xA1, 0xB1)),
                  ('CMP', (0xC9, 0xC5, 0xD5, 0xCD, 0xDD, 0xD9, 0xC1, 0xD1)),
                  ('SBC', (0xE9, 0xE5, 0xF5, 0xED, 0xFD, 0xF9, 0xE1, 0xF1))):
    _op(nm, *zip(codes, G8))
_op('STA', (0x85, 'zp'), (0x95, 'zpx'), (0x8D, 'abs'), (0x9D, 'absx'), (0x99, 'absy'), (0x81, 'indx'), (0x91, 'indy'))
for nm, base in (('ASL', 0x00), ('ROL', 0x20), ('LSR', 0x40), ('ROR', 0x60)):
    _op(nm, (base + 0x0A, 'acc'), (base + 0x06, 'zp'), (base + 0x16, 'zpx'), (base + 0x0E, 'abs'), (base + 0x1E, 'absx'))
_op('INC', (0xE6, 'zp'), (0xF6, 'zpx'), (0xEE, 'abs'), (0xFE, 'absx'))
_op('DEC', (0xC6, 'zp'), (0xD6, 'zpx'), (0xCE, 'abs'), (0xDE, 'absx'))
_op('LDX', (0xA2, 'imm'), (0xA6, 'zp'), (0xB6, 'zpy'), (0xAE, 'abs'), (0xBE, 'absy'))
_op('LDY', (0xA0, 'imm'), (0xA4, 'zp'), (0xB4, 'zpx'), (0xAC, 'abs'), (0xBC, 'absx'))
_op('STX', (0x86, 'zp'), (0x96, 'zpy'), (0x8E, 'abs'))
_op('STY', (0x84, 'zp'), (0x94, 'zpx'), (0x8C, 'abs'))
_op('CPX', (0xE0, 'imm'), (0xE4, 'zp'), (0xEC, 'abs'))
_op('CPY', (0xC0, 'imm'), (0xC4, 'zp'), (0xCC, 'abs'))
_op('BIT', (0x24, 'zp'), (0x2C, 'abs'))
for nm, code in (('BPL', 0x10), ('BMI', 0x30), ('BVC', 0x50), ('BVS', 0x70), ('BCC', 0x90), ('BCS', 0xB0),
                 ('BNE', 0xD0), ('BEQ', 0xF0)):
    _op(nm, (code, 'rel'))
for nm, code in (('BRK', 0x00), ('PHP', 0x08), ('CLC', 0x18), ('PLP', 0x28), ('SEC', 0x38), ('RTI', 0x40),
                 ('PHA', 0x48), ('CLI', 0x58), ('RTS', 0x60), ('PLA', 0x68), ('SEI', 0x78), ('DEY', 0x88),
                 ('TXA', 0x8A), ('TYA', 0x98), ('TXS', 0x9A), ('TAY', 0xA8), ('TAX', 0xAA), ('CLV', 0xB8),
                 ('TSX', 0xBA), ('INY', 0xC8), ('DEX', 0xCA), ('CLD', 0xD8), ('INX', 0xE8), ('NOP', 0xEA),
                 ('SED', 0xF8)):
    _op(nm, (code, 'imp'))
_op('JSR', (0x20, 'abs'))
_op('JMP', (0x4C, 'abs'), (0x6C, 'ind'))

TRACE = False
ALL = frozenset('axyczvn')
FLAGS = frozenset('czvn')
BRANCH = {'BPL': ('n', '!(n & 0x80)'), 'BMI': ('n', '(n & 0x80)'), 'BVC': ('v', '!v'), 'BVS': ('v', 'v'),
          'BCC': ('c', '!c'), 'BCS': ('c', 'c'), 'BNE': ('z', 'z'), 'BEQ': ('z', '!z')}
NZ_OPS = {'LDA': 'a', 'LDX': 'x', 'LDY': 'y', 'AND': 'a', 'ORA': 'a', 'EOR': 'a', 'TAX': 'x', 'TAY': 'y',
          'TXA': 'a', 'TYA': 'a', 'TSX': 'x', 'PLA': 'a', 'INX': 'x', 'DEX': 'x', 'INY': 'y', 'DEY': 'y'}


class Insn:
    __slots__ = ('addr', 'code', 'name', 'mode', 'opnd', 'size', 'target')

    def __init__(self, addr, code, name, mode, opnd, size):
        self.addr, self.code, self.name, self.mode, self.opnd, self.size = addr, code, name, mode, opnd, size
        self.target = None
        if mode == 'rel':
            self.target = (addr + 2 + (opnd - 256 if opnd >= 128 else opnd)) & 0xFFFF
        elif name in ('JMP', 'JSR') and mode == 'abs':
            self.target = opnd

    @property
    def next(self):
        return (self.addr + self.size) & 0xFFFF

    def uses(self):
        """registers/flags read (memory indexing included)"""
        n, m = self.name, self.mode
        u = set()
        if m in ('zpx', 'absx', 'indx'):
            u.add('x')
        if m in ('zpy', 'absy', 'indy'):
            u.add('y')
        if n in ('ADC', 'SBC'):
            u |= {'a', 'c'}
        elif n in ('AND', 'ORA', 'EOR', 'CMP', 'BIT', 'STA', 'PHA', 'TAX', 'TAY'):
            u.add('a')
        elif n in ('ASL', 'LSR') and m == 'acc':
            u.add('a')
        elif n in ('ROL', 'ROR'):
            u |= {'a', 'c'} if m == 'acc' else {'c'}
        elif n in ('CPX', 'STX', 'TXA', 'TXS', 'INX', 'DEX'):
            u.add('x')
        elif n in ('CPY', 'STY', 'TYA', 'INY', 'DEY'):
            u.add('y')
        elif n == 'PHP':
            u |= FLAGS
        elif n in BRANCH:
            u.add(BRANCH[n][0])
        return u

    def defs(self):
        n, m = self.name, self.mode
        if n in NZ_OPS:
            return {NZ_OPS[n], 'z', 'n'}
        if n in ('ADC', 'SBC'):
            return {'a', 'c', 'z', 'n', 'v'}
        if n in ('CMP', 'CPX', 'CPY'):
            return {'c', 'z', 'n'}
        if n == 'BIT':
            return {'z', 'n', 'v'}
        if n in ('ASL', 'LSR', 'ROL', 'ROR'):
            return {'a', 'c', 'z', 'n'} if m == 'acc' else {'c', 'z', 'n'}
        if n in ('INC', 'DEC'):
            return {'z', 'n'}
        if n in ('CLC', 'SEC'):
            return {'c'}
        if n == 'CLV':
            return {'v'}
        if n in ('PLP', 'RTI'):
            return set(FLAGS)
        return set()


class Rom:
    def __init__(self, data):
        if data[:4] != b'NES\x1a':
            sys.exit('not an iNES file')
        npr, nch, f6, f7 = data[4], data[5], data[6], data[7]
        mapper = (f6 >> 4) | (f7 & 0xF0)
        if mapper != 0:
            sys.exit('mapper %d: only NROM (0) is supported' % mapper)
        off = 16 + (512 if f6 & 4 else 0)
        prg = data[off:off + npr * 16384]
        if npr == 1:
            prg = prg + prg
        elif npr != 2:
            sys.exit('PRG size %d x 16 KB not NROM' % npr)
        self.prg = bytes(prg)
        self.crc = zlib.crc32(self.prg) & 0xFFFFFFFF

    def byte(self, a):
        return self.prg[a & 0x7FFF] if a >= 0x8000 else None

    def word(self, a):
        lo, hi = self.byte(a), self.byte((a + 1) & 0xFFFF)
        return None if lo is None or hi is None else lo | hi << 8


class Analysis:
    def __init__(self, rom, hints):
        self.rom = rom
        self.cache = {}
        self.entries = set()
        self.engines = {}           # addr -> bool
        self.tables = {}            # JSR-to-engine site -> [targets]
        self.code = set()           # decoded instruction starts
        self.hints = hints

    def decode(self, a):
        if a in self.cache:
            return self.cache[a]
        r = None
        c = self.rom.byte(a)
        if c is not None and c in OPS and a + MODES[OPS[c][1]] - 1 <= 0xFFFF:
            name, mode = OPS[c]
            size = MODES[mode]
            opnd = 0
            if size == 2:
                opnd = self.rom.byte(a + 1)
            elif size == 3:
                opnd = self.rom.word(a + 1)
            r = Insn(a, c, name, mode, opnd, size)
        self.cache[a] = r
        return r

    def is_engine(self, a):
        """a subroutine that pulls its own return address (a jump engine with an inline table after the JSR)"""
        if a in self.engines:
            return self.engines[a]
        if a in self.hints.get('not_engine', ()):
            self.engines[a] = False
            return False
        start, pulls, res = a, 0, False
        for _ in range(10):
            i = self.decode(a)
            if i is None or i.name in ('RTS', 'RTI', 'JSR', 'JMP', 'PHA', 'PHP', 'TXS', 'BRK') or i.mode == 'rel':
                break
            if i.name == 'PLA':
                pulls += 1
                if pulls == 2:
                    res = True
                    break
            a = i.next
        self.engines[start] = res
        return res

    def succs(self, i):
        """intra-procedural successors (before splitting at entries); JSR to an engine has none"""
        n = i.name
        if n in ('RTS', 'RTI', 'BRK'):
            return []
        if n == 'JMP':
            return [i.target] if i.mode == 'abs' else []
        if n == 'JSR':
            return [] if self.is_engine(i.target) else [i.next]
        if i.mode == 'rel':
            return [i.next, i.target]
        return [i.next]

    def sweep(self, roots):
        """decode everything reachable; collect JSR targets and engine call sites"""
        seen, work, sites = set(), list(roots), []
        while work:
            a = work.pop()
            if a in seen:
                continue
            seen.add(a)
            i = self.decode(a)
            if i is None:
                continue
            self.code.add(a)
            if i.name == 'JSR' and i.target >= 0x8000:
                self.entries.add(i.target)
                work.append(i.target)
                if self.is_engine(i.target):
                    sites.append(a)
            work.extend(s for s in self.succs(i) if s >= 0x8000)
        return sites

    def scan_table(self, site, limit):
        t0 = site + 3
        out = []
        p = t0
        while len(out) < limit and p + 1 <= 0xFFF9:
            if p != t0 and (p in self.code or p in out):
                break
            w = self.rom.word(p)
            if w is None or w < 0x8000 or self.decode(w) is None:
                break
            out.append(w)
            p += 2
        return out

    def run(self, vectors):
        self.entries |= set(v for v in vectors if v >= 0x8000)
        for h in self.hints.get('entries', ()):
            self.entries.add(h)
        for _ in range(50):
            before = (len(self.entries), sum(len(v) for v in self.tables.values()))
            sites = self.sweep(sorted(self.entries))
            for s in set(sites) | set(self.tables):
                lim = self.hints.get('tables', {}).get(s + 3, 128)
                self.tables[s] = self.scan_table(s, lim)
                self.entries |= set(self.tables[s])
            if (len(self.entries), sum(len(v) for v in self.tables.values())) == before:
                break


class Func:
    def __init__(self, entry):
        self.entry = entry
        self.body = {}              # addr -> Insn
        self.calls = set()          # entries called/tail-called
        self.unknown = False        # dispatch / bail / call outside ROM
        self.dyn = False            # stack depth not statically 0 at every exit
        self.irregular = False
        self.reads = set()
        self.writes = set()
        self.idle_loops = set()     # branch insn addrs that close a polling loop


def build_funcs(an):
    funcs = {}
    for e in sorted(an.entries):
        f = Func(e)
        work = [e]
        while work:
            a = work.pop()
            if a in f.body:
                continue
            i = an.decode(a)
            if i is None:
                f.unknown = True
                continue
            f.body[a] = i
            if i.name == 'JSR':
                f.calls.add(i.target)
                if i.target < 0x8000 or an.decode(i.target) is None:
                    f.unknown = True
            if i.name == 'JMP' and i.mode == 'ind' or i.name == 'BRK':
                f.unknown = True
            for s in an.succs(i):
                if s < 0x8000:
                    f.unknown = True
                elif s != e and s in an.entries:
                    f.calls.add(s)
                else:
                    work.append(s)
        funcs[e] = f
    for f in funcs.values():
        stack_depth(f, an)
        find_idle_loops(f, an)
    # irregular: fixpoint over calls
    for f in funcs.values():
        f.irregular = f.dyn or f.unknown
        if f.unknown or f.dyn:              # a dynamic RTS may dispatch anywhere
            f.reads, f.writes = set(ALL), set(ALL)
        else:
            for i in f.body.values():
                f.reads |= i.uses()
                f.writes |= i.defs()
    changed = True
    while changed:
        changed = False
        for f in funcs.values():
            for c in f.calls:
                g = funcs.get(c)
                if g is None:
                    continue
                if g.irregular and not f.irregular:
                    f.irregular = changed = True
                nr, nw = f.reads | g.reads, f.writes | g.writes
                if nr != f.reads or nw != f.writes:
                    f.reads, f.writes, changed = nr, nw, True
    return funcs


def stack_depth(f, an):
    depth = {f.entry: 0}
    work = [f.entry]
    while work:
        a = work.pop()
        i = f.body.get(a)
        if i is None:
            continue
        d = depth[a]
        n = i.name
        if n in ('PHA', 'PHP'):
            nd = d + 1
        elif n in ('PLA', 'PLP'):
            nd = d - 1
        elif n == 'TXS':
            f.dyn = True
            nd = d
        else:
            nd = d
        if n in ('RTS', 'RTI') and d != 0:
            f.dyn = True
        for s in an.succs(i):
            if s in f.body:
                if s in depth:
                    if depth[s] != nd:
                        f.dyn = True
                else:
                    depth[s] = nd
                    work.append(s)


def find_idle_loops(f, an):
    """a backward branch closing a short loop that only reads RAM (waiting for the NMI to change it), or JMP *"""
    for i in f.body.values():
        if i.mode == 'rel' and i.target <= i.addr and i.target in f.body:
            a, ok, n = i.target, True, 0
            while a != i.addr:
                j = f.body.get(a)
                n += 1
                if j is None or n > 4 or j.name not in ('LDA', 'LDX', 'LDY', 'CMP', 'CPX', 'CPY', 'BIT', 'AND') \
                        or not (j.mode in ('zp', 'zpx', 'imm') or j.mode == 'abs' and j.opnd < 0x800):
                    ok = False
                    break
                a = j.next
            if ok and n >= 1:
                f.idle_loops.add(i.addr)


class Gen:
    def __init__(self, an, funcs):
        self.an, self.funcs = an, funcs

    # ---- operands
    def ref(self, i):
        """-> (kind, x): 'ram' lvalue, 'prg' rvalue, 'io' const address, 'gen' address expression"""
        m, o = i.mode, i.opnd
        if m == 'zp':
            return 'ram', 'RAM[0x%02X]' % o
        if m == 'zpx':
            return 'ram', 'RAM[(0x%02X + x) & 0xFF]' % o
        if m == 'zpy':
            return 'ram', 'RAM[(0x%02X + y) & 0xFF]' % o
        if m == 'abs':
            if o < 0x2000:
                return 'ram', 'RAM[0x%03X]' % (o & 0x7FF)
            if o >= 0x8000:
                return 'prg', 'PRG[0x%04X]' % (o & 0x7FFF)
            return 'io', o
        if m in ('absx', 'absy'):
            r = 'x' if m == 'absx' else 'y'
            if o + 255 < 0x800:
                return 'ram', 'RAM[0x%03X + %s]' % (o, r)
            if o + 255 < 0x2000:
                return 'ram', 'RAM[(0x%04X + %s) & 0x7FF]' % (o, r)
            if o >= 0x8000 and o + 255 <= 0xFFFF:
                return 'prg', 'PRG[0x%04X + %s]' % (o & 0x7FFF, r)
            return 'gen', '(0x%04X + %s) & 0xFFFF' % (o, r)
        if m == 'indx':
            return 'gen', '(RAM[(0x%02X + x) & 0xFF] | RAM[(0x%02X + x) & 0xFF] << 8)' % (o, (o + 1) & 0xFF)
        if m == 'indy':
            return 'gen', '((RAM[0x%02X] | RAM[0x%02X] << 8) + y) & 0xFFFF' % (o, (o + 1) & 0xFF)
        raise ValueError(m)

    def read(self, i, out):
        if i.mode == 'imm':
            return '0x%02X' % i.opnd
        k, x = self.ref(i)
        if k in ('ram', 'prg'):
            return x
        if k == 'io':
            return 'bus_read(0x%04X, 0x%04X)' % (x, i.addr)
        out.append('ea = %s;' % x)
        return 'RD(ea)'

    def write(self, i, val, out, have_ea=False):
        k, x = self.ref(i)
        if k == 'ram':
            out.append('%s = (u8)(%s);' % (x, val))
        elif k == 'io':
            out.append('bus_write(0x%04X, %s);' % (x, val))
        elif k == 'prg':
            o = i.opnd
            idx = {'abs': '', 'absx': ' + x', 'absy': ' + y'}[i.mode]
            out.append('bus_write(0x%04X%s, %s);' % (o, idx, val))
        else:
            if not have_ea:
                out.append('ea = %s;' % x)
            out.append('WR(ea, %s);' % val)

    @staticmethod
    def nz(r, live, out):
        z, n = 'z' in live, 'n' in live
        if z and n:
            out.append('z = n = %s;' % r)
        elif z:
            out.append('z = %s;' % r)
        elif n:
            out.append('n = %s;' % r)

    # ---- liveness
    def liveness(self, f):
        succ = {}
        for a, i in f.body.items():
            succ[a] = [s for s in self.an.succs(i) if s in f.body and not (s != f.entry and s in self.an.entries)]
        livein = {a: set() for a in f.body}
        liveout = {a: set() for a in f.body}
        changed = True
        while changed:
            changed = False
            for a in sorted(f.body, reverse=True):
                i = f.body[a]
                lo = set()
                exits = [s for s in self.an.succs(i)
                         if s not in f.body or (s != f.entry and s in self.an.entries)]
                if i.name in ('RTS', 'RTI', 'BRK') or exits or (i.name == 'JMP' and i.mode == 'ind'):
                    lo |= ALL
                if a in f.idle_loops or i.name == 'JMP' and i.target == a:
                    lo |= ALL
                for s in succ[a]:
                    lo |= livein[s]
                if i.name == 'JSR':
                    g = self.funcs.get(i.target)
                    if g is None or g.irregular:
                        lo |= ALL
                    else:
                        lo |= g.reads
                    li = set(lo)
                else:
                    li = (lo - i.defs()) | i.uses()
                if lo != liveout[a] or li != livein[a]:
                    liveout[a], livein[a] = lo, li
                    changed = True
        return liveout

    # ---- one function
    def func(self, f):
        an = self.an
        L = sorted(f.reads | f.writes, key='axyczvn'.index)
        W = [r for r in L if r in f.writes]
        live = self.liveness(f)
        order = sorted(f.body)
        labels = set()
        for i in f.body.values():
            if (i.mode == 'rel' or i.name == 'JMP' and i.mode == 'abs') and i.target in f.body:
                labels.add(i.target)

        def save():
            return ' '.join('cpu.%s = %s;' % (r, r) for r in L)

        def load(regs):
            return ' '.join('%s = cpu.%s;' % (r, r) for r in L if r in regs)

        def tail(target):
            """transfer to another entry: the target returns for us"""
            g = self.funcs.get(target)
            call = 'f_%04X();' % target if g is not None else 'rc_call(0x%04X);' % target
            return '{ %s %s return; }' % (save(), call)

        def store_exit():
            return ' '.join('cpu.%s = %s;' % (r, r) for r in W)

        body = []
        used_tmp = set()
        for idx, a in enumerate(order):
            i = f.body[a]
            lo = live[a]
            o = []
            n, m = i.name, i.mode
            if n in ('LDA', 'LDX', 'LDY'):
                r = n[2].lower()
                o.append('%s = %s;' % (r, self.read(i, o)))
                self.nz(r, lo, o)
            elif n in ('STA', 'STX', 'STY'):
                self.write(i, n[2].lower(), o)
            elif n in ('AND', 'ORA', 'EOR'):
                op = {'AND': '&', 'ORA': '|', 'EOR': '^'}[n]
                o.append('a %s= %s;' % (op, self.read(i, o)))
                self.nz('a', lo, o)
            elif n in ('ADC', 'SBC'):
                v = self.read(i, o)
                o.append(('m = %s;' if n == 'ADC' else 'm = %s ^ 0xFF;') % v)
                o.append('t = a + m + c;')
                if 'v' in lo:
                    o.append('v = (~(a ^ m) & (a ^ t) & 0x80) >> 7;')
                if 'c' in lo:
                    o.append('c = t >> 8;')
                o.append('a = t & 0xFF;')
                self.nz('a', lo, o)
                used_tmp |= {'m', 't'}
            elif n in ('CMP', 'CPX', 'CPY'):
                r = {'CMP': 'a', 'CPX': 'x', 'CPY': 'y'}[n]
                v = self.read(i, o)
                if 'z' in lo or 'n' in lo:
                    o.append('m = %s;' % v)
                    if 'c' in lo:
                        o.append('c = %s >= m;' % r)
                    self.nz('((%s - m) & 0xFF)' % r, lo, o)
                    used_tmp.add('m')
                elif 'c' in lo:
                    o.append('c = %s >= %s;' % (r, v))
                elif m != 'imm':
                    o.append('(void)%s;' % v)
            elif n == 'BIT':
                o.append('m = %s;' % self.read(i, o))
                used_tmp.add('m')
                if 'z' in lo:
                    o.append('z = a & m;')
                if 'n' in lo:
                    o.append('n = m;')
                if 'v' in lo:
                    o.append('v = (m >> 6) & 1;')
            elif n in ('ASL', 'LSR', 'ROL', 'ROR'):
                if m == 'acc':
                    src = 'a'
                else:
                    k, x = self.ref(i)
                    if k == 'gen':
                        o.append('ea = %s;' % x)
                        o.append('m = RD(ea);')
                    else:
                        o.append('m = %s;' % self.read(i, o))
                    src = 'm'
                    used_tmp.add('m')
                cl = 'c' in lo
                if n == 'ASL':
                    if cl:
                        o.append('c = %s >> 7;' % src)
                    o.append('%s = (%s << 1) & 0xFF;' % (src, src))
                elif n == 'LSR':
                    if cl:
                        o.append('c = %s & 1;' % src)
                    o.append('%s >>= 1;' % src)
                elif n == 'ROL':
                    o.append('t = (%s << 1) | c;' % src)
                    if cl:
                        o.append('c = t >> 8;')
                    o.append('%s = t & 0xFF;' % src)
                    used_tmp.add('t')
                else:
                    if cl:
                        o.append('t = %s & 1;' % src)
                        o.append('%s = (%s >> 1) | (c << 7);' % (src, src))
                        o.append('c = t;')
                        used_tmp.add('t')
                    else:
                        o.append('%s = (%s >> 1) | (c << 7);' % (src, src))
                if m != 'acc':
                    self.write(i, 'm', o, have_ea=True)
                self.nz(src, lo, o)
            elif n in ('INC', 'DEC'):
                k, x = self.ref(i)
                if k == 'gen':
                    o.append('ea = %s;' % x)
                    o.append('m = RD(ea);')
                else:
                    o.append('m = %s;' % self.read(i, o))
                o.append('m = (m %s 1) & 0xFF;' % ('+' if n == 'INC' else '-'))
                self.write(i, 'm', o, have_ea=True)
                self.nz('m', lo, o)
                used_tmp.add('m')
            elif n in ('INX', 'INY', 'DEX', 'DEY'):
                r = n[2].lower()
                o.append('%s = (%s %s 1) & 0xFF;' % (r, r, '+' if n[0] == 'I' else '-'))
                self.nz(r, lo, o)
            elif n in ('TAX', 'TAY', 'TXA', 'TYA'):
                d, s = n[2].lower(), n[1].lower()
                o.append('%s = %s;' % (d, s))
                self.nz(d, lo, o)
            elif n == 'TSX':
                o.append('x = cpu.s;')
                self.nz('x', lo, o)
            elif n == 'TXS':
                o.append('cpu.s = x;')
            elif n == 'PHA':
                o.append('PUSH(a);')
            elif n == 'PLA':
                o.append('a = PULL();')
                self.nz('a', lo, o)
            elif n == 'PHP':
                o.append('PUSH((n & 0x80) | (v << 6) | 0x30 | (cpu.d << 3) | (cpu.i << 2) | ((z == 0) << 1) | c);')
            elif n == 'PLP':
                o.append('m = PULL(); c = m & 1; z = (~m >> 1) & 1; n = m; v = (m >> 6) & 1; '
                         'cpu.i = (m >> 2) & 1; cpu.d = (m >> 3) & 1;')
                used_tmp.add('m')
            elif n in ('CLC', 'SEC'):
                if 'c' in lo:
                    o.append('c = %d;' % (n == 'SEC'))
            elif n == 'CLV':
                if 'v' in lo:
                    o.append('v = 0;')
            elif n in ('CLI', 'SEI'):
                o.append('cpu.i = %d;' % (n == 'SEI'))
            elif n in ('CLD', 'SED'):
                o.append('cpu.d = %d;' % (n == 'SED'))
            elif n == 'NOP':
                pass
            elif n in BRANCH:
                cond = BRANCH[n][1]
                t = i.target
                if t < 0x8000:
                    o.append('if (%s) { %s rc_bail(0x%04X, s_entry); return; }' % (cond, save(), t))
                elif t != f.entry and t in an.entries:
                    o.append('if (%s) %s' % (cond, tail(t)))
                elif a in f.idle_loops:
                    o.append('if (%s) { %s rc_idle(); %s goto L_%04X; }' % (cond, save(), load(set(L)), t))
                else:
                    o.append('if (%s) goto L_%04X;' % (cond, t))
            elif n == 'JMP':
                if m == 'ind':
                    p = i.opnd
                    hi = (p & 0xFF00) | ((p + 1) & 0xFF)
                    if p < 0x2000 and hi < 0x2000:
                        e = 'RAM[0x%03X] | RAM[0x%03X] << 8' % (p & 0x7FF, hi & 0x7FF)
                    else:
                        e = 'RD(0x%04X) | RD(0x%04X) << 8' % (p, hi)
                    o.append('{ ea = %s; %s rc_call(ea); return; }' % (e, save()))
                else:
                    t = i.target
                    if t == a:
                        o.append('%s rc_idle(); %s goto L_%04X;' % (save(), load(set(L)), a))
                        labels.add(a)
                    elif t < 0x8000:
                        o.append('{ %s rc_call(0x%04X); return; }' % (save(), t))
                    elif t != f.entry and t in an.entries:
                        o.append(tail(t))
                    else:
                        o.append('goto L_%04X;' % t)
            elif n == 'JSR':
                t = i.target
                g = self.funcs.get(t)
                ret = (a + 2) & 0xFFFF
                call = 'f_%04X();' % t if g is not None else 'rc_call(0x%04X);' % t
                push = 'PUSH(0x%02X); PUSH(0x%02X);' % (ret >> 8, ret & 0xFF)
                if g is not None and not g.irregular:
                    o.append('%s %s %s' % (save(), push, call))
                    o.append(load(g.writes))
                else:
                    o.append('%s sj = cpu.s; %s %s' % (save(), push, call))
                    o.append('if (cpu.s != sj) return;')
                    used_tmp.add('sj')
                    if an.is_engine(t):
                        o.append('rc_fault(0x%04X, "jump engine returned"); return;' % a)
                    else:
                        o.append(load(g.writes if g is not None else set(ALL)))
            elif n == 'RTS':
                if f.dyn:
                    o.append('%s if (cpu.s == s_entry) { cpu.s = (cpu.s + 2) & 0xFF; return; } '
                             'rc_rts_dynamic(s_entry); return;' % store_exit())
                else:
                    o.append('%s cpu.s = (cpu.s + 2) & 0xFF; return;' % store_exit())
            elif n == 'RTI':
                o.append(store_exit())
                if f.dyn:
                    o.append('rc_rti_dynamic(s_entry); return;')
                else:
                    o.append('m = PULL(); cpu.c = m & 1; cpu.z = (~m >> 1) & 1; cpu.n = m; cpu.v = (m >> 6) & 1; '
                             'cpu.i = (m >> 2) & 1; cpu.d = (m >> 3) & 1; cpu.s = (cpu.s + 2) & 0xFF; return;')
                    used_tmp.add('m')
            elif n == 'BRK':
                o.append('%s rc_bail(0x%04X, s_entry); return;' % (save(), a))
            else:
                raise ValueError(n)
            # fall-through
            succ = an.succs(i)
            if n not in ('JMP', 'RTS', 'RTI', 'BRK') and not (n == 'JSR' and an.is_engine(i.target)):
                nx = i.next
                nxt_emit = order[idx + 1] if idx + 1 < len(order) else None
                if nx < 0x8000 or nx not in f.body and not (nx in an.entries):
                    o.append('%s rc_bail(0x%04X, s_entry); return;' % (save(), nx))
                elif nx != f.entry and nx in an.entries:
                    o.append(tail(nx))
                elif nx != nxt_emit:
                    o.append('goto L_%04X;' % nx)
                    labels.add(nx)
            body.append((a, i, o))

        lines = []
        if order[0] != f.entry:             # code below the entry (a loop back past it): start at the entry
            labels.add(f.entry)
            lines.append('    goto L_%04X;' % f.entry)
        for a, i, o in body:
            if a in labels:
                lines.append('L_%04X:' % a)
            tr = ''
            if TRACE:
                tr = 'rc_trace(0x%04X, %s, %s, %s); ' % (a, *(r if r in L else 'cpu.' + r for r in 'axy'))
            lines.append('    /* %04X %s */ %s%s' % (a, disasm(i), tr, ' '.join(x for x in o if x)))
        code = '\n'.join(lines)
        txt = ['void f_%04X(void)' % f.entry, '{']
        if L:
            txt.append('    unsigned %s;' % ', '.join('%s = cpu.%s' % (r, r) for r in L))
        tmps = sorted(t for t in used_tmp | {'ea'} if re.search(r'\b%s\b' % t, code))
        if tmps:
            txt.append('    unsigned %s;' % ', '.join(tmps))
        if 's_entry' in code:
            txt.append('    unsigned s_entry = cpu.s;')
        return '\n'.join(txt) + '\n' + code + '\n}'


def disasm(i):
    m, o = i.mode, i.opnd
    f = {'imp': '', 'acc': 'A', 'imm': '#$%02X', 'zp': '$%02X', 'zpx': '$%02X,X', 'zpy': '$%02X,Y',
         'abs': '$%04X', 'absx': '$%04X,X', 'absy': '$%04X,Y', 'ind': '($%04X)', 'indx': '($%02X,X)',
         'indy': '($%02X),Y', 'rel': '$%04X'}[m]
    arg = f % (i.target if m == 'rel' else o) if '%' in f else f
    return ('%s %s' % (i.name, arg)).strip()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('rom')
    ap.add_argument('out')
    ap.add_argument('--hints')
    ap.add_argument('--per-file', type=int, default=150)
    ap.add_argument('--trace', action='store_true', help='call rc_trace(pc, a, x, y) before every instruction')
    args = ap.parse_args()
    global TRACE
    TRACE = args.trace
    rom = Rom(open(args.rom, 'rb').read())
    hints = {}
    if args.hints and os.path.exists(args.hints):
        raw = json.load(open(args.hints))
        hints = {'entries': [int(x, 16) for x in raw.get('entries', [])],
                 'tables': {int(k, 16): v for k, v in raw.get('tables', {}).items()},
                 'not_engine': [int(x, 16) for x in raw.get('not_engine', [])]}
    nmi, reset, irq = rom.word(0xFFFA), rom.word(0xFFFC), rom.word(0xFFFE)
    an = Analysis(rom, hints)
    vecs = [reset, nmi] + ([irq] if irq is not None and an.decode(irq) is not None else [])
    an.run(vecs)
    funcs = build_funcs(an)
    gen = Gen(an, funcs)
    os.makedirs(args.out, exist_ok=True)
    for old in os.listdir(args.out):
        if old.startswith('rc_') and old.endswith(('.c', '.h')):
            os.remove(os.path.join(args.out, old))
    ents = sorted(funcs)
    with open(os.path.join(args.out, 'rc_fn.h'), 'w') as h:
        h.write('/* generated by recomp.py from a ROM with PRG CRC-32 %08X: do not edit, do not commit */\n'
                '#include "nes.h"\n' % rom.crc)
        for e in ents:
            h.write('void f_%04X(void);\n' % e)
    nfile = 0
    for k in range(0, len(ents), args.per_file):
        with open(os.path.join(args.out, 'rc_code_%02d.c' % nfile), 'w') as c:
            c.write('/* generated by recomp.py: do not edit, do not commit */\n#include "rc_fn.h"\n\n')
            for e in ents[k:k + args.per_file]:
                c.write(gen.func(funcs[e]) + '\n\n')
        nfile += 1
    with open(os.path.join(args.out, 'rc_table.c'), 'w') as c:
        c.write('/* generated by recomp.py: do not edit, do not commit */\n#include "rc_fn.h"\n\n')
        c.write('const RcEnt rc_table[] = {\n')
        for e in ents:
            c.write('    { 0x%04X, f_%04X },\n' % (e, e))
        c.write('    { 0, 0 }\n};\nconst int rc_count = %d;\n' % len(ents))
        c.write('const u32 rc_rom_crc = 0x%08XUL;\n' % rom.crc)
        c.write('const unsigned rc_vec_reset = 0x%04X, rc_vec_nmi = 0x%04X;\n' % (reset, nmi))
    ninsn = sum(len(f.body) for f in funcs.values())
    irr = [e for e in ents if funcs[e].irregular]
    with open(os.path.join(args.out, 'analysis.txt'), 'w') as t:
        t.write('PRG CRC %08X reset %04X nmi %04X irq %s\n' % (rom.crc, reset, nmi, '%04X' % irq if irq else '-'))
        t.write('functions %d, instructions emitted %d, distinct code bytes %d\n' % (len(ents), ninsn, len(an.code)))
        t.write('engines: %s\n' % ' '.join('%04X' % a for a, v in sorted(an.engines.items()) if v))
        for s, tb in sorted(an.tables.items()):
            t.write('table after JSR at %04X (%d): %s\n' % (s, len(tb), ' '.join('%04X' % x for x in tb)))
        for e in ents:
            f = funcs[e]
            t.write('f_%04X  %4d insns  %s%s%s reads %s writes %s calls %s\n' % (
                e, len(f.body), 'IRR ' if f.irregular else '', 'dyn ' if f.dyn else '', 'unk ' if f.unknown else '',
                ''.join(sorted(f.reads)), ''.join(sorted(f.writes)), ' '.join('%04X' % c for c in sorted(f.calls))))
    print('recomp: %d functions, %d instructions (%d distinct), %d irregular, %d tables, %d C files' % (
        len(ents), ninsn, len(an.code), len(irr), len(an.tables), nfile))


if __name__ == '__main__':
    main()
