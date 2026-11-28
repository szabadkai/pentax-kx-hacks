#!/bin/bash
# Build DOOM.BIN = the NES runtime + recompiled game for the K-x app launcher.  SIMULATION ONLY: never flash anything.
#
#   ROM=path/to/game.nes ./build.sh     recompile that ROM (your own dump; default rom/GAME.NES), compile and link on
#                                       the box (Softune) -> decomp/build/nes/DOOM.BIN
#   ./build.sh                          without rom/GAME.NES: the self-made test ROM (test/ppurom.py)
#
# The generated C and the ROM stay local (build/, rom/ and gen/ are git-ignored).  Card: APP/DOOM.BIN + APP/GAME.NES.
set -e
MOD=$(cd "$(dirname "$0")" && pwd); DEC=$(cd "$MOD/../.." && pwd)
DOOM=$DEC/mods/doom
OUT=$DEC/build/nes; ST=$OUT/stage
BOX=${BOX:-kxbox}; BD=${BOXDIR:-kxdecomp-nes}
R="ssh -o ConnectTimeout=8 $BOX"; RS="rsync -az -e ssh"
mkdir -p "$OUT"
ROM=${ROM:-$MOD/rom/GAME.NES}
if [ ! -f "$ROM" ]; then
  ROM=$OUT/TEST.NES; python3 -I "$MOD/test/ppurom.py" "$ROM"; echo "no rom/GAME.NES: using the test ROM"
fi
cp "$ROM" "$OUT/GAME.NES"
python3 -I "$MOD/tools/recomp.py" "$ROM" "$OUT/gen" ${HINTS:+--hints "$HINTS"} | tee "$OUT/recomp.log"

rm -rf "$ST"; mkdir -p "$ST/src"
cp "$MOD"/src/*.c "$MOD"/src/*.h "$OUT"/gen/*.c "$OUT"/gen/*.h "$MOD"/kx/*.c "$ST/src/"
cp "$DOOM"/src/kx_cache.c "$DOOM"/src/kx_libc.c "$DOOM"/src/kx_shutter.c "$DOOM"/src/kx_audio.c "$DOOM"/src/kx_audio.h "$DOOM"/src/kx_doom.h "$ST/src/"
cp "$DEC/mods/app/src/kxapp.h" "$DEC/mods/app/src/app_font.h" "$ST/src/"
cp -R "$DOOM/include" "$DOOM/tools" "$ST/"
sed -i '' 's|^cd "$(dirname "$0")/.."$|&; shopt -s nullglob   # no src/*.asm here|' "$ST/tools/boxcc.sh"

$R "mkdir -p $BD" && eval $RS --delete --exclude obj --exclude sw.sh --exclude inbox.sh --exclude t --exclude link --exclude cc.log "$ST/" $BOX:$BD/
# the box helpers (Softune wrapper, distrobox entry) come from the Doom build directory
$R "cd $BD && cp -n ~/kxdecomp-doom/sw.sh ~/kxdecomp-doom/inbox.sh . 2>/dev/null; ./inbox.sh 'cd ~/$BD && ./tools/boxbuild.sh'" 2>&1 \
  | grep -v -e '\[ OK' -e 'Container' -e '^.0m$' > "$OUT/link.log" || true
eval $RS $BOX:$BD/cc.log "$OUT/cc.log"
grep -c '^ok' "$OUT/cc.log" | sed 's/^/compiled: /'; grep FAIL "$OUT/cc.log" && { echo "compile failed (errors: $BOX:$BD/obj/*.err)"; exit 1; }
grep -E '\*\*\*' "$OUT/link.log" && { echo "link failed"; exit 1; }
eval $RS "$BOX:$BD/link/{a,b}.{bin,map}" "$OUT/"
python3 -I "$DOOM/tools/mkdoombin.py" "$OUT" | tee "$OUT/mkbin.log"
