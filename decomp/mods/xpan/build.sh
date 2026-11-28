#!/bin/bash
# Build the xpan mod (XPan 65:24 JPEG size).  SIMULATION ONLY: the output is for the K-x simulator, never flash it.
#
#   ./build.sh            xpan alone                 -> decomp/build/xpan/FWDC206B.BIN
#   ./build.sh filmsim    film-sim + xpan            -> decomp/build/filmsim-xpan/FWDC206B.BIN
#   ./build.sh all        film-sim + aflens + xpan   -> decomp/build/aflens-filmsim-xpan/FWDC206B.BIN
#   XPAN_RESIZER=1 ./build.sh ...   main image through resizer B instead of the plane offset (OUT gets suffix -rz)
#
# Same pipeline as mods/filmsim and mods/aflens: original image as asm + the mods' own C compiled with Softune in
# ~/kxdecomp-xpan on the box (Softune and the Wine prefix borrowed read-only through sw.sh), then finish.py applies
# the patches (old bytes checked; {_symbol} values from the linker map), fixes the checksum, appends the body-CPU
# section and refuses any byte outside the allowed ranges; then encrypt and round-trip decrypt.
set -e
MODE=${1:-xpan}
MOD=$(cd "$(dirname "$0")" && pwd); DEC=$(cd "$MOD/../.." && pwd); XP=$(cd "$DEC/.." && pwd)
FILM=$DEC/mods/filmsim; AFL=$DEC/mods/aflens
BOX=${BOX:-kxbox}; KEY=${KEY:-$HOME/.ssh/id_ed25519}
ssh -o ConnectTimeout=8 -i "$KEY" $BOX true 2>/dev/null || BOX=kxbox   # Tailscale name, else the LAN address
BD=${BOXDIR:-kxdecomp-xpan}
R="ssh -i $KEY $BOX"; RS="rsync -az -e 'ssh -i $KEY'"
SUF=""; [ "${XPAN_RESIZER:-0}" = 1 ] && SUF="-rz"
case "$MODE" in
  xpan)    OUT=$DEC/build/xpan$SUF;                PATCHES="$MOD/patches.txt" ;;
  filmsim) OUT=$DEC/build/filmsim-xpan$SUF;        PATCHES="$FILM/patches.txt $MOD/patches.txt" ;;
  all)     OUT=$DEC/build/aflens-filmsim-xpan$SUF; PATCHES="$FILM/patches.txt $AFL/patches.txt $MOD/patches.txt" ;;
  *) echo "usage: $0 [filmsim|all]"; exit 2 ;;
esac
mkdir -p "$OUT"

python3 "$MOD/gen.py"
[ "$MODE" = all ] && python3 "$AFL/gen.py" "$XP/fw/kx103_main.bin"

# --- sync: only the mods' own C; everything else comes from the image (byte-identical) ---------------
STAGE=$(mktemp -d); cp "$MOD"/src/* "$STAGE/"
[ "$MODE" != xpan ] && cp "$FILM"/src/* "$STAGE/"
[ "$MODE" = all ] && cp "$AFL"/src/* "$STAGE/"
$R "mkdir -p $BD/fw $BD/analysis $BD/build && cp -u kxdecomp/fw/kx103_main.bin $BD/fw/"
eval $RS --delete "$STAGE/" $BOX:$BD/src/
rm -rf "$STAGE"
eval $RS --delete "$DEC/tools/" $BOX:$BD/tools/
eval $RS "$DEC/box/" "$DEC/symbols.txt" "$DEC/raw.txt" $BOX:$BD/
eval $RS "$DEC/analysis/insns.txt" "$DEC/analysis/functions.txt" $BOX:$BD/analysis/

# --- compile the C, check the sections fit their free-flash slots --------------------------------------
cbuild() { $R "cd $BD && ./inbox.sh 'cd ~/$BD && python3 tools/cbuild.py'" > "$OUT/cbuild.log" 2>&1 || { cat "$OUT/cbuild.log"; exit 1; }; }
cbuild
# keep the xpan code section a multiple of 4: toggle the PAD NOP at the end of xpan.c and recompile once if needed
if [ $(( 0x$(grep -o 'F_10680000+0x[0-9A-F]*' "$OUT/cbuild.log" | sed 's/.*+0x//') % 4 )) != 0 ]; then
  if grep -q '^	\.DATA\.H	0x9FA0	; PAD' "$MOD/src/xpan.c"; then sed -i '' '/^	\.DATA\.H	0x9FA0	; PAD/s/^/;/' "$MOD/src/xpan.c"
  else sed -i '' 's/^;\(	\.DATA\.H	0x9FA0	; PAD\)/\1/' "$MOD/src/xpan.c"; fi
  eval $RS "$MOD/src/xpan.c" $BOX:$BD/src/
  cbuild
fi
grep -E 'ok|fail|not in|rror' "$OUT/cbuild.log" || true
python3 - "$OUT/cbuild.log" <<'PY'
import re, sys
t = open(sys.argv[1]).read()
def sz(sec):
    m = re.search(sec + r'\+0x([0-9A-F]+)', t)
    return int(m.group(1), 16) if m else None
code, const = sz('F_10680000'), sz('K_10682000')
print('xpan code 0x%X bytes (slot 0x2000), const 0x%X bytes (slot 0x2000)' % (code, const))
assert code is not None and const is not None, 'xpan sections missing'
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
shasum "$OUT/FWDC206B.BIN" "$OUT/kx_main.bin"
