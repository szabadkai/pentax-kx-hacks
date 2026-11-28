#!/bin/bash
# Build the aflens mod (per-lens AF fine adjustment).  SIMULATION ONLY: the output is for the K-x simulator.
#
#   ./build.sh            aflens alone        -> decomp/build/aflens/FWDC206B.BIN
#   ./build.sh combined   film-sim + aflens   -> decomp/build/aflens-filmsim/FWDC206B.BIN
#
# Same pipeline as mods/filmsim/build.sh: original image as asm + this mod's C (+ film-sim's C for "combined")
# compiled with Softune in ~/kxdecomp-aflens on the box (Softune and the Wine prefix are borrowed read-only
# from ~/kxdecomp through sw.sh), then finish.py applies the patches (old bytes checked; {_symbol} values from
# the linker map), fixes the checksum, appends the body-CPU section and refuses any byte outside the allowed
# ranges; then encrypt and round-trip decrypt.
# The box is shared: the full build only starts when its 1-minute load is <= 9 (waits up to 10 min).
set -e
MODE=${1:-aflens}
MOD=$(cd "$(dirname "$0")" && pwd); DEC=$(cd "$MOD/../.." && pwd); XP=$(cd "$DEC/.." && pwd)
FILM=$DEC/mods/filmsim
BOX=${BOX:-kxbox}; KEY=${KEY:-$HOME/.ssh/id_ed25519}
BD=${BOXDIR:-kxdecomp-aflens}
R="ssh -i $KEY $BOX"; RS="rsync -az -e 'ssh -i $KEY'"
case "$MODE" in
  aflens)   OUT=$DEC/build/aflens;          PATCHES="$MOD/patches.txt" ;;
  combined) OUT=$DEC/build/aflens-filmsim;  PATCHES="$FILM/patches.txt $MOD/patches.txt" ;;
  *) echo "usage: $0 [combined]"; exit 2 ;;
esac
mkdir -p "$OUT"

python3 "$MOD/gen.py" "$XP/fw/kx103_main.bin"

# --- sync: only the mods' own C; everything else comes from the image (byte-identical) ---------------
STAGE=$(mktemp -d); cp "$MOD"/src/* "$STAGE/"
[ "$MODE" = combined ] && cp "$FILM"/src/* "$STAGE/"
$R "mkdir -p $BD/fw $BD/analysis $BD/build && cp -u kxdecomp/fw/kx103_main.bin $BD/fw/"
eval $RS --delete "$STAGE/" $BOX:$BD/src/
rm -rf "$STAGE"
eval $RS --delete "$DEC/tools/" $BOX:$BD/tools/
eval $RS "$DEC/box/" "$DEC/symbols.txt" "$DEC/raw.txt" $BOX:$BD/
eval $RS "$DEC/analysis/insns.txt" "$DEC/analysis/functions.txt" $BOX:$BD/analysis/

# --- compile the C, check the sections fit their free-flash slots --------------------------------------
$R "cd $BD && ./inbox.sh 'cd ~/$BD && python3 tools/cbuild.py'" > "$OUT/cbuild.log" 2>&1 || { cat "$OUT/cbuild.log"; exit 1; }
grep -E 'ok|fail|not in|rror' "$OUT/cbuild.log" || true
python3 - "$OUT/cbuild.log" <<'PY'
import re, sys
t = open(sys.argv[1]).read()
def sz(sec):
    m = re.search(sec + r'\+0x([0-9A-F]+)', t)
    return int(m.group(1), 16) if m else None
code, const = sz('F_10660000'), sz('K_10662000')
print('aflens code 0x%X bytes (slot 0x2000), const 0x%X bytes (slot 0x2000)' % (code, const))
assert code is not None and const is not None, 'aflens sections missing'
assert code <= 0x2000 and const <= 0x2000, 'does not fit'
assert code % 4 == 0 and const % 4 == 0, 'section sizes must be multiples of 4 (fr2sft data alignment)'
PY

# --- full build (only when the shared box is not busy) -------------------------------------------------
for i in $(seq 60); do
  L=$($R "cut -d' ' -f1 /proc/loadavg"); awk -v l="$L" 'BEGIN{exit !(l <= 9)}' && break
  echo "box load $L > 9, waiting"; sleep 10
done
$R "cd $BD && ./inbox.sh ~/$BD/build.sh" 2>&1 | tail -30 > "$OUT/build.log"
tail -5 "$OUT/build.log"
eval $RS $BOX:$BD/build/kx_main.bin "$OUT/kx_main_linked.bin"
eval $RS $BOX:$BD/build/kx.map "$OUT/kx.map"
eval $RS $BOX:$BD/build/c/holes.txt "$OUT/holes.txt"

# --- patch, checksum, encrypt, verify ------------------------------------------------------------------
python3 -I "$MOD/finish.py" "$XP/fw/kx103_dec.bin" "$OUT/kx_main_linked.bin" "$OUT/kx.map" "$OUT/holes.txt" "$OUT/kx_dec.bin" $PATCHES | tee "$OUT/finish.log"
head -c $((0xA00000)) "$OUT/kx_dec.bin" > "$OUT/kx_main.bin"
python3 -I "$XP/tools/kx_fw.py" encrypt "$OUT/kx_dec.bin" "$OUT/FWDC206B.BIN"
python3 -I "$XP/tools/kx_fw.py" decrypt "$OUT/FWDC206B.BIN" "$OUT/roundtrip.bin" | sed 's/^/roundtrip /'
cmp "$OUT/roundtrip.bin" "$OUT/kx_dec.bin" && echo "roundtrip identical"
shasum "$OUT/FWDC206B.BIN"
