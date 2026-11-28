# Edge-gain tables 0x40104000 / 0x40104800 (agent "edgegain", 2026-11-06, baseline r12)

Tags: [C] confirmed (read the code / ran it), [L] likely, [G] guess. Workspace `~/pentax-kx-hacks/agents/edgegain/`.
Deliverables: `diffs/KxImageFx.r12.diff` (+ full `diffs/KxImageFx.java`); only KxImageFx changes. Names: `kx-names-edgegain.tsv`.

## Answer
**The two tables are an output gain on the edge-enhancement (sharpening) signal, not a chroma gain.** 64 = ×1. `0x4000` pairs with
`0x5000` (bright-side edge table), `0x4800` with `0x5800` (dark side). The firmware cancels the gain inside the sharpening tables,
so it mostly changes which sharpening curve shape you get, not the colour. Film-look saturation in the simulator is **not** missing
a gain from these tables, so the §6 risk in `kx-fidelity.md` is closed for saturation.

## Evidence
1. **Writer `0x103C15DE` (CColorStageSharpness::Run)** [C read]. Its argument `A` is built by 0x103C360E; A+4 = parameter-table set P.
   - `0x10527118(blk,1)`: `0x40100800` bit 15 = enable (always 1). `0x1052715C`: `0x800` bits 0–3 = P+0x58[row].
     `0x10527194`: `0x802…0x80C` = six s16 coefficients ×4 (masks 0xFFC / 0x3FC; stock `0E00 0200 0000 0280 0000 0000`, probably
     the unique taps of a symmetric 5×5 high-pass). `0x10527254/0x10527290`: `0x80E` bits 8–12 and 0–4 (stock 0x1010).
   - `0x40103000` and `0x3800`: 2×1024 entries `i>>2` (identity 10→8 bit), not modelled.
   - **`0x40104000` + `0x4800`: one loop writes all 2048 entries with the same value**: `G = min(255, u16 0x105E340C[A.u16+0x28 + A.u16+0x2C − 8])`.
     The table is 32,35,38,42,45,49,54,59,**64**,70,76,84,90,98,**108**,118,128,**140**,…,256: 1/8-octave steps; tone param 5 moves the index by 2 per step.
   - `0x5000/0x5800` come from `0x104E8E58(P, sharpRow, blk, G, 16 u16 params)`; the params come from P+0x14…0x50, indexed by
     `row = min(111, A+0x26 + A+0x28 + A+0x2A − 16)` (P+0x14…0x24, 0x38…0x44) or by the sharpness value (P+0x28…0x34, 0x48…0x50).
2. **The table generator divides by G** [C read]. In `0x104E8E58` the slope/clip parameters of both tables are computed as
   `p·64/G` (eight `div` sequences against `G`), while the breakpoint parameters (r14+14/18/22, …) are not. A hardware stage
   that multiplied the table output by G/64 is the only reason to pre-divide values and leave breakpoints alone.
3. **The register dumps agree** [C, `fidelity/out/regs/*.bin`]: with tp5 = 5/6/8 (G = 76/90/128), `table × G/64` equals the
   stock tables to ±1 at every index (e.g. 0x5800 clip 76·76/64 = 90, 63·90/64 = 88, 45·128/64 = 90, stock 90), and the knees stay at the
   same index. Only the table values scale, not the index, so G acts on the output.
4. **The K-r 1.15 has the same design** [C read]: getters `0x1061AFCA/D2/DA` → 0x40103000/4000/5000; writer near `0x10497A7A` fills
   0x4000/0x4800 flat from a 33-entry table at `0x1071B5C0` (index A+0x28 + A+0x2C, no −8), with the same `i>>2` loop before it.
5. **There are no debug strings for it.** The Cross Processing recipe print (`0x1064C270`) reads Matrics, Saturation, Hue, **Hue**, Contrast, Sharpness. The second "Hue" is
   recipe +3 = tone param 5: this is the edge-gain value.
- **Not known:** the gain tables' **index**. Every setting writes them flat; the model uses 10-bit luma [G]. The hardware might also index by |edge|. This doesn't matter for anything the firmware currently writes.

## Index arithmetic: harness vs capture [C ran]
Probes at 0x103C15DE/1626/17CC/178E:
| run | A+0x26 (ISO idx) | sharp row | sharpness value | G |
|---|---|---|---|---|
| harness stock (DNG) | 0 | 0 | 4 | 64 |
| harness tp5=0 | 0 | **111** (u16 underflow → clamp) | 4 | 32 |
| harness tp5=8 | 0 | 8 | 4 | 128 |
| harness XP 1 / 2 / 3 | 0 | 6 / 9 / 2 | 6 / 2 / 3 | 108 / 140 / 76 |
| real capture (PEF, ISO 200, `capture.sh`) | **48** | 48 | 5 | 64 (regs dump and IPU log) |
- Because the harness leaves the ISO index at 0, its sharpening **rows** differ from a capture's. The tp5=0 dump (0x5000 clip 148→251 step at 256)
  is the underflowed row 111, so it is a harness artifact. **G does not depend on ISO** (its index has no A+0x26), so the gain itself is right in the harness.

## Model (KxImageFx item 2b, `-DipEdgeGain`, default on) [M]
`add = round(table5000/5800[|e|] · G[Y·4] / 64)`, applied before the existing `/ipSharpOut` and sign. With G = 64 everywhere the code path is skipped, so the output is bit-identical.

## Verification [C ran, Mac]
- `fidelity.sh` before (r12 build) and after: **identical SUMMARY lines and byte-identical JPEGs** for both PEF and DNG (`results/r12_before`, `results/eg_after`).
- Cross Processing renders (PEF, harness, sharpness 6, `results/xp/`): FidCompare with gain-on against gain-off:
| preset | G | colour ΔE32 on vs off | luma detail 1/2–3/5–7 px, on/off | effective edge vs harness stock at sharpness 4 (|e| = 16/32/64, 0x5000·G/64 from the dumps) |
|---|---|---|---|---|
| 1 | 108 (×1.69) | 0.01 | **1.25** / 1.07 / 1.02 | ×1.4 / 1.5 / 1.5 (old sim: ×0.85 / 0.89 / 0.89) |
| 2 | 140 (×2.19) | 0.00 | 1.06 / 1.02 / 1.00 | ×0.46 / 0.48 / 0.46 (old sim: ×0.23 / 0.22 / 0.21) |
| 3 | 76 (×1.19) | 0.00 | 1.02 / 1.01 / 1.00 | ×0.69 / 0.74 / 0.73 (old sim: ×0.62 / 0.63 / 0.63) |
- Expected visual change: **only luma sharpening, no colour or tone change.**
  - **Preset 1** gets visibly crisper than before: about 25 % more 1-px detail, and its edge gain ends up about 1.5× stock.
  - **Preset 2** stays soft, at about half of stock instead of a quarter. The absolute change is small because its tables are tiny below |e| = 64.
  - **Preset 3** changes by a few percent.
- Not run: box compile (the box timed out from `./kx`) and the capture suite.

## Still open
- The gain-table index, and the `0x3000/0x3800` stage, are unknown. The six-coefficient kernel (`0x802…`) is not used by the model; the fitted binomial5 stands in for it.
- The harness's ISO index 0 changes the sharpening rows (stock and presets). Fixing it needs KxTune to fill A+0x26 the way a capture does (48 at ISO 200), which matches the fidelity agent's recommendation to copy a capture's settings store.
