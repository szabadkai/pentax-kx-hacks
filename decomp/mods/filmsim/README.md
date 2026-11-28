# Film-sim mod v1 (K-x firmware 1.03)

This mod turns Cross Processing **Preset 1/2/3** into three film looks: **Slide**, **Chrome** and **Negative**. Nothing else in the camera changes. The Cross Processing menu shows icons 1/2/3, so the names don't appear on the camera.

**Status: built and verified offline and in the simulator. Not yet tested on a camera. Flash only by following `xpan/notes/kx-flash-recovery-plan.md`** (see "Before flashing").

## What it changes

| Address | Bytes | What |
|---|---|---|
| `0x1054BA64` | 10 | In the `CCrossProcess` constructor, the hard-coded Preset 1–3 block becomes `LDI:32 #film_load,R12; CALL @R12; BRA 0x1054BAEA`. The rest of that block is dead code |
| `0x10650000` | 0x40 | `film_load(this)` (C, `src/film_load.c`): copies the 3 recipes into `this+0x9C/+0xB4/+0xCC` and returns `this` in R4 for the epilogue |
| `0x10650100` | 0x968 | Recipes, 9 curves and a tag string (generated `src/film_tables.c`) |
| `0x107FFFF0` | 4 | Checksum fix-up word (free flash) |

All of this sits in free flash or replaces bytes the mod made dead. The other 10 MB is the original image, rebuilt by the matching toolchain. Three 64 KB flash sectors differ from stock (`0x10540000`, `0x10650000`, `0x107F0000`), so the updater rewrites only those.

Until 2026-11-06 the mod also renamed the English "Preset 1/2/3" strings at `0x1019BB52/5B/64`. That was dropped: the names weren't visible in the Cross Processing menu, and leaving them keeps the UI-resource sector `0x10190000` untouched. `RENAME_MENU = True` in `looks.py` brings it back.

## The looks (`looks.py` is the single source of truth)

A recipe holds a look-matrix index, a saturation step, and per-channel curves. The curves apply after the camera's gamma, on 8-bit values, so an identity curve gives the normal camera rendering.

| Preset | Name | Matrix | Saturation | Character |
|---|---|---|---|---|
| 1 | Slide | 2 (+10% uniform) | 5 (~1.10×) | Transparency film: S-curve, deep blacks, slightly warm |
| 2 | Chrome | 0 | 2 (~0.83×) | Muted documentary: firm shadows, soft highlights that top out at 242, cool shadows |
| 3 | Negative | 0 | 3 (~0.91×) | Colour negative: lifted blacks, low contrast, warm highlights, teal shadows |

The hue, hue2, contrast and sharpness settings are left neutral (4), except Negative's sharpness, which is 3. This hardware has no 3D LUT or hue-selective control, so these are curve-and-matrix approximations, not copies of any specific film stock.

```
python3 looks.py preview chart OUTDIR   # approximate previews on a synthetic chart (sheet.png)
python3 looks.py preview photo.jpg OUT  # ... or on a photo
python3 looks.py curves curves.svg
```

The previews are approximate: they apply the matrix in linear light to sRGB input, not to the camera's raw pipeline. Final tuning needs real shots.

## Try it on the Mac

```
./try.sh                      # camera window running the mod (a set-up K-x; settings are kept)
./try.sh photo 1              # develop a raw through Preset 1 = Slide and open the JPEG (2 Chrome, 3 Negative, 0 Off)
./try.sh photo 3 ~/my.PEF     # ... on your own K-x raw file
./try.sh photo 3 ~/my.PEF stock   # stock firmware's Preset 3, for comparison
./try.sh card ls | put FILE [/PATH] | get /PATH | pull | new   # the window's virtual SD card
```

The window always has a 128 MB SD card in it (`build/filmsim/sim/card.img`, kept between runs; `NOCARD=1` for none). Close the window before using `try.sh card …`. Names on the card are 8.3.

In the window: arrow keys = 4-way pad, Enter = OK, M = MENU, F2 = screenshot.
- **Set a look:** M, Right (tab 2), Down, Right, pick 1/2/3, Enter, then M to close.
- **Take a picture:** press **Shift+space**. The simulator takes care of the extra OK the status screen needs.
- **Get the shots:** close the window, then `./try.sh card pull` copies them to `build/filmsim/sim/card/`.
- **Raw files:** `photo` takes PEF or DNG.

## Build and test

```
./build.sh            # -> decomp/build/filmsim/FWDC206B.BIN (encrypted update file)
test/ctor_test.sh     # runs the constructor in the FR emulator on the original and modded image
```

- **`build.sh`:** compiles only this mod's C, in `~/kxdecomp-filmsim` on the box. Everything else is assembled from the image. It applies `patches.txt` (checking the old bytes), fixes the checksum and encrypts. `finish.py` refuses the image if a single byte changed outside the compiled sections, the patches and the fix-up word.
- **`ctor_test.sh`:** checks that the constructor returns `this` with the stack balanced, writes nothing outside the object, changes only the Preset 1–3 fields, and leaves recipes that match `looks.py` (parameters, all 9 curves, vptrs).
- **Simulator boot:** the modded image boots exactly like the original. The constructor isn't reached during boot; it runs when Cross Processing is first used.
- **`test/sim_develop.sh`** develops the reference K-x raw through the firmware's own tuning and JPEG code (the simulator's development harness; about 20 s), for stock and the mod with Cross Processing Off and Preset 1–3. It checks three things:
  - the mod's constructor calls `film_load`;
  - with Off, the JPEG is byte-identical to stock's;
  - Presets 1–3 differ from stock.
  It passes as of 2026-11-06 (simulator r9). The comparison sheet is `build/filmsim/sim_develop_sheet.png`. The test raw is a tungsten-lit wall, so it's no good for judging colour.
- **`test/sim_shoot.sh`** is the real shutter-release test (about 1 min). On a set-up camera it picks Cross Processing in the menu (`test/cp_shoot_N.scn`) and presses the shutter in the same session, for stock and the mod, Off and Presets 1–3. All 19 checks pass on simulator r15 (2026-11-06, the build without the menu rename):
  - every shot writes a JPEG;
  - Off is byte-identical to stock;
  - the mod calls `film_load`, and Cross Processing is applied;
  - Presets 1–3 differ from stock.
  The sheet `build/filmsim/sim_capture_sheet.png` is from the earlier build.
- **Cross Processing isn't kept across power-off** (the K-x Memory default), so the tests set it and shoot in the same session.
- **Grey band (fixed):** an earlier simulator cut large JPEGs off at 7,118,624 bytes. Since simulator r10 the firmware re-encodes on overflow, as on the camera, and all 19 checks pass on r10 with no capped files.
- **Local finish:** when the build box is unreachable and only `patches.txt` changed (not the C), step 5 of `build.sh` can be run on the Mac on the last `kx_main_linked.bin`. That's how the 2026-11-06 build was made; `ctor_test.sh` confirms the tables in it match `looks.py`.

## Before flashing

Follow `xpan/notes/kx-flash-recovery-plan.md`: back up first (Stage 1, debug-menu dumps), then flash this file, then stock 1.03 is the way back. The simulator ran Pentax's updater on this file: it is accepted (there's no version check), only the three sectors above are rewritten, settings and calibration are kept, and the camera boots and shoots with it.

**Not verified:**
- that the real camera's updater behaves the same way;
- what the looks actually look like on camera.
