#!/bin/bash
# Real shutter-release test in the simulator: a set-up camera, Cross Processing chosen in the menu
# (test/cp_shoot_N.scn), then a shot in the same session (the setting isn't kept across power-off).
# Stock and mod, N = 0 (Off) and 1-3. Checks: a JPEG is written each time; Off is byte-identical to
# stock; the mod calls film_load; Presets 1-3 differ from stock.
# Uses ~/pentax-kx-hacks/sim (scenario "shoot" command, merged 2026-11-06); compiles its sources first, as run.sh does.
# Output: decomp/build/filmsim/shoot-YYYYmmdd-HHMMSS/{stock,film}_N/IMGP0001.JPG
set -e
XP=$HOME/pentax-kx-hacks; T=$(cd "$(dirname "$0")" && pwd); NH=$XP/ext/nikon-firmware-tools/Java/Emulator
SB=$XP/sim/build/kx
mkdir -p "$SB"; /opt/homebrew/opt/openjdk@17/bin/javac -nowarn -cp "$XP/sim/build/nhemu:$NH/lib/*" -d "$SB" "$XP"/sim/src/Kx*.java
R=$XP/decomp/build/filmsim/shoot-$(date +%Y%m%d-%H%M%S); mkdir -p "$R"
FILM=$R/film_main.bin; head -c $((0xA00000)) "$XP/decomp/build/filmsim/kx_dec.bin" > "$FILM"
F32="python3 -I $XP/tools/fat32.py"
shoot() { # name fw n
  O=$R/$1; mkdir "$O"; cp "$XP/sim/sd/card.img" "$O/card.img"
  /opt/homebrew/opt/openjdk@17/bin/java -Xmx2000m -DrtcTime=2026-11-05T12:00:00 -DsdImage="$O/card.img" \
    -DcpuMsgs="$XP/sim/cpu-msgs.txt" -DipDump=false -DgfxLog=false -DrzLog=false -DoutDir="$O" -Dfw="$2" \
    -Dflash="$XP/sim/state/eeprom_configured.bin" -DflashOut="$O/flash_out.bin" -Dscenario="$T/cp_shoot_$3.scn" \
    -Dprobe=10650000,1054AE46 -DprobeMax=1 \
    -cp "$SB:$XP/sim/build/nhemu:$NH/lib/*" KxBoot "$XP/fw/kx103_main.bin" 1400 "$XP/sim/kx-stubs.txt" > "$O/run.log" 2>&1 || true
  d=$($F32 "$O/card.img" ls /DCIM | awk '/^[0-9]+_[0-9]+\//{sub("/","",$1);print $1}' | head -1)
  [ -n "$d" ] && $F32 "$O/card.img" get "/DCIM/$d/IMGP0001.JPG" "$O/IMGP0001.JPG" 2>/dev/null || true; }
for n in 0 1 2 3; do shoot stock_$n "$XP/fw/kx103_main.bin" $n & shoot film_$n "$FILM" $n & wait; done   # 2 at a time
ok=0; chk() { if eval "$1"; then echo "ok   $2"; else echo "FAIL $2"; ok=1; fi; }
for n in 0 1 2 3; do for v in stock film; do chk "[ -s $R/${v}_$n/IMGP0001.JPG ]" "$v $n: JPEG written ($(stat -f %z $R/${v}_$n/IMGP0001.JPG 2>/dev/null || echo 0) bytes)"; done; done
for n in 0 1 2 3; do chk "grep -q 'PROBE 10650000' $R/film_$n/run.log" "film $n: film_load called"; done
chk "cmp -s $R/stock_0/IMGP0001.JPG $R/film_0/IMGP0001.JPG" "Off: identical to stock"
for n in 1 2 3; do chk "grep -q 'PROBE 1054AE46' $R/film_$n/run.log" "film $n: Cross Processing applied"
  chk "! cmp -s $R/stock_$n/IMGP0001.JPG $R/film_$n/IMGP0001.JPG" "Preset $n: differs from stock"; done
echo "$R"; exit $ok
