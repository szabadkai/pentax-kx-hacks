#!/bin/bash
# Live-view XPan framing (simulator on the Mac, ~1 min).  SIMULATION ONLY.
#  1. lv_xpan: XPan selected, Show Grid off, LV: the OSD layer (960x240, rows halved) is opaque black over layer rows
#     0-46 and 165-211 (= LCD rows 0-93 and 330-423) and clear over the 236-row 65:24 band (LCD 94-329) of the
#     424-row view, with no grid lines in it (default build, g_xpan_cfg.lv_mask = 2).
#  2. lv_grid: XPan off, Show Grid on, LV: OSD layer byte-identical to stock firmware's (stock grid untouched).
# The live picture itself is not drawn by this simulator build (stock lv_press shows none either), so the check is
# on the OSD layer the firmware draws the lines into.
source "$(dirname "$0")/lib.sh"; sim_compile
O=$XP/decomp/build/$BUILD/test; mkdir -p "$O"
snaprun "$O/lv_xpan" 750 -DloadStateKeepRom=true -Dfw="$MOD" -Dscenario="$T/lv.scn" &
snaprun "$O/lv_grid_mod" 700 -DloadStateKeepRom=true -Dfw="$MOD" -Dscenario="$T/lv_grid.scn"
wait
snaprun "$O/lv_grid_stock" 700 -Dscenario="$T/lv_grid.scn"
osd() { ls "$1"/layerC0_C*.png | head -1; }
python3 -I - "$(osd $O/lv_xpan)" "$T" > "$O/lv_xpan/lines.txt" <<'PY'
import sys; sys.path.insert(0, sys.argv[2]); import img
w, h, px = img.load(sys.argv[1])
def col(x):
    c = [px(x, y) for y in range(h)]; out, s = [], 0
    for y in range(1, h + 1):
        if y == h or c[y] != c[s]: out.append((s, y - 1, c[s])); s = y
    return out
# layer row = LCD row / 2: mask LCD 0-93 and 330-423 (opaque black), the 236-row band 94-329 transparent like the
# info-bar rows below 424; columns 450 and 930 are clear of icons in both halves of the layer
want = [(0, 46, 'M'), (47, 164, 'T'), (165, 211, 'M'), (212, 239, 'T')]
good = True
for x in (450, 930):
    r = col(x); print('column', x, [(a, b) for a, b, _ in r])
    good &= len(r) == 4 and all((a, b) == (wa, wb) for (a, b, _), (wa, wb, _) in zip(r, want)) and \
        r[0][2] == r[2][2] == (0, 0, 0) and r[1][2] == r[3][2] != (0, 0, 0)
row = [x for x in range(w) if px(x, 100) != px(450, 100)]
print('MASKS', 'OK' if good else 'BAD', 'BAND', 'OK' if not row else 'BAD %s' % img.runs(row))
PY
sed 's/^/  /' "$O/lv_xpan/lines.txt"
cp "$(osd $O/lv_xpan)" "$MODD/doc/lv_xpan_osd.png" 2>/dev/null
chk "pass $O/lv_xpan && grep -q 'MASKS OK BAND OK' $O/lv_xpan/lines.txt" "XPan: black masks over LCD rows 0-93 / 330-423, 236-row band clear"
chk "pass $O/lv_grid_mod && cmp -s $(osd $O/lv_grid_mod) $(osd $O/lv_grid_stock)" "XPan off + Show Grid: OSD layer identical to stock"
exit $ok
