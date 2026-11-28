#!/bin/bash
# Pentax's own updater with decomp/build/$BUILD/FWDC206B.BIN (simulator -Dfwu=true, ~3 min).  SIMULATION ONLY.
#  Card = sim/sd/card.img + the file; MENU held at power-on -> prompt -> YES -> phase 1 (body) -> phase 2 (DSP).
#  FROM=stock (default): the camera starts on stock 1.03.  FROM=filmsim: it starts on film-sim v1 (what the user's
#  camera ran on 2026-11-14), for BUILD=filmsim-app(-proto); FROM=filmsim2: film-sim v2, for BUILD=filmsim2-app;
#  FROM=camera: the filmsim2-app on the camera (decomp/build/filmsim2-app/FWDC206B.v2.BIN, SHA-1 a3783d3b..,
#  the palette fix; FROM=camera1: the first one, FWDC206B.v1.BIN).
#  Checks: scenario expects (prompt/phase screens, the launcher's first bytes at 0x10700000 in DSP flash); DSP flash
#  afterwards = the mod image outside the parameter sectors 1-3; the sectors the updater erased (flash log) = the
#  sectors where the mod differs from the starting image.
source "$(dirname "$0")/lib.sh"; sim_compile
FROM=${FROM:-stock}; START=$STOCK; mkdir -p "$O"
if [ "$FROM" = filmsim ]; then START=$O/start_filmsim.bin; head -c $((0xA00000)) "$XP/decomp/build/filmsim/kx_dec.bin" > "$START"; fi
if [ "$FROM" = filmsim2 ]; then START=$O/start_filmsim2.bin; head -c $((0xA00000)) "$XP/decomp/build/filmsim-v2/kx_dec.bin" > "$START"; fi
if [ "$FROM" = camera ] || [ "$FROM" = camera1 ] || [ "$FROM" = camera3 ]; then START=$O/start_$FROM.bin   # v2 (a3783d3b..) / v1 (18f377ef..) / v3 (bb9aa224..)
  V=v2; [ "$FROM" = camera1 ] && V=v1; [ "$FROM" = camera3 ] && V=v3
  python3 -I "$XP/tools/kx_fw.py" decrypt "$XP/decomp/build/filmsim2-app/FWDC206B.$V.BIN" "$O/start_camera_dec.bin" > /dev/null
  head -c $((0xA00000)) "$O/start_camera_dec.bin" > "$START"; rm -f "$O/start_camera_dec.bin"; fi
F=$O/fwupdate-$FROM; mkdir -p "$F"; rm -f "$F/run.log"; cp "$XP/sim/sd/card.img" "$F/card.img"
python3 -I "$XP/tools/fat32.py" "$F/card.img" put "$XP/decomp/build/$BUILD/FWDC206B.BIN" /FWDC206B.BIN
sed "s/^expect-mem 10650000.*/expect-mem 10700000 $(xxd -s $((0x700000)) -l 8 -p "$MOD")   # launcher landed in DSP flash/" \
    "$XP/sim/scenarios/fwupdate/fw_update_stock.scn" > "$F/fw_update_app.scn"
(cd "$F" && $J/java -Xmx2500m -Djava.awt.headless=true -DrtcTime=2026-11-05T12:00:00 -DcpuMsgs="$XP/sim/cpu-msgs.txt" -DoutDir="$F" \
   -DrzLog=false -DgfxLog=false -DipDump=false -DstopIdle=300 -Dfwu=true -DsdImage="$F/card.img" -DflashImage="$F/flash_after.bin" \
   -Dfw="$START" -Dscenario="$F/fw_update_app.scn" -cp "$SC:$XP/sim/build/nhemu:$NH/lib/*" \
   KxBoot "$STOCK" 720 "$XP/sim/scenarios/fwupdate/kx-stubs-fwu.txt" > "$F/run.log" 2>&1)
grep -h "^SCENARIO RESULT" "$F/run.log" | sed 's/^/  /'
grep -ih "erase sector" "$F/run.log" > "$F/erase.txt" || true
python3 -I - "$F/flash_after.bin" "$MOD" "$START" "$F/erase.txt" > "$F/flashcmp.txt" <<'PY'
import re, sys
a, m, s = (open(p, 'rb').read() for p in sys.argv[1:4])
skip = lambda i: 0x2000 <= i < 0x8000
d = [i for i in range(len(m)) if a[i] != m[i] and not skip(i)]
print('flash after update vs mod image: %d differing bytes outside sectors 1-3' % len(d))
secs = sorted({(i & ~0xFFFF) + 0x10000000 for i in range(len(m)) if m[i] != s[i]})
print('sectors where the mod differs from the starting image: ' + ' '.join('0x%08X' % x for x in secs))
er = sorted({int(x, 16) for x in re.findall(r'erase sector \d+ \((10[0-9A-F]{6})', open(sys.argv[4]).read())})
print('sectors erased by the updater (flash log): ' + ' '.join('0x%08X' % x for x in er))
print('FLASHCMP %s' % ('OK' if not d else 'BAD'), 'ERASED %s' % ('MATCH' if er == secs else 'DIFFER'))
PY
sed 's/^/  /' "$F/flashcmp.txt"
chk "grep -q 'SCENARIO RESULT.*: PASS' $F/run.log" "updater from $FROM: prompt, phase 1, phase 2, launcher bytes at 0x10700000 (5 expects)"
chk "grep -q 'FLASHCMP OK' $F/flashcmp.txt" "DSP flash after the update = mod image (outside parameter sectors 1-3)"
chk "grep -q 'ERASED MATCH' $F/flashcmp.txt" "the updater erased exactly the sectors that differ"
exit $ok
