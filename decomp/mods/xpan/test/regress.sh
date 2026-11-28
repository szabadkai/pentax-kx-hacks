#!/bin/bash
# Existing simulator suites with this mod's simulator diff, on the Mac (~20 min).  SIMULATION ONLY.
#   a) stock firmware, simulator r18 + test/sim-r18.diff:  scenarios/capture-suite.sh and xpan-suite.sh
#   b) the same suites on the mod image (-Dfw through JAVA_TOOL_OPTIONS; XPan is not selected in them, so they must
#      pass unchanged; the xpan-suite's in-memory patches still apply because their old bytes are untouched)
# The suites run from a private copy of sim/scenarios (outputs in decomp/build/$BUILD/test/regress), never in ~/pentax-kx-hacks/sim/out.
source "$(dirname "$0")/lib.sh"; sim_compile
R=$XP/decomp/build/$BUILD/test/regress; rm -rf "$R"; mkdir -p "$R"; cp -r "$XP/sim/scenarios" "$R/"
for x in sd state build cpu-msgs.txt kx-stubs.txt; do ln -s "$XP/sim/$x" "$R/$x"; done
for v in stock mod; do
  E="-DstopIdle=300"; [ $v = mod ] && E="$E -Dfw=$MOD"
  for s in capture xpan; do
    JAVA_TOOL_OPTIONS="$E" SERIAL=1 "$R/scenarios/$s-suite.sh" "$SC" > "$R/${s}_$v.log" 2>&1
    rm -rf "$R/out/${s}_$v"; mv "$R/out/$( [ $s = capture ] && echo suite || echo xpan )" "$R/out/${s}_$v" 2>/dev/null
    echo "  $s-suite ($v fw): $(tail -1 "$R/${s}_$v.log")"
  done
done | tee "$R/summary.txt"
chk "[ \$(grep -c 'SUITE PASS' $R/summary.txt) = 4 ]" "capture-suite and xpan-suite pass with stock and with the mod image (simulator r18 + sim-r18.diff)"
exit $ok
