#!/bin/bash
# End-to-end capture regression (runs on this Mac, ~16 s): cold boot with an SD card, scripted shutter release
# (scripts/release-full.txt), then check the firmware wrote DCIM/100_0101/IMGP0001.JPG.
#   scenarios/capture-test.sh [FIRMWARE.bin] [EXPECTED_SIZE]
# With no arguments: stock 1.03, expected size 5381290 bytes (deterministic with -DrtcTime).
# Output: out/capture/{card.img,IMGP0001.JPG,lcd_composite.png,run.log}. Exit 0 = file present (and size matches).
set -e
D=$(cd "$(dirname "$0")/.." && pwd)
FW=${1:-$HOME/pentax-kx-hacks/fw/kx103_main.bin}; WANT=${2:-}
[ -z "$1" ] && WANT=5381290   # history: 7091103 (r5) -> 7118656 (AWB, capped) -> 5317107 (r10 buffer-full fixes) -> 5043580 (r11 fidelity: rounding, MHC demosaic, sharpening, chroma NR) -> 5381290 (r16 isoidx: sharpening refit ipSharpIn 40)
O=$D/out/capture; rm -rf "$O"; mkdir -p "$O"; cp "$D/sd/card.img" "$O/card.img"
J=/opt/homebrew/opt/openjdk@17/bin/java; NH=$HOME/pentax-kx-hacks/ext/nikon-firmware-tools/Java/Emulator
$J -Xmx2000m -DrtcTime=2026-11-05T12:00:00 -DsdImage="$O/card.img" -DcpuMsgs="$D/scripts/release-full.txt" \
   -DipDump=false -DgfxLog=false -DrzLog=false -DoutDir="$O" \
   -cp "$D/build/kx:$D/build/nhemu:$NH/lib/*" KxBoot "$FW" 500 "$D/kx-stubs.txt" > "$O/run.log" 2>&1 || true
if python3 -I "$HOME/pentax-kx-hacks/tools/fat32.py" "$O/card.img" get /DCIM/100_0101/IMGP0001.JPG "$O/IMGP0001.JPG" 2>/dev/null; then
  SZ=$(stat -f %z "$O/IMGP0001.JPG")
  if [ -n "$WANT" ] && [ "$SZ" != "$WANT" ]; then echo "CAPTURE FAIL: IMGP0001.JPG is $SZ bytes, expected $WANT"; exit 1; fi
  echo "CAPTURE PASS: IMGP0001.JPG $SZ bytes ($O)"
else
  echo "CAPTURE FAIL: no DCIM/100_0101/IMGP0001.JPG on the card (see $O/run.log)"; exit 1
fi
