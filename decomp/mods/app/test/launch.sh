#!/bin/bash
# Trigger, screen takeover, keys, exit, relaunch (simulator, ~1 min).  SIMULATION ONLY.
#  Av held + MENU on the status screen starts the app; the 4-way pad moves the square (yellow 255,220,0), OK
#  turns it red while held (proto) / changes its colour (hello); MENU exits: the status screen is back pixel for pixel;
#  MENU then opens the normal menu; Av + MENU in the menu starts the app again; MENU exits back to the same menu.
source "$(dirname "$0")/lib.sh"; sim_compile; mkdir -p "$O"
modsnap "$O/launch" 1100 -Dscenario="$T/launch.scn"
L=$O/launch; uart "$L" > "$L/uart.txt"; sed 's/^/  uart: /' "$L/uart.txt" | head -20
B0=$($IMG bbox "$L/app0.png" 255 220 0 24 70 390); B1=$($IMG bbox "$L/app1.png" 255 220 0 24 70 390)   # the square, above the colour strip
echo "  square before RIGHT: $B0, after: $B1"
chk "pass $L" "scenario: status screen and menu CRCs identical before / after the app (4 expects)"
chk "[ \$(grep -c 'APP: start\|PROTO: start' $L/uart.txt) = 2 ] && [ \$(grep -c 'APP: exit\|PROTO: exit' $L/uart.txt) = 2 ]" "app started twice (status screen, menu) and exited twice"
chk "[ '$(crc $L app0)' != '$(crc $L before)' ] && [ '$(crc $L app2)' != '$(crc $L menu)' ]" "the app owns the screen (app CRCs differ from the camera's)"
chk "[ '$B0' != none ] && [ '$B1' != none ] && [ \$(echo $B1 | cut -d' ' -f1) -gt \$(echo $B0 | cut -d' ' -f1) ]" "4-way RIGHT (GPIO 0x5A0) moves the square right"
chk "[ \$(\$IMG count $L/app_ok.png 253 73 0 4) -gt 1000 ]" "OK changes the square's colour (red 255,64,48 = the camera's nearest, 253,73,0)"
if grep -q '^HELLO:' "$L/uart.txt"; then
  chk "grep -q 'KEY: RIGHT DOWN' $L/uart.txt && grep -q 'KEY: OK DOWN' $L/uart.txt && grep -q 'KEY: MENU DOWN' $L/uart.txt" "hello app: key events RIGHT, OK, MENU logged"
  chk "grep -q 'KEY: DIAL+ DOWN' $L/uart.txt" "hello app: rear e-dial click event (41 frame value field)"
fi
exit $ok
