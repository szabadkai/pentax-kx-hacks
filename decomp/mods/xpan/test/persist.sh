#!/bin/bash
# Persistence across power-off (simulator on the Mac, ~3 min).  SIMULATION ONLY.
#  1. persist: cold boot from the configured flash, select XPan, power-off (body 70 00): the flash is saved and
#     setting 0x4F (settings image byte 0x428 + 0x4F in sector 2 = flash 0x10004477) holds 41 (0x29).
#  2. boot: cold boot from that flash: the Rec 1 row shows XPan (same LCD CRC as right after choosing it), and a
#     shot is a 4288x1584 JPEG.
#  3. info only: stock firmware on that flash (what a reflash to stock with XPan still selected gives).
source "$(dirname "$0")/lib.sh"; sim_compile
O=$XP/decomp/build/$BUILD/test; mkdir -p "$O"
simrun "$O/persist" 950 -Dfw="$MOD" -Dflash="$CFG" -DflashOut="$O/persist_flash.bin" -Dscenario="$T/persist.scn"
cp "$O/persist_flash.bin" "$O/persist_flash_in.bin"
simrun "$O/boot" 1000 -Dfw="$MOD" -Dflash="$O/persist_flash_in.bin" -DflashOut="$O/boot_flash_out.bin" -DshootReadyLevel=true -Dscenario="$T/boot_shoot.scn"
python3 -I - "$CFG" "$O/persist_flash.bin" > "$O/persist/flashdiff.txt" <<'PY'
import sys
a, b = (open(p, 'rb').read() for p in sys.argv[1:3])
d = [i for i in range(min(len(a), len(b))) if a[i] != b[i]]
print('flash bytes changed by the session: ' + ' '.join('0x%04X:%02X->%02X' % (i, a[i], b[i]) for i in d[:40]))
print('SETTING4F %02X' % b[0x4477])
PY
sed 's/^/  /' "$O/persist/flashdiff.txt"
python3 -I "$T/jpg.py" "$O/boot/boot.jpg" 2>/dev/null | head -1 | sed 's/^/  boot shot: /'
C1=$(grep -h "shot row_xpan ->" "$O/persist/run.log" | sed 's/.*crc lcd //'); C2=$(grep -h "shot row_boot ->" "$O/boot/run.log" | sed 's/.*crc lcd //')
chk "grep -q 'FLASH saved' $O/persist/run.log" "power-off wrote the flash"
chk "grep -q 'SETTING4F 29' $O/persist/flashdiff.txt" "saved setting 0x4F = 41 (XPan)"
chk "[ -n '$C1' ] && [ '$C1' = '$C2' ]" "after the cold boot the Rec 1 row shows XPan (LCD CRC $C2 = $C1)"
chk "pass $O/boot && python3 -I $T/jpg.py $O/boot/boot.jpg | grep -q 'main 4288x1584 exif 4288x1584'" "first shot after the cold boot: 4288x1584"
# For the record (README "Going back to stock"): stock 1.03 booted on the flash with XPan saved shoots 640x480,
# because stock GetImageSize maps unknown ids to 640x480.  Choose another size before reflashing stock.
cp "$O/persist_flash.bin" "$O/stockboot_in.bin"
simrun "$O/stockboot" 1000 -Dflash="$O/stockboot_in.bin" -DflashOut="$O/stockboot_out.bin" -DshootReadyLevel=true -Dscenario="$T/boot_shoot.scn"
echo "  info: stock firmware on that flash: $(python3 -I $T/jpg.py $O/stockboot/boot.jpg 2>/dev/null | head -1)"
exit $ok
