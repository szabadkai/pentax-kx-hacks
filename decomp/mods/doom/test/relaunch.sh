#!/bin/bash
# Two launches in one power cycle: both through the cached view (stage 1 guard), both exit cleanly.
source "$(dirname "$0")/lib.sh"; sim_compile; mkdir -p "$O"
doomrun "$O/relaunch" ${MSTEPS:-3050} "$DT/relaunch.scn" "" $EXTRA
V=$O/relaunch; uart "$V" | grep -E 'stage 1|DOOM: exit|LDR' | sed 's/^/  uart: /'
chk "[ \$(uart $V | grep -c 'stage 1: running through the cached view') = 2 ]" "both launches cached"
chk "[ \$(uart $V | grep -c '^DOOM: exit$') = 2 ]" "both exits clean"
chk "[ \"\$(crc $V back2)\" = \"\$(crc $V before)\" ]" "status screen after the second exit = before"
exit $ok
