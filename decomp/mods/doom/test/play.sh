#!/bin/bash
# M3: start a game with the camera's keys, walk, fire, automap, quit with MENU held; the camera comes back (simulator).
source "$(dirname "$0")/lib.sh"; sim_compile; mkdir -p "$O"
doomrun "$O/play" ${MSTEPS:-3200} "$DT/play.scn" "" $EXTRA
V=$O/play; uart "$V" | grep -E '^(LDR|DOOM|APP)' | grep -v -E 'DOOM: (fps| [A-Z])' | head -40 | sed 's/^/  uart: /'
chk "uart $V | grep -q 'DOOM: MENU held, quit'" "MENU held quits"
chk "uart $V | grep -q '^DOOM: exit$'" "Doom returned to the launcher"
chk "[ \"\$(crc $V after)\" = \"\$(crc $V before)\" ]" "status screen after exit = before ($(crc $V before))"
chk "[ \"\$(crc $V walk)\" != \"\$(crc $V start)\" ]" "UP moved the player"
exit $ok
