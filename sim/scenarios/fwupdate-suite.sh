#!/bin/bash
# Firmware-updater rehearsal (Mac, ~1 min): the camera's own updater applies the stock FWDC206B.BIN over stock 1.03.
# Card = copy of sd/card.img with FWDC206B.BIN at the root; -Dfwu=true (all flash sectors + both chips modelled);
# stubs with "5A3 E0" (scenarios/fwupdate/kx-stubs-fwu.txt; the default 5A3 A0 selects the service path).
# Expect: prompt (CURRENT/UPDATE 1.03), phase 1 (body CPU reprogrammed), phase 2 (DSP flash compare: 0 sectors differ).
# SIMULATION ONLY: this rehearses the update path; it says nothing about whether flashing a real camera is safe.
D=$(cd "$(dirname "$0")" && pwd); S=$(cd "$D/.." && pwd); B=${1:-$S/build/kx}
J=/opt/homebrew/opt/openjdk@17/bin/java; NH=$HOME/pentax-kx-hacks/ext/nikon-firmware-tools/Java/Emulator
FWDC=${FWDC:-$HOME/Downloads/KX_E103M/FWDC206B.BIN}
O=$S/out/fwupdate; rm -rf "$O"; mkdir -p "$O"; cp "$S/sd/card.img" "$O/card.img"
python3 -I "$HOME/pentax-kx-hacks/tools/fat32.py" "$O/card.img" put "$FWDC" /FWDC206B.BIN || { echo "FWUPDATE SUITE FAIL: cannot build card"; exit 1; }
$J -Xmx2500m -Djava.awt.headless=true -DrtcTime=2026-11-05T12:00:00 -DcpuMsgs=$S/cpu-msgs.txt -DoutDir="$O" -DrzLog=false \
   -DgfxLog=false -DipDump=false -Dfwu=true -DflashLog=false -DsdImage="$O/card.img" -DflashImage="$O/flash_after.bin" \
   -Dscenario=$D/fwupdate/fw_update_stock.scn -cp "$B:$S/build/nhemu:$NH/lib/*" \
   KxBoot $HOME/pentax-kx-hacks/fw/kx103_main.bin 720 $D/fwupdate/kx-stubs-fwu.txt > "$O/run.log" 2>&1
r=$(grep -h "^SCENARIO RESULT" "$O/run.log" || echo "SCENARIO RESULT fw_update_stock: NO RESULT"); echo "$r"
case "$r" in *": PASS"*) echo "FWUPDATE SUITE PASS";; *) echo "FWUPDATE SUITE FAIL (see $O/run.log)"; exit 1;; esac
