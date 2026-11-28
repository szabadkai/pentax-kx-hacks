#!/bin/bash
# Build the autoiso DSP mod (pure byte patch + hand-assembled hooks in free flash; no Softune/box needed):
#   1. gen.py: src/aiso.s + hook list -> patches.txt, cross-checked against objdump -m fr30
#   2. finish.py: apply to stock fw/kx103_main.bin (old bytes checked), checksum fix-up word 0x107FFFF0,
#      refuse any change outside the patch ranges -> decomp/build/autoiso/kx_main.bin (10 MB, for the simulator)
#      and kx_dec.bin (main + STOCK body-CPU section)
#   3. encrypt kx_dec.bin -> FWDC206B.BIN and round-trip check (stock body section: the body half of Auto ISO in M
#      is a separate patch and must be merged into the body section before anything is flashed)
set -e
MOD=$(cd "$(dirname "$0")" && pwd); DEC=$(cd "$MOD/../.." && pwd); XP=$(cd "$DEC/.." && pwd)
OUT=$DEC/build/autoiso; mkdir -p "$OUT"
python3 -I "$MOD/gen.py" "$XP/fw/kx103_main.bin" | tail -1
python3 -I "$MOD/finish.py" "$XP/fw/kx103_main.bin" "$MOD/patches.txt" "$OUT/kx_main.bin" "$XP/fw/kx103_dec.bin" "$OUT/kx_dec.bin"
python3 -I "$XP/tools/kx_fw.py" encrypt "$OUT/kx_dec.bin" "$OUT/FWDC206B.BIN"
python3 -I "$XP/tools/kx_fw.py" decrypt "$OUT/FWDC206B.BIN" "$OUT/roundtrip.bin" | sed 's/^/roundtrip /'
cmp "$OUT/roundtrip.bin" "$OUT/kx_dec.bin" && echo "roundtrip identical"
shasum "$OUT/kx_main.bin" "$OUT/FWDC206B.BIN"
