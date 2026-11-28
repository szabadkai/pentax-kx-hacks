#!/bin/bash
# film-sim v2's own test/sim_shoot.sh on the combined image decomp/build/filmsim2-app (or BUILD=...; its "v2" = v2 + app),
# path-substituted (the film-sim v2 script is not edited; its javac into ~/pentax-kx-hacks/sim/build is replaced by our classes).
# Then every v2_* shot's IPU WB line and JPEG are compared with the newest v2-alone run (decomp/build/filmsim-v2/shoot-*).
source "$(dirname "$0")/lib.sh"; sim_compile
B=filmsim2-app; [ "$BUILD" != app ] && B=$BUILD; F=$XP/decomp/mods/filmsim2/test; O=$XP/decomp/build/$B/test; mkdir -p "$O"; S=$O/sim_shoot_combined.sh
REF=$(ls -d "$XP"/decomp/build/filmsim-v2/shoot-* | tail -1)
sed -e "s#T=\$(cd \"\$(dirname \"\$0\")\" \&\& pwd)#T=$F#" -e "s#decomp/build/filmsim-v2/kx_dec.bin#decomp/build/$B/kx_dec.bin#" \
    -e "s#R=\$XP/decomp/build/filmsim-v2/shoot-#R=$O/filmsim2-shoot-#" -e "s#SB=\$XP/sim/build/kx#SB=$SC#" \
    -e 's|^mkdir -p "$SB"; .*javac.*|:  # (classes compiled by app test/lib.sh)|' -e 's/-Dflash=/-DstopIdle=300 -Dflash=/' "$F/sim_shoot.sh" > "$S"
bash "$S" > "$O/filmsim2_combined.log" 2>&1; r=$?
sed 's/^/  /' "$O/filmsim2_combined.log"
R=$(tail -1 "$O/filmsim2_combined.log")
wb() { grep -m1 'IPU job #1:' "$1/run.log" | grep -o 'WB [0-9A-F/]*' | cut -c4-; }
same=1
for d in "$R"/v2_*/; do d=${d%/}; n=$(basename "$d"); a=$(wb "$d"); b=$(wb "$REF/$n")
  j=$(cmp -s "$d/IMGP0001.JPG" "$REF/$n/IMGP0001.JPG" && echo same || echo DIFFERENT)
  echo "  $n: WB v2+app $a / v2 $b, JPEG $j"; [ "$a" = "$b" ] && [ "$j" = same ] || same=0; done
chk "[ $r = 0 ]" "film-sim v2 test/sim_shoot.sh on $B: all checks pass"
chk "[ $same = 1 ]" "every v2 shot on $B: same WB line and byte-identical JPEG as v2 alone ($(basename $REF))"
exit $ok
