# K-x capture, part 1: shutter press → raw in SDRAM (release agent)

Agent "release", 2026-11-06. Simulator baselines r2 and the current merged `~/pentax-kx-hacks/sim/src` (r2 + jpeg + display). Companion: `kx-capture-develop.md` (raw → JPEG, agent "jpeg").

Tags: **[C]** confirmed (read in the code, or seen running in the simulator); **[L]** likely; **[G]** guessed.

## 1. Result

**A scripted release now produces a real picture on the SD card [C].** The run is a cold boot with the realistic body start-up, an SD card, and dial P. It goes SW-S, then SW-S+SW-R, then the body-CPU script below. From there it continues on its own:

- the firmware's own exposure and readout code runs;
- `KxSensor` puts the K-x PEF frame into the raw buffer;
- the firmware's own development and JPEG code runs (KxImageProc and KxJpeg, jpeg agent);
- the firmware writes **`DCIM/100_0101/IMGP0001.JPG`**: 7,091,103 bytes, 4288×2848, EXIF Make "PENTAX", Model "PENTAX K-x", Software "K-x Ver 1.03";
- the LCD shows the instant review with "Delete" (`~/pentax-kx-hacks/agents/release/IMGP0001_sim.jpg`).

The development side needed **one fix in `KxImageProc`** (§7). Without it the YCC job repeats forever.

- **Cold boot to the JPEG on the card:** 500 M steps in 14 s on the Mac.
- **From an idle snapshot:** a few seconds.

```
J=/opt/homebrew/opt/openjdk@17/bin; NH=$HOME/pentax-kx-hacks/ext/nikon-firmware-tools/Java/Emulator; A=~/pentax-kx-hacks/agents/release
$J/javac -nowarn -cp "$HOME/pentax-kx-hacks/sim/build/nhemu:$NH/lib/*" -d /tmp/rel/build $A/src-merged/*.java ...(+ the other ~/pentax-kx-hacks/sim/src files)
$J/java -Xmx2000m -DrtcTime=2026-11-05T12:00:00 -DsdImage=COPY_OF_card.img -DcpuMsgs=$A/scripts/release-full.txt -DipDump=false \
   -cp "/tmp/rel/build:$HOME/pentax-kx-hacks/sim/build/nhemu:$NH/lib/*" KxBoot ~/pentax-kx-hacks/fw/kx103_main.bin 500 ~/pentax-kx-hacks/sim/kx-stubs.txt
$A/scripts/check_dcim.sh RUN     # lists DCIM/*.JPG in runs/RUN/card.img (python FAT32 walk)
```

- **From a snapshot:** `-DloadState=idle.kxs -DloadMsgs=$A/scripts/release-only.txt`.
  - Make the snapshot with `-DcpuMsgs=boot -DsaveState=… -DsaveAt=280000000`, with `KxSensor` already registered.
  - Keep a copy of the card image at the save point.
- **`-DipDump=false` is important.** Otherwise KxImageProc writes a 4352×2848 PNG for every pass.

## 2. The release protocol

### 2.1 What the DSP does after SW-R [C]

1. **Key handling.** The `41` frame goes to the key scan, and the shooting handler `0x1024D50A` sees the SW-R press edge.
   - The handler first calls vtable +0x240 = `0x1024BE52`. That method only acts when the dial is at MV (`0x103CE95E`: dial == 0x14), so for stills it is a no-op.
   - The still release goes through `0x103FFE60` → `0x10400000` (sets capture flag bit 0x10000) → CaptureProcess task 41, `0x104016B0`.
2. **Status flag.** The shooting task sets DSP status field 0x13 (01-frame byte 5 bit 1) with `0x103C87E4`.
   - It clears the field once `this+0x284` ≥ 2, a counter of handler calls, i.e. of later `41` frames.
   - It polls every 10 ms meanwhile (`0x1024E4F4…`). This doesn't block the release.
3. **Ready line.** About 0.7 M steps after SW-R, **the DSP drives GPIO `0x5A7` bit 7 low**, and a second pin of the same object as well. These are pin objects A/B `0x80653AF4`/`0x80653A40` of object `0x8062AA00`.
   - In the same step it **enables external INT0, rising edge**: ELVR `0x42` = `0xE2`, ENIR `0x41` |= 1.
   - This is the "ready, start the mechanics" handshake to the body [L].
4. **INT0 = a level line from the body, visible as `0x5A7` bit 0.**
   - Pin object `0x80653BE4`: port `0x5A7`, DDR `0x5C7`, mask `0x01` (read with `PEEK`).
   - The DSP uses the rising edge *and* polls the level:

| # | DSP waits for | Where (timeout) | Then |
|---|---|---|---|
| a | INT0 ↑ (edge) | pin ISR `0x1051BA70` posts `0x40001` → `0x1041E6BE` → `0x80001` → `0x103F6706` → `0xD00002` → CaptureProcess `0x103FF43E` → `0x10402220` | CaptureProcess runs `0x1040235E`: buffers, AE, ShootingInfo |
| b | **`43` Ae message** (event `0xA0001`) | pin object `0x80606DE4` flag bit 1, `0x1041E8A8` (**1000 ms**; without it the capture still goes on after 1 s) | Sensor and AFE programmed over SIO3/SIO1 (`0x94`/`0x74`, chip selects `0x5AA` bits 0/1); front end `0x4000xxxx` set up (§3) |
| c | INT0 level **low** | `0x1051BDC8` (1 ms polls, **5 s**) | ENIR = `0x0C`: enables INT3, falling edge (ELVR ch3 = 11) |
| d | **INT3 ↓** (FR 19) | `0x103F6530` → `0x103F8E2A` | Readout set-up: sensor commands, `0x4000C248` = raw buffer, `0x4000D068/6C`, start of the 0x4000E… chain |
| e | INT0 level **high** | `0x1051BD7C` (**5 s**) | **Readout start:** `0x4000C210` = `0x9000`, `0x4000C240` \|= `0x4000`, `0x4000D040` = `0x1000`, `0x40000002` = `0x1000` → `0x1845` |
| f | **sensor VD** (source `0x8000000B`) | `0x103F8E7A`: flag `0x80600944+0xA58` bit 1 (**1000 ms**) | |
| g | **write-DMA done** (source `0x8000000D`) | `0x103F8CBC` → `0x103F9DE2`: reads the front-end statistics `0x40003018…3E` (OB) and posts `0xD00005` | |
| h | INT0 level **low** | `0x1041E8FC` path (5 s) | |
| i | **`47` or `49` Strobe message** (event `0xA0010`) | pin object flag bit 2 (**1000 ms**) | Development: messages `0x608001` → `0x600001` (§6) |

- **Body-line meanings [G]:**
  - a = mirror up;
  - c = first curtain released;
  - d = exposure end (second curtain);
  - e = start of readout;
  - h = mirror down or charge done.
- **What is confirmed:** only which edge or level the DSP waits for, in which order, and what it does next.
- **The same sequence works without SW-S.** Without the INT3 pulse, or without the second INT0 high/low cycle, no file is written (variants vB and vE). **[C]**

### 2.2 Messages on the link during a release [C]

| Dir | Frame | When / meaning |
|---|---|---|
| CPU→DSP | `41 FE 10 FF 13 01 2E 40 E6 00 00` | SW-S held. The DSP answers with `01` and `05` settings frames, and the status screen draws |
| CPU→DSP | `41 FC 10 …` | SW-S + SW-R held |
| DSP→CPU | `01 08 02 02 00 00 00 00 00 00` | Status byte 1 goes 01 → 02 at the release. After the exposure, byte 3 = `0x40`, byte 4 = `0x04`/`0x02` and byte 5 = `0x01` [C values; meanings G] |
| CPU→DSP | `43` (24 B) | Needed at step b. The script sends Tv `0x38`, Av `0x28`, Sv `0x30` (APEX×8, [G]) |
| CPU→DSP | `49` (23 B, zeros) | Needed at step i. `47` raises the same event (`0xA0010`), untested |
| DSP→CPU | `03 04 00 11 00 11` | Shots remaining 0x12 → 0x11, sent after the shot |
| DSP→CPU | `45 00` | Seen only in runs where a wait timed out. It is a request for message 0x45 (battery), which the DSP table doesn't know [C seen; meaning L] |

- **The DSP sends no dedicated release command to the body.** The handshake is all GPIO and external-interrupt lines plus the `01` status bytes.
- The body side of these lines (which body pins, the mirror and shutter state machine) is **not traced**. `kx-bodycpu.md` §3 has the body's CPUCOM tables. The reply sizes for DSP commands `0x70–0xBF` are in the RX table at `0xE5584`.
- **Not needed:** State (`40`) with the exposure-flag bit; `4A`/`4B`/`4C` Lv. Whether a real body sends them during the release is open.

### 2.3 Script format extension (`BodyCpu`, `KxDevices.java`)

| Line | Meaning |
|---|---|
| `at STEP: ACTION` | as before; ACTION may now also be an action below |
| `after CC [+DELAY]: ACTION` | as before, with an optional delay in steps |
| `when 5A7.B=V [@MINSTEP] [+DELAY]: ACTION` | **new:** fire once when the DSP drives GPIO `0x5A7` bit B to V (after MINSTEP), DELAY steps later. Several lines may share one trigger |
| `int N V` | **new action:** set the DSP external-interrupt line N to level V (through `FrInterruptController.setExternalInterruptChannelValue`). Line 0's level also reads back as `0x5A7` bit 0 (`PIN_LINES`) |
| `pulse N` | **new action:** 0 → 1 → 0 in one step: one rising and one falling edge |

- `BodyCpu.dynamicReply` (`BiFunction<cmd, data[], reply>`) is a hook for content-dependent replies. It is unused, because the release needs none.
- Scripts: `~/pentax-kx-hacks/agents/release/scripts/release-only.txt` (commented, release part only) and `release-full.txt` (= `~/pentax-kx-hacks/sim/cpu-msgs.txt` + the release part).

## 3. Capture hardware

### 3.1 Raw frame in SDRAM [C]

| Item | Value |
|---|---|
| Address | physical **`0x0ACA1E00`** (CPU `0xCACA1E00` / `0x8ACA1E00`) |
| Size | **4352 × 2868** pixels: exactly the PEF raw area |
| Line stride | **6528 bytes** = 4352 × 12/8, i.e. **12-bit packed** |
| Sensor window | x = 76, y = 10 (`+0x42`/`+0x44`); the sensor array is 4672×3104 (GetImageSize id 0) |
| Bayer order | **BGGR** from the top-left. dcraw gives K-x `0x16161616` [L], the KxPef preview looks right [C], and KxImageProc with `ipCfa=BGGR` gives correct colours from the firmware's own WB and matrix [C] |
| Packing | Two pixels in 3 bytes, MSB first: P0[11:4] \| P0[3:0]P1[11:8] \| P1[7:0]. This is **[G]**, but KxImageProc assumes the same order |
| Black level | Not subtracted. Samples are as in the PEF (black ≈ 48 per makernote 0x200, [G] whether the real hardware writes OB-clamped data) |
| After the frame | `0x0BE7CC00…0x0BE80C00` (16 KB) is the second write DMA `0x4000D0xx` (+0x68/+0x6C): OB or line data [G]. Not filled |
| Development input | The YCC job reads the same buffer, with height 2848 (`0x40128110` = 0xB34 incl. a 0x14 margin) |

### 3.2 Sensor-input DMA `0x4000C000` [C unless marked]

| Reg | Meaning |
|---|---|
| `+0x00A` | **Sync interrupt control.** Bit 15 / bit 14 = enable of sources `0x8000000B` / `0x8000000C`; bit 7 / bit 6 = their status. Clear by writing enables \| status bit (`0x1052DE38`). Source 0xB → capture method `0x103F8C8E` (frame counter `+0xA40`, flag `+0xA58` bit 1) = **VD** [L] |
| `+0x008`, `+0x010…+0x01E`, `+0x100…+0x18E` | Front-end set-up (0x3210 nibble maps, 0xFFF clip, …) [C writes, meaning G] |
| `+0x200 + 0x100·k`, k = 0…5 | **six write channels "C2…C7"**, event sources `0x8000000D…0x80000012` |
| `+0x10` | interrupt enable, bits `0x9000` |
| `+0x12` | status, W1C, bits `0x9000`. **`0x8000` = frame done**; an ISR seeing `0x8000` sets `+0xA28` = 1 |
| `+0x40` | control: `0x0428` idle; `0x4000` = start (only C2 is started for a still) |
| `+0x42`/`+0x44` | window x/y |
| `+0x48` | destination (physical) |
| `+0x4C`/`+0x4E` | lines / pixels |
| `+0x50` | stride |
| `+0x54…+0x64` | second geometry set: 0xB34, 0x1100, 0x101, `0x80000000`/`0x40000000` alternating per channel, `0xF0000000` [G: lane interleave] |

- **Interrupt:** FR 36 → `0x103EB430` (index FR−16 = 0x14) → `0x103ECA80` reads `0x4000C212`…`C712` → `0x103ED392` posts `0x8000000D+k` with the status bits → `0x103F6530` vtable +0x78 = `0x103F8CBC`.
- **When all channels expected in `+0xA2C` are done:** `0x103F9DE2` (statistics), then `0xD00005` to CaptureProcess.

### 3.3 Other blocks programmed for a still [C writes, meanings G]

| Block | What is written |
|---|---|
| `0x4000D000 + 0x100·k` (4×) | +0x40 control (start 0x1000), +0x68/+0x6C addresses |
| `0x4000E000 + 0x100·k` (4×) | +0x20 ctrl 0x100, +0x22 0xFFF, +0x24/26 0x4C/0x0A (window), +0x28/2A 0xB34/0x10D4 (2868 × 4308), +0x2C 0x000F27A0/0x000F0090 |
| `0x40000000`, `40004000`, `40008000`, `40010000` (+0x02 start, +0x04, +0x06 status) and `0x40003000`, `40007000`, `4000B000`, `40013000` (+0x00…+0x16, +0x40) | the AFE / OB-clamp chain. `0x40003018…3E` are read back after the frame (OB statistics) |
| SIO3 (port 3, `0x94`, CS `0x5AA` bit 1) and SIO1 (`0x74`, CS bit 0) | sensor (IMX038) / AFE register writes, `02 aa vv` style triplets, before the exposure and after INT3 |
| External-interrupt bank 2 at **`0xB0` (EIRR) / `0xB1` (ENIR)** | K-x specific; the Nikon model has its bank 2 at 0xF0. Channel 2 is enabled together with `C00A` bit 15 |

### 3.4 Interrupt routing used [C unless marked]

| Line | Use |
|---|---|
| FR 16 (INT0) | body exposure line |
| FR 19 (INT3) | body exposure-end line |
| FR 18 (INT2) | the CPUCOM attention line, as before |
| **FR 34** | sensor VD, through external-interrupt object `0x80651680` (bank 2 ch 2 [G mapping]) → listener `0x8062A460` → `0x103EB430` with r5 = 0x12 → `0x103EC9D4` (reads `C00A` bit 7) → `0x8000000B` |
| **FR 36** | write-DMA done (§3.2) |

**`0x401C0000` / FR 39 (`0x104D530A`) is not used by a still capture [C]:** no access during the whole release. It is a small coprocessor:
- `0x104D53CA` copies 64 KB of microcode from ROM `0x10604DC0` to `0x6A000000`;
- commands go through `+0x20`, `+0x40…`; done = `+0x78` bit 15, enable `+0x7A`;
- it is driven by message `0x10E8001`;
- dust removal or live view [G].

## 4. Device model: `KxSensor` (+ `KxPef`)

- **`KxSensor extends KxDevices.Device`,** at `0x4000C000…0x4000C7FF`. It is registered as KxState root `"sensor"`, and `tick()` runs from `KxBoot.tickDevices()`.
  - It models `C00A`, the per-channel `+0x10/+0x12/+0x40` of C2…C7, and the external-interrupt bank 2 at `0xB0/0xB1` (inner class `ExtBank2`, channel n → FR 32+n).
  - **On a channel start:**
    - after `sensorDelay/2`: VD (`C00A` bit 7 if enabled, bank 2 ch 2 → FR 34);
    - after `sensorDelay` (default 2 M steps): it fills the destination with the frame and sets status `0x8000`, and FR 36 stays requested while (status & enable) ≠ 0.
  - Options:
    - `-Dpef=FILE` (default `~/pentax-kx-hacks/ref/raw/RAW_PENTAX_KX.PEF`);
    - `-DsensorChart=true` (a synthetic BGGR bar chart instead);
    - `-DsensorDelay=N`.
- **`KxPef`:** a big-endian TIFF/PEF reader with the Pentax Huffman decoder (as dcraw's `pentax_load_raw`; table from makernote 0x220).
  - The 4352×2868 frame decodes in about 0.1 s. It also reads black (0x200) and WB (0x201).
  - `java KxPef file.pef out.png` writes a half-size preview.
  - **The real PEF is used. The synthetic chart is only a fallback.**
- **Not modelled:** the D0 DMA tail, the `0x4000E` and `0x40000000` chains (plain registers), and the OB statistics (`0x40003018…` read 0, so the firmware sees OB = 0).

## 5. Fixes outside the capture path

- **USB stubs:** with the old `kx-stubs.txt` (no `5A3 A0`), a SW-S made the firmware hang polling USB `0x68000000` bit 3 (`0x104A7162`, unbounded). With `5A3 A0` that path is never reached, so no USB stub is needed. If it comes back, `68000000 0 FFFFFFF7` and `68000008 0 FFFF7FFF` get past it [C].
- **New trace option** in `KxBoot`: `-DfnList=~/pentax-kx-hacks/decomp/analysis/functions.txt -DfnFrom=A -DfnTo=B [-DfnMax=N]` prints `FN step pc rp r4 r5` for every entry to a known function. This is how the whole chain above was found.

## 6. Hand-off to development (jpeg agent)

The message word at request `0x805D975C+8` (`-Dwatch`) shows the BackEnd sequence after the frame [C]:

| Step | Message | Set by → read by |
|---|---|---|
| 345.05 M | `0x10E0001` | `0x103E3C5E` → `0x103A6BC6` |
| 345.11 M | `0x1180001` | `0x103E3C16` → `0x103A7C5C` |
| 345.43 M | **`0x608001`** (pre-stage) | `0x103E3CCC` → `0x103B9C0E`. It finished by itself in about 0.5 M steps, with nothing unmodelled to wait for |
| 345.94 M | **`0x600001`** | `0x103E3D44` → `0x103A7758` (YCC service `0x103A7726`) → **tuning `0x103C360E` runs for the first time** (`0x103A780E`) → driver `0x103E83B2` at 346.38 M |
| after | `0x10E0001` | → `0x103BA124` |

- **The senders are `0x103E3Cxx…3Dxx`. `0x103D507A` was not entered in this run.**
- **First YCC job** (`IPU job #1`):
  - input `CACA1E00`, 4352×2848, stride 6528, fmt 1, depth 7;
  - out1 Y = `CD860800` / 4352, Cb = `CE454800`, Cr = `CEA5F800` / 2176; out2 `CF051000` 1088×712; enable `0x0311`;
  - firmware-computed WB `1EE/104/104/179`;
  - matrix `[424 −130 −38 / −39 403 −108 / 0 −134 390]`, LUT C000.
- **JPEG products:**
  - two 536×356 encodes;
  - **the 4288×2848 main image** (7,028,319 B);
  - 80×60 thumbnails;
  - a 640×480 screennail;
  - three 160×120 encodes.
  - Then the FAT write.
- **None of this touches `0x4006xxxx`,** so there is no clash with KxGfx.

## 7. Required fix in `KxImageProc` (jpeg agent's file)

- **Problem:** `tick()` set status `(en & 0x1F01) | 0x0300`.
  - The ISR `0x103E8318` maps status bit 8 → `0x200001` (r6 = 1), bit 9 → `0x200001` (r6 = 0), bit 10 → `0x200002` (r6 = 1), bit 11 → `0x200002` (r6 = 0), bit 12 → `0x200003`.
  - The service `0x103A76B2` sets `svc+0x34 = 1` for r6 = 0, which means "another pass".
  - So bit 9 makes the driver loop restart the job forever: 1,500 identical jobs.
- **Fix** (`diffs/KxImageProc.merged.diff`): `status |= 0x0100 | (en & 0x0400)`.
  - That reports only "frame end" for out1, and for out2 when enabled.
  - Bits 9/11 are probably "band end, more to come" [L].
  - With the fix, the job completes once, and the main JPEG and the card write follow [C].

## 8. Still guesswork

- The physical meaning of INT0, INT3 and `0x5A7` bit 7, and the real timing between the steps. The delays in the script are arbitrary; only their order is checked.
- What a real body sends besides `43`/`49`: State flags, Lv, 4B/4C, `47`.
- The 12-bit packing order; whether the raw is OB-clamped; what C3…C7 and the D0/E0 chains do.
- External-interrupt bank 2 channel → FR mapping (ch 2 = FR 34 works, others untested).
- The values in `43` Ae: the firmware's WB and matrix came out sensibly anyway.
- The EXIF date is 2009:01:01, because the camera's own clock was never set in this boot (Initial Setting not done).

## 9. Files

- `~/pentax-kx-hacks/agents/release/src-r2/`: `KxSensor.java`, `KxPef.java` (new); `KxBoot.java`, `KxDevices.java` (full files on base r2).
- `~/pentax-kx-hacks/agents/release/src-merged/`: the same rebased on the current `~/pentax-kx-hacks/sim/src`, plus `KxImageProc.java` with the fix.
- `~/pentax-kx-hacks/agents/release/diffs/`:
  - `KxBoot.r2.diff`, `KxDevices.r2.diff` (against `base/r2`);
  - `KxBoot.merged.diff`, `KxDevices.merged.diff`, `KxImageProc.merged.diff` (against the current `~/pentax-kx-hacks/sim/src`).
- `~/pentax-kx-hacks/agents/release/scripts/`: `release-only.txt`, `release-full.txt`, `check_dcim.sh`.
- `~/pentax-kx-hacks/agents/release/IMGP0001_sim.jpg`: the file the simulated camera wrote. It is a development of a third-party sample PEF, so keep it local.

---

## S. Taking pictures as an input: `KxRelease`, `shoot`, card checks (agent "shoot", 2026-11-06, baseline r5)

Files: `~/pentax-kx-hacks/agents/shoot/`, with `src/` (full tree), `diffs/*.r5.diff`, `scenarios/`, `shots/` and `state/`. Tags as above: **[C]** ran it or read the code, **[L]** likely, **[G]** guessed.

### S.1 What a shot is now

- **What counts as a shot.** `KxInput.press(FULL)` is a shot. That covers GUI Shift+space, the scenario commands `press FULL` and `shoot`, and direct `KxInput.press(Button.FULL)` calls.
- **`KxRelease` plays the body side automatically**, on every full-press edge:
  1. It waits for the DSP's ready edge (`0x5A7` bit 7 high → low) = t0.
  2. t0 + 2.0M: INT0 high.
  3. t0 + 2.1M: `43` Ae.
  4. t0 + 6.0M: INT0 low.
  5. After the shutter time: an INT3 pulse.
  6. 2M later: INT0 high (readout).
  7. When `KxSensor` reports the frame, + 2.7M: INT0 low, then + 2.9M: `49`.
  8. It polls the card (`KxCard`) until a new complete DCIM file appears. [C]
- **Hooks:**
  - `KxInput.update()` → `KxRelease.switches()`;
  - `BodyCpu.write()` → `KxRelease.pin()` (bit 7 changes only);
  - `KxBoot.tickDevices()` → `KxRelease.tick()`;
  - `KxBoot.main` → `KxRelease.install(bodyCpu, sd0)`.
- **When it is off:** `-Drelease=false`, and also with `-DbodyCpu=emulated`.
- **Scripted runs are unchanged.** `release-full.txt` / `capture-test.sh` still pass with 7,091,103 B. Their 41 frames bypass `KxInput`, so the sequencer never arms. [C]
- **Exposure values (`43`)** follow a P-mode program [G]:
  - Sv from `-DshootIso` (default 200), scene `-DshootBv` (default 6).
  - Av = Ev/2 − 1, clamped to f/3.5…f/16. Tv = Ev − Av, clamped to 1 s…1/4000.
  - `-DshootAe=TV,AV,SV` forces the values.
  - The defaults give exactly the old `38 28 30`, so stock files stay byte-identical. [C]
  - The shutter-open time scales with Tv (2^−Tv s at 67 M steps/s, at least 1M).
  - The DSP's `05` settings frame is logged with every release, but its exposure fields are not decoded. One observation: byte 27 is `0x10` with Image Tone Bright and `0x60` with Monochrome [C value; meaning G].
- **Battery poll answered.** The DSP polls the battery about every 4.6 s (DSP cmd `45`, no data). The sequencer answers with `45 02 00 03 00 …` (values [G]; `-DbatteryReply=HEX|none`).
  - This alone did not fix the configured-camera bug.
  - With it on, no low-battery or power-off was seen.

### S.2 Why the configured camera never released (the film-sim bug) [C]

- **Rule found:** the DSP only starts a release from a half-press made while the shooting screen has the keys.
  - The current screen is `*(0x806553E4)`. Its key handler is the vtable entry at +0x108, i.e. the function pointer at `vt+0x10C`; the dispatcher is `0x10452AFC` → `0x101E534E`.

| Screen | Key handler | Half-press → release? |
|---|---|---|
| Black idle (unconfigured camera at boot) | `0x10212B2E` | yes. Runs `0x101E5D7E` → … → `0x103B0006` → `0x103F1802` (capture preparation) |
| Select AF Point dialog (OK from the status screen) | `0x1035F060` | yes |
| **Status screen** (configured camera at idle, and also after any review) | **`0x1022346A`** ("not handled" stub) | **no** |
| Review of the last shot | `0x10208030` | no; the half-press only leaves the review (→ status screen) |

- **What fails, from the status screen:**
  - SW-R still reaches `0x103FFE60` / `0x10400000`.
  - CaptureProcess (task 41, flag `0x3C`) is never woken. In the good case it wakes about 0.5M later and runs `0x10403D2E` / `0x1040358A`.
  - So `0x104016B0` and the ready edge never come.
- **A half-press on the status screen also spoils the attempt.** An OK pressed afterwards does not rescue it; the OK must come before the half-press.
- **Ruled out by experiment:**
  - settings tables (all four 297-byte copies and `0x44C1/2` reverted to factory);
  - lens (`48` path identical);
  - AF/MF lever;
  - a `44` Af "in focus" message;
  - battery reply;
  - SW-S lead time (10M / 30M / 60M);
  - a double half-press.
- **Same cause for the old "2nd shot fails" on the unconfigured camera:** after the review, the camera is on the status screen.
- **Workaround in the sequencer:** `KxRelease.prepareShutter()` runs as a `KxInput` action before every half or full press.
  - Status screen → tap OK, wait 40M.
  - Review, menu or any other non-shooting screen → a short half-press, wait 40M.
  - Then it checks again (at most 4 rounds).
  - The new `KxInput.pushFront` inserts these actions ahead of the queue.
  - `-DshootStatusFix=false` turns this off; `-DshootStatusPause=N` sets the wait.
- **Why the status screen behaves this way is still open** [G: a display or LCD-off completion event the simulator does not model].
- **Without the sequencer:** tap OK and wait 40M before the scripted `41 FE`.

### S.3 Input details [C]

- **`press(FULL)`** first sends SW-S alone and holds it for `-DshootHalf` (default 30M), then SW-S + SW-R.
  - A single frame with both bits only acts as a half-press.
  - `release(FULL)` also lets go of that implicit SW-S.
- **`KxInput.pause(steps)`** holds back the next queued action (internal `delayUntil`).
- **Timing per shot:**
  - First shot from the black screen: about 113M steps from `shoot` until the file is complete (7 MB write).
  - Later shots: about 232M steps (leave the review, then OK, 40M waits, 30M SW-S lead).
  - On the Mac at ~35 MIPS that is 3–7 s per shot.

### S.4 Scenario commands (`KxScenario`) [C]

| Command | Meaning |
|---|---|
| `shoot [TIMEOUT]` | Full press through `KxInput`. Releases the button after the exposure, then blocks until a new complete file is on the card. Counts as an expect. Default timeout 400M. Fails when the DSP never signals ready (`-DshootReadyTimeout`, 300M) |
| `expect-file PATH\|last [size=N] [size>N] [size<N] [chroma<X] [chroma>X] [absent]` | Checks a file on the `-DsdImage` card. `last` = the file of the last `shoot`. Chroma = mean √(ΔCb²+ΔCr²) of the decoded JPEG, from raw YCbCr via ImageIO `readRaster`, 1:8 subsampled; 0 = grey |
| `expect-files N` | Number of non-empty files in the DCIM sub-folders |
| `card-get PATH\|last NAME` | Copies a card file to OUT/NAME |

- **`KxCard`:** a read-only FAT32 reader on the card file (MBR or bare volume, 8.3 names).
  - Command line: `java -cp build KxCard card.img ls | get PATH OUT | chroma PATH`.

### S.5 Monochrome through the menu [C]

`scenarios/configured_mono.scn`, run with configured flash and a card:

1. Keys: MENU, DOWN, RIGHT ×8 (Custom Image → tone row → Monochrome), OK, OK, MENU, MENU.
2. `shoot`.
3. Result: `DCIM/100_1105/IMGP0001.JPG`, 4,037,811 B (with the PEF), 4288×2848, mean Y 97.4, **chroma 0.00** (|Cb| = |Cr| = 0.00).
   - The same scene in Bright has chroma ≈ 48.
   - So the menu setting reaches the firmware's own development in a real capture.
4. On the box (no PEF, so the synthetic chart): 668,572 B, also chroma 0.00.

- Shots: `shots/mono_IMGP0001.jpg` (the file from the card), `mono_review.png` (the LCD after the shot), `mono_menu.png`.
- **The folder is `100_1105`:** the configured camera's clock follows `-DrtcTime`. The unconfigured camera writes `100_0101`.

### S.6 Playback [C up to the message; cause G]

- **SD fix:** `KxSd.dmaAddr` mapped every DMAC address into SDRAM.
  - Playback reads the file header with PIO plus a DMAC copy to internal RAM `0x6A02F700`.
  - That landed at `0xCA02F700`, so the header was lost.
  - Fixed: only SDRAM addresses (top nibble 0/8/C) are remapped.
- **After the fix:** PLAY (CpuSwitch byte 2 bit 5) enters playback, and the firmware reads the whole 7 MB file and the screennail area.
- **It then shows "This image cannot be displayed"** (`shots/playback_cannot_display.png`). Before the fix it showed the same message after reading only 4.5 KB.
- **No photo decode is started on codec `0x40030000`.** Only UI resource decodes appear. So the firmware rejects the file while parsing it.
- **Suspects [G]:**
  1. The 160×120 IFD1 thumbnail is cut at 8192 B with no EOI. `KxJpeg` truncates it on all three quality-loop attempts (12,582 / 9,707 / 9,499 B > 8192). The same truncation is what film-sim saw on big main images (7,118,624 B files with a grey band: main stream capped at the 7,055,872 B buffer).
  2. No DRI/RST markers in the `KxJpeg` stream (`+0x05/06` might be the restart interval).
  3. A field in the Pentax makernote.
- **Next step:** trace the playback parser after the file read (`fnList` from the PLAY frame).

### S.7 KxJpeg buffer overflow (from the film-sim report)

- **`KxJpeg.encode()`** truncates silently at `+0xF24` × 512 bytes. It then reports the byte count = the buffer size and the normal "done" status bits.
- **The firmware has a quality loop:**
  - two 536×356 trial encodes (q 2, then 1) before the main image;
  - three tries for the 160×120 thumbnail with coarser tables.
- **The overflow or "buffer full" status bit the real hardware would raise is not known.** The ISRs `0x103ECFB8` / `0x103ED096` only forward the raw status (events `0x80000020…24`) to `0x103ED392`. So a correct fix needs the encode-done consumer traced. That belongs to the jpeg/tune owner.
- **Our encoder may also be less efficient than the Pentax hardware.**

### S.8 Save-states and the card (workflow) [C]

- **The card image is not in a snapshot** (`sd.img` = `RandomAccessFile`, skipped).
- **The firmware caches FAT state.** So the card used with `-DloadState` must be byte-identical to the card at the save step.
- **At idle the configured camera does not write the card** (first write at the first shot). So a fresh copy of `~/pentax-kx-hacks/sim/sd/card.img` is the right card for a snapshot taken before any shot.
- **Make the snapshot:**
  - `-Dflash=COPY_OF eeprom_configured.bin -DflashOut=… -DsdImage=COPY_OF card.img -DsaveState=state/idle420_configured_card.kxs -DsaveAt=420000000`
  - It is idle on the status screen, and `KxRelease` is idle.
  - `scenarios/capture-suite.sh` makes it if missing.
- **Use it:**
  - `-DloadState=… -DsdImage=FRESH_COPY_OF card.img`, plus `-Dflash=… -DflashOut=…`. Flash contents travel in the snapshot's memory; passing `-Dflash` only matters for writing it back.
  - Then `shoot`. `scenarios/snap_shoot2.scn`: IMGP0001 + IMGP0002 [C].
- **For a snapshot taken after shots,** copy the card at the same moment, and take it only while `KxRelease` is idle and the write has finished. `KxRelease` re-counts the card files on the next press after a load.

### S.9 Regression

| Script | Where | What | Result |
|---|---|---|---|
| `scenarios/capture-suite.sh` | Mac, about 53 s | `shoot_three`, `configured_mono`, `snap_shoot2` | CAPTURE SUITE PASS [C] |
| `scenarios/capture-box.sh` | box, via `boxrun.sh` agent `shoot`, 15 MIPS | `shoot_three` + `configured_mono`, each with its own card copy | see the final report |
| `scenarios/capture-test.sh` (copy using this build) | Mac | old scripted release | PASS 7,091,103 B [C] |

- **Size checks in the box scenarios are lower bounds.** The box has no PEF (keep it local), so it captures the synthetic chart (stock 904,047 B per shot).
- The exact stock size is checked by `capture-test.sh` on the Mac.
- Other scenarios:
  - `configured_shoot2.scn`: two shots from the status screen [C pass];
  - `playback.scn`: shot, then PLAY, with screenshots;
  - `cfg_ok.scn`: the manual OK-first recipe without `prepareShutter` (passes with `-DshootStatusFix=false` too [L]).

## D. DNG as raw input: `KxPef` + `KxLj92` (agent "dng", 2026-11-06, baseline r6)

Files in `~/pentax-kx-hacks/agents/dng/`: new `src/KxLj92.java`; changed `src/KxPef.java`, `src/KxDevelop.java`, `src/KxSensor.java` (diffs against `base/r6` in `diffs/`). No other files touched.

- **`KxPef` opens PEF or DNG** (same fields: `raw[]`, `width`, `height`, `black`, `wb[]` R/G/G/B in makernote scale). New fields: `dng`, `blackCfa[4]` (per CFA position `(y&1)*2+(x&1)`), `white`, `cropX/Y/W/H` (DNG DefaultCrop, −1 for PEF), `info`.
  - DNG: walks IFD0, SubIFDs and the IFD chain to the IFD with NewSubfileType 0 and Photometric 32803. Strips or tiles; compression 7 (LJ92, `KxLj92`) or 1 (8/16-bit or bit-packed). LinearizationTable and ActiveArea are applied. Either byte order.
  - CFA from 0x828E (2×2 only) is normalised to BGGR by dropping the first row and/or column, so `KxSensor`/`KxImageProc` (BGGR) need no change. BlackLevel 0xC61A per BlackLevelRepeatDim 0xC619; WhiteLevel 0xC61D; WB = 8192 / AsShotNeutral, else makernote 0x201 from the Pentax DNGPrivateData.
  - `java KxPef FILE [out.png]` prints the format; for a DNG it also writes `out_ref.png` (the embedded JPEG preview) and the luma-correlation offset of the preview inside the raw.
- **`KxLj92`:** SOF3, 1–4 interleaved components, precision 2–16, predictors 1–7, point transform, several DHTs, DRI/RSTn, byte stuffing. Round trip against an independent encoder (`tools/Lj92Test.java`): 1008/1008 cases pass (P 8/12/14/16, N 1–3, all predictors, restarts 0/7/40 MCUs incl. mid-line, pt 0/2, short and 16-bit Huffman codes) [C].
- **The K-x in-camera DNG (`IMGP6431.DNG`, fw 1.03)** [C, decoded]: IFD0 = 160×120 thumbnail; SubIFD0 = raw 4352×2868 (same as PEF), LJ92 12-bit, **2 components × 2176**, predictor 1, no restarts, one strip; CFA 2,1,1,0 = **BGGR** (no shift); BlackLevel 2×2 = **1, 9, 9, 0** (B, G, G, R; the makernote 0x200 has the same values, the PEF has 48); WhiteLevel 4094; DefaultCrop **(10,10) 4288×2848**; AsShotNeutral → WB 10656/8448/8448/25344 (equals makernote 0x201). SubIFD1 = 4288×2848 JPEG.
  - **The DNG data is already black-subtracted** and its 54 rightmost columns are not optical black (mean 700–1600; the PEF's last 12 columns read 48).
  - Decode 0.14 s. Half-size demosaic vs the embedded preview: luma correlation **0.990 at offset (10,10)**, i.e. exactly DefaultCrop, same orientation [C].
- **`KxDevelop` (`-DdevRaw=`)** now uses `KxPef`; its private `Pef` class is gone. Black is subtracted per CFA position. For a DNG whose DefaultCrop is 4288×2848 the crop origin (10,10) replaces the centred (32,10).
  - PEF unchanged [C]: old and new decoders give identical `raw[]`, black and WB; `dev_IMGP0001.JPG` from `-DloadState=boot200_stock.kxs -DdevTest=1 -DdevRaw=RAW_PENTAX_KX.PEF` is 2,417,579 bytes, cksum 1271165837, byte-identical to the r6 build.
  - DNG: same command with `IMGP6431.DNG` → 4288×2848 JPEG, 4,991,269 bytes, cksum 2533590274; colour and framing match the camera's own preview by eye [C].
- **`KxSensor`:** `-DsensorRaw=FILE` (PEF or DNG; `-Dpef=` still works, default unchanged). A DNG gets a pedestal: `sample − blackCfa + sensorPedestal` (default 48 = PEF black), clamped to 12 bits, and the 12 rightmost columns are set to the pedestal (they are OB in the PEF) [G: what the firmware expects from OB/black is not known; the OB statistics registers still read 0].
  - `capture-test.sh` (copy in `~/pentax-kx-hacks/agents/dng/scenarios/`, using the dng build) with the default PEF: **PASS 7,091,103 B** [C].
  - With `EXTRA=-DsensorRaw=…/IMGP6431.DNG`: the firmware writes IMGP0001.JPG, 4288×2848, 4,845,177 B. The content is right; the colour is strongly orange because the firmware's capture path uses its own WB (the shot is tungsten-lit; the DNG's AsShotNeutral is not passed to the sensor path) [C run, cause G].
- **Not handled:** non-2×2 CFA (X-Trans etc.), LinearRaw DNGs, BlackLevelDeltaH/V (reported in `info`, ignored), lossy DNG, multiple-scan LJ92, DNG opcodes (lens corrections), sizes other than 4352×2868 are resampled by `KxSensor` (nearest, CFA phase kept) as before.
