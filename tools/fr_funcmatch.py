#!/usr/bin/env python3
"""Match functions between two Fujitsu FR (big-endian) firmware images.

  fr_funcmatch.py A.bin B.bin BASE OUT.tsv [--a-code LO-HI,..] [--b-code LO-HI,..]
                  [--ram LO-HI,..] [--json OUT.json] [--map IN.txt OUT.tsv]

A and B are raw images loaded at BASE (0x10000000 for the K-x/K-r DSP image,
0x80000 for the body CPU). --a-code/--b-code restrict the linear sweep to the
code ranges. OUT.tsv: a_addr, b_addr, size_a, size_b, match_kind, similarity.
--map maps the A addresses in the first column of IN (functions, code inside
functions, ROM data and, with --ram, RAM globals) to B.

Function starts = direct call targets (call label12; ldi:32/ldi:20 X,rN then
call @rN) plus prologues (st rp,@-r15 / enter / stm1) right after a return or
jump. ldi:32 + jmp @rN is not a start (Softune uses it for long branches inside
a function). Extent = up to the next start. Hashes mask ROM addresses in
ldi:32/ldi:20 ("strict"), or every immediate ("loose"), and call:label12
offsets. Matching order: unique strict hash, unique loose hash, then rounds of
reference propagation (ordered callees of matched pairs, references at aligned
instructions, vtable slots), unique string signature, and link-order gaps
between matched neighbours (1:1 when counts agree, else a similarity DP).
"similarity" is a difflib ratio over opcode bytes (register-allocation blind).
Read-only on the images.
"""
import argparse
import array
import difflib
import bisect
import collections
import hashlib
import json
import struct
import sys


def u16(d, o):
    return (d[o] << 8) | d[o + 1]


def u32(d, o):
    return struct.unpack_from('>I', d, o)[0]


def ilen(d, o):
    op = d[o]
    if op == 0x9F:
        sub = d[o + 1] & 0xF0
        if sub == 0x80:
            return 6          # ldi:32
        if sub >= 0xC0:
            return 4          # copop / copld / copst / copsv
    if op == 0x9B:
        return 4              # ldi:20
    return 2


def call12_target(pc, w):
    rel = w & 0x7FF
    if rel & 0x400:
        rel -= 0x800
    return pc + 2 + rel * 2


class Image:
    def __init__(self, path, base, ranges=None):
        self.d = open(path, 'rb').read()
        self.base = base
        self.ranges = ranges or [(base, base + len(self.d))]
        self.rom_lo, self.rom_hi = base, base + len(self.d)

    def inrom(self, a):
        return self.rom_lo <= a < self.rom_hi

    ram = None      # optional (lo, hi) list of RAM ranges whose ldi:32 values get paired

    def is_ram(self, a):
        return bool(self.ram) and any(lo <= a < hi for lo, hi in self.ram)

    def incode(self, a):
        return not a & 1 and any(lo <= a < hi for lo, hi in self.ranges)

    def range_end(self, a):
        for lo, hi in self.ranges:
            if lo <= a < hi:
                return hi
        return a

    def w16(self, a):
        return u16(self.d, a - self.base)

    def w32(self, a):
        return u32(self.d, a - self.base)

    def cstr(self, a, maxlen=200):
        o = a - self.base
        if not 0 <= o < len(self.d):
            return None
        e = self.d.find(b'\0', o, o + maxlen)
        if e < 0 or e - o < 4:
            return None
        s = self.d[o:e]
        if all(32 <= c < 127 or c in (9, 10, 13) for c in s):
            return s.decode('ascii')
        return None

    # ---- discovery ------------------------------------------------------
    def linear(self):
        """Linear sweep of the code range: yields (pc, len, word)."""
        d, base = self.d, self.base
        for lo, hi in self.ranges:
            pc = lo
            while pc < hi - 6:
                o = pc - base
                n = ilen(d, o)
                yield pc, n, u16(d, o)
                pc += n

    def find_starts(self):
        calls = collections.Counter()
        prolog = set(lo for lo, hi in self.ranges)
        last_ldi = {}        # reg -> (pc, imm)
        for pc, n, w in self.linear():
            hi = w >> 8
            if n == 6:
                imm = self.w32(pc + 2)
                last_ldi = {w & 0xF: (pc, imm)}
            elif n == 4 and hi == 0x9B:
                imm = ((w >> 4) & 0xF) << 16 | self.w16(pc + 2)
                last_ldi = {w & 0xF: (pc, imm)}
            elif 0xD0 <= hi <= 0xDF:
                calls[call12_target(pc, w)] += 1
            elif (w & 0xFFF0) == 0x9710 or (w & 0xFFF0) == 0x9F10:
                # call @r / call:d @r. (ldi:32 + jmp @r is also used for long
                # branches inside a function, so jmp targets are not starts.)
                r = w & 0xF
                if r in last_ldi and last_ldi[r][0] >= pc - 8:
                    t = last_ldi[r][1]
                    if self.incode(t):
                        calls[t] += 1
        # prologues right after a block end
        d, base = self.d, self.base
        cand = (pc for lo, hi in self.ranges for pc in range(lo + 4, hi - 4, 2))
        for pc in cand:
            o = pc - base
            w = u16(d, o)
            if not (w == 0x1781 or (w >> 8) == 0x0F or (w >> 8) == 0x8F):
                continue
            p1 = u16(d, o - 2)
            p2 = u16(d, o - 4)
            # ret ; or  ret:d,slot ; or  jmp @r ; or jmp:d @r,slot ; or bra ; bra:d,slot
            if p1 == 0x9720 or (p1 & 0xFFF0) == 0x9700 or (p1 >> 8) == 0xE0:
                prolog.add(pc)
            elif p2 == 0x9730 or (p2 & 0xFFF0) == 0x9F00 or (p2 >> 8) == 0xF0:
                prolog.add(pc)
        starts = set(a for a in calls if self.incode(a)) | prolog
        self.ncalls = calls
        self.starts = sorted(starts)
        self.startset = set(self.starts)
        return self.starts

    def build_funcs(self, cap=0x6000):
        funcs = {}
        st = self.starts
        for i, a in enumerate(st):
            e = st[i + 1] if i + 1 < len(st) else a + cap
            e = min(e, a + cap, self.range_end(a))
            # stop at a run of FF
            o = a - self.base
            ff = self.d.find(b'\xff' * 16, o, e - self.base)
            if ff >= 0:
                e = self.base + ff
            if e <= a:
                continue
            funcs[a] = self.analyse(a, e)
        self.funcs = funcs
        self.fstarts = sorted(funcs)
        return funcs

    def analyse(self, a, e):
        d, base = self.d, self.base
        hs, hl = hashlib.sha1(), hashlib.sha1()
        refs = []        # ordered (kind, addr): 'c' call target, 'r' ROM ref
        strs = []
        pc = a
        ninsn = 0
        tok = array.array('H')
        shape = array.array('B')   # opcode byte only: robust to register allocation
        refpos = []
        while pc < e:
            o = pc - base
            n = ilen(d, o)
            if pc + n > e:
                break
            w = u16(d, o)
            hi = w >> 8
            shape.append(hi)
            if 0xD0 <= hi < 0xE0:
                tok.append(w & 0xF800)          # call label12: drop offset
            elif hi >= 0xE0:
                tok.append(w & 0xFF00)          # Bcc: drop offset
            elif n == 4 and d[o] == 0x9B:
                tok.append(0x9B00 | (w & 0xF))  # ldi:20: keep register
            else:
                tok.append(w)
            if n == 6:
                imm = u32(d, o + 2)
                hs.update(bytes([d[o], d[o + 1]]))
                hl.update(bytes([d[o], d[o + 1]]))
                if self.inrom(imm):
                    hs.update(b'R')
                    refs.append(('c' if self.incode(imm) and imm in self.startset else 'r', imm))
                    refpos.append((len(tok) - 1, imm))
                    s = self.cstr(imm)
                    if s:
                        strs.append(s)
                else:
                    hs.update(d[o + 2:o + 6])
                    if self.is_ram(imm):
                        refpos.append((len(tok) - 1, imm))
                hl.update(b'I')
            elif n == 4 and d[o] == 0x9B:
                imm = ((d[o + 1] >> 4) << 16) | u16(d, o + 2)
                if self.inrom(imm):          # 20-bit address (body-CPU builds)
                    hs.update(bytes([0x9B, d[o + 1] & 0x0F]) + b'R')
                    refs.append(('c' if self.incode(imm) and imm in self.startset else 'r', imm))
                    refpos.append((len(tok) - 1, imm))
                    s = self.cstr(imm)
                    if s:
                        strs.append(s)
                else:
                    hs.update(d[o:o + 4])
                    if self.is_ram(imm):
                        refpos.append((len(tok) - 1, imm))
                hl.update(bytes([0x9B, d[o + 1] & 0x0F]))
            elif 0xD0 <= hi <= 0xDF:
                t = call12_target(pc, w)
                refs.append(('c', t))
                refpos.append((len(tok) - 1, t))
                tag = bytes([hi & 0xF8])
                hs.update(tag)
                hl.update(tag)
            else:
                hs.update(d[o:o + n])
                hl.update(d[o:o + n])
            pc += n
            ninsn += 1
        return {'end': pc, 'size': pc - a, 'n': ninsn,
                'hs': hs.hexdigest()[:16] + '%x' % (pc - a),
                'hl': hl.hexdigest()[:16] + '%x' % (pc - a),
                'refs': refs, 'strs': strs, 'tok': tok, 'shape': shape, 'refpos': refpos}

    def containing(self, addr):
        i = bisect.bisect_right(self.fstarts, addr) - 1
        if i < 0:
            return None
        a = self.fstarts[i]
        if addr < self.funcs[a]['end']:
            return a
        return None


class Matcher:
    def __init__(self, A, B):
        self.A, self.B = A, B
        self.ab, self.ba, self.kind = {}, {}, {}
        self.data_ab = {}

    def add(self, a, b, kind):
        if a in self.ab or b in self.ba:
            return False
        if a not in self.A.funcs or b not in self.B.funcs:
            return False
        self.ab[a], self.ba[b], self.kind[a] = b, a, kind
        return True

    def by_hash(self, key, kind):
        ca = collections.defaultdict(list)
        cb = collections.defaultdict(list)
        for a, f in self.A.funcs.items():
            if a not in self.ab:
                ca[f[key]].append(a)
        for b, f in self.B.funcs.items():
            if b not in self.ba:
                cb[f[key]].append(b)
        n = 0
        for h, la in ca.items():
            lb = cb.get(h)
            if lb and len(la) == 1 and len(lb) == 1:
                n += self.add(la[0], lb[0], kind)
        return n

    def by_strings(self):
        ca = collections.defaultdict(list)
        cb = collections.defaultdict(list)
        for a, f in self.A.funcs.items():
            if a not in self.ab and f['strs']:
                ca[tuple(f['strs'])].append(a)
        for b, f in self.B.funcs.items():
            if b not in self.ba and f['strs']:
                cb[tuple(f['strs'])].append(b)
        n = 0
        for h, la in ca.items():
            lb = cb.get(h)
            if lb and len(la) == 1 and len(lb) == 1:
                fa, fb = self.A.funcs[la[0]], self.B.funcs[lb[0]]
                if 0.5 <= fa['size'] / max(fb['size'], 1) <= 2:
                    n += self.add(la[0], lb[0], 'strings')
        return n

    def similar(self, a, b, lo=0.6):
        fa, fb = self.A.funcs[a], self.B.funcs[b]
        if fa['hl'] == fb['hl']:
            return True
        r = fa['size'] / max(fb['size'], 1)
        return lo <= r <= 1 / lo

    def xref(self, minsim=0.5):
        """Align instruction streams of matched pairs; references sitting at
        aligned positions are paired (call targets -> function matches, ROM
        data -> votes for the data map)."""
        n = 0
        votes = self.votes = getattr(self, 'votes', collections.defaultdict(collections.Counter))
        done = self.xdone = getattr(self, 'xdone', set())
        for a, b in list(self.ab.items()):
            if a in done:
                continue
            fa, fb = self.A.funcs[a], self.B.funcs[b]
            if not fa['refpos'] or not fb['refpos']:
                done.add(a)
                continue
            if fa['tok'] == fb['tok']:
                blocks = [(0, 0, len(fa['tok']))]
            else:
                if self.sim(a, b) < minsim:
                    continue
                blocks = difflib.SequenceMatcher(None, fa['tok'], fb['tok'], autojunk=False).get_matching_blocks()
            done.add(a)
            pb = dict(fb['refpos'])
            for ia, x in fa['refpos']:
                for (i, j, k) in blocks:
                    if i <= ia < i + k:
                        y = pb.get(j + ia - i)
                        if y is None:
                            break
                        if x in self.A.funcs and y in self.B.funcs:
                            if self.add(x, y, 'xref'):
                                n += 1
                        elif x not in self.A.funcs and y not in self.B.funcs:
                            votes[x][y] += 1
                        break
        for x, c in votes.items():
            y, v = c.most_common(1)[0]
            self.data_ab[x] = y
        return n

    def propagate(self):
        """Pair ordered refs of matched functions."""
        n = 0
        for a, b in list(self.ab.items()):
            ra, rb = self.A.funcs[a]['refs'], self.B.funcs[b]['refs']
            same_shape = self.A.funcs[a]['hl'] == self.B.funcs[b]['hl']
            if not same_shape:
                # pair only call targets when the call counts agree
                ca = [x for k, x in ra if k == 'c']
                cb = [x for k, x in rb if k == 'c']
                if len(ca) != len(cb):
                    continue
                pairs = zip(ca, cb)
            else:
                pairs = ((x, y) for (k1, x), (k2, y) in zip(ra, rb))
            for x, y in pairs:
                if x in self.A.funcs and y in self.B.funcs:
                    if x not in self.ab and y not in self.ba and self.similar(x, y):
                        n += self.add(x, y, 'callgraph')
                elif same_shape and x not in self.A.funcs and y not in self.B.funcs:
                    self.data_ab.setdefault(x, y)
        return n

    def vtables(self):
        """For paired data addresses, walk parallel code-pointer arrays."""
        n = 0
        for x, y in list(self.data_ab.items()):
            for i in range(0, 0x400, 4):
                try:
                    p, q = self.A.w32(x + i), self.B.w32(y + i)
                except (struct.error, IndexError):
                    break
                if p in self.A.funcs and q in self.B.funcs:
                    if p not in self.ab and q not in self.ba and self.similar(p, q, 0.4):
                        n += self.add(p, q, 'vtable')
                elif p == q and not self.A.inrom(p):
                    continue          # e.g. offset/zero words in vtables
                else:
                    break
        return n

    def sim(self, a, b):
        ta, tb = self.A.funcs[a]['shape'], self.B.funcs[b]['shape']
        if ta == tb:
            return 1.0
        sm = difflib.SequenceMatcher(None, ta, tb, autojunk=False)
        if sm.real_quick_ratio() < 0.5 or sm.quick_ratio() < 0.5:
            return sm.quick_ratio() * 0.5
        return sm.ratio()

    def align_gaps(self, thresh=0.7, maxn=60, kind='aligned'):
        """Gaps whose counts differ: order-preserving DP alignment by similarity."""
        n = 0
        seq = sorted(self.ab.items())
        for (a1, b1), (a2, b2) in zip(seq, seq[1:]):
            if b2 <= b1:
                continue
            ga = [a for a in self.A.fstarts[bisect.bisect_right(self.A.fstarts, a1):
                                             bisect.bisect_left(self.A.fstarts, a2)] if a not in self.ab]
            gb = [b for b in self.B.fstarts[bisect.bisect_right(self.B.fstarts, b1):
                                             bisect.bisect_left(self.B.fstarts, b2)] if b not in self.ba]
            if not ga or not gb or len(ga) > maxn or len(gb) > maxn:
                continue
            S = [[0.0] * len(gb) for _ in ga]
            for i, x in enumerate(ga):
                for j, y in enumerate(gb):
                    if self.similar(x, y, 0.5):
                        v = self.sim(x, y)
                        if v >= thresh:
                            S[i][j] = v
            # DP for max-weight monotone matching
            m, k = len(ga), len(gb)
            D = [[0.0] * (k + 1) for _ in range(m + 1)]
            for i in range(m - 1, -1, -1):
                for j in range(k - 1, -1, -1):
                    D[i][j] = max(D[i + 1][j], D[i][j + 1], S[i][j] + D[i + 1][j + 1] if S[i][j] else 0)
            i = j = 0
            while i < m and j < k:
                if S[i][j] and abs(D[i][j] - (S[i][j] + D[i + 1][j + 1])) < 1e-9:
                    n += self.add(ga[i], gb[j], kind)
                    i += 1
                    j += 1
                elif D[i][j] == D[i + 1][j]:
                    i += 1
                else:
                    j += 1
        return n

    def gaps(self):
        """Between consecutive matched pairs in link order, pair unmatched
        functions one-to-one when the counts agree and sizes are similar."""
        n = 0
        seq = sorted(self.ab.items())
        for (a1, b1), (a2, b2) in zip(seq, seq[1:]):
            if b2 <= b1:
                continue
            ga = [a for a in self.A.fstarts[bisect.bisect_right(self.A.fstarts, a1):
                                             bisect.bisect_left(self.A.fstarts, a2)] if a not in self.ab]
            gb = [b for b in self.B.fstarts[bisect.bisect_right(self.B.fstarts, b1):
                                             bisect.bisect_left(self.B.fstarts, b2)] if b not in self.ba]
            if not ga or len(ga) != len(gb):
                continue
            if all(self.similar(x, y, 0.5) for x, y in zip(ga, gb)):
                for x, y in zip(ga, gb):
                    n += self.add(x, y, 'neighbour')
        return n


def map_addr(M, x):
    """Map an A address to B. Returns (b_addr or None, how)."""
    A, B = M.A, M.B
    if x in M.ab:
        return M.ab[x], 'function ' + M.kind[x]
    fa = A.containing(x) if A.incode(x & ~1) else None
    if fa is not None:
        if fa not in M.ab:
            return None, 'inside unmatched function 0x%08X' % fa
        fb = M.ab[fa]
        FA, FB = A.funcs[fa], B.funcs[fb]
        if FA['hl'] == FB['hl']:
            return fb + (x - fa), 'offset in %s match' % M.kind[fa]
        # instruction index of x, then through the alignment
        pc, ia = fa, 0
        while pc < x:
            pc += ilen(A.d, pc - A.base)
            ia += 1
        sm = difflib.SequenceMatcher(None, FA['shape'], FB['shape'], autojunk=False)
        best = None
        for i, j, k in sm.get_matching_blocks():
            if i <= ia < i + k:
                best = (j + ia - i, 0)
                break
            if k and i + k <= ia:
                best = (j + k - 1, ia - (i + k - 1))   # last aligned insn before x
        if best is None:
            return None, 'no aligned insn in matched function 0x%08X->0x%08X' % (fa, fb)
        jb, extra = best
        pb = fb
        for _ in range(jb):
            pb += ilen(B.d, pb - B.base)
        if extra == 0:
            return pb, 'aligned insn in %s match (sim %.2f)' % (M.kind[fa], M.sim(fa, fb))
        return None, 'approx: %d insns after 0x%08X in %s match 0x%08X->0x%08X (sim %.2f)' % (
            extra, pb, M.kind[fa], fa, fb, M.sim(fa, fb))
    if x in M.data_ab:
        y = M.data_ab[x]
        n = sum(M.votes[x].values()) if x in getattr(M, 'votes', {}) else 0
        return y, 'data ref pair (%d votes)' % n
    if A.inrom(x):
        o = x - A.base
        # nearest paired anchor below, same bytes at the delta
        keys = getattr(M, '_dkeys', None)
        if keys is None:
            keys = M._dkeys = sorted(k for k in M.data_ab if A.inrom(k))
        i = bisect.bisect_right(keys, x) - 1
        win = A.d[o:o + 16]
        for k in keys[max(0, i - 3):i + 1][::-1]:
            if x - k < 0x800:
                y = M.data_ab[k] + (x - k)
                if B.inrom(y) and B.d[y - B.base:y - B.base + 16] == win:
                    return y, 'anchor 0x%08X%+#x, 16 bytes equal' % (k, x - k)
        # via code references: map each ldi:32 that loads x, read B's immediate
        idx = getattr(A, '_ldi', None)
        if idx is None:
            idx = A._ldi = collections.defaultdict(list)
            for pc, n, w in A.linear():
                if n == 6:
                    idx[A.w32(pc + 2)].append(pc)
        got = collections.Counter()
        for pc in idx.get(x, []):
            y, how = map_addr(M, pc)
            if y is not None and B.d[y - B.base] == 0x9F and (B.d[y - B.base + 1] & 0xF0) == 0x80:
                got[B.w32(y + 2)] += 1
        if got:
            y, v = got.most_common(1)[0]
            return y, 'via %d/%d mapped ldi:32 refs' % (v, len(idx[x]))
        for L in (16, 32, 64):
            pat = A.d[o:o + L]
            if len(set(pat)) < 3:
                continue
            j = B.d.find(pat)
            if j >= 0 and B.d.find(pat, j + 1) < 0:
                return B.base + j, 'unique content match (%d bytes)' % L
        return None, 'data, no anchor'
    return None, 'not mapped'


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('a')
    ap.add_argument('b')
    ap.add_argument('base', type=lambda s: int(s, 0))
    ap.add_argument('out')
    rng = lambda s: [tuple(int(x, 0) for x in r.split('-')) for r in s.split(',')]
    ap.add_argument('--a-code', type=rng)
    ap.add_argument('--b-code', type=rng)
    ap.add_argument('--json')
    ap.add_argument('--ram', type=rng, help='RAM ranges whose ldi:32 values are paired too')
    ap.add_argument('--map', nargs=2, metavar=('IN', 'OUT'),
                    help='map A addresses (first column of IN) to B; writes OUT tsv')
    args = ap.parse_args()
    A = Image(args.a, args.base, args.a_code)
    B = Image(args.b, args.base, args.b_code)
    A.ram = B.ram = args.ram
    for im, nm in ((A, 'A'), (B, 'B')):
        im.find_starts()
        im.build_funcs()
        print('%s: %d function starts, %d analysed' % (nm, len(im.starts), len(im.funcs)), file=sys.stderr)
    M = Matcher(A, B)
    log = []
    log.append(('exact', M.by_hash('hs', 'exact')))
    log.append(('loose', M.by_hash('hl', 'loose')))
    for it in range(8):
        c = M.propagate() + M.xref() + M.vtables()
        s = M.by_strings()
        h = M.by_hash('hs', 'exact') + M.by_hash('hl', 'loose')
        g = M.gaps()
        al = M.align_gaps()
        log.append(('round%d' % it, c, s, h, g, al))
        if not (c or s or h or g or al):
            break
    w = M.align_gaps(0.45, kind='aligned-weak')
    log.append(('weak', w, M.xref(), M.gaps()))
    for l in log:
        print(*l, file=sys.stderr)
    cnt = collections.Counter(M.kind.values())
    na = len(A.funcs)
    print('matched %d / %d A functions (%.1f%%), %d / %d B' % (
        len(M.ab), na, 100.0 * len(M.ab) / na, len(M.ba), len(B.funcs)), file=sys.stderr)
    bytes_a = sum(A.funcs[a]['size'] for a in A.funcs)
    bytes_m = sum(A.funcs[a]['size'] for a in M.ab)
    print('by bytes: %.1f%%' % (100.0 * bytes_m / bytes_a), file=sys.stderr)
    print(dict(cnt), file=sys.stderr)
    with open(args.out, 'w') as f:
        f.write('kx_addr\tkr_addr\tsize\tkr_size\tmatch_kind\tsimilarity\n')
        simv = {}
        for a in sorted(M.ab):
            b = M.ab[a]
            k = M.kind[a]
            v = 1.0 if k in ('exact', 'loose') else M.sim(a, b)
            simv[a] = v
            f.write('0x%08X\t0x%08X\t%d\t%d\t%s\t%.2f\n' % (a, b, A.funcs[a]['size'], B.funcs[b]['size'], k, v))
    lowsim = collections.Counter(M.kind[a] for a, v in simv.items() if v < 0.6)
    print('pairs with similarity < 0.6 by kind:', dict(lowsim), file=sys.stderr)
    if args.map:
        with open(args.map[1], 'w') as f:
            f.write('kx_addr\tkr_addr\thow\tlabel\n')
            for line in open(args.map[0]):
                if not line.strip() or line.startswith('#'):
                    continue
                parts = line.rstrip('\n').split('\t')
                x = int(parts[0], 16)
                y, how = map_addr(M, x)
                f.write('0x%08X\t%s\t%s\t%s\n' % (x, '0x%08X' % y if y is not None else '-', how,
                                                  '\t'.join(parts[1:])))
    if args.json:
        out = {
            'A_funcs': {hex(a): [f['end'], f['size'], f['strs'][:8]] for a, f in A.funcs.items()},
            'B_funcs': {hex(b): [f['end'], f['size'], f['strs'][:8]] for b, f in B.funcs.items()},
            'data_ab': {hex(x): y for x, y in M.data_ab.items()},
            'data_votes': {hex(x): [[y, v] for y, v in c.most_common(3)] for x, c in getattr(M, 'votes', {}).items()},
            'stats': {'log': log, 'kinds': dict(cnt), 'na': na, 'nb': len(B.funcs),
                      'matched': len(M.ab), 'bytes_a': bytes_a, 'bytes_m': bytes_m},
        }
        json.dump(out, open(args.json, 'w'))


if __name__ == '__main__':
    main()
