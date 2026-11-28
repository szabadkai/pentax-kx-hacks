# K-x rear LCD in the simulator: clears, glyph colours, palette, video layer (2026-11-06, agent "display")

Files: `~/pentax-kx-hacks/sim/...` is untouched. Work folder `$S/display/` with
`S=<scratch>`:
`src/KxGfx.java` (new), `diffs/KxDevices.diff`, `diffs/KxDisplay.diff` (against `base/r2`, they also apply to the live `src/` of 00:06),
`scn/*.scn` (scenarios with the new CRCs, `diffs/*.scn.diff`), `shots/before_*.png` / `shots/after_*.png`.

[C] = confirmed (ran it, or read the code). [G] = guess.

## 1. Leftover pixels: the 2D fill/copy engine at `0x40060100` was not modelled

- **What clears the screen [C]:** a fill/copy engine inside the image-processor block, registers `0x40060100…0x4006011C`.
  The driver is `0x10535036…0x105352DE`. Completion is the image processor's own: status `0x40060012` bit 4, enable `0x40060010` bit 4, FR 38.
  `KxDevices.ImageProcDone` already raised that completion after any register write, so the firmware ran on, but no pixels were written.
- **Not involved [C]:** the resizers (only `fmt=15/00` full-frame 640→960 jobs during the menus), the CPU, the system DMA.
  Nothing in `0x4010/12/14/16/17xxxx` is touched while the menus are drawn (I/O trace 270M–400M of `language_menu.scn`).
- **Register map:** field masks come from the accessor functions; the semantics come from the jobs seen.

  | Offset | Meaning |
  |---|---|
  | `+0x00` | Control. Bit 14 = start; the firmware clears it after completion. Bits 13/12/11: setters exist, always 0. Bits 10..8 = operation: **7 = fill**, **6 = copy**. Bits 7..0 = fill value |
  | `+0x02` | Two 5-bit fields (bits 12..8, 4..0), always `08/08`. Bits per pixel? [G] |
  | `+0x04`, `+0x08` | 32-bit, always `FF000000`. Byte-lane or colour mask? [G] |
  | `+0x0C` / `+0x0E` | Source / destination stride (mask `0x7FF0`) |
  | `+0x10` / `+0x12` | Width / height (mask `0x1FFF`) |
  | `+0x14` / `+0x18` | Source / destination address (physical, mask `0x3FFFFFFF`) |
  | `+0x1C` | Low byte + bit 15; written 0 before every job |

- **Jobs seen on every menu screen change:**
  - fill `7F` over the whole 640×480 UI buffer `0x0F378C00` (`7F` is the transparent palette index);
  - fill `98` over 640×364 from row 64 (the menu body);
  - three nested fills `A0` (192×48), `57` (188×44), `78` (184×40): the frame of the selected row;
  - fill `03` / `80` / `80` of a 640×480 4:2:0 frame at `0x0F308400` (black), then a copy of 640×720 (Y plus both chroma planes) into the video layer buffer;
  - at boot, fills of `7F` over both 960×480 OSD buffers.
- **Model:** `KxGfx.store()` does the fill or copy (8-bit) when the start bit is written, through a one-line hook in `ImageProcDone.w()`.
  Any other operation or unusual `+0x02/04/08` value prints `GFX … -> not modelled`. `-DgfxLog=false` silences the per-job lines.
- **Result [C]:** no leftovers on Language list → Initial Setting (French), or on any other change in the three scenarios.

## 2. Glyph colours: decoder control bit 7 = LUT enable

- **Font decoder (`0x40090000`) jobs during the menus [C]:** not fonts but compressed pre-rendered graphics: the language names, the title bar, the frames, the MENU/OK button icons.
  - About 150 decodes, 384 to 20480 bytes each, all from `0x0F9B2000` to `0x0F9D0600`.
  - They use a 9-category table and **control `0x29`**. The boot font load uses `0xA9`, and it is the only job that writes the LUT at `+0x100`.
- **Code [C]:** `0x10533824` sets control bit `0x80` from request byte `+0x22`. That is the same flag that makes `0x103F1B7A` write the LUT (`0x10533BB2` only returns `0x40090100`).
- **So bit `0x80` means "output `LUT[pred]`"; clear means "output pred".** The model always used the LUT left over from the font (`00 7F FF` + junk), so graphics pixels became junk colours.
  - Graphics in raw mode decode to pred values `00 / 5E / 98 / 7F / FF`: real palette indices plus the glyph codes.
  - Then the blitter (`0x101B97C0`: `7F` = skip, `FF` = text colour, else outline) produces white text with a black outline.
- **Fix:** `JpegDecDone.decode()` uses the LUT only when `ctrl & 0x80`. The log line now shows ctrl, LUT/raw and a histogram of pred values. `-DjdAlwaysLut=true` restores the old behaviour.

## 3. Palette: Y|Cb|Cr, full-range BT.601, no conversion in the firmware [C]

- **Writer:** `0x1053C3F4` writes one palette entry from a struct: `+1` → bit 27, `+4 & 7` → bits 26..24, `+8/+9/+A` → bits 23..0.
- **Loader:** `0x1039956E` fills that struct for all 256 indices from a pointer table at `0xC0008308`. Each entry is 5 bytes `{c0, c1, c2, flag, class}`; flag == 1 → bit 27; class 0/1/2 → alpha 7/3/0.
  The colour bytes are copied unchanged, so there is no RGB→YCbCr code to find; the table is already YCbCr.
- **ROM source table:** `0x10645B08`, 256 × 5 bytes. It matches every live entry checked (`78` = `5B BE 87`, `98` = `30 80 7F`, `A0` = `12 95 81`, …).
- **Order test** over all 256 entries:

  | Order | Entries out of RGB gamut by more than 8 |
  |---|---|
  | Y\|Cb\|Cr | 0 (worst excess 3) |
  | Y\|Cr\|Cb | 91 (worst excess 55) |

  Also `8F` = `4C 54 FF` is exactly full-range red and `14` = `E1 00 94` exactly yellow, in the Y|Cb|Cr order. Unused slots are red (`4E 56 FA`, flag 1).
- **Conclusion:** the existing `KxDisplay.ycc()` (full-range BT.601) with the default order is right. `-DlcdSwapCbCr` is wrong and is kept only for comparison.
- **The magenta title bar and red frames of the old shots were not palette problems.** They were junk indices from the decoder LUT bug.
- **Colours now on the menus:**

  | Index | Role | RGB |
  |---|---|---|
  | `98` | body background | (47, 49, 48), near black |
  | `00` | black | |
  | `FF` | text | white |
  | `5E` / `7C` | greys (title bar, "Settings complete" box) | |
  | `78` | selection fill | (101, 65, 201), blue-violet |
  | `57` | selection inner border | (149, 127, 200) |
  | `A0` | selection outer border | (19, 10, 55) |
  | `7F` | transparent (class 2) | |
  | `10` | half-transparent black (class 1) | |

- **[G]:** what bit 27 does (set on index 01, 02–0E, 13, 87, 8E, A4, E4–FE). I also have not checked that the highlight colour matches a real K-x; it is what the firmware programs.

## 4. Video layer [C for the addressing, G for the rest]

- **Layer setup (watched writes, `0x1053D680…0x1053E56A`):** video0 is 640 wide (`+0x14`, mask `0x7F8`) × 240 (`+0x16`).
  - Y at `+0x18`; Cb = Y + 640·480; Cr = Cb + 320·240. That is planar **4:2:0**: the plane spacing rules out 4:2:2.
  - Y stride `+0x24` = 1280 (every other line), C stride `+0x26` = 640.
  - With 240 output lines, the chroma row for output line y has to be about y. So the chroma stride is the step per output line *pair*: `(y>>1)·640/320 = y & ~1`.
  - `KxDisplay.compose()` already does exactly this (`(sy>>1)·stride1`), and horizontally `sx>>1`. TV out is the same with progressive strides 640/320.
  - Mode `+0x12` = `0x83`: setters exist for bit 7, bits 1..0 and others; no meanings found [G].
- **Test picture:** the "scene-guide JPEGs in the video planes at ~367M on the all-held boot" did not happen in r2 (with either the current `kx-stubs.txt` or a stub file without the GPIO lines).
  - At 367M the firmware fills a black frame at `0x0F308400` (`03/80/80`) and copies it into the video buffer with KxGfx. The JPEG codecs (`0x40030000`/`0x40150000`) are not used.
  - The older TV-out runs had `8E/6E` and `4E/3E` resizer jobs. They only scale that same (then empty) frame to 576×432, centred in the 640×480 TV video buffer (offset row 24, column 32, which the Resizer model gets right).
  - So no picture reaches the video layer before playback or live view work; nothing to compare yet.
- **Resizer `+0x2C/+0x2E` and the `0E/6E` TV-OSD job:** not reachable in the current boots, so not re-checked.

## CRC changes (all explained by sections 1 and 2)

| Scenario line | Old | New | Why |
|---|---|---|---|
| boot_initial_setting: region | 642C3612 | EDB5E435 | buffer now pre-filled with `7F`/`98`, graphics decoded raw |
| boot_initial_setting: lcd | FCB948BB | 30714CFA | same; plus the selection frame |
| language_menu: region (Initial Setting) | 642C3612 | EDB5E435 | |
| language_menu: list, English | 85DF9E76 | E8643A54 | white names, no brown boxes, frame on English |
| language_menu: Français (twice) | 9ACDED22 | EA6AC914 | |
| language_menu: Deutsch | 3FE44A59 | 6E459376 | |
| language_menu: Réglages initiaux | 9DF1CC31 | 23E23C70 | no Language-list leftovers |
| language_menu: Paris row | 5CF9A0CC | 89AEA1EB | |
| boot_hold_menu: region (Language menu) | 1C464A97 | 6F5A1FDF | `notes/kx-keys.md` still quotes the old value |
| boot_hold_menu: lcd after OK | 8BD70223 | 23E23C70 | the same French Initial Setting as language_menu |

- **The same screen now gives the same CRC by both routes:** the Language list is `E8643A54` both via MENU and via the hold-at-boot path; the French Initial Setting is `23E23C70` both ways.
- **Verified:**
  - all three updated scenarios PASS on the box (`boxrun.sh display`, PARALLEL 1) and on the Mac, with identical CRCs;
  - `KxSelfTest` passes 50/50;
  - `state/boot200_stock.kxs` (saved with the old model) plus MENU gives the same Initial Setting CRCs as a fresh boot.
- **The save-state is still worth re-saving.** Its video and OSD buffers hold zeros instead of the `03/80/80` and `7F` fills. A screen with transparent OSD areas would show (0,0,0) instead of (3,3,3) after loading it.
