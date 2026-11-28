#!/bin/bash
# Build the app launcher mod (launcher + hello app).  SIMULATION ONLY: the output is for the K-x simulator, never flash it.
#
#   ./build.sh            app alone           -> decomp/build/app/FWDC206B.BIN
#   ./build.sh filmsim    film-sim v1 + app   -> decomp/build/filmsim-app/FWDC206B.BIN
#   ./build.sh filmsim2   film-sim v2 + app   -> decomp/build/filmsim2-app/FWDC206B.BIN
#   ./build.sh filmsim2-doom  film-sim v2 + app + the DOOM.BIN loader (mods/doom/loader/app_doomldr.c; hello's app_main
#                         becomes hello_main and runs when the card has no C:\APP\DOOM.BIN) -> decomp/build/filmsim2-app-doom/
#   ./build.sh filmsim2-doom-xpan  the same + mods/xpan (XPan JPEG size, LV framing) -> decomp/build/filmsim2-app-doom-xpan/
#   LOCAL=1 ./build.sh .. only the last step (patch, checksum, encrypt) on the Mac, from the last linked image:
#                         for a patches.txt change when the box is unreachable (the C must be unchanged)
#
# Same pipeline as mods/filmsim, mods/xpan: the original image as asm + the mods' own C compiled with Softune in
# ~/kxdecomp-app on the box (Softune and the Wine prefix borrowed read-only from ~/kxdecomp through sw.sh), then
# finish.py applies the patches (old bytes checked; {_symbol} values from the linker map), fixes the checksum,
# appends the body-CPU section and refuses any byte outside the allowed ranges; then encrypt and round-trip decrypt.
set -e
MODE=${1:-app}
MOD=$(cd "$(dirname "$0")" && pwd); DEC=$(cd "$MOD/../.." && pwd); XP=$(cd "$DEC/.." && pwd)
FILM=$DEC/mods/filmsim; FILM2=$DEC/mods/filmsim2; XPM=$DEC/mods/xpan
KEY=${KEY:-$HOME/.ssh/id_ed25519}
BD=${BOXDIR:-kxdecomp-app}
case "$MODE" in
  app)     OUT=$DEC/build/app;         PATCHES="$MOD/patches.txt" ;;
  filmsim) OUT=$DEC/build/filmsim-app; PATCHES="$FILM/patches.txt $MOD/patches.txt" ;;
  filmsim2) OUT=$DEC/build/filmsim2-app; PATCHES="$FILM2/patches.txt $FILM2/patches-v2.txt $MOD/patches.txt"; FILM=$FILM2 ;;
  filmsim2-doom) OUT=$DEC/build/filmsim2-app-doom; PATCHES="$FILM2/patches.txt $FILM2/patches-v2.txt $MOD/patches.txt"; FILM=$FILM2
           LDR=$DEC/mods/doom/loader; BD=${BOXDIR:-kxdecomp-appdoom} ;;
  filmsim2-doom-xpan) OUT=$DEC/build/filmsim2-app-doom-xpan; FILM=$FILM2
           PATCHES="$FILM2/patches.txt $FILM2/patches-v2.txt $MOD/patches.txt $XPM/patches.txt"
           LDR=$DEC/mods/doom/loader; XPS=$XPM/src; BD=${BOXDIR:-kxdecomp-appdoomxp} ;;
  *) echo "usage: $0 [filmsim|filmsim2|filmsim2-doom|filmsim2-doom-xpan]"; exit 2 ;;
esac
mkdir -p "$OUT"
python3 "$MOD/gen.py"
[ -n "$XPS" ] && python3 "$XPM/gen.py"

if [ "${LOCAL:-0}" != 1 ]; then
  BOX=${BOX:-kxbox}
  ssh -o ConnectTimeout=8 -o BatchMode=yes -i "$KEY" $BOX true 2>/dev/null || BOX=kxbox   # Tailscale, else LAN
  ssh -o ConnectTimeout=8 -o BatchMode=yes -i "$KEY" $BOX true || { echo "build box unreachable (try LOCAL=1 for a patches-only rebuild)"; exit 1; }
  R="ssh -i $KEY $BOX"; RS="rsync -az -e 'ssh -i $KEY'"

  # --- sync: only the mods' own C; everything else comes from the image (byte-identical) -----------------
  # ";	HOOKPAD n" in app_launch.c -> n bytes of NOPs in the staged copy (keeps _app_dk_hook at HOOK_AT, see below)
  src() { if [ -f "$MOD/src/$1" ]; then echo "$MOD/src/$1"; elif [ -n "$XPS" ] && [ -f "$XPS/$1" ]; then echo "$XPS/$1"; else echo "$LDR/$1"; fi; }
  stage() { cp "$(src $1)" "$STAGE/"; python3 -c 'import re,sys; p=sys.argv[1]; s=open(p).read()
s=re.sub(r"^;\tHOOKPAD (\d+)$", lambda m: "\n".join(["\t.DATA.W\t0x9FA09FA0"]*(int(m.group(1))//4)+["\t.DATA.H\t0x9FA0"]*(int(m.group(1))%4//2)), s, flags=re.M)
open(p,"w").write(s)' "$STAGE/$1"; }
  STAGE=$OUT/stage; mkdir -p "$STAGE"; rm -f "$STAGE"/*; cp "$MOD"/src/* "$STAGE/"; stage app_launch.c
  [ "$MODE" != app ] && cp "$FILM"/src/* "$STAGE/"
  [ -n "$XPS" ] && cp "$XPS"/* "$STAGE/"
  if [ -n "$LDR" ]; then
    cp "$LDR/app_doomldr.c" "$STAGE/"
    sed -i '' 's/^int app_main(const KxApi \*api)$/int hello_main(const KxApi *api)/' "$STAGE/app_hello.c"
    grep -q '^int hello_main' "$STAGE/app_hello.c" || { echo "hello's app_main not found"; exit 1; }
  fi
  STAGE_RENAME() { [ -n "$LDR" ] && [ "$1" = app_hello.c ] && sed -i '' 's/^int app_main(const KxApi \*api)$/int hello_main(const KxApi *api)/' "$STAGE/app_hello.c"; true; }
  $R "mkdir -p $BD/fw $BD/analysis $BD/build && cp -u kxdecomp/fw/kx103_main.bin $BD/fw/"
  eval $RS --delete "$STAGE/" $BOX:$BD/src/
  eval $RS --delete "$DEC/tools/" $BOX:$BD/tools/
  eval $RS "$DEC/box/" "$DEC/symbols.txt" "$DEC/raw.txt" $BOX:$BD/
  eval $RS "$DEC/analysis/insns.txt" "$DEC/analysis/functions.txt" $BOX:$BD/analysis/

  # --- compile; keep every code section a multiple of 4 (toggle the file's PAD NOP and recompile) --------
  cbuild() { $R "cd $BD && ./inbox.sh 'cd ~/$BD && python3 tools/cbuild.py'" > "$OUT/cbuild.log" 2>&1 || { cat "$OUT/cbuild.log"; exit 1; }; }
  cbuild
  CODES="app_launch:10700000 app_hello:10708000"; CONSTS="app_launch:10704000:launch app_hello:1070C000:hello"
  [ -n "$LDR" ] && CODES="$CODES app_doomldr:1070E000" && CONSTS="$CONSTS app_doomldr:1070F000:doomldr"
  [ -n "$XPS" ] && CODES="$CODES xpan:10680000"
  for f in $CODES; do
    n=${f%%:*}; a=${f##*:}
    sz=$(grep -o "F_$a+0x[0-9A-F]*" "$OUT/cbuild.log" | sed 's/.*+0x//')
    if [ -n "$sz" ] && [ $(( 0x$sz % 4 )) != 0 ]; then
      if grep -q '^	\.DATA\.H	0x9FA0	; PAD' "$(src $n.c)"; then sed -i '' '/^	\.DATA\.H	0x9FA0	; PAD/s/^/;/' "$(src $n.c)"
      else sed -i '' 's/^;\(	\.DATA\.H	0x9FA0	; PAD\)/\1/' "$(src $n.c)"; fi
      stage $n.c; STAGE_RENAME $n.c; eval $RS "$STAGE/$n.c" $BOX:$BD/src/
      cbuild
    fi
  done
  for f in $CONSTS; do   # const sections: grow the pad array to a multiple of 4
    n=${f%%:*}; r=${f#*:}; a=${r%%:*}; k=${r##*:}
    sz=$(grep -o "K_$a+0x[0-9A-F]*" "$OUT/cbuild.log" | sed 's/.*+0x//')
    if [ -n "$sz" ] && [ $(( 0x$sz % 4 )) != 0 ]; then
      cur=$(sed -n "s/^const unsigned char app_kpad_$k\[\([0-9]*\)\].*/\1/p" "$(src $n.c)")
      sed -i '' "s/^const unsigned char app_kpad_$k\[[0-9]*\]/const unsigned char app_kpad_$k[$(( cur + 4 - 0x$sz % 4 ))]/" "$(src $n.c)"
      stage $n.c; STAGE_RENAME $n.c; eval $RS "$STAGE/$n.c" $BOX:$BD/src/
      cbuild
    fi
  done
  grep -E 'ok|fail|not in|rror' "$OUT/cbuild.log" || true
  python3 - "$OUT/cbuild.log" <<'PY'
import re, sys
t = open(sys.argv[1]).read()
def sz(sec):
    m = re.search(sec + r'\+0x([0-9A-F]+)', t)
    return int(m.group(1), 16) if m else None
slots = {'F_10700000': 0x4000, 'K_10704000': 0x4000, 'F_10708000': 0x4000, 'K_1070C000': 0x4000}
if 'app_doomldr' in t:
    slots.update({'F_10708000': 0x6000, 'K_1070C000': 0x2000, 'F_1070E000': 0x1000, 'K_1070F000': 0x1000})
if 'F_10680000' in t:
    slots.update({'F_10680000': 0x2000, 'K_10682000': 0x2000})
for sec, slot in slots.items():
    n = sz(sec)
    print('%s 0x%X bytes (slot 0x%X)' % (sec, n or 0, slot))
    assert n is not None, sec + ' missing'
    assert n <= slot, sec + ' does not fit'
    assert n % 4 == 0, sec + ': section sizes must be multiples of 4 (fr2sft data alignment)'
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
fi
# _app_dk_hook's address is patched into sector 0x101E0000: it must stay where version 1 put it, or every app update
# rewrites that sector too.  If it moved, adjust HOOKPAD in app_launch.c by the difference.
HOOK=$(tr -d '\r' < "$OUT/kx.map" | sed -n 's/^ *\([0-9A-F]*\)(ABS).*_app_dk_hook$/\1/p')
[ "$HOOK" = "${HOOK_AT:-10701128}" ] || { echo "_app_dk_hook at 0x$HOOK, not 0x${HOOK_AT:-10701128}: HOOKPAD += $(( 0x${HOOK_AT:-10701128} - 0x$HOOK ))"; exit 1; }

# --- patch, checksum, encrypt, verify (Mac) ----------------------------------------------------------------
python3 -I "$MOD/finish.py" "$XP/fw/kx103_dec.bin" "$OUT/kx_main_linked.bin" "$OUT/kx.map" "$OUT/holes.txt" "$OUT/kx_dec.bin" $PATCHES | tee "$OUT/finish.log"
head -c $((0xA00000)) "$OUT/kx_dec.bin" > "$OUT/kx_main.bin"
python3 -I "$XP/tools/kx_fw.py" encrypt "$OUT/kx_dec.bin" "$OUT/FWDC206B.BIN"
python3 -I "$XP/tools/kx_fw.py" decrypt "$OUT/FWDC206B.BIN" "$OUT/roundtrip.bin" | sed 's/^/roundtrip /'
cmp "$OUT/roundtrip.bin" "$OUT/kx_dec.bin" && echo "roundtrip identical"
rm "$OUT/roundtrip.bin"
shasum "$OUT/FWDC206B.BIN" "$OUT/kx_main.bin"
