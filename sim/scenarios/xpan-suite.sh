#!/bin/bash
# Live view and XPan/aspect-ratio scenarios (Mac, from the idle configured snapshot with a fresh card), about 2 min.
#   lv_press    LV button -> live image on the LCD
#   xpan_play   SIMULATION-ONLY patch patches/xpan/sim_xpan_id40.patch -> 4288x1584 (65:24) JPEG, played back
#   p169_play   patches/xpan/force_size_33.patch -> 4096x2304 (16:9) JPEG, played back
# Patches are applied in memory (-DpatchFile, -DloadStateKeepRom=true); nothing here is for flashing.
D=$(cd "$(dirname "$0")" && pwd); S=$(cd "$D/.." && pwd); B=${1:-$S/build/kx}; P=$HOME/pentax-kx-hacks/patches/xpan
J=/opt/homebrew/opt/openjdk@17/bin/java; NH=$HOME/pentax-kx-hacks/ext/nikon-firmware-tools/Java/Emulator
OUT=$S/out/xpan; mkdir -p "$OUT"; SNAP=$S/state/idle420_configured_card.kxs
run() {   # NAME MSTEPS opts...
  local n=$1 ms=$2; shift 2; local o=$OUT/$n; rm -rf "$o"; mkdir -p "$o"
  cp "$S/sd/card.img" "$o/card.img"; cp "$S/state/eeprom_configured.bin" "$o/flash.bin"
  $J -Xmx2500m -DrtcTime=2026-11-05T12:00:00 -DsdImage="$o/card.img" -DcpuMsgs=$S/cpu-msgs.txt -DipDump=false -DgfxLog=false \
     -DrzLog=false -DjpegDump=false -DflashLog=false -Dflash="$o/flash.bin" -DflashOut="$o/flash_out.bin" -DoutDir="$o" \
     -DloadState="$SNAP" "$@" -cp "$B:$S/build/nhemu:$NH/lib/*" KxBoot $HOME/pentax-kx-hacks/fw/kx103_main.bin $ms $S/kx-stubs.txt > "$o.log" 2>&1
}
run lv_press 700 -Dscenario=$D/xpan/lv_press.scn &
run xpan_play 1000 -DloadStateKeepRom=true -DpatchFile=$P/sim_xpan_id40.patch -Dscenario=$D/xpan/xpan_play.scn &
run p169_play 1000 -DloadStateKeepRom=true -DpatchFile=$P/force_size_33.patch -Dscenario=$D/xpan/p169_play.scn &
wait
rc=0
for n in lv_press xpan_play p169_play; do
  r=$(grep -h "^SCENARIO RESULT" "$OUT/$n.log" || echo "SCENARIO RESULT $n: NO RESULT"); echo "$r"
  case "$r" in *": PASS"*) ;; *) rc=1;; esac
done
[ $rc = 0 ] && echo "XPAN SUITE PASS" || echo "XPAN SUITE FAIL"; exit $rc
