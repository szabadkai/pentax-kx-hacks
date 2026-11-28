# K-x debug mode: recovery-plan Stage 1 rehearsed in the simulator (agent "debugmode", 2026-11-06)

Tags: **[C]** confirmed (ran it in the simulator, or read the code), **[L]** likely, **[G]** guess. "sim" = the K-x simulator running fw 1.03 with the scripted body CPU, a configured camera (`state/eeprom_configured.bin`) and an SD card image.

Workspace `~/pentax-kx-hacks/agents/debugmode/`. Deliverables in `diffs/` (against `base/r10`): `KxBoot`, `KxFlash`, `KxDevices`, `KxScenario` diffs, new `KxBodyDebug.java`, and `stage1/` (scenarios, `stage1.sh` driver, `check.py`, `fatcard.py`).

## Result in one paragraph

Stage 1 works in the simulator end to end: the debug-on card, any key, Development Menus 2 and 3, all five `CAMERA=>SD` items write their files with the expected contents, the debug-off card clears the flag, and MENU at power-on goes back to the normal request (`stage1/stage1.sh`: 4 runs, 21 scenario expects, 11 content checks, all pass, about 2 minutes on the Mac). **But Stage 1 is not read-only.** Turning debug mode on and off erases and reprograms three flash areas each time (parameter sectors 2 and 3 and the 64 KB sector at `0x10030000`). The plan needs correcting there and in several smaller places (end of this note).

## 1. When `MODSET.492` is read

- **[C code+sim] Once, at power-on**, if `C:\MODSET.492` exists (`0x104C4F3A`, called from the system controller at `0x1049E12E`). It is read at about 157M steps, roughly 2.4 s after power-on in emulated time. The chain is: debug task `0x104C4FB4` → MODSET service `0x104C8364` → reader `0x104C84AA` → parser `0x104C86E2` → executor `0x104C8CAC` (its own task, `0x104C8454`).
- **[C code] File format:** only the text between `[` and `]` counts; `!` or `;` starts a comment line. Each keyword sets one byte of the flag array at `0xC0062FCD`. Index = keyword order in the table: `DEBUG_MODE` 0, `WRITE_CF_VNDR` 1, `SCRIPT_EN_MODE` 2, `USR_DAT_CLEAR` 3, … `CPU_ROM_STORE` 0x0E, `DSP_ROM_STORE` 0x0F, … `OPEN_DEBUG_MENU` 0x1F, `SW_DEBUG_MENU` 0x20, `REGION_CODE n` 0x21, … `CRE_RECOVERY_FW` 0x26. EN = 1, DIS = 2.
- **[C sim] The card-door switch (CpuSwitch byte 0 bit 3) made no difference.** The file was read and acted on identically with the bit at 1 (`41 FF …`, the default) and at 0 (`41 F7 …`). The K-r "door open" step is not needed on the K-x. [L] The sim does not model what an open door does to the slot on real hardware, so the plan should use the normal closed-door power-on.
- **[C sim] What the camera shows:** nothing. The LCD is filled with the debug background (red in the sim; the colour on the real panel is [G]) and stays like that.
- **[C code+sim] Debug mode is stored in flash immediately**, while the card is being processed:
  - Executor `0x104C9B8C`: if DEBUG_MODE is currently off, `0x104CF3D4`; then setter `0x104CF084`; then "save all module records" `0x104CF296` (= `0x10377B72` + `0x103774E2`).
  - The sim saw: **erase + program of sector 3 (`0x10006000`, 8 KB), the 64 KB sector 10 at `0x10030000`, and sector 2 (`0x10004000`)**. The DSP sends `02 02 20 00` / `02 02 00 00` around the writes (link busy).
  - The flag is the record at **`0x10006060`**: `A55A5AA5` (record written) followed by `5AA5A55A` = EN. After DIS it reads `A55A5AA5 FFFFFFFF` [C sim].
  - Sector 10 is rewritten because the sector-commit routine `0x1036E7E0` compares and finds the tail of the update image (`0x10035DC8…`, FF) different from the RAM buffer (00) [C sim]. On a real camera whose sector 10 still holds the update image's FF tail [L], the same rewrite happens.
  - A normal power-off writes nothing to flash [C sim, configured camera, `70 00`].
- **[C sim] It survives power-off:** after a power cycle with the saved flash, MENU at power-on takes the debug branch (§5).

## 2. Reaching the Development Menus

- **[C sim] `[OPEN_DEBUG_MENU]` opens them, but only after one key press.** Once the card has been processed (about 2.5 s after power-on), the first key event makes the MODSET screen hand over to Development Menu 1 (handler `0x104C8300` returns the object made by `0x104C9F52`). I tested OK: the menu opened and no item was executed.
- **[C code+sim] Keys** (Menu 1 handler `0x104C9F84`, Menu 3 handler `0x104CAE72`):
  - UP/DOWN move the cursor, and wrap to the previous or next page past the first or last row.
  - Rear e-dial: next or previous page. In the sim +1 = next; which physical direction that is on the camera is [G], so read the page title.
  - **LEFT/RIGHT change the value of the selected row on Menu 1** (RIGHT on DEBUG MODE turned it to `<DIS>`).
  - OK executes the row. **On Menu 1, OK applies the row values and saves flash** (`0x104CA18E` → `0x104CF084`, `0x104CF26A`) [C code].
  - MENU leaves the menus.
- **Pages** (screenshots: `out/dm4/m1.png`…`m5.png`; Menu 2/3 with cursor: `out/stage1/on/0*.png`):

| Page | Rows |
|---|---|
| Menu 1 | DEBUG MODE <EN>, CARDDOOR OPEN, WRITE CARD VNDR <DIS>, SCRIPT EN MODE <DIS>, AUTO TEST MODE <DIS>, USR DAT CLEAR, REGION CODE <00> |
| Menu 2 | SWITCH TEST, RELEASE AGING <AUTO>, LENS COM CHECK, AF PINT DISP, CAMERA LOG DISP, **DSP ADJ DAT CAMERA=>SD**, *DSP ADJ DAT SD=>CAMERA* |
| Menu 3 | **CPU ADJ DAT CAMERA=>SD**, *CPU ADJ DAT SD=>CAMERA*, **CAMERA LOG CAMERA=>SD**, **CPU ROM DAT CAMERA=>SD**, **DSP ROM DAT CAMERA=>SD** |
| Menu 4 | *LENS ROM DAT SD=>CAMERA*, LENS ROM DAT CAMERA=>SD, *LENS ROM EDIT R/W*, *LENS CPU FWUP* |
| Menu 5 | BOARD VER, DSP CHIP VER, DUST REDUCTION TEST, MEDIA TEST, DISPLAY TEST, MEMORY TEST |

- **Each `SD=>CAMERA` item sits directly below its `CAMERA=>SD` twin.** One DOWN too many is the main risk of the procedure.
- **Exact key sequence [C sim]:** OK (open Menu 1) → e-dial 1 click (Menu 2) → DOWN ×5 (DSP ADJ CAMERA=>SD) → OK → e-dial 1 click (Menu 3, cursor on row 1) → OK → DOWN ×2 → OK → DOWN → OK → DOWN → OK. After each OK: the screen goes blank during the transfer, then "COMPLETE..." (or "ERROR...") for 1 s, then the menu comes back with the cursor where it was [C code `0x104CB0A0`…`0x104CB178`; sim].
- **[C sim] The Menu 1 values were not changed by the procedure** (DEBUG MODE stays `<EN>`).
- Sim gap: the LCD composite shows these screens garbled because their buffer `0xCF4EFC00` goes through a different resizer setup; the scenario target `dev` shows the buffer itself.

## 3. The CAMERA=>SD items

All five ran through the menus in the sim and wrote their files (`stage1/stage1.sh`, contents checked by `check.py`):

| Item | Code | File | Size | Contents [C sim] | Flash/EEPROM writes |
|---|---|---|---|---|---|
| DSP ADJ DAT CAMERA=>SD | `0x104D2EA6` | **`KB492.ADJ`** (not `KB492DSP.ADJ`) | 794,624 (0xC2000) | sector 3 `0x10006000` (8 KB) + `0x10030000–0x100EFFFF` (12 × 64 KB), read with the sector-read API `0x1036E37E` | none [C code: only reads] |
| CPU ADJ DAT CAMERA=>SD | `0x104D0C1A` | `KB492CPU.ADJ` | 16,384 | 16 KB of body flash at the address the body reports (model: `0xF8000–0xFBFFF` [G]) | none on the DSP; body reads only [L] |
| CAMERA LOG CAMERA=>SD | `0x104D0B5C` | `KB492CAM.LOG` | 8,192 | sector 1 `0x10002000` (8 KB) | none [C code] |
| CPU ROM DAT CAMERA=>SD | `0x104D09DA` | `KB492CPU.BIN` | 524,288 | body flash `0x80000–0xFFFFF`, 32 × 16 KB | none [C code] |
| DSP ROM DAT CAMERA=>SD | `0x104D0AEA` | `KB492DSP.BIN` | 10,485,760 | **main flash `0x10000000–0x109FFFFF` as it is now**, both chips, parameter sectors included | none [C code] |

- **`KB492DSP.BIN` covers exactly the DSP part of the update image** (the first 10 MB of the 10.5 MB `FWDC206B.BIN`, decrypted).
  - In the sim it equals `kx103_main.bin` except the 8 KB blocks at `0x10002000`, `0x10004000`, `0x10006000` (parameter sectors 1–3) and `0x10034000–0x1003FFFF` (the sector 10 rewrite).
  - Sectors 1 and 3 match the camera's flash at the time of the dump. Sector 2 is saved again at power-off.
  - So **Gate 1 must mask `0x10002000–0x1000FFFF` and `0x10030000–0x1003FFFF`**, and should expect per-camera data in `0x10040000–0x100EFFFF`. That area is non-empty in the update image too; whether the updater rewrites it is the Gate 1 question.
- **Body-CPU protocol** (DSP side read from code; checked by running it against the new model):
  - `80 00` opens and `81 00` closes the transfer. Each waits (`0x10387D14`) for a CPU-initiated acknowledgement frame with the same command and no data (`80 00` / `81 00`; table `0x105DD7C2`). Without the `81` acknowledgement the debug task hangs and the menu never comes back.
  - `F3 01 SEL` asks where the adjustment block is. The answer comes **in the same frame**: the body's length byte 6 makes the DSP clock 8 bytes, giving address (u32 BE) and length (u16 BE). A CPU-initiated F3 answer arrives too late, and the DSP then writes an empty `KB492CPU.ADJ`. CPU ADJ needs length 0x4000.
  - `60 06 ADDR LEN` reads body memory 64 bytes at a time, also in-frame: the reply is `60 46`, the 6-byte header echoed, then the data (`0x10385B52`; data from index 6).
  - The body's real F3 handler (`0xC8432`) answers `*(0x342DC)` / a length from `0xC90DC` only when `0x342D7 == 3`, else 0/0. **On a real camera `KB492CPU.ADJ` may come out empty (0 bytes)** if the body is not in that mode [L]; that is harmless.
- **[C code] None of these five items writes flash or EEPROM.** Their code only calls the sector-read API, file writes, and the body read commands `80/F3/60/81`. The sim logged no flash command cycle during any of them.
- **But the procedure as a whole writes flash**: debug-on and debug-off (§1), and OK on Menu 1 (§2).
- Real-camera timing is unknown. In the sim, CPU ROM takes 8448 link transactions (~500M steps, ~7 s emulated); the body link speed on the camera is not known [G]. **Do not press keys while the screen is blank.**
- **Sim model limits:**
  - The F3 address `0xF8000` is a guess.
  - The body image `kx103_bodycpu.bin` has an erased adjustment block, so the sim's `KB492CPU.ADJ` is mostly FF.
  - With `-DbodyCpu=emulated` the menus can't be navigated: the emulated body sends `41` only when its own switches change, so the DSP never samples the 4-way pad.

## 4. The dangerous items (from the code; one test run in a throwaway state)

- **Create Recovery Firmware** (`CRE_RECOVERY_FW`, MODSET only; not in any menu):
  - Executor block `0x104C98D6`; worker object `0xC0057544` (`0x1044DB84`, `0x1044DBF0`, state table `0x105EFC8C`).
  - It reads **`C:\KB492`**, a file with no extension (format `%s:\KB%03d` at `0x105EFCEC`).
  - **It writes that file raw to the SD card from sector 0** (over the partition table and FAT), then reads it back and compares (`(VerifyError)`).
  - **It does not write the camera's flash.** [C sim, throwaway card and flash: `KB492` = the Stage 1 `KB492DSP.BIN`; result "Complete"; card bytes 0–10 MB = the file; no flash command at all; the card's FAT is gone.] With no file: "Error (FileNotFound)" [C sim].
  - So it **makes a raw recovery card from a DSP flash dump.** That strongly suggests a boot-ROM path that boots or reflashes from a raw SD card [L]. How it is triggered (key combination at power-on? the boot block at `0x100F0000`?) is not traced. **This is the most interesting lead for "a way back" and should go to the disassembly session.** It also means the plan's warning was right ("don't run it"), but for a different reason: it destroys the card's contents, not the camera's flash.
- **DSP ADJ DAT SD=>CAMERA** (`0x104D30EC`, `DSP_ADJ_DAT_WRITE`): reads `KB492.ADJ` (0xC2000) and writes it with the sector-write API `0x1036E3F0` into sector 3 and `0x10030000–0x100EFFFF` [C code]. This is the exact inverse of the backup: **the way to restore calibration from the Stage 1 backup.**
- **CPU ADJ DAT SD=>CAMERA** (`0x104D0D12`): reads `KB492CPU.ADJ` and writes 16 KB to the body over the link (`0x104D19AE`, `0x104D2152`, `0x104D21A0`; `80`/`81` around it) [C code]. Writes the body CPU's flash.
- **DSP USR DAT SD=>CAMERA** (`0x104D33E8`, MODSET only): `KB492.USR` → sector 2 (user settings) [C code]. Its reader twin `0x104D332A` writes `KB492.USR`.
- **USR DAT CLEAR** (Menu 1 / flag 3 → `0x104CF2BA`): resets the debug, mode and region parameters through the setters `0x1036FC86…0x1036FD62`, then the record saves `0x10377450`/`0x10378924` and a body command `0x10386714` [C code]. It clears settings and writes flash.
- **REGION CODE** (Menu 1 LEFT/RIGHT, or `REGION_CODE n`): changes the region (languages and video system) and saves [L].
- **LENS ROM DAT SD=>CAMERA / LENS ROM EDIT R/W / LENS CPU FWUP**: write the attached lens's EEPROM (`LENSEEP.LNS`, backup `BACKUP.LNS`) or firmware (`LENSCPU.bin`) [L, from strings]. Take the lens off before Stage 1.
- `CPU_ADJ_FLG_CLEAR`, `ICCD_PINT_OFF_CLEAR`, `COLOR_PINT_COR_CLEAR` (MODSET): clear calibration flags or offsets and save [L].

## 5. `[DEBUG_MODE DIS]` and MENU at power-on

- **[C sim]** The 1-debug-off card is read at the same point. It rewrites sector 3 (flag record → `A55A5AA5 FFFFFFFF`) and sector 10 again. The screen stays blank and a key changes nothing, so power off.
- **[C code+sim] MENU held at power-on:**
  - `0x1049F2FA` asks the version service (`0x104A374A`) for **request 7 when debug mode is on** (`0x104A551A` = debug flag through `0x1036FC9E`), and **request 2 otherwise**.
  - The sim saw 7 after debug-on and 2 again after debug-off.
  - Request 2 is the customer screen ("Ver.1.03" + PROGRAM UPDATE). That request 7 is the long `VER:x.xx.xx.xx` screen comes from the K-r manual [L].
  - The sim does not draw either screen (the request times out after 5 s and the P-mode guide appears), so the short "Ver.1.03" text itself is not verified [G].
- **After debug-off, the flash is not back to its pre-Stage-1 state:** the flag record stays "written" with value `FFFFFFFF`, which reads as off; sector 2 holds a few bytes saved at the debug-on boot (`0x10004055…`, `0x100044C2`), and sector 10's tail is `00` instead of `FF`. This is harmless [L], but a byte-for-byte comparison of parameter sectors with a pre-Stage-1 state will not match.

## 6. Corrections to Stage 1 of `kx-flash-recovery-plan.md` (proposed text; plan not edited)

1. **Title and the "What the firmware tells us" bullet:**
   - Old: "Stage 1: read-only backup (nothing in the camera's flash is written)".
   - New: "**Stage 1: backup.** The backups themselves only read, but switching debug mode on and off writes the camera's flash twice: parameter sectors 2 and 3 and the 64 KB sector at 0x10030000, the same routine the camera uses to save settings. Use the AC adapter or fresh batteries, and don't open the battery door while the card is being read (about 3 s after power-on)."
2. **Step 1:**
   - Replace "turn the camera on **with the card door open**; the access lamp blinks for about 3 s" with: "Take the lens off. Insert card `1-debug-on`, close the door, and turn the camera on normally. Wait 5 s: the screen stays blank or shows a plain background; nothing else is expected."
   - Replace the MENU + power-on fallback with: "**Then press OK once.** Development Menu 1 should appear (DEBUG MODE <EN> on the first row). If it doesn't within 5 s, power off and tell me."
3. **New warnings for step 2:**
   - "Don't press LEFT or RIGHT anywhere in Development Menu 1, and don't press OK on Menu 1: it saves the row values to flash."
   - "Each `SD=>CAMERA` item is directly below its `CAMERA=>SD` twin. Count the DOWN presses and read the highlighted row before pressing OK."
4. **Step 2, exact sequence:**
   - Turn the rear e-dial one click to reach **Development Menu2** (if Menu5 appears, turn two clicks back).
   - Press DOWN 5 times: cursor on `DSP ADJ DAT CAMERA=>SD` (row 6 of 7; the last row is SD=>CAMERA). Press OK.
   - Wait for "COMPLETE..." and for the menu to come back.
   - One e-dial click to **Development Menu3**: the cursor is on `CPU ADJ DAT CAMERA=>SD`. Press OK. Wait.
   - DOWN twice (`CAMERA  LOG CAMERA=>SD`), OK, wait.
   - DOWN (`CPU ROM DAT`), OK, wait; this one takes longest.
   - DOWN (`DSP ROM DAT`), OK, wait.
   - Never press anything while the screen is blank. If "ERROR..." appears, note which item and go on.
   - Then power off.
5. **File names:** the DSP calibration file is `KB492.ADJ` (not `KB492DSP.ADJ`). The full set is `KB492.ADJ` (776 KB), `KB492CPU.ADJ` (16 KB; may be 0 bytes, which is OK), `KB492CAM.LOG` (8 KB), `KB492CPU.BIN` (512 KB), `KB492DSP.BIN` (10 MB). There is no `.CSV` from these menu items (the CSV files come from the MODSET keywords `CPU_ADJ_CSV_WRITE`/`CPU_TST_CSV_WRITE`).
6. **Step 3:** add "anything on Menu 1, USR DAT CLEAR, REGION CODE, LENS ROM…, LENS CPU FWUP" to the never-select list. Correct the reason for Create Recovery Firmware: it is not in the menus at all. It is only the MODSET keyword `CRE_RECOVERY_FW`, which writes `C:\KB492` raw over the card (not the camera flash). Don't put that keyword on a card for now.
7. **Step 5:**
   - Replace "using the same procedure" with "power on normally with card `1-debug-off`, wait 5 s (blank screen), power off".
   - Replace "MENU + power-on should show the short `Ver.1.03` again" with "then, with no card, MENU + power-on should show the normal version / PROGRAM UPDATE screen (the firmware's request switches from 7 back to 2; the exact debug-mode screen is unknown)".
8. **Gate 1:**
   - Compare `KB492DSP.BIN` with the decrypted update image while **masking `0x10002000–0x1000FFFF` and `0x10030000–0x1003FFFF`**: debug-on rewrote these, so they cannot match.
   - Add: "`KB492.ADJ` = sector 3 + `0x10030000–0x100EFFFF`; together with `KB492DSP.BIN` this is the calibration backup, and `DSP ADJ DAT SD=>CAMERA` is the matching restore."
9. **"What the firmware tells us" → "Create Recovery Firmware is not a backup":** replace with "Create Recovery Firmware turns a 10 MB DSP flash dump named `KB492` into a raw SD card (written from sector 0, verified). It doesn't write the camera's flash. It points to a raw-SD boot or recovery path in the boot ROM that nobody has found yet; worth tracing before Stage 3."

## Simulator changes (deliverables, against base/r10)

| File | Change |
|---|---|
| `KxFlash.java` (+ 1-line hook in `KxBoot` Watcher) | Erase/program outside page `0x1000` is completed at the RAM routine PCs `0xC0000840` (erase confirm) and `0xC000085C` (program word). Before, the confirm or data cycle landed in the sink, the command state stuck at "program", and 6000 unlock writes were mis-programmed into sector 0. `-DflashHi=false` restores the old behaviour. Writes there are logged and dumped to `OUT/flash_sector_N_ADDR.bin` (never persisted to `-Dflash`). |
| `KxBodyDebug.java` (new; installed in `KxBoot` after `KxRelease`) + `KxDevices.BodyCpu.inFrame` hook | Body side of the debug transfers: in-frame `F3` and `60` answers from the body image (`-DbodyRom`, `-DbodyAdj`), `80`/`81` acknowledgements. Answers take priority over queued CPU messages (a queued `41` in a `60` frame broke the transfer). `-DbodyDebug=false`, `-DbodyDbgAdjAddr`, `-DbodyDbgAdjLen`. |
| `KxScenario.java` | Target `dev` = the Development Menu / MODSET buffer `0xCF4EFC00`. |
| `stage1/` | `stage1_on.scn`, `stage1_off.scn`, `stage1_menuboot.scn`, `stage1.sh` (driver; uses `sim.sh` and `fatcard.py` from the agent folder, so adapt the paths when merging), `check.py`, `fatcard.py` (FAT32 put/get/ls/rm for card images). |

Merged into `~/pentax-kx-hacks/sim` 2026-11-06 as `scenarios/debugmode-suite.sh` (files in `scenarios/debugmode/`, `fatcard.py` in `~/pentax-kx-hacks/tools/`), and part of `run-all.sh`. Checked before the merge: `stage1.sh` passes (21 expects + 11 checks). `boot_initial_setting`, `language_menu` and `boot_hold_menu` from `base/r10/scenarios` still pass with these changes. `run-all.sh` was not run.

## Open

- The real body's F3 answer (address of its adjustment block) and the link speed on the camera.
- What request 7 (debug) shows on the camera. The sim's version service never answers.
- How the camera uses a Create-Recovery card: **answered by the fwupdate agent (2026-11-06)**. The boot block's SD loader `0x100F0BE8` reads the card raw from LBA 0 (10 MB, model word 0x1EC, A55A5AA5 table) when GPIO 0x5A3.6 is low and MENU is held at power-on. The simulator rehearsal of that recovery was proposed to the film-sim session.
- The LCD composite for the debug screens (resizer configuration).
- The menu with `-DbodyCpu=emulated` (the body would need to send `41` when the DSP-side pad keys change).
