#!/usr/bin/env python3
"""cbuild.py: compile decompiled C/C++ in src/ with Softune and prepare it for the firmware link.

Each source file names where its output goes with header comments:
    /* @fw code  0x1054B6A8 */      the CODE section is placed here (required if the file has code)
    /* @fw const 0x105E76E0 */      the CONST section (switch tables, literals), if it has one
    /* @fw opts  -O4 -K SPEED */    optional: replaces the default compiler options

Outputs (in build/c/): <name>.asm (post-processed), <name>.obj, and
    holes.txt   "0xSTART 0xSIZE  # name section" for fr2sft.py
    layout.txt  "SECTION 0xADDR" for the linker
    df.txt      "-df" arguments resolving external symbols from symbols.txt
Run on the box (needs ../sw.sh). Exit status 1 if anything failed.
"""
import os, re, subprocess, sys, glob

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SW = os.path.join(ROOT, 'sw.sh')
DEFAULT_OPTS = '-cpu MB91680 -O4 -K SPEED -K LONGADDRESS'
OUT = os.path.join(ROOT, 'build', 'c')


def run(cmd, cwd):
    r = subprocess.run(cmd, cwd=cwd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors='replace')
    return r.returncode, r.stdout


def load_symbols():
    syms = {}
    p = os.path.join(ROOT, 'symbols.txt')
    if os.path.exists(p):
        for l in open(p):
            f = l.split('#')[0].split()
            if len(f) >= 2:
                syms[f[0]] = int(f[1], 0)
    return syms


def main():
    """--only NAME: build just src/NAME.* into build/m/ (match loop); unknown externs become 0."""
    global OUT
    only = sys.argv[sys.argv.index('--only') + 1] if '--only' in sys.argv else None
    if only:
        OUT = os.path.join(ROOT, 'build', 'm', only)      # per file, so parallel match loops don't collide
    os.makedirs(OUT, exist_ok=True)
    syms = load_symbols()
    holes, layout, dfs, ok, pending = [], [], {}, True, []
    all_defined = set()
    srcs = sorted(glob.glob(os.path.join(ROOT, 'src', '*.c')) + glob.glob(os.path.join(ROOT, 'src', '*.cpp')))
    if only:
        srcs = [x for x in srcs if os.path.splitext(os.path.basename(x))[0] == only]
    for f in glob.glob(os.path.join(OUT, '*')):     # stale objects would be linked too
        os.remove(f)
    defined_all = set()                               # globals any C file defines: resolved by the linker
    for src in srcs:
        name = os.path.splitext(os.path.basename(src))[0]
        text = open(src, errors='replace').read()
        place = {k: int(v, 16) for k, v in re.findall(r'@fw\s+(code|const)\s+0x([0-9A-Fa-f]+)', text)}
        m = re.search(r'@fw\s+opts\s+([^*\n]+)', text)
        opts = ('-cpu MB91680 ' + m.group(1).strip()) if m else DEFAULT_OPTS
        if not place:
            print('%s: no "@fw code" or "@fw const" address, skipped' % name); ok = False; continue
        s_raw = os.path.join(OUT, name + '.s')
        rc, out = run([SW, 'fcc911s'] + opts.split() + ['-S', '-o', s_raw, src], OUT)
        if rc or not os.path.exists(s_raw):
            print('%s: compile failed\n%s' % (name, out)); ok = False; continue
        # Post-process: one CODE and one CONST section per file, named after their firmware address.
        # RAM sections (DATA, INIT, ...) are dropped: their labels become imports pinned by "@fw ram".
        ram = {k: int(v, 16) for k, v in re.findall(r'(\w+)=0x([0-9A-Fa-f]+)', ' '.join(re.findall(r'@fw\s+ram\s+([^*\n]+)', text)))}
        asm, kinds, defined, globs, ramdefs = [], set(), set(), set(), set()
        cur_kind = None
        for l in open(s_raw, errors='replace'):
            m = re.match(r'\s*\.section\s+(\w+)\s*,\s*(\w+)', l, re.I)
            if m:
                kind = m.group(2).upper()
                cur_kind = kind
                if kind not in ('CODE', 'CONST'):
                    continue
                kinds.add(kind)
                sec = ('F_%08X' if kind == 'CODE' else 'K_%08X') % place.get(kind.lower(), 0)
                asm.append('\t.section\t%s, %s, align=%s\n' % (sec, kind, 2 if kind == 'CODE' else 4))
                continue
            if cur_kind not in (None, 'CODE', 'CONST'):        # inside a RAM section
                m = re.match(r'^(\w+):', l)
                if m:
                    ramdefs.add(m.group(1))
                elif re.match(r'\s*\.global\s', l, re.I):
                    globs.add(l.split()[1]); asm.append(l)
                continue
            # The firmware's functions sit at 2-aligned addresses: Pentax's build did not pad them to 4.
            if re.match(r'\s*\.align\s+4\s*$', l) and cur_kind == 'CODE':
                l = '\t.align\t2\n'
            m = re.match(r'\s*\.global\s+(\w+)', l, re.I)
            if m:
                globs.add(m.group(1))
            m = re.match(r'^(\w+):', l)
            if m:
                defined.add(m.group(1))
            asm.append(l)
        code_text = ''.join(asm)
        for r in sorted(ramdefs):
            if not re.search(r'(?<![\w])' + re.escape(r) + r'(?![\w])', code_text):
                continue                                     # only referenced from other RAM data
            if r not in ram:
                print('%s: RAM symbol %s needs an "@fw ram %s=0x..." address' % (name, r, r)); ok = False
            # compiler-local labels (LS_0 ...) repeat in every file: give them a per-file name
            g = r if r.startswith('_') else '%s__%s' % (name, r)
            if g != r:
                pat = re.compile(r'(?<![\w])' + re.escape(r) + r'(?![\w])')
                asm = [pat.sub(g, x) for x in asm]
            at = next((i + 1 for i, x in enumerate(asm) if '.program' in x), 0)
            asm.insert(at, '\t.global\t%s\n' % g)
            globs.add(g)
            if r in ram:
                syms[g] = ram[r]
        if 'CODE' in kinds and 'code' not in place:
            print('%s: has a CODE section but no "@fw code" address' % name); ok = False; continue
        if 'CONST' in kinds and 'const' not in place:
            print('%s: has a CONST section but no "@fw const" address' % name); ok = False; continue
        a = os.path.join(OUT, name + '.asm')
        open(a, 'w').write(''.join(asm))
        rc, out = run([SW, 'fasm911s', '-cpu', 'MB91680', '-XV', '-w', '0', '-l', '-linf', 'OFF', '-pw', '200',
                       '-o', name + '.obj', name + '.asm'], OUT)
        if rc or '*** ' in out and ' E' in out:
            print('%s: assemble failed\n%s' % (name, out)); ok = False; continue
        lst = open(os.path.join(OUT, name + '.lst'), errors='replace').read()
        for sec, size in re.findall(r'\d+\s+([FK]_[0-9A-F]{8})[ .]*([0-9A-F]{8})\s', lst):
            addr = int(sec[2:], 16)
            holes.append((addr, int(size, 16), name, sec))
            layout.append((sec, addr))
        all_defined |= defined
        body = ''.join(x for x in asm if not re.match(r'\s*\.global', x, re.I))
        used = {g for g in globs if re.search(r'(?<![\w])' + re.escape(g) + r'(?![\w])', body)}
        defined_all |= globs & defined
        pending.append((name, (globs - defined) & used))
        print('%s: ok  %s' % (name, '  '.join('%s+0x%X' % (h[3], h[1]) for h in holes if h[2] == name)))
    for name, ext in pending:
        for g in sorted(ext - defined_all):
            if g in syms:
                dfs[g] = syms[g]
            elif only:
                dfs[g] = 0
                print('%s: external %s unknown (linked as 0)' % (name, g))
            else:
                print('%s: external %s not in symbols.txt' % (name, g)); ok = False
    with open(os.path.join(OUT, 'holes.txt'), 'w') as f:
        for addr, size, name, sec in sorted(holes):
            f.write('0x%08X 0x%X  # %s %s\n' % (addr, size, name, sec))
    with open(os.path.join(OUT, 'layout.txt'), 'w') as f:
        for sec, addr in sorted(layout, key=lambda x: x[1]):
            f.write('%s 0x%08X\n' % (sec, addr))
    with open(os.path.join(OUT, 'df.txt'), 'w') as f:
        for g, v in sorted(dfs.items()):
            if g in all_defined:
                continue                                   # now defined in C: the ROM address is not needed
            f.write('-df %s=0x%08X\n' % (g, v))
    sys.exit(0 if ok else 1)


if __name__ == '__main__':
    main()
