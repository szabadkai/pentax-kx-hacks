#!/bin/bash
# Build DOOM.BIN (doomgeneric for the K-x app launcher).  SIMULATION ONLY: never flash anything built here.
#
#   ./build.sh            stage = doomgeneric e257a09 (from the clone) + patches/*.patch + src/ -> compile and link
#                         on the box (Softune, ~/kxdecomp-doom) -> decomp/build/doom/DOOM.BIN
#   DGSRC=dir ./build.sh  use an already patched doomgeneric tree instead (development)
#
# The clone (ext/doom/src/doomgeneric) is only read (git archive); none of its build scripts run.
set -e
MOD=$(cd "$(dirname "$0")" && pwd); DEC=$(cd "$MOD/../.." && pwd); XP=$(cd "$DEC/.." && pwd)
CLONE=$XP/ext/doom/src/doomgeneric
OUT=$DEC/build/doom; ST=$OUT/stage
KEY=${KEY:-$HOME/.ssh/id_ed25519}
BOX=${BOX:-kxbox}; BD=${BOXDIR:-kxdecomp-doom}
R="ssh -o ConnectTimeout=8 -i $KEY $BOX"; RS="rsync -az -e 'ssh -i $KEY'"
# doomgeneric sources compiled (the Makefile's list without the X11 front end and the sound / music back ends)
DG="am_map doomdef doomstat dstrings d_event d_items d_iwad d_loop d_main d_mode d_net f_finale f_wipe g_game
 hu_lib hu_stuff info i_input i_sound i_system i_timer i_video m_argv m_bbox m_cheat m_config m_controls m_fixed m_menu
 m_misc m_random p_ceilng p_doors p_enemy p_floor p_inter p_lights p_map p_maputl p_mobj p_plats p_pspr p_saveg
 p_setup p_sight p_spec p_switch p_telept p_tick p_user r_bsp r_data r_draw r_main r_plane r_segs r_sky r_things
 sounds st_lib st_stuff s_sound tables v_video wi_stuff w_file w_main w_wad z_zone doomgeneric dummy
 statdump w_checksum sha1"

mkdir -p "$OUT"; rm -rf "$ST"; mkdir -p "$ST/src" "$ST/dg"
if [ -n "$DGSRC" ]; then cp "$DGSRC"/*.c "$DGSRC"/*.h "$ST/dg/"
else
  git -C "$CLONE" archive e257a09 doomgeneric | tar -x -C "$ST/dg" --strip-components=1
  for p in "$MOD"/patches/*.patch; do [ -f "$p" ] && (cd "$ST/dg" && patch -s -p1 < "$p"); done
fi
for f in $DG; do cp "$ST/dg/$f.c" "$ST/src/"; done
cp "$ST/dg"/*.h "$ST/src/"
cp "$MOD"/src/* "$ST/src/"
cp "$DEC/mods/app/src/kxapp.h" "$DEC/mods/app/src/app_font.h" "$ST/src/"   # the app API and the 5x7 font
rm -rf "$ST/dg"
cp -R "$MOD/include" "$MOD/tools" "$ST/"

$R "mkdir -p $BD" && eval $RS --delete --exclude obj --exclude sw.sh --exclude inbox.sh --exclude t --exclude link --exclude cc.log "$ST/" $BOX:$BD/
$R "cd $BD && ./inbox.sh 'cd ~/$BD && ./tools/boxbuild.sh'" 2>&1 | grep -v -e '\[ OK' -e 'Container' -e '^.0m$' > "$OUT/link.log" || true
eval $RS $BOX:$BD/cc.log "$OUT/cc.log"
grep -c '^ok' "$OUT/cc.log" | sed 's/^/compiled: /'; grep FAIL "$OUT/cc.log" && { echo "compile failed (errors: $BOX:$BD/obj/*.err)"; exit 1; }
grep -E '\*\*\*' "$OUT/link.log" && { echo "link failed"; exit 1; }
eval $RS "$BOX:$BD/link/{a,b}.{bin,map}" "$OUT/"
python3 -I "$MOD/tools/mkdoombin.py" "$OUT" | tee "$OUT/mkbin.log"
