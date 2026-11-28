#!/bin/bash
# Capture scenarios on this Mac (agent "shoot"), two at a time, about 1 minute in all:
#   shoot_three.scn       stock cold boot + card: three shots, IMGP0001..0003, sizes
#   configured_mono.scn   configured flash + card: Image Tone -> Monochrome via the menu, shot, chroma < 1.5, PLAY
#   menu_then_shoot.scn   configured: menu visit, then shoot (no manual OK)
#   snap_shoot2.scn       from the idle configured snapshot (made first if missing): two shots
#   playback.scn          stock cold boot + card: one shot, PLAY; screennail and main image decoded and shown
#   cp3_play.scn          configured: Cross Processing Preset 3 via the menu, shot (must fit: no grey band), PLAY
# Usage: scenarios/capture-suite.sh [BUILD_DIR]   (default: ../build next to this folder; must hold the compiled classes)
D=$(cd "$(dirname "$0")" && pwd); A=$(cd "$D/.." && pwd); S=$HOME/pentax-kx-hacks/sim; B=${1:-$A/build/kx}
J=/opt/homebrew/opt/openjdk@17/bin/java; NH=$HOME/pentax-kx-hacks/ext/nikon-firmware-tools/Java/Emulator
OUT=$A/out/suite; mkdir -p "$OUT"
run() {   # NAME MSTEPS opts...
  local n=$1 ms=$2; shift 2; local o=$OUT/$n; rm -rf "$o"; mkdir -p "$o"; cp "$S/sd/card.img" "$o/card.img"
  cp "$S/state/eeprom_configured.bin" "$o/flash.bin"
  $J -Xmx2000m -DrtcTime=2026-11-05T12:00:00 -DsdImage="$o/card.img" -DcpuMsgs=$S/cpu-msgs.txt -DipDump=false -DgfxLog=false \
     -DrzLog=false -DjpegDump=false -DoutDir="$o" "$@" -cp "$B:$S/build/nhemu:$NH/lib/*" KxBoot $HOME/pentax-kx-hacks/fw/kx103_main.bin $ms $S/kx-stubs.txt > "$o.log" 2>&1
}
SNAP=$A/state/idle420_configured_card.kxs; FL="-DflashLog=false"
if [ ! -f "$SNAP" ]; then mkdir -p "$A/state"; run mksnap 421 -Dflash="$OUT/mksnap/flash.bin" -DflashOut="$OUT/mksnap/flash_out.bin" $FL -DsaveState="$SNAP" -DsaveAt=420000000; fi
run shoot_three 1500 -Dscenario=$D/capture/shoot_three.scn & [ -n "$SERIAL" ] && wait
run configured_mono 1900 -Dflash="$OUT/configured_mono/flash.bin" -DflashOut="$OUT/configured_mono/flash_out.bin" $FL -Dscenario=$D/capture/configured_mono.scn & [ -n "$SERIAL" ] && wait
wait
run menu_then_shoot 1400 -Dflash="$OUT/menu_then_shoot/flash.bin" -DflashOut="$OUT/menu_then_shoot/flash_out.bin" $FL -Dscenario=$D/capture/menu_then_shoot.scn & [ -n "$SERIAL" ] && wait
run snap_shoot2 600 -Dflash="$OUT/snap_shoot2/flash.bin" -DflashOut="$OUT/snap_shoot2/flash_out.bin" $FL -DloadState="$SNAP" -Dscenario=$D/capture/snap_shoot2.scn
wait
run playback 800 -Dscenario=$D/capture/playback.scn & [ -n "$SERIAL" ] && wait
run cp3_play 2200 -Dflash="$OUT/cp3_play/flash.bin" -DflashOut="$OUT/cp3_play/flash_out.bin" $FL -Dscenario=$D/capture/cp3_play.scn
wait
rc=0
for n in shoot_three configured_mono menu_then_shoot snap_shoot2 playback cp3_play; do
  r=$(grep -h "^SCENARIO RESULT" "$OUT/$n.log" || echo "SCENARIO RESULT $n: NO RESULT"); echo "$r"; grep -h "^SCENARIO   " "$OUT/$n.log"
  case "$r" in *": PASS"*) ;; *) rc=1;; esac
done
[ $rc = 0 ] && echo "CAPTURE SUITE PASS" || echo "CAPTURE SUITE FAIL"; exit $rc
