# Shared by the Doom tests (sourced).  SIMULATION ONLY.  Reuses the app tests' simulator set-up (mods/app/test/lib.sh:
# r19 + sim-palette.diff, camera palette model on) with the combined image (film-sim v2 + app + Doom loader).
BUILD=${BUILD:-filmsim2-app-doom}
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../app/test/lib.sh"
DT=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
DOOMBIN=${DOOMBIN:-$XP/decomp/build/doom/DOOM.BIN}
WAD=$XP/ext/doom/wad/DOOM1.WAD
O=$XP/decomp/build/doom/test
# doomcard CARD [ARGS]: the sim card with C:\APP\DOOM.BIN, C:\APP\DOOM1.WAD (NOWAD=1: without), C:\APP\DOOMARGS.TXT
doomcard() {
  cp "$XP/sim/sd/card.img" "$1"
  python3 -I "$XP/tools/fat32.py" "$1" put "$DOOMBIN" /APP/DOOM.BIN > /dev/null
  [ "${NOWAD:-0}" = 1 ] || python3 -I "$XP/tools/fat32.py" "$1" put "$WAD" /APP/DOOM1.WAD > /dev/null
  if [ -n "$2" ]; then printf '%s\r\n' "$2" > "$1.args"; python3 -I "$XP/tools/fat32.py" "$1" put "$1.args" /APP/DOOMARGS.TXT > /dev/null; rm -f "$1.args"; fi
}
# doomrun OUTDIR MSTEPS SCENARIO [ARGS] [java -D...]: cold boot with a Doom card
doomrun() { local o=$1 m=$2 s=$3 a=$4; shift 4; mkdir -p "$o"; doomcard "$o/card.img" "$a"; simrun "$o" "$m" -Dfw="$MOD" -Dscenario="$s" "$@"; }
