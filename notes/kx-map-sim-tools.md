# Simulator tools for the mapping round (agent "emu-tools", round map1, 2026-11-06)

Workspace `~/pentax-kx-hacks/agents/emu-tools/`: `src/` (full tree = base r9 + changes), `diffs/` (unified diffs against r9 + new files), `scenarios/emu/` + `scenarios/emu-suite.sh` (new), `scenarios/*.sh` (runner copies with env overrides). Everything runs with the scripted body (`KxDevices.BodyCpu` + `KxRelease`). Tags: **[C]** ran it or read the code, **[L]** likely, **[G]** guess.

## 1. Findings that matter beyond the tools

| Finding | Tag |
|---|---|
| **43 Ae encoding.** TVD = 8·Tv + 0x43 (map-dark: 0x43 = 1 s, 0x1B = 30 s; the DSP's own AE INFO dump `0x103D1594` prints TVD−0x44), AVD = 8·Av + 0x44, SVD = 8·Sv − 8 (= 8·(Sv−1), ISO 200 = 0x28), XVD = 0x40 − 8·(EV compensation). Checked through EXIF of simulated captures: `7C 6C 28 40` → 1/125 s, f/5.6, ISO 200, bias 0; `3C`→2 s; `1B`→30 s; XVD 0x48 → bias −1; ISO 800 = 0x38. Nominal values sit on the 1/3-stop APEX grid (1/30 = Tv 5 → TVD 0x6B). | [C] (offset 0x43 vs 0x44: map-dark's table read; EXIF can't tell them apart on the nominal grid) |
| **The legacy release 43 `38 28 30 00`** means 2.6 s, f/0.3, ISO 400, +8 EV to the DSP (EXIF "3 s, ISO 400, +8.0"), while KxRelease timed the shutter as 15 ms. | [C] |
| **EXIF ExposureTime is capped at 1/180 s** for any TVD faster than X-sync (Av, Tv, M; 1/256…1/2048 all give 1/180). The flash pop-up bit (41 b5.1) is not the cause. Open (49 Strobe zeros? flash mode?). | [C] effect, cause open |
| **A dial change needs a 43 before the DSP redraws.** 41+42 alone leave the status screen on P; a 43 afterwards shows the mode guide ("Tv Shutter Priority…") about 40M later, and the status screen then shows the new mode. Real body: 40/41/42/43 sequence `0xA7FF6`. | [C] |
| **48 Lens payload = maker-note LensInfo (tag 0x0207, 67 B), written verbatim** into the JPEG. So a real file's LensInfo is its body's 48 [L]. With the kit-lens payload from `ref/raw/RAW_PENTAX_KX.PEF` the status screen shows the aperture (F5.6 instead of F---) and EXIF gets FocalLength 26.25 mm. b0 & 0x0F = 7 and b3 = 0xDE match LensType `7 222`; the DSP's "LENS NO." field (b2) is 0 in both real files. | [C] |
| **05 settings frame** = the DSP's settings struct indexed by `1F` sub number (map-ae): b2 Sv-mode ISO, b4 ISO (FF = AUTO), b5/b6 auto-ISO range, b8 EV comp ×8, b24 M-mode ISO, b27 high nibble image tone. Built by `0x103A2468` → `0x103A2BE2` → `0x10388EC0` → `0x103890C4` (field table `0x105DDDE0`, 61 fields) → `0x103897A4`. Body unpacker `0xA24A0` (destinations in the trace decoder). | [C] |
| **06** (9 B) carries user Tv/Av (body `0xA28EA`: b1 → `0x34662`, 0 → 0x7C; b2 → `0x34665`, 0 → 0x74) but the K-x DSP never sends it (map-ae). | [C] body side |
| **The rear e-dial does nothing** in the simulator: the DSP reads 41 b9 (`keymgr_get_value(0x20)` `0x1039EF7A`, used at `0x10454A56` in the UI event-value switch) but no screen reacts, also after the OK workaround. Same root as the status-screen key problem [G]. User Tv/Av are body-side anyway (map-ae), so scenarios set them with `ae`. | [C] effect |
| **Continuous drive:** the DSP signals ready again ~110K steps after each frame and accepts 12 frames in a row at 14.4M steps/frame (≈ 4.65 fps) from the configured snapshot; all 12 files are written (last one ~565M steps after the burst). It also withdraws ready briefly after a file write (map-mem); the burst logic now waits for it to come back. Who enforces single vs continuous drive is the body (the DSP just processes each exposure the body triggers) [L]. | [C] |
| **Dark frame with real long-exposure timing: not taken.** The same 43 (`1B 28 30`) gives a dark frame with the old 6.5M-step shutter (map-dark's `runs/tv1B`) but **none** when the shutter really stays open 32 s (`-DshootRealTiming=true`, map-dark's KxSensor/KxRawProc applied in a scratch build). ISO 400 in M likewise. So the NR decision seems to depend on something time-related (measured exposure, temperature drift, RTC) [G]: for map-dark. | [C] observation |
| **ISO 1600 capture never finishes** in r9 (file never complete within 900M): probably high-ISO NR using the raw engine `0x40061000`, which map-dark's KxRawProc models [G]. | [C] observation |

## 2. Decoded CPUCOM trace: `-DcpucomTrace=FILE`

`KxCpucomTrace` (new), hooked in `BodyCpu.endFrame` (one line; also covers `-DbodyCpu=emulated`). Every frame, both directions, with step and emulated time; relative paths go to the out dir. `-DcpucomTraceRepeats=false` collapses identical consecutive frames.

```
#4 step=434062713 t=6.5582s
   DSP>CPU 00 receive[0] (empty)
   CPU>DSP 43 Ae[24]: 84 74 28 40 00 ...
            | TVD 84 = 1/256 s (TV8 65), AVD 74 = f/8.0 (AV8 48), SVD 28 = ISO 200 (SV8 48), XVD 40 = bias +0.0 EV, ...
#7 step=500495110 t=7.6035s
   DSP>CPU 1F sub-command[2]: 16 01
            | sub 0x16 = 01 (meaning unknown) (body table 0xE48A8)
```

Decoded: DSP→CPU 01 status, 02, 03 counts, 04 version, 05 settings (named bytes + body destinations), 06, 1F subs (02/04/05/06/08/1F/20/21 named), 45 request, A5, A6 (AF shift), 4x requests; CPU→DSP 40 State (code names), 41 CpuSwitch (held buttons, dial, AF/MF, ring, e-dial), 42 Mode, 43 Ae (all four values in units, b15 EV comp), 44 Af, 45 Battery, 47/49 Strobe, 48 Lens (kind, LC bytes, LensType, table name), 4A–4D (16 × u8), 4E, 53, 57 AfPintShift, 58 PowerOn, 5C. Everything else: raw hex.

## 3. Body state for scenarios (`KxBodyAe`, `KxScenarioTools`)

| Command | Meaning |
|---|---|
| `lens NAME\|HEX…` | send a 48 Lens message. Names: `kit18-55` (RAW_PENTAX_KX.PEF LensInfo), `kit18-55-b` (IMGP6431.DNG), `none` (zeros). HEX is padded to 67 bytes. `-DshootLens=` sends one at start (after the start-up messages) |
| `ae k=v …` | body exposure state; **switches the release 43 to the program model** (below). Keys: `bv` (APEX scene brightness), `iso=200\|auto\|dsp`, `tv=1/250\|30\|bulb`, `av=8`, `xv=-0.7\|dsp` (EV, + = brighter), `fmin`/`fmax` (lens range, default f/3.5…f/22 [G]), `mode=legacy` |
| `ae-next tv=… av=… iso=… xv=…` or `ae-next 7C 74 28 40` (or `tvd=`/`avd=`/`svd=`/`xvd=` hex) | 43 bytes for the next release only; unset bytes are computed |
| `dial X` (existing) | now also sends a 43 (current values) 10M after the 41/42, so the DSP redraws; allow ~40M more before checking the screen. `-DinputDial43=false` = old behaviour, `-DinputDial43Delay` |
| `shoot [TIMEOUT] [hold=STEPS]` | `hold=` keeps FULL down that long from the command: bulb |
| `continuous on\|off` | body re-fires while FULL is held |
| `burst N [TIMEOUT]` | hold FULL with continuous drive until N frames are exposed (or the DSP stops accepting them), release, wait for the files; an expect |
| `expect-exif PATH\|last exposure=1/125 fnumber=5.6 iso=200 bias=-0.7 program=3 focal=26.25` | EXIF of a card JPEG (exposure ±8 %, ISO/program exact, others ±3 %) |

Options: `-DshootModes=true` (program model without a scenario), `-DshootBv`, `-DshootIso=N|auto`, `-DshootTv`, `-DshootAv`, `-DshootXv`, `-DshootLens`, `-DtvdOffset=0x43`, `-DinputSwitches=10 hex bytes` (base 41 state, e.g. ring off A / AF-MF), `-DshootPinLog=true` (log every 0x5A7.7 change).

**Program model** (only after `ae` or with `-DshootModes`; otherwise the legacy `38 28 30 00` stays, so existing captures are byte-identical). Mode = the body's own dial. Ev = Bv + Sv, target T = Ev − comp:
- P, AUTO, scenes, movie: Av = clamp(T/2 − 1, lens), Tv = clamp(T − Av, 30 s…1/4000);
- Tv: user Tv, Av = clamp(T − Tv); Av: user Av, Tv = clamp(T − Av); M: user Tv/Av (bulb: 43 says 32 s [G], shutter open while FULL is held); Sv: P with the Sv-mode ISO.
- ISO and EV compensation come from the DSP's settings (05 at boot, `1F` subs 02/04/05/06/08/21) unless the scenario sets `iso=`/`xv=`. Auto ISO: from the range minimum, raised in 1/3 steps up to the range maximum to keep Tv ≥ 1/60 (P, Av) or Av within the lens (Tv). User Tv/Av default to the body defaults 1/125 s, f/8.
- 43 b15 = EV comp ×8 (body `0x34673`) [L].

**Timing.** In the program model the shutter stays open 2^−Tv s at 67M steps/s (30 s = 2.1G steps, about 50 s on the Mac). Legacy values keep the old 1M-step shutter unless `-DshootRealTiming=true` (then 0x38 = 2.6 s; that breaks the step budgets of existing scenarios, so it is opt-in).

**Dark frame** [G, untested end to end because no dark frame was triggered with real timing]: after a ≥ 1 s exposure in the program model, the body re-sends its 41 every 25M steps for 600M (`-DshootDarkPoll`, `-DshootDarkWindow`) to see the DSP's 01 status; when byte 4 bit 3 (0x08, map-dark's "dark exposure waiting") shows, it pulses INT3 after `-DshootDarkDelay` (1M). `-DshootDark=false` turns it off. The DSP tolerates a missing INT3 (5 s timeout).

**Continuous drive:** `-DshootContinuous=true` or `continuous on` / `burst`. After a frame, if FULL is still held, the next frame starts at max(done, t0 + 1/`-DshootFps` (4.7)) once ready is low; a ready withdrawn before INT0 (t0 + 2M) cancels the frame and waits for ready again (map-mem); no ready within `-DshootBurstWait` (400M) ends the burst without counting an abort.

## 4. Verification [C]

- `scenarios/emu-suite.sh` (Mac, sequential, ~3.5 min): `emu/dial_redraw` (Av/Tv guide CRCs + decoded-trace checks), `emu/ae_modes` (Av/Tv/P/M + DSP auto ISO via EXIF), `emu/ae_next`, `emu/long_exposure` (M 8 s, bulb), `emu/burst` (6 + 2 frames). All pass.
- **Full `run-all.sh` passes on r9 + changes and on r10 + changes** (box suites run on the Mac with `MAC=1`: the box was unreachable). Capture-test sizes are byte-identical to the baselines: r9 7,118,656 B, r10 5,317,107 B. Logs: `~/pentax-kx-hacks/agents/emu-tools/out/run-all.log`, `out/run-all-r10.log`.
- Runner copies accept `AGENT=` (box folder), `PAR=` (box parallel), `MAC=1` (new `scenarios/run-mac.sh`, same options as run-box, one job at a time), `SERIAL=1` (capture-suite one job at a time), `CAPTURE_SIZE=` (r9 copy only).
- `KxSelfTest`: same result as r9 (1 pre-existing failure "shift+space"), plus a new check that a dial change sends one 43.
- Dark-frame polling only runs while no input is queued or held (a first version disturbed the next press).

## 5. Still missing

- e-dial (UI ignores it), so user Tv/Av can only be set by scenario; the DSP-side reaction to Tv/Av changes is untested.
- Why real 32 s timing suppresses the dark frame; the dark INT3 answer is therefore untested.
- EXIF 1/180 cap; 43 bytes 4–14 and 16+ (AEB, program mode, Bv) are left zero.
- Lens table: two positions of one lens; aperture range is a guess, not read from the lens data.
