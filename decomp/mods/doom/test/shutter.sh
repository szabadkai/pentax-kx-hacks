#!/bin/bash
# The shutter during Doom with the emulated body CPU (flash up and charging = the body's own release path): no picture.
source "$(dirname "$0")/lib.sh"; sim_compile; mkdir -p "$O"
V=$O/shutter${SUFFIX}
doomrun "$V" ${MSTEPS:-2800} "$DT/shutter.scn" "" -DbodyCpu=emulated $EXTRA
uart "$V" | grep -E 'DOOM: (shutter|exit|MENU)' | sed 's/^/  uart: /'
st=$(grep -a -o -E 'DSP->CPU: 01 08( [0-9A-F]{2}){8}' "$V/run.log" | awk '{print $9}' | tr '\n' ' ')
echo "  01 status byte 5 sent: $st"
chk "! python3 -I $XP/tools/fat32.py $V/card.img ls /DCIM 2>/dev/null | grep -q ." "no picture taken"
chk "[ \$(grep -a -c 'body drives DSP INT0 = 1' $V/run.log) -le 1 ]" "no exposure (body INT0 only at boot)"
chk "uart $V | grep -q 'DOOM: MENU held, quit'" "Doom still running after the shutter press"
chk "echo '$st' | grep -q '01 00 *\$'" "status byte 5 bit 0 set during Doom and clear again after"
exit $ok
