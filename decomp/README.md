# K-x firmware 1.03: matching rebuild

The whole main image (`0x10000000–0x109FFFFF`, 10 MB) rebuilds **byte-identical** with Fujitsu's own Softune assembler and linker. Functions that have been decompiled are compiled from C/C++ and linked in at their original addresses. `./kx fw` produces an encrypted `FWDC206B.BIN` that is identical to the Pentax release (SHA-1 `4a0bc0e1…541d`).

## Usage (on the Mac)

```
./kx build          # sync, rebuild everything on the box (~25 s), byte-compare with the original
./kx infer NAME     # read the firmware to get addresses for src/NAME's externs, append to symbols.txt
./kx fw             # build, then re-encrypt to build/FWDC206B.BIN and compare with the release
./kx progress       # how much code comes from C
./kx match NAME     # compile src/NAME alone, link at its address, byte/instruction diff (~3 s)
./kx fn 0x101B8CBC  # Softune asm of one function: the target when matching it in C
./kx split          # rerun the function splitter + instruction text (after changing fsplit.py)
```

## Adding a decompiled function

1. Write `src/<name>.c` or `.cpp`, with header comments giving where the output goes:
   ```c
   /* @fw code  0x103D22FC */     // CODE section start (required)
   /* @fw const 0x105E76E0 */     // CONST section (switch tables, literals), if the function has one
   /* @fw opts  -O4 -K SPEED */   // optional: replace the default -O4 -K SPEED -K LONGADDRESS
   /* @fw ram   LS_0=0xC00641E8 */ // RAM symbols the code references (statics, guards): pinned, not emitted
   ```
   RAM sections the compiler emits (DATA, INIT) are dropped. Labels the code references must be pinned with `@fw ram`, and compiler-local labels are renamed per file. See [MATCHING.md](MATCHING.md) for the loop and the tricks.
   `./kx fn <addr>` prints the target asm and `analysis/functions.txt` gives the size. Use `../match/fwcmp.py` to iterate until the function matches instruction for instruction.
2. `./kx infer <name>` fills in `symbols.txt` for every function or variable the code references.
3. `./kx build` must still print `BYTE-IDENTICAL`. If it doesn't, the C differs from the firmware: wrong size, registers or constants.

The function's size comes from the compiled object, so nothing needs an end address. The byte compare is the only judge.

## How it works

| Step | Tool | Notes |
|---|---|---|
| Compile C | `tools/cbuild.py` → `fcc911s` | Renames sections to `F_<addr>`/`K_<addr>`; writes `build/c/holes.txt`, `layout.txt`, `df.txt` |
| Find functions | `tools/fsplit.py` | Recursive descent over `0x100F0000–0x1057FFFF` (see below). Writes `analysis/functions.txt` and the instruction-start map `functions.txt.starts` |
| Instruction text | `tools/insntext.py` | Each reached instruction goes in its own 6-byte slot, then one objdump pass → `analysis/insns.txt` |
| Image → asm | `tools/fr2sft.py` | Reached instructions → Softune syntax, with a `; ==== fn_ADDR` header per function. Unreached bytes in the code range → `.DATA.H`. Modules break at the first function past each 256 KB step and at C holes. Branches within a module become `L_ADDR` labels; branches out of the module are raw. Lines the assembler rejects are added to `raw.txt` automatically (currently none). Data outside the code range → `.DATA.L` |
| Assemble | `fasm911s` | About 1 s per 256 KB module |
| Link | `flnk911s -a -nl -sc …` | Every section is placed at its original address. `-nl`: externs come only from `symbols.txt` via `-df`, never from Softune's libraries |
| Compare | `f2ms` → `box/srec2bin.py` → `box/bincmp.py` | |

### The box

- Bazzite box, distrobox `kxsim`, `~/kxdecomp`.
- Softune runs under Wine 11 (`box/sw.sh`).
- Wine's output was checked against the Win2000 VM: `.asm` from three test sources was byte-identical.
- Notes on the Wine setup:
  - `wineboot --init` hangs in `wine.inf` inside the container. The prefix works once `syswow64` is filled from `/usr/lib64/wine-wow64/wine/i386-windows/` and `HKCU\Environment` TEMP/TMP are set with `wine reg add`.
  - Don't `pkill -f wine` over ssh: it kills the ssh session too.
- The Win2000 VM (`~/vms/w2k`) is still the reference install.

## Function splitter (`tools/fsplit.py`)

- **Entries:**
  - reset vector and interrupt table (TBR `0x10001C00`);
  - direct `CALL` targets and `LDI:32 #f,Rx` + `CALL @Rx`;
  - 32-bit words pointing into code: `LDI:32` operands, runs of 2 or more code pointers (vtables), or a target that starts with a prologue;
  - the start of each remaining gap, when it descends cleanly.
- **Bodies:**
  - everything reachable through branches (not calls), including `BRA32`-style far branches (`LDI:32` + `JMP`) and switch tables (`LDI:32 #T,R13; LSL #2,Ri; LD @(R13,Ri),Rj; JMP @Rj`);
  - descent stops at other entries;
  - a delay slot must hold a valid 2-byte non-branch instruction, or the candidate is rejected.
- **False entries:** an entry backed only by pointer or gap evidence that another function branches into (a switch case, a far-branch target) is merged back into that function.
- **Result for 1.03:**
  - 28,727 functions;
  - 83.7% of the code-range bytes reached;
  - the unreached part is mostly the font/graphics resource and UI text at `0x100FE460–0x101ACE20`, plus 123 KB of smaller islands and end padding.
- **Checks:**
  - boundaries agree with every matched function (`get_image_size` 0x204, `xp_get_curves` 0x24, the Cross Process constructor 0x342);
  - 97–100% of pointer and call-plus-pointer entries start with a prologue.
- **Gap-only functions** (about 8,000) are mostly trivial virtual methods (`RET`, or `RET:D` + `LDI #0,R4`) reachable only through vtables, plus leaf functions behind unresolved indirect calls.

## Not covered yet

- **Second image** (file offset `0xA00000`, 512 KB, the updater or loader, 20-bit addressing) is copied raw by `./kx fw`, not assembled.
- **Splitter gaps.** Indirect calls through vtables aren't followed. Functions reachable only that way are found through pointer and gap evidence, so a few boundaries can still be wrong. The byte compare catches any C that relies on a wrong one.
- **References inside asm are numeric.** That's fine for a matching build, where nothing moves. Non-matching changes, such as a longer function, need symbolised asm or the patch has to go into free flash (`0x1064FFD2–0x107FFFF8`).
- **Scale.** About 1.6 M reached instructions in 28,727 functions; a little over a hundred come from C so far (the per-file list is in [MATCHING.md](MATCHING.md) and `./kx progress` prints the current count).
