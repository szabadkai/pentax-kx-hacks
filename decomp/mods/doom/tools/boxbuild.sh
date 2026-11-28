#!/bin/bash
# boxbuild.sh (build box, inside the distrobox): compile, then link twice (two bases: the loader relocates by the diff)
cd "$(dirname "$0")/.."; mkdir -p link
./tools/boxcc.sh | grep -E '^(ok|FAIL)' | sort > cc.log
grep FAIL cc.log && exit 1
rm -f obj/*.s
./tools/boxlink.sh ${BASEA:-0x01000040} a > link/a.out 2>&1
./tools/boxlink.sh ${BASEB:-0x02345640} b > link/b.out 2>&1
cat link/a.out
