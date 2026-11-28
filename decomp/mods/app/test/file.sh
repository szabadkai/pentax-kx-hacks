#!/bin/bash
# File I/O from the SD card (simulator, cold boots, ~1 min).  SIMULATION ONLY.
# A cold boot is needed: the card's directory is cached in the snapshot, so a file added to the card image after the
# snapshot is not seen there.  1: card with APP\HELLO.TXT -> its first line is logged; 2: card without it -> "not
# found" is logged and the app still runs and exits normally.
source "$(dirname "$0")/lib.sh"; sim_compile; mkdir -p "$O/file" "$O/nofile"
mkcard "$O/file/card.img"; cp "$XP/sim/sd/card.img" "$O/nofile/card.img"
simrun "$O/file" 700 -Dfw="$MOD" -Dscenario="$T/file.scn" &
simrun "$O/nofile" 700 -Dfw="$MOD" -Dscenario="$T/file.scn"; wait
for d in file nofile; do uart "$O/$d" | grep -v Scheduler > "$O/$d/uart.txt"; sed "s/^/  $d uart: /" "$O/$d/uart.txt" | head -8; done
chk "pass $O/file && pass $O/nofile" "cold boot, app started and exited, status screen identical before / after (2 x 2 expects)"
chk "grep -q 'HELLO FROM THE SD CARD' $O/file/uart.txt" "C:\\APP\\HELLO.TXT read through FileSys (first line logged)"
chk "grep -q 'read 37 bytes\|is 37 bytes' $O/file/uart.txt" "file size 37 bytes / read reported"
chk "grep -qi 'no C:.APP.HELLO.TXT\|not found' $O/nofile/uart.txt && grep -q 'exit' $O/nofile/uart.txt" "missing file: reported, app runs and exits normally"
exit $ok
