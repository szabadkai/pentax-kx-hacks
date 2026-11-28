# K-x simulator: speed and save-states (agent "perf", 2026-11-05)

Code is in `~/pentax-kx-hacks/agents/perf/src/`, built against the shared emulator classes in `~/pentax-kx-hacks/sim/build/nhemu`. Nothing in `~/pentax-kx-hacks/sim/` was changed.

| File | What it is |
|---|---|
| `KxFastMem.java` (new) | Page-indexed dispatch of the memory activity listeners |
| `KxFastEmu.java` (new, package `com.nikonhacker.emu`) | `FrEmulator.onClockTick()` that calls the harness Watcher directly |
| `KxClock.java` (new, package `com.nikonhacker.emu`) | `MasterClock.run()` loop that can start mid-schedule, plus a hook between clock steps |
| `KxState.java` (new) | Save-states |
| `diffs/KxBoot.java.diff` | Hooks in KxBoot, against `~/pentax-kx-hacks/sim/base/r1/` |
| `diffs/KxDevices.java.diff` | `-DrtcTime` option for the RTC, 2 lines |

`KxDisplay.java` and `KxSd.java` are unchanged. Package `com.nikonhacker.emu` is needed because `Emulator.context` and the MasterClock schedule classes are package-private. The files still match `Kx*.java`, so `run.sh` and `boxrun.sh` compile them unchanged (tested on both machines).

## Speed

All figures are for the 400M MENU recipe (default `cpu-msgs.txt` plus MENU at 200M / release at 230M) unless noted.

| | Mac (M5 Pro, load ~5 from other agents) | Linux box |
|---|---|---|
| Before (base/r1) | 6.2 MIPS (150M), 7.1 MIPS (400M) | 3.5 MIPS |
| After | 37.4 MIPS (150M), 40.6 / 42.4 MIPS (400M) | 16.2 / 16.3 MIPS |
| 400M run, wall time | 57 s → 10 s | 116 s → 25 s |

Each part's share, measured on the Mac at 400M by turning one part off at a time:

| Configuration | MIPS |
|---|---|
| All on | 40.6 |
| `-DfastMem=false` | 8.8 |
| `-DfastEmu=false` | 32.4 |
| `-DfastClock=false` | 31.3 |
| All three off (100M; only the KxBoot changes remain) | 8.9 |

### Where the time went (JFR, 150M, base/r1)

- **39 % self in `DebuggableMemory.loadInstruction16`.** Every load, store and instruction fetch loops over all ~15 listeners and calls `matches()`.
  - `ExpeedProxyIoListener.matches()` returns true for every address. Through `Lenient`, every RAM access therefore paid a boxed `HashMap.get(addr>>>16)` and a try/catch.
  - `IoLogger` treats everything at or above 0xC8000000 as I/O, which includes the UI buffer at 0xCF378C00. `note()` ran a `String.format` per access (for the "last 40" list), plus a TreeMap insert and a monitor.
- **9 %** `MasterClock.run`.
- **~8 %** `Emulator.processConditions`: a synchronized block and a boxed `HashMap` PC lookup per instruction.
- **~4 %** `hist.merge` in the Watcher.
- **~6 %** listener `matches()` calls.

After the changes: `KxFastEmu.onClockTick` (fetch/decode/execute) 34 % self, `KxClock.run` 26 % (with the reload timer inlined), Watcher 10 %, `decodeOperands` 8 %, `loadInstruction16` 8 %. What remains is the Nikon interpreter itself.

### The changes

1. **`KxFastMem`** takes the listeners out of `DebuggableMemory` (keeping their order) and puts back one dispatcher.
   - Its `matches()` is `byPage[addr>>>16] != null`.
   - On a page that has listeners, they are called exactly as `DebuggableMemory` calls them: same order, `matches()` per listener, and each one sees the value the previous one returned.
   - Each listener's pages come from its class:
     - `Device`: base/size.
     - `Engine`, `LcdVsync`, ImageProc, Jpeg, Aggregator, SerialTxLog, `Frames`: their registers.
     - `IoLogger`: the `isIo` pages.
     - `Stubs`: the I/O pages plus every stub and `-Dkeys` address.
     - `RamStats`: 0x8…/0xC…
     - `Watch`: its ranges.
     - `Lenient`: the proxy's 12 sub-listener pages.
   - Unknown listeners are consulted on every page. That is correct, just slower, and a note is printed.
   - `-DfastMemCheck=true` evaluates every listener on every access and reports any match outside its pages. 400M MENU + SD card: no reports.
2. **`KxFastEmu`** is `FrEmulator.onClockTick` line for line, except that the Watcher is called directly. Other break conditions still go through `processConditions()`.
3. **`KxClock`** is `MasterClock.run()` line for line, using the MasterClock's own fields through VarHandles. `prepareSchedule`, `disableEntry` and the timers' add/remove are unchanged.
4. **KxBoot:**
   - **PC histogram:** an exact `int[]` per ROM 64-byte block, with a map elsewhere. The `hist` HashMap is rebuilt once per 4M window with the blocks inserted in first-seen order. Its iteration order is therefore the same, and so is the `hot=` choice, ties included.
   - **Probe check:** "no probes" is a precomputed boolean.
   - **`step` is no longer volatile.** The main thread polls `stepPub`, which is published every 0x1000 steps.
   - **`note()`:** formats nothing per access. The last 40 accesses are kept raw and formatted at the end. `regs` is a HashMap that is sorted at the end, and `note()` is no longer synchronized.

### Changes in behaviour (deliberate; only the end point moves)

- **The run stops at exactly MSTEPS** (`STOP after 400,000,000 instructions`). The Watcher returns "break" and the clock thread stops on that instruction.
  - Before, the CPU ran on for 0.1–0.8 M instructions until the main thread noticed, so the end state was not repeatable: 400,345,895 / 400,752,742 / 400,140,997 in three runs.
  - The same applies to the stuck-loop stop.
- **MSTEPS may be fractional** (`276.543211`), so a loaded run can end on any step.
- **`-DrtcTime=2026-11-05T12:00:00`** fixes the RTC. Without it, the RTC is still the host time.
  - Found on the way, and it predates this work: the boot is not bit-repeatable across launches. The seconds value changes a few instruction counts early (SD reset at step 8,649,999 vs 8,650,001), and everything after shifts by those steps. The screens are the same.
  - Any "identical" comparison must use runs with the same RTC value: start them together, use `-DrtcTime`, or split from one snapshot.

### Verification (run, confirmed)

**Mac, base/r1 vs new, 400M MENU recipe, started together (same RTC value):**
- All 397 log lines up to STOP are identical: 56 CPUCOM lines, all progress lines including `hot=`/`buckets=`, JPEG/resizer/SD/SIO/I2C lines.
- The only difference is the `pc=` of the three final SIO flush lines, which print the PC at the (old, non-repeatable) stop point.
- `lcd_composite.png` is byte-identical.
- `region_CF378C00` is byte-identical: CRC 642C3612, 60960 non-zero pixels (Initial Setting).
- The I/O register list, the first-600-accesses list and the task table are identical.

**Box, base/r1 vs new:** CRC 642C3612 in both.

**Fast paths off vs on** (`-DfastMem=false -DfastEmu=false -DfastClock=false`, 100M, `-DrtcTime`): the whole log is identical, including the end dumps (6383 lines).

## Save-states

```
# boot once and keep the snapshot (about 9 MB, about 0.3 s to write)
java ... -DsaveState=boot200.kxs -DsaveAt=200000000 KxBoot fw 200 stubs
# every experiment then starts from it; MSTEPS counts from the snapshot (here: to step 300M)
java ... -DloadState=boot200.kxs -DloadMsgs=press.txt -Dkeys=... KxBoot fw 100 stubs
```

| Option | Meaning |
|---|---|
| `-DsaveState=FILE -DsaveAt=STEP` | Write a snapshot after instruction STEP, at the end of its clock step (the timers that share the step have run). Can be combined with `-DloadState`, so snapshots chain. The run continues normally. |
| `-DloadState=FILE` | Resume from a snapshot. The run sets itself up as usual (same options, listeners, devices) and then overwrites the state. |
| `-DloadMsgs=FILE` | After loading, add body-CPU messages. Same syntax as `cpu-msgs.txt`; `at STEP:` is an absolute step. The loading run's `-DcpuMsgs` script is replaced by the snapshot's body-CPU state, so this is how an experiment injects key presses. |
| `-Dkeys=…` | Works across a load. Events already applied before the snapshot are in the restored stub map; later ones fire as usual. |
| `-DloadStateKeepRom=true` | Keep the ROM pages of the firmware given on the command line: patched code after a stock boot. Untested with a real patch; tested only with the same image, which gives an identical result. |
| `-DstateDebug=true` | List every saved object and its size. |

**What a snapshot holds:**
- **Memory:** every mapped 64 KB page (RAM, ROM, I/O shadow pages). Aliased SDRAM pages are stored once, zero pages as a flag. The file is gzip level 1.
- **CPU:** R0–R14, SSP/USP (R15 re-aliased from PS.S), TBR, RP, MDH/MDL, the rest of `regValue`, PC, and PS (CCR, SCR D0/D1/T, ILM including ILM4).
- **Emulator context:** delay slot (`nextPc`, `nextReturnAddress`, its target register, `delaySlotDone`), the remaining cycles of the current instruction (`cycleIncrement`), `totalCycles`, and the delay-slot type.
- **Interrupt controller:** the pending request queue (number, NMI, ICR), EIRR/ENIR/ELVR, and the external channel levels.
- **MasterClock:**
  - the registered clockables in order, with chip, enabled, frequency-zero, precise, counter value and threshold;
  - the schedule's steps and the index of the next step;
  - the reschedule flag, the tick length and the elapsed time.
  - The emulated-time readout after a load matches the uninterrupted run exactly.
- **Nikon peripherals, by reflection** (all fields; references to other registered objects restored as references): the 15 reload timers, clock generator, shared interrupt circuit, 14 I/O ports, 7 serial interfaces, JPEG codecs, resolution converters, SD controllers, image-transfer circuit, LCD, and the Expeed proxy listeners.
- **KxBoot:**
  - step counter;
  - stub map (as changed by `-Dkeys`);
  - stuck-loop counters and the PC profile window in progress;
  - probe counts;
  - the I/O statistics (`regs`, first-600 list, last-40 ring);
  - device warnings already printed;
  - watch line count and RAM page statistics.
- **Every memory listener (registered automatically) and the explicitly registered devices:**
  - `BodyCpu`: queue, current message, pending `after`/`on` rules, timed messages and whether each fired, frame bytes, ACK/PDR, last activity, repeat counter;
  - `FrSerialStub`: rx, rdrf, lastTx, FIFO shadow;
  - `LcdVsync` (status, next, count), `ImageProcDone`, `JpegDecDone`, both resizers (Engine state), the Aggregator;
  - I2C master (including the current slave), RTC registers, SerialTxLog partial lines and counts;
  - `KxSd`: host registers, card state, DMAC channels, block buffer, counters;
  - `Frames` when `-DlcdEvery` is on.

**Adding a device to the snapshot.**
- **Listeners:** a memory listener added before the `KxState.registerDefaults(...)` line in `KxBoot.main` is included automatically.
- **Other devices:** add one line after constructing the object:
  ```java
  KxState.register("eeprom", eeprom);
  ```
- **What gets saved:** its instance fields, by reflection.
  - Saved: primitives, Strings, enums, arrays, lists, maps and sets of those, nested plain data objects (restored in place), and references to other registered objects (by name).
  - `final` primitive and String fields count as configuration and are not restored.
  - Streams, files and lambdas are skipped; the skipped ones are listed once at save time ("STATE not captured").
- **Custom save/load:** a device whose state reflection can't capture implements `KxState.Saveable { save(DataOutput); load(DataInput); }`. That object is then saved through it instead.
- **Speed:** a new listener should extend `KxDevices.Device` (base/size) or implement `KxFastMem.Paged`. Otherwise it is consulted on every memory access, which costs speed.
- **Order:** devices must be added before the `KxState.registerDefaults` / `KxFastMem.install` lines. A listener added later still works, but is checked on every access and is not in the snapshot.

### Verification (run, confirmed)

Each check is "reference run with a save, then load the snapshot and run to the same end". Compared: the log after the split, the whole end-of-run dump (CPU registers, emulated time, task table, all I/O statistics, about 14,100 lines), `lcd_composite.png`, `lcd_panel.png` and the `region_CF378C00` dump.

| Split | Result |
|---|---|
| A = straight to 400M; B = save at 200M, load, +200M | All identical. Saving does not change the saving run: its log equals A's except the RTC line, which came from a different start time. |
| Save at 123,456,789 (mid-boot, timers registered), load, +276.543211M | Identical |
| SD card image, save at 150M | Identical |
| SD card, save requested at 61,931,600 in the middle of a DMA read | Postponed to 61,939,712 (a KxSd event was pending). Load and run to 400M: identical. |
| `-Dkeys` down-key held at the save (310M), released at 320M after the load | Identical; final screen CRC B9AB247B (selection moved) |
| Chained: load s123, save at 300M, load, +100M | Identical to the unbroken run |
| Experiment workflow: boot without MENU, save at 190M, load with `-DloadMsgs` = the two MENU lines | Identical to a straight MENU run from 190M on (same `-DrtcTime`), CRC 642C3612 |
| Across machines: Mac snapshot loaded on the box, and box snapshot loaded on the Mac | Identical logs and dumps. The emulated-time string differs in the 10-ps digit between the two JDKs (`DecimalFormat` rounding), not in value. |
| `-DloadStateKeepRom=true` (same firmware) | Identical |

**Timings:** save 0.25–0.4 s on the Mac and 0.6 s on the box; load 0.15–0.2 s on the Mac and 0.36 s on the box; about 6.5–9 MB per file. A loaded 200M run takes 5.4 s on the Mac and 13 s on the box.

### Limitations (some guessed, marked)

- **`KxSd` pending events are lambdas.** A save requested while one is queued is postponed to the next device tick with an empty queue, and the log says so. During heavy SD traffic this can be many thousands of steps late. Fixing it would mean giving `KxSd.later()` typed events.
- **The SD card image file is not in the snapshot.** Load with an image whose contents match the save time. The boot only reads the card (0 writes seen), but a run that writes must keep a copy.
- **The RTC is restored from the snapshot,** so its time is frozen at the saving run's start. That is the same behaviour as an unbroken run, because the RTC never advances.
- **`Aggregator.line0` (IntSupplier lambdas) is not saved.** It is wiring rebuilt by the set-up code. This is the only item in the "not captured" list.
- **The loading run's `-DcpuMsgs` and stub file are ignored** in favour of the snapshot. A changed stub is reported. Use `-DloadMsgs` / `-Dkeys` for new inputs.
- **Options that add or remove listeners** (`-Dwatch`, `-DramStatsFrom`, `-DlcdEvery`) can differ between saving and loading runs. A missing object is reported and left as set up, which is harmless for these diagnostics.
- **Saving needs the default clock loop.** It does not work with `-DfastClock=false`. Loading with it would start at step 0 of the clock schedule (a timer phase difference).
- **The format is tied to the code version** through field names. After a device's fields change, new fields keep their set-up values and removed ones are skipped with a message.
- **Snapshots contain the Pentax ROM.** Keep them local, like the firmware.
- **Reflection on Nikon classes covers every field it finds.** The I/O port, serial and JPEG models were never exercised by the K-x boot, so their state, though saved, is not verified by these tests (guessed to be fine).

## Merge notes

- `KxBoot.regs` is now an unsorted HashMap. Use `sortedRegs()` for address order. `recentIo` is filled only at the end, by `fillRecentIo()`.
- `KxBoot.step` is non-volatile. Read `stepPub` from other threads, for example a GUI.
- New per-tick device work goes into `KxBoot.tickDevices()` or `KxBoot.engines`.
- A GUI or another thread must not touch emulator state while the clock thread runs. Snapshots happen on the clock thread, between clock steps.
