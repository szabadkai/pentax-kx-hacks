#!/bin/bash
# peek.sh NAME [opts]: compile src/NAME.* to asm and show the section/symbol skeleton (layout experiments)
cd "$(dirname "$0")"; mkdir -p build/t; cd build/t
f=$(ls ../../src/$1.c ../../src/$1.cpp 2>/dev/null | head -1); shift
../../sw.sh fcc911s -cpu MB91680 -O4 -K SPEED -K LONGADDRESS "$@" -S -o p.s "$f" && grep -n -E '^\s*\.section|^[_A-Za-z]\w*:|CALL|LDI:32' p.s | grep -v '^[0-9]*:L_' | head -${N:-60}
