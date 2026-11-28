# film-sim's own test/sim_shoot.sh on the combined image (decomp/build/${BUILD:-filmsim-app}), path-substituted (copied from mods/xpan/test).
# (the film-sim script is not edited; its javac into ~/pentax-kx-hacks/sim/build is replaced by our private classes).
source "$(dirname "$0")/lib.sh"; sim_compile
B=${BUILD:-filmsim-app}; [ "$B" = app ] && B=filmsim-app
F=$XP/decomp/mods/filmsim/test; O=$XP/decomp/build/$B/test; mkdir -p "$O"; S=$O/sim_shoot_combined.sh
sed -e "s#T=\$(cd \"\$(dirname \"\$0\")\" \&\& pwd)#T=$F#" -e "s#decomp/build/filmsim/kx_dec.bin#decomp/build/$B/kx_dec.bin#" \
    -e "s#R=\$XP/decomp/build/filmsim/shoot-#R=$O/filmsim-shoot-#" -e "s#SB=\$XP/sim/build/kx#SB=$SC#" \
    -e 's|^mkdir -p "$SB"; .*javac.*|:  # (classes compiled by app test/lib.sh)|' -e 's/-Dflash=/-DstopIdle=300 -Dflash=/' "$F/sim_shoot.sh" > "$S"
bash "$S" > "$O/filmsim_combined.log" 2>&1; r=$?
sed 's/^/  /' "$O/filmsim_combined.log"
chk "[ $r = 0 ]" "film-sim test/sim_shoot.sh on $B: all checks pass"
exit $ok
