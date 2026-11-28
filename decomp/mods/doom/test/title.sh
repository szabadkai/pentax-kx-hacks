#!/bin/bash
# M2: DOOM.BIN loaded from the card, DOOM1.WAD loaded, title screen on the video layer (simulator, cold boot).
source "$(dirname "$0")/lib.sh"; sim_compile; mkdir -p "$O"
doomrun "$O/title" ${MSTEPS:-2400} "$DT/title.scn" "" $EXTRA
V=$O/title; uart "$V" | grep -E '^(LDR|DOOM|APP)' | head -60 | sed 's/^/  uart: /'
chk "uart $V | grep -q 'LDR: C:.APP.DOOM.BIN loaded'" "DOOM.BIN loaded and relocated"
chk "uart $V | grep -q 'W_KX_OpenFile: .*mapped'" "DOOM1.WAD read into RAM (mapped)"
chk "[ \$(\$IMG count $V/title.png 0 0 0 30) -lt 250000 ]" "title screen drawn"
exit $ok
