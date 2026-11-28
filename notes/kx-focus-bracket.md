# K-x F7: focus bracketing, first assessment (2026-11-14)

Static analysis only: nothing was run in the simulator or on a camera. Firmware 1.03 (DSP `kx103_main.bin` via `decomp/analysis/insns.txt`, body `kx103_bodycpu.bin` via `agents/body/work/b.dis`). Names: `kx-names-focusbracket.tsv`.

Tags: **[C]** read in the code, **[L]** likely, **[G]** guess.

## Verdict

**A DSP-only focus bracket looks feasible, in live view only [L].** The DSP already has a "move focus by N pulses" command: live-view contrast AF uses CPUCOM `E0` sub-command `01`. The body executes it only from its live-view loop, so the bracket has to run in LV. Stacking stays on the computer.

## 1. DSP side: `E0` sub-commands

`ContrastAfService` (code `0x104EA566–0x104EF0xx`, assert tags `0x1063F8B4…`; `ContrastAfDetection` follows at `0x104F0xxx`) talks to the body through eight senders. Each builds a payload {sub, data…} from table `0x105DD4B2` ({sub, data size} pairs) and sends it as command `E0` (variable size, table entry `E0 FF`) [C].

| Sub | Data | Sender | Service wrapper | Body request bit (`0x34E7E`) |
|---|---|---|---|---|
| **01** | 5 | `0x10384C48` | **`0x104EEEDA`** | bit 0: drive by pulses |
| 02 | 0 | `0x10384D5A` | `0x104EEF44` | bit 1 |
| 03 | 3 (u16, u8) | `0x10384E44` | `0x104EEF5E` | bit 2; u16 → `0x37802`, u8 → `0x3780C` |
| 04 | 0 | `0x10384F48` | `0x104EEF2A` | bit 3 |
| 05 | 0 | `0x10385032` | `0x104EEF7E` | bit 4 |
| 06 | 0 | `0x103850E6` | `0x104EEFD2` | bit 5 |
| 07 | 0 | `0x103851D0` | `0x104EEF98` | bit 6 |
| 08 | 1 (bit 0 = direction) | `0x103852BA` | `0x104EEFB2` | bit 7: second drive, 1-bit direction |

Only 01 is decoded. 02–08 are not: what they do is still open.

**`E0 01`: payload `01 pp pp ss ss ff`** [C]
- `pp pp` = signed 16-bit pulse count, big-endian. `ss ss` = speed. `ff` = flag (0/1).
- Wrapper `ContrastAf_DriveLens 0x104EEEDA(self, dir, pulses, speed, flag)`: negates `pulses` when `dir != 0`; records pulses at `self+0x960`, dir at `self+0x94D`, a "drive pending" byte at `self+0x95C`; the CPUCOM object is `self+0x110`.
- 17 call sites inside the service. Example `0x104EBD70`: `DriveLens(self, 1, self[0x948], 10000, 0)`.

## 2. Body side

- `E0` has no RX handler (table `0xE5584` entry = the default `ret`). The session follow-up `0xC8038` calls **`0xD4D28`**, which dispatches on RX byte 0 (`0x34324`) through table `0xE7138` [C].
- Sub 01 handler `0xD4D64`: if request bit 0 is not already pending, pulses → `0x345D8`, speed → `0x37808`, flag → `0x34E7F` bit 2; then sets `0x34E7E` bit 0 [C].
- Subs 02–07 only set their request bit. Sub 08 (`0xD4E10`) sets bit 7 and `0x34E7F` bits 2 and 3 (bit 3 = data bit 0) [C].

**Execution: `0xD4948`** (request bit 0) [C code, meanings L]
- Sign of the pulse count → direction bits in `0x34D82` (bit 2 / bit 3); magnitude → `0x34BEA`. `0x34101` bit 6 swaps the sense (lens drive direction) and sets `0x34E26` bit 1.
- `0x34128` bit 6 set: the count is passed on unchanged (or negated, masked to 15 bits), without the direction swap. A second handler `0xD4C4C` (called from `0xC4204`) also needs this bit, plus `0x3412E` bits 2/3, and works from a lens position read (`0xC32A2`) into `0x37804/06`. **Not decoded; SDM / in-lens motor is a guess [G].**
- Pulse count forced to 0, and the reply to `FFFF`, when `0x34021` bit 0 is clear, or when `0x345AA == 0` and `0x34129` bit 0 is set (no drive possible: MF or no AF lens [G]).
- Speed clamp: 600…7000. Short moves are capped lower: ≤ 20 pulses → 600, ≤ 50 → 1000, ≤ 300 → 2000. Timer values: `248000 / speed − 14` → `0x3780A`, `300000 / speed − 22` → `0x34DA4` (unit pulses/s [G]).
- Starts the move (`0xBB2E4`), busy-waits while `0x34D81 & 0x07` is non-zero, reads the travelled count (`0xBC5C0`).
- **Reply:** `0xD4E3C` sends `E0`, 3 bytes: `01 hh ll` = signed pulses actually moved (`FFFF` = not driven).

**Live view only.** The request bits are serviced by `0xB840E(arg)`, whose only callers are `0xB7C0E`, `0xB7FB2`, `0xB7FDE`, inside the body's live-view state machine (`0xB7xxx`; loop `0xB7CA6`) [C]. With `arg != 1` the body drops the move and answers `FFFF`. Outside LV the bit is set and nothing acts on it [L: no other reader of bit 0 calls `0xD4948`]. Request bit 4 (sub 05) is not handled in `0xB840E`.

## 3. What a mod needs

| Part | State |
|---|---|
| Focus step | `ContrastAf_DriveLens(self, dir, pulses, speed, 0)` while LV is running. Step unit = AF encoder pulses, so depth per step depends on the lens |
| Release per frame | Either the stock LV still path ("LV STOP FOR REL", `7B`), or F3's `79 00` ([kx-interval.md](kx-interval.md)), whose re-arm after the first frame is unsolved |
| Sequencing | Wait for the `E0 01` reply before the release; wait for LV to resume before the next step |
| UI | Step size (pulses), frame count, start. Same pattern as F3 / aflens |

## 4. Simulator: live view past `EF/EE` (2026-11-14)

Workspace `~/pentax-kx-hacks/agents/focusbracket/` (`src/`, `build/`, `scn/`, `out/`, `run.sh`). Diffs against `sim/src` (= r19): `diffs/KxDevices.r19.diff`, `diffs/KxBodyLink.r19.diff`. Not merged into `sim/`.

**Why LV broke [C].** On LV entry the DSP sends `EF 01` and the body answers `EE 01`. Both sides then switch to a packet protocol:
- Fixed-size packets, size by the `EF` data byte: 1 → 16 bytes, 2 → 24, 3 → 32, 4 → 48 (body `0xA7A72`, size at `0x3F339`, mode at `0x3F338`).
- Packet = `30+seq`, `cmd`, size−3 data bytes, checksum (sum of the rest & 0xFF) (body builder `0xA7AA6`). Longer messages continue in packets `31`, `32`, …. Each exchange is full duplex; the idle side sends `30 00 … 30`.
- One REQ/ACK handshake per packet, then the body clocks all bytes back to back (`0xA75C4`).
- The DSP puts serial port 2 into FIFO mode (`FCR = 0x0403`), loads the whole packet, sets `FBYTE2` = packet size and waits for the receive interrupt (FR int 29, handler `0x105240D0`).
- The simulator's serial stub had no FIFO: the body received the DSP's last byte 16 times, and the DSP timed out with `CPUCOM ERROR … Current Protocol = 1`.

**Fix.**
| File | Change |
|---|---|
| `KxDevices.FrSerialStub` | TX/RX FIFO for the port wired to the body link (`fifoPort`, others unchanged): FCR enable/reset bits, `FBYTE2` trigger, RDRF at the trigger level, RX interrupt callback, FIFO counts readable in FBYTE. `-DsioDbgFrom=STEP` logs port-2 register accesses (debug) |
| `KxBodyLink` | Takes the DSP's byte from the FIFO (`nextTx`), raises FR int 29 (`-DbodySio2Int`), frames by packet size while the body's link mode is non-zero, logs `CPUCOM … packet …`, and hands reassembled messages to `-DcpucomTrace` |

**Results [C, ran it].**
- `scn/lv_shot.scn` (dial M, LV, half, full; `run.sh lvshot 720 -DbodyCpu=emulated -DstopIdle=300 -Dscenario=…`): LV runs in packet mode with no CPUCOM error from the mode switch. The DSP polls `E1 00 C0 00 08 00` about every 13M steps and the body answers `E1`.
- Full press in LV: `EF 00` / `EE` back to the normal protocol, `7B 04 45 64 00 00`, a full release, **`DCIM/100_1105/IMGP0001.JPG` (4.7 MB)**, then `7B 04 55 64 00 00` and `EF 01` again: LV resumes. `expect-files 1` PASS.
- Regression: `scn/rel_m.scn` (viewfinder release, emulated body) PASS; its CPUCOM/LINK log lines and final LCD are identical to the unmodified build (`out/relm0` vs `out/relm`). The scripted-body path is untouched by construction (`fifoPort` is only set by `KxBodyLink`); `scenarios/run-all.sh` was not run.
- Two `CPUCOM ERROR Out Cmd:03` lines remain during the LV release. The viewfinder release has four with and without the change, so this is the known post-shot collision, not the packet protocol [L].

**Why stock half press sends no `E0`:** the emulated body has no lens on its lens link (`48` = kind 1, lens no. 0, all LC bytes 0), so contrast AF never starts.

### PoC: one `E0 01` round trip (simulation only)

`poc/caf_drive.patch` (in-memory `-DpatchFile`, 59 bytes, stub in free flash `0x10670000`; never for a camera):
- Hook: `LiveViewService` sends its `E1` poll from `0x1041C404`; the sender address loaded at `0x1041C43E` is replaced by the stub.
- Stub: saves the arguments, calls `ContrastAf_DriveLens(0x80605A84, dir 0, 100 pulses, speed 2000, flag 0)`, restores them and jumps to the original `E1` sender `0x103853A8`. `0x80605A84` is the `ContrastAfService` object (constructor `0x104EA566`, probed). Fires on every poll.

Run: `run.sh poc5 440 -DbodyCpu=emulated -DstopIdle=300 -Dscenario=$PWD/scn/lv_only.scn -DcpucomTrace=trace.txt -DpatchFile=$PWD/poc/caf_drive.patch -DbodyPoke=372M:34555=01`

Result [C, ran it]:
- DSP packet `30 E0 01 00 64 07 D0 00 … 4C` = `E0 01`, 100 pulses, speed 2000, flag 0.
- Body: `E0_SubDispatch` → `E0_01_StoreLensDrive`, then `Lv_ServiceE0Requests(1)` → `Lv_ExecLensDrive 0xD4948` (motor start `0xBB2E4`, travelled count `0xBC5C0`) → `E0_SendReply01`.
- Reply packet `30 E0 01 FF FF …` = not driven, as expected without an AF lens. The DSP's call returns and the cycle repeats on every poll (about 13M steps), five times in the run, with no CPUCOM error.

**The body-side gate (traced 2026-11-15).** Without the poke the body stores the request but never services it, and the DSP's `DriveLens` call blocks for good (LV polling stops).

- Body [C]: the LV loop calls `0x82052` each pass and only enters the service loop (`0xB7FB0`: `Lv_ServiceE0Requests(1)` until `0xCA09A()` is non-zero) when `0x82052` returns 0. `0x82052` keeps looping while `0xA1A08` returns 1 = `0x341D3` bit 7.
- `0xA1A08` is a charge controller [C code; "built-in flash capacitor" is L]: start `0xA1EBE` (sets bit 7, PWM on timer 0xA), stop `0xA1E6E` (clears it), level from A/D channel 0x18 averaged over 4 reads (`0xA1D16`), thresholds from adjustment record 0x16 bytes 6/7 and the constants 0xC4/0xCD (`0xA1B66`). It also stops when sub-IC reg2 bit 1 is set, or when `0x34555` bit 0 is set.
- **`0x34555` bit 0 = `01` status byte 5 bit 0 is not a contrast-AF flag [C].** DSP side: status field 18 of table `0x105DDC38` ({byte 5, mask 01}), written through `DspStatus01_SetField 0x1038888A`. Its only writers are `0x103D225A(obj, on)`, called from the capture code (`Capture_ReadoutSetup 0x103F721A` and `Capture_BulbSegmented` set it, `task40_capture_Run` and `0x103F716A` clear it), and kind 4 of `0x103A0AA4`, reached only from the development-menu helper `0x104D3B52`. So it means "sensor readout in progress": the body pauses charging during a readout. `ContrastAfService` never touches it. The poke opened the gate by a side door.
- **The stall is an emulator artifact [C, ran it].** The emulated body's A/D inputs default to 0x200, which is below the "charged" thresholds, so the charge never completes and `0xA1A08` returns 1 for ever. With either `-DbodyAd=18:3FF` (charged) or `-DbodyFlashUp=true`, and **no poke**, the body enters the service loop as soon as LV starts and answers all five `E0 01` requests (`out/t_ad`, `out/t_fl`).
- **But both settings break the old emulated release [C]:** `scn/rel_m.scn` and `scn/lv_shot.scn` then save 0 files (`out/relm_ad`, `out/lvshot_ad`). Cause and partial fix below.

### The body's real release path, and why the emulator missed it (2026-11-15)

**Flash switch polarity [L].** Sub-IC reg2 bit 1 = 0 is flash **up**, not down as kx-map-body.md assumes: `0xA1A08` runs its charge state machine only when the bit is 0, the main loop's continuous-shooting release (`0x81F58`) is taken only when it is 1, and the `47` strobe status has bit 3 set with 0. So the emulator's default is "flash popped up and charging for ever", and `-DbodyFlashUp=true` (reg2.1 = 1) is the flash-down case, despite its name.

**Callers of the release function `0xB8FF8` [C]:**
| Caller | When |
|---|---|
| `0x820E2`, `0x82158` in `0x82052` | Only while the charge routine returns 1 (flash up, charging). This is the path the emulator used so far |
| `0x81F58` (main loop) | After a shot (`0x34025` bit 7, set at `0xB9376`) with the flash down: the next frame of a continuous sequence |
| `0xB858A` (`0xB8500`) | Special mode `0x34620 == 0x11` |
| **`0xC4172` in `0xC40F6`** | **The normal path:** the sequencer interrupt, while the half-press sequence is armed (`0x34E7A` bit 0) |

**`0xC40F6` is the handler of an output-compare interrupt [C].** Channels 4–7 of the table `0xE0458` are output compares on the free-running counter `0x264`, not input captures:
- compare value at `0x248 + 4(ch−4)`; control `0x258` (ch4/5) and `0x25A` (ch6/7), low byte: bit 0/1 enable, bit 4/5 interrupt enable, bit 6/7 match flag (write 0 to clear);
- `0xCA012` arms ch4 = counter + 30000 and ch5 = counter + 234; `0xCA0F2` re-arms ch4; `0xCA09A` tests the ch4 flag. ch4 is the loop period of the main loop and of the LV loop: the LV loop services `E0` (`0xB7FB0`) only in the time left of one period;
- vector 38 (`0xCD108`): ch5 match → `0xC40F6` (switch scan, AF, release, and the LV lens-drive path `0xD4C4C`), ch7 match → `0xC4222`. `0xC40F6` re-arms ch5 on a 256-unit grid (`0xC42E0`);
- counter rate: ch5 values are converted with a 15/16 factor (`0xBCB4E`/`0xBCB6C`), so the counter runs at 15/16 of the firmware's time unit. With the delay loop `0xCA31C` at 43 instructions per microsecond that is about 46 CPU cycles per count (937.5 kHz) [L]. The emulator used 4.
- The emulator modelled ch4 as a flag raised by key changes [G] and had no ch5 and no vector 38, so the interrupt-driven release never ran.

**Model (opt-in, `-DbodyOc=true`):** `KxBodyIo` output compares ch4–7 with match flags and vector 38; `-DbodyFrtDiv` (cycles per count, 46 with the model, 4 without); `-DbodyTickScale` (default 4) stretches the ch4 period, because one emulated LV-loop pass takes about 3.7M body cycles against a 1.38M-cycle period [G: emulated DSP-link latency]; `-DbodyOcLog`. `KxBodyCpuEmu`: `-DbodyProbeFrom=DSPSTEP`. Diffs: `diffs/KxBodyIo.r19.diff`, `diffs/KxBodyCpuEmu.r19.diff`.

**Results [C, ran it] (with the face-detect engine below):**
| Setup | Viewfinder release (`rel_m`) | LV focus drive (PoC, no poke) | LV shot |
|---|---|---|---|
| Default (model off, flash up) | PASS; link log identical to the unmodified build (`out/y_rel` vs `out/relm0`) | stalls (needs the poke) | PASS (`out/y_lvshot`) |
| **`-DbodyOc=true -DbodyFlashUp=true`** | PASS through `0xC40F6` → `0xB8FF8` (`out/y_ocrel`) | **every `E0 01` answered, no poke** | **PASS** (`out/h_oclv`, 0 CPUCOM errors) |

**One setup now runs a bracket-like sequence** (`scn/lv_bracket.scn` + `poc/caf_drive.patch`, `out/h_ocbr`): LV on, 6 focus drives, half + full press, `EF 00` / `7B 04 45 64` / release, **`IMGP0001.JPG` (4.7 MB)**, LV resumes (`7B 04 55 64`, `EF 01`), 5 more drives. 11 of 11 `E0 01` answered; 2 `CPUCOM ERROR Out Cmd:03` during the release (the known post-shot collision). The scripted-body boot check `scenarios/boot_initial_setting.scn` still passes its 3 checksums.

### Why the LV shot failed: the face-detect engine (traced 2026-11-15)

- At the full press in LV the body sends `0C 01` (`0xB7BB6`, `0xC7620`) and waits for the DSP's `0C` answer (`0x34014+0x93`), with no timeout.
- DSP: `0x1024B614` handles the request. For value 1 it posts message `0x1120037` synchronously and answers `0C 01` only when that returns. The capture task then asks live view to stop (`0x10410DD8`: sets `lv+0xD35`, waits flag 4 of `lv+0x37A8`).
- `LiveViewService_TaskLoop` sees the stop request every frame but only proceeds once `lv+0x3824` is set, and that is set by message **`0x030F0002` from `FaceDetectPipeService`** (handler case `0x1040EF1C`).
- `FaceDetectPipeService` (task 32, priority 19) was blocked: after its start message it writes `0xB1000000` to **`0x40170000`** (`0x10554018`) and waits for event flag bit 1 with no timeout. The interrupt body `0x10554046` expects status `0x40170008` bit 24, writes it back to acknowledge, writes 0 to `0x40170000` and sets the flag. The source is aggregator bit 23 (dispatcher `0x103ED296` → `0x103ED286` → `Notify(0x8000002B)` → `FaceDetectPipeService::OnInterrupt 0x104F2CFE`).
- The simulator had no such engine, so once face detection had started, live view could never be stopped. **The earlier "working" LV shot only worked because the full press came about 4M steps after the first LV frame, before face detection started** [C: in that run the service only ever received the stop message].
- Fix: `src/KxFaceDet.java` (new): completion-only engine at `0x40170000`, done after `-DfaceDelay` (500000) steps, aggregator bit 23, result registers left as RAM (no faces). `-DfaceEngine=false` turns it off. One-line hooks in `KxBoot` (`diffs/KxBoot.r19.diff`).
- Still unexplained: about 107M steps pass between the full press and `EF 00` in every LV shot. The LV loop waits for flag 0x10 with a 10000 ms timeout (`0x10411256`) each frame; a contrast-AF wait that times out without a lens is my guess [G].

Other setups tried: model on with the counter at 4 cycles per count: the ch5 interrupt re-fires before its handler ends and the lens drive hangs in `0xBFE1E`. Counter at 100 cycles per count: LV entry itself is delayed (the mirror model is tuned to the old rate).

Consequence for a mod: no extra DSP-side handshake is needed for the focus drive; stock contrast AF sends `E0` without one. For simulator work: use `-DbodyOc=true -DbodyFlashUp=true` (focus drive, LV shot and viewfinder release all work there).

### Bracket loop PoC: drive, release, repeat, DSP-only (2026-11-16, simulation only)

**Release trigger in live view = `79 00` [C, ran it].** The body's LV release decision `0xB80C6` also takes `0x342E2` bit 1, which is exactly what the DSP's `79` sets (follow-up `0xC7FB2`). With it set, all gates pass, the body sends `0C 01` (`0xB7BB6`) and the stock LV release runs: the DSP stops live view, sends `EF 00`, `7B 04 45 64`, answers `0C 01`, the body releases and reports `79 00` when done. No button, no body patch. Two traps:
- `0x103A0940` (the F3 wrapper) waits for the body's `79` answer. Called from the LV task it deadlocks: live view can then never stop. Use the low-level `CpuCom_Send79 0x10383704(0x806451D4, 0x8062A680)`.
- `CpuCom_Send79` leaves the CPUCOM object's lock (`obj+0x1C`) held until the body's `79` answer. The next `E1` poll then blocks the LV task on that lock, with the same deadlock. The PoC releases it at once with `0x101AD310(*(0x806451D4 + 0x1C))`. Whether the later regular unlock then misbehaves was not checked beyond "three cycles run".
- Command `20` (switch injection) is a dead end: the override flag it sets (`0x34048` bit 7) is only echoed in `41`.

**Patch:** `poc/lv_bracket.patch`, generated by `poc/mk_bracket.py FRAMES PULSES` with the small assembler `poc/frasm.py` (154-byte stub at `0x10670000`, hook at the LV `E1` poll `0x1041C43E` as before). Per poll:
1. release pending and the poll gap is normal → do nothing;
2. release pending and the gap since the last poll was > 5000 OS ticks → live view restarted after the shot: frames done + 1;
3. frames left → `ContrastAf_DriveLens(dir 0, PULSES, speed 2000)` (returns after the `E0 01` reply), `CpuCom_Send79`, unlock, mark release pending.
State: three words at `0xC006FFF0` (phase, last poll time from `0x6A01423C`, frames done). That address is only checked unused in the simulator (`-Dwatch`); a real mod must allocate its state (see the app launcher's state block).

**Run:** `run.sh auto3 1480 -DbodyCpu=emulated -DstopIdle=300 -DbodyOc=true -DbodyFlashUp=true -Dscenario=$PWD/scn/lv_auto3.scn -DpatchFile=$PWD/poc/lv_bracket.patch` (dial M, LV on, **no key presses**, about 3 min).

**Result [C]:** `expect-files 3` PASS: `IMGP0001…0003.JPG`, 4.7 MB each. Three identical cycles, about 324M steps each:
`E0 01 00 64 07 D0 00` → reply `E0 01 FF FF` → `79` → body `0C 01` → (about 122M steps) → `EF 00` → `7B 04 45 64` → DSP `0C 01` → release → body `79 00` → `7B 04 55 64` → `EF 01` → next cycle. After frame 3 the loop stops and live view keeps running. 3 of 3 drives answered; 2 `CPUCOM ERROR Out Cmd:03` (the known post-shot collision).

Limits: no lens in the emulated body, so every drive answers `FFFF` (not driven) and the three frames are identical; the 122M-step wait before each release is unexplained (§ above); nothing here has run on a camera. For F3 (intervalometer): in live view the `79` release re-arms by itself, three frames in a row, which the viewfinder PoC never managed.

## 5. Open questions

1. **From PoC to mod:** state storage (no fixed RAM), a UI for step and count, a stop condition (key press, card full, LV left), and the CPUCOM lock handling after `CpuCom_Send79` done properly. Then a camera test for step sizes.
2. A lens model on the emulated body's lens link (serial ch2) and an AF motor/encoder model, to get a real pulse count instead of `FFFF`.
3. Does the AF point / contrast AF state machine fight a drive issued from outside its own sequence? (The wrapper sets `self+0x95C`; who clears it is not traced.)
4. Subs 02–08: stop, scan start, end-stop search are candidates [G].
5. The `0x34128` bit 6 path (`0xD4C4C`) and which lenses take it.
6. Pulse → focus distance: usable step sizes per lens need a camera test.
7. The `flag` byte (→ `0x34E7F` bit 2): in the sub-08 handler `0xD4BB2` it gates an extra step (`0xC16A8`/`0xC1710`); its role in sub 01 is not traced.
