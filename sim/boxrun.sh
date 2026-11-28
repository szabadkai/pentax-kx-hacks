#!/bin/bash
# Run simulator variants on the Linux box in a private per-user folder (safe for parallel agents).
#
#   ./boxrun.sh NAME SRCDIR VARIANTS.tsv MSTEPS PARALLEL LOCAL_OUTDIR [extra files...]
#
# NAME          your agent name (folder ~/kxsim/agents/NAME on the box; nobody else uses it)
# SRCDIR        local folder with your Kx*.java (compiled on the box against the shared emulator classes)
# VARIANTS.tsv  lines "name<TAB>java options"; files in options are relative to the run folder
# extra files   copied into the run folder (cpu-msgs files, stub files, SD images...)
#               ~/pentax-kx-hacks/sim/cpu-msgs.txt and kx-stubs.txt are always copied first, so -DcpuMsgs=cpu-msgs.txt works.
# Results: LOCAL_OUTDIR/<name>.log and LOCAL_OUTDIR/<name>/ (PNGs). Box budget: keep PARALLEL <= 2 per agent.
#   ./boxrun.sh NAME SRCDIR build     only compile (compilation test), print errors
#   FW=local/patched_main.bin ./boxrun.sh ...   run a patched DSP image instead of the stock 1.03
set -e
NAME=$1; SRC=$2; VAR=$3
[ -z "$VAR" ] && { sed -n 2,13p "$0"; exit 1; }
HOST=kxbox   # ssh alias of the Linux build box (see README)
ssh -o ConnectTimeout=5 -o BatchMode=yes -i $HOME/.ssh/id_ed25519 $HOST true 2>/dev/null || HOST=kxbox   # Tailscale off: LAN fallback
SSH="ssh -i $HOME/.ssh/id_ed25519 -o BatchMode=yes"
R=kxsim/agents/$NAME
$SSH $HOST "mkdir -p $R/src $R/run $R/out"
rsync -az --delete -e "$SSH" "$SRC"/Kx*.java $HOST:$R/src/
BUILD="cd ~/$R && rm -rf build && mkdir -p build && javac -nowarn --release 17 -cp \$HOME/kxsim/build/nhemu:\$HOME/kxsim/ext/Emulator/lib/\\* -d build src/Kx*.java"
if [ "$VAR" = build ]; then
  $SSH $HOST "distrobox enter kxsim -- bash -c \"$BUILD && echo COMPILED-OK\" 2>&1 | grep -v '^Note' || true"
  exit 0
fi
MS=$4; PAR=${5:-2}; OUT=$6; shift 6
mkdir -p "$OUT"
rsync -az -e "$SSH" "$HOME/pentax-kx-hacks/sim/cpu-msgs.txt" "$HOME/pentax-kx-hacks/sim/kx-stubs.txt" $HOST:$R/run/
[ $# -gt 0 ] && rsync -az -e "$SSH" "$@" $HOST:$R/run/
FWREMOTE='$HOME/kxsim/fw/kx103_main.bin'
if [ -n "$FW" ]; then rsync -az -e "$SSH" "$FW" $HOST:$R/run/firmware.bin; FWREMOTE="\$HOME/$R/run/firmware.bin"; fi
TMPV=$(mktemp); grep -v "^\s*#" "$VAR" | grep -v "^\s*$" > "$TMPV"
rsync -az -e "$SSH" "$TMPV" $HOST:$R/run/.variants.tsv; rm -f "$TMPV"
$SSH $HOST "rm -rf ~/$R/out/* && distrobox enter kxsim -- bash -c '
  set -e; $BUILD 2>&1 | grep -v ^Note || true
  cd ~/$R/run; CP=\$HOME/$R/build:\$HOME/kxsim/build/nhemu:\$HOME/kxsim/ext/Emulator/lib/\\*
  FW='"$FWREMOTE"'; export CP FW
  run1() { n=\"\$1\"; o=\"\$2\"; java -Xmx1500m -DoutDir=../out/\$n \$o -cp \"\$CP\" KxBoot \"\$FW\" $MS kx-stubs.txt > ../out/\$n.log 2>&1 || true; echo \"done \$n\"; }
  export -f run1
  tr \"\\t\" \"\\034\" < .variants.tsv | xargs -P $PAR -I{} bash -c '\''IFS=\$(printf \"\\034\") read -r n o <<< \"{}\"; run1 \"\$n\" \"\$o\"'\''
'"
rsync -az -e "$SSH" $HOST:$R/out/ "$OUT/"
echo "results in $OUT"
