# K-x capture memory and continuous shooting (map1 agent "map-mem", topic capture-mem, 2026-11-06)

Question M5 of `kx-roadmap.md`: SDRAM layout of the capture buffers, how burst depth is decided, what serialises between frames, and where a deeper buffer or faster clearing could come from. Firmware 1.03, simulator base r9 plus the small hooks in `~/pentax-kx-hacks/agents/map-mem/diffs/`.

Tags: **[C]** confirmed (run in the simulator or read in the code), **[L]** likely, **[G]** guess. Step counts are emulated instructions. None of them is a real-hardware time: the develop, JPEG and card models finish with arbitrary delays.

## 0. Summary

- **SDRAM is 256 MB** [C]. 247 MB of it (`0xC0900000–0xCFFFFFFF`) is one µITRON variable-size memory pool, "pool 0", which holds every image buffer. Code, data, stacks and the small pools use the low 9 MB.
- **At the top of pool 0, 65 MB is fixed at boot** [C]: two YCC development sets of 26.9 MB each, plus display and UI buffers. That leaves **190.4 MB (`0xC0900000–0xCBE97000`) for frames**. Frames are allocated downwards from `0xCBE97000`.
- **No table or constant gives the burst depth** [C for the gate, L for "no other limit"]. Before each frame, CaptureProcess tries to allocate a worst-case set of buffers. If the allocation fails, it sleeps 10 ms and tries again. The DSP drives the ready line (`0x5A7` bit 7 low) only after the allocation succeeds. Burst depth is therefore 190 MB divided by what each stage still holds. That in turn depends on how fast development and the card drain the frames.
- **Per-frame footprint** [C]:
  - every format: raw region 18.8 MB, held until the frame is developed;
  - JPEG: output block 7.16 MB, held until the file is written;
  - RAW/DNG: a second 18.8 MB **RAW file buffer** plus a 1.6 MB output block, both held until written;
  - RAW+: both of the above.
  - The next-frame gate needs **31.8 MB free** (raw region + 12.95 MB worst-case output).
- **The spec numbers come out of this arithmetic** [C, from the simulator]:
  - RAW with nothing developed during the burst gives exactly **5 frames**: the 5th blocks waiting for its RAW file buffer.
  - JPEG with nothing developed gives **7**.
  - JPEG with development keeping up and the card the bottleneck gives about **(190 − 32) / 7.16 ≈ 22**. The published **17** sits between those two [L].
- **The frame rate is not DSP-bound** [C in the simulator]: with memory available, the DSP asserts "ready" about **0.11 M instructions** after a frame's readout completes. The 4.7 fps come from the body: mirror, shutter, charge.

## 1. Memory map

### 1.1 Pools (`MemPoolTable` at `0xC0009C6C`; 6 entries of `{used, start, end, id, size}`) [C, RAM dump]

| Pool | Range | Size | Use |
|---|---|---|---|
| 0 | `0xC0900000–0xCFFFFFFF` | 0x0F700000 = 247 MB | image pool: every capture, develop and display buffer |
| 1 | `0x80700000–0x808FFFFF` | 2 MB | |
| 2 | `0x80300000–0x806FFFFF` | 4 MB | objects: capture requests (16,744 B each), messages |
| 3 | `0x80200000–0x802FFFFF` | 1 MB | (task stacks sit at `0x802Bxxxx–0x802Fxxxx`) |
| 4, 5 | `0x6A015800` (6 KB), `0x6A017000` (100 KB) | | internal SRAM |

- **Allocation path:** `0x104E0B80` → `0x101AEB58(table, size, pool)` → `pget_mpl` (`0x100FDD1C`, non-blocking).
- **Free path:** `0x104E0BA6` → `0x101AEBA0`, which finds the pool by address and calls `rel_mpl` (`0x100FAE84`).
- The kernel hands out blocks top-down.

### 1.2 Fixed allocations in pool 0 after boot [C, probe trace `work/bootalloc.txt`]

| Range | Size | What |
|---|---|---|
| `0xCD83E800–0xCF1E5D00` | 26,899,712 | YCC set A (`0x103E4F7A`, from CaptureProcess init `0x104013DC`) |
| `0xCBE97000–0xCD83E500` | 26,899,712 | YCC set B. Table `0xC0607BF0` = `{busy, addr, size}` ×2; consecutive frames alternate A/B [C] |
| `0xCF308400` | 3,670,016 | `0x103938BC` (display) [G] |
| `0xCF735400`, `0xCF898C00` | 1,152,000 ×2 | 2 × 720×480×… frame buffers (`0x101B89F0`/`0x101B8A48`) [G: LCD/OSD] |
| `0xCFC0F800` and smaller | ~6 MB | UI / font / OSD buffers (UI buffer `0xCF378C00` lies in this area) |
| **free for frames** | **`0xC0900000–0xCBE97000` = 190,410,752 B** | |
| at idle, already taken | `0xCACA1800` 18.8 MB + `0xCA046C00` 12.95 MB | first frame's reservation, made at idle by `0x104016B0` |

**YCC set layout** (set A; set B is the same at `+0` = `0xCBE97000`) [C, `0x103E0B46` and register watch]:

| Offset | Plane | Size |
|---|---|---|
| `+0x22000` | Y | 4352×2848 |
| | Cb, Cr | 2176×2848 each (4:2:2) |
| | out2 | 1088×712 |
| | screennail planes | 640×480 |
| | thumbnail planes | 160×120 |

### 1.3 Per-frame buffers (sizes from `0x103D9E38` / `0x103DF814` for L★★★ 12 M) [C]

| Request field | Size (B) | Contents | Allocated by | Freed |
|---|---|---|---|---|
| `+0x68` raw region | 18,822,400 (`0x11F3500`) | header 0x600, then **raw 4352×2868 12-bit packed, stride 6528 = 18,722,304** (DMA target `0x4000C248` = region + 0x600), OB tail 16 KB, margins | gate `0x104016B0`, then exactly at capture `0x1040235E` | after development (`0x103E45CC`, BackEndService) |
| `+0x78` output block (JPEG) | 7,162,912 | thumbnail 8 KB @+0; screennail 40 KB @+0x2000; main JPEG bitstream 7,055,968 (`+0xF24` = 0x35D5 pages) @+0x1A100; header area 57,600 | same | after the file is written |
| `+0x78` output block (RAW, PEF or DNG) | 1,614,272 | thumbnail + 1.5 MB full-size preview JPEG (`+0x8FC`) + header | same | after write |
| `+0x78` output block (RAW+) | 8,670,240 | both of the above | same | after write |
| `+0x70` RAW file buffer | 18,822,400 | Huffman/LJ92-compressed raw (worst case = uncompressed size) | `0x10403286`, **after readout, blocking** | after write |
| `+0xA8` worst-case output | 12,954,208 | main JPEG worst case 11,339,936 + preview + thumbs + header; **used only by the gate** | `0x104016B0` | swapped for the exact size at capture |
| `+0x74` YCC set | 26,899,712 | one of the two fixed sets (`0x103E48B6` kind 2) | BackEndService | after JPEG encode |
| small | 8,192 | `0x103B30D6` | per frame | |

- **Optional post-readout buffers,** allocated only when request flags are set (none in a normal still) [L]. Each is allocated in a blocking 10 ms loop, like the RAW file buffer:

  | Flag | Field | Size | Allocator |
  |---|---|---|---|
  | `+0x4C` | `+0xAC` | – | `0x10403184` |
  | `+0x52` | `+0xB4` | 47,210,496 (W×H×3 rounded to 256) | `0x104031DA` |
  | `+0x56` | `+0xA0` (private YCC set) | 26,899,712 | `0x10403230` |

  Candidates are HDR, multi-exposure and lens correction [G].
- **Bytes per frame in the file:**
  - JPEG L★★★ is about 7.1 MB in the simulator (our encoder) [C]. The firmware's own estimate is 7,121,503 B (`CaptureProcess+0x39C`).
  - Real K-x files: PEF 10.46 MB = 9,170,148 B Huffman raw strip + 1,175,256 B full-size preview + 7.5 KB thumbnail [C, `ref/raw` sample]. DNG 14.36 MB (LJ92, 2 components × 2176) [C].
  - **In the simulator the PEF is only 1,165,610 B**, because the raw-strip encoder is not modelled (§3.3).
  - The remaining-shots estimate assumes about 20.4 MB per PEF/DNG (raw region + output = worst case) and about 27.6 MB per RAW+ (205 and 152 shots on 4 GB) [L].

## 2. How the firmware decides whether another frame fits [C]

CaptureProcess (task 41, priority 9, object `0x805FDCE4`) runs this loop between frames (`0x1040358A` → `0x104015E6`):

1. **`0x10401A04` UpdateRemainingShots:**
   - `BackEndService_EstimateRemaining` (`0x103E3824`, card free space ÷ estimated file size, e.g. 586 on 4 GB) → `this+0x390`.
   - `0x10401E00` packs `(remaining<<16)|remaining` (9999 when `this+0x61C` = 1) into `CpuInfo` field 0x17 (`0x103D204A`), which caps the high half at **200**.
   - The body gets **`03 04 RR RR 00 CC`**: remaining shots, and remaining capped at 200 (probably the viewfinder counter [G]).
   - There is **no separate "burst remaining" number** in the firmware. The 03 frame carries card capacity only [C for the computation, L for "no other"].
2. **`0x10401EA4`:** remaining = 0 → not ready (card full).
3. **`0x1040163C` BufferGate:**
   - An optional throttle sub-object `this+0x368` (counter +0x14 < +0x18 → wait; inactive here) [G].
   - Then **`0x104016B0` ReserveFrameBuffers:** take a request object, compute sizes (`0x103D9E38`), allocate raw region (18.8 MB) and worst-case output (12.95 MB). Both must succeed. On failure, `dly_tsk(10)` and retry on the next loop.
4. **Success → ready line low** → the body runs the mechanics.
5. **`0x1040235E` CaptureFrame:**
   - Frees the reservation and allocates the exact raw region and output block.
   - Sets up the sensor DMA (`0x103F721A` → `0x105313CC` writes `0x4000C248`).
   - After readout, for RAW, allocates the RAW file buffer in a blocking loop (`0x10402B52`).
   - Posts the request to BackEnd.

**Consequences:**

- **A RAW frame can be exposed and then stall CaptureProcess after readout.** It then cannot start the next frame until 18.8 MB is free. This is the RAW limit.
- **Fragmentation matters.** The 12.95 MB block must be contiguous. In the RAW no-write run the 8th reservation failed on that block while the 18.8 MB block succeeded.
- **The 10 ms polling quantum** adds up to 10 ms latency per stall [C].

### 2.1 Measured burst depths (Hi, 4 GB FAT32 card, from the idle configured snapshot) [C]

| Run | Format | Stage stalled | Frames before the gate closed |
|---|---|---|---|
| K_jpg_nodev | JPEG | development never finishes | **7** (7 × 26.0 MB + 31.8 > 190.4) |
| D_raw_nodev, O_dng_nodev | PEF, DNG | development never finishes | **5** (4 × 39.3 MB, the 5th blocks on its RAW file buffer). **Matches the spec "5 RAW"** |
| E_rawp_nodev | RAW+ | development never finishes | **4** |
| C_raw_nosd | PEF | card writes never finish (development instant) | **7** (8th: 12.95 MB block fails) |
| F_rawp_nosd | RAW+ | card writes never finish | 5 [L: allocation trace truncated] |
| L2_jpg_nosd | JPEG | card writes never finish | 15. **Artefact:** remaining-shots fell to 0 because the blocked card made the estimator fail; memory still had room. Memory-only limit ≈ 22 [L, computed] |
| A/H_rawp_norm | RAW+ | development instant, card about 8.4 MB/s emulated (`KxSd` 512 B per 4096 steps) | 5 at full rate, then throttled to the card |
| J_jpg_norm | JPEG | same | 12+ at full rate (no stall within the hold) |
| Q_jpg_dev40 | JPEG | development 20 M steps/frame, card as above | 12 at full rate, then 20–60 M steps per frame; 23 within 600 M |
| G_raw_norm | PEF | same | no stall, **because the simulator's PEF is only 1.2 MB** |

- Frame period in all runs: 14.3–14.4 M steps. This is `KxRelease`'s scripted body timing, not hardware.
- **Pure-JPEG card-bound burst is 17** [L]. It needs development close to the frame rate plus an SD rate of about 8 MB/s: raw regions are released almost as fast as they arrive, and the 7.16 MB JPEGs pile up.

## 3. Continuous drive: code path and stage order

### 3.1 Tasks [C, task dump + class tags; priority lower = more urgent]

| Task | Priority | Object | Role |
|---|---|---|---|
| 41 | 9 | `0x805FDCE4` CaptureProcess | gate, exposure handshake, readout, post-readout allocations |
| 40 | 6 | `0x80600950` | capture timing (VD/DMA event object `0x80600944`) [G] |
| 33 | 12 | `0x80607AE8` BackEndService | assigns YCC sets and output blocks; releases stages; remaining estimate |
| 34 | 16 | `0xC0056F08` BackEndContractor | sequences one request: `0x10E0001`, `0x1180001`, `0x608001` pre-stage, `0x600001` develop, JPEG, store |
| 9–12 | 13–14 | `0x8060E1FC…` BayerFrameOperation services | `0x608001` pre-stage [L] |
| 14 | 13 | `0xC060E15C` YCC service | develop job on `0x40100000`/`0x40128000` |
| 18 | 14 | `0x8060D108` JPEG service | rate-controlled encodes on `0x40030000`/`0x40150000` |
| 28 | 14 | `0xC060CAF0` StoreImage | EXIF and FAT write |

- All back-end tasks run at lower priority than CaptureProcess, so capture always preempts development.
- **Where `0x5A7.7` is driven:** pin objects `0x80653AF4`/`0x80653A40` of object `0x8062AA00`. The edge is set right after the gate succeeds.
- **Readiness can be withdrawn:** in continuous mode the DSP sometimes raises `0x5A7.7` for about 0.26 M steps after asserting ready. This is the remaining-count refresh after a file close. `KxRelease` must restart the sequence then (handled in the map-mem diff).

### 3.2 Order per frame [C, register watch + allocation probes]

1. **Gate reservation** (CaptureProcess).
2. **Ready edge → body.**
3. **INT3, then readout set-up:** `0x4000C248` = raw region + 0x600.
4. **Readout DMA.** The raw region is held from here.
5. **RAW file buffer allocation** (RAW/RAW+). Can block CaptureProcess.
6. **Request to BackEnd.** CaptureProcess immediately loops to the next gate. The next ready edge comes about 0.11 M steps after frame done.
7. **BackEnd:**
   1. `0x608001` pre-stage;
   2. YCC set A/B assigned;
   3. develop raw → YCC;
   4. **raw region freed**;
   5. RAW only: Huffman encode of the raw into the RAW file buffer on **`0x40090000`** (§3.3);
   6. JPEG encodes from the YCC set into the output block: two 536×356 rate-control trials, the 4288×2848 main, 640×480, three 160×120;
   7. YCC set freed.
8. **StoreImage** writes the JPEG and/or PEF in large multi-block SD writes (9984, 3737, 2020 … sectors).
9. **Output block and RAW file buffer freed**, then the remaining count is refreshed.

**What serialises:**

| Resource | Serialises | Holds |
|---|---|---|
| The single CaptureProcess task | gate, readout, post-readout allocation | – |
| The two YCC sets | at most 2 frames between "developed" and "JPEG done" | 53.8 MB permanently |
| The BackEnd services | one request at a time per service | – |
| The SD writer | one file at a time | – |

### 3.3 PEF / DNG compression [L]

- In RAW mode, once per frame, the firmware starts a job on **`0x40090000`** (`0x10533782`, called from BackEnd `0x103B0054`/`0x103B01E2`) with **13 Huffman code lengths**. That is the PEF 12-bit category table, and the same block the firmware uses to decode fonts and graphics.
- `KxDevices.JpegDecDone` models only decoding. It rejects this job (`unsupported setup n=13 size=0`), so the simulator's PEFs contain no raw strip.
- DNG uses the same buffers. Its LJ92 encoder is not identified [G: also `0x40090000`].

## 4. Where more depth or faster clearing could come from (structure, not milliseconds)

**Fixed:**

| Item | Size or limit | Why it is fixed |
|---|---|---|
| SDRAM | 256 MB | hardware |
| Raw frame | 18.7 MB (4352×2868×12 bit) | sensor |
| YCC sets | 53.8 MB | needed while developing |
| Display / UI | ~11 MB | display |
| Frame rate | 4.7 fps | body mechanics |
| Card write speed | – | the card and SD host |

**Firmware levers, ordered by expected gain [L unless marked]:**

1. **Hold the raw only until development.**
   - JPEG already does this [C]. RAW and RAW+ also keep an uncompressed-size 18.8 MB RAW file buffer until the write.
   - Real PEF strips are about 9.2 MB. Sizing that buffer to a realistic worst case (say 12 MB), or freeing the tail after compression with a shrink/realloc, would give RAW about 7 frames instead of 5 with nothing developed.
   - Writing the raw strip straight from the raw region would save the copy, but needs the compressor to write in place [G].
2. **Tighter gate reservation.** The gate asks for 12.95 MB of worst-case JPEG, but the frame uses 7.16 MB (JPEG) or 1.6 MB (RAW). Reserving the exact size, or the raw region only, gives one more frame in every mode where the gate is the limit. Fragmentation is less likely too.
3. **One YCC set instead of two:** +26.9 MB, about one more JPEG frame or 1.4 RAW frames. The cost is serialising develop and JPEG encode, so clearing gets slower. Probably a net loss for JPEG bursts and a win for RAW-only.
4. **Smaller output blocks.** The 1.5 MB full-size preview inside every PEF is part of the 1.6 MB block. Dropping the full-size preview saves little memory, but less to write per PEF [C sizes].
5. **Faster clearing** comes only from the card path (bigger writes are already used) and from development throughput (a hardware block). The firmware adds a 10 ms poll quantum at stalls and a remaining-count refresh (a card query) per frame, both small.
6. **Lower priority / not worth it:**
   - the pool's low end `0xC0900000` (9 MB below it is code, data and stacks);
   - the 4–5 MB of small display buffers.

**What the simulator cannot answer:**
- real develop, JPEG and SD speeds, so the real JPEG depth of 17 is not reproduced from first principles;
- the PEF/LJ92 encoder;
- body-side burst timing (`KxRelease` has fixed delays);
- whether the real body tolerates the "ready withdrawn" blip.

## 5. How to reproduce

```
cd ~/pentax-kx-hacks/agents/map-mem
python3 -I tools/mkcard.py work/card4g.img 4000      # sparse 4 GB FAT32 SDHC image (32 KB clusters)
NOSNAP=1 CARD=$PWD/work/card4g.img ./run.sh mksnap4g 421 -DsaveState=$PWD/work/idle420_cfg_4g.kxs -DsaveAt=420000000
cp out/mksnap4g/card.img work/card4g_snap.img        # the card must match the snapshot (DCIM created at boot)
SNAP=$PWD/work/idle420_cfg_4g.kxs CARD=$PWD/work/card4g_snap.img ./run.sh K 1000 -Dscenario=$PWD/scn/jpg2_burst.scn \
   -DshootCont=true -DipJobDelay=2000000000 -Dwatch=4000C248:4 -DwatchW=true \
   -Dprobe=101AEB58,101AEB9A,101AEBA0 -DprobeStack=4 -DprobeMax=3000 -DprobeFrom=500000000
python3 tools/allocs.py out/K.log                    # pool-0 alloc/free list with callers
```

- **Scenarios** (`scn/`):

  | Scenario | Drive | File format | Hold |
  |---|---|---|---|
  | `jpg2_burst` / `jpg3_burst` | Hi | JPEG | 260 M / 600 M |
  | `raw_burst` | Hi | RAW (PEF) | 260 M |
  | `rawp_burst` | Hi | RAW+ | 260 M |
  | `dng_burst` | Hi | RAW, RAW File Format = DNG (tab 3, row 6) | 260 M |

- **Menu paths:** drive mode is UP, RIGHT, OK (Hi). File Format is MENU, DOWN, DOWN, RIGHT, DOWN×n, OK.
- **Stalling a stage:** `-DipJobDelay=2000000000` stalls development, and `-DsdDelay=2000000000` stalls the card. The card stall breaks the remaining-shots estimate (§2.1).
- **Simulator hooks** (`diffs/*.r9.diff`):
  - `KxRelease` `-DshootCont=true`: re-arms while FULL is held, and restarts if the DSP withdraws ready before the mirror-up line;
  - `KxBoot`: probe prints r1–r3, r8–r11, r14; `-DwatchW=true -DwatchMax=N`; `-DfnSkip=HEX,…`;
  - `KxScenario`: `dump ADDR LEN NAME` writes `OUT/NAME.bin`.
