#!/bin/bash
# Simulator-tool regression (agent "emu-tools"), on this Mac, one job at a time (~3 min):
#   emu/dial_redraw.scn    mode dial -> 41/42 + 43: the DSP shows the mode guide (also writes and checks a -DcpucomTrace)
#   emu/ae_modes.scn       ae program per dial position (Av/Tv/P/M) checked in EXIF
#   emu/ae_next.scn        one-shot 43 override, then the legacy values again
#   emu/long_exposure.scn  M 8 s and bulb with emulated shutter timing
#   emu/burst.scn          continuous drive: held FULL, 6 + 2 frames
# All start from state/idle420_configured_card.kxs (configured camera at idle, empty card) with a fresh sd/card.img copy.
# Usage: scenarios/emu-suite.sh [BUILD_DIR] [scenario names...]   (BUILD_DIR default: ../build/kx next to this folder)
D=$(cd "$(dirname "$0")" && pwd); A=$(cd "$D/.." && pwd); S=$HOME/pentax-kx-hacks/sim; B=${1:-$A/build/kx}; shift
J=/opt/homebrew/opt/openjdk@17/bin/java; NH=$HOME/pentax-kx-hacks/ext/nikon-firmware-tools/Java/Emulator
SNAP=$S/state/idle420_configured_card.kxs; [ -f "$A/state/idle420_configured_card.kxs" ] && SNAP=$A/state/idle420_configured_card.kxs
OUT=$A/out/emu-suite; mkdir -p "$OUT"
run() {   # NAME MSTEPS opts...
  local n=$1 ms=$2; shift 2; local o=$OUT/$n; rm -rf "$o"; mkdir -p "$o"; cp "$S/sd/card.img" "$o/card.img"
  cp "$S/state/eeprom_configured.bin" "$o/flash.bin"
  $J -Xmx2000m -DrtcTime=2026-11-05T12:00:00 -DsdImage="$o/card.img" -DcpuMsgs=$S/cpu-msgs.txt -DipDump=false -DgfxLog=false \
     -DrzLog=false -DjpegDump=false -DoutDir="$o" -Dflash="$o/flash.bin" -DflashOut="$o/flash_out.bin" -DflashLog=false \
     -DloadState="$SNAP" -Dscenario=$D/emu/$n.scn "$@" -cp "$B:$S/build/nhemu:$NH/lib/*" KxBoot $HOME/pentax-kx-hacks/fw/kx103_main.bin $ms $S/kx-stubs.txt > "$o.log" 2>&1
}
ALL="dial_redraw ae_modes ae_next long_exposure burst"; [ $# -gt 0 ] && ALL="$*"
for n in $ALL; do
  case $n in
    dial_redraw)   run $n 400 -DcpucomTrace=trace.txt ;;
    ae_modes)      run $n 2800 ;;
    ae_next)       run $n 1200 ;;
    long_exposure) run $n 2600 ;;
    burst)         run $n 2600 ;;
    *)             run $n 2000 ;;
  esac
done
rc=0
for n in $ALL; do
  r=$(grep -h "^SCENARIO RESULT" "$OUT/$n.log" || echo "SCENARIO RESULT $n: NO RESULT"); echo "$r"; grep -h "^SCENARIO   " "$OUT/$n.log"
  case "$r" in *": PASS"*) ;; *) rc=1;; esac
done
if [[ " $ALL " == *" dial_redraw "* ]]; then   # the decoded trace: lens table name, 43 fields, dial in 41
  T=$OUT/dial_redraw/trace.txt
  if grep -q "LensType 7 222 = kit18-55" "$T" && grep -q "TVD 38 = 2.6 s (TV8 -11)" "$T" && grep -q "dial AV (1C)" "$T"; then echo "CPUCOM TRACE PASS ($T)"
  else echo "CPUCOM TRACE FAIL ($T)"; rc=1; fi
fi
[ $rc = 0 ] && echo "EMU SUITE PASS" || echo "EMU SUITE FAIL"; exit $rc
