# Dev harness ISO index = capture (agent "isoidx", 2026-11-06, baseline r15)

**Status: merged as `~/pentax-kx-hacks/sim/base/r16`** (both diffs). capture-test expects 5,381,290 B. `capture/menu_then_shoot.scn` was widened to `shoot 260M`. All suites pass.

Tags: [C] confirmed (read the code / ran it), [L] likely, [G] guess. Workspace `~/pentax-kx-hacks/agents/isoidx/` (all runs on the Mac).
Deliverables:
- `diffs/KxTune.r15.diff`: the fix.
- `diffs/KxImageFx.r15.diff`: optional sharpening refit (`ipSharpIn` 16 → 40).
- Full files `diffs/KxTune.java` and `diffs/KxImageFx.java`.
- Names: `kx-names-iso-index.tsv`.

## Answer
**A+0x26 is Sv, the ISO in APEX × 8, from the body CPU's `43 Ae` exposure message** [C]. ISO 200 gives Sv 6, so the value is 0x30 = 48.

The harness request never received that message's copy, so the value stayed 0. KxTune now writes Tv/Av/Sv into the request's exposure object. After that, the harness and a capture give the same sharpening row (48), and byte-identical `0x40105000/5800` tables.

## Chain (capture: request 0x805D9754; harness: 0xC0607E88) [C read + ran]
1. **The body CPU sends `43 Ae 38 28 30`.** KxRelease logs it as Tv 1/128 s, Av f/5.6, ISO 200; all values are APEX × 8. The firmware keeps it in a global exposure object (0x8064592C in a capture).
2. **The copy into the request.** At capture start, `0x1037F6E0..F6E8` copies 0x18 bytes from that object +4 into **req+0x29C+4** (watch: W8 at 0x805D99F4/5/6 = 38/28/30, pc 0x1037F6E8).
   - The object at req+0x29C has vptr 0x105DC7F8, so its data starts at req+0x2A0.
   - Byte +4 is Tv, +5 is Av, +6 is Sv.
3. **Sv into T+0x18.** `0x103DFEA4` (the T filler inside 0x103DCEE2) calls `T+0x18 = vcall(req+0x29C, slot +0x10)(obj, 2)`, which is `0x103812F6`.
   - `0x103812F6` is a byte-field getter. Table `0x105DBE78` holds 8-byte entries `{u32 off, u8 mask, u8 shift}`: entry k = byte k (k = 0..5); entry 6 is bit 0 of byte 6, entry 7 is bits 1 and up of byte 6.
   - So getter 2 returns byte +6 = Sv. Write seen at pc 0x103DFF70: T+0x18 = 0x30.
4. **T into A.** `0x103C360E` builds A at its local r14−0x54 and passes it as r6 to `0x103C15DE`. Code at 0x103C3A1E…3AAA:
   - A+0x26 = T+0x18 (Sv)
   - A+0x28 = 2·T+0x78 + trunc((T+0x80 − 2·T+0x08 − 4)/4)
   - A+0x2A = 4·T+0x14
   - A+0x2C = T+0x6B ? 16 : 8
   - A+0x2E = T+0x86 ? 0x100 : 0
5. **Sharpening row.** `0x103C15DE` computes row = min(111, A+0x26 + A+0x28 + A+0x2A − 16). It also stores min(111, A+0x26) at r14−108 as a second index into P+0x54. So **the sharpening curve is chosen per ISO.**

## Fix (KxTune, `setupStore → setupExposure`, plus `copyStore`)
- **Tv/Av/Sv.** `KxTune` writes Tv/Av/Sv to req+0x2A0..0x2A2 before 0x103DCEE2 runs. It uses the same P-mode program as `KxRelease.computeAe`.
  - `-DdevIso=N` (default **200**), `-DdevBv` (default 6). The defaults give 38 28 30, exactly what `capture.sh` and capture-test use.
  - `-DdevAe=TV,AV,SV` (hex) forces the three bytes. `-DdevIso=0` restores the old behaviour, and its output is byte-identical to r15 (checked, PEF and DNG).
- **Optional `-DdevStoreFrom=FILE`.** It copies settings store +0x80..+0x23C (the u16 block, tone params and byte settings; no pointers) from a capture's request dump.
  - Make the dump with a capture stopped at 346M and `-DramDump=FILE:C05D9754:4200`. Mine is at `agents/isoidx/results/cap_mid/req.bin`.
  - The dev tone options are applied after the copy.
- **Captures are unaffected.** KxTune only runs under `-DdevTest`. My build's capture is still 5,043,580 B.

## Verification [C ran]
**Probes** `-Dprobe=103C1626,103C163E,104E8E58,103C17CC`. Harness run with the capture's tone params `-DdevTone=1 -DdevContrast=5 -DdevSharp=5`, against `capture.sh`:
| | A+0x26 (r0 @1626) | A+0x26+A+0x28 (r0 @163E) | row | r0 @17CC |
|---|---|---|---|---|
| harness r15 | 0 | 8 | 0 | 0 |
| harness isoidx | **0x30** | **0x38** | **48** | 0x60 |
| capture | 0x30 | 0x38 | 48 | 0x60 |

**Tables 0x40105000/5800** (`regs.bin`, same runs):
- Capture vs r15 harness: 1022 and 125 entries differ.
- Capture vs isoidx harness: **0 and 0, byte-identical**. Both are 0,0,0,0,1,4,20,56,127,225 at i = 0,2,3,4,8,16,32,64,128,255 (0x5000).
- 0x900 (8008) and 0x184 (0051) now match as well.

**Registers still different in 0x40100000…0x4010FFFF**, all set by the driver or the job rather than by tuning:
- 0x000/002: input format.
- 0x100–106: capture black offset 07D0 = −48.
- 0x140/142: WB, because the harness gets `-DdevWb4`.
- Bit 15 of 0xA00/0xB00/0xE00/0x1000, plus 0xF00–F16.

**tp5 = 0** (`-DdevTp=5:0`): before, the row underflowed to 111 (0x5000 stepped 148 → 251 at index 256). Now the row base is 48, with no step (1, 15, 101, 250 …).

**T after 0x103DCEE2**, capture (reconstructed from a write-watch up to 0x103C360E) against the harness:
- With the ISO fix alone, T+0x18 matches.
- With `-DdevStoreFrom` as well, +0x28 = 0x22, +0x30/+0x34 = 7, +0x5C, +0x60, +0x64 = 2 and +0x98 = 1 also match.
- Only **+0x54/+0x58 (244A 2000 / 2000 54D4) and +0x8C (2082)** still differ. A capture-start path writes them at 0x103DF0E0…F106, 12M steps before develop. They look like WB-related gains ×8192 [G].
- The store copy changes no colour-processor register for this scene, so it is a convenience, not a fidelity fix.

## fidelity.sh SUMMARY (`agents/isoidx/results/summary.txt`)
| run | PEF sharpY 1/2/5 px | PEF noiseY | DNG sharpY | DNG noiseY | colour (dE32, both) |
|---|---|---|---|---|---|
| r15 before | 0.96/0.99/1.00 | 1.76 | 4.52/1.92/1.14 | 4.36 | unchanged |
| + ISO fix (ISO 200 default) | **0.68/0.86/0.96** | **1.21** | 2.78/1.59/1.11 | 2.73 | unchanged (PEF 0.22/0.34, DNG 1.17/1.66) |
| + ISO fix + `ipSharpIn=40` (both diffs) | **0.97/0.98/1.00** | **1.67** | 4.48/1.90/1.14 | 4.19 | PEF 0.22/0.34, DNG 1.18/1.67 |
| same, DNG at its real ISO (`DNGOPT=-DdevIso=2000` → Sv 0x4B) | = | = | 3.90/1.81/1.13 | 3.81 | DNG 1.16/1.65 |

- **Why PEF sharpness drops with the fix alone** [C]: the KxImageFx edge model (`ipSharpIn = 16`, 8-bit |e|) was fitted on the harness's wrong ISO-index-0 tables. Those are a near-linear ramp (1, 2, 3 at i = 2, 3, 4). The real ISO-200 tables are cored quadratically, so the same model under-sharpens.
- **Refit:** sweeping `ipSharpIn` 32/40/48/64 (k5) and 64 (k3) gives 40 as the value that restores detail. Flat-area noise also improves slightly (1.76 → 1.67).
  - This refit is the separate, optional diff `KxImageFx.r15.diff`. It is fitted on one scene [M].
  - It **changes capture output:** capture-test / shoot_one gives 5,381,290 B instead of 5,043,580. If it is merged, re-bless WANT.
  - Without the refit, captures keep 5,043,580 B. They were always rendered with the real ISO-200 tables, so the old fit under-sharpened them too.
- **fidelity.sh copy:** mine adds `${DNGOPT}` on the DNG line. `fidelity.sh` should pass `-DdevIso=2000` for the DNG (its EXIF ISO). The DNG's luma numbers are dominated by the missing high-ISO NR pre-stage anyway.

## Still open
- How Tv/Av (getters 0/1) are used further: they are written, not traced. The `-DdevBv` default only reproduces the capture's exposure, not the scene.
- T+0x54/0x58/0x8C, from the capture-start path 0x103DF0E0, are not filled by the harness. No register effect was seen for this scene.
- The enable bits (bit 15) in 0xA00/0xB00/0xE00/0x1000 and the 0xF00 block differ, but these are job/driver writes.
- The `ipSharpIn = 40` fit uses one scene at sharpness +2. Cross Processing renders were not redone.
- Not run: a box compile (the box was down per the brief) and capture-suite.sh.
