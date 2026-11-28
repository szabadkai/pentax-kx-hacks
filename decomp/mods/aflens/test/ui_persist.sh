#!/bin/bash
# UI + persistence (simulator, ~1.5 min).  SIMULATION ONLY.
#  1. ui:    configured camera, lens A (7/222) at boot, empty table.  Menus -> Setup 4 -> new row -> AF screen;
#            RIGHT/LEFT/GREEN edits, OK stores +40 um and sends A6 at once; reopen, edit, MENU cancels (no A6);
#            then power-off (body 70 00) writes the flash.  LCD CRCs are checked by expect-crc lines in ui.scn.
#  2. boot:  cold boot from the saved flash with lens A: A6 = +40 at boot.
#  3. stock: stock firmware, same camera: MENU -> Setup 4 -> MENU -> power-off (baseline for the flash diff).
#  Flash diff: the mod's changes = the stock baseline's changes + camera-log words 20..21 (header, 7/222 = +40).
source "$(dirname "$0")/lib.sh"; sim_compile
O=$XP/decomp/build/aflens/test/ui_persist; rm -rf "$O"; mkdir -p "$O"; MOD=$(mod_main aflens)
cp "$CFG" "$O/flash_in.bin"
simrun "$O/ui" 1700 -Dfw="$MOD" -DcpuMsgs="$T/msgs-lens.txt" -Dflash="$O/flash_in.bin" -DflashOut="$O/ui/flash_out.bin" \
   -Dscenario="$T/ui.scn" -DcpucomTrace="$O/ui/cpucom.txt"
simrun "$O/boot" 420 -Dfw="$MOD" -DcpuMsgs="$T/msgs-lens.txt" -Dflash="$O/ui/flash_out.bin" -DflashOut="$O/boot/flash_out.bin" \
   -Dscenario="$T/boot.scn" -DcpucomTrace="$O/boot/cpucom.txt"
simrun "$O/stock" 860 -Dfw="$STOCK" -DcpuMsgs="$T/msgs-lens.txt" -Dflash="$O/flash_in.bin" -DflashOut="$O/stock/flash_out.bin" \
   -Dscenario="$T/stock_nav.scn"
at() { grep -h "line [0-9]*: log $1" "$O/ui/run.log" | sed 's/.*step=\([0-9]*\).*/\1/'; }
OKS=$(at OK-PRESS); MS=$(at MENU-PRESS); PS=$(at POWER-OFF)
python3 -I "$T/a6check.py" "$O/ui/cpucom.txt" 0-$OKS:0,0 $OKS-$((OKS+30000000)):40 $((OKS+30000000))-$MS: $MS-2000M: > "$O/ui/a6.txt"; r1=$?
python3 -I "$T/a6check.py" "$O/boot/cpucom.txt" 0-420M:40,40 > "$O/boot/a6.txt"; r2=$?
sed 's/^/  ui   /' "$O/ui/a6.txt"; sed 's/^/  boot /' "$O/boot/a6.txt"
python3 -I "$T/mkflash.py" dump "$O/ui/flash_out.bin" | sed 's/^/  saved flash: /'
python3 - "$O/flash_in.bin" "$O/ui/flash_out.bin" "$O/stock/flash_out.bin" > "$O/flashdiff.txt" <<'PY'
import sys
a, m, s = (open(p, 'rb').read() for p in sys.argv[1:4])
dm = {i: (a[i], m[i]) for i in range(len(a)) if a[i] != m[i]}
ds = {i: (a[i], s[i]) for i in range(len(a)) if a[i] != s[i]}
print('mod   changed bytes: ' + ' '.join('0x%04X:%02X->%02X' % (i, x, y) for i, (x, y) in sorted(dm.items())))
print('stock changed bytes: ' + ' '.join('0x%04X:%02X->%02X' % (i, x, y) for i, (x, y) in sorted(ds.items())))
extra = {i: v for i, v in dm.items() if ds.get(i) != v}
missing = {i: v for i, v in ds.items() if dm.get(i) != v}
print('mod-only: ' + ' '.join('0x%04X' % i for i in sorted(extra)))
ok = all(0x2054 <= i < 0x205C for i in extra) and not missing
print('FLASHDIFF %s' % ('OK' if ok else 'BAD'))
PY
cat "$O/flashdiff.txt" | sed 's/^/  /'
chk "grep -q 'SCENARIO RESULT.*: PASS' $O/ui/run.log" "ui scenario: all LCD CRC expects pass"
chk "[ $r1 = 0 ]" "ui: A6 0 at boot (empty table); +40 right after OK; nothing after the MENU cancel"
chk "grep -q 'FLASH saved' $O/ui/run.log" "ui: power-off wrote the flash"
chk "python3 -I $T/mkflash.py dump $O/ui/flash_out.bin | grep -q 'slot 0: lens 7/222  +40 um'" "saved table: 7/222 = +40 um, header valid"
chk "[ $r2 = 0 ]" "cold boot from the saved flash: A6 = +40 at boot"
chk "grep -q 'FLASHDIFF OK' $O/flashdiff.txt" "flash: only camera-log words 20-21 differ from the stock run's changes"
exit $ok
