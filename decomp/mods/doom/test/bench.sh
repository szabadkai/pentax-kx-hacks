#!/bin/bash
# Memory benchmark screen (kx_bench.c) in the simulator: it must finish, show its table, and hand over to Doom.
# The simulator has no caches, so its numbers only show that every row runs; the camera's are the real ones.
source "$(dirname "$0")/lib.sh"; sim_compile; mkdir -p "$O"
doombench() { doomcard "$1/card.img"; printf 'bench\r\n' > "$1/b.txt"; python3 -I "$XP/tools/fat32.py" "$1/card.img" put "$1/b.txt" /APP/BENCH.TXT > /dev/null; rm -f "$1/b.txt"; }
V=$O/bench; mkdir -p "$V"; doombench "$V"
simrun "$V" ${MSTEPS:-2400} -Dfw="$MOD" -Dscenario="$DT/bench.scn" $EXTRA
uart "$V" | grep -E '^(LDR|DOOM|APP)' | grep -v -E 'DOOM: ( |[A-Z]_)' | head -12 | sed 's/^/  uart: /'
chk "uart $V | grep -q 'W_KX_OpenFile: .*mapped'" "Doom started after the benchmark screen"
chk "[ \"\$(crc $V bench)\" != \"\$(crc $V title)\" ]" "benchmark screen shown"
exit $ok
