# K-x simulator: boot harness

This runs the real Pentax K-x 1.03 firmware on the Nikon Hacker FR emulator ([`../ext/nikon-firmware-tools`](../ext/nikon-firmware-tools), BSD-style licences). It's headless for now: no screen yet. The plan is in [../notes/kx-simulator-plan.md](../notes/kx-simulator-plan.md).

## Running it

```
./run.sh [million-instructions]            # e.g. ./run.sh 300
./run.sh path/to/main.bin [million-instructions] [stubs-file]
```

- With no firmware argument, it uses `../fw/kx103_main.bin`. On first use it creates that file by decrypting `~/Downloads/KX_E103M/FWDC206B.BIN` (override with `FW_SRC=…`). `fw/` holds Pentax's code, so keep it out of anything shared.
- The first run compiles the Nikon emulator into `build/nhemu`, which takes about a minute. It needs Homebrew `openjdk@17`.
- Speed is roughly 4–10 million instructions per second. 300 M instructions is about 4.5 s of camera time and takes 30–40 s to run.
- Output goes to the terminal. Redirect it to a file (`> run.log`), because the I/O register dump at the end is long.

## Output

- Progress every 4 million instructions: PC, the hottest 64-byte code block, ILM, and how many I/O registers have been seen.
- Why it stopped: stuck in a loop, the instruction limit, or a CPU exception.
- The last 40 I/O accesses, the first 600 I/O accesses in order, the I/O pages touched, and every register with its read and write counts.

## How it's put together

- `src/KxBoot.java` builds a Fujitsu FR platform the way the Nikon emulator does for EXPEED: interrupt controller, 16- and 32-bit reload timers (switched on), serial ports, I/O ports, JPEG, resizer and SD models. It loads the image at `0x10000000` and starts at the reset vector `0x100F03BE`.
- The `Lenient` wrapper catches errors where a Nikon device model refuses a K-x configuration (for example a serial port in UART mode). It prints `DEVICE …` once, and that access falls back to plain memory.
- `kx-stubs.txt` lists K-x-only status bits that are forced on when read. Each one is a guess made to get past a boot wait, with a note of where it was found.

## Status (2026-11-05, evening)

| Stage | Result |
|---|---|
| Reset, clocks, chip selects, GPIO, timer delay loop | Runs (timers switched on) |
| SDRAM controller `0x40070000` | Passes with a stub (`kx-stubs.txt`) |
| OS start: interrupts on, tasks switch | Runs at about 8 M instructions |
| **Debug console** = serial port 0 (UART, FIFO) | **Modelled.** The firmware's own `printf` output appears as `SIO0 …` lines |
| **Real-time clock**: Ricoh-style RTC on I²C `0x5C005000`, address 0x32 | **Modelled.** The firmware reads the host's date and time |
| **SD host controller** (standard SDHCI) at `0x67000000` | Modelled as "no card inserted" |
| **Body-CPU link (CPUCOM)**: serial port 2, CSIO slave, 4-phase handshake on GPIO `0x5A7` (bit 6 = DSP REQ, bit 2 = CPU ACK, active low), CPU attention = rising edge on INT2 | **Modelled** (`BodyCpu` in `KxDevices.java`). Frames complete without errors |
| CPU → DSP messages from `cpu-msgs.txt` (PowerOn, State, Mode, CpuSwitch, CameraSpec, Version), delivered with `00` receive frames | **Accepted**: the firmware gets much busier afterwards and changes its status byte |
| Display controller programmed: layer 0 640×240 YCbCr at phys `0x0F3C3C00`, OSD layer 960×240 16-bit at `0x0F4A4C00` | Registers are set, but **the buffers are still empty**: nothing has been drawn |
| Serial port 4 sends register/value pairs (`FE 00 … E0 22 …`) | Probably the LCD panel or sensor timing chip set-up. Not decoded |

## The CPUCOM protocol (as far as known)

- **Frame:** `cmd, size, data[max(size_out, size_in)]`. The exchange is full duplex: the body CPU sends its own `cmd'`/`size'`/data at the same time.
- **DSP → CPU commands seen:**
  - `04` (6 bytes: `01 03 15 10 06 00`, which looks like firmware version 1.03 plus a date);
  - `05` (39 bytes of settings);
  - `01` (8 bytes, a status poll repeated thousands of times a second);
  - `A6` (2 bytes);
  - `00` (receive, sent after a CPU INT2 request).
- **CPU → DSP messages:** dispatch table at `0x105DB9E0` (command and size), handlers at `0x1037FF22`:

| Cmd | Size | Handler | Cmd | Size | Handler |
|---|---|---|---|---|---|
| 40 | 6 | State | 4E | 7 | Version |
| 41 | 10 | CpuSwitch (buttons) | 4F | 32 | Bvd |
| 42 | 19 | Mode (dial) | 51 | 32 | Debug |
| 43 | 24 | Ae | 52 | 4 | ReleaseCounts |
| 44 | 19 | Af | 53 | 3 | Temperature |
| 46 | 17 | ? (Lens?) | 54 | 32 | Bvad |
| 47 | 7 | ? (Strobe?) | 55 | 1 | ILcdAdjust |
| 48 | 67 | ? | 56 | 4 | ICcdOffset |
| 49 | 23 | ? | 57 | 5 | AfPintShift |
| 4A | 16 | Lv | 58 | 3 | PowerOn |
| 4B | 16 | PreALv | 59 | 4 | ShakeReduction |
| 4C | 16 | PreBLv | 5A | 6 | LensCpu |
| 4D | 16 | BvadDiff | 5B | 8 | AutoHorizontal |
| | | | 5C | 4 | CameraSpec |
| | | | 5D | 8 | Adjust |

The meaning of the data inside each message isn't known yet. All-zero messages are accepted.

## Decoding progress (2026-11-05, late)

- **`01` is a status exchange:** the DSP sends 8 bytes of its own status and retries until the CPU replies with a **State (`40`)** message. With `on 01: 40 …` in `cpu-msgs.txt`, boot continues: `05` (39 bytes of settings), `01` (status `0x20`), `A6 02 00 00`, then the display object switches to output mode 7 (`0x103977F8`).
- **After that the firmware idles,** and nothing is drawn. None of these change that:
  - any of the 28 message types as the reply to `A6`;
  - each of the 80 button bits, pressed and released;
  - 32 mode-dial values;
  - 32 PowerOn values.
  
  Their data is stored, but nothing reacts to it yet.
- **Message field layouts:** each message's fields come from `{byte, mask, shift}` tables, dumped to [../notes/kx-cpucom-fields.md](../notes/kx-cpucom-fields.md).
- **Events:** received messages become internal events (`0xA00xx`, for example `0xA0014` = PowerOn info, handled at `0x1048B860` and passed on as `0xD0004` to `0x1049EBE4`).
- **Interrupts delivered so far:** INT2 (body CPU), FR 24 (OS tick), 63 (dispatch) and 64 (syscall). No other device interrupt has ever fired.
- **Display / image interrupt routing:**
  - FR 36–45 share handler `0x103EB430`.
  - FR 36 = `0x4000C2xx` sources, FR 38 = image processor `0x40060010/12`.
  - FR 40–45 read source words `0x580 + 4·k`, and `0x103ED296` dispatches on their bits.
  - Routing masks are at `0x550–0x564`.
  - **LCD = FR 41, source word `0x584` bit 18, device status `0x40040006`** (write-1-to-clear, enable mask in `0x40040004`). TV out = bit 17.
  - `LcdVsync` now raises it at about 60 Hz (`-DvsyncBits=8000 -DvsyncPeriod=1000000`). That works, but on its own it doesn't unblock drawing.

## What the boot waits for after `A6` (traced 2026-11-05)

New tools: a task table dump at the end of every run (`TASK …` lines: state, wait type, object, pattern, saved SP, heuristic backtrace), and `-DprobeStack=N`, which adds a stack backtrace to `-Dprobe`. The kernel looks like μITRON: task blocks at `0x6A012758` (0x44 bytes each, 55 tasks), services called via `ldi:32 fn,r12; int 0x40`.

1. **Board-test strap.** The settings routine `0x1049F00E` checks GPIO `0x5B0` bit 3 (pin 0x8F) through the factory board-test object (`0x1048C4D4`; strings "BOARD TEST START", "SDRAM Ch0/Ch1 OK"…). Low means board-test mode, and the boot then waits there. The emulator read every input as 0. This is now set high in `kx-stubs.txt`.
2. **`A6` is a request to the version/PC service** (task 54, server loop `0x104A387A`, request table `0x105F6638`). Task 55 sets request bit 2 on flag `0x56` and waits for bit 29.
3. **Task 54 hands the work to the image pipeline** (`IndexProcessPipeService`, `0x10455CCA`) and waits on flag `0xC00575E8` bit 2.
4. **Task 2 (the pipeline worker) uses the image processor** `0x40060000` through the capture/AE module (task 24). That waits for **image-processor completion: FR 38, status `0x40060012` (write-1-to-clear), enable `0x40060010`**, posting event `0x20A0001`. Now modelled by `ImageProcDone`: any job-register write completes about 50 k instructions later.
5. **Task 2 then decodes a JPEG** with the hardware **JPEG decoder `0x40090000`**. It loads Huffman tables at `+0x18…+0x54` and `+0x100…`, then sets start bit `+0x02 |= 0x4000`. Completion is status `+0x06` bit 15 (write-1-to-clear), enable `+0x04` bit 15, **routed through aggregator line 0: FR 40, source word `0x580` bit 13**. Now modelled by `JpegDecDone`: completion only, no pixels are produced yet.
6. **Current stop:** task 2 waits in the display module (`0x103940EC`) for flag `0x3E` bit `0x40`. That bit is event `0x3020001`, posted by the capture/AE module (`0x103B0FC8`) when it handles message `0x708001`. In other words, another image job that this module still has to run.

Because the JPEG and image engines only signal completion, every image they "produce" is empty. **To see a picture, the JPEG decoder (and later the resizer and image processor) have to really process data:**
- read the compressed data and output addresses from the registers;
- decode with Java's ImageIO;
- write YCbCr to the destination buffers.

## The "JPEG decoder" at `0x40090000` is a Huffman decoder for fonts and graphics

- **What the boot actually decodes:** the firmware's `(Font Decoder)`/`(JpegDecoder)` library at `0x101B0000` uses this block for a compressed **font/graphics resource in ROM at `0x10100000`**, not for a photo.
  - Header `00 03 4E 00 | 00 00 84 09`: 0x34E00 output bytes, 0x8409 compressed bytes.
  - The data is first zero-run expanded in software (`0x101B8CBC`: a byte `00 n` means n zeros, anything else is copied). That gives 43,914 bytes, which go into `0xCF735400`.
  - The hardware then Huffman-decodes it to `0xCF860800`. The output is 216,576 bytes, which matches 846 glyphs of 16×16 at 8 bits.
- **Register map (as used):**

  | Register | Meaning |
  |---|---|
  | `+0x02` | Control; bit `0x4000` = start |
  | `+0x04` | Interrupt enable, bit 15 |
  | `+0x06` | Status, bit 15 = done (write-1-to-clear) |
  | `+0x0C` | Output length |
  | `+0x10` | Source (physical) |
  | `+0x14` | Destination (physical) |
  | `+0x1A+2k` / `+0x38+2k` | Left-aligned first code / code length of range k |
  | `+0x100+k` | Symbol for range k |
  | `+0x5C` | Read back afterwards, probably position in the input |

  Completion arrives on FR 40 via source word `0x580`, bit 13.
- **Table for this resource** (also in ROM at `0x1011E4DE`, 12-bit): first codes `0x000 0x800 0xC00 0xE00 0xE80 0xF00 0xF80 0xFC0 0xFE0`, lengths `1 2 3 5 5 5 6 7 7`, symbols `00 7F FF 00…`, giving an 8-bit black/grey/white bitmap.
- **Solved:** the decoder works like JPEG DC coefficient decoding (font agent, see [../notes/kx-font.md](../notes/kx-font.md)).
  - Huffman category k, then k magnitude bits e: `diff = e` if e's top bit is set, else `e − (2^k − 1)`.
  - `pred += diff`, never reset.
  - Output `LUT[pred & 0xFF]`, where the LUT is the bytes at `+0x100`.
  - For font 0, pred stays in 0–2, i.e. `00` outline, `7F` transparent, `FF` text. It consumes 33,800 of the 33,801 bytes for exactly 0x34E00 output bytes.
  - `JpegDecDone.decode()` implements this.
- **Glyph layout:** glyph g is A[g] bytes wide × 24 rows at `sum(A[<g])×24`, with B[g] columns drawn. The renderer `0x101B96DC` doubles each row.
- **Font table:** `0x1011E504` (8 fonts).
- **Font 0:** 191 glyphs, from the language names (日本語, Русский, 한국어, 中文) through ASCII to accented Latin. See `../tools/kx_font.py` and `out/font_sheet.png`.
- **Real JPEGs in ROM:** the resource block holds the 15 scene-mode guide pictures (112×84 JFIF; portrait, landscape, macro, sport, night portrait, kids, pet, candlelight, museum, food, stage…). Each is wrapped in Photoshop IRB data. They are extracted to `out/rom_jpegs/`, with a contact sheet at `out/rom_jpegs_sheet.png`. They'll go through the real JPEG codec (`0x40030000` / `0x40150000`), which the boot hasn't used yet.

## First screen (2026-11-05, evening)

**The simulator draws the K-x's first real screen: "No card in the camera"** (`out/first_screen_no_card.png`), rendered from the 640×480 8-bit draw buffer at `0xCF378C00` through the OSD palette:

```
JOPTS="-DdumpRegion=CF378C00:640:480:640:pal" ./run.sh 450
```

The two fixes that got it there:
1. **The font decoder** (DPCM, see the font section).
2. **SDRAM aliasing:** `0x8xxxxxxx` and `0xCxxxxxxx` are the same 256 MB (uncached and cached views). `aliasSdram()` shares their page arrays; `-DnoAlias=true` turns it off. The glyph renderer reads the font through the `0x8…` view, so without aliasing every glyph read as zero.

## Boot progress after the font decode (2026-11-05, later)

- **Interrupt aggregator** (`KxDevices.Aggregator`): FR 40 source word `0x580` is now composed from engine states. Bit 11 = resizer A `0x40020000`, bit 12 = resizer B `0x400F0000`, bit 13 = font decoder `0x40090000`. Routing masks are at `0x550…`, where a 0 bit means enabled.
- **Resizers** (`KxDevices.Engine`, completion only): start `+0x02 |= 0x4000`, enable `+0x0A` bit 15, done `+0x0C` bit 15 (write-1-to-clear). Registers seen:
  - `+0x10/12`: format (`0x15`, `0x0E/4E/8E`, `0x3E/6E`);
  - `+0x14/16`: scale-like (`0xAA`, `0x100`, `0x11C`);
  - `+0x18/1A`: input W/H;
  - `+0x20/22`: output values;
  - `+0x30…3C`: source planes;
  - `+0x40…4C`: destination planes.
- **The resize job that task 21 waited for completes.** The A6 chain finishes (tasks 2/21/54 idle), and the display layers are re-pointed:
  - OSD layer `0xC0` → `0x0F515400`, the output of resize job 1;
  - video layer `0x10` → `0x0F434400`.
- **The 5-second timeout in task 55** (flag `0x56` bits 30/31, request timeout `0x1388`) expires at about 367 M instructions. The boot then continues:
  - new CPUCOM commands: `01` with a status change, `1F 02 16 01`, `03 04 …`;
  - four more resize jobs, which scale a YCbCr picture into the video layer planes.
- **Drawing has started:** the font library's blitter (`0x101B97C0…0x101B9802`) draws text into the **8-bit palette-indexed** buffer at `0xCF378C00` (960 wide, every glyph row written twice). Glyph bytes: `7F` = transparent, `FF` = foreground colour index, `00` = background. **So far it only ever writes 0**, consistent with the font layout still being wrong (see the font section).
- **OSD palette:** 256 × 32-bit entries at `0x40040400` (TV out: `0x40040C00`), format `alpha4 | Y | Cb | Cr`.
- New option: `-DdumpRegion=ADDR:W:H:STRIDE:FMT` (FMT `g8`, `pal`, `argb4444`, `rgb565`, `argb1555`) writes `out/region_*.png` and reports the count of non-zero pixels.

### Harness options (pass with `JOPTS="-D…"`)

| Option | Effect |
|---|---|
| `-DcpuMsgs=file` | Body-CPU message script (default `cpu-msgs.txt`) |
| `-Dprobe=PC,PC -DprobeMax=N` | Print registers each time one of these PCs executes |
| `-Dwatch=ADDR:LEN,…` | Log every access to these RAM ranges |
| `-DfindPattern=HEX,…` | At the end, search RAM for these byte patterns |
| `-DramStatsFrom=STEP` | Count RAM writes per 64 KB page after that step (shows whether anything is drawn) |
| `-DtraceFrom=A -DtraceTo=B` | Log every I/O access in that step window |
| `-DprobeFrom=STEP -DprobeStack=N` | Only count probe hits from STEP on; also print N code addresses found on the stack |
| `-Dstubs=FILE` | Stub file to use instead of the third argument / `kx-stubs.txt` |
| `-Dkeys=STEP:ADDR:OR[:AND],…` | Timed stub changes: from STEP, reads of ADDR return `(v & AND) \| OR` (e.g. press a GPIO key) |
| `-DoutDir=DIR` | Where PNG dumps go (default `out`) |
| `-DsdImage=FILE` | Insert an SD card backed by this FAT image (`KxSd`; it is written to, so pass a copy). Without it: no card |

Sweeps: `sweep/runlocal.sh VARIANTS.tsv MSTEPS PARALLEL WORKDIR` (Mac) and `./remote.sh VARIANTS.tsv MSTEPS PARALLEL extra-files…` (Linux box). Variant lines are `name<TAB>java options`.

## Buttons and the first real menu (2026-11-05, night)

- **SPI master auto-reply:** the DSP busy-waited on serial port 1 RX. `FrSerialStub` now answers SPI master transfers, and timed CpuSwitch (`41`) frames are processed.
- **Key-input layer** `0x1039F798` runs after every `41` frame. It keeps the old and new switch copies, converts the raw bytes through a virtual function (`this+0xE4`, vtable +0x20), and merges five **DSP GPIO keys** read with `0x1051C23C` (active-low: returns 1 when the pin is low):
  - port `0x5A0` bits 0–4, probably the 4-way pad plus OK;
  - port `0x5A3` masks `0x20` and `0x80` are read too.
  - Unstubbed, these ports read 0, which means "all held". Stub `0x5A0 1F` releases them (`sweep/gpio/st_b.txt`).
- **Mode dial** = CpuSwitch byte 3 bits 1–4 (field 0x12, read by `0x103CA400`, mapped by `0x103CF0CE`).
- **CpuSwitch byte 0 = `0x23` at boot opens the Language menu** (`sweep/b0/out/y0/region_CF378C00_640x480_pal.png`). Bits 0, 1 and 5 are all required; any single bit or pair does nothing. Pentax bodies open this menu when MENU is held at power-on, so one of these bits is probably MENU.
- **Correction (key-map agent, `notes/kx-keys.md`): CpuSwitch is active-low (0 = pressed).** All-zero frames mean every button is held. `0x23` releases only SWS/SWR/AF, so the Language menu comes from **MENU held at power-on** (`0x1049F2FA`), which is also the 5-second task-55 wait. A released frame is `41 FF 00 FF 13 C1 FF FF FF 00 00` (byte 3 = `0x01` MENU released | dial `0x12` = P).
- **GPIO keys are sampled only on a `41` frame** (key task `0x1039F736`). A test must send a `41` during the hold and another after it.
- **Verified in the simulator:**
  - **Pad and OK:** port `0x5A0` bits 0–4 = OK, left, right, down, up. On the Language menu each direction changes the selection (the soft-key labels switch language), and OK opens Initial Setting (`out/gpio_keys_language_menu.png`).
  - **Released boot:** nothing is drawn. Pressing MENU or OK at 200M shows the first-boot Initial Setting screen (`sweep/rel/out/k_menu/`).
  - **Not verified:** INFO, Playback, LV and GREEN presses on a released boot changed nothing.
- **Sweep results (made with the wrong all-held baseline):**
  - 80 single CpuSwitch bits pressed after boot (with the GPIO keys still "held") all give an identical, generic reaction: DSP status `01 08 02 0E…` and a `05` settings frame. The screen never changes.
  - All `FF` from boot leaves the UI buffer empty.
- **`KxSd`** (SDHCI + SDHC card): with `-DsdImage` the firmware initialises the card, mounts FAT32 and lists the root and DCIM folders. Data moves through the system DMA channels at `0xD00 + 0x20·n`.

## LCD composite (`KxDisplay`, 2026-11-05)

- At the end of every run, `lcd_composite.png` (640×480) and `lcd_panel.png` (native 960×240) are written to `-DoutDir`, composed from the live display-controller registers. If TV out is on, `tv_*.png` are written too. `-DlcdEvery=N` writes changed frames every N vsyncs.
- **Resizers:** `KxDisplay.Resizer` replaces the completion-only `Engine`. It copies and scales 8-bit planes, so the OSD now has real pixels. Resizer B scales the 640×480 UI to 960×480; the OSD scans every other line at stride 1920.
- **OSD palette** (`0x40040400`): bit 27 = flag, bits 26..24 = 3-bit alpha, bits 23..0 = Y|Cb|Cr. The Cb/Cr order is unconfirmed; `-DlcdSwapCbCr=true` swaps it. `0xD0…0xEE` is a 256-bit per-index visibility mask.
- **TV out:** the default all-held boot sends "No card" to TV out (`0x40040800`) and leaves the LCD blank, as if a video cable were connected.
- The old `layerC0_*.png` dump decodes the OSD as ARGB4444, which is wrong; ignore it.

## Realistic body-CPU start-up (2026-11-05, from `notes/kx-bodycpu.md`)

- **The body-CPU firmware is the last 512 KB of the update file** (`fw/kx103_bodycpu.bin`): FR code at `0x80000`, link on its serial ch11 in master mode.
  - `kx_fw.py` now decrypts that section from +0x80 (fixed 2026-11-05; it used to leave `0x80080–0x800FF` scrambled). The whole 512 KB sums to zero like the DSP section, and `decrypt`/`check` report both checksums.
- **`cpu-msgs.txt` is now the real power-on order:**
  1. PowerOn, Version, CpuSwitch (released, main switch on, dial P), Mode, Ae, 56, 57;
  2. State code 4 (start-up);
  3. State code 5 (camera on).
  - It answers the DSP's `01` with an empty `00` frame, as the body does. The old all-held set is `cpu-msgs-allheld.txt`.
- **`kx-stubs.txt` releases the GPIO pad/OK keys** (`0x5A0 1F`).
- **Result:** the LCD, not TV out, takes the OSD (mask `FFFF`). The screen is black at idle; MENU opens Initial Setting. INFO does nothing yet, probably because the camera is in its never-set-up state.

## Patch → simulate loop (2026-11-05)

`tools/kx_patch.py` applies patch files and keeps the checksum and trailers valid. `FW=… ./boxrun.sh` runs a patched image on the box. Verified with `patches/demo_text.patch`: the changed strings appear on Initial Setting (`out/patch_demo.png`). The guide is `notes/kx-patching.md`.

- `boxrun.sh NAME SRCDIR VARIANTS MSTEPS PAR OUTDIR [files]` runs on the box in a private folder per agent. `boxrun.sh NAME SRCDIR build` is a compile test.
- **Default `kx-stubs.txt` now also has `5A3 A0`:** GPIO `0x5A3` bits 5/7 low block every key, MENU included.

## Interactive use and regression scenarios (merged 2026-11-05)

- **`KxInput`:** a runtime button API (CpuSwitch state plus GPIO `0x5A0`/`0x5A3`; each change sends a `41` frame).
- **`KxGui`:** `JOPTS="-Dgui=true" ./run.sh 0` opens a live LCD window with keyboard and mouse buttons.
- **`KxScenario`:** `-Dscenario=FILE` with `press`/`key`/`dial`/`shot`/`expect-crc` lines; the exit code reports the result.
- **`KxPatch`:** `-DpatchFile=FILE` for quick in-memory byte patches; `-Dfw=` for a patched image.
- **Regression suite:** `scenarios/run-box.sh` runs every `scenarios/*.scn` on the box and exits 1 on any failure. It passes 3/3 after the merge.
- **`KxSelfTest`:** 50 headless checks.
- **User guide:** `notes/kx-sim-usage.md`.

## Speed and save-states (merged 2026-11-06, baseline `base/r2`)

- **About 40 MIPS on the Mac and 16 on the box,** 6× and 4.6× faster than before.
  - `KxFastMem` dispatches memory listeners by page; `KxFastEmu` and `KxClock` replace the emulator tick and clock loop.
  - Behaviour is unchanged: logs, screens and CRCs are identical to r1. Runs now stop at exactly MSTEPS.
- **Save-states:**
  - `-DsaveState=F -DsaveAt=STEP` to save; `-DloadState=F` to resume (MSTEPS counts from the snapshot).
  - `-DloadMsgs=F` adds body-CPU messages after loading. `-DloadStateKeepRom=true` runs a patched ROM from a stock snapshot (untested beyond the same image).
  - `state/boot200_stock.kxs` is the stock boot at 200M. Load it plus a MENU press to reach Initial Setting in about 6 s.
- **`-DrtcTime=2026-11-05T12:00:00`** makes runs repeatable; otherwise the RTC reads the host clock.
- The details are in `notes/kx-sim-perf.md`.

## Development path, raw → JPEG (merged 2026-11-06; see `notes/kx-capture-develop.md`)

- **Pipeline:**
  - Raw to YCbCr runs on the colour processor `0x40100000` plus its DMA/bander `0x40128000` (FR 40, bit 8), modelled by `KxImageProc`: white balance, bilinear demosaic, colour matrix `0x40100402`, tone LUT `0x4010C000`, R/G/B LUTs `0x4010D000…F000`, then RGB→YCbCr.
  - The JPEG codec is `0x40030000` (and `0x40150000`), modelled by `KxJpeg` as a baseline encoder using the programmed quant and Huffman tables.
- **Test harness** (`KxDevelop`): `-DloadState=state/boot200_stock.kxs -DdevTest=1 -DdevRaw=~/pentax-kx-hacks/ref/raw/RAW_PENTAX_KX.PEF [-DdevTone=N | -DdevXp=1..3]`.
  - It decodes the PEF into SDRAM, fills the tuning registers itself, and calls the firmware's own drivers (`0x103E83B2`, `0x103ED9DC`).
  - It writes `dev_IMGP0001.JPG` (4288×2848) in about 4 s.
  - Patching a firmware curve visibly changes the JPEG (`out/develop_sheet.jpg`).
- **Not yet firmware-driven:** the tuning code (`0x103C360E`) hasn't run in the simulator, so the matrix and LUT values come from the harness, not from the firmware's own image-tone logic. The EXIF and file write haven't run either. Both need a real capture (release stream) or in-camera RAW development.

## Display fidelity (merged 2026-11-06; see `notes/kx-display.md`)

- **2D fill/copy engine `0x40060100–0x4006011C`** (`KxGfx`; driver `0x10535036`). The firmware clears and frames every screen with it. Before, it only had completions, which left pixels from the previous screen.
- **Font/graphics decoder:** control bit `0x80` means "output through the LUT". Menu graphics (control `0x29`) are raw palette indices. This fixes the glyph and frame colours.
- **OSD palette order Y|Cb|Cr is confirmed from ROM** (source table `0x10645B08`, 5-byte entries). `-DlcdSwapCbCr` is the wrong order.
- **Expected CRCs changed:**
  - Initial Setting region `EDB5E435` (was `642C3612`);
  - hold-MENU Language menu region `6F5A1FDF` (was `1C464A97`);
  - Language list lcd `E8643A54`.
  - The scenarios are updated, and `state/boot200_stock.kxs` was re-saved with the new models.
- Screens: `out/display_fix.png`.

## Settings, capture, real body CPU (merged 2026-11-06, baseline `base/r5`)

- **Settings persistence (`KxFlash`, `notes/kx-ui-state.md`):**
  - User settings live in the DSP's NOR flash parameter sectors `0x10000000–0x1000FFFF` (sector 2 = user settings), written with AMD command sequences only at power-off (`70 00` from the body).
  - `-Dflash=FILE` loads a 64 KB image. It is written back unless `-DflashOut=` is given.
  - `state/eeprom_configured.bin` is a configured camera: it boots to the status screen, and MENU/INFO/Image Tone all work. `eeprom_configured_natural.bin` has Natural selected.
  - Two `KxDevices` fixes: the I²C read was off by one (the RTC always looked invalid), and the RTC now starts "time valid".
- **Capture (`KxSensor`, `KxPef`, `notes/kx-capture-release.md`):**
  - A scripted release (`scripts/release-full.txt`: the `when 5A7.7=0` / `int` / `pulse` / `43` / `49` lines) makes the firmware expose, read out (sensor DMA `0x4000C000`, real PEF data), develop, tune, encode, and write `DCIM/100_0101/IMGP0001.JPG` (4288×2848, EXIF). The review screen shows the picture.
  - `scenarios/capture-test.sh [FW]` checks it: stock gives 7,091,103 bytes.
  - **End-to-end check:** `patches/test_swap_rb.patch` (base colour matrix rows swapped) turns the captured JPEG and the review screen red↔blue (`out/capture_e2e.png`).
- **Firmware-driven tuning for the dev harness (`KxTune`, `KxStore`):** `-DdevTest` now lets the firmware's tuning code program the colour processor (`-DdevTuning=harness` gives the old behaviour). All seven tones are in `out/contact_tones.png`.
- **Real body CPU (`KxBodyCpuEmu`, `KxBodyIo`, `KxBodyLink`, `notes/kx-bodycpu-emu.md`):**
  - `-DbodyCpu=emulated` runs `fw/kx103_bodycpu.bin` on a second FR core (about 22 MIPS overall). It boots the DSP to the same Initial Setting screens.
  - Release is not yet possible with it: the mechanics are stubs.
- **Full regression:** `scenarios/run-all.sh` (box suites plus the local capture test).

## Shooting as an input (merged 2026-11-06, baseline `base/r7`)

- **`KxRelease`:** a full press through `KxInput` (GUI Shift+space, or scenario `press FULL` / `shoot`) plays the body side of a release.
  - It first taps OK on the status screen, or half-presses out of the review screen. A half-press on the status screen never starts a capture; that's an open firmware question. `-DshootStatusFix=false` turns this off.
  - It answers the DSP's battery poll. The `43` exposure values come from a P-mode program (`-DshootIso`, `-DshootBv`).
- **Scenario commands:** `shoot`, `expect-file PATH|last [size=…] [chroma<…]`, `expect-files N`, `card-get`.
- **`KxCard`:** reads files off the SD image.
- **`KxSd.dmaAddr` fix:** DMA into internal RAM.
- **`scenarios/capture-suite.sh`** (Mac, ~50 s): three shots in a row; Monochrome set through the menu gives a grey JPEG; two shots from `state/idle420_configured_card.kxs` (a configured camera at idle with a card; use a fresh copy of `sd/card.img`). It is part of `run-all.sh`, which passes in full in about 4 min.
- **Open:**
  - Playback shows "This image cannot be displayed".
  - `KxJpeg` silently truncates at the firmware's buffer size (`+0xF24`×512), which gives a grey band on very detailed shots.
  - The real body CPU cannot release yet (`notes/kx-bodycpu-emu.md`, "Release").

## DNG input (merged 2026-11-06, baseline `base/r8`)

- **`KxPef`** opens PEF or DNG; **`KxLj92`** is the lossless-JPEG decoder (DNG SubIFD raw, CFA from tag 33422, per-CFA black, AsShotNeutral WB, DefaultCrop). PEF results are byte-identical to before.
- **Where it works:** `-DdevRaw=` (dev harness) and `-DsensorRaw=FILE` (real captures; `-Dpef=` still works).
- **Tested** on `ref/raw/IMGP6431.DNG` (K-x in-camera DNG): the dev JPEG matches the camera preview.
- **Open:** a capture from that DNG comes out orange. The firmware picks its own WB, and the DNG black pedestal (+48) is a guess.

## Auto white balance, JPEG buffer full, playback (merged 2026-11-06, baseline `base/r10`)

- **AWB statistics (`KxStats`):**
  - The AE/AWB integrator `0x40000000` (32×32 grid via write DMA `0x4000D000`) and the OB integrator `0x40003000` are modelled from the raw frame.
  - The firmware's own AWB (`0x104E16B2`) and black level now drive captures. A DNG shot's gains match the camera's own AWB within 1%; Daylight via the menu still gives fixed gains.
  - Exposure (Bv in `43`) is still scripted and influences AWB strength (`-DshootBv`).
- **JPEG buffer full (`KxJpeg`):**
  - Overflow raises `0xFF6` bit 13, and the firmware re-encodes at lower quality. Captures are encoded on unit 1 (`0x40150000`).
  - Restart markers are written; trial encodes decimate the whole frame. No more grey band.
- **Playback:** the header-parse and decode jobs on unit 0 are modelled (decoded with ImageIO into 4:2:0 planes). PLAY shows the screennail, then the main image. The Nikon decoder model is unplugged (`-DjpegNikon=true` restores it).
- **Stock capture is now 5,317,107 B** (`capture-test.sh`).
- **Capture suite:** six scenarios, including `playback`, `cp3_play` and `menu_then_shoot`. `run-all.sh` passes in about 6 min.
- **Open:**
  - high-ISO releases never reach development;
  - LCD playback looks more saturated/yellow than a host decode;
  - why a half-press on the status screen doesn't arm the release.

## Image fidelity (merged 2026-11-06, baseline `base/r11`; see `notes/kx-fidelity.md`)

- **`KxImageFx` + `KxImageProc`/`KxTune` changes** (fidelity agent):
  - rounding instead of truncation;
  - MHC demosaic;
  - edge enhancement driven by the firmware's `0x40105000`/`5800` tables (a fitted model);
  - 3×3 chroma low-pass.
- **Against the camera's own JPEGs** (quality matched): PEF ΔE2000 0.27 → 0.22; luma detail 0.50 → 0.96 of the camera's; chroma noise 1.7 → 1.1×.
- **Old pixels:** `-DipRound=false -DipDemosaic=bilinear -DipSharp=false -DipChromaR=0`.
- **Stock capture is now 5,043,580 B** (`capture-test.sh`).
- **Capture vs dev harness:** they differ because of the harness's settings store, not the hardware model. A real capture uses request `0xC05D9754`, with real tone parameters (Bright = contrast +1, sharpness +1) and the ISO/gain fields in T+0x24..0x98. These change the C000 LUT and the sharpening tables.
- **Biggest open risk for film looks:** `0x40104000`/`4800` are flat gain tables, 64·2^((tp5−4)/4). Cross Processing sets them to 108/140/76. They are **not modelled**.

## Live view and XPan sizes (merged 2026-11-06, baseline `base/r12`; see `notes/kx-map-xpan.md`)

- **Live view:**
  - `KxSensor` continuous readout: ctrl bit 0, 1472×948 decimated, VD-latched destination, status 0x9000.
  - `KxImageProc` processes IPU mode 0x200 as Bayer.
  - The LV button shows the live raw image with the camera's overlays; Show Grid works.
- **Resizer width limit** raised to 8191 (`-DrzMax`): the firmware programs 4288-wide crops.
- **Aspect-ratio patches** (`~/pentax-kx-hacks/patches/xpan/`, in-memory, SIMULATION ONLY):
  - `force_size_33` → 4096×2304 16:9;
  - `force_size_23` → 2848×2848 1:1;
  - `sim_xpan_id40` → 4288×1584 65:24.
  - The JPEGs are centre crops with matching EXIF, and play back letterboxed.
- **`scenarios/xpan-suite.sh`** (Mac, ~30 s) is part of `run-all.sh`, which passes in full.

## Firmware-updater rehearsal (merged 2026-11-06; see `notes/kx-fwupdate.md`)

- **`KxFwUpdate`** plus `KxFlash -Dfwu=true` (all flash sectors and both chips, real erase/program, CFI boot flag) runs the camera's own updater: MENU held at power-on, `FWDC206B.BIN` at the card root, prompt, phase 1 (body CPU, 64 × 8 KB, then read-back), phase 2 (DSP flash compare/erase/program). It is off unless `-Dfwu=true`.
- **`scenarios/fwupdate-suite.sh`** (stock over stock, ~25 s) is part of `run-all.sh`. The flash after the update is byte-identical to stock.
- **Findings [simulator]:**
  - 1.03 over 1.03 is accepted: no version compare at `0x101AFFAC`.
  - Phase 2 rewrites only the sectors that differ (0 for stock/stock, 4 for the film-sim mod). Sectors 1/2/3 (adjustment, settings) are never touched; sector 7 is rewritten.
  - The body CPU is always fully reprogrammed.
  - Recovery drill: the stock file over the mod restores stock (except the settings sectors).
  - Power cut in phase 2: fatal only while a sector that early boot executes is being rewritten (for the mod, `0x10540000`); everything else recovers with MENU + card.
- **Not simulated:** a power cut during **phase 1** (body-CPU flash, including its update receiver). This is probably the most dangerous moment of any update.
- **Possible recovery lead (read from the code, not run):** the boot-ROM SD loader `0x100F0BE8` reflashes 10 MB raw from card LBA 0 when GPIO `0x5A3.6` is low and MENU is held. What drives `0x5A3.6` on a real camera is unknown.
- None of this makes flashing a real camera safe.

## Debug-mode rehearsal (merged 2026-11-06; see `notes/kx-debugmode.md`)

- **`KxBodyDebug`** (body side of the debug transfers 80/81/F3/60), plus a `KxFlash` fix: erase/program outside page 0x1000 now completes (`-DflashHi=false` restores the old behaviour). Scenario target `dev` = `0xCF4EFC00`.
- **`scenarios/debugmode-suite.sh`** (~2 min, in `run-all.sh`): `MODSET.492` with `[DEBUG_MODE EN]`/`[OPEN_DEBUG_MENU]` (cards in `~/pentax-kx-hacks/cards/`), then Development Menus, all five CAMERA=>SD dumps (contents checked), then DEBUG_MODE DIS, then MENU at power-on.
- **Stage 1 is NOT read-only:** DEBUG_MODE EN/DIS each erase and reprogram sectors 3 and 2 and the 64 KB sector at `0x10030000`. The flag record is at `0x10006060`.
- **Recovery path lead:** `CRE_RECOVERY_FW` writes a raw 10 MB DSP dump to the card from sector 0, and the boot-ROM loader `0x100F0BE8` reads exactly that when `0x5A3.6` is low and MENU is held. Not yet rehearsed; suggested to the film-sim session.

## Edge gain 0x40104000/4800 (merged 2026-11-06, baseline `base/r15`; see `notes/kx-map-edgegain.md`)

- **What it is:** an output gain on the sharpening (edge) signal, not a chroma gain. `0x103C15DE` fills all 2048 entries with one value G (64 = x1; stock tones 64, Cross Processing 108/140/76). So the sim's Cross Processing colour was already right.
- **Model:** `KxImageFx` item 2b, `-DipEdgeGain` (on by default): `add = table[|e|] * G / 64`. With G = 64 the output is bit-identical to before, so stock captures don't change.
- **Known harness issue:** the fidelity harness leaves the ISO index (`A+0x26`) at 0, while a real capture has 48 at ISO 200. Its sharpening rows are therefore wrong (tp5 < 4 underflows to row 111). Real captures in the sim are not affected. Fixed in r16 (next section).

## Harness ISO index and sharpening refit (merged 2026-11-06, baseline `base/r16`; see `notes/kx-iso-index.md`)

- **Source of the ISO index:** `A+0x26` is Sv (ISO in APEX x8; ISO 200 = 0x30) from the body CPU's `43 Ae Tv Av Sv` message. At capture start it is copied into the request's exposure object `req+0x29C`. `0x103DFEA4` then reads it into `T+0x18`, and `0x103C360E` copies that to `A+0x26`.
- **`KxTune`:** writes Tv/Av/Sv the way a capture does. Options: `-DdevIso` (default 200; 0 = old behaviour), `-DdevBv` (default 6), `-DdevAe=TV,AV,SV`, and `-DdevStoreFrom=DUMP` (copies a captured settings store). The harness's sharpening tables are now byte-identical to a capture's.
- **`KxImageFx` refit:** `ipSharpIn` changed from 16 to 40, because the old value was fitted on the wrong ISO-0 tables. PEF sharpness is 0.97/0.98/1.00 of the camera's; colour is unchanged.
- **Regression changes:** the stock test shot is now 5,381,290 B (`capture-test.sh`). `menu_then_shoot.scn` gets a 260M shoot window: the larger JPEG finished about 3M steps after the old 200M limit.

## Mapping round 1 tools (merged 2026-11-06, baseline `base/r17`; see `notes/kx-roadmap.md`)

From the map1 agents (`agents/ROUND-MAP1.md`): emu-tools, body, map-dark, map-ae. Everything new is opt-in; stock results are unchanged.

- **Decoded CPUCOM trace:** `-DcpucomTrace=FILE` logs every frame in both directions with step and emulated time, decoding 05/06, the `1F` subs, 40–4D, A5/A6, 57 and 58 (`KxCpucomTrace`; field tables in `notes/kx-map-sim-tools.md`).
- **Body controls in scenarios (`KxScenarioTools`, `KxBodyAe`):**
  - `lens kit18-55|kit18-55-b|none|HEX` sends a `48` payload (maker-note LensInfo of the reference files).
  - `ae bv= iso= tv= av= xv=` sets the body's exposure state; `ae-next …` overrides only the next release's `43`.
  - `-DinputSwitches` overrides the base `41` bytes. `setDial` now also sends a `43` 10M later, because the DSP redraws only after one (`-DinputDial43=false` turns this off).
- **Exposure program** (opt-in via `ae` or `-DshootModes`): P/Tv/Av/M/Sv with APEX maths. ISO, Auto ISO range and compensation follow the DSP's 05/1F settings. Real shutter timing (30 s ≈ 2.1G steps) and bulb (`shoot hold=`). `expect-exif` checks the result.
  - **43 encoding [C, EXIF]:** TVD = 8·Tv + 0x43 (1 s = 0x43), AVD = 8·Av + 0x44, SVD = 8·Sv − 8, XVD = 0x40 − 8·comp.
  - The legacy release (`38 28 30 00`) keeps its 15 ms sequencer timing unless `-DshootRealTiming=true`.
- **Continuous drive:** `burst N` / `continuous on`, `-DshootFps` (4.7). When the DSP withdraws ready after a file write, that frame is cancelled and the release waits for ready to return.
- **Dark frames (`KxSensor`, `KxRawProc`, agent map-dark):** `-DsensorDark=never` (default) `| auto | always`. `auto` treats a readout while `KxRelease` is idle as a closed-shutter frame; only use it with KxRelease-driven shots, because scripted (cpu-msgs) releases look idle. `-DsensorHot=N` adds hot pixels. `KxRawProc` completes jobs on the raw engine `0x40061000`; the subtraction itself is not modelled. The simulated sensor temperature is 0 °C, so the NR table never fires without a patch (see `notes/kx-map-dark-interval.md`).
- **Emulated body (`-DbodyCpu=emulated`, agent body):** release lines (DSP `0x5A7.7`→P08.7, `0x5A7.4`→P03.3, P04.3→INT0), sub-IC reg2 bit 1, and a motor/cam-switch and shutter model [G geometry]. **The real body firmware runs a full release to a JPEG in M mode.** In P mode, Auto ISO picks ISO 1600 and the DSP stalls after the first IPU job; the same happens with the scripted body at ISO 1600. Body debugging: `-DbodyPoke` (agent map-ae), `-DbodyAdjPatch`, `-DbodyTxPatch`. Details are in `notes/kx-map-body.md`.
- **Runners:** `MAC=1 scenarios/run-all.sh` runs the box suites on this Mac (`scenarios/run-mac.sh`) when the box is unreachable. `AGENT=name` selects a private box folder. `scenarios/emu-suite.sh` (part of `run-all.sh`) covers the new controls.
- **Open:** ISO 1600 captures stall; EXIF exposure time is capped at 1/180 s; the rear e-dial reaches the DSP but no screen reacts; the lens aperture range in the named lens payloads is a guess.

## Next

1. **Next boot wait:** task 2 waits in the display module (`0x103940EC`) for event `0x3020001`. The capture/AE module (task 24, `0x103B0FC8`) posts it when it handles message `0x708001`. Find who should send that message, or what job fails first.
2. **Font layout:** confirm with a glyph-width or metrics table, or by looking at text once the UI draws.
2. **Device interrupts still missing:** image processor (FR 38), `0x4000C2xx` (FR 36), DMA-like sources (FR 40–45), the `0x5C002000/0x5C003000` timers, and the `0x401C0000` unit (FR 39). The UI may wait for one of these, for example a JPEG or resize engine used to draw the start-up screen.
3. **Body-CPU firmware dump:** this still makes step 1 much easier, because the message semantics would come from the real sender.

## r18 (2026-11-12)
r17 plus: `card-eject`/`card-insert` scenario commands and `-DsdStrictHcs` (KxSd, KxScenario; agent sdrecovery), the KxFlash program-data decode fix (aflens), raw engine 0x40065000 (KxRawProc/KxDevices; cov-play), `-DstopIdle` and scenario verbs `cov-mark`/`memhex` (KxBoot, KxScenarioTools; cov-shoot), KxCov. Full run-all passes (box suites on the box, Mac suites rerun with `-DstopIdle=300` because the Mac was loaded; the stall detector, not the firmware, stopped the first attempt). capture-test unchanged at 5,381,290 B. `boxrun.sh`/`remote.sh` now use the ssh alias `kxbox`.

## r19 (2026-11-12)
r18 plus: high-ISO NR engine 0x400A and distortion engine 0x4016 (`KxNrDist`, agent nrdist; ISO ≥ 1600 captures complete; `-DnrEngine/-DnrModel/-DdistModel`, harness `-DdevNr`), emulated body sends `41` for DSP-side keys (`-DbodyGpio41`) and `-DbodyTxPatchFrom/To` (agent interval), `-DbodyForce` (agent autoiso), `-DprobeMem` and `-DshootReadyLevel` (XPan mod). Full run-all passes with every suite run on the Mac (`MAC=1`, `-DstopIdle=300`); capture-test unchanged at 5,381,290 B. `run-box.sh` now deletes old logs first, so an unreachable box can't report stale passes.

The opt-in options that `decomp/mods/*/test/sim-*.diff` add (`-DshootReadyLevel`, `-DlcdPalLock`, `-DlcdVideoMute`) are in this `sim/src`; those diffs are historical.
