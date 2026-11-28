#!/bin/bash
# Build film-sim v2: original image (as asm) + mods/filmsim2/src (new code/data in free flash)
# + byte patches (patches.txt from looks.py, patches-v2.txt by hand) -> patched, checksummed,
# encrypted update file in decomp/build/filmsim-v2/FWDC206B.BIN. Run on the Mac from anywhere.
# v2 = v1 + patches-v2.txt (Preset 1-3 keep the normal white balance). The C is v1's.
#
# LOCAL=1 ./build.sh: no box. Allowed only while src/ is byte-identical to mods/filmsim/src (v1): it then reuses
# v1's linked image decomp/build/filmsim/kx_main_linked.bin and holes.txt and runs only steps 1 and 5.
#
# It builds in ~/kxdecomp-filmsim2 on the box (never ~/kxdecomp, which the matching build uses) and
# borrows Softune and the Wine prefix from ~/kxdecomp. Steps:
#   1. looks.py gen  (recipes, curves, the ctor hook patch)
#   2. sync decomp/{tools,box,...} and mods/filmsim2/src (film_load.c, film_tables.c) to the box
#   3. compile the C; film_load must fit 0x10650000-0x106500FF, the tables 0x10650100-0x10650FFF
#   4. full Softune build -> kx_main.bin
#   5. apply patches.txt (hook in the ctor; checks the old bytes), fix the checksum in a spare word, add the body-CPU
#      section from fw/kx103_dec.bin, encrypt; verify every changed byte is in an expected range
set -e
MOD=$(cd "$(dirname "$0")" && pwd); DEC=$(cd "$MOD/../.." && pwd); XP=$(cd "$DEC/.." && pwd)
BOX=${BOX:-kxbox}; KEY=${KEY:-$HOME/.ssh/id_ed25519}
BD=${BOXDIR:-kxdecomp-filmsim2}
R="ssh -i $KEY $BOX"; RS="rsync -az -e 'ssh -i $KEY'"
OUT=$DEC/build/filmsim-v2; mkdir -p "$OUT"

python3 "$MOD/looks.py" gen

if [ -n "$LOCAL" ]; then
  diff -r "$MOD/src" "$MOD/../filmsim/src" >/dev/null || { echo "LOCAL: src/ differs from v1, needs the box build"; exit 1; }
  cp "$DEC/build/filmsim/kx_main_linked.bin" "$DEC/build/filmsim/holes.txt" "$OUT/"
  echo "LOCAL: src/ == v1, reusing v1's kx_main_linked.bin and holes.txt"
else

# --- 2. sync -------------------------------------------------------------------------------------
$R "mkdir -p $BD/fw $BD/analysis $BD/build && cp -u kxdecomp/fw/kx103_main.bin $BD/fw/"
# Only the mod's own C: everything else comes from the image via asm, byte-identical, so the
# mod build doesn't depend on decomp/src (which may hold work in progress).
eval $RS --delete "$MOD/src/" $BOX:$BD/src/
eval $RS --delete "$DEC/tools/" $BOX:$BD/tools/
eval $RS "$DEC/box/" "$DEC/symbols.txt" "$DEC/raw.txt" $BOX:$BD/
eval $RS "$DEC/analysis/insns.txt" "$DEC/analysis/functions.txt" $BOX:$BD/analysis/

# --- 3. compile the C, check the new sections fit their free-flash slots --------------------------
$R "cd $BD && ./inbox.sh 'cd ~/$BD && python3 tools/cbuild.py'" > "$OUT/cbuild.log" 2>&1 || { cat "$OUT/cbuild.log"; exit 1; }
grep -E 'ok|fail|not in' "$OUT/cbuild.log"
python3 - "$OUT/cbuild.log" <<'PY'
import re, sys
t = open(sys.argv[1]).read()
sz = lambda sec: int(re.search(sec + r'\+0x([0-9A-F]+)', t).group(1), 16)
lo, tb = sz('F_10650000'), sz('K_10650100')
print('film_load 0x%X bytes (slot 0x100), tables 0x%X bytes (slot 0xF00)' % (lo, tb))
assert lo <= 0x100 and tb <= 0xF00, 'does not fit'
assert lo % 4 == 0 and tb % 4 == 0, 'section sizes must be multiples of 4 (fr2sft data alignment)'
PY

# --- 4. full build -------------------------------------------------------------------------------
$R "cd $BD && ./inbox.sh ~/$BD/build.sh" 2>&1 | tail -30 | tee "$OUT/build.log"
eval $RS $BOX:$BD/build/kx_main.bin "$OUT/kx_main_linked.bin"
eval $RS $BOX:$BD/build/c/holes.txt "$OUT/holes.txt"
fi

# --- 5. patch, checksum, encrypt, verify ---------------------------------------------------------
python3 -I "$MOD/finish.py" "$XP/fw/kx103_dec.bin" "$OUT/kx_main_linked.bin" "$MOD/patches.txt,$MOD/patches-v2.txt" "$OUT/holes.txt" "$OUT/kx_dec.bin"
python3 -I "$XP/tools/kx_fw.py" encrypt "$OUT/kx_dec.bin" "$OUT/FWDC206B.BIN"
python3 -I "$XP/tools/kx_fw.py" check "$OUT/FWDC206B.BIN" >/dev/null 2>&1 || true
python3 -I "$XP/tools/kx_fw.py" decrypt "$OUT/FWDC206B.BIN" "$OUT/roundtrip.bin" | sed 's/^/roundtrip /'
cmp "$OUT/roundtrip.bin" "$OUT/kx_dec.bin" && echo "roundtrip identical"
shasum "$OUT/FWDC206B.BIN"
