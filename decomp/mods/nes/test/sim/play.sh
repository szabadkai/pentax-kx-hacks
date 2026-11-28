#!/bin/bash
# play.sh: the NES app in the simulator (cold boot, title, Start, run + jump, quit).  SIMULATION ONLY.
# Uses the Doom card set-up (mods/doom/test/lib.sh) with DOOMBIN = this build and APP/GAME.NES added.
NESD=$(cd "$(dirname "$0")/../.." && pwd)
export DOOMBIN=${DOOMBIN:-$HOME/pentax-kx-hacks/decomp/build/nes/DOOM.BIN}
source "$NESD/../doom/test/lib.sh"; sim_compile
O=$XP/decomp/build/nes/test; mkdir -p "$O"
V=$O/play; mkdir -p "$V"
NOWAD=1 doomcard "$V/card.img"
python3 -I "$XP/tools/fat32.py" "$V/card.img" put "$XP/decomp/build/nes/GAME.NES" /APP/GAME.NES > /dev/null
simrun "$V" ${MSTEPS:-2000} -Dfw="$MOD" -Dscenario="$NESD/test/sim/play.scn" $EXTRA
uart "$V" | grep -E '^(LDR|NES|APP|DOOM)' | head -40 | sed 's/^/  uart: /'
chk "uart $V | grep -q 'NES: .* recompiled'" "GAME.NES loaded, recompiled code in use"
chk "! uart $V | grep -q 'interpreted'" "no interpreter fallback"
chk "uart $V | grep -q 'NES: exit'" "MENU held quits"
chk "uart $V | grep -q 'AUDIO: 32 kHz'" "audio driver started"
chk "uart $V | grep -q 'NES: audio [1-9]'" "audio buffers mixed"
exit $ok
