#!/bin/bash
# Power-off while the app runs (simulator, ~30 s).  SIMULATION ONLY.
# The body's power-off command (70 00) arrives while the app owns screen and keys.  The DSP must save the settings
# exactly as stock does (sector 2 written; the saved flash image identical to a stock power-off) and finish with 70 05.
source "$(dirname "$0")/lib.sh"; sim_compile; mkdir -p "$O"
modsnap "$O/poweroff" 800 -Dscenario="$T/poweroff.scn" -DflashLog=true &
snaprun "$O/poweroff_stock" 800 -Dscenario="$T/stock_off.scn" -DflashLog=true; wait
grep -h "FLASH erase\|DSP->CPU: 70" "$O/poweroff/run.log" | cut -c1-110 | sed 's/^/  /'
chk "pass $O/poweroff && grep -q 'start' <(uart $O/poweroff)" "app running when the power-off command arrives"
chk "grep -q 'FLASH erase sector 2' $O/poweroff/run.log && grep -q 'DSP->CPU: 70 05' $O/poweroff/run.log" "settings sector 2 saved, DSP answered 70 05 (power-off complete)"
chk "cmp -s $O/poweroff/flash_out.bin $O/poweroff_stock/flash_out.bin" "saved parameter flash identical to a stock power-off"
exit $ok
