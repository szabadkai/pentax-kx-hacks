# Shared by the app tests (sourced).  SIMULATION ONLY.
# Simulator: ~/pentax-kx-hacks/sim/src (r19) plus test/sim-palette.diff (until it is merged), copied and compiled into
# decomp/build/app/simsrc-hw / simclasses-hw so the simulator's own src/ and build/ are never touched.  Every run uses
# the camera's palette behaviour (-DlcdPalLock=true -DlcdBlink=true; HW=0 turns it off): palette writes while the OSD
# layer is on are not shown, bit-27 entries blink.  video.sh adds -DlcdVideoMute=true (video layer +0x28 bit 31 = no
# frame; off elsewhere because it changes the stock menu CRC: the menu's transparent top shows the muted layer).
# BUILD=app (default), filmsim-app, filmsim2-app, or app-proto /
# filmsim-app-proto (the hand-assembled prototype from agents/applaunch/mkproto.sh).
XP=$HOME/pentax-kx-hacks; T=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd); MODD=$(cd "$T/.." && pwd)
J=/opt/homebrew/opt/openjdk@17/bin; NH=$XP/ext/nikon-firmware-tools/Java/Emulator
SIMSRC=${SIMSRC:-$XP/decomp/build/app/simsrc-hw}
SC=$XP/decomp/build/app/simclasses-hw
HWOPTS="-DlcdPalLock=true -DlcdBlink=true"; [ "${HW:-1}" = 0 ] && HWOPTS=
STOCK=$XP/fw/kx103_main.bin
CFG=$XP/sim/state/eeprom_configured.bin
SNAP=$XP/sim/state/idle420_configured_card.kxs
BUILD=${BUILD:-app}
MOD=$XP/decomp/build/$BUILD/kx_main.bin
O=$XP/decomp/build/$BUILD/test
IMG="python3 -I $T/img.py"
sim_compile() {
  mkdir -p "$SC"
  if [ "$SIMSRC" = "$XP/decomp/build/app/simsrc-hw" ] && { [ ! -f "$SIMSRC/KxDisplay.java" ] || [ -n "$(find "$XP/sim/src" "$T/sim-palette.diff" -newer "$SIMSRC/KxDisplay.java" 2>/dev/null | head -1)" ]; }; then
    mkdir -p "$SIMSRC"; cp "$XP/sim/src"/*.java "$SIMSRC/"
    grep -q lcdPalLock "$SIMSRC/KxDisplay.java" || (cd "$SIMSRC" && patch -s -p1 < "$T/sim-palette.diff") || { echo "sim-palette.diff does not apply"; return 1; }
  fi
  if [ ! -f "$SC/KxBoot.class" ] || [ -n "$(find "$SIMSRC" -newer "$SC/KxBoot.class" 2>/dev/null | head -1)" ]; then
    $J/javac -nowarn -cp "$XP/sim/build/nhemu:$NH/lib/*" -d "$SC" "$SIMSRC"/Kx*.java 2>&1 | grep -e error || true
  fi
}
# card with C:\APP\HELLO.TXT (the hello app's file-I/O proof)
mkcard() { cp "$XP/sim/sd/card.img" "$1"; printf 'HELLO FROM THE SD CARD\r\nsecond line\r\n' > "$1.txt"
           python3 -I "$XP/tools/fat32.py" "$1" put "$1.txt" /APP/HELLO.TXT; rm -f "$1.txt"; }
# simrun OUTDIR MSTEPS [java -D options]: fresh card/flash copies in OUTDIR unless already there; prints SCENARIO RESULT.
# -DstopIdle=300: the Mac is shared, the stall detector must not fire during a long job.
simrun() {
  local o=$1 m=$2; shift 2; mkdir -p "$o"; rm -f "$o/run.log" "$o"/*.png
  [ -f "$o/card.img" ] || cp "$XP/sim/sd/card.img" "$o/card.img"; [ -f "$o/flash.bin" ] || cp "$CFG" "$o/flash.bin"
  (cd "$o" && $J/java -Xmx2500m -Djava.awt.headless=true -DrtcTime=2026-11-05T12:00:00 -DcpuMsgs="$XP/sim/cpu-msgs.txt" \
     -DipDump=false -DgfxLog=false -DrzLog=false -DjpegDump=false -DstopIdle=300 -DoutDir="$o" \
     -DsdImage="$o/card.img" -Dflash="$o/flash.bin" -DflashOut="$o/flash_out.bin" $HWOPTS "$@" \
     -cp "$SC:$XP/sim/build/nhemu:$NH/lib/*" KxBoot "$STOCK" "$m" "$XP/sim/kx-stubs.txt" > "$o/run.log" 2>&1)
  grep -h "^SCENARIO RESULT" "$o/run.log" | sed "s#^#  $(basename "$o"): #"
}
snaprun() { local o=$1 m=$2; shift 2; simrun "$o" "$m" -DloadState="$SNAP" "$@"; }
modsnap() { local o=$1 m=$2; shift 2; snaprun "$o" "$m" -DloadStateKeepRom=true -Dfw="$MOD" "$@"; }
pass() { grep -q "SCENARIO RESULT.*: PASS" "$1/run.log"; }
crc() { grep -h "shot $2 ->" "$1/run.log" | sed 's/.*crc lcd //'; }
uart() { grep -h "^SIO0" "$1/run.log" | sed 's/^SIO0 pc=[0-9A-F]*: //; s/\\x0D$//'; }
ok=0; chk() { if eval "$1"; then echo "ok   $2"; else echo "FAIL $2"; ok=1; fi; }
