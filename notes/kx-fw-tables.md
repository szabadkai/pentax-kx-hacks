# Pentax K-x 1.03 firmware: image tables map

Source: `FWDC206B.BIN` (K-x v1.03). Decrypt it with `tools/kx_fw.py decrypt`, then dump these tables with `tools/kx_tables.py`.
Nothing here has been tested on a camera. Field meanings come from static analysis and the firmware's own debug-print labels.

## Basics

| Fact | Value |
|---|---|
| CPU | Fujitsu FR, big-endian. Disassemble with `objdump -b binary -m fr30 -EB --adjust-vma=0x10000000` (Homebrew binutils) |
| Load address | File offset 0 = `0x10000000`; code starts around `0x100F0000` |
| RAM (objects) | `0xC000xxxx` |
| Checksum | Big-endian u32 words of `0x000000–0x9FFFFF` sum to 0 |
| Floating point | Soft-float doubles (`0x408F4000` = 1000.0) via helpers at `0x10576348`, `0x105761B2`, `0x10576620` |

## Cross Processing: the film-look engine

A cross-process **recipe** is 0x18 bytes:

| Offset | Field (from the `---CrossProcessRecipet---` debug print at `0x1064C20C`) |
|---|---|
| +0 | Matrics (colour-matrix index) |
| +1 | Saturation |
| +2 | Hue |
| +3 | Hue (second axis; the debug print shows field +2 twice) |
| +4 | Contrast |
| +5 | Sharpness |
| +8 / +C / +10 | Pointers to R / G / B 8-bit tone curves |
| +14 | vtable `0x1064C1D4` |

Values run 0–8 with 4 as neutral (one recipe is all 4s), the same −4…+4 scale as Custom Image.

**Per-channel curves (u8 × 256).** These are the only three curves the recipes use, in different R/G/B orders:

| Name | Address | Shape |
|---|---|---|
| X | `0x1064BED4` | Strong S-curve: 0, 8, 29, 69, 125, 184, 224, 244, 255 |
| Y | `0x1064BFD4` | Faded highlights, peaks at 210: 0, 25, 68, 126, 170, 196, 208, 210, 208 |
| Z | `0x1064C0D4` | Lifted shadows, gentle: 0, 46, 86, 121, 155, 189, 219, 240, 255 |

**Code**

- `0x1054B7B2`: constructor. Zeroes 9 recipe slots (`obj+0x0C`, then `+0x24 … +0xCC` in 0x18 steps) and hard-codes 8 preset recipes with `ldi:8` immediates.
- `0x1054AE46`: `CrossProcess(obj, mode, out)`. It uses the jump table at `0x1064C280`:
  - **Mode 0, Random:** draws the six parameters with `rand() mod N`. It then picks an R/G/B curve order from the jump table at `0x1064C290`, indexed by the byte at `0xC0008CEC`.
  - **Modes 1, 2, 3:** use the fixed recipes at `obj+0x9C`, `+0xB4` and `+0xCC`.
  - Either way, the chosen recipe is copied into the output parameters: Matrix → `+0x3C`, Saturation → `+0x0C`, Hue → `+0x10`, Hue2 → `+0x78`, Contrast → `+0x08`, Sharpness → `+0x04`.
- The caller (the image pipeline) references it at `0x103C38BE`. The constructor is reached via `0x1054AE0E`, which is referenced at `0x103C381E` and `0x103C4A40`.

**Preset recipes** `[Mtx Sat Hue Hue2 Con Shp]` with curves in R, G, B order:

| Slot | Values | Curves | Used by |
|---|---|---|---|
| +0x24 | 5 4 4 8 1 2 | Z Y X | |
| +0x3C | 4 4 4 4 4 4 | Y X Z | |
| +0x54 | 0 4 4 4 4 3 | X Z Y | |
| +0x6C | 5 0 0 8 7 2 | X Z Y | |
| +0x84 | 3 7 7 5 8 3 | X Y Z | |
| +0x9C | 5 8 8 6 0 6 | X Y Z | mode 1 |
| +0xB4 | 5 4 4 8 1 2 | Z Y X | mode 2 |
| +0xCC | 5 5 2 5 3 3 | Z X Y | mode 3 |

## Colour matrices

Format: 3×3 signed 16-bit, big-endian, **8192 = 1.0**, every row summing to 8192. They're read straight from ROM through pointers, so editing them is a data-only change.

**How the "Matrics" index becomes a matrix**

1. The image setup function `0x103C360E` reads the tuning struct `+0x3C` (Cross Processing overwrites it from the recipe). It stores the value in RAM at `0xC00061DC`, which serves as a "settings changed" flag.
2. `0x103C411A` calls `0x103C41FE(index)` (jump table at `0x105E4B10`). That returns a RAM colour descriptor at `0xC0063824` + n·0x24, which goes into the colour object at `+0x20`.
3. Those descriptors are filled at boot by `0x104E869C`:
   - `[0]` is the base camera matrix.
   - `[4]` is the look matrix for that index.
   - `[8]` and `[C]` are RAM pointer tables for the saturation and hue matrices.
4. Colour setup `0x103C0DC0` combines `[0]`, `[4]`, the saturation and hue matrices, and BT.601 RGB↔YCbCr (`0x105E3290`) with the 3×3 multiply at `0x103C1180`. It writes the result into hardware registers through the setters at `0x105280FC…0x10528A5A`.

**Matrices by index** (diagonals shown as multiples of 1.0):

| Index | Address | Diagonal | Character |
|---|---|---|---|
| 0 (and ≥7) | `0x10621B5C` | 1, 1, 1 | Identity, neutral |
| 1 | `0x10621B6E` | 1.08, 1.07, 1.12 | Mild boost, mostly blue |
| 2 | `0x10621B80` | 1.10, 1.10, 1.10 | Uniform saturation +10% |
| 3 | `0x10621B92` | 1.10, 1.11, 1.23 | Strong blue / sky boost |
| 4 | `0x10621BA4` | 1.23, 1.21, 1.03 | Red / green push, warm and vivid |
| 5 | `0x10621BDA` | 0.71, 0.84, 0.83 | **Desaturated** (positive off-diagonals); same data as the start of the saturation ladder |
| 6 | `0x10621BB6` | 1, 1, 1 | Identity (perhaps Monochrome, where colour doesn't matter) |
| — | `0x10621BC8` | 1, 1, 1 | Identity, used only by unused descriptors `…800` / `…8FC` |

The index → Image Tone mapping is **not confirmed**. The menu lists 7 tones (Natural, Bright, Portrait, Landscape, Vibrant, Monochrome, Muted; UI strings at `0x1019ACA1`). That fits **0 = Natural, 3 = Landscape, 4 = Vibrant, 5 = Muted, 6 = Monochrome**, with 1 and 2 being Bright and Portrait in an unknown order. See [kx-fw-survey.md](kx-fw-survey.md). Cross Processing presets mostly use 5 (desaturated) and 3.

**Other matrices**

| Address | What |
|---|---|
| `0x10621B38` | Base camera RGB → output matrix (diagonal 1.54 / 1.46 / 1.33). The sensor's colour calibration; leave it alone |
| `0x10621B4A` | Identity alternative base |
| `0x10621BEC … 0x10621C7C` | **Saturation ladder**, 9 entries at stride 0x12, −4…+4 (diagonal ≈0.78× … 1.33×, identity at `…C34`) |
| `0x105E5C0C` | Second camera matrix, purpose unknown (another mode or light source?) |
| `0x105E32B4`, `0x105E5BFA` | Odd partial matrix (5857, 2334, 0 / 0, 8192, 0 / 0, 335, 7856), unknown |

**Why this matters for film looks:** a Fuji-style look is mostly a hue-specific colour matrix plus per-channel curves. Both are now located, and both can be changed with data-only patches. For example, replace look matrix 5 and curves X, Y and Z, then aim a Cross Processing preset at them.

## Other tables

| What | Address | Format | Notes |
|---|---|---|---|
| Retro filter curves | `0x106428AC`, `0x106429AC` | u16 × 128 | Referenced from the `(DigitalFilterRetro)` code |
| Retro filter curves | `0x10642BAC`, `0x10642CAC`, `0x10642DAC` | u8 × 256 | Tops out at 247 / 233 / 219 (faded whites) |
| HDR combine curves | `0x1064608C` + n·0x100, n = 0..6 | u8 × 256 | `(CombineHighDynamicRangeImage)` |
| Highlight roll-off | `0x1062D542` + n·0x2000, n = 0..8 | u16 × 4096, 12-bit | Picked at `0x103C4C02` from the max of 4 gains (likely WB). Not a user setting |
| Base gamma | `0x106292C2` | u16 × 4096, 0..8192 | 4 code references at `0x103C5086…` |
| 80-knot base curves | A `0x1062B2C2`, B `0x1062B362`, C `0x1062B402`, D `0x1062B4A2` | u16 × 80, 0..4095 | Chosen through a 26-entry pointer table at `0x105E5414` (`BBBBDDDDAAAACBDDDDAAAACCCC`). Possibly per image tone or per mode; not decoded |

The digital filters have their own code, tagged by name: Toy Camera, Retro, High Contrast, Extract Color, Soft Focus, Fish-eye, Cross, Monotone, Color, Custom, Miniature, Pastel, Water Color, Bubble, HDR and FreeRectRotation. To find a filter's code, search for its `(DigitalFilterXxx)` string and follow the `ldi:32` references to it.

## Patch plan for film looks (easiest first)

1. **Data only.** Replace curves X, Y and Z (768 bytes) with film-derived curves, then fix the checksum and re-encrypt. Every Cross Processing shot (Random and Presets) then uses the new curves. Lowest risk.
2. **Fixed recipes.** Rewrite the preset-init block `0x1054B96E–0x1054BAE8` (straight-line `stb` code, about 0x17A bytes) so modes 1–3 carry three chosen recipes. That gives three named film looks under Cross Processing → Preset 1/2/3.
3. **More curves.** Free space (0x00/0xFF padding regions) can hold extra curve sets, with the presets' +8/+C/+10 pointers aimed at them.
4. **Colour matrix (found).** Overwrite one look matrix (18 bytes each, see Colour matrices) with a film-style 3×3 that keeps rows summing to 8192. The safest target is one used only by Cross Processing presets. Any Image Tone that shares the index changes too, so confirm the index → tone mapping first.

XPan (65:24) hasn't been investigated yet. Start with `(StoreImage)`, the JPEG encoder size setup and `(LiveViewService)`.
