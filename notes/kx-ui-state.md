# K-x simulator: settings persistence and the normal UI (agent "ui", 2026-11-06)

[C] = confirmed (ran it in the simulator, or read the code). [G] = guess.

Deliverables are in `~/pentax-kx-hacks/agents/ui/` (nothing in `~/pentax-kx-hacks/sim/` was touched):

| Path | What |
|---|---|
| `src/KxFlash.java` | New: NOR flash command set + file-backed parameter sectors |
| `diffs/KxBoot.diff`, `diffs/KxDevices.diff` | Hook diffs against the current `~/pentax-kx-hacks/sim/src` (00:06 / 00:17 versions) |
| `diffs/*.vs-r2.diff`, `full/*.java` | The same against `base/r2` (these also contain the display agent's KxGfx hook), and the full files |
| `state/eeprom_configured.bin` | **Configured camera**: 64 KB image of flash `0x10000000-0x1000FFFF`, after Initial Setting + Date Adjustment + power-off |
| `state/eeprom_configured_natural.bin` | The same with Image Tone changed to Natural (persistence test) |
| `state/boot399_configured.kxs` | Save-state of a configured boot at step 399M (status screen up, idle) |
| `scenarios/*.scn` | `configure.scn` (factory flash → configured), `configured_tour.scn`, `tonesave.scn`, `tonecheck.scn`, `gap.scn` |
| `shots/` | Screenshots (`status_screen.png`, `info_control_panel.png`, `main_menu.png`, `custom_image.png`, `image_tone_*.png`, `tour_montage.png`, setup `c*.png`, sweeps) |
| `tools/gen.py` | Old r1 helper: key list → cpu-msgs `at` lines + `-Dkeys` (superseded by scenarios) |

## 1. Where the settings live: the main NOR flash, not an SPI EEPROM [C]

- **Serial ports 1 and 3 are not EEPROMs.** Both use the same SPI driver (`0x105392F4…0x10539382`) and are write-only:
  - Port 1: thirteen 4-byte transactions (`00 01 01 00`, `E0 00 00 86`, …) and one 4132-byte burst (`F0 03 33 03 …`, mostly `00 C0` words). Looks like register writes plus a microcode/sequencer download, probably the sensor timing generator or AFE [G].
  - Port 3: 37 three-byte writes `02 aa dd` (register `aa` = `dd`) [C]; device unknown [G: audio codec or LCD driver].
  - No read command, no reply used: the dummy SPI replies don't matter.
- **The body CPU is not the store either.** The "EEPROM DUMP" debug label (`0x105E7368`) prints the body's Bvd message, and the CPU_ADJ/DSP_ADJ/USR_DAT debug commands copy flash sectors to/from SD.
- **Flash driver:**
  - Sector table: starts at `0x105D8848`, sizes in words at `0x105D8A68`, 0x87 sectors. Sectors 0-7 are 8 KB at `0x10000000-0x1000FFFF`, the rest 64 KB.
  - Sector API: read `0x1036E37E`, compare+write `0x1036E3F0`/`0x1036E4FC`/`0x1036E648`, staging buffer `0xC0034504`.
  - The program/erase code runs from RAM `0xC0000784…` (copied from ROM `0x100F24E8` by `0x100F2488`). It is a standard AMD/Spansion 16-bit command set:
    - unlock `AA@0xAAA`, `55@0x554`;
    - erase `80 AA 55 30@sector`, then poll for `FFFF`;
    - program `A0` + word;
    - DQ7 polling with a DQ5 time-out;
    - reset `F0`, autoselect `90`, CFI `98@0xAA`.
- **What the old simulator did:** flash was plain RAM. A command cycle overwrote `0x10000AAA`/`0x10000554`, and erase polling failed. It never mattered, because nothing ever triggered a save.

### Parameter sectors (read at boot by `0x10376B84 → 0x10377316`) [C]

| Sector | Address | Content |
|---|---|---|
| 1 | `0x10002000` | 0x90 bytes, `A55A5AA5` at +0 and +0x8C (checked by `0x104DFC40`). RAM image `0xC006358C` |
| 2 | `0x10004000` | **User settings**, 0x121C bytes, `A55A5AA5` header at +0 and trailer at +0x1218 (`0x103745A6`). Loaded into RAM at `0xC0055524` (`0x10375B72`); the save source is `0xC00542FC` (0x90E words) |
| 3 | `0x10006000` | 59 records of 0x20 bytes. Each module checks its record's first word, and all are `FFFFFFFF` in the update image. Not written in any run here |
| 0, 4-6 | | Firmware (header, vector table at `0x10001C00`, .data source `0x1000A000…`). Never persisted |
| 7 | `0x1000E000` | Erased, unused |

### Blank versus valid contents

- **Factory/update image [C]:**
  - Sector 2 has a valid header and trailer, but its flag words +0x08…+0x1F are `FFFFFFFF`, and its setting tables (+0x170…) are zero.
  - Result: first boot. The LCD stays black, and MENU opens Initial Setting.
- **Erased sector 2** (`-DflashErase=2`, or 1,2,3) behaves exactly like the factory image (same CRCs) [C].
- **After setup and power-off:**
  - Flags +0x08…+0x1F become `A55A5AA5`.
  - The tables are filled with defaults (946 bytes change).
  - +0x08 is the **clock-set flag** [C]: setter `0x10378AA8` → `0x10374626`, test `0x10374850`.
  - Which of the other five flags gates Initial Setting is not traced [G].

### When the firmware writes the flash: power-off only [C]

- **Path:** body CPU command **`70`** (data `00`). The body sends it at power-off (`0x8D95C` → `0xC77E0`, the 0x70 send wrapper).
  - The DSP posts event `0xB0001` → `0x1048B860` → sysctl event `0xD0001` → power-off request `0x1049F5D0`.
  - `0x1036E4FC` then writes sector 2 and sector 1.
  - The DSP sends `02 02 20 00` / `02 02 00 00` around each sector (link busy) and finishes with `70 05 00 00 00 00 00`.
  - A sector with unchanged contents is compared and skipped.
- **Battery path:** a Battery frame `45 12 11 00…` (level 1) gives "Battery depleted" and the same save, via `0x1037DB34` → event `0x1020002` → `0x1049F5D0(2)`.
- **Things that do NOT save:**
  - leaving a menu, or completing Initial Setting / Date Adjustment;
  - main switch off in `41` (b0.2 = 0): this only changes the DSP state byte to `0E` (`0x103C873E` from the shooting handler);
  - State codes 0/1/2/6;
  - PowerOn `58` frames after boot;
  - 70 s of idle (auto power-off is not done by the DSP in 71 s emulated) [C].

## 2. `KxFlash` (new class) [C]

- **Install:** `KxFlash.install(mem)` right after `aliasSdram()` (one-line hook in KxBoot). `-DnoFlash=true` turns it off.
- **Store handling:**
  - CPU stores to `0x10000000-0x109FFFFF` go to a sink page: the `writableMemory` entries are re-pointed, so the ROM image can't be corrupted.
  - The listener covers page `0x1000` only (`KxFastMem.Paged`). It decodes the command cycles and erases or programs the real (readable) pages.
  - Programming only clears bits, as on real NOR.
  - Operations complete instantly.
  - Autoselect and CFI reads are answered. The IDs `0001/227E/2210/2200` are [G]; no ID check was seen.
- **Snapshots:** it implements `KxState.Saveable` (the command state). The sector bytes travel with the memory pages. A save-state taken with it resumes with identical CRCs [C].
- **Options:**

  | Option | Effect |
  |---|---|
  | `-Dflash=FILE` | 64 KB image of `0x10000000-0x1000FFFF`. Loaded at start if it exists; only the persisted sectors are overlaid. Written back at exit if anything was programmed. A missing file means factory sectors from the firmware |
  | `-DflashOut=FILE` | Write to this file instead, which keeps a reference image clean (recommended: always pass a copy, or `-DflashOut`) |
  | `-DflashSectors=1,2,3,7` | Which sectors are loaded and saved (default `1,2,3,7`) |
  | `-DflashErase=2,…` | Erase sectors at start (blank-flash test) |
  | `-DflashLog=false` | No per-operation log lines |

- **Log:** `FLASH erase sector N`, `FLASH first program in sector N`, `FLASH saved …` / `FLASH nothing programmed`.

## 3. Two more fixes needed for a configured camera (in `KxDevices`) [C]

1. **I²C master receive was off by one.**
   - `FrI2c.address()` pre-loaded the first data byte, so the firmware's first IDAR read already returned the second register.
   - For the RTC (`S64 E0 S65` + 16 reads, buffer = regs E, F, 0…6) the firmware saw "control 2" = the seconds byte. The clock-get `0x10375FC4` therefore failed (status 3).
   - Effects: blank date fields, the date reset to 2009-01-01, and **Date Adjustment shown at every power-on**, even with a configured flash.
   - Fix: the byte is read when INT is cleared. `-Di2cPrefetch=true` restores the old behaviour.
2. **RTC control 2 (`reg F`) now starts at `0x20`** (/XST = 1: oscillator ran, time valid). Before, it was 0, which the firmware also rejects (bit 5 clear = error 3; bit 4 set = error 2).
   - `-DrtcValid=false` gives a factory-fresh clock.
   - The firmware itself writes `E=20 F=20` when Date Adjustment completes.

- **Regression:** `boot_initial_setting.scn` and `language_menu.scn` still pass with the new expected CRCs (EDB5E435 …), also with the old I²C behaviour.
- The rectangle fill/copy engine at `0x40060100` that I also found is the display agent's `KxGfx`; my own model was dropped in its favour. The jobs and CRCs were identical.

## 4. The normal idle screen [C]

- **Black idle = unconfigured camera.**
  - With the factory flash the DSP draws nothing after boot; it waits for MENU → Initial Setting.
  - No sensor or eye-start input is involved (the K-x has no eye sensor).
- **Configured camera** (`-Dflash=eeprom_configured.bin`):
  1. At power-on the mode guide shows ("P / Program Automatic Exposure", about 110M–300M).
  2. Then the **status screen** follows on its own (`shots/status_screen.png`, CRC lcd `5E1B54CF` at 400M): P, ISO AUTO, AWB, EV scale, JPEG 12M ★★★, `[----]` = no card.
- **INFO** opens the **control panel** (`info_control_panel.png`, `39280468`: Custom Image Bright, 15 tiles).
- **INFO again** shows "No card in the camera" [C]; why INFO leads there is not analysed [G].
- **MENU** opens the main menu, tab 1 with the cursor on the tab (`main_menu.png`, `A8E62134`). DOWN puts the bar on Custom Image (`54BEC388`).
- **Image Tone:**
  - RIGHT enters Custom Image (`custom_image.png`, `F7446B4D`). RIGHT again opens the tone row (`02AA2F4A`).
  - Each further RIGHT steps one tone: Natural `CF67AF05` → Portrait `B5E3A0A8` → Landscape `B5F093A0` → Vibrant `3AB1E2A6` → Muted `BB9A3371` → Monochrome `8EA1D2B1`.
  - OK closes the row, and a second OK commits.
- **Persistence check [C]:** tone → Natural, OK, OK, `70 00` power-off. Sector 2 is rewritten. After a fresh boot with that file, Custom Image shows Natural (`shots/tone_persistence_montage.png`).
- **Still visible gaps:**
  - The scene picture of the mode guide is missing (the real JPEG codec is not modelled).
  - **The digits of Date/Time on Date Adjustment are never drawn**, even in edit mode (empty boxes) [C]. The cause is unknown [G: a numeric font or graphic not decoded]. I therefore completed Date Adjustment without editing, so the firmware wrote its default 2009-01-01 00:00 to the RTC model. The simulator's RTC restarts from `-DrtcTime`/host time each run anyway; nothing RTC-related is persisted.

## 5. Recipes

Scenario form (r2 `KxInput`, default gap 10M). Raw form for an r1-style cpu-msgs file: `REL = 41 FF 10 FF 13 01 2E 40 E6 00 00`.

| Step | Scenario | Raw cpu-msgs / `-Dkeys` |
|---|---|---|
| MENU | `key MENU` | `at T: 41 FF 10 FF 12 01 2E 40 E6 00 00`, `at T+10M: REL` |
| INFO | `key INFO` | `at T: 41 FF 10 EF 13 01 2E 40 E6 00 00`, `at T+10M: REL` |
| Pad / OK | `key DOWN` (UP/LEFT/RIGHT/OK) | `-Dkeys=T:5A0:V:0,T+10M:5A0:1F:0` plus `at T+1M: REL` and `at T+11M: REL`. V = OK 1E, LEFT 1D, RIGHT 1B, DOWN 17, UP 0F |
| Power-off (saves flash) | `send 70 00` + `wait 60M` + a final `shot` | `at T: 70 00` |

Note: a scenario stops right after its last command, so a trailing `wait` needs a command after it.

**Sequences used:**
- **First setup** (`configure.scn`, factory flash, about 13 s on the Mac):
  1. MENU at 200M.
  2. DOWN ×3 → "Settings complete", OK.
  3. Date Adjustment: DOWN ×3, OK.
  4. `send 70 00`.
  - Produces `eeprom_configured.bin` (byte-identical over three runs and two save paths).
- **Configured tour** (`configured_tour.scn`): shot at 400M; INFO; INFO; MENU; DOWN; RIGHT; RIGHT; RIGHT ×6.
- **Change and keep a setting** (`tonesave.scn`): MENU, DOWN, RIGHT, RIGHT, RIGHT, OK, OK, then `send 70 00`.

**Command lines:**

```
cp ~/pentax-kx-hacks/agents/ui/state/eeprom_configured.bin /tmp/my.bin
java … -DcpuMsgs=$HOME/pentax-kx-hacks/sim/cpu-msgs.txt -Dflash=/tmp/my.bin -DrtcTime=2026-11-05T12:00:00 -Dscenario=… KxBoot fw 0 stubs
# or resume the configured boot:
java … -DloadState=~/pentax-kx-hacks/agents/ui/state/boot399_configured.kxs -Dflash=/tmp/my.bin -Dscenario=… KxBoot fw 400 stubs
```

The snapshot already contains the loaded settings. Pass `-Dflash` only if the run should save its power-off to a file. Note: with `-DloadState`, MSTEPS 0 stopped at once in my test, so give a number.

## 6. Key timing [C]

- Measured with `gap.scn`: Custom Image tone row, 5 RIGHT taps back to back, sweeping `-DinputGap` (the time between the press and the release, and between the release and the next press):

  | Gap | Taps taken |
  |---|---|
  | 1M, 2M | 1 of 5 |
  | 3M, 4M, 6M | 2 of 5 |
  | 7M | 4 of 5 |
  | 8M, 9M, 10M | 5 of 5 |

- **So the minimum is about 8M instructions per edge** (about 125 ms emulated at 64M instructions/s; one full tap is about 16M). The default 10M is safe.
- After a key, allow 20–40M before a screenshot. Screen changes (menu open, Custom Image) take up to about 40M.

## 7. Still open / guessed

- **Main switch:** how a real body announces main-switch-off to the DSP. The DSP saves on `70 00`. Whether the body sends `70` before cutting power on every switch-off, and with which data byte, is [L] from `0x8D95C`, not traced end to end.
- **Battery frame:** the DSP requests a Battery frame (`45 00` at about 295M), and our script never answers. Adding `after 45: 45 02 …` to cpu-msgs would be more realistic [G for the values].
- **Sector 2 layout:** meaning of the other five flag words and of the table area.
- **Unused paths:** sector 3 records and the "data blocks" are never written in these runs.
- **Missing digits:** the Date/Time digits on Date Adjustment, and the mode-guide picture.
- **Hardware IDs:** ports 1 and 3 device identity; flash autoselect IDs.

## Cross Processing setting (from the film-sim session, 2026-11-06)
- **Storage:** sector-2 byte +0x4C6 (flash-image offset 0x44C6) changes with the menu choice (Off = 0, Preset 1/2/3 = 2/3/4). **But CP is not kept across power-off:** after `70 00` and a reboot the menu shows OFF again, the K-x "Memory" default. So +0x4C6 is not the active setting (maybe the last preset chosen), and a capture from that saved state never runs 0x103C38BE/0x1054AE46. Set CP in the same session as the shot (film-sim session, 2026-11-06).
- **Side effect:** setting it through the menu also cleared +0x4C4 (04 → 00).
- **Menu display:** the CP option list in the menu shows icons (1/2/3). The "Preset N" strings at 0x1019BB52 belong to some other screen.
- **Release with a configured camera:** a half-press only starts capture preparation while the shooting screen or a dialog has the keys. On the status screen (key handler 0x1022346A), tap OK first, wait about 40M, then do SW-S and SW-R. From the review screen (0x10208030), a short half-press first, then OK. Current screen = `*(*(*(0x806553E4)) + 0x10C)`. KxRelease (shoot agent) does this automatically.
