#!/bin/bash
# Capture regression on the Linux box (agent "shoot"): stock 3-shot run and configured Monochrome + playback run,
# each with its own copy of sd/card.img.   scenarios/capture-box.sh [SRCDIR] [OUTDIR] [AGENT]
# Exit 0 only if both scenarios print "SCENARIO RESULT ...: PASS".
D=$(cd "$(dirname "$0")" && pwd); S=$HOME/pentax-kx-hacks/sim
SRC=${1:-$D/../src}; OUT=${2:-$D/../out/capture-box}; NAME=${3:-shoot}
T=$(mktemp -d); cp "$S/sd/card.img" "$T/card_a.img"; cp "$S/sd/card.img" "$T/card_b.img"
C="-DrtcTime=2026-11-05T12:00:00 -DcpuMsgs=cpu-msgs.txt -DipDump=false -DgfxLog=false -DrzLog=false -DjpegDump=false"
printf 'shoot_three\t%s -DsdImage=card_a.img -Dscenario=shoot_three.scn\n' "$C" > "$T/v.tsv"
printf 'configured_mono\t%s -DsdImage=card_b.img -Dflash=eeprom_configured.bin -DflashOut=flash_out.bin -DflashLog=false -Dscenario=configured_mono.scn\n' "$C" >> "$T/v.tsv"
"$S/boxrun.sh" "$NAME" "$SRC" "$T/v.tsv" 1400 2 "$OUT" "$D/shoot_three.scn" "$D/configured_mono.scn" "$S/state/eeprom_configured.bin" "$T/card_a.img" "$T/card_b.img" | tail -1
rm -rf "$T"; rc=0
for b in shoot_three configured_mono; do
  r=$(grep -h "^SCENARIO RESULT" "$OUT/$b.log" 2>/dev/null || echo "SCENARIO RESULT $b: NO RESULT (see $OUT/$b.log)")
  echo "$r"; grep -h "^SCENARIO   \|^SCENARIO PASS\|^SCENARIO FAIL" "$OUT/$b.log" 2>/dev/null; case "$r" in *": PASS"*) ;; *) rc=1;; esac
done
exit $rc
