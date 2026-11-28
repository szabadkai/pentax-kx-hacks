#!/bin/bash
# prof.sh [NAME]: PC-sampling profile of the NES app in the simulator (play.scn, samples every 101st instruction
# while the game runs), with the profiler copy of the simulator in agents/doom/simprof.  Prints the top functions.
NESD=$(cd "$(dirname "$0")/../.." && pwd)
export DOOMBIN=${DOOMBIN:-$HOME/pentax-kx-hacks/decomp/build/nes/DOOM.BIN}
source "$NESD/../doom/test/lib.sh"
SC=$XP/agents/doom/simprof/classes
V=$XP/decomp/build/nes/prof/${1:-p}; rm -rf "$V"; mkdir -p "$V"
NOWAD=1 doomcard "$V/card.img"
python3 -I "$XP/tools/fat32.py" "$V/card.img" put "$XP/decomp/build/nes/GAME.NES" /APP/GAME.NES > /dev/null
simrun "$V" ${MSTEPS:-1500} -Dfw="$MOD" -Dscenario="$NESD/test/sim/play.scn" -DpcProf="$V/prof.tsv" -DpcProfEvery=101 \
  -DpcProfFrom=${FROM:-900000000} $EXTRA
uart "$V" | grep -E '^NES: (exit|audio)' | sed 's/^/  /'
python3 -I "$XP/agents/doom/simprof/sym.py" "$V/prof.tsv" "$V/run.log" "$XP/decomp/build/nes/a.map" | head -${TOP:-25}
