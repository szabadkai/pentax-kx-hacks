#!/bin/bash
# Simulator check of the autoiso DSP mod (scripted body, Mac, ~3 min). Usage: test/sim_test.sh [SIM_CLASSES]
# From state/idle420_configured_card.kxs with -DloadStateKeepRom=true (the mod's ROM over a stock-booted snapshot),
# plus a cold boot with 0x45 = FF in the settings sector. Checks the 1F 21 / 05 bytes in the decoded CPUCOM trace
# and that P/Av and fixed-ISO M are byte-identical to stock (trace 1F lines + LCD CRCs).
T=$(cd "$(dirname "$0")" && pwd); MOD=$(cd "$T/.." && pwd); S=$HOME/pentax-kx-hacks/sim
B=${1:-$HOME/pentax-kx-hacks/agents/autoiso/dspwork/build/kx}; FW=$MOD/../../build/autoiso/kx_main.bin; ST=$HOME/pentax-kx-hacks/fw/kx103_main.bin
J=/opt/homebrew/opt/openjdk@17/bin/java; NH=$HOME/pentax-kx-hacks/ext/nikon-firmware-tools/Java/Emulator
O=$MOD/../../build/autoiso/sim; mkdir -p "$O"
python3 -c "import sys;d=bytearray(open(sys.argv[1],'rb').read());d[0x4000+0x428+0x45]=0xFF;open(sys.argv[2],'wb').write(d)" \
  $S/state/eeprom_configured.bin "$O/flash_m_auto.bin"
run() {  # TAG SCN FW MSTEPS FLASH snapshot(1/0)
  local o=$O/$1; rm -rf "$o"; mkdir -p "$o"; cp "$S/sd/card.img" "$o/card.img"; cp "$5" "$o/flash.bin"
  local st=""; [ "$6" = 1 ] && st="-DloadState=$S/state/idle420_configured_card.kxs -DloadStateKeepRom=true"
  $J -Xmx2000m -DrtcTime=2026-11-05T12:00:00 -DsdImage="$o/card.img" -DcpuMsgs=$S/cpu-msgs.txt -DipDump=false -DgfxLog=false \
     -DrzLog=false -DjpegDump=false -DoutDir="$o" -Dflash="$o/flash.bin" -DflashOut="$o/flash_out.bin" -DflashLog=false \
     $st -DcpucomTrace="$o/trace.txt" -Dscenario=$T/$2.scn -cp "$B:$S/build/nhemu:$NH/lib/*" KxBoot "$3" $4 $S/kx-stubs.txt > "$o.log" 2>&1
}
F=$S/state/eeprom_configured.bin
run m_auto m_auto $FW 1300 $F 1 & run m_cancel m_cancel $FW 900 $F 1 &
wait
run cold cold_m $FW 800 "$O/flash_m_auto.bin" 0 &
for s in m_400 p_walk w_AV; do run ${s}_mod $s $FW 900 $F 1 & run ${s}_stock $s $ST 900 $F 1 & done; wait
rc=0; chk() { if eval "$2"; then echo "PASS $1"; else echo "FAIL $1"; rc=1; fi; }
f1f() { grep "DSP>CPU 1F" "$O/$1/trace.txt" | sed 's/^ *DSP>CPU 1F sub-command\[2\]: //' | tr '\n' ' '; }
chk "M: UP to AUTO + OK sends 1F 04 FF ... 1F 21 FF ($(f1f m_auto))" '[[ "$(f1f m_auto)" == "04 FF 16 01 21 FF "* ]]'
chk "M: back to fixed 400 + OK sends 1F 21 30" '[[ "$(f1f m_auto)" == *"04 30 21 30 " ]]'
chk "M: AUTO then MENU restores 0x45 (1F 21 28) ($(f1f m_cancel))" '[[ "$(f1f m_cancel)" == *"21 28 21 28 " && "$(f1f m_cancel)" != *"21 FF"* ]]'
chk "cold boot with 0x45=FF: 05 byte 0x18 = FF, ISO screen opens on AUTO, OK sends 21 FF" \
    'grep -q "05 settings\[39\]: \([0-9A-F][0-9A-F] \)\{24\}FF" $O/cold/trace.txt && [[ "$(f1f cold)" == *"21 FF"* ]] && grep -q "c_open.*crc lcd 506D3AFE" $O/cold.log'
for s in m_400 p_walk w_AV; do
  a=$(f1f ${s}_stock; grep -o "crc lcd [0-9A-F]*" $O/${s}_stock.log); b=$(f1f ${s}_mod; grep -o "crc lcd [0-9A-F]*" $O/${s}_mod.log)
  chk "$s identical to stock (1F lines + LCD CRCs)" '[ "$a" = "$b" ] && [ -n "$a" ]'
done
[ $rc = 0 ] && echo "AUTOISO SIM PASS" || echo "AUTOISO SIM FAIL"; exit $rc
