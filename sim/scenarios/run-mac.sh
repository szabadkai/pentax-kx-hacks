#!/bin/bash
# Mac stand-in for run-box.sh (same options; one job at a time): use when the Linux box is busy or unreachable.
#   scenarios/run-mac.sh [-n IGNORED] [-s IGNORED] [-m MSTEPS] [-o OUTDIR] [-x "java opts"] [-f FILE] [FILE.scn ...]
# Runs build/kx next to this folder in a scratch run folder holding cpu-msgs.txt, kx-stubs.txt, the .scn files and -f files,
# so options can name them by bare file name, as on the box.
D=$(cd "$(dirname "$0")" && pwd); A=$(cd "$D/.." && pwd); S=$HOME/pentax-kx-hacks/sim
MS=700; OUT=$D/../out/scenarios; X=""; EXTRA=()
while getopts n:s:m:o:x:f: o; do case $o in n|s) ;; m) MS=$OPTARG;; o) OUT=$OPTARG;; x) X=$OPTARG;; f) EXTRA+=("$OPTARG");; *) exit 2;; esac; done
shift $((OPTIND - 1)); [ $# -eq 0 ] && set -- "$D"/*.scn
J=/opt/homebrew/opt/openjdk@17/bin/java; NH=$HOME/pentax-kx-hacks/ext/nikon-firmware-tools/Java/Emulator
mkdir -p "$OUT"; R=$(mktemp -d); cp "$S/cpu-msgs.txt" "$S/kx-stubs.txt" "$@" "${EXTRA[@]}" "$R/"
rc=0
for f in "$@"; do
  b=$(basename "$f" .scn)
  (cd "$R" && $J -Xmx1500m -DoutDir="$OUT/$b" -Dscenario="$(basename "$f")" $X -cp "$A/build/kx:$S/build/nhemu:$NH/lib/*" \
     KxBoot "$HOME/pentax-kx-hacks/fw/kx103_main.bin" $MS kx-stubs.txt > "$OUT/$b.log" 2>&1)
  r=$(grep -h "^SCENARIO RESULT" "$OUT/$b.log" 2>/dev/null || echo "SCENARIO RESULT $b: NO RESULT (see $OUT/$b.log)")
  echo "$r"; grep -h "^SCENARIO   " "$OUT/$b.log" 2>/dev/null || true
  case "$r" in *": PASS"*) ;; *) rc=1;; esac
done
rm -rf "$R"; exit $rc
