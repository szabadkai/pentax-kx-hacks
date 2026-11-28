#!/bin/bash
# Pentax's own updater with decomp/build/$BUILD/FWDC206B.BIN (simulator -Dfwu=true, ~3 min).  SIMULATION ONLY.
#  Card = sim/sd/card.img + the file; MENU held at power-on -> prompt -> YES -> phase 1 (body) -> phase 2 (DSP).
#  Checks: scenario expects (prompt/phase screens, xpan code at 0x10680000 in DSP flash); DSP flash afterwards equals
#  the mod image outside the parameter sectors 1-3; the sectors the updater erased (flash log) are exactly the
#  sectors where the mod differs from stock.
source "$(dirname "$0")/lib.sh"; sim_compile
O=$XP/decomp/build/$BUILD/test/fwupdate; rm -rf "$O"; mkdir -p "$O"; cp "$XP/sim/sd/card.img" "$O/card.img"
python3 -I "$XP/tools/fat32.py" "$O/card.img" put "$XP/decomp/build/$BUILD/FWDC206B.BIN" /FWDC206B.BIN
(cd "$O" && $J/java -Xmx2500m -Djava.awt.headless=true -DrtcTime=2026-11-05T12:00:00 -DcpuMsgs="$XP/sim/cpu-msgs.txt" -DoutDir="$O" \
   -DrzLog=false -DgfxLog=false -DipDump=false -DstopIdle=300 -Dfwu=true -DsdImage="$O/card.img" -DflashImage="$O/flash_after.bin" \
   -Dscenario="$T/fw_update_xpan.scn" -cp "$SC:$XP/sim/build/nhemu:$NH/lib/*" \
   KxBoot "$STOCK" 1950 "$XP/sim/scenarios/fwupdate/kx-stubs-fwu.txt" > "$O/run.log" 2>&1)
grep -h "^SCENARIO RESULT" "$O/run.log" | sed 's/^/  /'
grep -ih "erase" "$O/run.log" | grep -v "^ *[0-9A-F]\{8\}  " | head -40 > "$O/erase.txt"
python3 -I - "$O/flash_after.bin" "$MOD" "$STOCK" "$O/erase.txt" > "$O/flashcmp.txt" <<'PY'
import re, sys
a, m, s = (open(p, 'rb').read() for p in sys.argv[1:4])
skip = lambda i: 0x2000 <= i < 0x8000
d = [i for i in range(len(m)) if a[i] != m[i] and not skip(i)]
print('flash after update vs mod image: %d differing bytes outside sectors 1-3' % len(d))
secs = sorted({(i & ~0xFFFF) + 0x10000000 for i in range(len(m)) if m[i] != s[i]})
print('sectors where the mod differs from stock: ' + ' '.join('0x%08X' % x for x in secs))
er = sorted({int(x, 16) for x in re.findall(r'erase sector \d+ \((10[0-9A-F]{6})', open(sys.argv[4]).read())})
print('sectors erased by the updater (flash log): ' + ' '.join('0x%08X' % x for x in er))
print('FLASHCMP %s' % ('OK' if not d else 'BAD'), 'ERASED %s' % ('MATCH' if er == secs else 'DIFFER'))
PY
sed 's/^/  /' "$O/flashcmp.txt"
chk "grep -q 'SCENARIO RESULT.*: PASS' $O/run.log" "updater: prompt, phase 1, phase 2, xpan code at 0x10680000 (5 expects)"
chk "grep -q 'FLASHCMP OK' $O/flashcmp.txt" "DSP flash after the update = mod image (outside parameter sectors 1-3)"
chk "grep -q 'ERASED MATCH' $O/flashcmp.txt" "the updater erased exactly the sectors that differ from stock"
exit $ok
