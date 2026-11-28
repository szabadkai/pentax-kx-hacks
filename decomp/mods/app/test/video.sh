#!/bin/bash
# API version 2 (simulator, ~1 min).  SIMULATION ONLY.  See video.scn.
#  INFO: the hello app draws a 320 x 200 plasma through present_rgb_palette() on the video layer (full colour: pink /
#  magenta / cyan, which the camera's OSD palette lacks), with an FPS overlay on the see-through OSD; OK: a red flash
#  (palette change); INFO: back.  PLAY: the palette camera test (slot 01 written with the OSD layer off).  MENU: exit,
#  the status screen, the video layer registers (address, strides, +0x28) and palette slot 01 are as before.
source "$(dirname "$0")/lib.sh"; sim_compile; mkdir -p "$O"
modsnap "$O/video" 700 -Dscenario="$T/video.scn" $([ "${HW:-1}" = 0 ] || echo -DlcdVideoMute=true)
V=$O/video; uart "$V" | grep -v '^KEY' | sed 's/^/  uart: /'
chk "pass $V" "scenario: status screen, video layer registers (0x40040018.., +0x24, +0x28) and palette slot 01 as before"
chk "uart $V | grep -q '^APP: video layer on' && uart $V | grep -q '^APP: video layer off' && uart $V | grep -q '^APP: exit$'" "video layer taken and given back; clean exit"
chk "[ \$(\$IMG count $V/v1.png 255 0 255 40) -gt 3000 ] && [ \$(\$IMG count $V/v2.png 0 255 255 40) -gt 3000 ]" "full colour on the video layer: magenta and cyan"
chk "[ '$(crc $V v1)' != '$(crc $V v2)' ]" "the plasma moves (palette cycling)"
chk "[ \$(\$IMG count $V/vflash.png 0 255 255 60) -lt 100 ]" "OK: the red flash (a palette change) removes the cyan"
chk "[ \$(\$IMG count $V/v2.png 255 255 255 10) -gt 500 ] && [ \$(\$IMG count $V/v2.png 0 0 0 10) -gt 15000 ]" "overlay on the OSD: white text on black bars"
chk "[ \$(\$IMG count $V/back.png 19 10 55 4) -gt 150000 ]" "INFO: back to the OSD screen"
chk "[ \$(\$IMG count $V/ptest.png 255 0 255 12) -gt 3000 ] && uart $V | grep -q 'palette test: slot 01 written'" "palette test: slot 01 rewritten with the OSD layer off (the sim shows it; the camera decides)"
chk "! grep -q 'LCD palette: write' $V/run.log" "no palette write while the OSD layer is on"
fps=$(uart $V | sed -n 's/^HELLO: video fps //p' | tail -1); echo "  video demo: $fps fps (sim)"
exit $ok
