#!/bin/bash
# Run simulator variants in parallel on the Linux box (Bazzite, distrobox "kxsim", JDK 25, 12 cores).
#
#   ./remote.sh VARIANTS.tsv [MSTEPS=130] [PARALLEL=12] [extra files to copy...]
#
# VARIANTS.tsv: one variant per line, "name<TAB>java options", e.g.
#   ip20k	-DipDelay=20000
#   msgsA	-DcpuMsgs=msgs-a.txt -DramStatsFrom=109000000
# Lines starting with # are ignored. Extra files (stub or message files referenced by -D options)
# are copied next to the box copy of sim/, so refer to them by plain file name in the options.
# A variant can use its own stubs file with the option STUBS=file at the start of its line, e.g.
#   pinlow	STUBS=stubs-low.txt -DipDelay=50000
#
# Each run's log comes back to logs/remote/<name>.log. The box-side runner is ~/kxsim/run-remote.sh.
set -e
cd "$(dirname "$0")"
HOST=kxbox   # ssh alias of the Linux build box (see README)
ssh -o ConnectTimeout=5 -o BatchMode=yes -i $HOME/.ssh/id_ed25519 $HOST true 2>/dev/null || HOST=kxbox   # Tailscale off: LAN fallback
SSH="ssh -i $HOME/.ssh/id_ed25519 -o BatchMode=yes"
VAR=${1:?usage: ./remote.sh VARIANTS.tsv [MSTEPS] [PARALLEL] [extra files...]}
MSTEPS=${2:-130}
PAR=${3:-12}
shift; shift || true; shift || true

# 1. sync sources, configs, the variant list and any extra files
rsync -az -e "$SSH" src kx-stubs.txt cpu-msgs.txt "$VAR" "$@" $HOST:kxsim/sim/
# 2. rebuild KxBoot/KxDevices (emulator classes are built once), clear old outputs
$SSH $HOST "rm -rf ~/kxsim/out && distrobox enter kxsim -- ~/kxsim/run-remote.sh build" | grep -v '^$' || true
# 3. run all variants in parallel
VB=$(basename "$VAR")
$SSH $HOST "cd ~/kxsim/sim && grep -v '^\s*#' $VB | grep -v '^\s*\$' > .variants.tsv && distrobox enter kxsim -- bash -c '
  K=\$HOME/kxsim; NH=\$K/ext/Emulator; CL=\$K/build/nhemu; KX=\$K/build/kx; FW=\$K/fw/kx103_main.bin; mkdir -p \$K/out; cd \$K/sim
  run1() { n=\"\$1\"; o=\"\$2\"; st=kx-stubs.txt
    if [[ \"\$o\" == STUBS=* ]]; then st=\${o%% *}; st=\${st#STUBS=}; o=\${o#* }; [[ \"\$o\" == STUBS=* ]] && o=; fi
    java \$o -cp \"\$KX:\$CL:\$NH/lib/*\" KxBoot \"\$FW\" $MSTEPS \"\$st\" > \"\$K/out/\$n.log\" 2>&1 || true
    echo \"done \$n: \$(grep -m1 ^STOP \"\$K/out/\$n.log\" | cut -c1-80)\"; }
  export -f run1; export K NH CL KX FW
  tr \"\\t\" \"\\034\" < .variants.tsv | xargs -P $PAR -I{} bash -c '\''IFS=\$(printf \"\\034\") read -r n o <<< \"{}\"; run1 \"\$n\" \"\$o\"'\''
'"
# 4. fetch logs
mkdir -p logs/remote
rsync -az -e "$SSH" $HOST:kxsim/out/ logs/remote/
echo "logs in $(pwd)/logs/remote/"
