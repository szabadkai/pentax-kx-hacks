# Shared by the xpan tests (sourced).  SIMULATION ONLY.
# Simulator: ~/pentax-kx-hacks/sim/src (baseline r18) + test/sim-r18.diff (two opt-in options: -DprobeMem, -DshootReadyLevel),
# compiled into decomp/build/xpan/simclasses, so the simulator's own build/ is never touched.
XP=$HOME/pentax-kx-hacks; T=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd); MODD=$(cd "$T/.." && pwd)
J=/opt/homebrew/opt/openjdk@17/bin; NH=$XP/ext/nikon-firmware-tools/Java/Emulator
SIMSRC=${SIMSRC:-$XP/sim/src}
SB=$XP/decomp/build/xpan/sim; SC=$SB/classes
STOCK=$XP/fw/kx103_main.bin
CFG=$XP/sim/state/eeprom_configured.bin
SNAP=$XP/sim/state/idle420_configured_card.kxs
BUILD=${BUILD:-xpan}                      # decomp/build/BUILD = the image under test (xpan, filmsim-xpan, ...)
MOD=$XP/decomp/build/$BUILD/kx_main.bin
IMG="python3 -I $T/img.py"
sim_compile() {
  if [ ! -f "$SC/KxBoot.class" ] || [ -n "$(find "$SIMSRC" "$T/sim-r18.diff" -newer "$SC/KxBoot.class" 2>/dev/null | head -1)" ]; then
    rm -rf "$SB"; mkdir -p "$SB/src" "$SC"; cp "$SIMSRC"/Kx*.java "$SB/src/"
    if ! patch -s -f -R --dry-run -d "$SB/src" -p1 < "$T/sim-r18.diff" > /dev/null 2>&1; then   # r19+ already has it
      patch -s -f -d "$SB/src" -p1 < "$T/sim-r18.diff" || { echo "sim-r18.diff does not apply"; exit 1; }
    fi
    $J/javac -nowarn -cp "$XP/sim/build/nhemu:$NH/lib/*" -d "$SC" "$SB"/src/Kx*.java 2>&1 | grep -e error || true
  fi
}
# simrun OUTDIR MSTEPS [java -D options]: fresh card and configured flash copies in OUTDIR; prints SCENARIO RESULT.
# -DstopIdle=300: the Mac is shared, the stall detector must not fire during a long IPU job.
simrun() {
  local o=$1 m=$2; shift 2; rm -rf "$o"; mkdir -p "$o"
  cp "$XP/sim/sd/card.img" "$o/card.img"; [ -f "$o/flash.bin" ] || cp "$CFG" "$o/flash.bin"
  (cd "$o" && $J/java -Xmx2500m -Djava.awt.headless=true -DrtcTime=2026-11-05T12:00:00 -DcpuMsgs="$XP/sim/cpu-msgs.txt" \
     -DipDump=false -DgfxLog=false -DrzLog=false -DjpegDump=false -DflashLog=false -DstopIdle=300 -DoutDir="$o" \
     -DsdImage="$o/card.img" "$@" -cp "$SC:$XP/sim/build/nhemu:$NH/lib/*" KxBoot "$STOCK" "$m" "$XP/sim/kx-stubs.txt" > "$o/run.log" 2>&1)
  grep -h "^SCENARIO RESULT" "$o/run.log" | sed "s#^#  $(basename "$o"): #"
}
snaprun() { local o=$1 m=$2; shift 2; simrun "$o" "$m" -DloadState="$SNAP" -Dflash="$o/flash.bin" -DflashOut="$o/flash_out.bin" "$@"; }
pass() { grep -q "SCENARIO RESULT.*: PASS" "$1/run.log"; }
ok=0; chk() { if eval "$1"; then echo "ok   $2"; else echo "FAIL $2"; ok=1; fi; }
# EXIF A002/A003 and the two preview JPEGs of a camera JPEG (prints "W H"; writes sn.jpg / th.jpg next to it)
jpeg_dims() { python3 -I "$T/jpg.py" "$1"; }
