# K-x flash and recovery test plan (before flashing film-sim v1)

**Goal:** have a backup and a known way back before the camera ever runs modified firmware. Every stage ends at a gate: stop and send me what you saw before going on. Nothing here has been run on a camera yet.

Revised 2026-11-06 with what the simulator showed: Pentax's updater and the debug-menu backups were both run end to end in it (notes `kx-fwupdate.md` and `kx-debugmode.md`).
- The backup stage writes flash, but only the way saving settings does.
- The stock-over-stock test is dropped.
- The mod no longer renames the menu strings, so it changes 3 flash sectors instead of 4.

Card contents are ready in `xpan/cards/`. Each folder is one card's root:

| Folder | Contents | Used in |
|---|---|---|
| `1-debug-on/` | `MODSET.492` = `[DEBUG_MODE EN]` `[OPEN_DEBUG_MENU]` | Stage 1 |
| `1-debug-off/` | `MODSET.492` = `[DEBUG_MODE DIS]` | end of Stage 1 |
| `2-stock-1.03/` | Pentax's `FWDC206B.BIN` (SHA-1 `4a0bc0e1…541d`) | Stage 3 (the way back) |
| `3-filmsim-v1/` | mod `FWDC206B.BIN` (SHA-1 `8eb89d4b…f00d`) | Stage 2 |

**Each time:**
- Format the card in the camera first, then copy the **one** folder's files to its root.
- Never put a firmware file and a `MODSET.492` on the same card.
- Power: the K-AC84 AC adapter, or fresh lithium AAs with a **green** battery indicator. Don't open the battery door while the camera is reading a card or updating. A power cut during an update is the one failure we can't reliably undo (Pentax's README says the same).
- **Take the lens off** for Stage 1. Some debug-menu items write the lens's memory.

## What we know (static analysis plus the simulator, 2026-11-06)

**The customer updater** (MENU held at power-on, "PROGRAM UPDATE", file `FWDC206B.BIN`):
- **It has no version check.** The "version check" only puts CURRENT/UPDATE VERSION on the screen. 1.03 over 1.03 is accepted, and "UPDATE FILE VERSION IS OLD" can't happen.
- **Checks, all before anything is written:** file size, battery, card read ("UPDATE FILE IS DAMAGED"), marker words and checksum ("FIRMWARE DATA ERROR"), the body CPU answering, then your YES. NO or the main switch at the prompt ends it with nothing written.
- **Phase 1/2 rewrites the whole body-CPU flash (512 KB) every time**, even when it's unchanged. The body CPU's adjustment block (`0xF8000–0xFBFFF`) is probably kept. A power cut in phase 1 is probably the most dangerous moment of any update: the body CPU powers the rest of the camera, and its own updater is being rewritten.
- **Phase 2/2 compares each main-flash sector with the file and rewrites only the ones that differ.**
  - It never touches parameter sectors 1–3 (calibration, your settings, module records) or `0x10030000–0x100EFFFF` (more calibration).
  - Stock 1.03 over stock rewrites nothing.
  - The film-sim mod rewrites 3 × 64 KB sectors: `0x10540000` (the constructor hook, in live code), `0x10650000` (the mod's code and tables, empty before) and `0x107F0000` (the checksum word).
  - Stock over the mod rewrites the same 3 sectors back.
- **Power cut in phase 2** (simulated at five points of the mod update): it's fatal only while `0x10540000` is half-written. The camera then runs into erased code before the update screen. A cut in any other sector boots or reaches the update screen, and the normal MENU + card update repairs it. Real erase/program time for one sector is probably well under a second.
- **The updater lives in the firmware it rewrites.** The mod doesn't touch boot or the updater, and its code only runs when Cross Processing builds its object, which doesn't happen during boot.

**The debug menu** (`MODSET.492`):
- **Debug mode on and off each write flash:** parameter sectors 2 and 3 and the 64 KB sector at `0x10030000`. This is the same routine the camera uses to save settings, so the risk is about that of a normal settings save.
- **The five `CAMERA=>SD` items only read.** No flash or EEPROM writes were seen in the simulator, and none appear in their code.
- **Each `SD=>CAMERA` item sits directly below its `CAMERA=>SD` twin.** One DOWN too many is the main risk of Stage 1.
- **`DSP ADJ DAT SD=>CAMERA` is the matching restore for the calibration backup.** It writes `KB492.ADJ` back into sector 3 and `0x10030000–0x100EFFFF`. Keep it in mind; don't use it unless something lost its calibration.
- **"Create Recovery Firmware"** isn't in the menus; it's only a `MODSET.492` keyword. It writes a 10 MB DSP flash dump named `KB492` raw over the SD card from sector 0, destroying the card's file system. It doesn't write the camera.

**A way back after a bad phase-2 cut (works in the simulator, 2026-11-11, `kx-sd-recovery.md`):** the boot block has a raw-SD loader (`0x100F0BE8`). It runs before the main firmware if a strap line (GPIO `0x5A3.6`) is low and MENU is held at power-on. It reads a raw 10 MB image from an **SDSC (≤ 2 GB) card**, checks it, waits for the card to be removed, then rewrites every differing DSP-flash sector except calibration, camera log and module records. In the simulator it fully restored the flash bricked by a cut in `0x10540000`. **What pulls `0x5A3.6` low on a real K-x is still unknown** (best guess: SD card cover open, as in the K-r service manual). Until that is known, treat the cut window as a brick. The updater never rewrites the boot block for this mod. The loader can't help with a phase-1 (body CPU) cut.

## Stage 0: prepare (5 min)

1. Photograph or note your settings. Neither the update nor the backups should lose them, but just in case.
2. **Set Cross Processing to Off.**
3. Check the firmware version: no card, hold MENU, power on. It must say **Ver.1.03**. If it shows something else, stop and tell me.

## Stage 1: backup

The backups themselves only read. Switching debug mode on and off writes flash twice (see above), so use full power.

1. **Lens off.** Insert card `1-debug-on`, close the door, and turn the camera on **while holding Av/+/-** (real K-x 1.03, 2026-11-14: without it the file is ignored; the simulator doesn't model this). Wait 5 s: the screen stays blank or shows a plain coloured background. That is expected.
2. **Press OK once.** Development Menu 1 should appear, with DEBUG MODE <EN> on the first row. If it doesn't within 5 s, power off and tell me.
   - **Don't press LEFT or RIGHT anywhere in Menu 1, and don't press OK on Menu 1 again**: OK there saves the row values to flash.
3. **Run the five backups.** Before each OK, read the highlighted row and check it ends in `CAMERA=>SD`. **Never press anything while the screen is blank.** After each OK the screen goes blank during the copy, shows "COMPLETE..." (or "ERROR...") for a second, and the menu comes back with the cursor where it was. If "ERROR..." appears, note which item and go on.
   1. Turn the rear e-dial one click to **Development Menu2**. If Menu5 appears, turn two clicks the other way.
   2. DOWN ×5 → `DSP ADJ DAT CAMERA=>SD` (row 6 of 7; the last row is its SD=>CAMERA twin). OK, wait.
   3. One e-dial click to **Development Menu3**; the cursor is on `CPU ADJ DAT CAMERA=>SD`. OK, wait.
   4. DOWN ×2 → `CAMERA  LOG CAMERA=>SD`. OK, wait.
   5. DOWN → `CPU ROM DAT CAMERA=>SD`. OK, wait. This one takes longest.
   6. DOWN → `DSP ROM DAT CAMERA=>SD`. OK, wait.
   7. Power off.
4. **Never select:** anything with `SD=>CAMERA`, anything on Menu 1 (DEBUG MODE, USR DAT CLEAR, REGION CODE, …), `LENS ROM …` or `LENS CPU FWUP`.
5. Copy these files from the card to `xpan/backup/2026-11-xx/` on the Mac:

   | File | Size | What |
   |---|---|---|
   | `KB492.ADJ` | 776 KB | main-flash calibration (sector 3 + `0x10030000–0x100EFFFF`) |
   | `KB492CPU.ADJ` | 16 KB, or 0 bytes (that's fine) | body-CPU adjustment block |
   | `KB492CAM.LOG` | 8 KB | camera log (parameter sector 1) |
   | `KB492CPU.BIN` | 512 KB | the body-CPU flash |
   | `KB492DSP.BIN` | 10 MB | **the whole main flash. The important one.** |

6. **Disable debug mode:** card `1-debug-off`, power on normally, wait 5 s (blank screen), power off.
7. With no card, MENU + power-on should show the normal version / PROGRAM UPDATE screen again. Tell me what it shows; the debug-mode version screen hasn't been seen.

After debug-off, a few bytes of the parameter sectors stay different from before Stage 1 (the debug flag record reads "off" rather than "never written"). That's harmless.

**Gate 1 (me):**
- Compare `KB492DSP.BIN` with the decrypted update image, masking `0x10002000–0x1000FFFF` and `0x10030000–0x1003FFFF` (debug-on rewrote those). Everything else in `0x10000000–0x1002FFFF` and `0x10100000–0x109FFFFF` should match byte for byte.
- `0x10650000–0x107FFFEF` must be erased (FF). If the camera keeps anything there, I move the mod before Stage 2.
- Look at `0x10040000–0x100EFFFF` (per-camera calibration).
- Compare `KB492CPU.BIN` with the body section of the update file, outside `0xF8000–0xFBFFF`.

After Gate 1, your calibration and the full flash are backed up on the Mac.

## (Dropped) Stock over stock

The old Stage 2 flashed stock 1.03 over itself to prove the updater accepts the same version. The simulator answered that from the code: there is no version check, and phase 2 would rewrite nothing. Phase 1 would still rewrite the whole body-CPU flash for nothing, which is the riskiest part of any update, so it's not worth doing.

## Stage 2: flash film-sim v1

1. Cross Processing is still **Off**. Card `3-filmsim-v1`, door closed, full power. Hold MENU, power on.
2. Wait for NOW LOADING → PROGRAM UPDATE. It shows CURRENT 1.03 / UPDATE 1.03; that's expected. Choose YES, OK.
3. Expect two phases, UPDATING PHASE 1/2 and 2/2, then COMPLETE; the simulator doesn't give real timings. **Don't touch anything until COMPLETE.** Phase 2's critical moment is short: it rewrites 3 sectors.
4. Outcomes:
   - **COMPLETE:** power off. Check that MENU + power-on shows Ver.1.03, and that the camera shoots normally.
   - **Any error message:** nothing was written if it appeared before you chose YES. Don't retry; tell me the exact text.
5. Then Rec menu tab 2 → Cross Processing. The list shows icons Off / Random / 1 / 2 / 3; 1 = Slide, 2 = Chrome, 3 = Negative. Elsewhere the presets are still called "Preset 1/2/3".
   - Already verified in the simulator (2026-11-06): the updater writes exactly the mod image and keeps the parameter sectors; the camera then boots it, and a real capture with each preset calls the mod and gives its look. Off is byte-identical to stock.
6. Shoot the same scene with Off, Slide, Chrome, Negative and Random, as JPEG+RAW, and copy them to the Mac. They're for tuning `looks.py`.
7. **If anything misbehaves** (hang, reboot, wrong colours): turn Cross Processing off if the camera lets you, and go to Stage 3. The update screen comes up before any of the mod's code runs.

## Stage 3: the way back (when you want it)

Flash card `2-stock-1.03` over the mod, the same way as Stage 2. Phase 2 rewrites the same 3 sectors back to stock; your settings and calibration stay. The simulator ran exactly this.

Every update rewrites the body-CPU flash once, so don't run this as a drill. Use it when you want stock back, or before flashing a new version of the mod if the new one fails.

## Not covered by this plan

- **A power cut during phase 1, or during the `0x10540000` sector in phase 2:** treat it as a brick, as with an official update. The boot-ROM SD loader above may turn out to be a way back; it isn't proven.
- **Restoring calibration** (`DSP ADJ DAT SD=>CAMERA` with `KB492.ADJ`) is only for damage we haven't seen. Ask me first.
- **Hardware recovery:** none is known for the K-x. If you'd like a zero-risk test body, a second, used K-x is cheap and removes the question entirely.
