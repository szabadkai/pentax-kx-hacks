#!/bin/bash
# Develop the reference K-x raw through the firmware's own tuning + JPEG code in the simulator
# (KxBoot dev harness, from boot200_stock.kxs), for stock and the mod, Cross Processing Off and Preset 1-3.
# Checks: the mod's ctor calls film_load (0x10650000); Off is byte-identical to stock; Presets 1-3 differ.
# Output: decomp/build/filmsim-v2/sim/{stock,film}_N/out/dev_IMGP0001.JPG
set -e
XP=$HOME/pentax-kx-hacks; OUT=$XP/decomp/build/filmsim-v2/sim; NH=$XP/ext/nikon-firmware-tools/Java/Emulator
FILM=$OUT/film_main.bin; mkdir -p "$OUT"; head -c $((0xA00000)) "$XP/decomp/build/filmsim-v2/kx_dec.bin" > "$FILM"
run() { rm -rf "$OUT/$1"; mkdir -p "$OUT/$1"; (cd "$OUT/$1" && /opt/homebrew/opt/openjdk@17/bin/java -Xmx3g \
  -DloadState=$XP/sim/state/boot200_stock.kxs -DloadStateKeepRom=true -Dfw="$2" \
  -DdevTest=1 -DdevRaw=$XP/ref/raw/RAW_PENTAX_KX.PEF -DdevXp=$3 -DoutDir=out -Dprobe=10650000 -DprobeMax=1 \
  -cp "$XP/sim/build/kx:$XP/sim/build/nhemu:$NH/lib/*" KxBoot $XP/fw/kx103_main.bin 60 $XP/sim/kx-stubs.txt > run.log 2>&1); }
for n in 0 1 2 3; do run stock_$n $XP/fw/kx103_main.bin $n & run film_$n "$FILM" $n & done; wait
ok=0
for n in 0 1 2 3; do grep -q "PROBE 10650000" "$OUT/film_$n/run.log" || { echo "FAIL film_$n: film_load not called"; ok=1; }; done
cmp -s "$OUT/stock_0/out/dev_IMGP0001.JPG" "$OUT/film_0/out/dev_IMGP0001.JPG" && echo "ok   Off: identical to stock" || { echo "FAIL Off differs"; ok=1; }
for n in 1 2 3; do cmp -s "$OUT/stock_$n/out/dev_IMGP0001.JPG" "$OUT/film_$n/out/dev_IMGP0001.JPG" \
  && { echo "FAIL Preset $n same as stock"; ok=1; } || echo "ok   Preset $n: differs from stock ($(stat -f %z "$OUT/film_$n/out/dev_IMGP0001.JPG") bytes)"; done
exit $ok
