# Pentax K-x 1.03 firmware: where to change it, and what's possible

This is a map of the firmware: where the film-look and XPan changes would go, and how to test without the camera. It builds on [kx-fw-tables.md](kx-fw-tables.md) (the image tables) and [decomp/README.md](../decomp/README.md) and [decomp/MATCHING.md](../decomp/MATCHING.md) (the compiler). Everything here comes from static analysis; none of it has been tested on a camera.

## 1. Memory map

| CPU address | Size | What |
|---|---|---|
| `0x10000000` | 64 KB | Header: model `0x1EC` = 492 at +0x10, Pentax model ID `0x12DFE` at +0x14, version, small tables |
| `0x1000CCE8–0x10030004` | 140 KB | 0xFF padding (code references it, so treat it as reserved) |
| `0x100F0000–0x1057FFFF` | ~4.6 MB | **Code.** C++ compiled with Softune, vtables in ROM |
| `0x10196000–0x1019E000` | 32 KB | English UI text, inside the code region (see §2) |
| `0x10580000–0x1064FFD2` | ~0.8 MB | Read-only data: debug strings, jump tables, colour and curve tables |
| **`0x1064FFD2–0x107FFFF8`** | **1.7 MB** | **Free (0xFF), and no code references it.** Room for new code and tables |
| `0x107FFFF8` | 8 B | Block trailer `01EC01EC A55A5AA5`. Keep it |
| `0x10800000–0x1094C32C` | 1.3 MB | Resource block: header (model and version), a directory, compressed images and localised text |
| `0x1094C32C–0x109FFFF0` | 719 KB | Free (0xFF) |
| `0x109FFFF0` | 16 B | Resource trailer (model, version, `01EC01EC A55A5AA5`) |
| file `0xA00000` | 512 KB | Second image with its own header. Also FR code, but built with 20-bit addressing. Probably the updater or loader. **Don't touch** |

Patching rules: keep both trailers, keep the main-section word sum at 0, and re-encrypt with `tools/kx_fw.py`.

## 2. Code structure

- **Language:** C++, compiled with Softune `fcc911s` (`-O4 -K SPEED -K LONGADDRESS`, confirmed by a matching compile). Classes have vtables in ROM; one example is the Cross Process recipe's vtable at `0x1064C1D4`. Many functions have no direct callers and are reached only through vtables.
- **Calls:** nearly every call is `ldi:32 target,r12 ; call @r12`, so a call can be redirected by rewriting its 4-byte target. Together with ROM vtables, this means **hooks are pointer edits, not instruction surgery**.
- **Modules,** identified by debug-print tags:
  - Capture: `CaptureProcess`, `CaptureCommand`, `BayerFrameOperation`, `StoreImage`, `DpcService` (defect pixels), `CombineHighDynamicRangeImage`.
  - Live view and AF: `LiveViewService`, `ContrastAfService`, `ContrastAfDetection`, `FaceDetectPipeService`, `TrackObjectPipeService`.
  - Playback: `PlaybackService`, `PlaybackMovie`, `JpegDecoder`, `IndexProcessPipeService`.
  - Digital filters: `DigitalFilter*` (16 filters plus `BaseMake` and `AfterCare`).
  - Back end and system: `BackEndService`, `BackEndContractor`, `BackEndBrowser`, `ScreenControl`, `Movie`, `AudioService`, `PtpFileService`, `CPtpOperationFactory`, `CUsbDeviceProtocolFactory`.
  - Fonts: `(Font Decoder)`.
- **Two processors:**
  - **DSP:** the Milbeaut, which runs this image.
  - **CPU:** a separate body-control microcontroller. The firmware talks to it over the `CPUCOM` link, and the debug menu offers separate "CPU" and "DSP" ROM and adjustment dumps.
- **UI text** is stored as **ASCII − 9** (each byte is the character code minus 9, a 0 byte ends a string, and byte 0x01 is a newline). Decode with `bytes((b+9)&0xFF for b in s)`. The English block sits at `0x10196000`, and other languages live in the resource block. Menu names are therefore searchable, and renaming a menu item is a data patch.

## 3. Film simulations: where they would go

### What already exists

- **Image Tone** has 7 options, in this menu order: Natural, Bright, Portrait, Landscape, Vibrant, Monochrome, Muted (UI strings at `0x1019ACA1…`). Each tone exposes Saturation, Hue, High/Low Key, Contrast and Sharpness / Fine Sharpness.
- There are **7 look matrices** (index 0–6). Comparing the menu with the matrix data:

  | Index | Matrix | Likely tone |
  |---|---|---|
  | 0 | Identity | Natural (likely) |
  | 1 | Mild, blue-leaning | Bright or Portrait (unresolved) |
  | 2 | Uniform +10% saturation | Bright or Portrait (unresolved) |
  | 3 | Blue / sky boost | **Landscape** |
  | 4 | Warm, vivid | **Vibrant** |
  | 5 | Desaturated | **Muted** |
  | 6 | Identity | **Monochrome** (colour doesn't matter) |

  So the internal order is probably Natural, Bright, Portrait, Landscape, Vibrant, Muted, Monochrome. The menu just lists Monochrome before Muted.
- **Cross Processing** is a second look engine: 8 recipes, each a matrix plus saturation, hue, contrast and sharpness plus R/G/B curves (see the tables note).

### What the hardware can express

The look is applied by the image pipeline hardware (setters at `0x105280FC…`). The adjustable parts are:
- the 3×3 colour matrix;
- per-channel tone curves;
- saturation and hue matrices;
- contrast;
- sharpness.

There's **no 3D LUT**. A Fuji-style simulation has to be approximated with a matrix plus curves. That covers most of Classic Chrome, Classic Neg, Eterna and Acros (with a filter matrix). It does **not** cover hue-selective tweaks, such as turning skin tones without moving reds, unless the saturation and hue tables (descriptor fields `[8]` and `[C]`) turn out to be per-hue. That's still open.

Grain would need a software pass over the finished image on the main CPU. The digital filters already do post-capture passes, so a grain effect could be modelled on one of them (Retro or Toy Camera, for example).

### Change levels, easiest first

1. **Retune an existing tone or Cross Processing preset** (data only):
   - Overwrite a look matrix (18 bytes) and its curves.
   - Muted (index 5) and Cross Processing are the safest targets, because nothing else depends on them.
2. **Rename it** (data only): rewrite the UI string, for example "Muted" → "Chrome", in each language block. Keep the same or a shorter length, or move the string and repoint it.
3. **Three named looks under Cross Processing:** rewrite the recipe-init block `0x1054B96E–0x1054BAE8` so Presets 1–3 hold film recipes with their own curves stored in free space.
4. **Add new Image Tone entries** (an 8th or 9th tone):
   - The menu code has to change: item count, value range, the stored setting, and the EXIF tone tag.
   - New C code compiled with Softune, hooked by repointing calls or vtables.
   - Feasible, but it's the first change that needs real reverse engineering of the menu framework (`ScreenControl`, the setting tables).

## 4. XPan (65:24): where it would go

### The key find: a 41-entry output-size table

`0x103D22FC` is `GetImageSize(this?, id, u16 *w, u16 *h)`, with its jump table at `0x105E76E0`. It covers four aspect families:

| IDs | Aspect | Sizes |
|---|---|---|
| 0 | 3:2 | 4672×3104 (the sensor's full read-out) |
| 1–10 | 3:2 | 4288×2848 (L), 3936×2624, 3456×2304, 3072×2048, 2592×1728, 2208×1472, 1728×1152, 1536×1024, 1344×896, 640×416 |
| 11–21 | 4:3 | 4096×3072 … 1152×864, 640×480 |
| 22–31 | 1:1 | 3104² … 640² |
| 32–40 | 16:9 | 4608×2592 … 1280×720, 640×352 |

It has 5 call sites, all reached through vtables:
- `0x103B6A70` (tagged `(Suppre)`);
- `0x103D2540`;
- `0x103D2704`;
- `0x103DF2DA`;
- `0x10467EF6`.

The 4:3, 1:1 and 16:9 families probably serve playback Cropping, Resize, in-camera RAW development (the menu has an "Aspect Ratio" item next to "Developing Single Image") and Movie (1280×720, 640×416).

So **the firmware already knows non-3:2 output sizes**. A 65:24 family is a new block of entries, for example:
- 4288×1584
- 3936×1456
- 3072×1136

All three are multiples of 16, which JPEG encoding needs.

### Routes, easiest first

1. **DNG crop tag.** Write `DefaultCropOrigin` and `DefaultCropSize` into DNG raws. Lightroom and Capture One open them already cropped to XPan, while the full frame stays recoverable. This needs the DNG writer (via `StoreImage`) and changes no image processing. Most robust.
2. **Playback Cropping or RAW development with an XPan ratio:**
   - Add a 65:24 family to the size table, plus a ratio option in that menu.
   - It's a post-shot step, but entirely in code paths that only run on demand, so it's low risk.
3. **Capture-time XPan JPEG:**
   - Add "XPan" to JPEG Recorded Pixels, or take over an existing option.
   - Then have capture (`CaptureProcess` / `StoreImage`) crop the frame and write the right EXIF dimensions and thumbnail.
   - This is what the camera would do natively. It's also the most code to trace, through the capture pipeline objects.
4. **Composing:** the optical viewfinder has no overlay, so frame lines can only appear in live view (`LiveViewService` / `ScreenControl`). The alternative is a physical mask in the viewfinder. The live-view overlay is a separate, later task.

## 5. Built-in factory and debug tools

These are useful for **safety** (backups, recovery) and for **testing**. All are triggered from files on the SD card.

### `MODSET.492`

Command lines in brackets; this is the community-known K-x debug-mode file. The parser is at `0x104C86E2` and compares lines exactly. Keywords include:
- `DEBUG_MODE EN/DIS`
- `OPEN_DEBUG_MENU`
- `SW_DEBUG_MENU EN/DIS`
- `SCRIPT_EN_MODE EN/DIS`
- `WRITE_CF_VNDR`
- `CPU_ROM_STORE`
- `DSP_ROM_STORE`
- `CPU_ADJ_CSV_WRITE`
- `DSP_ADJ_DAT_READ/WRITE`
- `CAM_LOG_DAT_READ`
- `CRE_RECOVERY_FW`
- `REGION_CODE n`
- `LENS_CPU_FIRMUP`
- and more, at strings `0x10602EB8–0x106031FC`.

The **Development Menus 1–5** (`0x104CA190`) include:
- "DSP/CPU ADJ DAT CAMERA ⇒ SD" (factory calibration backup);
- "CPU/DSP ROM DAT CAMERA ⇒ SD" (dumps the actual flash as `KB492CPU.BIN` / `KB492DSP.BIN`);
- "Create Recovery Firmware";
- EEPROM and lens-ROM read/write;
- media, memory and display tests.

**Only the CAMERA ⇒ SD entries are safe.** The SD ⇒ CAMERA, CLEAR, EDIT and FWUP entries can destroy calibration.

### `SYSPARAM.TXT`

Capture-pipeline debug switches, parsed near `0x103904BC`, for example:
- `STOREBAYER` / `STOREPREBAYER` / `STOREBAYERDARK` dump raw sensor frames;
- `DISABLENR` / `FORCENR`;
- `DISABLEDPC`;
- `SENSORREGn` and `AFEREGn`;
- `DA_TONE_FLAT`;
- `FORCE_FINE_SHARPNESS`;
- `DISABLE_LV_POWEROFF`.

None of them touches colour or tone tables.

### `AUTORUN.492`

A small BASIC-like factory test language. It runs when `SCRIPT_EN_MODE` is enabled; the engine is around `0x104C2B5E`. Its keywords:
- control flow: `END`, `EXIT`, `PAUSE`, `WAIT`, `GOTO`, `IFGOTO`, `GOSUB`, `IFGOSUB`, `RETURN`, `IF`, `ELSE`, `WHILE`, `INTERVAL`, `CYCLE`, `TIMERON`, `TIMEROFF`;
- screen and files: `PRINT`, `CLS`, `COLOR`, `ALLCLR`, `LANGUAGE`, `FILEOUT`, `FSEARCH`;
- `$` and `%` (perhaps variables or raw commands).

It's unknown whether it can read or write memory. If it can, it's a way to try changes in RAM without flashing.

## 6. Testing without the camera

| Level | What it tests | Effort | Value |
|---|---|---|---|
| **Look simulator** (Python) | Applies the firmware's own pipeline maths (base matrix × look matrix × saturation, then curves) to real K-x raw files | Small: the tables are already extracted | **Highest for film looks.** The colour work happens in hardware, so no CPU emulator would show it anyway |
| **Function-level FR emulator** | Runs single firmware functions, original against patched, with stubbed memory: size table, recipe init, menu handlers, new C code | Medium: an FR instruction interpreter. Simeon Pilgrim's Nikon emulator has a Fujitsu FR core for EXPEED, which is Milbeaut-family like the K-x | **High for code patches.** Catches wrong branches, bad pointers and stack bugs |
| **Full-system emulation** (boot to the menus) | UI and menu changes | Very large: Milbeaut timers, interrupts, LCD controller, card, and the `CPUCOM` link to the body CPU all need modelling. Nikon Hacker needed years for the D5100 | Low, and never covers real capture |
| **On camera, read-only** | Ground truth | Small (the user does it) | Must happen before any flashing: back up calibration, dump the ROM, make a recovery firmware |

## 7. Suggested order

1. **On the camera, read-only (you):**
   - Enable the debug menu with `MODSET.492`.
   - Back up DSP and CPU adjustment data and both ROM dumps to SD, and create the recovery firmware.
   - Diffing the ROM dump against the update file shows what the updater doesn't cover, and the recovery file shows how recovery works.
2. **Look simulator:** design the film looks on desktop from K-x raw files, using only what the hardware can do (matrix and curves).
3. **Function-level emulator:** start from the FR core of the Nikon tools or a small Python interpreter, and prove it on the two functions already matched.
4. **First flashed patch:** data only, retuning Muted or Cross Processing. Only after step 1 gives a recovery path.
5. **XPan:** the DNG crop tag first, then playback crop, then capture-time JPEG.


## Body-CPU firmware is in the update file (found 2026-11-05)

- **Location:** the decrypted update (`fw/kx103_dec.bin`, 11,010,048 bytes) ends with **512 KB of body-CPU firmware** at offset `0xA00000`, extracted to `fw/kx103_bodycpu.bin`.
- **Header:** "PENTAX K-x / Copyright (C) HOYA CORPORATION", then a block trailer `01EC01EC A55A5AA5`.
- **Code:** Fujitsu FR (the MB91F647, per a repair database), flash at `0x80000–0xFFFFF`.
  - Vectors are in the last 1 KB: reset `0x8CFDC`, default handler `0xCD35C`.
  - Reset sets SP to `0x3FFFC`, zeroes `.bss` at `0x34000` and copies `.data` from `0xFCAB4` to `0x3F338`.
- **What this changes:** the body CPU no longer needs dumping through debug mode, and both sides of the CPUCOM protocol can be read statically.
- The K-r service manual describes the factory install as one card-cover-open procedure that shows separate CPU and DSP versions.
- See `kx-bodycpu.md`.
