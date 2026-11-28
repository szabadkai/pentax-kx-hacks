# Film-sim mod v2 (K-x firmware 1.03)

This mod turns Cross Processing **Preset 1/2/3** into three film looks: **Slide**, **Chrome** and **Negative**. Nothing else in the camera changes. The Cross Processing menu shows icons 1/2/3, so the names don't appear on the camera.

**v2 = v1 + white balance.** Stock Cross Processing shoots every frame with a forced white balance: the per-shot settings copy gets WB = Auto, and then the AWB code switches to CTE (WB mode 16). On the camera that made all v1 presets read R ×0.85 / B ×1.25–1.3 against Off. v2 keeps both overrides only for **Random**; Preset 1–3 now use the camera's WB (Auto, or a WB that was set before Cross Processing was switched on; the WB key stays locked while Cross Processing is on, and the status screen still shows AWB). The looks and their C are unchanged from v1. Analysis: `xpan/notes/kx-filmsim-v2.md`. v1 stays reproducible in `mods/filmsim/`.

**Status: built and verified offline and in the simulator (v1 runs on the camera since 2026-11-14; v2 not flashed). Flash only by following `xpan/notes/kx-flash-recovery-plan.md`** (see "Before flashing").

## What it changes

| Address | Bytes | What |
|---|---|---|
| `0x1054BA64` | 10 | In the `CCrossProcess` constructor, the hard-coded Preset 1–3 block becomes `LDI:32 #film_load,R12; CALL @R12; BRA 0x1054BAEA`. The rest of that block is dead code |
| `0x10650000` | 0x40 | `film_load(this)` (C, `src/film_load.c`): copies the 3 recipes into `this+0x9C/+0xB4/+0xCC` and returns `this` in R4 for the epilogue |
| `0x10650100` | 0x968 | Recipes, 9 curves and a tag string (generated `src/film_tables.c`) |
| `0x104E16F4` | 4 (2 differ) | v2, `patches-v2.txt`: in `CAwb::Estimate`, `if (CP != 0) wb_mode = CTE` becomes `if (CP == 1)` |
| `0x103E5ACC` | 8 | v2: in the per-shot settings override `0x103E54FC` (still-capture path), the Cross Processing block becomes `LDI:32 #wb_keep,R12; CALL @R12` |
| `0x10650040` | 14 | v2: `wb_keep` (hand assembly): the same block, but "force WB = Auto" only when CP == 1 |
| `0x107FFFF0` | 4 | Checksum fix-up word (free flash) |

All of this sits in free flash or replaces bytes the mod made dead or rewrote. The other 10 MB is the original image, rebuilt by the matching toolchain. Five 64 KB flash sectors differ from stock (`0x103E0000`, `0x104E0000`, `0x10540000`, `0x10650000`, `0x107F0000`). **From a camera running v1, the updater rewrites four: `0x103E0000`, `0x104E0000`, `0x10650000`, `0x107F0000`.** The first two are run by early boot: a power cut while either is being erased/programmed leaves a camera that neither boots nor reaches the updater (simulator, `xpan/notes/kx-filmsim-v2.md` §4).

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
./build.sh            # -> decomp/build/filmsim-v2/FWDC206B.BIN (encrypted update file)
LOCAL=1 ./build.sh    # no build box: only while src/ == mods/filmsim/src; reuses v1's linked image
test/ctor_test.sh     # runs the constructor in the FR emulator on the original and modded image
```

- **`build.sh`:** compiles only this mod's C, in `~/kxdecomp-filmsim2` on the box. Everything else is assembled from the image. It applies `patches.txt` and `patches-v2.txt` (checking the old bytes), fixes the checksum and encrypts. `finish.py` refuses the image if a single byte changed outside the compiled sections, the patches and the fix-up word.
- **`ctor_test.sh`:** checks that the constructor returns `this` with the stack balanced, writes nothing outside the object, changes only the Preset 1–3 fields, and leaves recipes that match `looks.py` (parameters, all 9 curves, vptrs).
- **Simulator boot:** the modded image boots exactly like the original. The constructor isn't reached during boot; it runs when Cross Processing is first used.
- **`test/sim_develop.sh`** develops the reference K-x raw through the firmware's own tuning and JPEG code (the simulator's development harness; about 20 s), for stock and the mod with Cross Processing Off and Preset 1–3. It checks three things:
  - the mod's constructor calls `film_load`;
  - with Off, the JPEG is byte-identical to stock's;
  - Presets 1–3 differ from stock.
  It passes as of 2026-11-06 (simulator r9). The comparison sheet is `build/filmsim/sim_develop_sheet.png`. The test raw is a tungsten-lit wall, so it's no good for judging colour.
- **`test/sim_shoot.sh`** (v2, about 7 min) shoots stock, v1 and v2 on a set-up camera: Cross Processing Off / Random / Preset 1–3 (`test/cp_shoot_N.scn`, N = 0, r, 1–3), Digital Filter Toy Camera (`df_shoot.scn`), and WB Daylight set before CP Off / Preset 1 (`daylight_then_cp_N.scn`). All 44 checks pass on simulator r19 (2026-11-14): Off, Toy Camera and Daylight+Off are byte-identical to stock; Preset 1–3 run `film_load` and the CP curves and get the Off WB (17A/104/104/211; stock and v1: 26A/104/104/14F); Daylight + Preset 1 gets the Daylight WB; Random keeps the stock CP WB and is identical to v1. `hdr_shoot.scn` sets HDR, but the simulator writes no HDR file (stock neither).
- **Cross Processing isn't kept across power-off** (the K-x Memory default), so the tests set it and shoot in the same session.
- **Grey band (fixed):** an earlier simulator cut large JPEGs off at 7,118,624 bytes. Since simulator r10 the firmware re-encodes on overflow, as on the camera, and all 19 checks pass on r10 with no capped files.
- **Local finish:** when the build box is unreachable and only `patches.txt` changed (not the C), step 5 of `build.sh` can be run on the Mac on the last `kx_main_linked.bin`. That's how the 2026-11-06 build was made; `ctor_test.sh` confirms the tables in it match `looks.py`.

## Before flashing

Follow `xpan/notes/kx-flash-recovery-plan.md`: back up first (Stage 1, debug-menu dumps), then flash this file, then stock 1.03 is the way back. The simulator ran Pentax's updater on this file: it is accepted (there's no version check), only the three sectors above are rewritten, settings and calibration are kept, and the camera boots and shoots with it. v1 → v2 (simulated from a v1 flash, `xpan/agents/filmsim2/fwu/`): four sectors, `0x103E0000`, `0x104E0000`, `0x10650000`, `0x107F0000`; a power cut during the first two is fatal in the simulator.

**Not verified:**
- that the real camera's updater behaves the same way;
- what the looks actually look like on camera.
