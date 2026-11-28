#!/usr/bin/env python3
"""fsplit.py: find the functions in the K-x code region by recursive descent.

usage: fsplit.py MAIN_BIN FR_OPS OUT_FUNCTIONS [--report]

Entries come from, in order of trust:
  vector   reset vector and the interrupt table at TBR 0x10001C00
  call     direct CALL targets and `LDI:32 #f,Rx ; CALL @Rx` targets (found while descending)
  pointer  32-bit words anywhere in the image that point into code (vtables, callbacks)
  gap      the first address of an uncovered gap that descends cleanly (repeated until stable)
A function's body is every instruction reachable from its entry through branches (not calls),
including resolved switch jump tables. Descent stops at other entries: Softune never shares code.

Output, one line per function:
  START END SIZE SOURCE[,SOURCE] [flags]
END is the next function's start (or the start of the data that follows). Flags:
  data=N    bytes between the last reachable instruction and END that are not reached (data/padding)
  table=A   a switch jump table at A was resolved
"""
import sys, struct, bisect

BASE = 0x10000000
CODE_LO, CODE_HI = 0x100F0000, 0x10580000
RESET, TBR = 0x100F03BE, 0x10001C00


class Splitter:
    def __init__(self, img, ops):
        self.img, self.ops = img, ops
        self.entries = {}            # addr -> set of sources
        self.owner = {}              # instruction addr -> entry
        self.body = {}               # entry -> set of instruction addrs
        self.tables = {}             # entry -> list of table addrs
        self.blocked = {}            # entry -> branch targets that hit another entry
        self.calls = set()

    def h(self, a):
        o = a - BASE
        return self.img[o] << 8 | self.img[o + 1]

    def w(self, a):
        o = a - BASE
        return struct.unpack('>I', self.img[o:o + 4])[0]

    def dec(self, a):
        """(length, mnemonic, op16) or None."""
        if not (CODE_LO <= a < CODE_HI) or a & 1:
            return None
        op = self.h(a)
        n, mn = self.ops[op]
        if n == 0 or a + n > CODE_HI:
            return None
        return n, mn, op

    def descend(self, entry, stop):
        """Return (body set, call targets, tables) or None if the flow is invalid."""
        body, calls, tables, blocked = set(), set(), [], set()
        work, seen = [entry], set()
        while work:
            a = work.pop()
            explicit = True                            # first address of a work item is a branch/table target
            hist = []                                  # last few (addr, op, n) in this straight line
            while True:
                if a in seen:
                    break
                if a != entry and a in stop:
                    if explicit:
                        blocked.add(a)                 # a branch into another entry: maybe a false entry
                    break                              # (fall-through: noreturn call before the next function)
                explicit = False
                d = self.dec(a)
                if d is None:
                    return None
                n, mn, op = d
                seen.add(a); body.add(a)
                hi = op >> 8
                delayed = mn.endswith(':d')
                nxt = a + n
                if delayed:                            # delay slot: a valid 2-byte non-branch
                    ds = self.dec(nxt)
                    if ds is None or ds[0] != 2 or ds[1].startswith(('b', 'call', 'jmp', 'ret', 'int', 'reti')) \
                            or ds[1].startswith('ldi:') and ds[1] != 'ldi:8':
                        return None
                    body.add(nxt)                      # not `seen`: a branch may target the delay slot
                    nxt += 2
                hist.append((a, op, n))
                if op in (0x9720, 0x9730, 0x9F20):     # ret, reti, ret:d
                    break
                if 0xE0 <= hi <= 0xFF:                 # Bcc rel8 (E0-EF), Bcc:D (F0-FF)
                    cond = hi & 0xF
                    t = a + 2 + ((op & 0xFF) ^ 0x80) * 2 - 0x100
                    if cond == 1:                      # BNO: never taken
                        a = nxt; continue
                    work.append(t)
                    if cond == 0:                      # BRA
                        break
                    a = nxt; continue
                if 0xD0 <= hi <= 0xDF:                 # CALL rel11
                    t = a + 2 + ((op & 0x7FF) ^ 0x400) * 2 - 0x800
                    calls.add(t)
                    a = nxt; continue
                if (op & 0xFFF0) in (0x9710, 0x9F10) or (op & 0xFFF0) in (0x9700, 0x9F00):
                    r = op & 0xF
                    is_jmp = (op & 0xFFF0) in (0x9700, 0x9F00)
                    tgt = self.ldi32_before(hist[:-1], r)
                    if is_jmp:
                        tab = self.switch_table(hist[:-1], r)
                        if tab:
                            ta, targets = tab
                            tables.append(ta)
                            work.extend(targets)
                        elif tgt is not None and CODE_LO <= tgt < CODE_HI:
                            if tgt in stop:
                                calls.add(tgt)         # tail call, or a far branch into a false entry
                                blocked.add(tgt)
                            else:
                                work.append(tgt)       # BRA32 far branch inside the function
                        break
                    if tgt is not None:
                        calls.add(tgt)
                    a = nxt; continue
                a = nxt
        return body, calls, tables, blocked

    def ldi32_before(self, hist, r):
        """Value of `LDI:32 #v,Rr` among the last 3 instructions, if nothing else wrote Rr since."""
        for (a, op, n) in reversed(hist[-3:]):
            if n == 6 and (op & 0xFFF0) == 0x9F80:
                if (op & 0xF) == r:
                    return self.w(a + 2)
                continue
            if n == 2 and (op & 0xF) == r and (op >> 8) not in (0x10, 0x11, 0x12, 0x13, 0x14, 0x15, 0x16, 0x30,
                                                                   0x31, 0x32, 0x33, 0x34, 0x35, 0x36, 0x37,
                                                                   0xA8, 0xAA, 0xA9, 0xAB):
                return None
        return None

    def switch_table(self, hist, r):
        """LDI:32 #T,R13 ; LSL #2,Ri ; LD @(R13,Ri),Rr ; JMP @Rr  (R13 load may come a few instrs earlier)."""
        if not hist:
            return None
        a, op, n = hist[-1]
        if not (n == 2 and (op >> 8) == 0x00 and (op & 0xF) == r):   # LD @(R13,Rj),Ri  = 00ji
            return None
        T = None
        for (a2, op2, n2) in reversed(hist[-6:-1]):
            if n2 == 6 and op2 == 0x9F8D:
                T = self.w(a2 + 2); break
        if T is None or not (BASE <= T < BASE + len(self.img) - 4) or T & 3:
            return None
        jmp_at = a + 2
        targets = []
        for k in range(1024):
            v = self.w(T + 4 * k)
            if not (CODE_LO <= v < CODE_HI) or v & 1 or abs(v - jmp_at) > 0x10000:
                break
            targets.append(v)
        return (T, targets) if targets else None

    def add_entry(self, a, src):
        self.entries.setdefault(a, set()).add(src)

    def run(self):
        img = self.img
        self.add_entry(RESET, 'vector')
        for k in range(256):
            v = self.w(TBR + 4 * k)
            if CODE_LO <= v < CODE_HI and not v & 1:
                self.add_entry(v, 'vector')
        # Pass 1: descend from trusted entries, adding call targets until stable.
        self.converge()
        # Pass 2: pointer words outside any existing body. A data word must sit in a run of >= 2
        # code pointers (vtable, function table) or start with a prologue; LDI:32 operands always count.
        ldi_refs = set()
        for e, b in self.body.items():
            for x in b or ():
                if (self.h(x) & 0xFFF0) == 0x9F80:
                    ldi_refs.add(self.w(x + 2))
        isptr = lambda v: CODE_LO <= v < CODE_HI and not v & 1
        cands = set(v for v in ldi_refs if isptr(v))
        for o in range(0, len(img) - 7, 4):
            v, v2 = struct.unpack('>II', img[o:o + 8])
            if isptr(v) and (isptr(v2) or (o >= 4 and isptr(struct.unpack('>I', img[o - 4:o])[0]))):
                cands.add(v)
        for o in range(0, len(img) - 3, 4):
            v = struct.unpack('>I', img[o:o + 4])[0]
            if isptr(v) and self.prologue(v):
                cands.add(v)
        cov = self.coverage()
        for v in sorted(cands):
            if v in self.entries or cov[v - CODE_LO]:
                continue
            r = self.descend(v, self.entries)
            if r is None or self.overlaps(r[0], cov):
                continue
            self.add_entry(v, 'pointer')
            self.mark(r[0], cov)
        self.converge()
        self.merge_false_entries()
        # Pass 3: gaps. Try addresses near the start of each uncovered gap; repeat until stable.
        for _ in range(50):
            new = 0
            cov = self.coverage()
            for (g0, g1) in self.gaps(cov):
                for a in range(g0, min(g1, g0 + 64), 2):
                    r = self.descend(a, self.entries)
                    if r and not self.overlaps(r[0], cov) and max(r[0]) < g1:
                        self.add_entry(a, 'gap'); self.mark(r[0], cov); new += 1
                        break
            if not new:
                break
            self.converge()
            self.merge_false_entries()

    def merge_false_entries(self):
        """An entry with only pointer/gap evidence that another function branches into is a label of
        that function (switch case, far-branch target): drop it and re-descend the brancher."""
        for _ in range(20):
            weak = lambda t: t in self.entries and self.entries[t] <= {'pointer', 'gap'}
            drop, redo = set(), set()
            for e, bl in self.blocked.items():
                if self.body.get(e) is None:
                    continue
                for t in bl:
                    if weak(t):
                        drop.add(t); redo.add(e)
            if not drop:
                return
            for t in drop | redo:
                b = self.body.pop(t, None)
                for x in b or ():
                    if self.owner.get(x) == t:
                        del self.owner[x]
                self.blocked.pop(t, None); self.tables.pop(t, None)
            for t in drop:
                del self.entries[t]
            self.converge()

    def prologue(self, a):
        if not (CODE_LO <= a < CODE_HI):
            return False
        op = self.h(a)
        return op == 0x1781 or (op >> 8) in (0x0F, 0x8F)          # ST RP,@-R15 / ENTER / STM1

    def overlaps(self, body, cov):
        for x in body:
            n = self.ops[self.h(x)][0]
            if any(cov[x - CODE_LO:x - CODE_LO + n]):
                return True
        return False

    def mark(self, body, cov):
        for x in body:
            n = self.ops[self.h(x)][0]
            cov[x - CODE_LO:x - CODE_LO + n] = b'\1' * n

    def converge(self):
        """Descend every entry without a body; new call targets become entries. A new entry that lands
        inside an existing body splits it: that body is dropped and re-descended (now stopping there)."""
        pending = [e for e in self.entries if e not in self.body]
        while pending:
            new = []
            for e in sorted(set(pending)):
                if e in self.body:
                    continue
                r = self.descend(e, self.entries)
                if r is None:
                    self.body[e] = None; continue
                body, calls, tables, blocked = r
                self.body[e] = body
                self.tables[e] = tables
                self.blocked[e] = blocked
                for x in body:
                    self.owner.setdefault(x, e)
                for c in calls:
                    if c in self.entries:
                        self.entries[c].add('call')
                    elif CODE_LO <= c < CODE_HI:
                        self.add_entry(c, 'call'); new.append(c)
            pending = []
            for c in new:
                o = self.owner.get(c)
                if o is not None and o != c and self.body.get(o):
                    for x in self.body[o]:
                        if self.owner.get(x) == o:
                            del self.owner[x]
                    del self.body[o]
                    pending.append(o)
                pending.append(c)

    def coverage(self):
        cov = bytearray(CODE_HI - CODE_LO)
        for e, b in self.body.items():
            if not b:
                continue
            for x in b:
                n = self.ops[self.h(x)][0]
                cov[x - CODE_LO:x - CODE_LO + n] = b'\1' * n
        return cov

    def gaps(self, cov):
        out, a = [], 0
        n = len(cov)
        while a < n:
            if cov[a]:
                a += 1; continue
            b = a
            while b < n and not cov[b]:
                b += 1
            out.append((CODE_LO + a, CODE_LO + b))
            a = b
        return out


def main():
    binp, opsp, outp = sys.argv[1:4]
    img = open(binp, 'rb').read()
    ops = {}
    for l in open(opsp):
        o, n, mn = l.split()
        ops[int(o, 16)] = (int(n), mn)
    s = Splitter(img, ops)
    s.run()
    good = sorted(e for e, b in s.body.items() if b)
    bad = sorted(e for e, b in s.body.items() if not b)
    cov = s.coverage()
    with open(outp, 'w') as f:
        for i, e in enumerate(good):
            b = s.body[e]
            last = max(b); last_end = last + s.ops[s.h(last)][0]
            nxt = good[i + 1] if i + 1 < len(good) else CODE_HI
            end = nxt
            unreached = sum(1 for k in range(last_end - CODE_LO, min(end, CODE_HI) - CODE_LO) if not cov[k])
            flags = []
            if end - last_end > 0:
                flags.append('data=%d' % (end - last_end))
            for t in s.tables.get(e, []):
                flags.append('table=0x%08X' % t)
            f.write('0x%08X 0x%08X %6d %s %s\n' % (e, end, end - e, ','.join(sorted(s.entries[e])), ' '.join(flags)))
    # instruction starts of every reached body, one byte per halfword of the code range (1 = start)
    starts = bytearray((CODE_HI - CODE_LO) // 2)
    for e in good:
        for x in s.body[e]:
            starts[(x - CODE_LO) // 2] = 1
    open(outp + '.starts', 'wb').write(starts)
    total = CODE_HI - CODE_LO
    src = {}
    for e in good:
        for x in s.entries[e]:
            src[x] = src.get(x, 0) + 1
    print('functions %d (invalid entries %d); by source %s' % (len(good), len(bad), src))
    print('code bytes reached %d of %d (%.1f%%)' % (sum(cov), total, 100.0 * sum(cov) / total))
    if '--report' in sys.argv:
        gaps = s.gaps(cov)
        big = sorted(gaps, key=lambda g: g[0] - g[1])[:15]
        print('largest unreached gaps:')
        for g0, g1 in big:
            print('  0x%08X-0x%08X %d' % (g0, g1, g1 - g0))
        print('invalid entries (first 20):', ' '.join('0x%08X' % e for e in bad[:20]))


if __name__ == '__main__':
    main()
