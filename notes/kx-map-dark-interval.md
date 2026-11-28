# K-x map M4: long-exposure NR (dark frame) and interval shooting

Agent "map-dark", round map1, 2026-11-06. DSP firmware 1.03. Simulator: base r9 plus the hooks in `~/pentax-kx-hacks/agents/map-dark/diffs/`.

Tags: **[C]** I read the code or ran it in the simulator. **[L]** likely. **[G]** guess.

## Summary

| Question | Answer |
|---|---|
| Who decides on the dark frame | **The DSP.** `0x103DE91A` (request vtable +0xB0) sets `req+0x3C`. The inputs are the menu setting C13, a table `0x104DF978` of ISO class × shutter time × temperature, a bulb-mode flag, and the SYSPARAM debug switches. [C] |
| Is Off ignored above 30 s | **Not for timed exposures.** With Off, `req+0x3C` is forced to 0 and no dark frame is taken; verified at 2.8 s nominal, and the code has no Tv override. For **bulb**, Auto/"On" always takes the dark frame (forced flag). Long bulb exposures also run a separate segmented algorithm (`0x103FB294`) with its own dark segments, and that algorithm never reads the NR flag. [C] code, [L] for bulb behaviour on a real body |
| Capture and subtraction | A **second `Capture.expose`** with a dark capture block (`req+0xBD0`). The DSP arms the sensor, waits for INT3 from the body (5 s timeout), sleeps 0.7 × the measured main exposure, then reads out into a second raw buffer. The **raw engine `0x40061000`** then preprocesses the dark frame (2 jobs) and subtracts it *in place* in the light raw buffer (job 3). JPEG development reads the subtracted buffer. [C] in the simulator |
| RAW/PEF before or after subtraction | **After** [L]. The subtraction overwrites the light raw buffer before development starts. PEF writing was not run in the simulator. |
| Interval / time-lapse | **No intervalometer.** UI "Interval" is the slideshow. AUTORUN `INTERVAL`/`CYCLE` set the script's own pacing in ms (capped at 5000). The bulb "Interval" strings belong to the segmented bulb readout. `RELEASE_AGING` (MODSET + Development Menu 2, MAN/AUTO, "RELEASE TIMES n / m") is a factory auto-repeat release, probably the only latent repeated-release path. [C] strings and handlers, [G] aging behaviour |

## 1. The decision

### 1.1 Menu setting [C]

- **Where it is:** Custom menu **C13 "Slow Shutter Speed NR"**. The options in 1.03 are **1 "On"** (help text: "operate automatically in accordance with the conditions") and **2 "Off"**.
- **How it is stored:** user setting id **0x130**. `0x1037A2xx` copies it into the request settings store, where it reads as byte `store+0xB2+0x130` through `0x10378806`. Values: **0 = On/Auto, 1 = Off**. Value 2 would also take the Auto path.
- **Verified in the simulator** (`runs/off2`):
  - after selecting Off in C13, the byte is 1;
  - `req+0x3C` = 0 and `req+0x59` = 1;
  - only one sensor readout happens and the JPEG is written.

### 1.2 `0x103DE91A` (request class, vptr `0x105E825C`, slot +0xB0), run per shot [C]

```
setting = store[0x130]                         (0x103DE950 / 0x103DE962)
mode    = req+0x284 object field 0; flag = (mode == 9 || mode == 12)  -> req+0x58   [G: 9/12 = bulb modes]
if setting == 0 || setting == 2:               branch 0x103DE96E: cmp 2; bne:d 0x103DE9F8
    req+0x5B = 1
    req+0x3C = NRtable(Sv = Ae field 2, Tv = Ae field 0, T = req+0x852, flag)      0x104DF978, stored at 0x103DEA84
else (Off):
    req+0x3C = 0                                0x103DEA5C
    req+0x59 = NRtable(...)                     "would have needed NR"
SYSPARAM FORCENR (id 0x15) -> req+0x3C = 1;  DISABLENR (id 0x16, +0xD2) -> req+0x3C = 0 (and 0x59, 0x5B)
```

### 1.3 `0x104DF978(out, Svd, Tvd, T°C, [sp+7] flag)` returns 1 for NR [C]

- **Encodings, both [C]:**
  - **Tvd** = 8·log₂(1/t) + 0x43, so 0x43 = 1 s, 0x1B = 30 s and 0x80 = 1/180 s (X-sync). Source: the rational table `0x105D6220` indexed by `(Tvd − 0x1B)` in `0x1036A30E`, and the EXIF ExposureTime of 3 s that a simulated Tvd of 0x38 gave.
  - **Svd** = 8·Sv − 8, so 0x28 = ISO 200 and 0x30 = ISO 400 (EXIF ISO 400 for Svd 0x30). The ISO-class thresholds 0x28…0x50 fit ISO 200…6400.
- **The table.** Each cell is the minimum temperature for NR at an ISO class (columns) and an exposure time t (rows):

  | t \ ISO | ≤200 | 400 | 800 | 1600 | 3200 | 6400 | 12800 |
  |---|---|---|---|---|---|---|---|
  | ≥30 s (Tvd ≤ 0x1C) | 50 °C | 40 | 30 | 30 | 20 | 20 | 20 |
  | ≥15 s (≤ 0x24) | – | 50 | 40 | 30 | 30 | 20 | 20 |
  | ≥8 s (≤ 0x2C) | – | – | 50 | 40 | 30 | 30 | 20 |
  | ≥4 s (≤ 0x34) | – | – | – | 50 | 40 | 30 | 30 |
  | ≥2 s (≤ 0x3C) | – | – | – | – | 50 | 40 | 30 |
  | ≥1 s (≤ 0x44) | – | – | – | – | – | 50 | 40 |
  | ≥1/2 s (≤ 0x4C) | – | – | – | – | – | – | 50 |

  - Below 20 °C there is never a dark frame. The bulb-mode flag forces 1.
  - **Verified with a patched temperature of 45 °C at Svd 0x30:**
    - Tvd 0x1B (30 s) → dark frame taken (`runs/tv1B`);
    - Tvd 0x24 (15 s) → no dark frame (`runs/tv24`).
- **Temperature input:** `req+0x852` ← `0x104009EA()` = `CaptureProcess+0x3BE`, written at `0x10402424`. That field is set by `0x10401558`, from event `0xD0001F` ← `0x4010012`.
  - The only literal post of `0x4010012`, at `0x1041029C`, passes 0. The real source is therefore unclear [G].
  - The DSP's own sensor-temperature task (`0x1041EC90`, ADC through `+0x4C`, soft-float conversion) writes `obj+0x56` (×10) and `obj+0x54` (°C, clamped −20…80) and posts `0x2010001` → `Capture+0xA34`. The bulb code uses this value ("Exposure Start/End Temperature (X10)").
  - **In the simulator every temperature is 0**, so Auto never fires unless patched.
- **Side effect of Off [L]:** `0x103DED8A` reads `req+0x3C || req+0x59` and Sv, and picks a development parameter (0x30/0x40/0x80/0xB9/0xFF).
  - So with Off, a shot that "would have needed" NR gets a different (probably stronger) filter instead.
  - The Off shot's JPEG size differed: 7,118,656 B against 7,091,103 B stock.

### 1.4 Patch points (all in the DSP image, simulation-tested where marked)

| Goal | Address | Was → becomes |
|---|---|---|
| Never take the dark frame (CaptureProcess skips the second exposure) | `0x10402928` | `E2 7A` (beq) → `E0 7A` (bra) [code read] |
| Treat the menu as always Off | `0x103DE970` | `F3 43` (bne:d) → `F0 43` (bra:d) [code read; FR cond codes E0 bra, E2 beq, E3 bne, +0x10 = delayed] |
| Always take NR (test) | `0x104DFB5A` | `E2 01` → `9F A0` [C, `patches/force_auto_nr.patch`] |
| Skip the segmented bulb algorithm | `0x103F756C` | `E2 3D` → `E0 3D` [code read]; the clean way is SYSPARAM `DISABLE_BULB_ALG` |
| Change the thresholds | table logic `0x104DF978…0x104DFB54` (immediates `ldi:8 0x14/1E/28/32` for temperature and `0x1C…0x4C` for Tvd) | |

## 2. How the dark frame is captured and subtracted [C in the simulator unless marked]

1. **Main exposure.** `CaptureProcess 0x1040235E` calls `Capture.expose 0x103F721A(cp = req+0xB04)`.
   - The stopwatch `Capture+0xA44` measures the exposure, giving `cp+0x6C` (ms).
   - Seen: 63 ms in the simulator, while the DSP's nominal `cp+0x54` was 2828 ms for Tvd 0x38.
2. **Dark set-up.** `if req+0x3C` (`0x10402924`):
   - wait loop `0x1040312E`;
   - `0x103DA7E4` builds the dark capture block `req+0xBD0` as a copy of the main one, with these differences:
     - `+4` = 0 (no body handshake);
     - `+0xC4/+0xC5` = 0 (no bulb algorithm);
     - **`+0x54` = 0.7 × main `+0x6C`** (ms).
3. **The body is told.** The DSP sets status field **0x16 |= 4** (`0x103D204A`), which goes into the next 01 frame.
   - Seen: `01 08 02 02 00 40 04 01` just before the dark exposure and **`01 08 02 02 00 40 08 00`** during it.
   - The field → byte mapping is not decoded.
4. **Dark exposure.** `Capture.expose(req+0xBD0)` runs with the shutter left closed:
   - sensor and DMA set-up, identical to a normal frame;
   - **wait for INT3** (`vt+0x98` = `0x103F8E42`, flag `+0xF3C` bit 0, **5000 ms timeout**; INT3 handler `0x103F8E2A`);
   - **sleep `cp+0x54` ms** (`0x101AF08E`, called at `0x103F766C`);
   - readout into the **second raw buffer, physical `0x093D9000`** (light frame at `0x0ACA1E00`).
   - Without an INT3 from the body, the timeout is taken (≈ 5 s) and the sequence still completes.
5. **Statistics.** `0x103DAF66` runs `0x103DB748` twice: per-CFA means of pixels below 0x400 in a 500×500 window at (0x770, 0x4A0) and in the OB area, on the dark and light buffers. It also takes the temperature delta ×0.1 (`req+0x858 − 0x856`). This feeds "BULB SUBST RATIO / K value" [L].
6. **Raw engine `0x40061000`** (sub-block of the image processor; driver `0x103EA40A`, register writers `0x1052CAA2…0x1052D366`, start `0x1052C916` = +0x00 bit 14; completion via image-processor source 3: `0x40060010` bit 0/1, FR 38):
   - jobs 1 and 2: in place on the dark frame, ctrl `0x404C`, gains `0x80`×8 [what they do G: defect or OB processing];
   - job 3: ctrl `0x4061`, src = light `0x0ACA1E00`, src2 = dark `0x093D9000`, dst = `0x0ACA1DE0`, `+0x20` = 1, gains `0x80`×4 and **`0xF80`×4 (−1.0)** = **light − dark, written over the light buffer**.
7. **Development.** The YCC/IPU job reads **`0xCACA1DE0`**, the subtracted buffer, and the JPEG is written (`runs/nr15`: 6,514,780 B).
8. **PEF [L].** The PEF is encoded later from the same buffer, so it holds dark-subtracted data. PEF writing is not run in the simulator.

- **Debug dumps (SYSPARAM, `0x103DE5F8`):**
  - `STOREBAYERDARK` → `C:\Dark%04d.raw` (`req+0xEC` = dark buffer);
  - `STOREPREDARK` → `C:\PreDark.raw` (`req+0xC4`);
  - `STOREPREBAYER` / `STOREBAYER` → `PreBayer.raw` (`req+0xC0`) / `Bayer2.raw` (`req+0xE8`).
- **"Pre" means a pre-processing copy [L]. No code path takes a dark frame before the main exposure [L]:** CaptureProcess has only the post-exposure branch.

### Bulb [C code, L behaviour]

- **When it runs.** `Capture.expose` runs the segmented **bulb algorithm `0x103FB294`** when all of these hold:
  - `cp+4` (body-handshake exposure);
  - `cp+0xC4` = (mode 9/12) && !SYSPARAM `DISABLE_BULB_ALG` (`0x103DA780`);
  - `0x103FB22C` sees the exposure outlast `Capture+0xAC4`.
- **What it does:**
  - reads the sensor every "Bulb Exposure Interval Time": default `0x7D00` = 32000 ms (`0x103FB3DC`), recomputed from ISO and start temperature in `0x103FC9C0`, overridable by SYSPARAM `BULB_EXP_UNIT_TIME` (id 0x48, value `+0x120`);
  - accumulates into four "(CBS BULB)" buffers;
  - then takes dark segments of 0.7 × the interval and 0.7 × the last segment ("Bulb Dark Interval / Last / Time");
  - logs OB, Dark OB / ActOB, temperatures and SUBST RATIO (`0x103FC3D4…`).
- **The NR flag is not read anywhere in it.** So the "forced dark frame beyond ~30 s" claim matches bulb exposures that outlast the interval, not timed Tv exposures.
- **Not run in the simulator.** It needs a bulb mode (Ae/Mode field 0 = 9 or 12) and the body lines held for more than 32 s.

## 3. Interval / time-lapse [C]

- **UI.** There is no interval or time-lapse text besides the slideshow "Interval" (`0x10198E1F`).
- **AUTORUN.492** (engine `0x104C2386`, keyword table `0x10601F80` = char[9] × 25, statement switch `0x10601EEC`):
  - `INTERVAL n` (`0x104C2672` → `0x104C3E58`): `interp+0x2C` = n ms, capped at 5000 (else 50) = per-line pacing.
  - `CYCLE n` (`0x104C2686`): `+0x30` = n and starts a cyclic timer (`0x101AE562`).
  - `TIMERON` / `TIMEROFF` (`0x104C2714` / `0x104C2738`), `WAIT`, `WHILE`, `GOTO` give loops and delays.
  - **No release command among the keywords.** Whether non-keyword or `$` / `%` lines (`0x104C3EAC`, `0x104C3764`) can trigger a release is not traced [G].
- **`RELEASE_AGING`:**
  - MODSET keyword (`0x10602F60`, parser `0x104C86E2`);
  - Development Menu 2 entry "RELEASE AGING <MAN>/<AUTO>" (`0x104CABE6`);
  - screen "RELEASE TIMES %4d / %4d" (`0x104D2514`).
  - A factory repeated-release loop. It is the nearest latent auto-shoot, but who times it (DSP or body) is not traced [G].
- **Exposing interval shooting** would mean new DSP code: a timer task that replays the half/full-press path (`0x103FFE60` → `0x10400000`). The body still has to run each release, as for a normal shot. Bulb exposures longer than 30 s are not supported by any timer either.

## 4. Body CPU vs DSP

| Part | Chip |
|---|---|
| NR decision, temperature table, menu, SYSPARAM | DSP [C] |
| Dark timing (sleep 0.7·t), readout, statistics, subtraction (`0x40061000`), development | DSP [C] |
| Keeping the shutter closed and mirror state during the dark frame, and the **INT3 that starts the dark wait** | body [L]. The DSP signals it through 01-frame status field 0x16 bit 2 and tolerates a missing INT3 (5 s timeout) |
| Main exposure timing, including bulb | body (INT0/INT3 lines) [C as in `kx-capture-release.md`] |

- **An NR bypass is DSP-only:** 1.4, first row.
- **An intervalometer** is DSP code driving the normal release handshake; the body needs no change [L].

## 5. Simulator changes (`~/pentax-kx-hacks/agents/map-dark/`)

- **`diffs/KxSensor.r9.diff`, dark readout:**
  - A readout while `KxRelease` is idle (no body exposure) is a **dark frame**: pedestal + small fixed noise.
  - `-DsensorDark=auto|always|never`.
  - `-DsensorHot=N`: N hot pixels (+`sensorHotLevel`, 600) in light and dark frames. Their values in both buffers are logged (`SENSOR hot …`).
- **`diffs/KxRawProc.java` + `diffs/KxDevices.r9.diff`:**
  - `ImageProcDone` now also covers page `0x40061000`;
  - a write with bit 14 to `+0x00` is a job, which completes like the other image-processor jobs;
  - each job's registers are logged (`RAWPROC #n`).
  - **The pixel operation is not modelled**, so hot pixels survive in the JPEG.
  - **Without this the firmware stalls forever after the dark readout.**
- **`patches/force_auto_nr.patch`, `patches/temp45.patch`:** in-memory test patches. Use them with `-DloadStateKeepRom=true` when starting from a snapshot.
- **`scripts/dark-int3.txt`:** a `-DloadMsgs` file that gives the INT3 pulse during the dark wait and pokes the link once.
- **Runs:** `run.sh NAME MSTEPS SCN [opts]`, from `state/idle420_configured_card.kxs`; results in `runs/`:
  - `nr15`: forced NR, full pipeline, JPEG written;
  - `off2`: C13 = Off;
  - `tv1B` / `tv24`: table check.
- **`KxRelease` encoding bug:** it treats Tv×8 = 0 as 1 s, but the DSP's Tvd has 1 s at 0x43. `-DshootAe=38,…` is 2.8 s for the DSP and 15 ms for the sequencer. The long-exposure timing work (emu-tools) should use t = 2^((0x43 − Tvd)/8) s.

## 6. Open

- The real temperature source for `CaptureProcess+0x3BE`.
- The meaning of mode values 9/12.
- How the body reacts to status field 0x16 bit 2, and the exact role of INT3 for the dark frame.
- The raw-engine operation semantics.
- PEF content.
- Running the bulb algorithm in the simulator.
