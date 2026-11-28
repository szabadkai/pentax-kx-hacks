#!/bin/bash
# Lens switching (simulator, ~25 s).  Flash: configured camera with param[2] = +15 um (stands for a service
# adjustment) and the table 7/222 = +40 um, 7/223 = -60 um.  Boot with lens A (7/222), then lens B, an unknown
# lens, no lens, lens A again, then a zoom (46) frame.  Checks every A6 in the CPUCOM trace:
#   boot: 15+40 = 55 twice (48 hook, then the boot send); B: 15-60 = -45; unknown: 15; no lens: 15; A: 55; zoom: none.
# Also: stock firmware with the same flash and script sends param[2] only (15) at boot and nothing on lens changes.
source "$(dirname "$0")/lib.sh"; sim_compile
O=$XP/decomp/build/aflens/test/lens_switch_${BUILD:-aflens}; rm -rf "$O"; mkdir -p "$O"
python3 -I "$T/mkflash.py" "$CFG" "$O/flash.bin" param2=15 7/222=40 7/223=-60 > "$O/flash.txt"
for v in mod stock; do
  FW=$(mod_main ${BUILD:-aflens}); [ $v = stock ] && FW=$STOCK
  simrun "$O/$v" 650 -Dfw="$FW" -DcpuMsgs="$T/msgs-lens.txt" -Dflash="$O/flash.bin" -DflashOut="$O/$v/flash_out.bin" \
     -Dscenario="$T/lens_switch.scn" -DcpucomTrace="$O/$v/cpucom.txt"
done
python3 -I "$T/a6check.py" "$O/mod/cpucom.txt" 0-300M:55,55 300M-350M:-45 350M-400M:15 400M-450M:15 450M-500M:55 500M-650M: > "$O/mod/a6.txt"; r1=$?
python3 -I "$T/a6check.py" "$O/stock/cpucom.txt" 0-300M:15 300M-650M: > "$O/stock/a6.txt"; r2=$?
cat "$O/mod/a6.txt" | sed 's/^/  mod   /'; cat "$O/stock/a6.txt" | sed 's/^/  stock /'
chk "[ $r1 = 0 ]" "mod: A6 = param[2] + shift at boot and on every 48; unknown/no lens = param[2]; no A6 on zoom"
chk "[ $r2 = 0 ]" "stock: A6 = param[2] at boot only"
chk "grep -q 'SCENARIO RESULT.*PASS' $O/mod/run.log" "mod scenario ran to the end"
exit $ok
