#!/bin/bash
# No-regression checks (simulator on the Mac).  SIMULATION ONLY.
#   regress.sh [all|runall|capture|fwupdate|combined]   (default all; runall takes ~10 min, the rest ~4 min)
#  runall:   MAC=1 ~/pentax-kx-hacks/sim/scenarios/run-all.sh "-Dfw=<aflens main image>"  (its scenario suites run the mod;
#            the capture/emu/xpan/fwupdate/debugmode suites inside run-all use stock firmware by design)
#  capture:  scripted release (sim scripts/release-full.txt, as capture-test.sh) with stock and with aflens:
#            the JPEGs must be byte-identical (no lens record in that script, so A6 = param[2] as stock)
#  fwupdate: the camera's own updater (as scenarios/fwupdate-suite.sh) accepts decomp/build/aflens/FWDC206B.BIN;
#            afterwards the DSP flash equals the mod image outside the settings sectors 1-3
#  combined: film-sim's test/sim_shoot.sh run on the combined image (path substituted; the script is not edited)
source "$(dirname "$0")/lib.sh"; sim_compile
WHAT=${1:-all}; O=$XP/decomp/build/aflens/test/regress; mkdir -p "$O"; MOD=$(mod_main aflens)
if [ $WHAT = all ] || [ $WHAT = runall ]; then
  (cd "$XP/sim" && MAC=1 AGENT=aflens scenarios/run-all.sh "-Dfw=$MOD") > "$O/run-all.log" 2>&1
  tail -12 "$O/run-all.log" | sed 's/^/  /'
  chk "grep -q 'ALL SUITES PASS' $O/run-all.log" "run-all.sh with -Dfw=aflens: ALL SUITES PASS"
fi
if [ $WHAT = all ] || [ $WHAT = capture ]; then
  for v in stock mod; do
    FW=$STOCK; [ $v = mod ] && FW=$MOD
    rm -rf "$O/cap_$v"; mkdir -p "$O/cap_$v"; cp "$XP/sim/sd/card.img" "$O/cap_$v/card.img"
    simrun "$O/cap_$v" 500 -Dfw="$FW" -DsdImage="$O/cap_$v/card.img" -DcpuMsgs="$XP/sim/scripts/release-full.txt" -DcpucomTrace="$O/cap_$v/cpucom.txt"
    python3 -I "$XP/tools/fat32.py" "$O/cap_$v/card.img" get /DCIM/100_0101/IMGP0001.JPG "$O/cap_$v/IMGP0001.JPG" 2>/dev/null || true
  done
  chk "[ -s $O/cap_stock/IMGP0001.JPG ] && cmp -s $O/cap_stock/IMGP0001.JPG $O/cap_mod/IMGP0001.JPG" "capture: mod JPEG byte-identical to stock ($(stat -f %z $O/cap_mod/IMGP0001.JPG 2>/dev/null) bytes)"
fi
if [ $WHAT = all ] || [ $WHAT = fwupdate ]; then
  # The r17 flash model also decodes the program-data write as a command cycle in -Dfwu mode, which stalls or
  # aborts phase 2 on some data (xx98 at ...AA, xxAA at ...AAA; README "Updater").  Run with the fixed copy:
  FX=$XP/decomp/build/aflens/simfix; rm -rf "$FX"; mkdir -p "$FX/src" "$FX/classes"; cp "$XP"/sim/src/Kx*.java "$FX/src/"
  (cd "$FX/src" && patch -s -p0 KxFlash.java < "$T/sim-KxFlash.vs-r17.diff")
  $J/javac -nowarn -cp "$XP/sim/build/nhemu:$NH/lib/*" -d "$FX/classes" "$FX"/src/Kx*.java 2>/dev/null
  for C in stock simfix; do
  CL=$SC; [ $C = simfix ] && CL=$FX/classes
  U=$O/fwupdate_$C; rm -rf "$U"; mkdir -p "$U"; cp "$XP/sim/sd/card.img" "$U/card.img"
  python3 -I "$XP/tools/fat32.py" "$U/card.img" put "$XP/decomp/build/aflens/FWDC206B.BIN" /FWDC206B.BIN
  (cd "$U" && $J/java -Xmx2500m -Djava.awt.headless=true -DrtcTime=2026-11-05T12:00:00 -DcpuMsgs="$XP/sim/cpu-msgs.txt" -DoutDir="$U" \
     -DrzLog=false -DgfxLog=false -DipDump=false -Dfwu=true -DsdImage="$U/card.img" -DflashImage="$U/flash_after.bin" \
     -Dscenario="$T/fw_update_aflens.scn" -cp "$CL:$XP/sim/build/nhemu:$NH/lib/*" \
     KxBoot "$STOCK" 1950 "$XP/sim/scenarios/fwupdate/kx-stubs-fwu.txt" > "$U/run.log" 2>&1)
  echo "  simulator $C:"; grep -h "^SCENARIO RESULT" "$U/run.log" | sed 's/^/  /'
  python3 -I - "$U/flash_after.bin" "$MOD" "$STOCK" > "$U/flashcmp.txt" <<'PY'
import sys
a, m, s = (open(p, 'rb').read() for p in sys.argv[1:4])
skip = lambda i: 0x2000 <= i < 0x8000           # parameter sectors 1-3 (calibration, settings, records) are never written by the updater
d = [i for i in range(len(m)) if a[i] != m[i] and not skip(i)]
print('flash after update vs mod image: %d differing bytes outside sectors 1-3' % len(d))
secs = sorted({(i & ~0xFFFF) + 0x10000000 for i in range(len(m)) if m[i] != s[i]})
print('sectors that differ between stock and mod: ' + ' '.join('0x%08X' % x for x in secs))
print('FLASHCMP %s' % ('OK' if not d else 'BAD'))
PY
  sed 's/^/  /' "$U/flashcmp.txt"
  done
  chk "grep -q 'SCENARIO RESULT.*: PASS' $O/fwupdate_simfix/run.log" "updater (fixed flash model): prompt, phase 1, phase 2, code at 0x10660000 (5 expects)"
  chk "grep -q 'FLASHCMP OK' $O/fwupdate_simfix/flashcmp.txt" "updater (fixed flash model): DSP flash after the update = mod image (outside sectors 1-3)"
  echo "  (r17 flash model, for the record: $(grep -h '^SCENARIO RESULT' $O/fwupdate_stock/run.log | sed 's/SCENARIO RESULT //'); $(grep -h FLASHCMP $O/fwupdate_stock/flashcmp.txt))"
fi
if [ $WHAT = all ] || [ $WHAT = combined ]; then
  F=$XP/decomp/mods/filmsim/test; S=$O/sim_shoot_combined.sh
  sed -e "s#T=\$(cd \"\$(dirname \"\$0\")\" \&\& pwd)#T=$F#" -e 's#decomp/build/filmsim/kx_dec.bin#decomp/build/aflens-filmsim/kx_dec.bin#' \
      -e 's#R=$XP/decomp/build/filmsim/shoot-#R=$XP/decomp/build/aflens/test/regress/shoot-combined-#' \
      -e "s#SB=\$XP/sim/build/kx#SB=$SC#" -e 's|^mkdir -p "$SB"; .*javac.*|:  # (classes compiled by aflens test/lib.sh)|' "$F/sim_shoot.sh" > "$S"
  bash "$S" > "$O/sim_shoot_combined.log" 2>&1; r=$?
  sed 's/^/  /' "$O/sim_shoot_combined.log"
  chk "[ $r = 0 ]" "film-sim test/sim_shoot.sh on the combined image: all checks pass"
fi
exit $ok
