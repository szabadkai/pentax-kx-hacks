# K-x simulator: running, scripting and patching (user guide)

This guide covers the firmware-development side of the simulator: the interactive window, scripted scenarios for regression tests, and running patched firmware. For how the simulator itself works, read `~/pentax-kx-hacks/sim/README.md`.

> **Merged.** Everything lives in `~/pentax-kx-hacks/sim/`: `src/`, `scenarios/`, `state/`, `scripts/`, and `~/pentax-kx-hacks/patches/`. Run from `~/pentax-kx-hacks/sim` (`JOPTS="…" ./run.sh MSTEPS`) or with the box runner `boxrun.sh`.

## 0. Firmware-development workflow (2026-11-06)

1. **Write a patch** (`~/pentax-kx-hacks/patches/NAME.patch`; see `kx-patching.md`). Or build C changes with the decomp/film-sim toolchain into a `kx_main.bin`.
2. **Build the image:** `python3 -I ~/pentax-kx-hacks/tools/kx_patch.py apply ~/pentax-kx-hacks/fw/kx103_main.bin /tmp/fw.bin NAME.patch`. This keeps the checksum and trailers valid.
3. **Look at it:** `JOPTS="-Dgui=true -Dfw=/tmp/fw.bin -Dflash=$HOME/pentax-kx-hacks/sim/state/eeprom_configured.bin -DflashOut=/tmp/flash.bin" ./run.sh 0`. That opens a configured camera at the status screen; drive it with the keyboard.
4. **Take a picture with it:** `scenarios/capture-test.sh /tmp/fw.bin`. It cold-boots with an SD card, releases the shutter, and the firmware writes `out/capture/IMGP0001.JPG`. The review screen is `out/capture/lcd_composite.png`.
5. **Check nothing else broke:** `scenarios/run-all.sh "-Dfw=firmware.bin"` (copy the image into the run folder with `-f` if needed), or run the stock suite before and after.
6. **Experiment fast with save-states:** `-DloadState=state/boot200_stock.kxs -DloadStateKeepRom=true -Dfw=/tmp/fw.bin`. `-Dfw` alone after `-DloadState` keeps the stock ROM.

Speed: about 40 MIPS on the Mac and 16 on the box; a cold boot to the first screen takes about 10 s.

## 1. Running

| What | Command |
|---|---|
| Interactive window | `./kxsim.sh 0 -Dgui=true` |
| The same through the existing runner (after the merge) | `cd ~/pentax-kx-hacks/sim && JOPTS="-Dgui=true" ./run.sh 0` |
| Regression scenario, local | `./kxsim.sh 700 -Dscenario=scenarios/language_menu.scn; echo $?` |
| Every scenario on the Linux box | `scenarios/run-box.sh` (or list `.scn` files to run only those) |
| Patched image | `./kxsim.sh 0 -Dgui=true -Dfw=/path/patched.bin` |
| Patch in memory only | `./kxsim.sh 0 -Dgui=true -DpatchFile=patches/example_version.patch` |

- **`MSTEPS`** is millions of instructions. **`0` means no limit**, which is what you want for the GUI.
  - About 40 MIPS on the Mac and 16 on the box (since the r2 speed merge).
  - Boot to the first screen (MENU at 200 M) takes about 7 s on the Mac.
- **`kxsim.sh` defaults:** the firmware is `~/pentax-kx-hacks/fw/kx103_main.bin`, with `~/pentax-kx-hacks/sim/cpu-msgs.txt`, `~/pentax-kx-hacks/sim/kx-stubs.txt`, and output in `./out-run`. Override them with `-Dfw`, `-DcpuMsgs`, `-Dstubs` and `-DoutDir`. Every other `-D` option from the README still works.
- **While a GUI or a scenario is active,** the "stuck in loop" stop is switched off. An idle camera loops, and the session or the script decides when the run ends.

## 2. The window (`-Dgui=true`)

- **The picture:** the live LCD composite, i.e. the same image as `lcd_composite.png`, built from the display-controller registers.
  - It refreshes every `-DguiRefresh` ms (default 100), at the next vsync.
  - The frame is composed on the emulator thread, and the GUI only draws the finished image. The emulator never waits for the GUI.
  - `-DguiScale=2` doubles the window size.
- **Status line:** instruction count, MIPS, emulated time, dial and held buttons, and the **LCD CRC** of the frame on screen, which you can paste straight into an `expect-crc lcd` line. The second line shows the last CPUCOM frame (`DSP->CPU | CPU->DSP`).

| Key | Camera | Key | Camera |
|---|---|---|---|
| arrows | 4-way pad | Enter | OK |
| M | MENU | I | INFO |
| P | playback | L | live view |
| G | green button | A | AF / AE-L |
| V | Av / exposure comp. | E, Delete, Backspace | flash pop-up / delete |
| space | half-press | Shift+space | full press (release) |
| 1 2 3 4 5 6 7 8 9 0 | dial AUTO, P, Sv, Tv, Av, M, SCN, Movie, Flash-off, Portrait | `[` `]` or `,` `.` | rear e-dial −1 / +1 |
| F5 (Pause) | pause / resume | F6 | run 10 M instructions, then pause |
| F2 | save LCD to `OUT/gui_shot_STEP.png` | | |

- **Holding keys:** a key stays held while you hold it down. Auto-repeat is ignored, and switching to another window releases everything.
- **On-screen buttons:**
  - The left mouse button holds a camera button for as long as you press.
  - **A right-click latches it** (the label turns red); right-click again to release. Use this to hold MENU while pressing something else.
- **Closing the window** ends the run normally: the usual end-of-run dumps, then the exit.
- **`-DguiCloseWhenDone=true`** (for tests) saves `OUT/gui_window.png` and closes the window once the scenario has finished.

## 3. Input model (`KxInput`)

Java API, callable from any thread:

```java
KxInput.press(Button.MENU);  KxInput.release(Button.MENU);  KxInput.tap(Button.OK);
KxInput.setDial(Dial.AV);    KxInput.eDial(+1);              KxInput.sendRaw(new int[]{0x40, 5, 0, 0, 0, 1, 0});
KxInput.idle();              // nothing queued or in flight
```

- **Body-CPU keys** are kept in the CpuSwitch state (10 bytes, active low). The state starts from the last `41` frame in the cpu-msgs file, normally `41 FF 10 FF 13 01 2E 40 E6 00 00`. Every change queues a `41` frame through `BodyCpu`, as a scripted `at` line would.
  - Bits used:

    | Byte | Bits |
    |---|---|
    | b0 | SW-S `01`, SW-R `02` (full press = both), AF `20` |
    | b2 | INFO `10`, Play `20`, Av `80` |
    | b3 | MENU `01`, dial bits 4:1 |
    | b5 | pop-up/delete `04`, GREEN `20` |
    | b6 | LV `40` |
    | b9 | e-dial count |

    See `kx-keys.md` and `kx-bodycpu.md`.
- **DSP GPIO keys** are set through the stub table, and a `41` frame is sent, because the firmware samples them only in the 41-frame scan:
  - port `0x5A0` bits 0–4 = OK, left, right, down, up;
  - port `0x5A3` bits 5 and 7 = keys 0x21 and 0x22 (buttons `KEY21` and `KEY22`).
  - All of them are active low with released = 1. If the stub file has no line for a port, the released state is added (`-DinputGpioDefaults=false` turns that off).
- **Mode dial:**
  - `41` byte 3 = `dial index << 1 | MENU bit`; P = index 9, giving `0x13` released.
  - A dial change also sends a `42` Mode frame with the program code the body CPU would derive: AUTO 1, P/scenes/movie 0, Tv 4, Av 5, Sv 0x0F, M 8. **[L]**
  - `-DinputMode42=false` sends only the `41`.
- **E-dial:** a single `41` frame with byte 9 = the signed click count, then 0 again. **[G]**: whether the body sends a delta per frame is not confirmed.
- **Spacing:** actions are applied one at a time. The next one waits until the previous frames have been taken by the DSP, plus **`-DinputGap` instructions (default 10 M ≈ 150 ms emulated)**.
  - **Measured:** with a 4 M gap, every second 4-way press in the Language list was lost; with 10 M or 12 M none were lost. The GPIO edge latch runs about 4 M instructions after each `41` frame.
  - So a quick tap still gets a press and a release that the firmware sees.
- **Log lines:** `INPUT step=… queued 41 …` and `INPUT step=… press MENU`.

## 4. Scenarios (`-Dscenario=FILE`)

One command per line, with `#` comments. Numbers take `K` and `M` suffixes and count instructions, so runs are deterministic: the box and the Mac give the same CRCs.

| Command | Meaning |
|---|---|
| `at 200M CMD` | run CMD once the instruction count reaches 200 M |
| `wait 20M` | the next command runs 20 M instructions after the previous one ran |
| `press B` / `release B` / `key B` | button down / up / tap (press + release, spaced by the input gap) |
| `dial AV` | mode dial: `AUTO_PICT LANDSCAPE PORTRAIT MOVING NIGHT_PORTRAIT MACRO FLASH_OFF SCENE P MOVIE TV SV AV M`, or short forms `AUTO SCN MV L PR MC DF N` |
| `edial -1` | rear e-dial clicks |
| `send 40 05 00 00 00 01 00` | raw body-CPU message (cmd + data, no size byte) |
| `hold-at-boot MENU` | power on with the button held. It rewrites the start-up `41` frames and is applied at load time, wherever it appears |
| `sync` | wait until all queued input has been delivered |
| `shot NAME [TARGET]` | write `OUT/NAME.png` and print its CRC |
| `crc TARGET` | print the CRC |
| `expect-crc TARGET HEX` | fail on mismatch; also writes `OUT/FAIL_lineN_TARGET.png` |
| `expect-mem ADDR HEXBYTES` | compare memory bytes (CPU address) |
| `expect-nonblank [lcd]` | fail if the LCD view is all black |
| `log TEXT` / `end` | print / stop here |

- **Buttons:** `HALF FULL AF OK LEFT RIGHT DOWN UP INFO PLAY AV MENU ERASE GREEN LV KEY21 KEY22`, plus aliases `SWS SWR ENTER DEL PLAYBACK LIVE EV`.
- **Targets:**

  | Target | What it is |
  |---|---|
  | `lcd` | 640×480 view of the LCD composite |
  | `panel` | native 960×240 panel dots |
  | `tv` | TV-out view |
  | `region` | UI draw buffer `0xCF378C00` 640×480 through the OSD palette. **This is the same CRC that `-DdumpRegion=CF378C00:640:480:640:pal` prints**, e.g. Initial Setting = `642C3612`, Language menu = `1C464A97` |
  | `ui` | the same buffer's raw palette indices |
  | `mem ADDR LEN` | raw bytes |

  Image CRCs are CRC32 over B, G, R bytes per pixel, row-major, exactly like the `dumpRegion` line.
- **Timing rules:**
  - `shot`, `crc`, `expect-*` and `end` first wait for `KxInput.idle()`.
  - Allow 20–40 M after a key for the screen to redraw. The example scenarios use 30 M.
- **Result:**
  - The log prints `SCENARIO PASS/FAIL line N: …` and, at the end, `SCENARIO RESULT name: PASS (n expects)` or `FAIL …`.
  - If the instruction limit comes first, the result is `INCOMPLETE …`.
  - **Exit code: 0 = pass, 1 = an expect failed, 2 = incomplete.**
- **With `-Dgui=true`** the scenario drives the window, and the session continues afterwards.
- **Writing a new test:** put a `shot` or `crc` line where you want a check and run once. Then turn the printed CRC into an `expect-crc` line.

### Example scenarios (`scenarios/`, all pass on the box and the Mac, 2026-11-05)

| File | What it checks |
|---|---|
| `boot_initial_setting.scn` | Realistic boot, then MENU at 200 M: Initial Setting. Checks `region 642C3612` and `lcd FCB948BB` |
| `language_menu.scn` | Initial Setting → RIGHT opens the Language list → DOWN Français → DOWN Deutsch → UP Français → OK: Initial Setting in French → DOWN: home-city row. 7 CRC checks |
| `boot_hold_menu.scn` | `hold-at-boot MENU` gives the Language menu (`region 1C464A97`, the value in kx-keys.md); then release, DOWN and OK |

**Running on the box:** `scenarios/run-box.sh [files]` wraps `~/pentax-kx-hacks/sim/boxrun.sh`.
- It builds `src/` on the box, runs at most 2 jobs at a time, and copies the `.scn` files (plus any `-f FILE` extras, such as patch files) into the run folder.
- It prints each `SCENARIO RESULT` and exits 1 if any scenario did not pass.
- Logs and shots go to `t/box-scn/`.
- Directly with `boxrun.sh`: use a variants line `name<TAB>-Dscenario=file.scn` and pass the `.scn` as an extra file. On the box, refer to it by its bare file name.

## 5. Firmware selection and patches

- **`-Dfw=PATH`** overrides the positional firmware argument. That makes it work with `boxrun.sh` too, which always passes the stock image. The window title shows the file name.
- **`-DpatchFile=FILE[,FILE2]`** applies byte patches to the loaded image **in memory**, right after loading and before the CPU starts.
  - **Nothing else is fixed up:** no checksum, and the file on disk is untouched.
  - Format:

    ```
    # ADDR    NEW-BYTES        [was OLD-BYTES]
    1049F2FA  9F 8C                         # CPU address
    0049F2FA  E00A was E80F                 # below 0x10000000 = file offset (+0x10000000)
    ```

  - Each patch is logged as `PATCH 1000001C: 01031510 -> 01091510`. A failed `was` check aborts the run with an exception, so a patch can't silently land on the wrong build.
  - **Example:** `patches/example_version.patch` changes the version word at `0x1000001C`. The DSP then reports `04 06 01 09 15 10 06 00` to the body CPU instead of `01 03`. This was verified in the CPUCOM log.
- **Patch-and-test loop:** write the patch, then add an `expect-mem` line (checks the bytes landed) and an `expect-crc` line (checks the screen you care about) to a scenario. Run `./kxsim.sh 700 -DpatchFile=… -Dscenario=…` and check `$?`.
- Simulation only: nothing here produces an image meant for a camera.

## 6. Tests

- `java -Djava.awt.headless=true -cp … KxSelfTest OUTDIR` runs 50 robot-free checks:
  - the `41` and `42` frames for every button and dial position;
  - the GPIO stub bits for 0x5A0 and 0x5A3;
  - input spacing;
  - the scenario and patch parsers and their error messages;
  - the CRC definition;
  - the GUI key map and KeyEvent handling (Shift+space, auto-repeat, focus loss);
  - the window content, built and painted headless to `OUTDIR/selftest_gui.png`.
- **Verified 2026-11-05:**
  - the self-test passes;
  - the three scenarios pass on the box and the Mac, with identical CRCs;
  - a live window session on the Mac ran `language_menu.scn` with all 7 expects passing at 6.8 MIPS (no slowdown from the GUI), and `gui_window.png` shows the live LCD;
  - exit codes 1 (deliberately wrong CRC) and 2 (instruction limit) work;
  - `-Dfw` override works;
  - a bad `was` check aborts the run.
- **Not verified:** real keyboard typing and mouse clicks in the window. They use the same `handleKey` and KxInput paths as the headless test, but nobody has pressed a physical key yet.

## 7. Known gaps

- INFO, Playback, LV and GREEN reach the firmware but don't change the screen yet (README). The input model sends them; what the firmware does with them is a separate problem.
- The French Initial Setting screen still shows parts of the Language list behind it. This is a display or layer issue in the simulator, not an input issue.
- Whether the real body CPU resends `41` periodically while a key is held (for menu auto-repeat) is unknown. KxInput sends a frame only on changes.
