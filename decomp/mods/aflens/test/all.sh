#!/bin/bash
# Every aflens test in order (~20 min on the Mac; the run-all part is ~10 min).  SIMULATION ONLY.
D=$(cd "$(dirname "$0")" && pwd); rc=0
for t in static.sh lens_switch.sh ui_persist.sh debug_screen.sh "regress.sh all"; do
  echo "=== $t"; $D/$t || rc=1
done
echo; [ $rc = 0 ] && echo "AFLENS TESTS PASS" || echo "AFLENS TESTS FAIL"; exit $rc
