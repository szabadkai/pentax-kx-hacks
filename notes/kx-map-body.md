# K-x body CPU: subsystem map (M6) and the emulated release (round map1, topic "body")

Agent "body", 2026-11-06. Workspace `~/pentax-kx-hacks/agents/body/` (sources `src/`, diffs `diffs/`, scenarios `work/*.scn`, analysis helpers `work/*.py`).
Names: `kx-names-body.tsv`. Builds on `kx-bodycpu.md`, `kx-bodycpu-emu.md` (incl. bodyrel's "Release"), `kx-map-ae.md` (map-ae: AE program, encodings) and `kx-map-af-lens.md` (map-af: AF shift 0xC4F98, 48 Lens layout). Those are not repeated here.

Tags: **[C]** ran it in the simulator or read the code, **[L]** likely, **[G]** guess.

## Answers

1. **Where the final Tv/Av/Sv are decided: on the body CPU.** [C]
   `ae_calc` 0x93072 (called every main-loop pass 0x81DE2, in the half-press loop 0x820A6/0x8211E and the release precheck) computes Ev 0x34702 (`0x8F2C8`), Sv 0x34706 (`0x8F576`, Auto ISO per map-ae), program-line Tv/Av 0x34704/0x34705 (`0x91D3E`). `ae_publish_43` 0xA448A copies them to 0x34527/0x34528 and, per program (table 0xE4A34), replaces Tv and/or Av with the DSP's user settings 0x34660/0x34663 (Tv, Av, M). The 43 builder 0xA8A58 sends b0 = 0x34527, b1 = 0x34528, b2 = 0x34706. The DSP does not recompute them; the release timing uses them (see "Release").
2. **Can SR (sensor-shift) positions be commanded precisely?** Partly mapped only. [L/G]
   - During an exposure the body runs a closed loop: scan A/D on both units (0x120/0x126 and 0x190/0x196, about 3,400 reads each in one exposure) and drives the coils from the AA000–AF000 code (bodyrel; AD186/AC4FA/AC7AA). 0xB1058 logs three position samples 0x34814/16/18 at 30, 50, 70 … ticks into tables 0x34910…0x34936 [L]. So positions are sensed (Hall + A/D) and the drive is a servo with a software target [L].
   - A pixel-shift feature would be a **body-CPU patch** setting the servo target between frames. Each frame still needs a full mechanical cycle (mirror up, curtains, charge, about 0.2 s here), and nothing on the DSP side requests a shift. Precision is bounded by the Hall/A-D resolution, which is not calibrated in the emulator. Verdict: not ruled out, but body-only work and slow (F6 stays parked).
3. **AF.** Phase-detect step 0xC55C8, shift applied in 0xC4F98 (map-af). The AF sensor code sits in 0xC0000–0xC2B00 and uses adjustment records 0x0C/0x0E/0x10/0x12 [L]; INT13 → 0xC2AF8 (vector 17) and capture ch0/ch1 (vector 45 → 0xC29D6/0xC2A5A) are the AF-sensor/motor interrupts [G]. The lens/AF-motor drive was not traced further.
4. **Lens link.** Serial ch2 (0x74). All ch2 descriptor users are in 0x9C140–0x9E062 and 0xA0A9A–0xA11C6 [C]; 0x9CE90 reads n lens-ROM bytes into 0x34100 (LC0…), callers 0x9BA98/0x9BB8C [L]. The emulator answers FF on ch2, i.e. no lens.
5. **Metering.** 16 segment values (A/D unit 0 ch 2/3, read at 0xD0FE0) go to 0x3561A (54 Bvad) through 0xCFEA0 [C]; the metered Bv 0x34780 comes from 0x9318C [L]. With the stub sensor 0x34780 = 0x54 whatever the A/D value (0x080…0x380 all give the same 43). The chain from the segments to 0x34780 depends on the AE-sensor state machine BE0E8 and on the lens data, and is not modelled.

## Mechanical sequencer (S+0xA1, 0xC4262, 0xB8030) and the release

Release path [C, all run in the emulator]:

| Step | Code | What |
|---|---|---|
| Half press | main loop → `0x82052` → `0xA1A08` | Metering only starts if **sub-IC reg2 bit 1 = 0** (0x34002.1). With 1 (the old board value) the body never meters and never releases |
| Full press | `0x82052` → `0xCA09A` (SW-R) → `0xB8FF8` | Gates: P08.2 (main switch), **P08.7 = 0** (DSP ready), 0xB9430 (DSP status), …; abort codes 1–5; on success SP is reset (0xB9214) and `0xB8D5A` runs |
| Exposure | `0xB3068` | P04.3 ↑ (DSP INT0: mirror up) → waits **P03.3 = 1** → mirror up `0xD524A` → P04.3 ↓ (exposure start) → waits **P03.3 = 0** → P04.3 ↑ (readout start), sends 4B 4C 44 48 53 59 5B 49 → charge `0xB46C4` → P04.3 ↓ |
| Mirror motor | `0xD554E` | PWM fwd (`0xD57B4`, timer 12), brake after 1 P0C.1 edge, restart, stop after edge 3 |
| Aperture | `0xD64AC`/timer 7 → ISR `0xD6572` | P13.2 (stop magnet) after a delay from 0x34719 (43 byte 9) [L] |
| Charge | `0xB484C` | Same SM on P0C.3; ends with P0C.3 = 0 (rest) |
| Sequencer | `0xC4262` | Polled from every wait loop (also inside the CPUCOM driver); runs motor/SR housekeeping between steps [L] |

**Body ⇄ DSP release lines** (new, [L] from behaviour; each change below was needed to get further):

| Body | DSP | Meaning |
|---|---|---|
| P08.7 (in) | 0x5A7.7 (out) | DSP ready (low after SW-R). bodyrel saw 5A7.7 drop but had no body pin for it |
| P03.3 (in, INT11) | 0x5A7.4 (out) | DSP busy: high while booting (5.9M–57.5M) and from INT0 ↑ until the exposure is read |
| P04.3 (out) | INT0 + 0x5A7.0 (in) | mirror up / exposure start / readout start / done |
| — (curtain switch) | INT3 | not driven by any body code: modelled as the second-curtain switch [G] |

At power-up (0x8DC5E) P04.3/P03.3 are also used as a handshake; the emulator keeps bodyrel's NOT-P04.3 answer until the first CPUCOM byte, because the DSP's 5A7.4 rises only at 5.9M.

## Adjustment block 0xFB000–0xFB1FF

Index 0xE6FB8 (24 × 8 B, offset at +4) [C]: record k at 0xFB000 + {00,10,20,30,40,50,80,A0,B0,C0,D0,E0,100,110,…,190,1D0,1E0}. Readers (`work/adjuse.txt`, accessor 0xC9020) [C], meanings [L/G]:

| Rec | Readers | Meaning |
|---|---|---|
| 00 | 0x8F2F4 (s16 @+8) | Metering Ev calibration, added to 0x34702 [C use] |
| 01 | 0x96A96, 0x96B22 (u32 @+4), 0x9B20A | AE/mode related [G] |
| 05, 06, 07, 08, 0B, 0D, 11 | 0xBE16A…0xBFA1E, 0xC6B0A, 0xC4F98 (07 @+4, AF corr per map-af) | AE sensor timing/gain (05 = read-out timing: 00 wipes RAM, bodyrel); 11 @+4/+5 = release gate in 0xBD5F0 |
| 09 | 0xB9D2E, 0xB9EDE (u32 @+8) | AE sensor (SIO4) configuration |
| 0C, 0E, 10, 12 | 0xC0A82…0xC1AE2, 0xC2AF8, 0xD501A | AF sensor [L] |
| 0F | 0xC56F2 / 0xC50BE | Per-lens AF table (map-af) |
| 13, 14 | 0xC5FDA, 0xC60C4, 0xBA192, 0xC3AA4 | ? |
| 15 | 0xB3068 and the motor SMs | Mechanics: marker 5AA5A55A + motor parameters (+4 brake 0xA4, +5 5, +6 0x82, +7 0xB4, +8 0x3C, +9 0x64, +0x11 PWM 0x8C, +0x12 6, +0x13); or marker A55A5AA5 + test flags +0xE/+0xF/+0x10 [C] |
| 16 | 0xA1A84, 0xA1C86 (@+8/+9) | Half-press / metering options |
| 17 | 0x9431C | AE program [G] |

Every reader has a code default when the block is erased (marker mismatch / FF) [C for 15/16, L elsewhere]. With the erased block the only real blocker was record 0x11 byte 4 (bodyrel's default patch `FB154=00`, kept). I did not synthesize a full block: the defaults already behave like a calibrated body for the mechanics, and the metering records only matter once the metering sensor is modelled.

## Emulator changes (`-DbodyCpu=emulated` only)

Diffs against `base/r9`: `~/pentax-kx-hacks/agents/body/diffs/{KxBodyIo,KxBodyLink,KxBodyCpuEmu}.r9.diff`; full files in `~/pentax-kx-hacks/agents/body/src/`. No KxBoot change. Scripted mode untouched.

| Change | Default | Option |
|---|---|---|
| Sub-IC reg2 bit 1 = 0 (flash down [L]); not taken from KxInput's 41 frames | on | `-DbodyFlashUp=true` (old) |
| Release lines (table above), INT0 from P04.3, 5A7.0 = INT0 level | on | `-DbodyRelLines=false`, `-DbodyP087=dsp7/dsp4/dsp5/0/1`, `-DbodyP033=dsp4/dsp5/dsp7` |
| Shutter: INT3 pulse 2^-((Tvd−0x44)/8) s after the exposure-start edge (≥ 1M steps) | on | `-DbodyShutter=false`, `-DbodyStepsPerSec` |
| CPU-initiated attention reaches the DSP 30k steps late unless the DSP starts its own frame. Meant to avoid the collision of the body's State frame with the DSP's `03` frame right after the exposure (`CPUCOM ERROR Out Cmd:03`). It avoided it in the r9 runs; in the final r10 run the collision still happened once and the JPEG was saved anyway, so it is not proven that the collision matters [G] | 30000 | `-DbodyAttnDelay` (0 = off) |
| Mirror/charge motor + cam switches P0C.1/P0C.3 | on | `-DbodyMech=false`, `-DbodyMotorUnit=300000`, `-DbodyMechLog` |
| A/D defaults | 0x200 | `-DbodyAdDefault`, `-DbodyAd=UCH:VAL`, `-DbodyAdLog` |
| Debug | | `-DbodySubForce=REG:MASK:VAL`, `-DbodyTxPatch=CMD:IDX=VAL` (IDX `*` = all), `-DbodyIoFrom/-DbodyIoTo`, probe prints r10/r11 and the DSP step |

## What ran [C]

- `scenarios/boot_initial_setting.scn` with `-DbodyCpu=emulated`: PASS (EDB5E435 / 30714CFA).
- `scenarios/run-all.sh` on r10 (= current `~/pentax-kx-hacks/sim/src`) + the three changed files, through a private copy of the harness (`~/pentax-kx-hacks/agents/body/simcopy`, box name "body", one job at a time): **ALL SUITES PASS** (capture-test 5,317,107 bytes, capture suite PASS, emulated boot PASS). The body files are identical in r9 and r10, so the r9 diffs apply to both.
- **Cold boot, emulated body, dial M, half press 215M, full 230M (`work/emu_release_m.scn`): the real body firmware runs the whole release and the DSP writes `DCIM/100_0101/IMGP0001.JPG`** (4,574,215 bytes on the r10 build; 7,086,663 on the first r9 copy, before the AWB/encoder changes). Run: `~/pentax-kx-hacks/agents/body/run.sh NAME 0 -DbodyCpu=emulated -DsdImage=COPY.img -Dscenario=$HOME/pentax-kx-hacks/agents/body/work/emu_release_m.scn` (about 40 s on the Mac). 43 = `7C 74 28 …` (Tv/Av = the DSP's M settings through 0xA448A, Sv from 0x8F576). Sequence: P08.7 ↓ (DSP ready) at 221.9M → INT0 ↑ 229.2M → mirror up (motor 3 cam edges) → INT0 ↓ 232.9M → INT3 → DSP busy ↓ → INT0 ↑ (readout, KxSensor frame) → charge (3 P0C.3 edges, back to rest) → INT0 ↓ → 03 frame → IPU → JPEG.
- **P mode:** the same sequence runs, but the body's AE gives 43 = `80 84 40` (Svd 0x40 = ISO 1600 by map-ae's encoding, from Auto ISO after the full press). The DSP stops after the first IPU job. **The scripted body does the same** with `43 38 28 40` (release-full.txt with Sv 0x40: no DCIM), so this is a DSP-side simulator gap at high ISO (probably an unmodelled NR/IPU step), not the body. With `-DbodyTxPatch=43:2=28` the P-mode JPEG is written.
- Real AE computation: the body runs `ae_calc` on every half press and sends 43 from its own code [C]. The values are not plausible yet: 0x34780 does not follow the A/D, and there is no lens.

## Still missing

1. Metering sensor model (BE0E8 state machine, 0x34780) and a lens on serial ch2. Then P-mode values would be realistic, ISO would stay low, and the P-mode JPEG would come without the patch.
2. What really pulls DSP INT3 (curtain switch, [G]) and the curtain magnets (P0F.4/P0F.5 [G]); the shutter time encoding follows map-ae's TVD formula [L].
3. Cam geometry and motor speed are invented [G]. Only the edge counts are from the code.
4. Meaning of reg2 bit 1 (DSP label FLPOP): [L] flash down = 0; 47/49 byte 0 bit 3 follows it.
5. SR target variables and coil-drive registers; AF sensor read.
