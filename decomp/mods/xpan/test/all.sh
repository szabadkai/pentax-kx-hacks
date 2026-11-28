#!/bin/bash
# All xpan tests (Mac).  SIMULATION ONLY.  ~1 h with powercut.sh; outputs in decomp/build/$BUILD/test/.
T=$(cd "$(dirname "$0")" && pwd); rc=0
for t in static shoot lv persist fwupdate powercut regress; do
  echo "== $t"; bash "$T/$t.sh" || rc=1
done
for b in xpan-rz filmsim-xpan aflens-filmsim-xpan; do echo "== shoot on $b"; BUILD=$b bash "$T/shoot.sh" || rc=1; done
for b in filmsim-xpan aflens-filmsim-xpan; do echo "== film-sim test on $b"; BUILD=$b bash "$T/filmsim_combined.sh" || rc=1; done
[ $rc = 0 ] && echo "XPAN TESTS PASS" || echo "XPAN TESTS: FAILURES"; exit $rc
