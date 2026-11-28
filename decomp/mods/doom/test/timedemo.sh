#!/bin/bash
# Benchmark: -timedemo demo3, uncapped, in emulated time (simulator, ~8 min on the Mac): demo3 (E1M7, 2,134 tics, the shortest).
# 12 G steps (145 emulated s) cover down to ~15 fps.
source "$(dirname "$0")/lib.sh"; sim_compile; mkdir -p "$O"
doomrun "$O/timedemo" ${MSTEPS:-12600} "$DT/timedemo.scn" "-timedemo demo3" $EXTRA
uart "$O/timedemo" | grep -E 'timed|realtics' | sed 's/^/  /'
chk "uart $O/timedemo | grep -q 'timed .* gametics in .* realtics'" "timedemo finished"
exit $ok
