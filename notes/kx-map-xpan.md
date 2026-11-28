# K-x XPan (65:24) groundwork: image size, live view, overlays (agent "xpan", 2026-11-06)

Tags: **[C]** ran it in the simulator or read the code, **[L]** likely, **[G]** guess. Baseline `base/r10`; **merged into ~/pentax-kx-hacks/sim as base/r12** (scenarios in `sim/scenarios/xpan/`, patches in `~/pentax-kx-hacks/patches/xpan/`, `scripts/xpan-suite.sh`, part of run-all.sh).
Files: `~/pentax-kx-hacks/agents/xpan/` with `diffs/` (`KxSensor.r10.diff`, `KxImageProc.r10.diff`, `KxDisplay.r10.diff`; regression: the r10 capture suite (6 scenarios) passes with these diffs), `src/` (full tree), `patches/` (**simulation-only**, in-memory `-DpatchFile`), `scenarios/` (+ `README.txt`), `shots/`, `run.sh`/`mk.sh`. Names: `kx-names-xpan.tsv`.

## 1. Image-size path

**Chain [C]:**
1. Camera setting **id `0x4F`** in the settings DB (`0x10379C8E`: byte `db+0x14+0x158+0x2D0+mode*0x430+id`). It holds the **`GetImageSize` id itself** (configured camera, 12M = **1**). At each shot, `0x10379FFA` copies all ids into the BackEnd request's settings store (`0x103787FC`; for the run `store = 0x805DA7F8`, byte `+0xB2+0x4F`).
2. `0x103DF2D8` reads it (`0x10378806`) → `GetImageSize` `0x103D22FC` → **`req+0x25C/0x25E` = output W/H**. If they differ from the developed size `req+0x184/0x186` (4288×2848), `req+0x49` = 1 (resize). If upscaling, also `req+0x4C`, with buffer `req+0xAC = W·H·2+0x40`.
3. `0x103DDB04` builds a resize job → resize service `0x103A53F6` → **`0x103C8272` centre crop**: s = dstW·256/srcW, rows h = (dstH·256/s) & ~1, top = (srcH−h)/2 (made even). Resizer B (`0x400F0000`) then crops and scales the IPU output planes Y/Cb/Cr into `CD858000`/`CE44C000`/`CEA57000`.
4. `0x103E050C` sets the JPEG jobs: **main W/H = `req+0x25C/25E`**; the screennail (640×480) and thumbnail (160×120) come from `+0x8E0`/`+0x8E4` and are **not** affected.
5. **EXIF `PixelX/YDimension` (A002/A003) follow automatically** [C]. The Pentax makernote is identical across sizes (it has no size tag).

**Proof in the simulator [C]** (`scenarios/xpan_shoot1.scn` from `idle420_configured_card.kxs`; the patch forces the id at `0x103DF2FE`):

| Forced id | JPEG | Crop seen | Mean \|ΔY\| against the 3:2 shot cropped |
|---|---|---|---|
| 33 (16:9) | **4096×2304**, EXIF 4096×2304 | rows 218.., step 0x10C | 1.8 (a squash gives 17.6) |
| 23 (1:1) | **2848×2848** | x 720.., step 0x100 | 0.7 |
| 40 patched to 4288×1584 (`sim_xpan_id40.patch`) | **4288×1584, EXIF 4288×1584** | rows 632.., step 0x100 | 0.6 (`shots/xpan_preview.png`) |

- The screennail and thumbnail are byte-identical to the 3:2 shot: the full frame, letterboxed (`shots/screennail_16x9.png`).
- The simulator's resizer model refused widths over 4096. `KxDisplay.RZ_MAX` is now 8191 [M]. **Whether the real resizer B accepts 4288 px is [G].** A safe alternative: skip the resizer and offset the encoder's plane addresses by 632 rows (the stock 3:2 path already encodes 4288 from a 4352-stride buffer without the resizer).

**What a 65:24 entry needs:**
- **Size [C/L]:** a new id 41 = 4288×1584 (1584 = 99·16; the decode validator needs W%16 and H%8 or H%16, both ≤ 0x2000). Cleanest route: wrap `GetImageSize` (if id ≥ 41 return the XPan size, else jump to the original) and repoint its 5 call sites' `ldi:32` (`0x103B6ABA`, `0x103D2572`, `0x103D2736`, `0x103DF318`, `0x10467F0C`). Pentax's own K-r route was a longer table with the bound check raised.
- **Size estimators** `0x103D253E`/`0x103D2702` (shots remaining) special-case the smallest ids 10/20/21/30/31/39/40, so **don't reuse id 40 on hardware**. A new id falls into the generic W·H path [L].
- **Buffers [C sim]:** the resize planes hold up to 12.5 MB Y; 4288×1584 fits. The bitstream buffer (7,055,872 B) fits as well: 5.2 MB in the sim.
- **Menu [G, not traced]:** "JPEG Recorded Pixels" (string `0x101987B4`). The option list, the option → id map (presumably 1/2/4/7 for 12M/10M/6M/2M) and the size icons are graphics, not strings. Value range checks in the settings DB are not found yet.
- **Other consumers of the id:** playback Resize/Cropping (`0x10467EF4`, called from `0x1027xxxx`/`0x1046xxxx`) [L]; `0x103B6A6E` ("Suppre") [G]; the status-screen 12M icon.
- **Screennail/thumbnail:** the stock path letterboxes 3:2; XPan playback needs either that or its own crop.

## 2. Live view in the simulator: works [C]

With the diffs, `scenarios/lv_press.scn` shows the PEF scene live on the LCD through the firmware's own LV pipeline (`shots/lv_live.png`, lcd CRC `DD826040` at 180 M after LV):
- **LV readout:** ctrl `0x4429` (bit 0 = continuous) [C]. 4416 clocks × 948 lines, stride 2208 = **1472 px, 12-bit packed (1/3 subsampling)**, window (31,22). The firmware rewrites `+0x48` after a VD (ping-pong buffers).
  - `KxSensor` now: continuous frames every `-DsensorLvPeriod` (2.2 M steps) [M], destination latched at VD [M], decimated geometry.
  - It also sets status **`0x9000`** in LV: `LiveViewService` `0x1040EFCC` raises its frame flag only for source `0x8000000D` with bit `0x1000` [C code]. What that bit means in hardware is [G].
- **Routing [C]:** `0x103F8316` sets capture object `+0xA3C`=1. `0x103F6530` then forwards sensor events to LiveViewService (task 39, loop `0x1040F144`, waits on `this+0x37A8` bit 0x10).
- **Per frame [C]:** an IPU job in mode `0x200` on the raw buffer (1472×928 → YCbCr 1408 wide), then resizer A to 640×424 Y and 320×212 Cb/Cr in the video layer (`08BD8800`…, triple-buffered).
  - `KxImageProc` treated `0x200` as "YCbCr input, skip". It is bayer: the input is the sensor raw [C]. The old behaviour is `-DipMode200=skip`.
- **Not modelled:** LV AE/AF results (the image is bright: the gain matrix is ~3.3×), AE stats per frame, and the D0/`0x8000001B` sources. Contrast AF was not tried.

## 3. Overlays [C]

- The LV info overlay and the grid are drawn into the **8-bit palette UI buffer `0x0F308400` (640×480)** by a widget toolkit at `0x101B0000`.
- Resizer B then copies the UI buffer to the 960×480 OSD layer `0xC0`. The video sits underneath, in the top 640×424.
- **Grid (Menu › Rec. Mode 3 › Live View › Show Grid, a checkbox):** `0x102DB2FA` lays out six line widgets (resource ids `0x15D0001…6`).
  - Positions are computed from the screen size: x = W/4·k − 1, 2×424 px; y = 105/211/317, 640×2 px. Colour index `0x10`.
  - Horizontal lines are drawn by GFX fill (`0x103B714E`); vertical ones by `0x10399CFE`.
  - `scenarios/lv_grid.scn`, `shots/lv_grid.png`.
- **Piggyback plan [L]:** reuse the grid widgets for framelines. In `0x102DB2FA`, place two horizontal lines at the 65:24 crop edges: y = 212 ± 78 → **134/290** of the 424-row image (1584/2848·424 = 236 rows). Hide the verticals.
  - These are code-constant edits plus a mode check. No new drawing API is needed.
  - Optionally fill the masked bands with a translucent index (GFX fill, like the grid).
- No existing crop-mask option was found.

## 4. Playback (note only; r10 playback model) [C]

`scenarios/xpan_play.scn` and `p169_play.scn` (shot → PLAY) pass:
- the main image is decoded at 4288×1584 and 4096×2304 (`expect-decoded`);
- the LCD shows it **correctly letterboxed** (`shots/xpan_play_main.png`, `p169_play_main.png`).

**Problem for the user:**
- Playback first shows the 640×480 screennail inside a box with the *main image's* aspect.
- The stock screennail is the full 3:2 frame, so for about 40 M steps the picture is **squashed vertically** (`shots/xpan_play_screennail.png`). The same happens with 16:9.
- An XPan mode should therefore also make a cropped screennail, and preferably a cropped thumbnail. The resize job behind them is `0x103E050C` (`req+0x8E0`/`+0x8E4`), not traced further.

## Open

- The menu option → id map and icons.
- Real resizer width limits.
- The meaning of LV status bit `0x1000`.
- LV AE/AF.
- Hooking the grid layout for XPan.
- The playback test of an XPan file.
