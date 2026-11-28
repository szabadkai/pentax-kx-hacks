# Shared by the aflens tests (sourced).  Simulator: ~/pentax-kx-hacks/sim sources (baseline base/r17), compiled into a
# private class folder so the sim's own build/ is never touched.  SIMULATION ONLY.
XP=$HOME/pentax-kx-hacks; T=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd); MODD=$(cd "$T/.." && pwd)
J=/opt/homebrew/opt/openjdk@17/bin; NH=$XP/ext/nikon-firmware-tools/Java/Emulator
SC=$XP/decomp/build/aflens/simclasses
STOCK=$XP/fw/kx103_main.bin
CFG=$XP/sim/state/eeprom_configured.bin
sim_compile() {
  mkdir -p "$SC"
  if [ -z "$(ls "$SC"/KxBoot.class 2>/dev/null)" ] || [ -n "$(find "$XP/sim/src" -name 'Kx*.java' -newer "$SC/KxBoot.class")" ]; then
    $J/javac -nowarn -cp "$XP/sim/build/nhemu:$NH/lib/*" -d "$SC" "$XP"/sim/src/Kx*.java 2>&1 | grep -v -e '^Note' -e 'warning' -e 'Unsafe' -e '^ *^' -e '^[0-9] warnings' || true
  fi
}
# mod_main BUILD -> path of the 10 MB main image of decomp/build/BUILD/kx_dec.bin
mod_main() { local o=$XP/decomp/build/$1/kx_main.bin; [ -s "$o" ] || head -c $((0xA00000)) "$XP/decomp/build/$1/kx_dec.bin" > "$o"; echo "$o"; }
# simrun OUTDIR MSTEPS [java -D options]   (cpu-msgs and stubs default to the simulator's; -DcpuMsgs= overrides)
simrun() {
  local o=$1 m=$2; shift 2; mkdir -p "$o"
  (cd "$o" && $J/java -Xmx2000m -Djava.awt.headless=true -DrtcTime=2026-11-05T12:00:00 -DcpuMsgs="$XP/sim/cpu-msgs.txt" \
     -DipDump=false -DgfxLog=false -DrzLog=false -DoutDir="$o" "$@" \
     -cp "$SC:$XP/sim/build/nhemu:$NH/lib/*" KxBoot "$STOCK" "$m" "$XP/sim/kx-stubs.txt" > "$o/run.log" 2>&1)
  grep -h "^SCENARIO RESULT" "$o/run.log" | sed 's/^/  /'
}
ok=0; chk() { if eval "$1"; then echo "ok   $2"; else echo "FAIL $2"; ok=1; fi; }
