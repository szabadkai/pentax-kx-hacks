# NES on the Pentax K-x: static recompilation (6502 → C → FR)

Goal: Super Mario Bros. (the user's own cartridge dump) running on the K-x as an app, with the game's 6502 code
recompiled ahead of time to C and compiled for the FR CPU by Softune; no CPU emulation in the hot path.
Nothing of any game is in this repository: the ROM (`rom/`) and the code generated from it (`gen/`, `build/`) stay
local and are git-ignored.

**Status (2026-11-22):** the user's SMB dump recompiles to 460 C functions (18 jump tables found, no interpreter
fallback at run time) and matches the interpreter frame for frame over 3000 frames of scripted play on the Mac.
Softune builds it (`DOOM.BIN` ~211 KB). Sound: the APU (2 pulse, triangle, noise; no DMC samples) at 32 kHz through
Doom's `kx_audio.c`; checked on the Mac by pitch analysis (the 1-1 theme's E5 E5 · E5 · C5 E5 · G5 on pulse 2). SIMULATION ONLY: never flash anything
from here.

## Pieces

| File | What |
|---|---|
| `tools/recomp.py` | ROM → C. Every JSR target, vector and jump-table entry becomes a C function; a body is the code reachable from its entry; jumps to other entries are tail calls. Registers in C locals, flags unpacked, dead flag updates removed (liveness), per-function register read/write summaries so calls save/reload only what they must. Jump engines (subroutines that pull their own return address, like SMB's `JumpEngine`) are detected and the inline tables after their JSRs scanned for entries. `--hints` JSON adds entries / table lengths; `--trace` instruments every instruction. Writes `analysis.txt`. |
| `src/nes_cpu.c` | Dispatch (`rc_call`), the 6502 interpreter (fallback for code the recompiler did not place, logged once per address, and the reference for lockstep runs), NMI entry, dynamic RTS/RTI. |
| `src/nes_bus.c` | iNES load (NROM only), bus, controller, frame loop. A ROM whose PRG CRC differs from the recompiled one runs in the interpreter. |
| `src/nes_ppu.c` | PPU rendered per frame, not per dot. Mid-frame timing by events: a repeated `$2002` poll moves the frame VBL → TOP → HIT (sprite 0) → next frame; scroll writes after the hit apply from the line after the actual sprite-0 hit pixel. |
| `src/nes_apu.c` | APU rendered one frame (533/534 samples) at a time; box-filtered timers, linear mixer, DC block. |
| `kx/kx_nes.c` | K-x front end, built into `DOOM.BIN` with Doom's `kx_cache.c` (cached view), `kx_libc.c`, `kx_shutter.c`. ROM from `C:\APP\GAME.NES`. Video layer: own YCbCr converter, 4:3 (256 → 640 luma) or pixel (2×, side bars); 60 Hz pacing with up to 2 skipped renders when late. |
| `host/host_main.c` | Headless runner: `-n`, `-interp`, `-hash` (per-frame CRCs for lockstep), `-shot N:F.ppm`, `-input`, `-state`, `-wav`. |
| `host/play.sh ROM` | Recompile + SDL2 player on the Mac (arrows, X = A, Z = B, Enter = Start, Right Shift = Select). |
| `test/fuzz.sh [FIRST N]` | Random 6502 programs (`fuzzrom.py`: branches, loops, BIT-skip, PHA/PHP, jump engine, RTS dispatch, double return) recompiled and run natively vs interpreted; final registers + RAM must match. 225/225 seeds pass. |
| `test/trace.sh SEED` | Per-instruction native vs interpreter trace diff. |
| `test/sim/prof.sh [NAME]` | PC-sampling profile in the simulator (Doom's profiler copy). |
| `test/sim/play.sh` | Simulator: cold boot, Av + MENU, title, Start, run + jump, MENU held quits. |
| `test/ppurom.py` | Self-made NROM test ROM shaped like a side-scroller frame (status bar, sprite-0 split, two nametables, scrolling, sprites, pad). Native = interpreter over 300 frames with input. |

## Camera keys (kx_nes.c)

| Camera | NES |
|---|---|
| 4-way | D-pad |
| OK, shutter (half or full) | A |
| AF/AE-L, Av | B |
| INFO | Start |
| PLAY | Select |
| LV | 4:3 / pixel aspect |
| GREEN | frame-rate readout (drawn / game frames per second) |
| e-dial | volume |
| MENU held 1 s | quit to the camera |

## Build and run

```
host/play.sh rom/GAME.NES                      # Mac
ROM=rom/GAME.NES ./build.sh                    # K-x: Softune on the box (ssh kxbox) -> decomp/build/nes/DOOM.BIN
```

Card: `APP/DOOM.BIN` (this build, replaces Doom's) + `APP/GAME.NES`. Start as Doom: Av held + MENU.

## Next

1. Run on the camera.
2. Profile on the camera (fps readout).

Speed (simulator, `test/sim/prof.sh`): the game code is under 2 % of the time; the PPU and the video converter are
the rest. 2026-11-22: background 4 pixels per word op, per-frame sprite line buckets, 4:3 converter with pair tables
and word stores: drawn frames 22 -> 32 per second in the simulator (game logic at 60), pixel-exact against before.
The simulator has no caches and counts every instruction alike, so the camera's figure will differ.
