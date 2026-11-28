#!/bin/bash
# Simulator smoke test of the audio test app (the sim does not model the audio unit 0x5C009000: this only checks
# that the app loads, the driver calls return, the screens draw and MENU gets back to the camera).
DOOMBIN=${DOOMBIN:-$HOME/pentax-kx-hacks/decomp/build/tone/DOOM.BIN}
TD=$(cd "$(dirname "$0")" && pwd)
source "$TD/../../doom/test/lib.sh"; sim_compile
O=$XP/decomp/build/tone/test; mkdir -p "$O"
doomrun "$O/smoke" ${MSTEPS:-1900} "$TD/smoke.scn" "" $EXTRA
V=$O/smoke; uart "$V" | grep -E 'TONE|PLAYED|NO END|8000 B|LDR|AUDIO|SFX|UNDERRUNS' | sed 's/^/  uart: /'
chk "uart $V | grep -q '^TONE: start'" "app started"
chk "uart $V | grep -q '^TONE: exit'" "app exited"
chk "[ -n \"\$(crc $V back)\" ] && [ \"\$(crc $V back)\" = \"\$(crc $V before)\" ]" "status screen after exit = before"
exit $ok
