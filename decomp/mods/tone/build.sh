#!/bin/bash
# Build the audio test app as decomp/build/tone/DOOM.BIN (copy it to the card as APP/DOOM.BIN; Av held + MENU).
# Same toolchain as mods/doom: Softune on the box, two links, mkdoombin.py.  Nothing here gets flashed.
set -e
MOD=$(cd "$(dirname "$0")" && pwd); DEC=$(cd "$MOD/../.." && pwd); DOOM=$DEC/mods/doom
OUT=$DEC/build/tone; ST=$OUT/stage
KEY=${KEY:-$HOME/.ssh/id_ed25519}
BOX=${BOX:-kxbox}; BD=${BOXDIR:-kxdecomp-tone}
R="ssh -o ConnectTimeout=8 -i $KEY $BOX"; RS="rsync -az -e 'ssh -i $KEY'"

mkdir -p "$OUT"; rm -rf "$ST"; mkdir -p "$ST/src" "$ST/include"
cp "$MOD"/src/* "$ST/src/"
cp "$DEC/mods/app/src/kxapp.h" "$DEC/mods/app/src/app_font.h" "$DOOM/src/kx_audio.c" "$DOOM/src/kx_audio.h" "$ST/src/"   # Doom's output code
cp -R "$DOOM/tools" "$ST/"
sed -i '' 's|set -- src/\*.c src/\*.asm|set -- src/*.c|' "$ST/tools/boxcc.sh"   # no .asm files here

# sw.sh / inbox.sh (Wine and distrobox wrappers) live only on the box: take them from the Doom build dir
$R "mkdir -p $BD && cp -n kxdecomp-doom/sw.sh kxdecomp-doom/inbox.sh $BD/"
eval $RS --delete --exclude obj --exclude sw.sh --exclude inbox.sh --exclude link --exclude cc.log "$ST/" $BOX:$BD/
$R "cd $BD && ./inbox.sh 'cd ~/$BD && SECS=CODE_4+CONST+DATA ./tools/boxbuild.sh'" 2>&1 \
  | grep -v -e '\[ OK' -e 'Container' -e '^.0m$' > "$OUT/link.log" || true
eval $RS $BOX:$BD/cc.log "$OUT/cc.log"
grep FAIL "$OUT/cc.log" && { echo "compile failed (errors: $BOX:$BD/obj/*.err)"; exit 1; }
grep -E '\*\*\*' "$OUT/link.log" && { echo "link failed"; exit 1; }
eval $RS "$BOX:$BD/link/{a,b}.{bin,map}" "$OUT/"
python3 -I "$DOOM/tools/mkdoombin.py" "$OUT" | tee "$OUT/mkbin.log"
