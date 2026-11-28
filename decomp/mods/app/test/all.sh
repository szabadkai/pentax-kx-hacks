#!/bin/bash
# Every app test (simulator on the Mac, ~25 min).  SIMULATION ONLY.
#   BUILD=app (default) | filmsim-app | filmsim2-app | app-proto | filmsim-app-proto ;  FROM=filmsim / filmsim2 /
#   camera / camera1 for the updater tests of a combined build starting from film-sim v1 / v2 / the filmsim2-app
#   on the camera (v2, a3783d3b..) / the first one (v1).
cd "$(dirname "$0")"; r=0
case "$BUILD" in filmsim2-app) comb=filmsim2_combined ;; filmsim-app*) comb=filmsim_combined ;; *) comb= ;; esac
for t in launch file shoot poweroff dial flicker video idle fwupdate powercut $comb; do echo "== $t ($BUILD)"; ./$t.sh || r=1; done
exit $r
