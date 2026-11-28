#!/bin/bash
# Full regression: unconfigured-camera suite plus the configured-camera suites, all on the Linux box.
# Exit 0 only if everything passes.  Usage: scenarios/run-all.sh [extra java opts, e.g. "-Dfw=..."]
D=$(cd "$(dirname "$0")" && pwd); S=$D/..; X="$1"; rc=0; N=${AGENT:-regress}   # AGENT=name: private box folder
RB=run-box.sh; [ -n "$MAC" ] && RB=run-mac.sh   # MAC=1: run the box suites on this Mac
"$D/$RB" -n "$N" -x "$X" || rc=1
"$D/$RB" -n "$N" -m 1000 -o "$S/out/scen_cfg" -x "-Dflash=eeprom_configured.bin -DflashOut=flash_out.bin -DflashLog=false $X" -f "$S/state/eeprom_configured.bin" "$D/configured/configured_tour.scn" || rc=1
"$D/$RB" -n "$N" -m 600 -o "$S/out/scen_nat" -x "-Dflash=eeprom_configured_natural.bin -DflashOut=flash_out.bin -DflashLog=false $X" -f "$S/state/eeprom_configured_natural.bin" "$D/configured/tonecheck.scn" || rc=1
"$D/$RB" -n "$N" -o "$S/out/scen_emu" -x "-DbodyCpu=emulated -DbodyFw=kx103_bodycpu.bin -DbodyLog=false $X" -f "$HOME/pentax-kx-hacks/fw/kx103_bodycpu.bin" "$D/boot_initial_setting.scn" || rc=1
"$D/capture-test.sh" || rc=1
"$D/capture-suite.sh" > "$S/out/capture-suite.log" 2>&1; tail -4 "$S/out/capture-suite.log"; grep -q "CAPTURE SUITE PASS" "$S/out/capture-suite.log" || rc=1
[ -x "$D/emu-suite.sh" ] && { "$D/emu-suite.sh" > "$S/out/emu-suite.log" 2>&1; tail -3 "$S/out/emu-suite.log"; grep -q "EMU SUITE PASS" "$S/out/emu-suite.log" || rc=1; }
"$D/xpan-suite.sh" > "$S/out/xpan-suite.log" 2>&1; tail -4 "$S/out/xpan-suite.log"; grep -q "XPAN SUITE PASS" "$S/out/xpan-suite.log" || rc=1
"$D/fwupdate-suite.sh" > "$S/out/fwupdate-suite.log" 2>&1; tail -2 "$S/out/fwupdate-suite.log"; grep -q "FWUPDATE SUITE PASS" "$S/out/fwupdate-suite.log" || rc=1
"$D/debugmode-suite.sh" > "$S/out/debugmode-suite.log" 2>&1; tail -1 "$S/out/debugmode-suite.log"; grep -q "DEBUGMODE SUITE PASS" "$S/out/debugmode-suite.log" || rc=1
echo; [ $rc = 0 ] && echo "ALL SUITES PASS" || echo "REGRESSION FAILURE"; exit $rc
