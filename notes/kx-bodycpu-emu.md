# Emulated body CPU (`-DbodyCpu=emulated`), 2026-11-06

The real body-CPU firmware (`fw/kx103_bodycpu.bin`) now runs on a second FR core next to the DSP and talks to it over the real CPUCOM pins, byte by byte. The scripted `KxDevices.BodyCpu` is still the default.

Tags: **[C]** confirmed by running or by reading the code; **[G]** guess.

## Files

Everything is in `~/pentax-kx-hacks/agents/bodycpu/`.

| File | What it is |
|---|---|
| `src/KxBodyCpuEmu.java` | The core: its own `Platform`, `FrCPUState(0x8CFDC)`, `DebuggableMemory` (flash 0x80000, RAM 0x30000–0x3FFFF, I/O page) and `FrInterruptController`. It runs on `KxFastEmu` with its own watcher. It also has a standalone `main`, the pre-run, the profile, `-DbodyProbe`/`-DbodyWatch`, and save-state support (`KxState.Saveable`) |
| `src/KxBodyIo.java` | The on-chip peripherals and the board. Unknown registers act as RAM |
| `src/KxBodyLink.java` | Extends `KxDevices.BodyCpu`, so `KxInput`, `KxGui` and the end-of-run summary work unchanged. It carries the DSP-side GPIO 0x5A7, the serial-2 byte exchange, INT2, the CPUCOM frame log, and 41 frames from `KxInput` turned back into switch inputs |
| `diffs/KxBoot.r4.diff` | The hooks against `base/r4`, which is what `~/pentax-kx-hacks/sim/src` is now. Full file: `src/KxBoot.java` |
| `diffs/KxBoot.r2.diff` | The same hooks against `base/r2`. Full file: `src_r2work/KxBoot.java` |
| `state/emu190.kxs` | Emulated-body snapshot at 190M: idle, LCD on, body in state 5 |


The `KxBoot` hooks are 4 small additions:
1. `KxBodyCpuEmu.inst.dspStep()` in the watcher.
2. `KxBodyLink` instead of `BodyCpu`, plus `KxState.register("bodyCpuEmu", …)`.
3. `preRun()` when no state is loaded.
4. `report()` at the end.

No other existing file changes. In particular, the `KxInput` mapping lives inside `KxBodyLink.tick()`.

## Options

| Option | Effect |
|---|---|
| `-DbodyCpu=emulated` | Turn the emulated body on |
| `-DbodyFw=PATH` | Body firmware. Default: `~/pentax-kx-hacks/fw/kx103_bodycpu.bin`, then `./kx103_bodycpu.bin` |
| `-DbodyCpuRatio=0.64` | Body clock ticks per DSP instruction. The 100 ms delay loop takes 4.3 M cycles, which is about 43 MHz, against 67 M DSP instructions per emulated second |
| `-DbodyBurst=200000` | How far the body may run ahead on a DSP REQ edge (see "Link timing") |
| `-DbodyInt2=attention` | Only pass the frame-start INT2 edge. The default passes every P04.1 edge; with the burst fix both give identical logs |
| `-DbodyPreRunMax=300` | Millions of body instructions allowed before the DSP leaves reset |
| `-DbodyP08=FB`, `-DbodyP0C=F7`, `-DbodyBattAd=300` | Board input overrides |
| `-DbodyKeyIrq=false` | Turn off the [G] key-change capture event |
| Debug | `-DbodyLinkDebug`, `-DbodyIoLog`, `-DbodySubLog`, `-DbodyPinLog`, `-DbodyReport`, `-DbodyBt`, `-DbodyLogEvery=N`, `-DbodyProbe=PC,..` (with `-DbodyProbeBt`), `-DbodyWatch=ADDR:LEN` |
| Standalone | `java … KxBodyCpuEmu ~/pentax-kx-hacks/fw/kx103_bodycpu.bin MSTEPS` (about 45 MIPS) |

## Verified by running (Mac, current `~/pentax-kx-hacks/sim/src` = r4 + hooks)

- **`scenarios/boot_initial_setting.scn` passes with the emulated body:**
  - region `EDB5E435` and lcd `30714CFA`, identical to the scripted run from the same build;
  - zero DSP "CPUCOM ERROR" console lines;
  - speed is about 22 MIPS (scripted: about 39).
- **Save-states:** a snapshot at 190M with the emulated body loads back.
  - MENU after the load gives the same CRCs.
  - The body switch events land on exactly the same body steps as in the continuous run (deterministic).
- **Box compile test:** `boxrun.sh bodycpu … build` gives COMPILED-OK.

### Boot, as seen on the body side [C]

1. **Pre-run** (DSP held in reset): reset init and standby, then power-up when P08.2 reads 0. P00.5 (DSP reset release) comes at body step 34.09 M.
2. **Power-up burst** (`0xA7DDC`): 58, 4E, 45, 41, 42, 43, 56, 57 (and 48).
   - The first five time out (140 ms each, error 2) because the DSP's CPUCOM task is not up until about DSP step 57.5M. Only 43/56/57/48 arrive.
   - The real camera presumably has a faster DSP relative to the body. As a result, the emulated DSP never receives 58 PowerOn or 4E Version, and it still boots fine.
3. **Start-up** (state 4): State `04`, then 41/42/43/47/41/45.
4. **Main loop** (state 5): State **`85`**, then 41 42 43 46 47 53 5B. This set is re-sent after every switch change. 45 is sent when the DSP asks for it (DSP command `45`).
5. **MENU press** (sub-IC reg1 bit 0): at 200M the body sends the full set with `41 … 12 …`; at 230M the same with `13`. The DSP then draws Initial Setting.
6. **SW-S / SW-R** (scenario `work/release.scn`, P08.0 / P08.1):
   - The body only re-sends the set: `41 0A FA …` for half, `41 0A F8 …` for full, plus 40 `85 E0 00 00 01 00`.
   - **No release sequence starts.** There is no State bit 4, the DSP sends no release-related command, and the body runs no mirror or shutter activity. The DSP answers each change with a `01` status (`01 08 02 02 …`) and a `45 00` request.
   - So the release has to be triggered from the DSP side (or needs inputs not modelled yet). That is for the release agent.

## Scripted messages against the real body [C, from the CPUCOM logs]

| Msg | Scripted (`cpu-msgs.txt`) | Real body (emulated) | Note |
|---|---|---|---|
| 58 PowerOn | `00 00 00` | `00 00 00` (seen in an early run where the timeout never fired) | Same; in timed runs it is dropped, see boot step 2 |
| 4E Version | `01 03 15 10 49 81 22` | same | |
| 45 Battery | not sent | **`12 40 03 00 03 00 00 00 00 00 03 00 03 00`** | Sent in the power-up burst, at start-up and on DSP request `45 00`. Byte 0 = state 1 / kind 2, byte 1 = 0x40. A/D pairs 0x0003 ([G]: my A/D value 0x300 >> 8) |
| 40 State | `04 00 00 00 01 00`, then `05 00 00 00 01 00` | **`04 E0 00 00 01 00`**, then **`85 E0 00 00 01 00`** | byte 1 = E0 (bits 7:5 from 0x34525). Code 5 has bit 7 set (`0x34022` bit 0). Before the fixes it cycled 04, 06, 03 |
| 41 CpuSwitch | `FF 10 FF 13 01 2E 40 E6 00 00` | **`FB`** `10 FF 13 01 2E 40` **`66`** `00 00` | b0.2 = 0: the main switch is ON when P08.2 reads 0 (the power-up path needs it; the note's "1 = ON" is wrong). b7.7 = P0C.3 = 0: start-up only proceeds with P0C.3 low |
| 42 Mode | all zero | **`00 E0 00 20 00 20 28 00 04 00 00 00 00 80 7C 74 28 40 C0`**; after a key event `00 60 20 20 00 20 28 00 04 00 00 00 00 84 7C 74 28 40 C0` | Program code 0 = P as expected; the rest is the body's AE state |
| 43 Ae | all zero | `00 00 28 00 … 74 00 74 …` (power-up); `80 84 28 40 00 80 03 10 A2 44 40 40 84 00 40 00 FB 00 11 11 01 00 00 00` (main) | |
| 46 | not sent | `01 00 00 00 76 00 …` / `02 00 00 00 06 00 …` (17 B) | |
| 47 | not sent | `00 00 40 00 00 00 00` / `06 F0 40 00 00 00 00` | |
| 48 Lens | not sent | `02 00 00 00 06 00 …` (67 B) | No lens: its serial ch2 is unmodelled |
| 53 Temperature | not sent | `EE E3 EE` / `21 E3 21` | Values come from my A/D defaults [G] |
| 56 ICcdOffset | `00 00 00 00` | **`FF FF FF FF`** | |
| 57 AfPintShift | `00 00 00 00 00` | same | |
| 5B | not sent | `01 00 00 00 00 00 00 00` | |
| Reply to a DSP-initiated frame | `on 01: 00` and the default echo (`1F 00 …`, `03 00 …`, `A6 00 …` in the same frame) | **always `00 00` + zeros** | Then, after the DSP's `A6 02 00 00`, a **separate CPU-initiated `A6 00` frame** |
| 5C CameraSpec | `after 5C` | never requested in these runs | |

Suggested corrections to `cpu-msgs.txt` (if the scripted body stays the default):
- 41 = `FB 10 FF 13 01 2E 40 66 00 00`;
- State = `04 E0 00 00 01 00`, then `85 E0 00 00 01 00`;
- 56 = `FF FF FF FF`;
- add 45, 46, 47, 53, 5B with the values above.

None of these are needed to reach Initial Setting. Whether the DSP acts on b7.7 or State bit 7 is open.

## Board and peripheral model, with what it took to reach the main loop

**Clock:** CMONR 0x511 mirrors CSELR 0x510 (ready bits and mode). [C] The body waits on it at reset.

**Serial, 12 MFS channels** {SCR, SMR, SSR, ESCR, RDR/TDR, BGR}, with an RX queue:
- In CSIO mode a byte is received per byte sent, but only with RXE set. ch0 is send-only, so it otherwise hangs.
- Unknown devices answer 0xFF:
  - ch0: send-only `6B D2 C0 …`;
  - ch4: `88 0F FB FF… B8 FF …`;
  - ch10: `00`.
- ch11 is the DSP link.

**Ports:**
- PDR = (latch & DDR) | (pin & ~DDR).
- Pins idle high, except:
  - **P08.2 = 0** (main switch on). [C] Standby 0x80424 skips power-up while it is 1.
  - **P0C.3 = 0.** [C] 0x82B88 must read 0, otherwise start-up 0xCC462 fails and the body shuts down and restarts every 0.35 s.
  - **P0C.7 reads its own pull-up (0x42C bit 7).** [C] 0xBDF02 reads it with the pull-up off (expects 0) and on (expects 1); otherwise error 0x0E and the same restart loop. This looks like a detect pin with nothing connected [G].
  - P03.1 = DSP REQ, P03.3 = [G] DSP power-up answer, both idle low/high as described under "Link".

**Companion chip on P17** [C mechanism, from 0x89A58 / 0x89B54 / 0x89C4E]:
- The address goes on PDR17[4:0] with bits 0 and 1 swapped on the board. ALE = P17.5 rising.
- A read sets DDR17[3:0] to input and pulls P17.6 low; P17.4 selects the low or high nibble.
- Address 0x1n reads the high nibble of reg n (0x13 = reg3, holding LV).
- A write puts the nibble on the pins and strobes P17.6. Logged writes: 08 = D4/FF, 06 = 50, 09 = 70, 0B = 01, 16 = 54/50, 07 = 04, 18 = D4/FC. These are the rail and backlight registers from the note.
- Read values: reg0 FF, reg1 33 (MENU up, dial P, AF), reg2 DF (ring at A), reg3 FF, reg4 FF.
- Confirmed by the body's cache at 0x34000 = `FF 33 DF F0 FF` and by the 41 frame it builds.

**External interrupts:**
- 4 banks {EIRR (W0C), ENIR, ELVR} at 0x40/0x110/0x114/0x118, vector 16+bank, edge and level modes.
- In the main loop only INT9 (DSP REQ) is enabled.

**DICR** 0x44 maps to vector 63.

**Reload timers** 0x48/0x50/0x58 (TMRLR, TMR, TMCSR; prescaler 2/8/32). Polled at boot.

**Base timers, 16 channels** (0x140… / 0xF40…), FM-style:
- TMCR CKS/MDSE/CTEN/STRG, STC UDIR/UDIE, reload at +8.
- ch6 = the CPUCOM timeout, `0x3030` /128, reload 0xB71A, about 140 ms. Without it the link desynchronises.
- ch7 maps to vector 51 and ch11 to vector 53. Neither is started in these runs.

**A/D, 2 units** (0x120/0x190):
- Start = +4 bit 0, done = +0 bit 7, FIFO +6 = result << 6 | channel, channel select at +8 (32-bit).
- All channels read 0x200; battery ch 0x13 reads 0x300 [G scale].
- The body accepts this: no low-battery shutdown.

**Free-running counter:** 0x264 (32-bit) = cycles / 4 [G rate].
- The sequencer 0xC4262 and 0x824D2 measure time with it.
- Before it was modelled, the main loop hung in 0x824D2 waiting for time to pass.

**Input capture ch4** (ICS 0x258 bit 6, data 0x248):
- The idle loop 0xC058E / 0xBB55E only exits, and the main loop only rescans keys (0xCA56A / 0x8A2A0), when this flag is set.
- **[G]: the companion chip's change/IRQ line drives capture ch4.** `applySwitches()` fires it on every change. Without it the body never looked at MENU again after start-up.
- What really pulses this input on the camera is unconfirmed.

## Link timing

- **Body run-ahead (bursts):** the DSP's per-byte waits (0x1037C106 for RDRF, 0x1037C0C0 and 0x1037C07A for ACK) time out after about 100 DSP instructions. That is far less than the lock-step body needs to notice REQ.
  - Without a fix, every byte produced CPUCOM ERROR 0x10003/0x10002 and the frames desynchronised.
  - So on each DSP REQ edge, `KxBodyLink` runs the body ahead (up to 200k cycles) until it has clocked the byte and pulled ACK low (REQ rise), or raised ACK again (REQ fall inside a frame).
  - The body therefore runs slightly faster than lock-step during frames.
- **INT2:**
  - Every P04.1 rising edge goes to DSP INT2, which is the physical wiring.
  - `-DbodyInt2=attention` (frame start only) stalls the link without bursts. With bursts both give the same log.
- **P04.3 → DSP, DSP → P03.3** [G]: the power-up handshake in 0x8DC5E.
  - The body expects P03.3 high, raises P04.3, then waits for P03.3 to go low (timeout, then "link inhibited").
  - Modelled as P03.3 = NOT P04.3 once the DSP has written GPIO 0x5A7. The DSP-side pin is unidentified.

## Still stubbed or guessed

- Lens serial (ch2): its 69 uses are unanswered, so there is no lens and 48 is empty. Also the AF/metering devices on ch0/ch4, and the A/D scales (battery and temperature are made-up counts).
- Shutter, mirror and aperture mechanics: the capture/compare (0x200–0x25A), PPG (0xC00) and motor pins. "At rest" here means only what start-up checks. A release has not been exercised, because the DSP did not ask for one.
- Rear e-dial: `applySwitches` logs it but does not model it. It is probably INT24–27 quadrature on the body.
- The DSP power-up answer on P03.3, the capture-ch4 key IRQ, and the counter rate are all [G].
- Watch counter 0x518 and the clock interrupt (vector 41): RAM only; not needed so far.
- Remote S/R bits (0x34090) and the battery grip.
- `KxInput.sendRaw`, and the 42 sent with `setDial` in emulated mode: dropped with a log line, because the body builds its own 42. A dial change goes to the body through reg1 bits 4:1, but it has not been tested.
- Body CPU power-down / shutdown (state 6) does not reassert DSP reset in the harness; only logged.

## Release (agent "bodyrel", 2026-11-06)

Goal: let the real body firmware run the release. **Result: not reached.** With the models below the body gets past every metering gate it had, accepts SW-R and runs its release-time AE loop, but it never starts the mechanics and never touches a DSP release line. No JPEG. Tags as above: **[C]** ran it / read the code, **[G]** guess.

Files: `~/pentax-kx-hacks/agents/bodyrel/src/` (full tree = `base/r5` + 3 changed files), diffs `~/pentax-kx-hacks/agents/bodyrel/diffs/{KxBodyCpuEmu,KxBodyIo,KxBodyLink}.r5.diff`. No `KxBoot` change. Scenario `~/pentax-kx-hacks/agents/bodyrel/work/release_half_full.scn` (HALF at 200M, FULL at 230M held, release 300M/310M). Analysis helpers in `work/`: `pins.py` → `pins.txt` (every body pin accessor 0x8A800–0x8D000 with its callers), `d.py` (disassembly ranges), `ann.py`/`cond.py` (trace annotation).

### What blocked the release, in order [C]

1. **AE-sensor "ready" pin P0C.7.** The old pull-up hack passed the start-up check 0xBDF02 but left **0x34F03 bit 0 = 1** (sensor invalid). Then 0xBE16A returns state 0xE for ever: after SW-R the body loops BB612 → BE0E8 → BE16A → 0xE (clear 0x36000) → 0xC (metering BE4EA) every ~20k body steps.
2. **AE-sensor status bytes.** 0xB9AC6 reads 4 bytes (command first byte FF) into 0x34F00–03; FF from the unmodelled SIO4 sets 0x34F03.0 again.
3. **Release-time metering:** priority A/D conversion (unit 0, +0xC bit 4 start, +0 bit 6 done, +0xE result, channel at +0x18; 0xBA4E8 reads ch 0x1D ×4), and **base timer 15 with CKS 6 = external clock** (0xBCF5E routes P0C.7/P0E.5 to it; 0xBF290/0xBF17A count sensor pulses through underflow).
4. **Erased per-unit adjustment block 0xFB000–0xFB1FF** (24 records, index 0xE6FB8, accessor 0xC9020 → 0xD4930). It is all FF in `kx103_bodycpu.bin`; on a camera it holds factory calibration (the DSP has `CPU_ADJ_DAT_WRITE`/`CPU_ROM_STORE`). With FF, record 0x11 byte 4 makes 0xBD5F0 return 1 → 0xBD816 → state 0x10 for ever. Zero-filling the whole block is worse: record 5 drives the AE read-out timing and a negative-length clear (0xBC1F4 from 0xBF0A6) wipes RAM.

### Models added (all in `KxBodyIo`/`KxBodyCpuEmu`, on by default with `-DbodyCpu=emulated`)

| Model | Option | Status |
|---|---|---|
| AE sensor on SIO4 (CS = P02.3 low). Command type = NOT(first byte) & 7 ([C] 0xB99B6). Type 5 (F2/FA/E2…) starts an integration: P0C.7 high, low after `-DbodyAeInt` (20000 body cycles). Type 7 (F8/B8/88) resets high. Status read (first byte FF) answers `-DbodyAeStatus` (00) | `-DbodyAe=false` = old pull-up; `-DbodyAeLog` | mechanism [C], timing/values [G] |
| A/D priority conversion, both units | – | [C] registers, value = channel default 0x200 [G] |
| Base timer CKS 5–7 = external clock, one count per `-DbodyExtClk` (100) body cycles; keeps counting through underflow even in MDSE mode | `-DbodyExtClk` | [G] |
| Adjustment block: `-DbodyAdj=FILE` (≤ 0x200 B), `-DbodyAdjFill=XX` (default FF = image), `-DbodyAdjPatch=ADDR=VAL,…` (default `FB154=00`) | | the default patch is a [G] value |
| `-DbodyAfMf=0/1` forces the AF/MF lever bit (sub-IC reg1 bit 5) | | MF (0) changed nothing in the release path |
| Debug: `-DbodyCov=DSPSTEP` (log first execution of new body code), `-DbodyTraceFrom/To` (body instruction trace + I/O log), `-DgpioLog=STEP` (DSP GPIO 0x5A0–0x5DF writes), LINK log of 5A7 bits 7/5/4/3/1/0 and body P04.3 | | |

`scenarios/boot_initial_setting.scn` still passes with `-DbodyCpu=emulated` (EDB5E435 / 30714CFA, 0 CPUCOM errors) [C]. Box compile test: COMPILED-OK.

### Where it stops now [C]

After FULL (body sees P08 = F8 at DSP 230.0M): C35DE → C3690 sets 0x34D80 bit 7 (release request) → BAF9E → BB612 (DSP-status gate 0xBB722 passes) → BE0E8: BE16A → BDDE6 → **state 0x10** → BE28A(2) → BE302 (AE integration loop, about 260k body instructions) → BEC62 → **state 0xC** → BE4EA → BB55E wait → back to BE16A. This cycle repeats until SW-R is released. State 0x11 (BFB1C) needs BD5F0 = 1 *and* 0x34D89 bit 0 (= 0x341CD bit 7, copied at 0xC0744; flash-ready? [G]); 0x12 exits. None of the release-loop states drive a motor, magnet or DSP line, so the exposure sequence proper is elsewhere and was not found.

DSP side in the same run: `01 08 02 02 …` (status byte 1 = 02) at 231.26M, then **5A7.7 low at 231.96M**, 0.68M steps after the `41 F8` frame (scripted: about 0.7M) [C]. It stays low: the DSP waits for INT0 for ever, also after the buttons are released.

### Body pins and DSP lines [C unless marked]

- DSP 0x5A7: DDR 0x5C7 = F0 (bits 7–4 out, 3–0 in). During a release only bit 7 changes (GPIO log of 0x5A0–0x5DF; 5AE/5A4/5AA toggle all the time, unrelated). So the DSP → body "ready" is 5A7.7 alone.
- **The body pin that reads 5A7.7 is not identified.** Tried P03.3 = 5A7.7 with P04.3 → DSP INT0 (and 5A7.0): **wrong**. At power-up the body raises P04.3 and waits for P03.3 to go low, the DSP never answers, the link is inhibited and CPUCOM errors follow. Removed. P04.3/P03.3 is a power/standby handshake (0x8DC5E, 0xC8C96); P04.3/P08.7 a factory-adjust strobe pair (0xB1220).
- The body pins for DSP INT0/INT3 are not identified either. The mechanics drivers seem to be in 0xB1800–0xB6C00. P03.0/P03.2 form an H-bridge (0xB532C fwd, 0xB5344 rev, 0xB535C brake, enable via 0xB52A4/0xB5374). P01.4/P01.5, P0F.4/P0F.5, P12.6, P13.2, P09.0, P03.4 are other drive pins, with P08.7, P0C.1–3, P07.6, P0F.5 and P12.5 as inputs. This region is also commanded by the DSP test dispatcher 0xA61E6/0xA629A/0xA62F4 (table 0xE4F18/0xE4F44/0xE4F64), which can be used to name these functions. Whether they are the mirror/shutter, AF or SR is [G]. 0xAA000–0xAF000 (P00.x/P0D.x, 0xAC4FA, 0xAD186) looks like SR drive [G].
- Vector 16 (INT0–7) has no handler, so the body takes no mechanical switch interrupts on INT0–7. INT16/17/24–27 (0xCBF9A) are wake-ups only. The mechanical sensors must be polled or on capture ch0/1/5–7 (vectors 45/38: 0xC29D6, 0xC2A5A, 0xC40F6, 0xC4222). Not modelled.

### Real body against `release-full.txt` (half/full press, before the point where it stops) [C]

| Item | Real body | Script |
|---|---|---|
| 41 on half / full | `FA 10 FF 13 01 2E 40 66 00 00` / `F8 …` (b0.2 = 0, b7 = 66) | `FE …E6` / `FC …E6` |
| State during the press | `85 E0 00 00 01 00` throughout: no bit 4, byte 4 bit 0 stays 1 | not sent |
| 43 during half/full press | `80 84 40 40 00 80 03 10 A2 36 5C 5C 84 10 40 00 15 00 51 11 01 00 00 00` (the same at half, at full and after) | `38 28 30 00 …` |
| Message set on every switch change | 40 41 42 43 46 47 53 5B; 46 = `01 00 00 00 76 …`, 47 = `06 F0 40 00 00 00 00` | 41 only |
| 47 / 49 at the end | not reached | 49 zeros |
| DSP 5A7.7 low | 0.68M steps after the full-press 41 | the script triggers on it |

### Open

1. Find the exposure sequence and the body ends of 5A7.7, INT0 and INT3. Best leads: the DSP test dispatcher at 0xA61E6 (names the mechanical functions), the callers of the B4xxx–B6xxx drivers, and capture ch5–7 (0xC40F6/0xC4222).
2. Find which state machine consumes "AE done + SW-R": probably the main-loop code around 0xC05xx–0xC07xx/0xC35DE, not 0xBE0E8.
3. Plausible values for the adjustment block (at least records 5 and 0x11). Without a dump from a real body these stay guesses.
4. Real AE-sensor data: brightness is set by `-DbodyAeInt`/`-DbodyExtClk` and A/D 0x200. The AE result in 43 is therefore arbitrary.
5. Lens serial (ch2), the AF path, and the meaning of 0x34D89 bit 0 / 0x341CD bit 7.
