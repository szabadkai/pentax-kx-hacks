# K-x 1.03 built-in bitmap fonts ("Font Decoder")

These are the menu fonts the `(Font Decoder)` library at `0x101B0000` unpacks at boot, using the hardware Huffman decoder at `0x40090000`.

- **Tool:** `tools/kx_font.py fw/kx103_main.bin out.png [font] [--raw out.bin]`.
- **Sheet:** `sim/out/font_sheet.png`, font 0. Final pixels: white fill, black outline, grey = transparent (7F). Glyphs 1–23 are the language names (日本語, Русский, 한국어, 中文…), then ASCII from space, then accented Latin.

## Font table: `0x1011E504`

Eight entries of 24 bytes each:

| Offset | Field |
|---|---|
| +0x00 | source pointer (compressed data) |
| +0x04 | output bytes |
| +0x08 | compressed bytes |
| +0x0C | table A pointer |
| +0x10 | table B pointer |
| +0x14 | u16 glyph count |

Shared by all entries:
- **Cell height:** byte `0x30` (48) at `0x1011CE28`.
- **Huffman tables:** first codes at `0x1011E4DE`, lengths at `0x1011E4F0`.

| # | Source | Output | Compressed | A | B | Glyphs |
|---|---|---|---|---|---|---|
| 0 | `0x10100008` | `0x34E00` | `0x8409` | `0x1011CEEE` | `0x1011CE2E` | 191 |
| 1 | `0x1085A5F0` | `0x1E180` | `0x4FC8` | `0x1011D03A` | `0x1011CFB0` | 137 |
| 2 | `0x1085E400` | `0x8A180` | `0x17D52` | `0x1011D2B5` | `0x1011D0C6` | 494 |
| 3 | `0x10873FD0` | `0xB9E80` | `0x2204C` | `0x1011D73F` | `0x1011D4A6` | 664 |
| 4 | `0x108954F0` | `0xB8C80` | `0x219C6` | `0x1011DC6F` | `0x1011D9DA` | 660 |
| 5 | `0x10105FFC` | `0x8C580` | `0x18822` | `0x1011E0FD` | `0x1011DF06` | 502 |
| 6 | `0x108B6BEC` | `0x210C0` | `0x58D4` | `0x1011E38E` | `0x1011E2F6` | 151 |
| 7 | `0x108BB3A8` | `0x10E00` | `0x2BC3` | `0x1011E483` | `0x1011E428` | 90 |

The multi-hundred-glyph fonts are probably the Japanese and other non-Latin sets. Fonts 0–6 all follow `output ≈ (sum(A) + 48) × 24`, as they should.

- **Table A:** the cell stride. Mostly `0x30` = 48 for font 0.
- **Table B:** the visible advance width (10–48).
- **Accessors:**
  - `0x101B8C06(font, glyph, flag)` returns A (flag = 1) or B (flag = 0).
  - `0x101B8E98` builds `off[i] = sum(A[0..i-1])`.
  - `0x101B8BCC` returns `off[g]`.

## Stage 1: zero-run expansion (software, `0x101B8CBC`)

- **Rule:** a byte b ≠ 0 is copied; the pair `00 k` writes k zero bytes.
- **Length:** it stops after `compressed` output bytes (0x8409 for font 0). The result goes to the decoder source buffer.

## Stage 2: JPEG-DC-style entropy decoder (hardware `0x40090000`)

**Register values the firmware writes for font 0:**

| Register | Value |
|---|---|
| `+0x02` (control) | `0xA9` (bits 0x01, 0x08, 0x20, 0x80) |
| `+0x04` (interrupt enable) | `0x8000` |
| `+0x08` / `+0x0A` | 0 |
| `+0x0C` | output length 0x34E00 |
| `+0x10` | source (physical) |
| `+0x14` | destination (physical) |
| `+0x58` | 0 |

- **Code table, per symbol k:** `+0x1A+2k` = code, 16-bit left-aligned (`0000 8000 C000 E000 E800 F000 F800 FC00 FE00`); `+0x38+2k` = length (`1 2 3 5 5 5 6 7 7`); unused entries 0. So the codes are `0, 10, 110, 11100, 11101, 11110, 111110, 1111110, 1111111`.
- **It is a JPEG-DC-style table.** When a request carries no table (request `+0x20 == 0`), the setup routine `0x103F1804` programs a built-in 13-entry table in the same per-symbol form: codes `11110 110 100 00 01 101 1110 111110 1111110 11111110 111111110 1111111110 1111111111` for symbols 0..12 (written `<<4` through `0x10533A94`). 13 symbols = categories 0..12, as for 12-bit JPEG DC/lossless data. The symbol index is the *category* (number of magnitude bits).
- **Output LUT:** `+0x100+v` (256 bytes, written by `0x103F1B7A` only when request `+0x22 != 0`). For the font, `+0x100..0x102` = `00 7F FF`; the rest is junk copied from a struct and never addressed.
- **Start/done:** start = `+0x02 |= 0x4000`. Done = `+0x06` bit 15 (write-1-to-clear), raised on FR 40 through source word `0x580` bit 13.

**Decode rule (verified):**
1. Read the source MSB-first. Symbol k = the entry whose code matches (for this canonical table: the largest k with 16-bit lookahead ≥ code[k]); consume `len[k]` bits.
2. Read k more bits e. `diff = e` if the top bit of e is 1, else `e − (2^k − 1)` (JPEG EXTEND). k = 0 → diff 0.
3. `pred += diff`. pred starts at 0 and is never reset: it carries across rows and glyphs (DPCM, predictor = previous output byte in stream order).
4. Write `LUT[pred & 0xFF]` to the destination. Stop after `+0x0C` output bytes.

**Evidence:**
- **Input consumed:** 216,576 outputs use exactly 33,801 of 33,801 stream bytes (the last byte partly).
- **Range:** pred stays in 0..2 for the whole font with no reset. Histogram: 1 (→7F) 159,511; 0 (→00) 31,092; 2 (→FF) 25,973. Only categories 0, 1, 2 occur.
- **Layout check:** with the layout below, every pixel beyond the visible width B is 7F (0 exceptions), and the sheet shows outlined text.

The earlier "range 1 has one extra bit" reading was a partial version of this: category 1 has one magnitude bit; category 2's two bits were being mis-parsed as extra codes, which made some rows look 47–51 symbols long and spill into the next row.

Which control bit selects DPCM + LUT output (vs. raw JPEG DC values) is not pinned down; `0xA9` is the only value seen for fonts.

## Glyph layout (decoded buffer)

- **Placement:** glyph g occupies `A[g] × 24` bytes starting at `off[g] × 24`.
- **Bitmap:** stride A[g] bytes, 24 rows; only the first B[g] columns are drawn (the rest is 7F). Not interlaced; the earlier "two fields" impression came from the bad parse.
- **Renderer** (`0x101B96DC`, one of four styles chosen by a switch at `0x101B969C`):
  - reads with stride A and height `0x30 >> 1` = 24;
  - draws each source row twice vertically (48-row cell), B pixels wide;
  - per byte: `0x7F` = skip (transparent), `0xFF` = text colour (object +0x10), anything else (here `0x00`) = colour 1 (the outline).
- The other three styles (`0x101B982A`, `0x101B993C`, `0x101B9A4A`) were not traced.
