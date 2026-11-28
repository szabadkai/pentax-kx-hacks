#!/bin/bash
# v2 shutter-release test in the simulator: a set-up camera, Cross Processing chosen in the menu (test/cp_shoot_N.scn,
# N = 0 Off, r Random, 1-3 Preset 1-3), then a shot in the same session; plus Digital Filter Toy Camera (df_shoot.scn) and
# WB Daylight set before Cross Processing Off / Preset 1 (daylight_then_cp_N.scn; with CP on, the WB key is locked).
# Firmware: stock 1.03, v1 (decomp/build/filmsim) and v2 (decomp/build/filmsim-v2). Checks:
#   every shot writes a JPEG; v2 Off and v2 Toy Camera are byte-identical to stock; v2 calls film_load and applies
#   Cross Processing; v2 Preset 1-3 get the Off shot's WB gains (IPU log "WB R/Gr/Gb/B") while stock/v1 do not;
#   v2 Random keeps stock's fixed CP WB; v2 Preset 1-3 differ from stock and from v1; with WB Daylight, v2 Off is
#   identical to stock and v2 Preset 1 gets the Daylight gains (stock: the fixed CP WB).
# Output: decomp/build/filmsim-v2/shoot-YYYYmmdd-HHMMSS/{stock,v1,v2}_N/IMGP0001.JPG
set -e
XP=$HOME/pentax-kx-hacks; T=$(cd "$(dirname "$0")" && pwd); NH=$XP/ext/nikon-firmware-tools/Java/Emulator
SB=$XP/sim/build/kx
mkdir -p "$SB"; /opt/homebrew/opt/openjdk@17/bin/javac -nowarn -cp "$XP/sim/build/nhemu:$NH/lib/*" -d "$SB" "$XP"/sim/src/Kx*.java
R=$XP/decomp/build/filmsim-v2/shoot-$(date +%Y%m%d-%H%M%S); mkdir -p "$R"
head -c $((0xA00000)) "$XP/decomp/build/filmsim/kx_dec.bin" > "$R/v1_main.bin"
head -c $((0xA00000)) "$XP/decomp/build/filmsim-v2/kx_dec.bin" > "$R/v2_main.bin"
F32="python3 -I $XP/tools/fat32.py"
shoot() { # name fw scenario
  O=$R/$1; mkdir "$O"; cp "$XP/sim/sd/card.img" "$O/card.img"
  /opt/homebrew/opt/openjdk@17/bin/java -Xmx2000m -DrtcTime=2026-11-05T12:00:00 -DsdImage="$O/card.img" \
    -DcpuMsgs="$XP/sim/cpu-msgs.txt" -DipDump=false -DgfxLog=false -DrzLog=false -DoutDir="$O" -Dfw="$2" \
    -Dflash="$XP/sim/state/eeprom_configured.bin" -DflashOut="$O/flash_out.bin" -Dscenario="$3" \
    -Dprobe=10650000,1054AE46 -DprobeMax=1 \
    -cp "$SB:$XP/sim/build/nhemu:$NH/lib/*" KxBoot "$XP/fw/kx103_main.bin" 1400 "$XP/sim/kx-stubs.txt" > "$O/run.log" 2>&1 || true
  d=$($F32 "$O/card.img" ls /DCIM | awk '/^[0-9]+_[0-9]+\//{sub("/","",$1);print $1}' | head -1)
  [ -n "$d" ] && $F32 "$O/card.img" get "/DCIM/$d/IMGP0001.JPG" "$O/IMGP0001.JPG" 2>/dev/null || true
  rm -f "$O/card.img" "$O"/jpeg1_enc*.jpg "$O"/layer*.png; }
FW_stock=$XP/fw/kx103_main.bin; FW_v1=$R/v1_main.bin; FW_v2=$R/v2_main.bin
for n in 0 r 1 2 3; do for v in stock v1 v2; do eval "shoot ${v}_$n \$FW_$v $T/cp_shoot_$n.scn" & done; wait; done   # 3 at a time
shoot stock_df "$FW_stock" "$T/df_shoot.scn" & shoot v2_df "$FW_v2" "$T/df_shoot.scn" & shoot stock_dl0 "$FW_stock" "$T/daylight_then_cp_0.scn" & wait
shoot v2_dl0 "$FW_v2" "$T/daylight_then_cp_0.scn" & shoot stock_dl1 "$FW_stock" "$T/daylight_then_cp_1.scn" & shoot v2_dl1 "$FW_v2" "$T/daylight_then_cp_1.scn" & wait
wb() { grep -m1 'IPU job #1:' "$R/$1/run.log" | grep -o 'WB [0-9A-F/]*' | cut -c4-; }
ok=0; chk() { if eval "$1"; then echo "ok   $2"; else echo "FAIL $2"; ok=1; fi; }
for n in 0 r 1 2 3 df dl0 dl1; do for v in stock v1 v2; do [ -d $R/${v}_$n ] || continue
  chk "[ -s $R/${v}_$n/IMGP0001.JPG ]" "$v $n: JPEG written ($(stat -f %z $R/${v}_$n/IMGP0001.JPG 2>/dev/null || echo 0) bytes), WB $(wb ${v}_$n)"; done; done
chk "cmp -s $R/stock_0/IMGP0001.JPG $R/v2_0/IMGP0001.JPG" "v2 Off: identical to stock"
chk "cmp -s $R/stock_df/IMGP0001.JPG $R/v2_df/IMGP0001.JPG" "v2 Digital Filter (Toy Camera): identical to stock"
chk "! cmp -s $R/stock_0/IMGP0001.JPG $R/stock_df/IMGP0001.JPG" "Digital Filter shot differs from Off (the filter is on)"
OFF=$(wb v2_0)
for n in 1 2 3; do
  chk "grep -q 'PROBE 10650000' $R/v2_$n/run.log" "v2 Preset $n: film_load called"
  chk "grep -q 'PROBE 1054AE46' $R/v2_$n/run.log" "v2 Preset $n: Cross Processing applied"
  chk "[ '$(wb v2_$n)' = '$OFF' ]" "v2 Preset $n: WB $(wb v2_$n) = Off WB $OFF"
  chk "[ '$(wb v1_$n)' != '$OFF' ] && [ '$(wb stock_$n)' != '$OFF' ]" "stock/v1 Preset $n: fixed CP WB $(wb stock_$n) / $(wb v1_$n)"
  chk "! cmp -s $R/stock_$n/IMGP0001.JPG $R/v2_$n/IMGP0001.JPG && ! cmp -s $R/v1_$n/IMGP0001.JPG $R/v2_$n/IMGP0001.JPG" "v2 Preset $n: differs from stock and v1"
done
chk "grep -q 'PROBE 1054AE46' $R/v2_r/run.log" "v2 Random: Cross Processing applied"
chk "[ '$(wb v2_r)' = '$(wb stock_r)' ] && [ '$(wb v2_r)' != '$OFF' ]" "v2 Random: stock's fixed CP WB $(wb v2_r)"
chk "cmp -s $R/v1_r/IMGP0001.JPG $R/v2_r/IMGP0001.JPG" "v2 Random: identical to v1 Random"
chk "cmp -s $R/stock_dl0/IMGP0001.JPG $R/v2_dl0/IMGP0001.JPG" "v2 Daylight + Off: identical to stock"
chk "[ '$(wb v2_dl1)' = '$(wb v2_dl0)' ] && [ '$(wb v2_dl0)' != '$OFF' ]" "v2 Daylight + Preset 1: WB $(wb v2_dl1) = Daylight WB $(wb v2_dl0) (Auto $OFF)"
chk "[ '$(wb stock_dl1)' = '$(wb stock_1)' ]" "stock Daylight + Preset 1: fixed CP WB $(wb stock_dl1)"
echo "$R"; exit $ok
