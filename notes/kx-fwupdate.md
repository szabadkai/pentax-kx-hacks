# K-x firmware updater in the simulator (2026-11-06, agent "fwupdate")

Pentax's own updater (FWDC206B.BIN, MENU held at power-on) now runs end to end in the simulator, both phases,
with the stock 1.03 file and the film-sim v1 mod. Tags: [C] read the code or ran it, [L] likely, [G] guess.
Simulation and analysis only: nothing here is for a camera.

Workspace `~/pentax-kx-hacks/agents/fwupdate/`. Deliverables in `diffs/r10/` (diffs against `~/pentax-kx-hacks/sim/base/r10`; the files
directly in `diffs/` are an older r9 draft, ignore). Names: `notes/kx-names-fwupdate.tsv`.

## Answers

### Is 1.03 -> 1.03 accepted? Yes. [C code + sim]
- The prompt shows CURRENT VERSION 1.03 / UPDATE VERSION 1.03 and proceeds with YES.
- The "version check" 0x1039D904 only stores the versions for display (0x101B0124 DSP, 0x101B013A CPU) and returns
  0x101AFFAC(ui, 0|1), which returns 1 for both. There is no comparison anywhere in 1.03, so
  "UPDATE FILE VERSION IS OLD / CANNOT UPDATE" (0x101AFE04) is unreachable from this path.
- So no file bytes need changing for a re-flash or for the mod. For reference, the version fields are:
  DSP = file +0x1C/+0x1E (halfwords; the same as 0x1000001C in the image); body = file +0xA7FBF8 (= body flash 0xFFBF8,
  the 4E payload 01 03 15 10 49 81 22). Changing them only changes the text on the prompt.

### Checks before anything is erased [C code, order of 0x1039D4C0]
1. Power-on straps (0x1039CAC0): GPIO 0x5A3.6 high (else the service KB492*.BIN path), 0x5A8.0 high (body P05.4,
   driven high by body 0x8D4F4 when MENU is held at power-on) and 0x5A7.2 low.
2. FWDC206B.BIN present and exactly 0xA80000 bytes (0x1039E850; C/D variants 0x80000/0xA00000).
3. BATTERY LOW: body ACK line 0x5A7.2 must read low (0x1039D9F6).
4. Card read (CARD ERROR / UPDATE FILE IS DAMAGED.) (0x1039E9D0).
5. Descramble DSP and body sections (0x101AFFBA).
6. FIRMWARE DATA ERROR (0x1039D874 x2): A55A5AA5 markers at table offsets (0x105DF79C/7A4) and word sum = 0 (0x101AFF5E).
7. Version display (always passes, see above).
8. Body answers a 4E version message (else CPU TO DSP COM ERR I) (0x1039DA5E).
9. PROGRAM UPDATE YES/NO (0x1039D77C). Turning the main switch off, or NO, ends without writing.
Nothing is written to either flash before step 9 has passed.

### Which flash is erased and programmed? Are the parameter sectors kept? [C code + sim]
- **Phase 2 (DSP) compares every sector with the file and erases/programs only the ones that differ** (0xC0001FB2:
  compare 0xC0000786, erase 0xC00007AA, program 0xC00007C8, compare again; three tries; then COMPLETE 0xC00017F2).
  - Stock 1.03 over stock 1.03: **0 sectors written** (flash byte-identical afterwards).
  - Mod over stock: **exactly 4 x 64 KB sectors**: 0x10190000 (UI resources), 0x10540000 (731 functions of live
    code), 0x10650000 (the mod's code, free flash before), 0x107F0000 (padding + checksum word 0x107FE000). The flash
    afterwards equals the mod image byte for byte.
- Sectors the updater walks (0xC0001B4C): chip 1 = 8 KB sectors **0, 4, 5, 6, 7**, 64 KB sectors 0x10010000,
  0x10020000, 0x100F0000 ... 0x107F0000; chip 2 (0xC0002056) = 0x10800000 16 KB, 0x10804000 8 KB, 0x10806000 8 KB,
  0x10808000 32 KB, then 64 KB to 0x109F0000.
  - **Never touched: parameter sectors 1 (adjustment), 2 (user settings), 3 (module records), and 0x10030000-0x100EFFFF.**
  - **Sector 7 IS rewritten when it differs** (sim test: a marker written to 0x1000E000 was erased back to the file's
    FF). Sector 7 is "erased, unused" per notes/kx-ui-state.md, so nothing is lost on a normal camera.
- **Phase 1 (body CPU) always rewrites the whole 512 KB body flash** (64 x 8 KB, then a 512 KB read-back with up to
  3 attempts, 0x1039D66E). There is no version gate, so the body is reprogrammed even when it is unchanged. The verify
  skips body 0xF8000-0xFBFFF (body adjustment records), which the body receiver merges and keeps [L].

### Mod, reboot, picture [C sim]
- Mod update (scenario `fw_update_mod.scn`) -> flash == mod image (parameter sectors kept) -> reboot from that flash
  (r10 default stubs, `-Dfw=<dump>`) -> `decomp/mods/filmsim/test/cp_shoot_1.scn` PASS: Cross Processing Preset 1,
  film_load (0x10650000) and the CP hook (0x1054AE46) run, IMGP0001.JPG written (4,479,905 B; the same shot from the
  stock flash is 4,473,393 B and differs).

### Recovery drill [C sim]
- Stock file over the mod flash (full customer scenario): the same 4 sectors are rewritten; the flash then equals the
  stock image except sectors 1 and 2, which keep the camera's adjustment and settings. The body is rewritten again.

### Power cut during phase 2 (mod over stock) [C sim]
Cut, then (1) a normal boot, (2) MENU + stock card from the cut flash (`tools/powercut.sh`).

| Cut at | What was half-done | Normal boot | MENU + stock card |
|---|---|---|---|
| a 612.5M | compare only, nothing erased | normal status screen | update runs, back to stock |
| b 617.4M | 0x10190000 (UI resources) erased, 10% programmed | no status screen (black at 450M) | **update runs, back to stock** |
| c 637.1M | 0x10540000 (code) erased, 4% programmed | **dead: runs into erased flash at 0x1054xxxx within 4M steps** | **no update screen: dead before the update check (~3.7M)** |
| d 644.0M | 0x10650000 (mod code) | normal | update runs, back to stock |
| e 653.9M | 0x107F0000 (padding/checksum) | normal | update runs, back to stock |

- So a power cut is fatal only while a sector that early boot executes is being erased/programmed. For this mod
  that is 0x10540000: one 64 KB sector out of 4, a fraction of a second of real erase/program time [G real timing].
  Everything else recovers with the normal MENU + card procedure.
- Not simulated: a cut during **phase 1**. Phase 1 rewrites the whole body CPU flash, including its reset code and
  its own update receiver (0xFC000), and the body CPU powers the DSP, so a cut there is probably the most dangerous
  moment of every update [L, from the code; the sim's scripted body does not run from its flash].

### Possible way back after a bad cut: boot-ROM SD loader [L code, not run]
- Reset 0x100F03BE calls 0x100F0BE8 before the main firmware: if GPIO 0x5A3.6 is low AND 0x5A8.0 is high (MENU held
  at power-on), it drives the SD host 0x67000000 directly, reads LBA 0 of the card (raw, not FAT), checks the model
  word (0x10000010 = 0x1EC = 492) and an A55A5AA5 table (0x100F0CB0), reads 0x5000 blocks (10 MB) and flashes them.
- It needs only sector 0 and the 0x100F0000 sector, which the updater rewrites only if the file differs there (never
  for stock/mod). What drives 0x5A3.6 low on a real camera is unknown (the K-r service procedure uses the card door
  open; a test pad is also possible [G]). Probably what the service menu's "Create Recovery Firmware" card is for.
- Cross-check (debugmode agent, 2026-11-06): CRE_RECOVERY_FW writes a raw 10 MB DSP dump to the SD card from sector 0,
  which is exactly what this loader reads. Together they look like Pentax's recovery path [L]; a simulator rehearsal
  has been proposed to the film-sim session.
- Merged into ~/pentax-kx-hacks/sim (base/r13): scenarios/fwupdate-suite.sh runs fw_update_stock.scn in run-all.sh.

## How the simulator does it (`-Dfwu=true`, default behaviour unchanged without it)
- `src/KxFwUpdate.java` (new): power-on strap; the body side of the update link (message frames 4E/41, bulk write
  F0 + 8 KB with the 0x5A7.4/0x5A7.0 block handshake, read-back); a 512 KB body flash image (`-DfwuBodyOut=FILE`);
  `-DfwuPowerCut=STEP` (halts like a power cut, dumps `-DflashImage`); `-DfwuBatteryLow=true`; `-DfwuLog=true`.
- Link electrical layer [C pin log]: per-byte REQ = 0x5A7.6 for message frames, 0x5A8.0 for bulk frames; ACK 0x5A7.2;
  block start 0x5A7.4 (body P03.3); body ready P04.3 -> DSP 0x5A7.0 (INT0 level). This settles the [G] P04.3/P03.3
  wiring in KxBodyLink.
- The update prompt reads its keys from the body's 41 frame: b0.2 main switch (1 = OFF aborts; the scripted cpu-msgs
  send FF, the real body FB/FA), b0.6 OK, b2.3 UP = YES, b2.2 DOWN = NO. The model clears b0.2 and merges KxInput's
  OK/4-way into the 41 frame in update mode.
- `KxFlash` (opt-in `-DflashAll` or `-Dfwu`): decodes commands on every flash page, both chips, chip-2 sector layout as
  walked by the updater, multi-sector and chip erase, CFI boot flag 0x9E = 2 (bottom boot; was 4 [G] and made the
  updater skip everything), `-DflashImage=FILE` full 10 MB dump at exit / power cut, `-DflashCmdLog=N` debug.
- Hooks: KxBoot 2 lines (tick, install), KxDevices.BodyCpu.write 1 line.
- Stubs: the default kx-stubs `5A3 A0` selects the SERVICE path when MENU is held; the customer updater needs
  `5A3 E0` (`scenarios/kx-stubs-fwu.txt`, pass with `-Dstubs=`).

### Running
```
-Dfwu=true -Dstubs=diffs/r10/scenarios/kx-stubs-fwu.txt -DsdImage=<copy of sim/sd/card.img + FWDC206B.BIN>
-Dscenario=fw_update_mod.scn (or _stock) [-DflashImage=out.bin -DfwuBodyOut=body.bin]   MSTEPS 720
```
Both scenarios PASS (5 expects; Mac, r10 + these changes). ~600M steps to the end of phase 1, phase 2 done at ~666M.
r10 `boot_hold_menu`, `boot_initial_setting`, `language_menu` still PASS without `-Dfwu`.

## Gaps
- COMPLETE is never visible: phase 2 runs from RAM with interrupts off and draws somewhere the sim's LCD composite
  doesn't show (screen stays at UPDATING PHASE 2/2) [G]. The success path itself is confirmed by probe.
- Body side is a model built from the DSP's expectations and the body's RAM receiver, not the emulated body CPU;
  body programming time per block (`-DfwuBlockDelay`, 2M steps) is invented.
- Flash erase/program are instantaneous; real phase-2 time per 64 KB sector is unknown.
- The service path (5A3.6 low + MENU) also uses the update link (DSP cmd 04 seen); not modelled.
