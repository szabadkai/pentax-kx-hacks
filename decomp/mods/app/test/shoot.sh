#!/bin/bash
# Captures (simulator, ~2 min).  SIMULATION ONLY.
#  1. app not triggered: a 12M shot with the mod is byte-identical to stock's.
#  2. app started and exited, then a shot: byte-identical to a stock shot released at the same step (the EXIF time and
#     makernote timers depend on the release time, so the reference is taken at the same step).
source "$(dirname "$0")/lib.sh"; sim_compile; mkdir -p "$O"
modsnap "$O/off_mod" 700 -Dscenario="$T/shoot12m.scn" &
snaprun "$O/off_stock" 700 -Dscenario="$T/shoot12m.scn"; wait
modsnap "$O/after_mod" 900 -Dscenario="$T/app_shoot.scn" &
snaprun "$O/after_stock" 900 -Dscenario="$T/stock_late.scn"; wait
for d in off_mod off_stock after_mod after_stock; do echo "  $d: $(stat -f %z "$O/$d/shot.jpg" 2>/dev/null) bytes"; done
chk "pass $O/off_mod && pass $O/off_stock && cmp -s $O/off_mod/shot.jpg $O/off_stock/shot.jpg" "app not triggered: 12M JPEG byte-identical to stock"
chk "pass $O/after_mod && pass $O/after_stock && cmp -s $O/after_mod/shot.jpg $O/after_stock/shot.jpg" "after the app ran and exited: JPEG byte-identical to stock released at the same step"
exit $ok
