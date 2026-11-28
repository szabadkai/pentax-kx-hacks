#!/bin/bash
# Full K-x firmware build on the box (run inside the kxsim distrobox):
#   C sources -> Softune objects; the rest of the image -> Softune asm; link; compare with the original.
set -e
cd "$(dirname "$0")"
J=${J:-6}
python3 tools/cbuild.py || { echo "C build failed"; exit 1; }
# Image -> asm. Lines the assembler rejects are added to raw.txt and the step repeats.
for round in 1 2 3 4; do
  python3 tools/fr2sft.py fw/kx103_main.bin analysis/insns.txt analysis/functions.txt asm --raw raw.txt --holes build/c/holes.txt
  cd asm; rm -f *.obj *.err
  ls *.asm | xargs -P "$J" -I{} bash -c 'b=${1%.asm}; timeout 900 ../sw.sh fasm911s -cpu MB91680 -XV -w 0 -Xl -o $b.obj $1 > $b.err 2>&1' _ {}
  cat *.err | grep -E '^\*\*\*' > ../asm_errors.txt || true
  cd ..
  [ -s asm_errors.txt ] || break
  echo "round $round: $(wc -l < asm_errors.txt) assembler errors -> raw"
  python3 tools/errs2raw.py asm asm_errors.txt raw.txt
done
if [ -s asm_errors.txt ]; then echo "assembler errors remain: $(wc -l < asm_errors.txt) (see asm_errors.txt)"; exit 1; fi
SC=$(cat asm/layout.txt build/c/layout.txt | sort -k2 | awk '{printf "%s%s=%s", (NR>1?",":""), $1, $2}')
OBJS="$(awk '{printf "asm/%s.obj ", $1}' asm/layout.txt) $(ls build/c/*.obj 2>/dev/null | tr '\n' ' ')"
rm -f build/kx.abs build/kx.mhx
timeout 900 ./sw.sh flnk911s -cpu MB91680 -a -nl -Xset_rora -sc "$SC" $(cat build/c/df.txt) -o build/kx.abs -m build/kx.map $OBJS 2>&1 | grep -v '^$' | head -30 || true
timeout 900 ./sw.sh f2ms -o build/kx.mhx build/kx.abs 2>&1 | head
python3 srec2bin.py build/kx.mhx 0x10000000 0xA00000 build/kx_main.bin
python3 bincmp.py build/kx_main.bin fw/kx103_main.bin 0x10000000
echo "C files: $(ls src/*.c src/*.cpp 2>/dev/null | wc -l), bytes from C: $(awk '{s+=strtonum($2)} END{print s+0}' build/c/holes.txt)"
