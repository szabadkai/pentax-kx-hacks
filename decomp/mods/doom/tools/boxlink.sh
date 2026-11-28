#!/bin/bash
# boxlink.sh BASE NAME (on the build box, in the distrobox): link obj/*.obj + lib911 at BASE (CODE, CONST, INIT, DATA
# in that order) -> link/NAME.abs, NAME.map, NAME.mhx, NAME.bin (flat from BASE, 4 MB max; DATA = bss is not in it).
cd "$(dirname "$0")/.."
B=$1; N=$2; mkdir -p link
rm -f link/$N.abs link/$N.mhx link/$N.map link/$N.bin
SECS=${SECS:-CODE_4+CODE+CONST+INIT+DATA}
./sw.sh flnk911s -cpu MB91680 -a -Xset_rora -sc "$SECS=$B" -e _kxdoom_main -pw 200 -o link/$N.abs -m link/$N.map obj/*.obj > link/$N.log 2>&1
cat link/$N.log
./sw.sh f2ms -o link/$N.mhx link/$N.abs >> link/$N.log 2>&1
python3 tools/srec2bin.py link/$N.mhx $B 0x400000 link/$N.bin
