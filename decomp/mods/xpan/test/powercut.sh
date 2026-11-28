#!/bin/bash
# Power-cut rehearsal for every sector the xpan update rewrites (simulator, ~25 min on the Mac).  SIMULATION ONLY.
# Needs test/fwupdate.sh to have run (its flash log gives the erase step of each sector).  For each sector:
#   cut:  the xpan update (stock flash -> mod), power cut 0.2M steps after that sector's erase (sector erased,
#         programming under way); the 10 MB DSP flash is dumped at the cut.
#   boot: normal power-on from the cut flash: LCD at 450M vs a healthy stock boot.
#   upd:  MENU held at power-on with a card holding stock 1.03 FWDC206B.BIN: the PROGRAM UPDATE prompt must come
#         up; then the whole update runs, and the flash must equal stock outside the parameter sectors.
source "$(dirname "$0")/lib.sh"; sim_compile
F=$XP/decomp/build/$BUILD/test/fwupdate; O=$XP/decomp/build/$BUILD/test/powercut; mkdir -p "$O"
run() {  # DIR MSTEPS opts...
  local d=$1 m=$2; shift 2; rm -rf "$d"; mkdir -p "$d"
  (cd "$d" && $J/java -Xmx2500m -Djava.awt.headless=true -DrtcTime=2026-11-05T12:00:00 -DcpuMsgs="$XP/sim/cpu-msgs.txt" -DoutDir="$d" \
     -DrzLog=false -DgfxLog=false -DipDump=false -DstopIdle=300 "$@" -cp "$SC:$XP/sim/build/nhemu:$NH/lib/*" \
     KxBoot "$STOCK" "$m" "$XP/sim/kx-stubs.txt" > "$d/run.log" 2>&1)
}
[ -f "$O/healthy/run.log" ] || run "$O/healthy" 460 -Dscenario="$T/boot450.scn"
HC=$(grep -h "shot boot450 ->" "$O/healthy/run.log" | sed 's/.*crc lcd //')
cp "$XP/sim/sd/card.img" "$O/stockcard.img"; python3 -I "$XP/tools/fat32.py" "$O/stockcard.img" put "$XP/decomp/build/FWDC206B.BIN" /FWDC206B.BIN
grep -h "FLASH erase sector" "$F/run.log" | sed 's/.*(\(10[0-9A-F]*\),.* at step \([0-9]*\).*/\1 \2/' | while read SEC STEP; do
  D=$O/$SEC; mkdir -p "$D"; cp "$F/card.img" "$D/card_mod.img" 2>/dev/null || { cp "$XP/sim/sd/card.img" "$D/card_mod.img"; python3 -I "$XP/tools/fat32.py" "$D/card_mod.img" put "$XP/decomp/build/$BUILD/FWDC206B.BIN" /FWDC206B.BIN; }
  CUT=$((STEP + 200000))
  run "$D/cut" 1950 -Dfwu=true -DsdImage="$D/card_mod.img" -DflashImage="$D/cut.bin" -DfwuPowerCut=$CUT -Dscenario="$T/fw_update_xpan.scn" -Dstubs="$XP/sim/scenarios/fwupdate/kx-stubs-fwu.txt"
  run "$D/boot" 460 -Dfw="$D/cut.bin" -Dscenario="$T/boot450.scn"
  cp "$O/stockcard.img" "$D/card_stock.img"
  run "$D/upd" 1950 -Dfw="$D/cut.bin" -Dfwu=true -DsdImage="$D/card_stock.img" -DflashImage="$D/restored.bin" -Dscenario="$T/upd_prompt.scn" -Dstubs="$XP/sim/scenarios/fwupdate/kx-stubs-fwu.txt"
  BC=$(grep -h "shot boot450 ->" "$D/boot/run.log" | sed 's/.*crc lcd //')
  PR=$(grep -h "SCENARIO PASS line.*expect-crc\|SCENARIO FAIL" "$D/upd/run.log" | head -1)
  RS=$(python3 -I - "$D/restored.bin" "$STOCK" <<'PY'
import sys, os
if not os.path.exists(sys.argv[1]): print('no flash image'); sys.exit()
a, s = (open(p, 'rb').read() for p in sys.argv[1:3])
d = [i for i in range(len(s)) if a[i] != s[i] and not 0x2000 <= i < 0x8000]
print('restored = stock' if not d else '%d bytes differ from stock' % len(d))
PY
)
  echo "PC $SEC cut@$CUT: normal boot $([ "$BC" = "$HC" ] && echo 'OK (status screen)' || echo "NOT OK (lcd $BC)"); MENU+card: $( echo "$PR" | grep -q PASS && echo 'prompt OK' || echo 'NO PROMPT'), $RS"
done | tee "$O/summary.txt"
