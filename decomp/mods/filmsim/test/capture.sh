#!/bin/bash
# capture.sh FW.bin FLASH_STATE OUTDIR: one simulated shot (like sim/scenarios/capture-test.sh) with a saved
# settings state, probing the CCrossProcess ctor, the film_load hook and its return.
set -e
D=$HOME/pentax-kx-hacks/sim; FW=$1; FL=$2; O=$3
rm -rf "$O"; mkdir -p "$O"; cp "$D/sd/card.img" "$O/card.img"
J=/opt/homebrew/opt/openjdk@17/bin/java; NH=$HOME/pentax-kx-hacks/ext/nikon-firmware-tools/Java/Emulator
$J -Xmx2000m -DrtcTime=2026-11-05T12:00:00 -DsdImage="$O/card.img" -DcpuMsgs="${MSGS:-$D/scripts/release-full.txt}" \
   -Dflash="$FL" ${EXTRA:-} -Dprobe=1054B7B2,10650000,1054BA6E,1054BAEA -DprobeMax=3 \
   -DipDump=false -DgfxLog=false -DrzLog=false -DoutDir="$O" \
   -cp "$D/build/kx:$D/build/nhemu:$NH/lib/*" KxBoot "$FW" ${MSTEPS:-500} "$D/kx-stubs.txt" > "$O/run.log" 2>&1 || true
python3 -I "$HOME/pentax-kx-hacks/tools/fat32.py" "$O/card.img" get /DCIM/100_0101/IMGP0001.JPG "$O/IMGP0001.JPG" >/dev/null 2>&1 \
  && echo "$(basename "$O"): $(stat -f %z "$O/IMGP0001.JPG") bytes" || echo "$(basename "$O"): NO JPEG"
