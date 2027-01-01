# pentax-kx-hacks

Tools, a simulator and firmware mods for the **Pentax K-x** (firmware 1.03), a 2009 DSLR built around a Fujitsu FR (Milbeaut) image processor.

| Mod | What it does | Where it has run |
|---|---|---|
| [`filmsim2`](decomp/mods/filmsim2) | Cross Processing presets 1–3 become Slide, Chrome and Negative film looks, keeping your white balance | flashed on a K-x, works |
| [`filmsim`](decomp/mods/filmsim) | v1 of the above, with the stock forced white balance | flashed on a K-x |
| [`xpan`](decomp/mods/xpan) | a 65:24 JPEG size with live-view framelines and a cropped review | flashed on a K-x, works |
| [`app`](decomp/mods/app) | an app launcher: Av + MENU loads `C:\APP\DOOM.BIN` from the SD card and runs it | flashed on a K-x inside `filmsim2-app-doom` / `filmsim2-app-doom-xpan` |
| [`doom`](decomp/mods/doom) | [doomgeneric](https://github.com/ozkl/doomgeneric) as a launcher app | runs on the camera (slowly) |
| [`nes`](decomp/mods/nes) | NES games by static recompilation (6502 → C → FR), with sound | simulator; camera run still to do |
| [`tone`](decomp/mods/tone) | audio test app | simulator |
| [`autoiso`](decomp/mods/autoiso) | Auto ISO in M, DSP side | simulator only |
| [`aflens`](decomp/mods/aflens) | per-lens AF fine adjustment | simulator only |

Also here:

- [`tools/`](tools): decrypt, re-encrypt and checksum the firmware update (`kx_fw.py`), apply byte patches (`kx_patch.py`), dump image tables and the built-in fonts, build FAT32 card images, and match functions between two FR images (K-x ↔ K-r).
- [`sim/`](sim): a K-x simulator. It runs the unmodified firmware on the [Nikon Hacker](https://github.com/simeonpilgrim/nikon-firmware-tools) FR emulator with models of the K-x peripherals (display, SD card, body-CPU link, sensor, JPEG), and replays scripted button presses from `sim/scenarios/*.scn`. Every mod was tested here before it went near a camera.
- [`decomp/`](decomp): a matching-rebuild toolchain. It splits your firmware into functions, turns it into Softune assembly and relinks it byte-identical, so mods can be built as C linked into the original image. See [decomp/README.md](decomp/README.md) and [decomp/MATCHING.md](decomp/MATCHING.md).
- [`notes/`](notes): the reverse-engineering notes: memory maps, the body-CPU protocol, capture and development pipelines, display layers, the update and recovery paths, and function-name tables (`kx-names-*.tsv`); the measured byte-level compatibility of the mods is in [`notes/kx-mod-compatibility.md`](notes/kx-mod-compatibility.md).

## Flashing is at your own risk

A bad firmware image can leave the camera unable to boot. Read [notes/kx-flash-recovery-plan.md](notes/kx-flash-recovery-plan.md) and [notes/kx-sd-recovery.md](notes/kx-sd-recovery.md) before flashing anything, back up your camera's own data first, and test every build in the simulator. Mods marked "simulator only" have never run on a camera. Nothing here is affiliated with or endorsed by Pentax or Ricoh.

## What you need to bring

**No Pentax code is in this repository**: no firmware, no decompiled firmware source, no disassembly, no screenshots of the camera's interface. Everything that comes from the camera or from third parties is something you supply, and the build scripts expect it at these paths (all git-ignored):

| What | Where it goes | Needed for |
|---|---|---|
| The K-x 1.03 firmware update `FWDC206B.BIN` (Pentax/Ricoh's download for the K-x) | anywhere; decrypt it with `python3 tools/kx_fw.py decrypt FWDC206B.BIN fw/kx103_dec.bin`, then `head -c $((0xA00000)) fw/kx103_dec.bin > fw/kx103_main.bin` (`sim/run.sh` does this for you from `FW_SRC=…`) | everything |
| The body-CPU image | `fw/kx103_bodycpu.bin`: bytes `0xA00000–0xA7FFFF` of `fw/kx103_dec.bin` | simulator, `autoiso` |
| Fujitsu **SOFTUNE** for the FR family (V6; the evaluation edition works) and Wine | a Linux machine reachable as the ssh alias **`kxbox`** (set `BOX=…` to use another), Softune in `~/kxdecomp/softune`, a Wine prefix in `~/kxdecomp/wineprefix` (`decomp/box/sw.sh`) | building mods and `decomp/` |
| The Nikon Hacker emulator | `git clone https://github.com/simeonpilgrim/nikon-firmware-tools ext/nikon-firmware-tools` | simulator |
| JDK 17, Python 3 | on your PATH (`JAVA_HOME` for the JDK) | simulator, tools |
| doomgeneric at `e257a09` | `ext/doom/src/doomgeneric` | `doom` |
| A Doom WAD (e.g. the shareware `DOOM1.WAD`) | on the SD card as `C:\APP\DOOM1.WAD` | `doom` |
| Your own dump of an NROM NES cartridge | `decomp/mods/nes/rom/GAME.NES` | `nes` |
| A PEF raw from your own K-x | `ref/raw/RAW_PENTAX_KX.PEF` | simulated captures |
| A configured EEPROM image (from your camera, or saved by the simulator after the first-run setup) | `sim/state/eeprom_configured.bin` | some simulator scenarios |

Scripts assume the checkout lives at `~/pentax-kx-hacks`. Some notes and scripts still mention research workspaces (`agents/…`, `cards/…`) that are not part of this repository.

## Licence

MIT (see [LICENSE](LICENSE)), except:

- **GPL-2.0:** `decomp/mods/doom/patches/*.patch`, `decomp/mods/doom/src/doomgeneric_kx.c`, `w_file_kx.c` and `r_draw_kx.asm` are built on or adapted from doomgeneric / Chocolate Doom, and any `DOOM.BIN` built from them is a GPL-2.0 program. The other `kx_*` helpers in that folder (also used by `nes` and `tone`) are MIT.
- **GPL-2.0:** `tools/kx_fw.py` ports the update-file obfuscation from [twang2218/pentax-firmware-tool](https://github.com/twang2218/pentax-firmware-tool).
- `sim/src/KxFastEmu.java` is adapted from `FrEmulator` in [nikon-firmware-tools](https://github.com/simeonpilgrim/nikon-firmware-tools) and stays under that project's licence.

Softune's own licence applies to Softune; the evaluation edition forbids redistribution and commercial use of its output. "Pentax" is a trademark of Ricoh Imaging; "XPan" is a trademark of its owner.
