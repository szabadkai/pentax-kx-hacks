# K-x exposure program map (round map1, topic "ae", 2026-11-06)

Question M1: is the exposure program (P-line, Auto ISO, Tv/Av limits, per-mode choice of Tv/Av/Sv) computed on the DSP or on the body CPU?

Tags: **[C]** confirmed (ran it in the simulator, or read the code), **[L]** likely, **[G]** guess. Body addresses are body-CPU flash/RAM (`kx103_bodycpu.bin` at 0x80000); DSP addresses are main image (0x10000000).

## Answer

**The body CPU owns the whole still-exposure program.** [C]

- **Body:** maps the mode dial to a program, keeps the user Tv/Av (e-dial), runs the P-line and Auto ISO, and writes the final TVD/AVD/SVD into `43 Ae`.
- **DSP:** sends only *settings* (ISO/AUTO, Auto-ISO range, M-mode ISO, Sv-mode ISO, EV compensation, ISO expansion, EV step, metering, …) through `05` (all at once) or `1F sub val` (one at a time). It displays the `42`/`43` results.
- **The DSP AE strings are not the still program.** `[P-Line] IsNoLens / IsPermitAvRing`, `[Calc] NextAvd / CalcLvd`, `[Av] MinAv8 / MaxAv8 / CurrentAv8` all sit in one debug-dump function, `0x103BAC9E`. It dumps the **live-view AE** objects (`CAutoExposureConfig`, `CAutoExposureService`, `CImageTuningReferInfo`, "Result of LiveViewAE Calc", `iBv8 = iAv8 + iTv8 - iXv8 - iSv8 - iLogMag8`). Those objects drive the preview gain and exposure time and work out a Bv from the image. [C location; role L]

Consequences:

- **TAv:** the body already has it as program 7. It needs a **body patch** (one byte proves it) plus DSP UI work.
- **Auto ISO in M and a minimum shutter speed in Av/P:** no DSP-only patch reaches them cleanly. The DSP-only fallbacks are closed loops that resend ISO settings; see "Hook points".

## Per-mode decision table

Measured with the **emulated body** (`-DbodyCpu=emulated`, real body firmware), configured EEPROM, ISO = AUTO (range 0x28–0x40), no lens, and the AE sensor stub (dark scene). All values are `43` bytes 0/1/2 = TVD/AVD/SVD. [C]

| Dial | Body program `0x34620` | `42` b0 mode code | TVD | AVD | SVD | Tv from | Av from | Sv from |
|---|---|---|---|---|---|---|---|---|
| AUTO PICT / scenes | FF (AUTO) / 0 | 01 / 00 | 80 | 74 | 40 | body P-line | body P-line | body Auto ISO (scene-specific limits) |
| P | 0 (Hyper-P shifts to 4/5) | 00 | 80 | 74 | 40 | body | body | body Auto ISO, or the fixed ISO |
| Sv | 6 | 0F | 80 | 5C | 28 | body | body | DSP setting → `0x3466E` → `0x3466D/0x34666` (sub 2) |
| Tv | 3 | 04 | 7C = user | 74 | 40 | **body** (e-dial, `0x34660`) | body | body Auto ISO |
| Av | 2 | 05 | 80 | 74 = user | 40 | body | **body** (e-dial, `0x34663`) | body Auto ISO (shutter threshold [L]) |
| M | 8 (0x11 with the ring off A) | 08 | 7C user | 74 user | **28** | body (e-dial) | body (e-dial) | **DSP setting `0x45` → sub `0x21` → `0x3466F`**; Auto ISO forced off |
| (TAv, patched) | **7** | **0D** | 7C user | 74 user | 40 auto | body | body | body TAv ISO routine `0x906D8` |

Notes on the table:

- Programs 9–17 (= program + 9) are used when the aperture ring is off A (`0x34129` bit 0).
- AUTO maps to FF. Mode code 1 is AUTO PICT.
- **Mode-code map** `0x34620` → `42` b0 (table `0xE49E4`): 0→0 (or 2), 1→3, 2→5, 3→4, 4→7, 5→6, 6→0xF, **7→0xD**, 8→8/9, 9–16→0xA, 17→0xB/0xC. [C]

### Encodings

| Value | Formula | Anchors | Tag |
|---|---|---|---|
| **TVD** | 8·Tv(APEX) + 0x44 | 0x1C = 30 s and 0xA8 = 1/6000 s (the body's own limits `0x34720`/`0x34718`); 0x7C = 1/125 (the Tv-mode default) | [C limits; formula L] |
| **AVD** | Probably the same +0x44 offset | 0x74 = f/8 default | [G] |
| **SVD** | 8·(Sv(APEX) − 1) | 0x20 = ISO 100, **0x28 = 200**, 0x40 = 1600, 0x50 = 6400, 0x58 = 12800 (`0x34721` default max), 0x60 = 25600 (K-r) | [L] |

- **EV comp** (`0x34673`): s8 ×8, subtracted from Sv at `0x904EA`. [L]

## Data flow

### DSP → body: the settings struct

- **The DSP's `05` builder** is `0x103A2468`. It is called by `0x103A2BE2`, which sends through `0x10388EC0` → `0x103890C4`, send type 0. [C: watch on the frame buffer `0x8062A62C`]
  - It reads camera settings through `0x10379C8E(obj, settingId)` into a struct **indexed by the body's `1F` sub-command number**, then packs it into the 39-byte `05`; some subs are nibble-packed. [C]
- **Send types** (table `0x105DDDC0`):

  | Type | Frame | Sender | Callers |
  |---|---|---|---|
  | 0 | `05`, 39 B | `0x10388EC0` | `0x103A2BE2` |
  | 1 | `1F`, 2 B (sub, value) | `0x10388EE8` | 28 call sites |
  | 2 | `06`, 9 B | `0x10388ED4` | **none** |
  | 3 | `2F`, variable | `0x10388F02` | |

  [C]

- **`06` (the 9-byte partial update: Tv `0x34662`, Av `0x34665`, …) is never sent by the K-x DSP.** `0x10388ED4` has no caller or pointer. [C static]
- **The DSP never sends `1F 3F` (Tv) or `1F 40` (Av).** A `1F 3E` (program code) sender exists at `0x103C9740`, but it is unreferenced dead code. [C static]

#### Main subs

Body handlers are in table `0xE48A8`; every handler stores its value, then calls the recompute `0x996B6`. [C]

| Sub | DSP source (setting id) | Body variable | Meaning |
|---|---|---|---|
| 01, 3E | — (DSP never sends 01; 3E sender dead) | `0x34620` | program code — **overwritten again by the dial in the same recompute** (see below) |
| 02 | `0x9A` | `0x3466E` (clamped by `0xA3BF8`) | Sv-mode ISO [C: Sv uses it] |
| 03 | `0x99` | `0x34672` | ? |
| 04 | `0x35` (stills), `0x3B`/`0x38` (other mode classes, picked by settings `0x122`/`0x123`) | `0xA3C32`: FF → Auto ISO on (`0x345F8.6`, `0x345F9.0`, `0x346BB.4`, `0x34669` = FF, `0x34668` = auto min); else fixed ISO | ISO setting [C] |
| 05 / 06 | `0x36`/`0x37` (or `0x3C`/`0x3D`, `0x39`/`0x3A`) | `0x3456B` / `0x3456C` → clamped into `0x3466A` / `0x3466B` by `0xA3B4A` | **Auto ISO range** [C] |
| 08 | `0xA`/`0x9` via `0x1036B1DA` | `0x34673` | EV compensation [L] |
| 1F / 20 | | `0x34721` max / `0x34731` min Sv (0x50/58/60/60; 0x28/0x20) | ISO expansion [L] |
| **21** | **`0x45`** | **`0x3466F`** | **M-mode ISO** [C: poking it changes M's SVD] |
| 3F / 40 | — (not sent) | `0x34662` / `0x34665` | Tv/Av "from DSP" (only applied in Tv/Hyper and Av/Hyper, `0x9AF76`/`0x9B080`) |

- The DSP also caps Auto ISO at 0x40 when setting `0x95` is 9 or 0xC (`0x103A262A`); setting `0x95` is a scene number [G].
- `05` byte 1 = setting `0x95` → body `0x34622`.

### Body → DSP

- **`43` Ae** builder `0xA8A58`: b0 TVD = `0x34527`, b1 AVD = `0x34528`, b2 SVD = `0x34706`, b3 = `0x3450F` (XVD label; 0x40 in M, 0 elsewhere; M-mode deviation [G]), b15 = EV comp `0x34673`. [C]
- **`42` Mode**: b0 mode code, b6 = current ISO `0x34666`, b14/15/16 = user Tv `0x34660`, user Av `0x34663`, ISO `0x3466C`. [C, seen in runs]

## Body AE map

| Address | Name | What | Tag |
|---|---|---|---|
| `0x9B298` | `ae_dial_to_program` | Dial index (`0x34050` bits 4:1) → table **`0xE4514`** `FF FF 00×10 03 06 02 08` → `0x34620`. +9 with the ring off A; DSP state 0x0B/0x0C → program 2/9. **Runs on every recompute** (`0x996B6` → … → `0x9B298`: seen after every switch event, every `05` and every `1F`) | [C] |
| `0x996B6` | `ae_settings_changed` | Recompute entry, called by every `05`/`06`/`1F` handler and on switch events | [C] |
| `0xA4342` | `ae_program_to_modecode` | `0x34620` → `0x34500` (`42` b0) via `0xE49E4` | [C] |
| `0xA448A` | `ae_select_tvd_avd` | Per program (`0xE4A34`): copies the computed `0x34704`/`0x34705` or the user `0x34660`/`0x34663` into `43` TVD/AVD | [C] |
| `0x97AE0` | `ae_autoiso_permission` | Per program, decides whether Auto ISO applies. Program 8 → flag `0x346B2.4` (no Auto ISO); Tv/Av only with `0x345A5`/`0x345A6` ∈ {3, 4} | [C read; flag meanings L] |
| `0x9AD44` | `ae_fix_iso` | **The M exclusion:** if program is 8 or 0x11, clear the Auto-ISO flags and set `0x34669` = `0x34668` = `0x34666` = **`0x3466F`** (`0x9ADCA`–`0x9AE3C`). Sv (6) uses `0x3466D` | [C: watch + poke] |
| `0x8F576` | `ae_svd_from_iso` | `0x34706` = `0x34666` (+ flash/EV offsets) | [C] |
| `0x9058C` | `ae_autoiso_initial` | SVD = clamp(0x8A − Bv/4 + 8·`0x3456D`, auto min, auto max). Skipped for Sv | [L] |
| `0x902A4` | `ae_autoiso_threshold` | **Auto ISO with a shutter threshold.** Threshold TVD comes from: the scene (0x94 = 1/1000 for sport-like scenes); the focal length (`0x8F472`, 3·Fv/4 + 0x60); or `0x90546` = `0x8F554()` − 8, shifted ±8 by **`0x3456D`, which nothing writes** (a leftover Auto-ISO "parameter" [L]). Per-program dispatch `0xE1DB0`: P/1 → `0x90412`; Av, 4 and 9–18 → `0x90428` (raise Sv by threshold − TVD); Tv/5 → `0x9043E`; Sv/TAv/M → `0x90464` (no raise) | [C read; the emulator never reaches it: no real metering] |
| `0x908A6`, `0x906D8` | `ae_tav_iso_initial`, `ae_tav_iso` | **TAv (program 7):** Sv from user Tv `0x34660` + user Av `0x34663` via `0x90A3A`, clamped to the auto range. Called instead of `0x9058C`/`0x902A4` when program == 7 (`0x93B00`, `0x93B48`, `0x93B7E`) | [C read] |
| `0x9AF76`, `0x9B080` | `ae_apply_dsp_tv`, `ae_apply_dsp_av` | Apply `0x34662`/`0x34665`; P/AUTO switches to Hyper-Tv (5) or Hyper-Av (4) | [C read] |
| `0x98DFC`… | `ae_av_step` | Changes user Av by clicks (1/3 or 1/2 EV steps); programs 7 and 8 are special-cased. The e-dial is handled on the body | [L] |
| `0x944E0` | `ae_defaults` | Tv 0x7C, Av 0x74, Tv limits 0x1C/0xA8, Sv 0x28–0x58 | [C] |

## TAv experiment [C]

Run: `-DbodyCpu=emulated -DbodyAdjPatch=FB154=00,E4520=07` patches the dial table entry for the Tv position to program 7. Turning the dial to Tv then gives:

- **`42` b0 = 0x0D**;
- **`43` = TVD 7C (user), AVD 74 (user), SVD 40** (Auto ISO, top of the range in the dark).

M gives `7C 74 28`. So the body firmware has a working TAv.

**The DSP shows a black LCD for mode code 0x0D** (the M guide appears normally right afterwards). The K-x DSP UI has no TAv screen. [C]

## Hook points

### TAv

| Route | How | Verdict |
|---|---|---|
| **Body patch** | One byte in `0xE4514` (e.g. replace Sv, index 13, or use M + Auto ISO via a small change in `0x9B298`) | Works in the emulator. Needs DSP UI for mode 0x0D: a guide/status screen, and ISO shown as auto |
| DSP only, `1F 01 07` | Have the DSP send the program-code sub | **Does not stick:** the handler's own `0x996B6` recompute re-runs `0x9B298`, which rewrites `0x34620` from the dial. A poke of `0x34620 = 7` was reverted at the next switch event [C] |

### Auto ISO in M

| Route | How | Verdict |
|---|---|---|
| Body patch | `0x9AD44` (M branch at `0x9ADCA`), `0x97AE0` (M → `0x346B2.4`) and `0xE1DB0[8]` | Simplest: treat "M with ISO = AUTO" as program 7 (TAv semantics) |
| **DSP only** | In M with the DSP-side ISO = AUTO, compute Sv = Tv + Av − Bv and send **`1F 21 sv`**. The existing wrapper is `0x103A2280` (callers `0x1049A720`, `0x103C8DDE`, `0x103C989A`). The body applies it at once (poke test: SVD followed `0x3466F`) [C] | Feasible but closed-loop. It needs Bv on the DSP: `4F` Bvd/`4A` Lv, or 43 b3 XVD [G]. It lags one metering cycle, and the last value before SW-R wins [L] |

### Minimum shutter speed in Av/P

- **The body already raises Auto ISO below a threshold.** For Av and P that threshold is `0x90546` → `0x8F554`: focal-length based, minus 1 EV.
- **Body patch (best):** replace the threshold with a constant, or make an unused `1F` sub write `0x3456D` (±1 EV steps) or a new byte.
- **DSP only:** watch `43` TVD in Av/P; when TVD < the minimum, raise the auto-ISO floor with `1F 05`, or send a fixed ISO with `1F 04`. Closed loop again [L].

### Note on body patches

The body image sits inside the same firmware file (`kx_fw.py` already round-trips it). Whether a modified body CPU flash is safe is outside this note.

## Live view (DSP AE) [L]

- `CAutoExposureService` and the LV AE calculation (`0x103BAC9E` dump) run on the DSP for the preview: sensor gain, `ExpUs`, flicker limits, the `[IsoGain]` table.
- The body receives the DSP state through `01` byte 1 (0x0B/0x0C select special programs and ISO caps in `0x9B298`/`0x9AD44`).
- Whether LV still captures use the body's TVD/AVD/SVD was not traced.

## What was run

All runs are in `~/pentax-kx-hacks/agents/map-ae/out/` (scenarios in `~/pentax-kx-hacks/agents/map-ae/scenarios/`), on the Mac, configured EEPROM.

| Run | What it showed |
|---|---|
| `dial`, `half`, `edial` (scripted body) | The DSP sends `05` once at boot, `1F 16 01` / `1F 14 00`, and **no `05`/`06` on dial, e-dial or half-press**. With the scripted body the UI stays on P (it ignores the scripted `42`) |
| `dialemu` (emulated body) | The per-mode `42`/`43` in the table |
| `tav` | The TAv patch |
| `probe` | `0x9B298` runs on every recompute |
| `poke`, `poke2`, `m1`, `m2` | Body-RAM pokes: program 7 is reverted; `0x3466F` drives M's SVD; `0x3466E`/`0x34666`/`0x34668` do not |
| `avh` | `0x902A4` is never reached (no real metering in the emulator) |

**Simulator hack** (my copy only): `-DbodyPoke=DSPSTEP:ADDR=VAL;…` stores bytes in body memory at a DSP step (`diffs/KxBodyCpuEmu.bodyPoke.diff`).

## What the emulator lacks for this question

- AE sensor data, so the scene is always "dark" and the auto-ISO threshold path never runs;
- the e-dial on the body (quadrature input not modelled), so the user Tv/Av can't be stepped;
- injecting a DSP → body `1F` frame;
- lens data (AVD limits).
