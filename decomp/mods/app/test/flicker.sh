#!/bin/bash
# The camera's palette while the app runs (simulator, ~25 s).  SIMULATION ONLY.  See flicker.scn.
# On a real K-x the first version showed red text on black, flashing about once a second: its palette writes were not
# shown and the GUI's unused entries 01-0E (red, bit 27) blink.  lib.sh runs the simulator with that behaviour
# (-DlcdPalLock -DlcdBlink), with periodic body frames on top.  The app must show its own colours, steadily.
source "$(dirname "$0")/lib.sh"; sim_compile; mkdir -p "$O"
modsnap "$O/flicker" 900 -Dscenario="$T/flicker.scn"
F=$O/flicker; uart "$F" | sed 's/^/  uart: /'
st=$(for i in $(seq -w 0 15); do $IMG crc $F/f$i.png 0 80 140 480; done | sort -u | wc -l | tr -d ' ')
ct=$(for i in 00 04 08 12 15; do $IMG crc $F/f$i.png 80 140; done | sort -u | wc -l | tr -d ' ')
chk "pass $F && ! grep -q 'LCD palette: write' $F/run.log" "no palette write while the screen is on; status screen identical after exit"
chk "[ $st = 1 ]" "16 shots over 4 emulated s: everything but the counters identical (no blink)"
chk "[ $ct = 5 ]" "the counters still update ($ct of 5 samples differ)"
chk "[ \$(\$IMG count $F/f05.png 19 10 55 4) -gt 150000 ] && [ \$(\$IMG count $F/f05.png 255 255 253 4) -gt 1000 ]" "the app's colours: dark blue background, white text"
chk "uart $F | grep -q '^APP: exit$'" "the camera did not redraw while the app ran (no GUI flip)"
exit $ok
