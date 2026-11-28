#!/bin/sh
# Stage 1 end to end: debug on + all five CAMERA=>SD items through the menus, debug off, MENU at power-on.
# Usage: scenarios/debugmode-suite.sh [OUTDIR]   (Mac, about 2.5 minutes). Exit 0 = everything as expected.
# Merged from the debugmode agent (notes/kx-debugmode.md). SIMULATION ONLY: Stage 1 is NOT read-only on a camera
# (DEBUG_MODE EN/DIS erase and reprogram flash sectors 2, 3 and 0x10030000).
set -e
SIM=$(cd "$(dirname "$0")/.." && pwd); O=${1:-$SIM/out/debugmode}; S=$SIM/scenarios/debugmode; T=$HOME/pentax-kx-hacks/tools
J=/opt/homebrew/opt/openjdk@17/bin; NH=$HOME/pentax-kx-hacks/ext/nikon-firmware-tools/Java/Emulator
sim() { OUT=$1; M=$2; shift 2; mkdir -p "$OUT"; $J/java -Xmx1500m -Djava.awt.headless=true -DoutDir="$OUT" -DrtcTime=2026-11-05T12:00:00 -DcpuMsgs=$SIM/cpu-msgs.txt "$@" -cp "$SIM/build/kx:$SIM/build/nhemu:$NH/lib/*" KxBoot $HOME/pentax-kx-hacks/fw/kx103_main.bin $M $SIM/kx-stubs.txt > "$OUT/log.txt" 2>&1; }
rm -rf "$O"; mkdir -p "$O"
cp $HOME/pentax-kx-hacks/sim/sd/card.img "$O/card_on.img"; cp $HOME/pentax-kx-hacks/sim/sd/card.img "$O/card_off.img"
python3 -I $T/fatcard.py "$O/card_on.img" put $HOME/pentax-kx-hacks/cards/1-debug-on/MODSET.492 MODSET.492
python3 -I $T/fatcard.py "$O/card_off.img" put $HOME/pentax-kx-hacks/cards/1-debug-off/MODSET.492 MODSET.492
cp $HOME/pentax-kx-hacks/sim/state/eeprom_configured.bin "$O/flash0.bin"
run() { n=$1; shift; sim "$O/$n" 0 -DflashLog=false "$@"; grep "SCENARIO RESULT\|SCENARIO FAIL\|FLASH erase\|FLASH saved\|BODYDBG [0-9]" "$O/$n/log.txt" | sed "s/^/[$n] /"; grep -q "SCENARIO RESULT.*PASS" "$O/$n/log.txt"; }
run on   -DsdImage="$O/card_on.img"  -Dflash="$O/flash0.bin" -DflashOut="$O/flash1.bin" -Dscenario=$S/stage1_on.scn
run mb1  -Dflash="$O/flash1.bin" -DflashOut="$O/mb1_flash.bin" -Dscenario=$S/stage1_menuboot.scn -Dprobe=104A374A -DprobeMax=1
run off  -DsdImage="$O/card_off.img" -Dflash="$O/flash1.bin" -DflashOut="$O/flash2.bin" -Dscenario=$S/stage1_off.scn
run mb2  -Dflash="$O/flash2.bin" -DflashOut="$O/mb2_flash.bin" -Dscenario=$S/stage1_menuboot.scn -Dprobe=104A374A -DprobeMax=1
mkdir -p "$O/backup"; python3 -I $T/fatcard.py "$O/card_on.img" getall KB492 "$O/backup"
python3 -I $S/check.py "$O" && echo "DEBUGMODE SUITE PASS" || { echo "DEBUGMODE SUITE FAIL"; exit 1; }
