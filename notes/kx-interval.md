# K-x F3: built-in intervalometer as a DSP-only mod (agent "interval", 2026-11-11)

Simulation and static analysis only. Firmware 1.03 (DSP `kx103_main.bin`, body `kx103_bodycpu.bin`). Simulator baseline `agents/merge-r18/src` plus two small `KxBodyIo`/`KxBodyLink` changes (below). Workspace `~/pentax-kx-hacks/agents/interval/` (`src/`, `diffs/`, `scn/`, `poc/`, `cards/`, `work/`, `run.sh`, `out/`). Names: `kx-names-interval.tsv`.

Tags: **[C]** ran it in the simulator or read the code, **[L]** likely, **[G]** guess.

## Verdict

**A DSP-only intervalometer is feasible [C in the simulator].** The roadmap's premise "the DSP sends no release command" is wrong: the DSP has two of them, used by factory code and by live view.

- **`79 00`** (DSP→body, no data) = "run one release". The body runs the complete mechanical cycle by itself (mirror up, first curtain, second curtain, readout edge, charge, `49`) and answers with a CPU-initiated `79` frame when it is done. The factory RELEASE AGING loop uses it [C].
- **`7B 04 b0 b1 00 00`** = release-sequence request with mode bytes; live view sends `7B 04 55 64 00 00` on entry (mirror up) [C]. The body routes it into the same function as SW-R (`0xB8FF8`) [C code].
- **In a shooting mode the DSP keeps its capture armed while idle**: `ReleaseSync::SetReady` drives the ready line `0x5A7.7` low as soon as a capture is possible (222.5M steps after a cold boot in M) and again after every shot [C]. So a 79 sent while the DSP is ready gives a normal capture: the DSP's own handshake answers the body and the JPEG is written [C, `poc/rel79.patch`, run `arm79`].
- **Proof of concept** (`poc/interval_arm.patch`, 47 bytes in memory): a hook in `SetReady` sleeps INTERVAL ms and sends 79. With no key pressed at all, the first 79 gives a complete capture and `DCIM/.../IMGP0001.JPG` [C, runs `arm79`, `iarm`, `iburst`]. **Repeated frames did not work yet in the PoC** (one file per run): see §5. The aging loop itself sends 79 forty times in a row from its own task without trouble [C], so the fix is a proper timer task [L].

## 1. RELEASE_AGING on the DSP side (question 1)

Start paths [C]: MODSET `[RELEASE_AGING]` (keyword index 7, executor branch `0x104C9D14` → `0x104CBF9C`) or Development Menu 2 row 2 "RELEASE AGING <MAN>/<AUTO>" (`0x104CA8D0`, strings `0x1060390C/24`). Both end in `0x104CC0DA` after a key press, which calls

`DevMenu_ReleaseAging(obj, count, screen)` **`0x104D2514`**, count = 100 for AUTO, 0 (endless) for MAN (`obj+0x7C`); a second caller `0x104CD706` runs it with count 1 and no screen.

| Step | Code | What |
|---|---|---|
| start | `0x104D2546/52` | GpioIntLine pin A low (`0x5A7.7`, ready) and pin B low (`0x5A7.4`) |
| | `0x104D3B82(obj,0)` | `02 02 01 00` (link flag byte; restored at the end) [C trace] |
| | `0x104D2580` loop | waits for **State (`40`) byte 0 bit 7** (field 4), 10 ms polls; the real body sends `85` (bit 7 set) [C] |
| per cycle | `0x104D25F0…` | screen "RELEASE TIMES %4d / %4d" (`0x10604A2C`) |
| | `0x103A0940(svc 0x8062A67C, owner, 0)` → `0x10383704` | **sends `79 00`** (only when count > 0, i.e. AUTO) |
| | `0x104D266A…0x104D278C` | plays the body handshake by hand: wait INT0 high, pin A high, wait INT0 low, pin A low, wait INT0 high, pin A high, wait INT0 low, pin A low, pin B high (1 ms polls) |
| | `0x1050968E` | camera-log release counter +1 |
| | `0x101AF08E(100)` | 100 ms pause |

- **No exposure, readout or file.** The capture pipeline is never asked for anything; there was no IPU job and no DCIM file in the aging run [C, `out/aging2`]. RELEASE AGING exercises the mechanism only.
- **Period in the simulator:** 41 releases in 1150M steps, about 28M steps (0.42 s emulated) per cycle with Tvd 0x80 (1/180 s) [C]. The real period is set by the body's mechanics plus the 100 ms pause.
- **Settings:** whatever the body's AE gives (here P mode, 43 = `80 74 40`, ISO 1600 per map-ae); the DSP sends nothing exposure-related.
- **Not the SW-R path on the DSP side** (no `CaptureProcess::RequestRelease`), but **the same release function on the body** (see §2).

## 2. The emulated body under aging (question 2)

`MODSET=cards/aging/MODSET.492 BUILD=build2 ./run.sh aging2 1400 -DbodyCpu=emulated -DstopIdle=300 -Dscenario=$PWD/scn/aging_modset.scn -DcpucomTrace=trace.txt` (MODSET = `[DEBUG_MODE EN] [RELEASE_AGING]`).

- **Yes, the real body firmware releases on every 79** [C]: per cycle `79 00` → body P04.3 ↑ (DSP INT0, mirror up) → P04.3 ↓ (exposure, shutter model fires INT3 after Tvd) → P04.3 ↑ (readout edge) → `4B 4C 44 48 53 59 5B 49` → charge → P04.3 ↓ → CPU-initiated `79 00` (done). Screen: `out/aging2/a_2.png` ("RELEASE TIMES 16 / 100").
- **Body side of 79** [C code]: follow-up `0xC7FB2` sets `0x342E2` bit 1 (echoed in State byte 2 bit 3) and clears `0x3408C` bit 3; the release then runs through the normal mechanics code (`0xB3068` sequence per kx-map-body). Gate: the body still checks the DSP ready line (P08.7 ← `0x5A7.7`): in the debug-mode run of the PoC (`out/ipoc`), where the DSP's capture is not armed and nothing drives the pin, a 79 produced **no** release [C].
- **Sim fix needed to get there:** the emulated body sends `41` only on its own switch changes, so DSP-side keys (pad/OK) were never sampled and debug menus could not be used. `KxBodyIo.applySwitches` now toggles P08.6 when a `41` from `KxInput` changes nothing on the body (41 b0.6, which the DSP overwrites with its own OK bit), so the body rescans and sends a `41`. `-DbodyGpio41=false` restores the old behaviour. With it, OK on the MODSET screen started aging [C]; `scenarios/boot_initial_setting.scn` with `-DbodyCpu=emulated` still passes (EDB5E435 / 30714CFA) [C].

## 3. Other DSP-originated release paths (question 3)

| Path | Finding |
|---|---|
| **79** | Above. Senders `0x10383704` (79), `0x1038363C` (78), `0x103837C4` (7A) share `0x103A0940` (mode 0/1/2); only aging uses it [C]. 78/7A set `0x342E2` bits 0/2 on the body; their effect was not run [G]. |
| **7B** | `CpuCom_Send7B 0x1038388C`, only caller `ReleaseSync::SendReleaseRequest7B 0x1041EA40` (16-byte arg block → b0 = mode bits, b1; optional 5 s wait for the body's `7B 02 xx 00` answer). Called from CaptureProcess handlers `0x10409006` (switch `0x105EB4A4`; the case at `0x104095E0` sends 7B then `ArmRelease`) and `0x1040A2AE` [C code]. **Seen on LV entry: `7B 04 55 64 00 00`**, body answers `7B 02 07 00` and runs a mirror sequence [C, run `lv`]. Body: data → `0x34610..13`, follow-up `0xC7FCE` sets `0x342E2` bit 3, main loop `0x81F0A` → `0xB8FF8` (the SW-R release function) [C code]. The b0 encoding for a plain viewfinder release was not determined; LV itself breaks in the simulator after the `EF/EE` link-mode change [C], so the 7B route was not run to a file. |
| **20** (switch injection) | Body RX handler `0xA2A18` copies DSP data into its switch images: PDR08 copy `S+0x2C` (SW-S/SW-R), sub-IC regs, remote SW-S/SW-R bits `S+0x7C` bits 2/3 [C code]. **No DSP code sends `20`** (all `0x10389DFC` call sites resolved: 01–05, 21, 43, 45, 64–66, 70–80, D8, E0–E2, F2–F6) [L]. A mod could send it, but poking the body's switch image alone did not release (run `poke20`) [C]; 79 is simpler. |
| **AUTORUN.492** | Keywords: END EXIT PAUSE WAIT GOTO IFGOTO ALLCLR CLS PRINT LANGUAGE COLOR **$** **%** GOSUB IFGOSUB RETURN IF ELSE WHILE INTERVAL CYCLE FILEOUT FSEARCH TIMERON TIMEROFF (`0x10601F80`). `%` = variables (`0x104C3764`). **`$ id n args…`** (`0x104C3EAC`) builds a generic message (id, count, words; `0x10487744…`) and posts it to a service through vslot 0x28 (`0x104C4AEA`), then waits on flag 0x3F [L]: an internal message, not a raw CPUCOM frame. Which service and whether a message id can start a release is not traced [G]. Needs SCRIPT_EN_MODE (debug mode) anyway. |
| **IR remote** | The DSP holds only settings (CFn 11 "AF with remote" → setting 0x12F, CFn 12 "remote in bulb" → 0x132, drive mode) and sends them in 05/1F [C cov-menu]. The remote's SW-S/SW-R arrive from the body as **41 byte 7 bits 1/2** (`0x34090` bits 2/3) [C kx-bodycpu]. No IR/remote strings or decoder in the DSP [L]. **Remote decoding and the self-timer countdown are body-side** [L]; neither is callable from a DSP timer. |
| 2 s / self-timer | Drive mode goes to the body with the settings; the countdown is not in the DSP [L, not traced]. |

## 4. Feasibility and mod sketch (question 4)

**Feasible as a DSP-only mod.** Mechanism: "when the DSP is armed and idle, send 79". Everything after that is the stock shot: body AE (43), mechanics, DSP exposure/readout/development/JPEG/RAW, review, file numbering.

- **Hook / timer.** A dedicated μITRON task (cre_tsk/sta_tsk or a cyclic handler, `ldi:32 fn,r12; int 0x40`) is cleaner than the PoC's hook in the capture task:
  - loop: `dly_tsk(interval)` (`Task::Sleep 0x101AF08E`); if the interval run is active, the camera is in a shooting mode, not in a menu/playback, and `ReleaseSync` is ready (ready line `0x5A7.7` low; e.g. read pin A state or hook `SetReady` to set a RAM flag), call `0x103A0940(0x8062A67C, 0x8062A680, 0)`;
  - wait for the shot to finish (the next `SetReady`, or the body's `79` answer) before arming the next delay, so long exposures and slow cards serialise naturally;
  - stop on count reached, any key, card full (DSP not ready for > N s), or power-off.
  - The PoC's direct hook in `SetReady` (capture task sleeping) blocks the shutter button during the interval; fine for a test, not for a product.
- **UI.** A Rec-menu row ("Interval shooting": interval h:m:s, count, start) in the aflens style (vtable copy of a Rec/Setup page, new screen class), or a drive-mode entry. Values in the camera-log store words (as aflens) or RAM only. While running: status-screen overlay "INT n/N".
- **Files per frame.** Whatever the image settings say: one JPEG, or PEF (+JPEG); same as a normal shot [C for JPEG].
- **Exposure.** The body's AE runs per release (P/Av/Tv/M); 79 does not change it. In M the values are fixed. AF: 79 does not half-press, so no AF per frame (use MF) [L: the aging/PoC runs never sent 44 AF].
- **Auto power-off.** The DSP's auto-off timer is reset by key events; the mod must reset it each frame or force "no auto-off" while running (SYSPARAM `DISABLE_LV_POWEROFF` exists for LV) [G: the auto-off reset entry point is not traced]. The body powers down after its own idle time too (`70 00` power-off from the body, state 6) [L].
- **Battery.** Each frame costs one full mechanical cycle plus readout and development (as a normal shot); between frames the DSP stays on with the LCD (turn the LCD/review off during the run to save power) [G]. The 4×AA K-x should manage several hundred frames [G].
- **NR.** Long-exposure NR (C13) still applies per frame: the DSP's own dark frame doubles the time above the NR threshold; set C13 Off for time-lapse (kx-map-dark-interval) [C code].
- **Bulb** is not covered (79 uses the body's Tv).

## 5. Proof of concept (simulation only, never for a camera)

All patches are in-memory (`-DpatchFile`), free flash `0x10670000`, never built into an image.

| Patch | What | Result |
|---|---|---|
| `poc/rel79.patch` | Hook the last call of `ReleaseSync::SetReady` (`0x1041E82C`) → stub: SetPinA, then `CpuCom_Send79 0x10383704(0x806451D4, 0x8062A680)` | Run `arm79` (dial M, an OK tap with `-DbodyTxPatch` window, 700M): the 79 goes out at 222.48M when the DSP arms at idle, the body releases at 229.85M, the DSP exposes, reads out, develops and writes **1 JPEG** (`expect-files 1` PASS). Later direct 79 calls are not sent (the command object stays locked: use `0x103A0940`) [C] |
| `poc/interval_arm.patch` | Same hook; stub sleeps 3000 ms (`Task::Sleep`) in the capture task, then `0x103A0940(0x8062A67C, 0x8062A680, 0)` | Run `iarm` (dial M, **no key at all**, 1300M): 79 at 376.36M (3 s after the arm), full release, **IMGP0001.JPG** written (shots remaining 12→11). Second cycle: the stub re-arms at 394.76M, sleeps, sends 79 at 560.73M, but a disarm queued during the sleep runs right after it (`0x5A7` 00→80) and the DSP never re-arms: **1 file, expect 3 FAILS** [C]. Blocking the capture task is the wrong design |
| `poc/interval_burst.patch` | Same, without the sleep | Run `iburst`: first 79 → JPEG; second call at 241.17M returns success (probe: lock and send OK) but **no 79 frame appears on the link**, then the DSP withdraws ready at 244.35M and does not re-arm: 1 file [C]. Cause not found [G: the 79 request collides with the post-shot `03`/State traffic, or the service needs the body's `79` answer consumed first] |
| `poc/interval_aging.patch` | Patch the aging loop (count 3, pins and INT0 waits removed, Sleep(3000)) | Run `ipoc`: in debug mode the shooting UI never comes up, the DSP never arms (ready stays high), the body ignores the 79: 0 files [C]. Aging only works because it drives the ready pin itself |

Reproduce (Mac, about 5 min each on a loaded machine):
```
cd ~/pentax-kx-hacks/agents/interval
BUILD=build2 ./run.sh iarm 1300 -DbodyCpu=emulated -DstopIdle=300 -Dscenario=$PWD/scn/interval_arm.scn -DpatchFile=$PWD/poc/interval_arm.patch -DcpucomTrace=trace.txt
BUILD=build2 MODSET=$PWD/cards/aging/MODSET.492 ./run.sh aging2 1400 -DbodyCpu=emulated -DstopIdle=300 -Dscenario=$PWD/scn/aging_modset.scn -DcpucomTrace=trace.txt
./run.sh lv 900 -DbodyCpu=emulated -DstopIdle=300 -Dscenario=$PWD/scn/emu_lv.scn -DcpucomTrace=trace.txt      # 7B on LV entry
```
(build: `javac -d build2 src/Kx*.java` as in AGENTS-BRIEF.)

**What the next step needs (a real mod, not done):** a timer task of its own (μITRON cre_tsk/sta_tsk, or reuse an idle service task) that, every interval, waits until the capture is armed and idle (RAM flag set by a `SetReady(1)` hook, cleared by `SetReady(0)`), then calls `0x103A0940(0x8062A67C, 0x8062A680, 0)`, and waits for the body's `79` answer or the next arm before the next delay. The aging task shows that this call pattern repeats cleanly from a separate task [C].

## 6. Simulator changes (deliverables)

Diffs against `agents/merge-r18/src`: `~/pentax-kx-hacks/agents/interval/diffs/KxBodyIo.r18.diff`, `KxBodyLink.r18.diff` (full files in `src/`).

| Change | Option |
|---|---|
| `KxBodyIo.applySwitches`: a `41` from `KxInput` that changes nothing on the body toggles P08.6, so the emulated body sends a `41` and the DSP samples its pad/OK keys | `-DbodyGpio41=false` = old behaviour |
| `KxBodyLink`: `-DbodyTxPatch` only inside a DSP-step window | `-DbodyTxPatchFrom=STEP -DbodyTxPatchTo=STEP` (default: always) |

Scenarios in `~/pentax-kx-hacks/agents/interval/scn/`, MODSET card in `cards/aging/`, patches in `poc/`. Runner `run.sh NAME MSTEPS [opts]` (fresh card copy + configured flash; `MODSET=file` puts a MODSET.492 on the card, `BUILD=build2` = the changed sources).

Tip: on a loaded Mac a long IPU job can stall `stepPub` for > 2 s and the harness stops with "CPU stopped (exception or halt)"; pass `-DstopIdle=300`.

## 7. Not verified

- The 7B route to a still (b0/b1 encoding for the viewfinder) and what 78/7A do.
- Real-body timing of 79 and whether the real body has extra conditions (aging may expect `02 02 01 00`; the PoC worked without it in the emulator, whose mechanics are modelled with guessed geometry).
- AF per frame, auto power-off interaction, battery use, behaviour when the card fills.
- Which AUTORUN `$` message ids exist.
