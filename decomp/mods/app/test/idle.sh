#!/bin/bash
# The camera's idle timers and the app (simulator, ~3 min).  SIMULATION ONLY.  See idle.scn.
# Stock: the status screen's alarm (App + 0x48, 30 s) hides the OSD (GuiWindow::OnDisplayOnOff 0x10453D82) ~30 s after
# the last key; the auto power-off timer (SysCtl, 60 s) runs too.  App keys never reach SysCtl / App, so the launcher
# stops both while the app runs and restarts them at exit as a key would.  (Steps per emulated second vary with the CPU
# load in the sim: the stock delay from a key (Av) to the LCD-off with the same body frames is 1555M steps.)
source "$(dirname "$0")/lib.sh"; sim_compile; mkdir -p "$O"
modsnap "$O/idle" 7300 -Dscenario="$T/idle.scn" -Dprobe=10453D82,101AE41C -DprobeMax=4000
I=$O/idle; uart "$I" | grep -v '^KEY' | sed 's/^/  uart: /'
off=$(grep -h '^PROBE 10453D82' "$I/run.log" | sed 's/.*step=\([0-9]*\).*/\1/')
arm=$(grep -h '^PROBE 101AE41C' "$I/run.log" | grep 'r5=00007530' | tail -1 | sed 's/.*step=\([0-9]*\).*/\1/')   # last 30 s arm
echo "  LCD-off at step ${off:-none}; last 30 s screen alarm armed at step ${arm:-none}"
chk "pass $I" "scenario: status screen before, and identical after the exit"
for s in a20 a35 a50 a65; do
  chk "[ \$(\$IMG count $I/$s.png 19 10 55 4) -gt 150000 ]" "app still on the screen in shot $s (~${s#a} s after the start)"
done
chk "[ \$(echo \"$off\" | wc -w) = 1 ] && [ -n \"$arm\" ] && [ $off -gt $arm ] && [ \$(( ${off:-0} - ${arm:-0} )) -gt 1400000000 ] && [ \$(( ${off:-0} - ${arm:-0} )) -lt 1700000000 ]" "the camera's own LCD-off came once, after the 30 s alarm the exit re-armed ($(( (${off:-0} - ${arm:-0}) / 1000000 ))M steps; stock after a key: 1555M)"
chk "[ '$(crc $I off)' != '$(crc $I after)' ]" "the LCD-off changed the screen after the exit"
chk "grep -q '^PROBE 101AE41C.*r4=805FBFE0.*r5=0000EA60' $I/run.log && [ \$(grep -h '^PROBE 101AE41C.*r4=805FBFE0' $I/run.log | sed 's/.*step=\([0-9]*\).*/\1/' | tail -1) -gt ${arm:-0} ]" "the auto power-off timer (60 s) runs again after the exit"
exit $ok
