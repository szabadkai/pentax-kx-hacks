# High-ISO NR engine 0x400A0000 and geometry engine 0x40160000 (agent "nrdist", 2026-11-11, baseline r18)

Tags: [C] confirmed (read the code / ran it), [L] likely, [G] guess, [M] modelled/fitted. Workspace `~/pentax-kx-hacks/agents/nrdist/`.
Deliverables: `src/KxNrDist.java` (new, also in `diffs/`), `diffs/KxBoot.r18.diff` (2 hook lines), `diffs/KxDevelop.r18.diff` (1 hook),
scenarios `scenarios/iso2000.scn` (+ copies of the cov-shoot ISO / lens scenarios), `run.sh` (scenario from the idle snapshot),
`nrfid.sh` (DNG fidelity at ISO 2000), `captest.sh`, `scenarios/capture-suite-nrdist.sh`. Names: `kx-names-nrdist.tsv` (106 rows).

## Summary
- **Why ISO ≥ 1600 stalled [C]:** stage 0A (`Suppre::Execute`, msg 0x10E8001) programs 0x400A, starts it (+0x02 bit 14) and
  waits on event flag Suppre+0x38 (bit 1). Only the ISR for aggregator source bit 22 sets it, and nothing raised that bit.
  Lens correction / Fish-eye / Star Burst stall the same way in stage 0B on 0x4016 (aggregator bit 19).
- **Now:** `KxNrDist` models both engines' start / done / interrupt. ISO 1600 (Medium, High), ISO 2000 and the lens-correction
  scenario complete and write a file. 0x400A also has a fitted chroma-NR pixel model (default on); 0x4016 copies its plane
  unchanged (identity geometry).
- **Fidelity (dev harness, IMGP6431.DNG, ISO 2000, NR Medium, `nrfid.sh`) [C ran]:**

  | run | dE8 mean/p95 | dE32 | sharpC Cb/Cr | noiseC Cb/Cr | noiseY | sharpY 1/2/5 px |
  |---|---|---|---|---|---|---|
  | r18, `-DdevIso=2000` | 2.23/4.60 | 1.16/1.65 | 7.84/6.54 | **10.74/5.22** | 3.81 | 3.90/1.81/1.13 |
  | + `-DdevNr=true` (T0=T1=16, T4=6 from the ISO 2000 capture) | **1.27/2.14** | 1.09/1.40 | **1.02/1.06** | **0.99/1.03** | 3.81 | 3.90/1.81/1.13 |
- **Luma is not this engine's job [C]:** 0x400A has a Y *input* only (+0x24/+0x28) and Cb/Cr outputs. The 3.8× luma noise at
  ISO 2000 comes from somewhere else (open item 1).
- **C14 strength [C]:** at ISO 1600, NR High and Medium give byte-identical 0x400A and IPU programming. The six level tables for
  levels 1–3 are identical in fw 1.03. So Low/Medium/High only matter through the on/off decision (open item 2).

## 1. 0x400A0000 high-ISO NR ("Suppre") [C read + ran]
**Job flow.** BackEnd stage 0A → `CaptureRequest::PrepSuppre` 0x103DD6A6 fills the job P = req+0x10B4 → msg 0x10E8001 → task 23 `Suppre::Execute` 0x103B6B78:
1. if `P+0x44` (= req+0x47, set by request setup) is 0: no-op reply (C14 Off at ISO ≤ 3200).
2. `Suppre::GetWorkBuffer` 0x103B6CA4 (Suppre+0x30 or +0x34), clr_flg(Suppre+0x38).
3. `HighIsoNrDrv::Program` 0x103F34B4 (drv = *(Suppre+0x2C)): mutex drv+0x14, all registers below, `IrqSource_Enable(drv+0x10, 0x80000005)`, start.
4. wai_flg(Suppre+0x38, 1, timeout `*0x1057AADC`).
5. IRQ: FR 40 → `ImageIntAggregator::DispatchLine` 0x103ED296 → bit 22 → `Isr_400A` 0x103EC7CC: if +0x04 bit 0, write it back (W1C, enable kept) and, if +0x04 bit 8, call back source 0x80000005 → sets the flag.
6. `HighIsoNrDrv::Finish` 0x103F37C2 (IrqSource_Disable, +0x02 = 0, unlock), reply 0x3040001.
- Aggregator routing (written at boot by 0x1036D624): 0x550 = FF8700FF, so line 0 (FR 40) takes bits 8–15 and 19–22; 0x400A (22), 0x400B (20) and 0x4016 (19) are all on FR 40 [C].

**Register map** (setters 0x10534ABC…0x10534F72; values from the ISO 1600 / 2000 Medium captures):

| reg | bits | from | meaning | ISO 1600 / 2000 |
|---|---|---|---|---|
| +0x00 | 0 | – | enable [L] | read at boot only |
| +0x02 | 14 | – | **start**; (bits 15:14 == 11) = idle [L] | 0x4000 |
| +0x04 | 8 / 0 | – | **IRQ enable / done** (W1C) | 0x100 |
| +0x08 | lo, hi | S+4, S+6 | threshold T0 (two copies) | 0x0D0D / 0x1010 |
| +0x0A | lo, hi | S+8, S+A | threshold T1 | 0x0D0D / 0x1010 |
| +0x0C | 0–4 | S+0x18 | T4 (strength / extent) | 4 / 6 |
| +0x10 | 0–2 | S+0 +1 | mode | 3 |
| | 4–5 | S+0x1A | 0/0x10/0x20 | 0x20 |
| | 8 | S+0xC | LUT enable (LUT 256 B at +0x100 from S+0x14) | 0 |
| | 9 | S+0xD | ? | 1 |
| | 10–11, 12–14 | S+0x1C, S+0x20 | ? | 0 |
| +0x14 | 0–7 | S+0xE | ? | 0 |
| +0x16 | 0–8 | S+0x10 | gain (256 = 1.0) [G] | 0x100 |
| +0x1C / +0x1E | &0x3FF0 | P+8 / P+A | width / height | 4288 / 2848 |
| +0x20 | 0–2 | P+4 | chroma format (2 = 4:2:2: chroma strides halved) | 2 |
| | 15/14/13 | 0x103E98B2() | address-region flags (Y, Cb-out, work), set when the call returns 0 | 0 |
| +0x24, +0x28 | | P+0x10, P+0xC | **Y plane in**, Y stride | 0x0D860800, 4352 |
| +0x2C, +0x30 | | P+0x14/0x18 | **Cb, Cr in** | 0x0E454800, 0x0EA5F800 |
| +0x34, +0x38 | | P+0x1C/0x20 | **Cb, Cr out = in − 16** (in place, 16-sample pipeline lag) [L] | |
| +0x3C, +0x3E | | P+0xC(/2), P+0xE(/2) | Cb, Cr stride | 2176 |
| +0x40 | | work | work buffer | 0x0FD7F400 |

- Input = the YCC job's own output planes (stage 09), so NR runs on the developed 8-bit 4:2:2 image, before resize/JPEG [C].

**Where the parameters come from [C].** `CImageTuning::SelectHighIsoNrParams` 0x103C4246, called at the end of the tuning run
0x103C360E (only when T+0x86 == 0), fills S = req+0x3FF4 (a watch shows it is S's only writer):
- row = min(111, A+0x26 + A+0x28 + A+0x2A + A+0x2E − 16) (A+0x26 = Sv; just before, A+0x28 += T+0xC − 4 + {T+0x3C: 0→0, 1–4→+1, 5→−2}). ISO 1600 → row 65, ISO 2000 → row 68 (probe 0x103C40FC/0x103C4270: A+0x28 = 9, A+0x26 + A+0x28 = 76).
- level = T+0x64 (0..3; Medium = 2, High = 3 by probe of the jump at 0x103C42BA). Enable flag S+0x5C = (T+0x75 && level != 0).
- six u16 tables [level 0..3][row 0..111] at 0x105E3524 (T0), 0x105E38A4 (T1), 0x105E3C24 (+0x0E, all 0), 0x105E3FA4 (+0x10, all 256), 0x105E4324 (T4), 0x105E46A4 (+0x1A, all 2):

  | row | ≤39 | 40 | 48 | 56 | 60 | 64 | 65 | 68 | 72 | 76 | ≥80 |
  |---|---|---|---|---|---|---|---|---|---|---|---|
  | T0 = T1, levels 1–3 | 2 | 4 | 6 | 8 | 10 | 12 | 13 | 16 | 20 | 28 | 36 |
  | T4, levels 1–3 | 0 | 0 | 1 | 2 | 3 | 4 | 4 | 6 | 8 | 12 | 16 |
  | level 0: T0 2; T1 as above; T4 | 0 | 0 | 1 | 2 | 2 | 2 | 2 | 2 | 2 | 2 | 3 |
- Levels 1, 2 and 3 are identical in all six tables [C], and the ISO 1600 High capture programs exactly the Medium values [C ran].
- ISO 6400 with C14 Off [C ran]: the engine still runs, with level 0 (jump 0x103C42B8): +0x08 = 0x0202, +0x0A = 0x2424, +0x0C = 3,
  as the table predicts for row ≥ 80. The model then uses r = 5, yTol 36, cTol 4 (weak chroma smoothing).

**Model (`KxNrDist`, `-DnrModel=chroma`, default) [M].** Luma-guided sigma filter on the Cb/Cr planes: a neighbour in a
(2r+1)² chroma window is averaged when |ΔY| ≤ T1 and |ΔCb|+|ΔCr| ≤ 2·T0; r = ceil(5·T4/3) (max 16; T4 = 6 → r = 10).
It does nothing when T0 ≤ 2 and T4 = 0. It was fitted on one image only (the ISO 2000 DNG, see the table above); the
T4 → radius law and the luma tolerance are guesses. Results are written in place (out + 16). 4 threads (`-DnrThreads`),
about 2 s per 12 MP capture on the Mac, deterministic (the parallel result is byte-identical to the serial one).
`-DnrModel=none` gives completion only (planes untouched).

## 2. 0x40160000 geometry: lens distortion / lateral CA, Fish-eye, Star Burst [C read + ran]
**Job flow.** In lens correction the IPU writes 4:4:4 (Y/Cb/Cr stride 4352, en 0312), RESIZE-A copies the Y plane to the
geometry source (0x07BF6800 → 0x07B6E800). Stage 0B posts msg 0x708001 to `DistortionService::Execute` 0x103A39F8 (task 9):
`GeomDrv4016::Program` 0x103E6BD4 (svc+0x24), wai_flg(svc+0x28, 1), `GeomDrv4016::Finish` 0x103E6E5A, reply 0x20B0001. ISR
`Isr_4016` 0x103EC878: aggregator bit 19, +0x04 bit 7 done (W1C), bit 15 enable, callback source 0x80000007. One job per
shot (lens_dist). RESIZE-A then copies the destination (0x0794E800) to the final Y plane 0x0D860800.
- **Register map** (setters 0x10525C4A…0x105261B6; job = msg+4):

  | reg | bits | from | lens_dist value |
  |---|---|---|---|
  | +0x00 | 15 | – | reset pulse (written 1 then 0 when +0x02 is not idle) |
  | +0x02 | 14 | – | **start** | 
  | | 13 / 12 | 0x103E98B2(src / dst) | address-region flags |
  | | 11 | 0 | – |
  | | 6–7 | job+0 (0/1/2 → 0/0x40/0x80) | 0x40 |
  | | 5, 1, 0 | job+0x14, +0x15, +0x16 | 1, 0, 0 (ctrl 0x4060) |
  | +0x04 | 15 / 7 | – | **IRQ enable / done** (W1C) |
  | +0x10, +0x14 | | job+0xC, job+4 | source 0x07B6E800, stride 4352 |
  | +0x16, +0x18 | &0x1FFF | job+6, job+8 | 4288 × 2848 |
  | +0x20, +0x24 | | job+0x10, job+0xA | destination 0x0794E800, stride 4352 |
  | +0x30 | 14–15, 13 | job+0x18; 13 = !arg | 0 |
  | +0x34 | | (job+0x1E & 0x3F) << 8 \| job+0x1C & 0x3F | 0 |
  | +0x40 | 15, 14, 11–13, 10, 0–9 | job+0x28, !1, job+0x2C, job+0x30, job+0x2A | 0x80FF |
  | +0x42 | | job+0x32 | **612** (table length) |
  | +0x44 | | job+0x34 | **table 0x0FE47C00** |
  | +0x50 | | job+0x38 ? 0x40 : 0 | 0x40 |
- **Model:** completion and, with `-DdistModel=copy` (default), an identity copy of the source plane to the destination [M].
  The luma frame now lands in the right place. **The JPEG chroma is missing (green image)** [C ran]: nothing in the sim writes the
  final 4:2:2 Cb/Cr planes (0x0E454800/0x0EA5F800) in lens mode. No resizer job does it, and only one 0x4016 job runs.
  So either the 0x4016 job also converts the IPU's 4:4:4 chroma (its plane addresses are not in any register seen), or
  an unmodelled IPU output does. The remap table (612 entries at +0x44) was not decoded: by the end of the run its memory
  had been reused.
- **When it runs [C, cov-shoot + here]:** the Lens Correction menu (distortion, lateral CA, or both); its row is enabled only
  with a lens payload (`lens kit18-55`). Also the Fish-eye and Star Burst digital filters (stage 1D). Lens correction keeps
  the stock stage list; the switch is inside stage 0B.

## 3. Sim changes (diffs against `agents/merge-r18/src`)
- `KxNrDist.java` (new): `Eng extends KxDevices.Device` (+0x00..+0x07: start/IRQ). It is registered on aggregator line 0
  and in KxState ("nrEngine", "distEngine"). Options: `-DnrEngine=false` (old behaviour: stall), `-DnrDelay`/`-DdistDelay`
  (2 M instructions), `-DnrModel=chroma|none`, `-DnrR/-DnrKy/-DnrKc/-DnrYTol/-DnrCTol/-DnrThreads`, `-DdistModel=copy|none`,
  `-DnrLog=false`; harness `-DdevNr=true` (+ `-DdevNrT0/T1/T4`).
- `KxBoot`: `KxNrDist.install(mem, agg)` after the resizers, `KxNrDist.tick()` in `tickDevices`.
- `KxDevelop`: `KxNrDist.harness(...)` after the YCC job (no-op unless `-DdevNr=true`).
- **Existing captures are unchanged [C ran]:** capture-test (cold boot, ISO 200) 5,381,290 B, md5 1a727a9b…, byte-identical
  to an r18 build. Capture suite: see the report. The engines are only started at ISO ≥ 1600 with NR on, at ISO 6400, and in
  lens correction / Fish-eye / Star Burst. All of these used to stall.
- **Note:** a real capture with `-DsensorRaw=IMGP6431.DNG` at ISO 2000 (`scenarios/iso2000.scn`) gives a pure-noise image
  (dE ≈ 30, noise ×80) with and without NR. The sensor model mis-scales that DNG at high gain. So the NR fit uses the dev
  harness, and real high-ISO captures were checked with the stock PEF only (ISO 1600: JPEG 4.88 → 4.34 MB with the chroma model,
  no visible artefacts).

## 4. Open
1. **Luma NR at high ISO:** noiseY 3.8× and 1-px luma detail 3.9× the camera at ISO 2000. This is not 0x400A. Candidates: the
   IPU's unmodelled blocks (0x300/0x700/0xC00/0xD00 programmed per tuning), the ISO-dependent sharpening rows (now right
   since isoidx), or the raw engine 0x40061000 Bayer filter (stage 05 at ISO 3200 even with NR off, cov-shoot).
2. **C14 Low/Medium/High:** identical tables. Check whether req+0x47 (the enable) or the IPU differ at ISO 3200/6400 Low vs
   High. The writer of req+0x47 was not found (0x103DBD5A is the default 0).
3. 0x400A fields with constant values (+0x0C meaning, +0x14, +0x16, mode, the LUT path) and the work buffer's use are
   not decoded. The model's T4 → radius law needs a second high-ISO camera JPEG (ISO 3200/6400) to check.
4. 0x4016: the remap table format and the chroma path in lens mode (see §2). 0x400B (aggregator bit 20, source 0x80000006,
   +0x06 bit 15 enable / bit 7 done) is still unmodelled; nothing reached it.
5. HDR (stage 1E, resizer LUT jobs) still stalls; it is not part of this work.
