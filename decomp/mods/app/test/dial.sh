#!/bin/bash
# GUI flips while the app runs (simulator, ~40 s).  SIMULATION ONLY.  See dial.scn.
source "$(dirname "$0")/lib.sh"; sim_compile; mkdir -p "$O"
modsnap "$O/dial" 700 -Dscenario="$T/dial.scn" -Dwatch=400400C8:4 &
snaprun "$O/dial_stock" 700 -Dscenario="$T/stock_dial.scn"; wait
echo "  GUI flips while the app ran: $(grep -h 'WATCH.*pc=1053E1D0 W32' $O/dial/run.log | awk '$2 > 450000000 && $2 < 590000000' | wc -l | tr -d ' ')"
uart "$O/dial" | sed 's/^/  uart: /'
chk "pass $O/dial && [ \$(\$IMG count $O/dial/app_dial.png 255 220 0) -gt 1000 ]" "app still on top after the camera redrew (square visible)"
chk "[ '$(crc $O/dial after)' = '$(crc $O/dial_stock after)' ]" "after exit: the camera's current screen, as on stock at the same step ($(crc $O/dial_stock after))"
exit $ok
