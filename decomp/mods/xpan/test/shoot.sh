#!/bin/bash
# Menu selection + capture + previews + playback, and XPan-off byte-identity (simulator on the Mac, ~6 min).
# SIMULATION ONLY.  BUILD=filmsim-xpan test/shoot.sh runs it on a combined image.
#  1. menu_shoot: Rec 1 > JPEG Recorded Pixels > XPan (LCD CRCs of the open list, XPan highlighted, closed row),
#     shot: JPEG 4288x1584, EXIF A002/A003 = 4288x1584; screennail 640x480 with content rows ~122..357 (65:24
#     letterbox, black bars); thumbnail 160x120 content ~30..89; playback decodes the main image at 4288x1584.
#  2. XPan off: 12M (snapshot setting) and 10M (chosen in the menu) shots, mod vs stock: JPEGs byte-identical.
#  -DshootReadyLevel=true (sim-r18.diff): with XPan the DSP re-signals ready before the press in this scripted
#  sequence (stock does not); the stock release model only reacts to a new edge.  See README "Simulator".
source "$(dirname "$0")/lib.sh"; sim_compile
O=$XP/decomp/build/$BUILD/test; mkdir -p "$O"
snaprun "$O/menu_shoot" 1500 -DloadStateKeepRom=true -Dfw="$MOD" -DshootReadyLevel=true -Dscenario="$T/menu_shoot.scn" &
snaprun "$O/off12_mod" 700 -DloadStateKeepRom=true -Dfw="$MOD" -Dscenario="$T/shoot12m.scn"
wait
snaprun "$O/off12_stock" 700 -Dscenario="$T/shoot12m.scn" &
snaprun "$O/off10_mod" 1500 -DloadStateKeepRom=true -Dfw="$MOD" -Dscenario="$T/shoot10m.scn"
wait
snaprun "$O/off10_stock" 1500 -Dscenario="$T/shoot10m.scn"
J1=$O/menu_shoot/xpan.jpg
python3 -I "$T/jpg.py" "$J1" > "$O/menu_shoot/jpg.txt" 2>&1; sed 's/^/  /' "$O/menu_shoot/jpg.txt"
SN=$($IMG bars "$J1.sn.jpg" 2>/dev/null); TH=$($IMG bars "$J1.th.jpg" 2>/dev/null); echo "  screennail: $SN"; echo "  thumbnail:  $TH"
chk "pass $O/menu_shoot" "menu_shoot: menu CRCs, file written, playback decodes 4288x1584 (6 expects)"
chk "grep -q 'main 4288x1584 exif 4288x1584' $O/menu_shoot/jpg.txt" "XPan JPEG: SOF 4288x1584, EXIF PixelX/YDimension 4288x1584"
chk "echo '$SN' | awk '{split(\$4,a,\"[.][.]\"); exit !(a[1]>=118 && a[1]<=126 && a[2]>=353 && a[2]<=361)}'" "screennail: 65:24 band centred in 640x480 (content ~122..357)"
RV=$($IMG rows "$O/menu_shoot/review.png" 320 8)
chk "[ '$RV' = '[(96, 331)]' ]" "instant review: band centred on LCD rows 96-331 ($RV)"
chk "echo '$TH' | awk '{split(\$4,a,\"[.][.]\"); exit !(a[1]>=28 && a[1]<=34 && a[2]>=85 && a[2]<=91)}'" "thumbnail: 65:24 band centred in 160x120 (content ~30..89)"
for s in 12 10; do
  A=$(ls $O/off${s}_mod/*.jpg 2>/dev/null | head -1); B=$(ls $O/off${s}_stock/*.jpg 2>/dev/null | head -1)
  chk "pass $O/off${s}_mod && pass $O/off${s}_stock && [ -s '$A' ] && cmp -s '$A' '$B'" "XPan off, ${s}M: mod JPEG byte-identical to stock ($(stat -f %z "$A" 2>/dev/null) bytes)"
done
exit $ok
