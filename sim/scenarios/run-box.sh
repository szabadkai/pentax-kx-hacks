#!/bin/bash
# Run scenario files on the Linux box (via ~/pentax-kx-hacks/sim/boxrun.sh) and report PASS/FAIL per scenario.
#   scenarios/run-box.sh [-n AGENT] [-s SRCDIR] [-m MSTEPS] [-o OUTDIR] [-x "java opts"] [FILE.scn ...]
# Defaults: AGENT=regress, SRCDIR=<this folder>/../src, MSTEPS=700, OUTDIR=<this folder>/../out/scenarios,
# all *.scn next to this script. Extra files a scenario needs (patch files, cpu-msgs) go in with -f FILE.
# Exit code: 0 if every scenario printed "SCENARIO RESULT ...: PASS", else 1.
set -e
D=$(cd "$(dirname "$0")" && pwd)
NAME=regress; SRC=$D/../src; MS=700; OUT=$D/../out/scenarios; X=""; EXTRA=()
while getopts n:s:m:o:x:f: o; do case $o in
  n) NAME=$OPTARG;; s) SRC=$OPTARG;; m) MS=$OPTARG;; o) OUT=$OPTARG;; x) X=$OPTARG;; f) EXTRA+=("$OPTARG");; *) sed -n 2,7p "$0"; exit 2;; esac; done
shift $((OPTIND - 1))
[ $# -eq 0 ] && set -- "$D"/*.scn
V=$(mktemp)
for f in "$@"; do b=$(basename "$f" .scn); printf '%s\t-Dscenario=%s %s\n' "$b" "$(basename "$f")" "$X" >> "$V"; done
mkdir -p "$OUT"; for f in "$@"; do rm -f "$OUT/$(basename "$f" .scn).log"; done   # no stale logs if the box is unreachable
"$HOME/pentax-kx-hacks/sim/boxrun.sh" "$NAME" "$SRC" "$V" "$MS" "${PAR:-2}" "$OUT" "$@" "${EXTRA[@]}" | tail -1
rm -f "$V"
rc=0
for f in "$@"; do
  b=$(basename "$f" .scn); r=$(grep -h "^SCENARIO RESULT" "$OUT/$b.log" 2>/dev/null || echo "SCENARIO RESULT $b: NO RESULT (see $OUT/$b.log)")
  echo "$r"; grep -h "^SCENARIO   " "$OUT/$b.log" 2>/dev/null || true
  case "$r" in *": PASS"*) ;; *) rc=1;; esac
done
exit $rc
