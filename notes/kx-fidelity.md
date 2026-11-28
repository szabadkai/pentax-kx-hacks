# K-x simulator image fidelity vs the camera's own JPEGs (agent "fidelity", 2026-11-06, baseline r10)

Tags: [C] confirmed (ran / read), [M] modelled/fitted, [G] guess. Workspace `~/pentax-kx-hacks/agents/fidelity/`.
Deliverables: `diffs/KxImageProc.r10.diff`, `diffs/KxTune.r10.diff`, new `diffs/KxImageFx.java` (= `src/KxImageFx.java`); `src/` = r10 + these. KxImageProc/KxTune/KxDevelop are byte-identical in r9 and r10, so the diffs are the same against both;
`fidelity.sh` (metric), `tools/FidExtract.java`, `tools/FidCompare.java`, `simdev.sh`, `capture.sh`, `fitpef.sh`;
results in `results/<label>/{pef,dng}.{txt,png}` + `results/summary.txt`.

## 1. Ground truth [C]
| | RAW_PENTAX_KX.PEF | IMGP6431.DNG |
|---|---|---|
| camera JPEG | IFD2 4288×2848 (`ref/RAW_PENTAX_KX_cam.jpg`) | SubIFD1 4288×2848 (`ref/IMGP6431_cam.jpg`) |
| firmware | **1.01** (not 1.03) | 1.03 |
| settings | Natural; sat/hue/contrast 0; **sharpness +2** (mn 0x21=4, FineSharpness 1); WB **Manual** (0x201 14368/8288/8288/9184); ISO 200; HiISO NR Medium | Portrait (0x4F=2); all 0; WB Auto (R 1.261, B 3.0); **ISO 2000**, HiISO NR Medium (active) |
| crop | ImageAreaOffset 10,10 (harness uses 32,10 → 22 px shift; the metric aligns) | DefaultCrop 10,10 |
- Both previews: **quality 84.50 exactly** (IJG scale 31 reproduces both DQTs), 4:2:2, DRI 4. `fidelity.sh` encodes the sim at `-DdevQuality=8450`; before that, noise comparisons were biased.
- Neither scene has true neutrals or a wide gamut (warm tungsten interiors; PEF has saturated posters, DNG is a beige cloth close-up). This limits what colour checks can prove.

## 2. Metric (`fidelity.sh [LABEL] [-D...]`, ~25 s on the Mac)
Aligns by NCC (integer shift). Colour on box-downscaled ×8 and ×32 images: ΔE2000 mean/p95, ΔL*, chroma ratio; tone curves binned and quantile-matched per R/G/B/Y; grey axis = least-chromatic 5 % of the ref. Detail at full res: luma band energies (~1, 2–3, 5–7 px) in textured blocks, chroma bands, and noise in the flattest blocks (all sim/ref, 1.0 = same). Side-by-side PNG: ref | sim | ΔE map | 100 % crops.

## 3. Results (SUMMARY lines; dE32 = ΔE2000 mean/p95 at 1/32)
| run | PEF dE32 | PEF luma detail 1/2/5 px | PEF noise Y / Cb / Cr | DNG dE32 | DNG noise Y / Cb |
|---|---|---|---|---|---|
| r9 base | 0.27/0.39 | 0.50/0.77/0.93 | 0.83 / 1.60 / 1.80 | 1.20/1.70 | 1.58 / 18.0 |
| + rounding | 0.22/0.34 | 0.50/0.77/0.93 | 0.82/1.63/1.81 | 1.16/1.66 | 1.57/18.0 |
| + MHC demosaic | 0.22/0.35 | 0.63/0.84/0.96 | 1.20/1.39/1.47 | – | – |
| **+ sharpening + chroma r1 (= new default, `fx_v1`)** | **0.22/0.34** | **0.96/0.99/1.00** | 1.76 / **1.09 / 1.17** | 1.17/1.66 | 4.36 / 10.7 |

## 4. Fixes (all in `KxImageFx` + small hooks in `KxImageProc`; each switchable)
1. **Rounding** (`-DipRound`, default on) [M, measured]: r9 floored at WB, demosaic and matrix (≈ −1.5 12-bit units before a steep shadow LUT). PEF bias halves, ΔE 0.27 → 0.22.
2. **Demosaic** (`-DipDemosaic=mhc|bilinear`, default mhc) [M, measured]: Malvar–He–Cutler. Real hardware interpolator unknown.
3. **Edge enhancement from the firmware's tables** (`-DipSharp`, `ipSharpK=5`, `ipSharpIn=16`, `ipSharpOut=1`). Evidence [C]: Sharpness changes **only** u16[1024] tables `0x40105000`/`0x40105800` (writer `0x103C15DE`): zero at sharpness 0, cored ramp with clip (0x5000: 228; 0x5800: 90/141/222 at sharp 4/6/8), slope ≈ 0.87/1.33/1.77. Cross Processing recipes reprogram them too. Model [M, fitted on the PEF]: e = Y − binomial5(Y) in 8-bit levels, Y += sign(e)·table[|e|] (0x5000 for e>0, 0x5800 for e<0). It matches the camera's detail at sharpness +2, but flat-area luma noise ends up 1.76× the camera's, so the camera also does luma NR at ISO 200 [L].
4. **Chroma low-pass** (`-DipChromaR=1`) [M, fitted]: 3×3 box on Cb/Cr before 4:2:2.
5. `-DipNrY/-DipNrC`: an experimental stand-in, off by default. `-DdevWb4=R,Gr,Gb,B` (hex) gives the harness a capture's exact gains. `-DramDump` accepts several `FILE:ADDR:LEN` separated by `;`.
- **Regression on r10 [C]:** `scenarios/capture-test.sh` gives **5,043,580 B** (r10: 5,317,107). It is a complete 4288×2848 JPEG with EOI, so **re-bless WANT=5043580**. With `-DipRound=false -DipDemosaic=bilinear -DipSharp=false -DipChromaR=0` it is byte-identical to r10 (5,317,107), and the r9 metric reproduces exactly. `capture-suite.sh` with this build: **CAPTURE SUITE PASS** (6 scenarios, 2:20). Box compile (`boxrun.sh fidelity src build`): COMPILED-OK. The full `run-all.sh` (box suites) was not run by me.
- **Cost:** one extra full-resolution pass per develop job, about 0.35 s more on the Mac (IPU job 410 → 760 ms).

## 5. Capture path vs dev harness (task 4) [C]
Same PEF; `capture.sh` (scenario shoot_one, ISO 200, Bv 2) vs harness `-DdevTone=1 -DdevWb4=15C,104,104,2A8`. Register diff of `0x40100000`:
- Matrix, YCbCr, WB and A000/3000/4000/6000 are identical.
- **Different:** tone LUT `C000` (capture lower in deep shadows, brighter in highlights: 214 vs 210 at index 2048); sharpening tables (capture is quadratically cored: 0,0,0,0,1,4,20,56,127,225 at i = 0,2,3,4,8,16,32,64,128,255); enable bits `0x900`=8008, `0xA00`=8800, `0xB00`=8000, `0xE00`/`0x1000`=8122 (the harness leaves bit 15 clear); black offsets −48 in the IPU (harness: on the host).
- **Cause: the harness's settings store, not the hardware model.** The capture's request is `0xC05D9754` (harness: `0xC0607E88`). Its store holds tone params `[1,4,4,5,5,4,0,0,4,4]`, so Bright carries contrast +1 and sharpness +1 by default, plus about 150 byte settings. Its T has +0x18=0x30, +0x28=0x22, +0x30/+0x34=7, +0x3C=1, +0x54=244A2000, +0x58=200054D4, +0x5C=01000005, +0x60=0101, +0x64=2, +0x8C=2082, +0x98=1, where the harness has 0. `0x103C15DE` reads T+0x26…0x2C (gain/ISO-like index → table `0x105E340C`), so **sharpening, and probably NR and the matrix gain, depend on ISO fields the harness never fills.**
- Other capture-only differences: input 4352 px wide, 12-bit packed, `0x40100002` = 0; output 4352 wide (cropped later).
- **Recommendation:** make KxTune copy a real capture's settings store (byte +0x9C…, +0xB2…, u16 +0x80…) into the harness request, or develop from a captured snapshot. Until then, harness film-look renders differ from captures in tone contrast and sharpening by about one setting step.

## 6. Still uncertain → effect on a Cross Processing look
- **0x40104000/4800 [C programmed, meaning unknown, NOT modelled]:** flat u16 tables = 64·2^((tp5−4)/4) (tone parameter 5 = recipe field +3, "Hue2"). Cross Processing sets 108/140/76 (×1.69/2.19/1.19) for presets 1/2/3. If this is a chroma or edge gain, **the real camera's presets could be noticeably more saturated or crisper than the sim, especially preset 2.** This is the largest open risk for film looks. Test: a camera JPEG with Cross Processing, or tp5 0/8 on a captured shot.
- **Highlight roll-off/desaturation [C observed, G cause]:** the camera turns clipped warm highlights pale (PEF foil). The sim keeps them saturated yellow; ΔE about 10 locally. The A000 roll-off is not it (enabled only when the min WB gain < 0.98, `0x103C4BD6`). Candidates: `0x6000` curve, `0x700`, `0xC00`. Bright film-look highlights may render differently.
- **High-ISO NR [C missing]:** the pre-stage `0x608001` (debug flags DISABLEBAYFLT/FORCEBAYFLT) isn't run by the harness, and captures above about ISO 1600 stall. At ISO 2000 the sim has 4× luma and 10× chroma noise. Tune looks at ISO ≤ 400.
- **Shadow black level at high ISO:** DNG blue is about 20 linear units low after the matrix (ΔE32 1.2, Δb* +1.1). The DNG black 1/9/9/0 is likely not what the camera's JPEG path used [G].
- **Hue sectors `0x560` and `0x500` (a second BT.601 RGB→YCbCr):** programmed identically for all tones and presets, not modelled.
- **Overall:** colour/tone through matrix + LUT is trustworthy to about ΔE00 0.2–1.2 on these scenes. The per-channel Cross Processing curves are the firmware's own, so their hue/curve character carries over. Saturation level (0x4000 tables), highlight rendering and sharpness for a given setting carry about ±1 step of uncertainty; at high ISO noise is off by large factors.
