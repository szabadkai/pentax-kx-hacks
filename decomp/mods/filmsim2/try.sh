#!/bin/bash
# Try the film-sim firmware on the Mac, in the K-x simulator (~/pentax-kx-hacks/sim).
#
#   ./try.sh                      camera window: a set-up K-x running the mod firmware.
#                                 Keys: arrows = 4-way, Enter = OK, M = MENU, I = INFO, P = playback,
#                                 1-0 = mode dial, F2 = screenshot. Cross Processing: M, Right (tab 2),
#                                 Down, Right, pick 1/2/3 (= Slide/Chrome/Negative), Enter, M to close.
#                                 Take a picture: Shift+space. "./try.sh card pull"
#                                 (window closed) copies the shots to build/filmsim-v2/sim/card/.
#                                 Settings are kept between runs (build/filmsim-v2/sim/gui_flash.bin);
#                                 ./try.sh reset starts from a fresh set-up camera.
#                                 An SD card is inserted (build/filmsim-v2/sim/card.img, 128 MB FAT32, kept
#                                 between runs); NOCARD=1 ./try.sh runs without one.
#   ./try.sh card ls [DIR]        list the virtual card (camera closed first)
#   ./try.sh card put FILE [/PATH] copy a Mac file onto it (default: card root, same name; 8.3 names)
#   ./try.sh card get /PATH [OUT] copy a file off it
#   ./try.sh card pull            copy everything under /DCIM off it, into build/filmsim-v2/sim/card/
#   ./try.sh card new             replace it with a fresh empty card
#   ./try.sh photo N [RAW.PEF]    develop a raw through Cross Processing N (0 = Off, 1 Slide, 2 Chrome,
#                                 3 Negative) with the mod firmware, and open the JPEG. Default raw: the
#                                 reference PEF in ~/pentax-kx-hacks/ref/raw. Any K-x PEF of your own should work
#                                 or DNG.
#   ./try.sh photo N RAW stock    the same with stock firmware (stock's own Preset N), for comparison.
#
# Cross Processing resets to Off when the simulated camera powers off (K-x Memory default).
set -e
XP=$HOME/pentax-kx-hacks; B=$XP/decomp/build/filmsim-v2; S=$B/sim; mkdir -p "$S"
J=/opt/homebrew/opt/openjdk@17/bin/java; NH=$XP/ext/nikon-firmware-tools/Java/Emulator
CP="$XP/sim/build/kx:$XP/sim/build/nhemu:$NH/lib/*"
[ -f "$B/kx_dec.bin" ] || { echo "build the mod first: $(dirname "$0")/build.sh"; exit 1; }
FILM=$S/film_main.bin; head -c $((0xA00000)) "$B/kx_dec.bin" > "$FILM"

case "${1:-gui}" in
  reset) rm -f "$S/gui_flash.bin"; echo "settings reset" ;;
  card)
    C=$S/card.img; F32="python3 -I $XP/tools/fat32.py"
    [ "${2:-}" = new ] && { cp "$XP/sim/sd/card.img" "$C"; echo "fresh card: $C"; exit 0; }
    [ -f "$C" ] || cp "$XP/sim/sd/card.img" "$C"
    case "${2:-ls}" in
      ls)   $F32 "$C" ls "${3:-/}" ;;
      put)  [ -f "${3:-}" ] || { echo "usage: try.sh card put FILE [/PATH]"; exit 1; }
            D=${4:-/$(basename "$3" | tr a-z A-Z)}
            $F32 "$C" ls "$(dirname "$D")" 2>/dev/null | grep -q "^$(basename "$D") " && { echo "$D already on the card"; exit 1; }
            $F32 "$C" put "$3" "$D"; echo "put $3 -> $D" ;;
      get)  $F32 "$C" get "$3" "${4:-$S/$(basename "$3")}"; echo "${4:-$S/$(basename "$3")}" ;;
      pull) mkdir -p "$S/card"
            $F32 "$C" ls /DCIM | python3 -c "
import sys
path=['/DCIM']
for l in sys.stdin:
    d=(len(l)-len(l.lstrip()))//2; name,size=l.strip().rsplit(' ',1)
    path=path[:d+1]
    if name.endswith('/'): path.append(name[:-1])
    else: print('/'.join(path+[name]))" | while read f; do $F32 "$C" get "$f" "$S/card/$(basename "$f")"; echo "$S/card/$(basename "$f")"; done ;;
      *) sed -n 2,26p "$0" ;;
    esac ;;
  gui)
    [ -f "$S/gui_flash.bin" ] || cp "$XP/sim/state/eeprom_configured.bin" "$S/gui_flash.bin"
    mkdir -p "$S/gui"
    CARD=""; if [ -z "${NOCARD:-}" ]; then [ -f "$S/card.img" ] || cp "$XP/sim/sd/card.img" "$S/card.img"; CARD="-DsdImage=$S/card.img"; fi
    mkdir -p "$S/gui"; LOG=$S/gui/run.log
    echo "K-x simulator (film-sim mod). Arrows = 4-way, Enter = OK, M = MENU, Shift+space = take a picture, F2 = screenshot."
    echo "Cross Processing: M, Right, Down, Right, pick 1/2/3 (Slide/Chrome/Negative), Enter, M. Close the window to finish."
    echo "(simulator log: $LOG)"
    (cd "$XP/sim" && JOPTS="-Dgui=true -DguiScale=${SCALE:-1} -Dflash=$S/gui_flash.bin $CARD -DoutDir=$S/gui ${JOPTS:-}" ./run.sh "$FILM" 0 > "$LOG" 2>&1) || true
    grep -h "^SCENARIO RESULT\|^STOP" "$LOG" | sed 's/^/  /'
    shots=$(grep -c "^RELEASE.*file written" "$LOG" || true)
    echo "pictures taken: $shots"; grep -h "^RELEASE.*file written" "$LOG" | sed 's/.*file written: /  /'
    grep -h "^RELEASE.*\(timeout\|gave up\|not ready\|abort\)" "$LOG" | sed 's/^/  /' | head -3
    [ "$shots" -gt 0 ] 2>/dev/null && echo "copy them to the Mac: $0 card pull" ;;
  photo)
    N=${2:-1}; RAW=${3:-$XP/ref/raw/RAW_PENTAX_KX.PEF}; FW=$FILM; TAG=film
    [ -f "$RAW" ] || { echo "no such raw file: $RAW"; echo "raw files on this Mac:"; mdfind -name .PEF 2>/dev/null | grep -i '\.pef$' | head -10; mdfind -name .DNG 2>/dev/null | grep -i '\.dng$' | grep -v -i '/Library/' | head -10; exit 1; }
    [ "${4:-}" = stock ] && { FW=$XP/fw/kx103_main.bin; TAG=stock; }
    O=$S/photo_${TAG}_$N; rm -rf "$O"; mkdir -p "$O"
    (cd "$O" && $J -Xmx3g -DloadState=$XP/sim/state/boot200_stock.kxs -DloadStateKeepRom=true -Dfw="$FW" \
      -DdevTest=1 -DdevRaw="$RAW" -DdevXp="$N" -DoutDir=out \
      -cp "$CP" KxBoot $XP/fw/kx103_main.bin 60 $XP/sim/kx-stubs.txt > run.log 2>&1) || true
    OUTJ=$S/$(basename "${RAW%.*}")_${TAG}_cp$N.jpg
    if [ -f "$O/out/dev_IMGP0001.JPG" ]; then cp "$O/out/dev_IMGP0001.JPG" "$OUTJ"; echo "$OUTJ"; [ -n "${NOOPEN:-}" ] || open "$OUTJ"
    else echo "no JPEG; see $O/run.log"; exit 1; fi ;;
  *) sed -n 2,26p "$0" ;;
esac
