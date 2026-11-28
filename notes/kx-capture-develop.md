# K-x capture, part 2: raw in SDRAM → JPEG (development path)

Agent "jpeg", 2026-11-06. Simulator baseline r2. Companion to `kx-capture-release.md` (shutter → raw in SDRAM, other agent).

Legend: **[C]** confirmed, either read in the code or seen running in the simulator. **[M]** modelled: a plausible choice, not known to match the hardware. **[G]** guessed from the code shape.

## 1. Summary

- **The development pipeline isn't `0x40060000`.** A raw frame is turned into YCbCr by two blocks [C]:
  - the **colour processor `0x40100000`**;
  - its **DMA/bander `0x40128000`**.

  The firmware drives them through a "YCC job":
  - message `0x600001`;
  - service method `0x103A7726`;
  - driver `0x103E83B2`;
  - ISR `0x103EC8CE`;
  - interrupt source `0x80000008`.

  The resulting planes go to the **JPEG codec `0x40030000`** (unit 0, the same block the Nikon emulator models for decode). A second codec at **`0x40150000`** (unit 1) has the same register layout.
- **What `0x40060000` does:** during boot it runs fill/blit jobs (`+0x100…+0x11C`), plus `+0x44…+0xBA` set-up from live view. Its `+0x200` group is used by the service at `0x103B2BFA`. None of this is on the develop path found here, so `ImageProcDone` stays as it is.
- **New models:** `KxImageProc` (YCC pipeline) and `KxJpeg` (JPEG encoder, both units), plus the test harness `KxDevelop`.
- **Verified end to end in the simulator [C]:**
  - The real PEF raw goes into SDRAM.
  - The **firmware's own** YCC driver programs the pipeline registers and starts the job.
  - The model writes YCbCr 4:2:2 planes, and the completion IRQ is taken and cleared by the firmware ISR.
  - The **firmware's own** JPEG driver loads the IJG-scaled quant tables and the Huffman tables and starts the encoder.
  - The model writes a 4288×2848 baseline JPEG to SDRAM, which decodes in ImageIO and `sips`.
  - Its completion IRQ is taken and cleared, and the boot then idles normally for 40 M more steps.
  - Runs are deterministic: the same byte count on the Mac with r1 and r2, and on the box.
- **Not exercised:** the firmware's image-tuning code that fills the colour and LUT registers, the EXIF/thumbnail assembly, and the FAT write. The harness stands in for the tuning code, using tables read from the emulated ROM (see §5). No capture path in the simulator reaches these functions yet; with the release agent's work they should run unchanged.

## 2. Call chain (static, [C] unless marked)

```
BackEnd develop task  0x101E4D3C → 0x103D507A (BackEndContractor, 2.3 KB)
   request object r10: state +0x838, info +0x284, job +0xEC0, …
   1. msg 0x608001 → mailbox *(svc+0x30)+8  (pre-processing; waits event 0x10000)   [G: Bayer/DPC stage]
   2. msg 0x600001, msg+0xC = request+0xEC0 (the YCC job)  → YCC service
YCC service 0x103A7726 (vtable 0x105E021C; checks msg+8 == 0x600001)
   job+0x80: WB → 0x103E8C4E(drv, (job+0x90)[0..3]) and 0x103E8B4A((job+0x90)[4..7])
   job+0x81: vcall *(svc+0x30) slot +0x28 (job+0x84, +0x88, +0x8C, +0xA0)          [G: image-tuning Write]
   loop: 0x103A79AC(svc, job) while svc+0x34 (banding passes)
         → 0x103E83B2(drv=svc+0x2C, svc+4, job)  start; wait flag svc+0x50; 0x103E8AF2 stop
   reply 0x600002 / 0x600001
JPEG service 0x103AE0B4 (vtable 0x105E0874) → 0x103AE51E → 0x103ED9DC (unit-0 encode start)
   second JPEG service 0x103AF2F4… → 0x103EF058 (unit 1)             [G: thumbnail / screennail]
Image tuning 0x103C360E (vtable 0x105E4A88; 12 instances with vptr 0x105E4A4C at 0x80624B5C+0x34·k)
   0x103C0DC0 colour → 0x40100400/402…/500…/520…/540…/560…6DC/B02…
   0x103C485C gamma  → 0x103C4CA4 builds LUT 0x4010C000, Cross Process D/E/F000, A000
   0x103C0690 (0x180…196), 0x103C09BC/6766/8200 (0xC00…), 0x103C0BEE (0x900), 0x103C15DE (0x800 + LUTs 3000/4000/5000),
   0x103C4422 (0x300), 0x103C45A0 (0x700)
```

- **EXIF builder [C location, not run]:** `0x10434000–0x10446000`.
  - `0x10435626` and `0x104422AC` reference "Exif\0\0".
  - The template at `0x105EE3F0` holds "R98", "0100", "0221", "Exif", then the Pentax makernote header "AOC\0" and "MMII".
  - Make "PENTAX" is at `0x105D54DC`.
  - "PrintIM" is at `0x104445F4`.
- **DCIM path builder [C location, not run]:** `0x10426000–0x10428600`. It uses templates at `0x105EC508…0x105EC5D0`, for example `" :\DCIM\        \        .   "`.
- **Debug dump names:** `C:\Main.jpg`, `C:\Sub.jpg`, `C:\Thumb.jpg` (`0x103DE5F8`). So the camera produces three JPEG products per shot: main, sub (screennail) and thumbnail.

## 3. Register maps

### 3.1 DMA/bander `0x40128000` (driver `0x103E83B2`; offsets are relative to `0x40128000`)

| Reg | Value written (from the job struct) | Meaning |
|---|---|---|
| `+0x002` | enable, mask `0x1F01`. Set through `0x103EB4FE(src 0x80000008)`: `0x300` if out1 is on, `0xC00` if out2 is on | IRQ enable [C] |
| `+0x004` | | IRQ status, W1C, mask `0x1F01` [C]. ISR `0x103EC8CE` |
| `+0x008` | bit 0 / 8 / 9: the result of `0x103E98B2(address)` for input, out1 and out2 | address-space flags [G] |
| `+0x010` | `(r5<<16>>8) & 0x300` | ? |
| `+0x100` | bits 5..4 = job+0x04 (index 0..3 → 0/0x10/0x20/0x30, default 0x20); **bit 14 = start**, written last | input control [C] |
| `+0x102` | bits 15..14 = job+0x00 (0→0, 1→0x8000, 2→0xC000, 3→0x4000), bit 0 = job+0x1A<1, bits 1..3 cleared | input format [C bits; meaning G] |
| `+0x104` | job+0x0C | input address (physical) [C] |
| `+0x108` | bits 2..0 = job+0x10, bits 10..8 = 0 | ? |
| `+0x10A` | job+0x12 & 0x7FF0 | input stride in bytes [C] |
| `+0x10C` | `(n<<12)\|(r<<6)` with width = job+0x14: n = number of 1024-px blocks, r = ceil(rest/64); if rest = 0, n−1 and r = 0 | input width [C formula] |
| `+0x10E` | 0x14 | margin lines [G] |
| `+0x110` | (job+0x18 + 0x14) & 0x1FFF | input height + margin [C] |
| `+0x202` | `(job+0x1C)` → bit 8, `(job+0x34)` → bit 9, job+0x20 → bits 1..0 (0→2, 1→1, 2→0), job+0x38 → bits 5..4, plus `0x10529F62/F8A` fields | output enables/formats [C bits] |
| `+0x200` | 1 | output DMA start [C] |
| `+0x204/208/20C` | job+0x24/28/2C | out1 Y/Cb/Cr (physical) [C] |
| `+0x210`, `+0x216` | job+0x30 & 0x3FE0, job+0x32 | out1 Y and C stride [C] |
| `+0x212`, `+0x214` | `(blocks<<13)\|(ppb&0x780)`, `rest&0x7E0`. ppb = 0x400 without the H resizer, otherwise computed from tap table job+0x58 | out1 width [C formula] |
| `+0x224/228/22C`, `+0x230/236`, `+0x232/234` | job+0x3C/40/44, +0x48/+0x4A, … | out2 (resized copy) [C] |
| `+0x302` | job+0x1B ≠ 0 | ? |
| `+0x304/308/30C` | job+0x74/78/7C | third output (addresses) [C] |
| `+0x320…+0x32A` | from `0x103E8C9A`/`0x103E8CDE` | ? |

### 3.2 Colour processor `0x40100000`

| Reg | Meaning |
|---|---|
| `+0x000` | `0x40` = run (driver writes it before the DMA start) [C] |
| `+0x002` | `0x300` for bayer input (job+0x08 = 0), `0x200` otherwise (YCbCr in?) [C value, G meaning] |
| `+0x100…+0x126` | read only: statistics? [G] |
| `+0x140/+0x144/+0x146/+0x142` | 11-bit values from (job+0x90)[0..3] = **WB gains R, Gr, Gb, B** [G order; 0x100 = 1.0 M] |
| `+0x180…+0x196` | demosaic? set by `0x103C0690` [G] |
| `+0x240…+0x248` | 0, then 0xFFF ×4 (clip levels?) [C values] |
| `+0x400` | 0x100 (matrix on) [C] |
| `+0x402…+0x412` | **3×3 colour matrix, signed 12 bit, 1.0 = 0x100** [C mask/scale, see below]. Value = base × look × saturation × hue (8192 scale) × gain/8192, with diagonals re-derived so each row sums to 2·gain. Gain = `{0x40,0x5B,0x80,0xB5,0x100}`[tuning+0x26] × (ctx+0x21A4) × (tuning+0x24), an exposure/ISO gain (`0x103C0E8E`) |
| `+0x500…+0x510` | 3×3, 9 bit (`0x10527CFE`) [C mask, G meaning] |
| `+0x520…+0x54C` | 4×4 × 12 bit, 4 packed words [C] |
| `+0x560…+0x6DC` | **12 identical blocks of (9 × 14-bit + 6 × 12-bit)**, written with the same data on K-x 1.03. Looks like a per-hue-sector colour correction, unused by stock tones [G]. Interesting for film looks |
| `+0x700…+0x706`, `+0x800…+0x80E` (+ LUTs `0x40103000/4000/5000`), `+0x900…+0x90A`, `+0xC00…+0xC06`, `+0x300…+0x306` | other tuning blocks [C writers, meaning unknown] |
| `+0xA00…+0xA06` | gamma block control (0xFFF ×3) [C] |
| `+0xB02…+0xB12` | **RGB→YCbCr 3×3, signed 9 bit, 1/256**. Loaded first with BT.601 `0x105E3290` = (77 150 29 / −43 −85 128 / 128 −107 −21), then overwritten by `0x103C1406`'s result [C] |
| `+0xD00…+0xD20`, `+0xF00…+0xF20` | out2 H/V resize: enable bit 15, 16 taps × 9 bit (job+0x4C…0x5C, +0x60…0x70) [C] |
| `+0xE00`, `+0x1000/+0x1200` | `0x8000 \| 0x101/0x122` [C values] |
| `0x4010A000` | 4096 × u16; the firmware's default is 0x800 everywhere [C] [meaning unknown, not modelled] |
| `0x4010C000` | **tone LUT 4096 × u8, 12-bit linear → 8 bit.** The firmware's flat path writes `i>>4` (`0x103C4CD6`); otherwise `0x103C4CA4` builds it from the tone tables [C] |
| `0x4010D000/E000/F000` | **per-channel R/G/B LUTs 4096 × u8**. Cross Processing writes `curveRGB[C000[i]]`, with curves from `0x1054B6A8` (`0x103C4B46`) [C] |

### 3.3 JPEG codec `0x40030000` / `0x40150000`

| Reg | Meaning |
|---|---|
| `+0x00` | mode: bits 2..0 sampling code (job+0x28 = 1 → 1, else 2; index→value identity, table `0x10648238`), bit 3 and bit 7 set by encode, bit 4 only by decode paths, bit 5 = job+0x2C [C] |
| `+0x01` | core start (1) [C] |
| `+0x05/06` | job+0x16 [C] (restart interval? G) |
| `+0x07/08`, `+0x09/0A` | height, width (divided by job+0x25 when job+0x24 is set: scaled decode) [C] |
| `+0x0B…0D` | 24-bit byte count, read by `0x103EED68` [C] |
| `+0x0E` / `+0x0F` | core IRQ enable / status (write 0 clears) [C] |
| `+0x100/140/180/1C0` | quant tables 0–3, 64 bytes, **natural order**. `0x103EE4B0` writes table 0 = `0x105E9888` and table 1 = `0x105E98C8` (the standard Annex K tables) scaled IJG-style by quality (job+0x20 is quality × 100: <5000 → 500000/q, else 200−2q/100), clamped 1..255 [C] |
| `+0x200/210/220/230` | DC-lum bits / values, AC-lum bits / values (standard tables, unit 0 values copied from `0x105E9936`) [C] |
| `+0x300/310/320/330` | the same for chroma (`0x105E9A06`) [C] |
| `+0x400` | bit 14 = power/clock (polls bit 15 = ready), bit 12 = enable [C] |
| `+0x402` | high byte enable (mask 0xBD00), low byte status (mask 0xBD, W1C). Source `0x80000020` [C] |
| `+0x404` | command (decode: 0x8000 header, 0x2000 transfer, 0x800 cancel) [C, Nikon] |
| `+0x40A` | bit 15 = soft reset pulse [C] |
| `+0xF00` | bit 14 = DMA run, bits 5..4 = scale code, bits 9..8 = job+0x28, bit 0 [C] |
| `+0xF02`, `+0xF08` | Y and C line width (C = Y/2) [C] |
| `+0xF04/F06` | width, height [C] |
| `+0xF10/F14/F18` | Y/Cb/Cr plane addresses [C] |
| `+0xF20` | bit 14 = second DMA run [C] |
| `+0xF24` | bitstream buffer in 512-byte pages (≤ 0x7FFFF) [C] |
| `+0xF28` | bitstream address [C] |
| `+0xFF4/FF6` | DMA IRQ enable / status (mask 0xF000, W1C). Source `0x80000021` [C] |

Encode-job parameter struct (`0x103ED9DC` r6): +0 Y, +4 Cb, +8 Cr, +0xC bitstream, +0x10 Y line width, +0x12 W, +0x14 H, +0x16 → regs 5/6, +0x18 buffer bytes, +0x20 quality×100, +0x24/+0x25 scale, +0x28 sampling select, +0x2C → mode bit 5.

### 3.4 Interrupts [C]

- **Source IDs:** `0x80000001+k`. The table at `0x105E95E4` maps each to its block. The ones used here: 0x08 = `0x40128002`, 0x20/21/22 = JPEG0 `0x402`/`0xFF4`/`0x0E`, 0x23/24 = JPEG1.
- **Aggregator dispatcher `0x103ED296`:** bits of the source word go to these block ISRs:

  | Bit | Block |
  |---|---|
  | 8 | `0x4012` YCC |
  | 9 | JPEG0 |
  | 10 | JPEG1 |
  | 11/12 | resizers |
  | 13 | `0x4009` |
  | 14 | `0x400D` |
  | 17 | TV |
  | 18 | LCD |
  | 19 | `0x4016` |
  | 20 | `0x400B` |
  | 21 | `0x400C` |
  | 22 | `0x400A` |
  | 24/25 | `0x103ED276`/`0x103ED266` |

- **Lines:** the models raise their bits on line 0 (FR 40, word `0x580`). The firmware took them there.

## 4. The models

- **`KxImageProc`** (`0x40128000` page). The job runs when `0x40128100` gets bit 14. The completion IRQ follows after `-DipJobDelay` (50 k).
  - **Input:** bayer read from `+0x104` with the `+0x10A` stride. Width comes from `+0x10C`, height from `+0x110 − +0x10E`. Container depth is inferred from stride/width: 16-bit big-endian, 12-bit packed or 8-bit [M].
  - **WB:** `+0x140…146` gains (0x100 = 1.0) [M].
  - **Demosaic:** bilinear [M].
  - **Colour matrix:** `+0x402…` at 1/256 [C scale].
  - **Tone:** per-channel LUTs D/E/F000 if non-zero, else C000 [C tables]. If all are empty, a gamma of 2.2 [M].
  - **YCbCr:** RGB→YCbCr with `+0xB02…` (BT.601 if empty) [C].
  - **Output:** 4:2:2 (C stride < Y stride) with horizontal chroma averaging [M], written to out1. Out2 is a box-scaled copy [M].
  - **Bayer phase:** **BGGR**, checked against the camera's own JPEG embedded in the PEF; `-DipCfa=` overrides it. With RGGB, the door renders blue instead of brown.
  - **Unmodelled blocks:** `0x500`, the hue sectors, A000, sharpening, NR and resize taps are logged when they're programmed.
- **`KxJpeg`** (pages `0x4003`, `0x4015`). An encode runs when `+0x01 = 1` is written with mode bit 4 clear.
  - **Encoder:** a baseline sequential JPEG written as a complete stream (SOI, DQT, SOF0, DHT, SOS, EOI) [M]. `-DjpegScanOnly=true` writes only the entropy-coded data. It uses the programmed quant tables (natural order) and Huffman tables, so firmware quality settings act on it [C data path]. Sampling code 1 → 4:2:2, 2 → 4:2:0 [M].
  - **Completion:** after `-DjpegEncDelay` (20 k), all enabled status bits are set and aggregator bit 9 or 10 is raised. The byte count goes to `+0x0B…0D` and `+0xF2C`.
  - **Unit 0 sharing:** unit 0 also owns the Nikon FrJpegCodec listener. KxBoot's Lenient no longer sends `0x40030xxx` to the proxy; `KxJpeg` forwards every access to the Nikon model while it isn't encoding, so playback decode keeps working.
  - **Why the hook was needed:** non-read-only listeners are prepended, so the earliest one wins loads; the proxy would otherwise override the encoder's status registers. This caused an interrupt storm in the first version.
- **`KxDevelop`** (harness, `-DdevTest=STEP`).
  - **Raw:** `-DdevRaw=file.PEF` is decoded in Java (Pentax Huffman, as in dcraw's `pentax_load_raw`; black from makernote 0x200, WB from 0x201). It is written to `0xC8000000` as 16-bit big-endian. With no PEF, a synthetic colour-bar mosaic is used instead.
  - **Firmware calls:** the first time the idle task enters `0x100FA9F4` after STEP, all registers are saved. The harness then calls `0x103E83B2(fake drv, scratch, job)` and later `0x103ED9DC(fake drv, scratch, params)`, with the return address set to `0x10700000`. When execution reaches that address, the registers are restored.
  - **Fake objects:** zero-filled objects at `0xCE000000`. Semaphore id 0 makes `wai_sem` return E_ID instead of blocking.
  - **Output:** `OUT/dev_IMGP0001.JPG`, plus `jpeg0_enc01_*.jpg` and `ipu_out1_*.png`.
  - **Options:** `-DdevTone=0..6` (look matrix), `-DdevXp=1..3` (Cross Process preset curves read from ROM), `-DdevGamma=srgb|flat|rom`, `-DdevWb=R,B`, `-DdevQuality=9500`, `-DdevStop=false`.
  - **Speed:** with r2, `-DloadState=~/pentax-kx-hacks/sim/state/boot200_stock.kxs -DdevTest=1` gives a finished JPEG in about 1 s of emulation.

## 5. Parameter flow: firmware table → register → pixels

| Firmware data | Firmware code | Hardware | In the model |
|---|---|---|---|
| Base camera matrix `0x10621B38`, look matrices `0x10621B5C…`, saturation ladder `0x10621BEC…` | `0x103C0DC0` (combines them with `0x103C1180`) | `0x40100402…` (1.0 = 0x100) | applied [C path; the harness computes base × look itself] |
| Tone tables (80-knot curves `0x1062B2C2…` via `0x105E5414`, gamma `0x106252C2…0x106292C2`, roll-off `0x1062D542+n·0x2000`) | `0x103C4CA4`, `0x103C4BD6` | LUT `0x4010C000` (12→8 bit), `0x4010A000` | C000 applied. The harness's C000 is an sRGB stand-in, because `0x103C4CA4`'s output was never produced in the simulator |
| Cross Process curves X/Y/Z `0x1064BED4/BFD4/C0D4` and recipes | `0x1054AE46`, `0x103C4B46` | LUTs `0x4010D000/E000/F000` | applied. The harness reads the curves from emulated ROM, so **patching them in the firmware image changes the JPEG** [C, see §6] |
| BT.601 `0x105E3290` | `0x103C0DC0` | `0x40100B02…` | applied |
| WB gains (job+0x90) | `0x103E8C4E` | `0x40100140…146` | applied (the harness uses the PEF's WB) |
| JPEG quality (job+0x20), Annex K tables `0x105E9888/98C8/9936/9A06` | `0x103EE4B0` | `0x40030100…0x330` | used directly by the encoder [C] |

## 6. What ran (Mac, r1 and r2; box r1)

- **Development harness output** (`ref/raw/RAW_PENTAX_KX.PEF`, 4352×2868):
  - IPU job #1: 4288×2848, about 0.3 s;
  - firmware JPEG driver: quality 95.00, q0[0] = 2;
  - 2.05 MB JPEG (Natural), 2.66 MB (Cross Process 1).
- **Comparison sheet:** the camera's own embedded JPEG next to the simulator's renders. It shows:
  - Natural: close to the camera's tungsten rendering, slightly flatter;
  - look matrix 4: more saturated;
  - Cross Process preset 1: green/yellow shift;
  - curve X inverted in a **simulator-only** patched image (`0x1064BED4`): the red channel becomes a negative.
- **Regressions:**
  - With `-DdevStop=false` the firmware idles normally after the test.
  - A normal r2 boot (300 M, with save at 150 M) still reaches the idle loop at 39.5 MIPS.
  - The box MENU boot runs to the instruction limit (300 M) without errors.
  - Box compile OK for both r1 and r2.

## 7. Still open

1. **The real capture path.** When the release agent's raw arrives, check which job+0x00/+0x08 the BackEnd uses (raw format code), the raw container format, the CFA offset, and whether the `0x608001` pre-stage (Bayer/DPC, blocks `0x400D`/`0x4016`/`0x400A`–`C`) runs first. Those blocks are still completion-less: no interrupt model.
2. **Image tuning isn't run** in any simulated path yet (`0x103C360E` never executed during boot). Its LUT and matrix outputs, and the meaning of A000, `0x500`, the 12 hue sectors, and C000 versus D/E/F000 when Cross Processing is off, need a live-view or capture run.
3. **JPEG stream format:** whether the hardware writes the markers itself, and how the firmware combines its EXIF APP1 (`0x10434000…`) with the codec output. Look at what is written at `F28−k` before the encode starts.
4. **Sampling code 1/2 → 4:2:2/4:2:0 is a guess.** So is the chroma siting.
5. **Thumbnail/screennail:** unit 1 (`0x103EF058`) and out2 resizing. The 160×120 thumbnail size is in the PEF's IFD1.
6. **File write:** StoreImage and the DCIM path builder (`0x10426000…`) via KxSd. Not exercised.
7. **UI routes tried and failed:** playback and in-camera RAW development. With a card holding `DCIM/100PENTX/IMGP0001.PEF`, the firmware mounts it and reads the folder (sectors 4067/4068), but the Playback key (CpuSwitch b2.5) did nothing. That was on the r1 build, both with and without the `0x5A3` stub; probably the never-set-up camera state. The r2 scenario API may get further: Initial Setting first, then Playback, then the palette (▼), then RAW development. `fat32.py` (below) makes such cards.

## Files

- Sources:
  - `KxImageProc.java`, `KxJpeg.java`, `KxDevelop.java`;
  - KxBoot hooks: `KxBoot.r2.diff` (r2) and `KxBoot.diff` (r1).

  All in the agent's scratch folder (see the final report).
- `tools/fat32.py IMG ls|put|get`: a minimal FAT32 (MBR) file tool for SD images.

---

# Firmware tuning, thumbnail and card write (agent "tune", 2026-11-06, baseline r3)

The legend is the same as above: **[C]** confirmed (ran it or read it), **[M]** modelled, **[G]** guessed. Sources: `KxTune.java`, `KxStore.java` (new) and hooks in `KxDevelop.java` and `KxBoot.java` (diffs against `base/r3`). They are in `<scratch>/tune/deliver/`.

## T1. Summary

- **The firmware now decides the look [C].** With `-DdevTest`, the default is `-DdevTuning=fw`. The harness no longer writes the matrix, LUT or YCbCr registers. The firmware's own code does that:
  1. The harness writes the camera settings into the **request object's settings store**.
  2. `0x103DCEE2` derives the tuning struct from it.
  3. `0x103C360E` programs `0x40100000`.

  This chain is the same one BackEndContractor runs before message `0x600001`. `-DdevTuning=harness` gives the old stand-in, and still produces the 2,052,303-byte Natural JPEG of §6.
- **All seven Image Tones render and differ as expected [C].** The contact sheet is `<scratch>/tune/deliver/contact_tones.png`. Monochrome comes out exactly grey: the three matrix rows are equal and mean chroma is 0.00.
- **A patched firmware table changes the JPEG [C].** A new Muted look matrix at `0x10621BDA`, built with `kx_patch.py`, changes the programmed matrix and the image. This only works with `-Dfw=PATCHED -DloadStateKeepRom=true`. With `-Dfw=` alone, the snapshot's ROM pages win and the output is byte-identical to stock [C].
- **The file is written to the card by the firmware's own FAT layer [C].** `DCIM/100PENTX/IMGP0001.JPG` is created through the firmware's mkdir/open/write/close, on top of KxSd. `fat32.py` reads the file back byte-identical to the assembled one, and `sips` reads Make, Model, date and the 160×120 thumbnail.
  - **Thumbnail:** encoded by the firmware's unit-1 driver `0x103EF058` on codec `0x40150000`.
  - **Exif header and file layout:** assembled by the **harness** [M]. The firmware's Exif composer was **not** run.
- **The `0x608001` pre-stage is not on this path.** The harness enters below BackEndContractor, so it isn't modelled here. It is still open for the release agent.

## T2. Real call chain and objects (from the boot RAM)

All of these objects exist after boot [C, found in the 200M RAM]:

| Object | Address | How to recognise it |
|---|---|---|
| YCC service | `0xC060E15C` | vptr `0x105E021C`; its +0x30 is the tuning object |
| Image tuning object | `0xC0624B28` | vptr `0x105E4A5C`, slot +0x28 = `0x103C360E`. The 12 objects at `0xC0624B5C+0x34k` are its stage members |
| BackEnd request | `0xC0607E88` | +0x4164 vptr `0x105E825C`; constructor `0x103D72B4`, destructor `0x103D9308` |
| YCC job | request+0xEE8 | Pointers are set by the constructor: +0x84 = T = req+0x1AF8; +0x88 = req+0x1B98; +0x8C = req+0x1EBC (shooting info: WB u16[4] at +0, roll-off flag +0x14, …); +0x90 = req+0x4064 (WB gains [0..3], black levels [4..7]); +0x98 = req+0xF8C; +0xA0 = req+0x1A68 |
| StoreImage service | `0xC060CAF0` | vtable `0x105E0C38`, handler `0x103B3E8E`, messages `0x800001…0x800008`. Its +0x324 is the image-file writer (vtable `0x105EFD38`, proxies to `0x1044E…`); its +0x328 is the **file-system object** `0xC0644A54` (vtable `0x1064E34C`) |

BackEndContractor `0x103D507A` runs this sequence for one shot:

```
0x103DCEE2(req, 0, 1)                 fills from the settings store:
     req+0x4064[0..3] = 0x100, 0x103DFBBC, 0x103DFE10,
     0x103DFEA4 = tuning struct T (req+0x1AF8), 0x103E0342
0x103DCF80(req, wbFlag, tuneFlag, x)  copies geometry and addresses into the YCC job;
     job+0x80 = WB on, job+0x81 = tuning on
msg 0x608001 (job req+0xEC0)          pre-stage
msg 0x600001 (job req+0xEE8)          YCC service 0x103A7726:
     job+0x81: tune->vslot+0x28 = 0x103C360E(tune, job+0x84, job+0x88, job+0x8C, [sp] job+0xA0)
     job+0x80: 0x103E8B4A(drv, {0, (job+0x90)[4..7]...})  -> 0x40100100+8k, negated, 11 bit = black offsets [G]
               0x103E8C4E(drv, (job+0x90)[0..3])           -> 0x40100140, 144, 146, 142 = WB R, Gr, Gb, B [C order of writes]
     0x103A79AC loop -> 0x103E83B2 (driver)
```

**Settings store** (`req+0x284+0x178`; in the camera, `0x103D390E` copies it from the shooting message) [C accessors `0x10378784…0x10378806`]:

| Store field | Accessor | Goes to |
|---|---|---|
| byte +0x9C+k (image-tone parameters) | `0x103787C6(store, k)` | k = 0 → T+0x3C (tone index); 1 → T+0x0C (saturation, or filter for Monochrome); 2 → T+0x10 (hue, or toning for Monochrome); 3 → T+0x08 (contrast); 4 → T+0x04 (sharpness); 5 → T+0x78; 6 → T+0x6A (==1); 7 → T+0x84 (==1); 8 → T+0x7C; 9 → T+0x80. The scale is 0..8 with 4 neutral |
| byte +0xB2+id (settings) | `0x10378806(store, id)` | 0x50 → T+0; 0x64 → T+0x1C; 0x0B → T+0x20; 0x40 → T+0x70; 0x12B → T+0x85; **0x9E → T+0x94 = Cross Processing** (0 off, 1 random, 2..4 = preset 1..3 through jump table `0x105E4AAC`); 0xAD, 0x3F, 0x149, 0x14D, 0x4E, 0x12A (other) |
| u16 +0x80+8a+2b | `0x10378794(store, a, b)` | WB gains |
| u16 +0x98 | `0x103787BA` | T+0x98 |

**What a stock boot state leaves in the request store:** all zeros. The request has never seen a shooting message. KxTune therefore writes the tone parameters itself: tone `-DdevTone`, and 4 for every scale parameter.

## T3. What the firmware programmed (`0x103C360E`, about 422 k instructions) [C]

The table shows the matrix `0x40100402…` (1/256, rows sum to 256). WB is from the PEF, and the other parameters are neutral (4).

| Tone (index) | Matrix | Mean chroma of the JPEG |
|---|---|---|
| 0 Natural | 393 −113 −24 / −33 373 −84 / 7 −91 340 (identical to the old harness's base × look 0) | 44.5 |
| 1 Bright | 424 −130 −38 / −39 403 −108 / 0 −134 390 | 51.0 |
| 2 Portrait | 433 −138 −39 / −56 420 −108 / −10 −112 378 | 51.1 |
| 3 Landscape | 435 −142 −37 / −52 422 −114 / −22 −153 431 | 51.7 |
| 4 Vibrant | 488 −191 −41 / −50 471 −165 / −5 −88 349 | 50.3 |
| 5 Muted | 272 −21 5 / −20 296 −20 / 1 −13 268 | 32.8 |
| 6 Monochrome | 321 −65 0 (all three rows the same) | **0.00** |
| 5 Muted, patched ROM | 639 −311 −72 / −79 467 −132 / −96 −223 575 | 58.1 |

Notes on the table:
- **The index → tone order** (0 Natural, 1 Bright, 2 Portrait, 3 Landscape, 4 Vibrant, 5 Muted, 6 Monochrome) is consistent with the data. Monochrome is confirmed at index 6 and Muted at 5. The order of 1 and 2 is still [G].
- **The tone LUT is the same for all seven tones** at contrast 4: `0x4010C000` = 0, 118, 162, 189, 210, 225, 237, 246, 255 at i = 0, 512, …, 4095. It is built by `0x103C485C`/`0x103C4CA4` from the contrast parameter (T+0x08). Tone-specific curves, if any, come from T+0x18/T+0x14/T+0x78 (index into `0x105E5414`) [G].

**What each parameter does to the registers** (register dumps of `0x40100000+64 KB` diffed against neutral) [C]:

| Parameter | Effect |
|---|---|
| Saturation 0 / 8 | Matrix only: Natural goes to 300 −22 −22 / … and to 529 −246 −27 / … |
| Hue 0 / 8 | Rotates the chroma rows of RGB→YCbCr `0x40100B08…B12` only. Neutral: −43 −85 128 / 128 −107 −21. The Y row is unchanged |
| Contrast 0 / 8 | `0x4010C000` only: 0, 118, 151, 175, 194, 210, 225, 240, 255 versus 0, 118, 183, 213, 229, 239, 246, 250, 255 |
| Sharpness 0 / 8 | Only the two u16 tables at `0x40105000` and `0x40105800`: a sharpening gain or coring curve, ramp 0,1,2,… scaled. At 0 they are zero. **Not modelled** in KxImageProc |
| Tone parameter 8 ("key"?) 0 / 8 | No register change |
| Monochrome + parameter 1 = 8 (filter) + 2 = 8 (toning) | Matrix rows 270 323 −337 (channel-mixer filter); YCbCr chroma rows change; `0x40100C02` = `0xD820` |
| Cross Processing preset 1/2/3 | Matrix (look 5 or 0 × recipe saturation), `0x4010C000` (recipe contrast), and per-channel `0x4010D000/E000/F000` = curve[C000[i]] with curves X/Y/Z in the recipe's order. For example preset 1: D000 0, 140, 201, …, 255; E000 0, 178, 201, 208, 210, …; F000 0, 164, 200, … |
| WB | `0x40100140/142/144/146` = R / B / Gr / Gb, written by the firmware setter (array order R, Gr, Gb, B) |

**Other blocks programmed with the same values for every tone:**
- `0x180`: 0502 0000 000B 041F
- `0x300`: 0880 0808 0FFF 4004
- `0x500`: 77 150 29 / … (a second RGB→Y matrix: luma for sharpening?)
- `0x560`: 0400 …
- `0x700`: 307F 0010 0004
- `0x800`: 8008 0E00 0200
- `0x900`: 0008 ×4
- `0xA00`: 0800 0FFF 0FFF 0FFF
- `0xC00`: 8800 0000 8800 0301
- `0x4010A000`: 0x800 everywhere

## T4. Patch test (the core test for firmware work) [C]

- **Patch file:** `<scratch>/tune/deliver/muted_tealorange.patch`. It writes `10621BDA hex 3333F333F99AFCCD2666FCCDF666F6663334`: rows (1.6 −0.4 −0.2 / −0.1 1.2 −0.1 / −0.3 −0.3 1.6), each summing to 8192.
- **Build:** `python3 -I tools/kx_patch.py apply fw/kx103_main.bin OUT.bin PATCH`. This sets spare word `107FFFF0` to `2D3DD2BF`.
- **Run:** `-DdevTest=1 -DdevTone=5 -Dfw=OUT.bin -DloadStateKeepRom=true`. The firmware's matrix becomes 639 −311 −72 / −79 467 −132 / −96 −223 575, and the JPEG changes: 2,621,852 bytes instead of 2,236,684, and chroma 58 instead of 33.
- **Without `-DloadStateKeepRom=true`, a patch has no effect after `-DloadState`:** the output is byte-identical to stock.

## T5. Card write [C], and what is still modelled

**Setup.** A snapshot booted **with** a card is needed: `boot200_stock.kxs` has no card, so its FS drive table is empty. Make one with:

```
-DsdImage=COPY -DsaveState=boot200_card.kxs -DsaveAt=200000000
```

This takes about 11 s on the Mac. It needs the current tree (with KxGfx). Load it again with `-DsdImage=` pointing at a fresh copy of the same `card.img`: the image file itself is not part of the state.

**Firmware FS calls** (from the idle task, with the injected-call mechanism):

| Call | Effect / return |
|---|---|
| `0x10551E5A`(fs, "C:\DCIM") | returns 1. It is mkdir: driver slot +0x50, as used by DCF code `0x10422D5C` [G name, C effect: the folder appears] |
| `0x10551E5A`(fs, "C:\DCIM\100PENTX") | returns 1 |
| `0x10551AF2` open(fs, "C:\DCIM\100PENTX\IMGP0001.JPG", mode 0, &h) | h = `805DD8CC` |
| `0x10551CA4` write(fs, h, `0xC8000000`, 2,425,380) | returns 1, about 19.4 M instructions |
| `0x10551BAA` close(fs, h) | returns 1 |

SD traffic for this: directory sectors 4068/4077, FAT 33/2050 (both copies), FSInfo 2, data 4078 ×4737.

Other driver vtable slots (`0x1064E050`): +0x20 open, +0x28 close, +0x30 read, +0x38 write, +0x40 seek, +0x48/+0x58/+0x68/+0x70 path operations (remove/rmdir/rename/stat, not identified) [G].

**File layout:**

| Part | Size | Made by |
|---|---|---|
| SOI | 2 bytes | harness [M] |
| APP1 "Exif" | 7,801 bytes | harness [M]: TIFF MM; IFD0 Make "PENTAX" (ROM `0x105D54DC`), Model "PENTAX K-x" (ROM `0x10000098`), Orientation, DateTime (`-DrtcTime`), YCbCrPositioning, ExifIFD (ExifVersion "0221" from template `0x105EE3F0+8`, DateTimeOriginal, PixelX/Y); IFD1 = JPEG thumbnail |
| Unit-0 stream without its SOI | rest of the file | KxJpeg (DQT/SOF/DHT/SOS/scan/EOI) |

**Thumbnail:**
- The harness box-scales the main planes to 160×120 letterbox [M].
- The firmware's unit-1 driver `0x103EF058` [C] encodes it at quality 90.00. The parameter block is the same as `0x103ED9DC`'s; the fake driver has +0x0C as the HAL pointer and +0x14 as the semaphore.
- **The unit-1 driver loads only the quant tables.** The Huffman registers `+0x200…+0x330` stay empty, so KxJpeg falls back to the standard tables. The firmware probably loads unit-1 Huffman tables once at initialisation, or through `0x103EF5A2` [G].

## T6. Still open

1. **The firmware Exif composer** (`0x10434000–0x10446000`, a C++ library). `0x1043E340`, `0x1043F200` and `0x10444FC0` return the template pieces, and `0x10435626` is an Exif *reader* that checks FFD8 FFE1 "Exif". The composer's input is the StoreImage/BackEnd shot data; it wasn't reached. Next step: drive StoreImage (`0x800001…`, handler `0x103B3E8E`) with a real request, or wait for the release agent's shot to reach it.
2. **How the codec output is joined to the header.** It isn't known yet whether the hardware emits markers.
   - The JPEG service `0x103AE51E` passes the bitstream address unchanged (msg+0xC → params+0xC).
   - It runs a rate-control loop: quality starts at 9500; after each encode it reads the byte count (`0x103EE2F8`) and re-encodes against target msg+0x28 (×110/100, ×90/100).
   - No code builds DQT/SOF/DHT markers. A search for marker immediates found nothing on the store path. That suggests [G] the hardware writes a complete JFIF-less stream (SOI…EOI) and the composer inserts APP1 after SOI, which is what KxStore does.
   - KxJpeg is unchanged.
3. **Unmodelled tuning blocks:** sharpening (`0x40105000/5800` tables), `0x500`, `0x560` sectors, `0x700/800/900/C00`, and `0xC02` (Monochrome toning?). KxImageProc models matrix, WB, LUTs and YCbCr, so hue, saturation, contrast, tone and Cross Processing show in the JPEG, but **sharpness does not**.
4. **Tone parameters 5, 7, 8, 9** and the **settings ids** other than `0x9E`: their meanings are guessed. Parameter 8 showed no register effect.
5. **The `0x608001` pre-stage:** not entered or modelled here.
6. **WB input:** the gains come from the PEF makernote, which is harness input. In the camera they come from req+0x1FE…/0x20C… (AWB), copied by `0x103DCF80`.

---

# AWB: scene statistics for a still capture (agent "awb", 2026-11-06, baseline r8)

Tags as above: **[C]** ran it or read the code, **[M]** modelled, **[G]** guessed. Files: `<scratch>/awb/deliver/` (`src/KxStats.java` new; `diffs/KxSensor.r8.diff`, `diffs/KxImageProc.r8.diff`, `diffs/capture-test.sh.diff`; `scenarios/capture/wb_daylight.scn`, `shoot_one.scn`; `shots/`).

## A1. Summary

- **Cause [C].** The firmware's AWB works on a 32×32 block table that the **AE/AWB integrator `0x40000000`** writes through **write DMA `0x4000D000` ch 0** during the readout, and on the **OB integrator `0x40003000`**. Neither was modelled: the tables were never written (counts 0, so every block was skipped) and OB read 0. The AWB then fell back to **`1EE/104/104/179`**, which is exactly the **Daylight preset** (shown below). Blocks `0x400A–0x400D`, `0x4014`, `0x4016` are **not** involved: they are read once at boot and never touched in a capture.
- **Model:** `KxStats` computes both from the frame `KxSensor` just wrote to SDRAM (hook at the end of `KxSensor.fill`). The firmware's own code then computes the black level, the AWB gains and the black offsets of the YCC job. `KxImageProc` now applies the black offsets the firmware programs (`0x40100100…`), which it ignored before.
- **Result [C]:** the DNG (shot in AWB by a real K-x, tungsten) gets, at a matching scene brightness, gains **within 1 % of the camera's own AWB**; the orange cast is gone. Presets (Daylight via the menu) still give fixed gains, identical for any raw.

## A2. Where the AWB input comes from [C]

| Stage | Code | What |
|---|---|---|
| Set-up before the exposure (332.9 M) | `0x105324FE…0x10532858` | `0x40000010/12` grid origin 0x4C/0x0A (sensor coords = the sensor-DMA window, so frame (0,0)); `+0x14/16` block 88 × 134 px; `+0x18` = 0x2020 (32 rows × 32 cols); `+0x1A/1C/1E` and `+0x0A` luma weights 77/75/75/29; `+0x20..23` upper limits 0xFF, `+0x24..27` lower 0; `+0xC8..CE` offsets 0, `+0xD4..DA` gains 0x100; `+0x1E0..1FC` other (not decoded). OB window `0x40003000…0E` = (500, 4323, 1900, 14 / 76, 39, 2868, 10) |
| | `0x10531644/4E` | `0x4000D068` = `0x0BE7CC00` (luma table), `0x4000D06C` = `0x0BE80C00` (colour table) |
| Readout (340.05 M) | `0x10531F70…0x10532070` | `0x40000002` = 0x1000 → 0x1845 (run), `0x4000D040` = 0x1000 |
| Frame done (342.05 M) | `0x103F9DE2` (via `0x103F0938` getters `0x10532B56…`) | OB: `0x40003018/1C/20/24` sums, `…28/2C/30/34` excluded counts; avg×16 = sum·16 / (N − excl), N = cfg+0x110 · cfg+0x112 / 4, cfg = `*(0x80600944+0x3AC)` = `0x806009B4` → 14 × 1900 / 4 = **6650** (the same numbers written to `0x40003006`/`0x40003004`). Result to ShootingInfo +0x64 (R, Gr, Gb, B), copied to req+0xB04 |
| CaptureProcess (344.96 M) | `0x103DA9C6` | req+0x1EC… = OB×16 − req+0x226…; req+0x1DC… = round(/16), ≤ 0x1FF = **black** |
| BackEnd (345.42 M) | `0x103DCEE2` → `0x103DFBBC` | fills the stats-reader parameters at req+0x1A18 (= `0x805DB16C`): +4/+6 cols/rows, +0xC..+0x12 black R/Gr/Gb/B (req+0x1DC… when req+0x3C = 0), +0x14..+0x20 gains 0x2000, +0x24/+0x28 table addresses, +0x44/+0x46 block size; req+0x4064[4..7] = the same black for the YCC job |
| Pre-stage `0x608001` | `0x103B9BDC` → **`0x103B8A5E`** | reads the tables (below) into six u16[32×32] arrays at `0xCF21A800…` (Y, R, Gr, Gb, B, count) after black subtraction, ×gain/8192, clip 0xFFF |
| | `0x103C6698` → **`0x104E16B2`** (AWB object `0x80618FBC`, vtable `0x105E54F0`, ROM tables `0x10616E2C`/`0x106172E8` [G: AWB tuning]) | per-block `0x104E3A92` ×1024, then `0x104E5880`, `0x104E66F2`, `0x104E5B44/5D1C/6078` …; result in req+0x4064[0..3] (written before `0x103DCF38`, exact writer not traced) |
| YCC job `0x600001` | `0x103E8C4E`, `0x103E8B4A` | WB to `0x40100140…`, black (−v & 0x7FF) to `0x40100100/102/104/106` (R, B, Gr, Gb; 5 entries per channel at +8·e, only e = 0 filled) |

**Table layout read by `0x103B8A5E` [C]** (hardware maximum 64 × 64, parameter +8 = 0x40,0x40):
- luma `D068 + (row·64 + col)·4`: u32 sum over the block's 2×2 quads, divided by w·h/4 = 2948;
- colour `D06C + (row·64 + col)·16 + 4c`, c = R, Gr, Gb, B: u32 sums over the counted quads (order from the black/weight usage: +0xC·77, (+0xE + +0x10)·75, +0x12·29);
- count `D06C + 0x10000 + (row·64 + col)·4`: low 16 bits = counted quads; 0 → the block's outputs are 0.
- An alternative path (parameter +2 ≠ 0, req+0x3C) subtracts a second table (+0x2C) scaled by +0x34; not used for a normal still.

## A3. The model (`KxStats`) [M unless marked]

- Unpacks the 12-bit frame from SDRAM (≈ 80 ms), then:
  - **OB:** per-channel mean of the frame's 12 rightmost columns (OB in the K-x PEF; `KxSensor` sets them to the pedestal for a DNG, and now to 64 for the synthetic chart), sums = mean × N with N = `0x40003004`·`0x40003006`/4, excluded counts 0. `0x40003038…3E` stay 0. The real OB window geometry is not decoded.
  - **Integrator:** grid from the registers above, quads BGGR (Gr = R row, Gb = B row), offset/gain from `+0xC8/+0xD4`, quad luma = Σ w·v >> 8, a quad counts when every channel is in [lo·16, hi·16+15] (with the firmware's 0x00/0xFF: always). Only the 32×32 used entries are written.
- Options: `-Dstats=false` (old behaviour), `-DstatsLog=true` (per-block dump), `-DobQuads=N`. `-DipBlack=false` makes `KxImageProc` ignore the black offsets.
- No save-state impact: results go to memory, the class is stateless.

## A4. Firmware-computed versus modelled

- **Firmware-computed [C]:** black level 0x30 = 48 (from the modelled OB sums), `0x40100100…106` = 0x7D0 (−48), the AWB gains `0x40100140…`, the per-block arrays, the daylight preset gains.
- **Modelled [M]:** the integrator/OB sums themselves (formulas above), the OB window, the black-before-WB order in `KxImageProc`.
- **Not scene-driven:** exposure. The `43` Ae values still come from the script or `KxRelease` (`-DshootBv`). The Y table is read only after the exposure (pre-stage), so it cannot set that shot's exposure; whether it feeds anything else (D-Range, flash) was not traced.

## A5. Results (register values printed as R/Gr/Gb/B, 0x100 = 1.0) [C]

| Run | Before | After |
|---|---|---|
| PEF, scripted release (`capture-test.sh`, `43 38 28 30` = Bv 6) | `1EE/104/104/179` (R 1.93, B 1.47) | **`17A/104/104/211`** (R 1.48, B 2.07), black 0 → 48 |
| DNG, scripted release (Bv 6) | `1EE/104/104/179` | **`169/104/104/238`** (R 1.41, B 2.22) |
| DNG, `shoot` with `-DshootBv=2` (ISO 200, 1/21 s) | | **`149/104/104/313`**: R/G 1.262, B/G 3.008. The camera's own AWB (AsShotNeutral, makernote 0x201): **1.261 / 3.000** |
| DNG, `shoot` with `-DshootBv=10` | | `1CC/104/104/18B` (daylight-like) |
| Daylight preset via the menu (`wb_daylight.scn`), PEF and DNG | | `1EE/104/104/179` for both: fixed gains, no AWB |
| Synthetic chart (flat grey) | | `1EE/104/104/179`, black 64 |

- **The firmware's AWB uses the scene brightness from the `43` message [C by experiment]:** at Bv 10 it hardly corrects, at Bv 2 it corrects tungsten fully. The scripted release uses Bv 6 for every raw, so tungsten scenes get only partial correction there. The DNG was shot at about Bv 0 (1/20 s, f/5.6, ISO 2000).
- **The PEF is not an AWB reference.** Its makernote 0x0019 WhiteBalance is **5 = Manual**, gains R 1.734 / B 1.108, and the camera's own JPEG is deliberately warm/orange. With AWB the simulator now renders it more neutral, so the gains move *away* from the as-shot R/B, not towards them. The DNG (0x0019 = 0, Auto) is the right check, and it matches.
- Mean RGB of the outputs (`shots/awb_before_after.png`): DNG camera preview R/G 1.27 B/G 0.77; sim before 1.56 / 0.26 (orange); after at Bv 6 1.32 / 0.39; after at Bv 2 **1.29 / 0.73**.

## A6. Sizes and regressions [C]

- **`capture-test.sh`: 7,091,103 → 7,118,656 B.** The new WB (more blue gain) and the black subtraction make the main stream **7,391,454 B, larger than the firmware's 7,055,872 B bitstream buffer**. `KxJpeg` truncates silently, so the file is capped: there is a grey band at the bottom of the main image. Even with `-DipBlack=false` the stream is 7,156,192 B. This is the KxJpeg overflow from §S.7 (play agent's file, not touched). The expected size is updated in the copy of `capture-test.sh`. The scenario size checks are lower bounds and unchanged.
- `capture-suite.sh` (Mac, my build): **PASS**. shoot_three 3 × 7,118,656 B; configured_mono 4,268,112 B (was 4,037,811), **chroma 0.00**; snap_shoot2 PASS.
- Dev harness (`-DloadState=boot200_stock.kxs -DdevTest=1 -DdevRaw=PEF`): 2,417,579 B, cksum 1271165837, **byte-identical** to base r8 (black registers stay 0 there).
- DNG capture 4,845,177 → 5,356,211 B. Chart capture 914,922 B (box stock was 904,047).
- Box: compile OK (`boxrun.sh awb … build`). Box scenarios not run.

## A7. Open

1. **AE is still scripted.** For realistic AWB on dim scenes, `KxRelease` should derive Bv from the raw (or the file's EXIF), or the body's AE should be modelled.
2. **`shoot` at ISO 1600 (`-DshootBv=0 -DshootIso=1600`), and a scripted `43 22 28 4A`, never reach development:** the frame arrives (stats written), then the camera idles. This is probably a high-ISO path (NR?) waiting on something unmodelled. Not investigated.
3. **KxJpeg buffer overflow** now hits every stock PEF capture (grey band). It needs the overflow status or the quality loop in KxJpeg.
4. OB window decoding, `0x40003038…3E`, `0x400001E0…1FC`, the limits' exact compare, the `0x4000E` blocks (status read at frame end, 0).
5. The AWB algorithm internals (`0x104E16B2` tree, tables `0x10616E2C`/`0x106172E8`) are not reverse-engineered. Only its input and output are confirmed.

---

# JPEG buffer full and playback decode (agent "play", 2026-11-06, baseline r7)

Legend as above: **[C]** confirmed (ran it, or read the code), **[L]** likely, **[M]** modelled, **[G]** guessed. Files: `~/pentax-kx-hacks/agents/play/`, with `src/` (full tree; KxDevelop/KxPef/KxSensor/KxLj92 there are the dng agent's r8 copies, untouched), `diffs/KxJpeg.r7.diff`, `diffs/KxScenario.r7.diff`, the scenario diffs, `scenarios/`, `shots/`, and `tools/jpginfo.py` (marker/Exif/thumbnail dump).

## P1. Summary

- **The real capture encodes everything on unit 1 (`0x40150000`, driver `0x103EF058`)** [C]: two 1/8-scale trial encodes, the 4288×2848 main image, two 1/8 trials and the 640×480 screennail, then the 160×120 thumbnail tries. Unit 0 is used by playback for decode.
- **Buffer full is reported by `0xFF6` bit 13, not by the done bit** [C, code]. The firmware then reports size 0 and re-encodes at quality − 2.00. KxJpeg now does this. The thumbnail gets its EOI, the main image no longer gets a grey band, and the stock file is now **4,978,940 B** (see P3 for why).
- **Playback now shows the picture** [C, screenshots]. The rejection had nothing to do with the file. KxJpeg treated the playback header-parse job (mode `0x88`) as a broken encode and raised every enabled core bit, error bit 2 included. The Nikon codec listener also shadowed the size/mode registers, so the decode request came out with 0×0 and sampling 0, which validator `0x103AEE64` rejects (code 0xF). KxJpeg now models the header-parse job and the decode job itself.

## P2. Encode completion as the driver reads it [C, code + runs]

| Source (ISR) | Bit | Handler action (unit 0 `0x103ED6CC`, unit 1 `0x103EEF92`) | Listener (`0x103AE050` / `0x103AF0B0`) |
|---|---|---|---|
| `0x80000020` / `…23`: `0x402` low byte & enable | bit 7 | encode (drv+0x34 = 0): read count `+0x0B..0D` (`0x1052F478` / `0x1052FE44`), post `0xE00001` / `0x02060001` | svc+0x24 / svc+0x2C = count |
| `0x80000021` / `…24`: `0xFF6` & `0xFF4` & 0xF000 | bit 13 | stop the codec (`+0x01 = 0x80`, `+0x40A` pulse), post `0xE00002` (value 0xC) / `0x02060002` (value 0) | **size = 0** |

- **What the encode enables:** `0xFF4` = 0x2000 and `0x402` = 0x80. Bit 13 is therefore the only DMA event during an encode, and its consumer turns it into "size 0". So it is the bitstream-buffer-full event [L for the name; C for the effect].
- **The r7 model set bit 13 on every encode.** Both events were posted, and the done event that followed overwrote the 0. That is why the truncation was silent.
- **Service loop (unit 1 `0x103AF2F4`, unit 0 `0x103AE51E`)** [C]:
  1. Trial encodes: size × 4 if W > 640, then compared with target msg+0x28 ×110/100 and ×90/100; quality goes ±1.00, up to 100 tries.
  2. Final encode.
  3. While size == 0 or size ≥ buffer (msg+0x18): quality −2.00 (minimum 1.00), re-encode, at most 50 times.
- **Trial encodes are scaled by the DMA** [C regs]: `+0xF00` bits 5..4 = 3, `F04×F06` = the full frame, core `+0x09/+0x07` = 1/8 of it.
  - r7 encoded the top-left 536×356 crop instead. KxJpeg now box-decimates the whole frame [M filter].
  - `F20` bit 1 is set on all trials and the first thumbnail tries (maybe "count only, no output") [G, not modelled].
- **Restart interval** [C]: `+0x05/06` = 4 for the main image and 0 for the screennail and thumbnail. That is exactly the DRI 4 of the camera's own full-size JPEG in the PEF (4:2:2, 23851 RST). KxJpeg now writes DRI plus RSTn.
- **File splice** [C layout, L meaning]: the firmware's APP1 length runs to 2 bytes past the start of the codec stream, so the codec's own SOI ends up inside the APP1 tail. That fits a hardware stream that starts with SOI (the open question in T6.2).

## P3. Sizes after the fix (Mac, PEF scene, `-DrtcTime`) [C]

| Case | r7 | now | Why |
|---|---|---|---|
| Stock capture (`capture-test.sh`, `shoot_three`) | 7,091,103 | **4,978,940** | See the three effects below |
| Configured Monochrome | 4,037,811 | 4,117,140 | Same effects |
| Configured, Cross Processing Preset 3 (`cp3_play.scn`) | **7,118,624**, grey band, no EOI | **5,251,278**, EOI, no band | Same effects |
| CP3 with `-DjpegScale=false` (old crop trials) | n/a | 2,526,036 | Main 7.18 MB > buffer → BUFFER FULL → re-encoded one step lower |
| Box, synthetic chart | 904,047 | 1,093,935 | Same effects |

The three effects:
1. **Thumbnail:** q2 gives 12.6 KB > 8192. It is now re-encoded until it fits: 6,676 B with EOI.
2. **Restart markers:** RST adds about 2 % to the main stream.
3. **Quality choice:** the trial measures the whole frame, so the firmware chooses a quality one step lower on the main image.

The thumbnail trial tries also see "0" on overflow and raise quality. That is firmware behaviour; on the camera the hardware's output is smaller, so it rarely overflows.

## P4. Playback chain [C, probes/trace from a post-shot snapshot]

```
PLAY → per image 0x1046DA26
  0x104666A8 header check: msg 0xC00004 → JPEG service 0x103AE0B4 case 0x103AE38E
        → driver 0x103EDE9A (drv+0x34 = 2) → reply 0xC00007: status = svc+0x28, +0x14 W, +0x16 H, +0x18 sampling
  W/H compare, 0x10468100(…, 2) format check
  0x104665FA decode: msg 0xC00002 → validator 0x103AEE64 (sampling 1: W%16, H%8; 2: W%16, H%16; else 0xF;
        W, H ≤ 0x2000; size ≤ 0xFED260) → driver → 0xE00003 (+0x10 & 0xF = error code, 0 = OK)
```

The order is: screennail (from the file at offset 0x3000, buffer `C9023C00`) header and decode, then thumbnail header, then the whole file is read, then the main header and decode.

**Header job:**
- Programming: mode `0x88`, `+0x12 = 2`, `F28`/`F24` = input, `F20 = 0x4000`, `F00` bit 0, output planes 0; enables `0x402` 0x81, `0xFF4` 0x4000, core `0x0E` 0xCC.
- Result: core bit 3. The handler reads `+0x07/08` (H), `+0x09/0A` (W) and mode bits 2..0 (sampling code, identity table `0x10648248`), then posts `0xE00005`.

**Decode job:**
- Programming: mode `0x89`, `F00 = 0x4000` (output DMA), `F10/F14/F18` = Y/Cb/Cr, `F02 = W`, `F08 = W/2`, `F04/F06 = W/H`; core enable 0xE0.
- Result: `0x402` bit 7 plus core bit 6 → `0xE00003`.
- Output format: the Cb buffer is only W/2 × H/2 (screennail Y `C9027000`, Cb `C9072000`, Cr `C9084C00`), so the output is 4:2:0 [L].
- The main image is decoded at full size (4288×2848, Y stride 4288) into `C9027000`. The firmware then resizes it for the LCD.

**Error bits** [C handler]: core bit 2 (header job) and core bit 5 / `0xFF6` bit 14 (decode job), all → `0xE00004`. Which bit the hardware raises for which error is [G].

**Not the cause** [C]: the truncated thumbnail, the missing DRI, and the makernote. The r7-encoder CP3 file (truncated thumbnail and main, no RST) plays back fine with the new decode model, grey band included (`shots/cp3_compare.png`).

**The Nikon FrJpegCodec is no longer wired in** [C]:
- It decodes on `+0x404` commands 0x8000/0x2000, which the K-x never issues (only 0x800 at power-up).
- Its register view also broke the driver's read-modify-writes of `F00`/`F20`.
- It never printed or decoded anything in the r7 runs.
- `-DjpegNikon=true` restores it.

## P5. KxJpeg options and the new scenario command

| Option | Default | Off restores |
|---|---|---|
| `-DjpegOverflow` | true | the old silent truncation |
| `-DjpegRst` | true | no DRI/RST |
| `-DjpegScale` | true | top-left crop for scaled encodes |
| `-DjpegDecode` | true | — (header/decode model) |
| `-DjpegNikon` | false | — (`true` forwards to the Nikon codec, r7 behaviour) |
| `-DjpegTrace` | false | — (`true` logs every register access with pc and step) |

All three "old" switches together (`-DjpegOverflow=false -DjpegRst=false -DjpegScale=false`) reproduce the film-sim 7,118,624 B file.

**Scenario command:** `expect-decoded [WxH]` passes when the decode model has finished a full decode (of that size).

## P6. Regression [C]

| Run | Where | Result |
|---|---|---|
| `scenarios/capture-test.sh` (my copy: sim assets, `KXBUILD`, expected size 4,978,940) | Mac | PASS |
| `scenarios/capture-suite.sh ~/pentax-kx-hacks/agents/play/build/kx` (now also `playback.scn` and `cp3_play.scn`; about 1:45) | Mac | CAPTURE SUITE PASS |
| `boxrun.sh play`: `shoot_three` + `playback` | Box (compiles there; synthetic chart) | Both PASS; decodes 640×480 and 4288×2848 |
| Dev harness `-DdevTest=1 -DdevXp=3` | Mac | Unchanged, 2,698,271 B. Its buffer is 12 MB, so no overflow is possible there |

## P7. Still open

1. **`F20` bit 1 on trial encodes**, and the `F00` bits 7..6 and bit 0 seen on decode jobs (`0x40C1` in one run, `0x4000` in another): meaning unknown.
2. **Decode error mapping and the `+0x10` code values** [G]. Scaled decode (`F00` bits 5..4 on a decode job) is implemented but was not exercised; playback zoom, the index view and the thumbnail decode were not tested.
3. **Encoder efficiency against the hardware:** our thumbnail needs about 6 tries where the camera probably needs 1. Unit-1 Huffman registers stay empty, so the standard tables are used.
4. **`configured_mono.scn` presses PLAY 30M after the shot and stays on the status screen** (pre-existing). `cp3_play.scn` waits 60M and enters playback.
5. **LCD playback colours are more saturated and yellow than a host decode of the same file:** display/resizer model, not checked.
