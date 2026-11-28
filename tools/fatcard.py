#!/usr/bin/env python3
"""Tiny FAT32 tool for simulator card images (MBR + one FAT32 partition, or a bare volume).

  fatcard.py IMG ls [PATH]          list a directory (default root)
  fatcard.py IMG put HOSTFILE NAME  write HOSTFILE into the root as 8.3 NAME (replaces an existing NAME)
  fatcard.py IMG get NAME OUT       copy root file NAME out
  fatcard.py IMG rm NAME            delete root file NAME
  fatcard.py IMG getall PREFIX DIR  copy every root file whose name starts with PREFIX into DIR

Root directory only for put/rm (that is where MODSET.492 and the KB492* backups live).
"""
import os, struct, sys


class Fat:
    def __init__(s, path):
        s.f = open(path, 'r+b')
        mbr = s.rd(0, 512)
        bare = mbr[0] in (0xEB, 0xE9)
        s.p0 = 0 if bare else struct.unpack_from('<I', mbr, 0x1C6)[0] * 512
        b = s.rd(s.p0, 512)
        s.bps, s.spc = struct.unpack_from('<H', b, 11)[0], b[13]
        rsv, s.nf = struct.unpack_from('<H', b, 14)[0], b[16]
        s.fsz = struct.unpack_from('<I', b, 36)[0]
        s.root = struct.unpack_from('<I', b, 44)[0]
        s.fat0 = s.p0 + rsv * s.bps
        s.data = s.fat0 + s.nf * s.fsz * s.bps
        s.cs = s.spc * s.bps
        s.ncl = (s.fsz * s.bps) // 4

    def rd(s, o, n):
        s.f.seek(o); return s.f.read(n)

    def wr(s, o, b):
        s.f.seek(o); s.f.write(b)

    def nxt(s, c):
        return struct.unpack('<I', s.rd(s.fat0 + 4 * c, 4))[0] & 0x0FFFFFFF

    def setfat(s, c, v):
        for i in range(s.nf):
            s.wr(s.fat0 + i * s.fsz * s.bps + 4 * c, struct.pack('<I', v))

    def co(s, c):
        return s.data + (c - 2) * s.cs

    def chain(s, c):
        r = []
        while 2 <= c < 0x0FFFFFF8 and len(r) < 1 << 22:
            r.append(c); c = s.nxt(c)
        return r

    def entries(s, dc):
        """(offset, name, attr, cluster, size) for live short entries."""
        for cl in s.chain(dc):
            blk = s.rd(s.co(cl), s.cs)
            for i in range(0, s.cs, 32):
                e = blk[i:i + 32]
                if e[0] == 0: return
                if e[0] == 0xE5 or e[11] == 0x0F: continue
                base, ext = e[0:8].decode('latin1').rstrip(), e[8:11].decode('latin1').rstrip()
                nm = base + ('.' + ext if ext else '')
                clu = struct.unpack_from('<H', e, 20)[0] << 16 | struct.unpack_from('<H', e, 26)[0]
                yield s.co(cl) + i, nm, e[11], clu, struct.unpack_from('<I', e, 28)[0]

    def find(s, path):
        c = s.root; hit = None
        for part in [p for p in path.split('/') if p]:
            hit = None
            for e in s.entries(c):
                if e[1].upper() == part.upper(): hit = e; break
            if hit is None: return None
            c = hit[3]
        return hit

    def free_slot(s, dc):
        for cl in s.chain(dc):
            blk = s.rd(s.co(cl), s.cs)
            for i in range(0, s.cs, 32):
                if blk[i] in (0, 0xE5): return s.co(cl) + i
        raise SystemExit('root directory full')

    def alloc(s, n):
        out, c = [], 2
        fat = s.rd(s.fat0, s.fsz * s.bps)
        while len(out) < n:
            if c >= s.ncl: raise SystemExit('card full')
            if struct.unpack_from('<I', fat, 4 * c)[0] & 0x0FFFFFFF == 0: out.append(c)
            c += 1
        for a, b in zip(out, out[1:] + [0x0FFFFFFF]): s.setfat(a, b)
        return out

    def rm(s, name):
        e = s.find(name)
        if not e: return False
        for c in s.chain(e[3]): s.setfat(c, 0)
        s.wr(e[0], b'\xE5')
        return True

    def put(s, data, name):
        s.rm(name)
        base, _, ext = name.upper().partition('.')
        n83 = base.ljust(8)[:8].encode() + ext.ljust(3)[:3].encode()
        cl = s.alloc(max(1, -(-len(data) // s.cs))) if data else []
        for i, c in enumerate(cl):
            s.wr(s.co(c), data[i * s.cs:(i + 1) * s.cs].ljust(s.cs, b'\0'))
        first = cl[0] if cl else 0
        # date 2026-11-05 12:00
        d = ((2026 - 1980) << 9) | (11 << 5) | 5; t = 12 << 11
        ent = n83 + bytes([0x20, 0, 0]) + struct.pack('<HHHHHHHI', t, d, d, first >> 16, t, d, first & 0xFFFF, len(data))
        s.wr(s.free_slot(s.root), ent)

    def get(s, name):
        e = s.find(name)
        if not e: raise SystemExit('no ' + name)
        out = b''.join(s.rd(s.co(c), s.cs) for c in s.chain(e[3]))
        return out[:e[4]]


def main(a):
    f = Fat(a[0]); cmd = a[1]
    if cmd == 'ls':
        dc = f.root if len(a) < 3 else f.find(a[2])[3]
        for e in f.entries(dc): print('%-12s %s %10d  cl=%d' % (e[1], 'D' if e[2] & 0x10 else ' ', e[4], e[3]))
    elif cmd == 'put':
        f.put(open(a[2], 'rb').read(), a[3])
    elif cmd == 'get':
        open(a[3], 'wb').write(f.get(a[2]))
    elif cmd == 'rm':
        print('removed' if f.rm(a[2]) else 'not found')
    elif cmd == 'getall':
        os.makedirs(a[3], exist_ok=True)
        for e in list(f.entries(f.root)):
            if e[1].upper().startswith(a[2].upper()) and not e[2] & 0x10:
                open(os.path.join(a[3], e[1]), 'wb').write(f.get(e[1])); print(e[1], e[4])
    f.f.close()


if __name__ == '__main__':
    main(sys.argv[1:])
