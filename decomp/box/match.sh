#!/bin/bash
# match.sh NAME: compile src/NAME.* alone, link it at its @fw address, write build/m/NAME.bin and .addr
set -e
cd "$(dirname "$0")"
N=$1
python3 tools/cbuild.py --only "$N" || exit 1
cd build/m/$N
SC=$(awk '{printf "%s%s=%s", (NR>1?",":""), $1, $2}' layout.txt)
rm -f m.abs m.mhx
timeout 300 ../../../sw.sh flnk911s -cpu MB91680 -a -nl -Xset_rora -sc "$SC" $(cat df.txt) -o m.abs -m m.map $N.obj 2>&1 | grep -v -e '^$' -e W1501U | head -20 || true
timeout 300 ../../../sw.sh f2ms -o m.mhx m.abs >/dev/null 2>&1
python3 - "$N" <<'PY'
import sys
name = sys.argv[1]
recs = {}
for l in open('m.mhx'):
    l = l.strip()
    if l[:2] == 'S3':
        n = int(l[2:4], 16); a = int(l[4:12], 16); d = bytes.fromhex(l[12:2 + 2 * (n + 1) - 2])
        for i, b in enumerate(d): recs[a + i] = b
img = open('../../../fw/kx103_main.bin', 'rb').read()
out = []
for l in open('holes.txt'):
    p = l.split(); a, size, sec = int(p[0], 16), int(p[1], 16), p[4]
    mine = bytes(recs.get(a + i, 0) for i in range(size))
    fw = img[a - 0x10000000:a - 0x10000000 + size]
    diff = [i for i in range(size) if mine[i] != fw[i]]
    open('%s_%s.bin' % (name, sec), 'wb').write(mine)
    print('%s %s 0x%08X size 0x%X: %s' % (name, sec, a, size, 'MATCH' if not diff else '%d bytes differ, first at +0x%X' % (len(diff), diff[0])))
PY
