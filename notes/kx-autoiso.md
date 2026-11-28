# K-x 1.03: Auto ISO in M (body CPU patch + DSP UI mod), 2026-11-12

Agent "autoiso". Roadmap item F2. **Simulation and static analysis only. Nothing has been flashed, and nothing here makes flashing safe.** A body CPU that does not boot is a total brick on a real camera.

Tags: **[C]** ran it in the simulator or read the code, **[L]** likely, **[G]** guess. Body addresses are body flash/RAM (`kx103_bodycpu.bin` at 0x80000). DSP addresses are main image (0x10000000).

Workspace: `~/pentax-kx-hacks/agents/autoiso/`.
- `patches/`: `mk_body.py` (builder with old-byte checks), `kx103_bodycpu_autoiso.bin`, and `*.patches.txt`.
- `update/`: `FWDC206B.BIN` and `kx_dec_autoiso.bin`.
- `scenarios/` and `gate.sh`.
- `diffs/KxBodyCpuEmu.r18.diff`.
- `src/` (merge-r18 plus the one diff).

DSP mod: `~/pentax-kx-hacks/decomp/mods/autoiso/` (README, patches.txt, src/aiso.s, test/). Names: `kx-names-autoiso.tsv`.

## Result

In M, the user picks AUTO on the ISO screen. The body then keeps the user's Tv and Av, picks the ISO inside the Auto ISO range, and applies exposure compensation. **The patched body boots and releases in the emulated body**, both in stock modes and in M + AUTO. The update file passes the updater's checks, and the updater writes the body exactly as patched [C sim]. The full gate (`gate.sh`) PASSES.

## 1. How the stock firmware handles ISO in M [C]

- **DSP to body.** The DSP's M-mode ISO (setting `0x45`) arrives at body RAM `0x3466F` in two ways:
  - `1F 21 v`, handler `0xA3088`;
  - `05` byte 0x18, at `0xA2560`.
  - Neither path clamps the value. The value is an SVD (0x28 = ISO 200). The general ISO (setting `0x35`) goes through `1F 04` to `0xA3C32`, where FF means AUTO (Auto ISO flags, `0x34669` = FF).
- **The M exclusion.** On every recompute (`0x996B6`), `ae_dial_to_program` `0x9B298` maps the dial to program 8 (M) through table `0xE4514`. It uses 0x11 if the aperture ring is off A.
  - `ae_fix_iso` `0x9AD44` then branches at `0x9ADCA` for program 8/0x11.
  - That branch clears the Auto ISO flags (`0x345F9.0`, `0x345F8.6`, `0x346BB.4`) and sets `0x34669` = `0x34668` = `0x34666` = `0x3466F`.
  - It also forces XV `0x34670` = 0x40 (43 b3) through `0x346BE` bit 5.
- **Program 7 (TAv) is latent and complete.**
  - The Sv solver is `0x908A6` (initial) / `0x906D8` (loop). It is called instead of `0x9058C`/`0x902A4` when program == 7 (`0x93B00`, `0x93B42`, `0x93B78`).
  - It solves `Sv += clamp(Tv + Av + 0x80 − Ev − 0x40, 0..0x80) − 0x40` (`0x90A3A`; Ev `0x34702` = (Bv `0x34780` + 2)/4 + Sv + XV + …, at `0x8F2C8`).
  - Because Ev contains the current Sv, the result is the exact solution, clamped to the auto range `0x3466A`…`0x3466B`.
  - Stock TAv ignores EV compensation in Sv. It applies `0x34673` only to `0x3470A`/`0x3470B`.
  - 43 b2 (SVD) = `0x34706`. Units: `0x34780` steps 32 per EV, while Ev/SVD step 8 per EV.
- **Mode code.** Program 7 reports 42 b0 = 0x0D (`0xE49E4[7]` → `0xA4410`). The DSP has no screen for 0x0D: the LCD goes black (map-ae).

## 2. Body patch (4 sites + 107 bytes in free flash at 0xEC000) [C]

Built by `patches/mk_body.py`. Every site checks its old bytes first. The adjustment block `0xF8000–0xFBFFF` is asserted unchanged. The free flash at `0xEC000` was FF. Nothing references `0xEBAB2–0xF7FF7` (searched for `ldi`/pointer constants).

| Addr | Old → new | What |
|---|---|---|
| `0x9B2D8` | `9BED4514 0204` → `9BECC000 971C` | Dial-table lookup → `call autoiso_dial_hook` |
| `0x9ADE0` | `9B3045F9 80E0` → `9BECC040 971C` | M branch of `ae_fix_iso` → `call autoiso_m_sanitize` |
| `0xE4A00` | `000A4410` → `000A441A` | `0xE49E4[7]`: program 7 reports mode code 8/9 (M) instead of 0x0D, so the DSP keeps its M screens |
| `0x90A3E` | `9B3C4702 05C0 AC04` → `9BECC080 970C 9FA0` | `0x90A3A` (TAv only, 2 callers) → `jmp autoiso_tav_delta_comp` |
| `0xEC000` | FF → 42 B | `autoiso_dial_hook`: stock lookup, then if program 8 **and** ring at A (`0x34129.0`=0) **and** not bulb (`0x346BE.0`=0 [L]) **and** `0x3466F` == FF → program **7** |
| `0xEC040` | FF → 20 B | `autoiso_m_sanitize`: stock instruction; if `0x3466F` == FF still reaches the M branch (ring off A, or bulb), `r8` → constant `0xEC07E` = 0x28, i.e. ISO 200, never a raw FF |
| `0xEC080` | FF → 40 B | `autoiso_tav_delta_comp`: tail of `0x90A3A`, plus `+ (s8) 0x34673` (EV comp ×8, positive = brighter = higher Sv) |
| `0xEC0FC` | FF → word | Balance word, so the 512 KB big-endian u32 word sum stays 0 |

So "M + ISO AUTO" becomes program 7 internally. Everything else about M is reported unchanged (mode code 8, M screens, user Tv/Av via `0xA448A`). With a fixed M ISO, the hook leaves program 8, and the code paths are byte-for-byte the stock ones.

**Checksums.**
- Update container: main section and body section are each a zero u32 word sum (`kx_fw.py check`: both OK). The updater checks this as FIRMWARE DATA ERROR (kx-fwupdate.md).
- Body boot self-check: none found [L]. There are no reads of the header/balance area apart from the version accessors `0xC9260`–`0xC92F4`. Either way the word sum is kept at 0, and the emulated body boots.
- The header balance word `0x8007C` is untouched.

## 3. DSP mod (sub-agent, `~/pentax-kx-hacks/decomp/mods/autoiso/README.md`) [C sim]

`Scr0104_IsoSetting` gives M (mode 5) the P-style AUTO row plus the fixed row (`0x1036250E`). Choosing AUTO in M stores `0x45` = FF, which sends `1F 21 FF` and makes `05` byte 0x18 = FF. Cancel restores `0x45`.
- The patch is 184 B at `0x10670000`, plus a fix-up word at `0x107FFFF0`. It changes 3 sectors: `0x10360000`, `0x10670000`, `0x107F0000`.
- Image: `~/pentax-kx-hacks/decomp/build/autoiso/kx_main.bin`.
- Choosing AUTO in M also sends `1F 04 FF`: P's ISO becomes AUTO too. Stock M edits already overwrite P's ISO the same way.

## 4. Gate (`~/pentax-kx-hacks/agents/autoiso/gate.sh`, Mac, emulated body, `-DstopIdle=300`) — PASS

| | Check | Evidence |
|---|---|---|
| G1 | M, fixed ISO, stock DSP: patched vs stock body | Both write a JPEG; card images byte-identical |
| G2 | P / Av / Tv release (Bv forced 0x300) | Same: identical cards |
| G3 | M, fixed ISO, DSP mod | Identical cards (`05` b0x18 = 28) |
| G4 | M + AUTO (EEPROM `0x45`=FF → `05` b0x18 = FF), 3 releases with metered Bv 0x300 / 0x318 / 0x340 | 42 b0 = 08; 43 = `7C 74 31` / `7C 74 2B` / `7C 74 28` (last one clamped to auto min); 3 JPEGs; EXIF Manual, 1/125, f/8, ISO 400 / 200 / 200 |
| G5 | EV comp ±1 EV (`0x34673` = 08 / F8) | SVD 0x39 / 0x29 (0 EV: 0x31) |
| G6 | Updater rehearsal with `update/FWDC206B.BIN` (`-Dfwu=true`, `scenarios/fw_update_autoiso.scn`) | PASS 5 expects; phase 1 programmed 64 body blocks ("adjustment area kept" for 0xF8000/0xFA000); `body_after.bin` == patched body; DSP flash == mod image (3 sectors erased/programmed). Then G4 again from `body_after.bin` + `flash_after.bin`: PASS, same SVDs |
| G7 | `boot_initial_setting.scn` with the official `~/pentax-kx-hacks/sim/build/kx` and the patched body | PASS (EDB5E435 / 30714CFA) |

Further runs [C]:
- **Stock body + DSP mod with AUTO in M:** 43 SVD = **FF** and no JPEG. **The DSP mod must never go to a camera without the body patch.**
- Run before the bulb guard: v1 gate PASS (`out/gate_v1.txt`).

### Reproduce
```
cd ~/pentax-kx-hacks/agents/autoiso && ./mk.sh && python3 patches/mk_body.py ~/pentax-kx-hacks/fw/kx103_bodycpu.bin patches/kx103_bodycpu_autoiso.bin
./gate.sh        # ~15 min on the Mac
# one run: EEPROM=scenarios/eeprom_configured_m_auto.bin ./run.sh NAME 1260 patches/kx103_bodycpu_autoiso.bin \
#   ~/pentax-kx-hacks/decomp/build/autoiso/kx_main.bin -Dscenario=$PWD/scenarios/m_auto_three.scn -DbodyForce=34780=0300,34780=0318@450M,34780=0340@720M
```

### Simulator addition (`diffs/KxBodyCpuEmu.r18.diff`, opt-in)
`-DbodyForce=ADDR=HEXBYTES[@DSPSTEP],…` overrides body data **loads** of those bytes from a DSP step on. Stores still happen. It is used to set the metered Bv `0x34780`, which the AE-sensor model cannot produce: the stub always gives 0x54, which reads as dark, so ISO goes to max. It was also used for `0x34673`.

### Sim notes
- The 4-way/OK keys are DSP GPIO, sampled only when a `41` arrives. With the emulated body, no `41` is sent for them, so the ISO screen cannot be driven by keys in emulated mode. G4 therefore sets `0x45` = FF in the EEPROM. The key path is covered by the DSP mod's own scripted-body test.
- After `dial M` the mode guide stays up until a body switch event (a half-press tap). This is unchanged from stock.
- SVD ≥ about 0x39 makes the DSP stall after IPU job 1. This is the known high-ISO simulator gap, also seen with the stock body in P. Gate brightness values keep SVD ≤ 0x31. A 0x39 shot was exposed by the body (43 `7C 74 39`, full mirror/shutter/readout) but produced no JPEG.

## 5. Risk for a real body

- **Brick risk is in the flashing, not the patch logic.** Every update rewrites all 512 KB of body flash (phase 1, no version gate). A power cut there is the worst case of any update, stock included (kx-fwupdate.md; not simulated with the real body). The patch adds no new boot-path code: the hooks run only inside the AE recompute.
- **Code correctness:** 4 hooks, hand-assembled and checked with `objdump -m fr30`. They clobber only r12/r13 (scratch at both sites) plus r4 (the return value) or r8 (reloaded from the stack by `ldm1`). The `0x90A3A` site is a leaf function, which is why it uses `jmp`, not `call`. All of it ran in the emulated core. The emulator is not the silicon, so instruction timing and flash-wait effects are untested.
- **Behaviour differences of M + AUTO (program 7) vs stock M [L, from code, not run]:**
  - Sites that test program == 8 behave as non-M (`0x965BA`, `0x96F1E`, `0x99642`, `0x97B6A`).
  - XVD (43 b3) = `0x34670` like P/Av/Tv, not the forced 0x40 of M. In the sim, EXIF ExposureBias then reads +8.0, the same as stock P/Av/Tv with this EEPROM.
  - E-dial Tv/Av stepping uses `0x98DFC`'s program-7 branch (not modelled).
  - Bulb: if `0x346BE.0` is the bulb flag [L], bulb stays stock M at ISO 200. Whether TAv stepping can reach bulb at all is unknown.
- **Stock body + mod DSP gives SVD FF** (shown above). Flash both together or neither.

## 6. Not verified
- Real metering: Bv came from `-DbodyForce`, so the absolute exposure level is not checked. The simulator's P line is limit-clamped (no lens), so M-auto could not be compared with P at the same Bv.
- E-dial in M + AUTO, bulb, flash (sync Tv, P-TTL with auto ISO), live view and movie in M with AUTO, and the ring-off-A fallback (`autoiso_m_sanitize` never triggered in a run).
- The DSP status-screen ISO readout in M + AUTO. The status screen showed "200" before the half-press in both stock and mod; not traced.
- The body-side update phase with the real body CPU. The updater's body side is a model.
- Minimum shutter speed in Av/P (`0x90546`): not done.
