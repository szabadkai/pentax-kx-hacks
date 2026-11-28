#!/bin/bash
# boxcc.sh (runs on the build box inside the kxsim distrobox): compile every C file in src/ to obj/ with Softune
# (src/*.asm: fasm911s only).
#   fcc911s -S, then the CALL32:D fix-up (fasm911s rejects "CALL32:D #imm,Rn": LDI:32 + CALL:D @Rn), then fasm911s.
# Usage: boxcc.sh [file.c ...]   (default: all of src/*.c); -j from $J (default 6).
cd "$(dirname "$0")/.."
J=${J:-6}
OPTS="-cpu MB91680 -O4 -K SPEED -K LONGADDRESS -B -K LONGLONG -K SCHAR -D__KX__ -DCMAP256 -DDOOMGENERIC_RESX=320 -DDOOMGENERIC_RESY=200 -I include"
mkdir -p obj
one() {
  f=$1
  if [ "${f%.asm}" != "$f" ]; then
    b=$(basename "${f%.asm}"); rm -f obj/$b.obj obj/$b.err
    ./sw.sh fasm911s -cpu MB91680 -XV -w 0 -o obj/$b.obj "$f" > obj/$b.err 2>&1
    if [ ! -s obj/$b.obj ] || grep -q '^\*\*\* .* E' obj/$b.err; then echo "FAIL asm $b"; return 1; fi
    echo "ok $b"; return 0
  fi
  b=$(basename "${f%.c}")
  rm -f obj/$b.s obj/$b.asm obj/$b.obj obj/$b.err
  ./sw.sh fcc911s $OPTS $EXTRA -w 0 -S -o obj/$b.s "$f" > obj/$b.err 2>&1
  if [ ! -s obj/$b.s ]; then echo "FAIL compile $b"; return 1; fi
  python3 tools/fixasm.py obj/$b.s obj/$b.asm
  ./sw.sh fasm911s -cpu MB91680 -XV -w 0 -o obj/$b.obj obj/$b.asm >> obj/$b.err 2>&1
  if [ ! -s obj/$b.obj ] || grep -q '^\*\*\* .* E' obj/$b.err; then echo "FAIL asm $b"; return 1; fi
  echo "ok $b"
}
export -f one; export OPTS EXTRA
if [ $# = 0 ]; then set -- src/*.c src/*.asm; rm -f obj/*; fi
printf '%s\n' "$@" | xargs -P "$J" -I{} bash -c 'one {}'
