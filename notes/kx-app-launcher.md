# K-x app launcher: running our own programs on the DSP (agent "applaunch", 2026-11-14)

Tags: **[C]** ran it in the simulator or read the code end to end, **[L]** likely, **[G]** guess.
Simulation and offline only: nothing here was flashed, and nothing here is meant to be flashed.

- **Mod:** `decomp/mods/app/` (README, `build.sh`, `src/app_launch.c`, `src/app_hello.c`, `src/kxapp.h`, `patches.txt`,
  `test/`, `doc/`). Builds `decomp/build/app/` and `decomp/build/filmsim-app/` (Softune on the box, `~/kxdecomp-app`).
- **Prototype:** while the box was down the design was first proven by hand: `agents/applaunch/asm/proto.s`, assembled
  with `agents/applaunch/asm/fr_as.py` (encodings by reverse lookup in objdump's own decode of all 65,536 opcodes; every
  emitted instruction re-disassembled and compared), packed by `agents/applaunch/mkproto.sh` into
  `decomp/build/app-proto/` and `decomp/build/filmsim-app-proto/`. The same tests pass on it. Results below are from
  the C build unless marked "proto".
- **Names:** `kx-names-app.tsv`. **Simulator change:** `agents/applaunch/sim-r19-seccov.diff` (opt-in `-DsecCov=FILE`,
  first execution step of every 64-byte ROM block); the tests themselves run on unmodified r19.

## 1. Trigger: Av held + MENU [C sim]

- **Hook:** `MenuScreen::DispatchKey` `0x101E534E`. Every MenuScreen subclass, **including the status screen**,
  receives its keys that the window did not consume here (`GuiWindow::DeliverKeyToListener` `0x10452AFC` → vslot 0x40).
  Seen in the sim: status screen object `0x805F8104`, menu `0x805FAD64`; key codes Av `0x0D`, ERASE `0x14` then `0x10`,
  MENU `0x0E`; 4-way never arrives (focus navigation), releases never arrive.
- The first 8 bytes (`ST RP,@-R15; STM1 (R8,R9,R10); MOV R4,R8; MOV R5,R9`) become `LDI:32 #_app_dk_hook,R12; JMP @R12`.
  The stub calls `app_trigger(screen, key, arg)`; 0 → the 4 instructions and on at `0x101E5356`; 1 → return.
- **Condition:** key = `0x0E` (MENU press) and `KeyInfo::isPressed(km + 0x9C, 0x10)` (Av, logical id 0x10). The key
  manager: `km = *(0x103A0374() + 4)` (holder `0xC00566B0`; `0x805FD848` in the sim).
- **Why this combination.** Av is a modifier that is only meaningful together with the e-dial; pressed alone on the
  status screen or in a menu it changes nothing [C sim: same CRC]. MENU with Av held is not a combination any stock
  function uses, so the only stock behaviour replaced is "open/close the menu while holding Av". It cannot start by
  brushing one button; it works from the camera's normal idle screen and from every menu page. ERASE was rejected
  (flash pop-up button: the body may pop the flash), Green/AF/INFO/PLAY have menu functions.
- With the app not triggered the hook costs one compare per unhandled key; captures are byte-identical [C sim].

## 2. Taking over and giving back

### Keys [C sim]
- Key manager `0x1039F508`: 4 listener slots at `km + 0x68` (slot 0 = SysCtl `0x805FB44C`, 1–3 empty). Dispatch
  `0x103A00BC` calls each listener's vtable `+0x10` (enabled?) and `+0x18` (handle(KeyInfo)); null slots are skipped.
- KeyInfo snapshot `km + 0x9C`: `+0` vptr `0x105DF8AC`, `+4` current state[16], `+0x14` press edges, `+0x24` release
  edges [C code]. Methods by address: isPressed `0x1039EE56`, pressEdge `0x1039EEF0`, releaseEdge `0x1039EF1E`,
  changed `0x1039EF4C`, getValue `0x1039EF7A` (all `(ki, logical id)`).
- **While an app runs, slot 0 is set to 0** (SysCtl parked) and our listener (enabled() = running) receives everything.
  Nothing reaches `App::OnKeyInfo`, so half-press, AF, LV, PLAY etc. do nothing on the camera side. At exit slot 0 is
  put back. A change of the main switch (logical 0x02) quits the app and is forwarded to SysCtl (C version).
  **The shutter still works while an app runs if the flash is up (camera 2026-11-16):** parking SysCtl stops the
  DSP's own release, and with the flash down the body's normal release waits for the DSP. With the built-in flash up
  and charging the body releases by itself from its charge loop (`0x82052` → `0xB8FF8`) and the DSP follows into
  capture and instant review over the app. DSP status byte 5 bit 0 (`01` field 18, the readout bit) stops the charge
  and so that path. Doom sets it while it runs (`mods/doom/src/kx_shutter.c`); the launcher should do it for every
  app at the next flash.
- 4-way + OK: read straight from GPIO `0x5A0` (bits 0–4 = OK, left, right, down, up, 0 = pressed; the firmware's own
  pin read `0x1051C23C` is a plain byte load). Polling them avoids waiting for a 41 frame.

### Screen [C sim]
- OSD layer registers `0x400400C0..` (LCD): `+0` ctrl `0x4000` (on), `+2` mode `0x0080`, `+4/+6` 960 × 240,
  `+8` (`0x400400C8`) buffer address, `+0xC` stride 1920 (every other line of a 960 × 480 index buffer), `+0x10..+0x2E`
  per-index mask (all 1s). Palette: 256 words at `0x40040400` = alpha(3 bits) << 24 | Y | Cb | Cr.
- **Who flips:** only `0x103993CC` → `0x1053E1C0` (writes `addr & 0x3FFFFFF0` to `0x400400C8`), at the end of a GUI
  redraw: `GuiDispatcher::Pump` `0x10455E6A` → `GuiWindow::OnMessage` `0x104534B0` → `0x10453A94` → `0x10394130` →
  `0x103991DE`. Buffers alternate `0x0F515400` / `0x0F4A4C00`.
- **The GUI stays still without keys:** a menu left idle for 2.5 G instructions (39 s emulated) never redrew [C sim].
  It does redraw on non-key events: turning the mode dial while the app runs (a `42` frame) brought up the mode guide
  and flipped once [C sim, `test/dial.sh`].
- **Takeover:** read w/h/stride, allocate two buffers (stride × h each) from the image pool, remember `0x400400C8`,
  point it at our buffer (physical = CPU address & `0x3FFFFFF0`, i.e. `0xCxxxxxxx` → `0x0xxxxxxx`). Version 1 also
  saved the 256 palette words and wrote its own; **that does not work on the camera, see §2a**. Since version 2 the
  palette is never written: app colours are mapped to the camera's own palette.
- **present():** expands the 320 × 240 framebuffer 3× horizontally (one byte per panel dot, so one fb pixel = one RGB
  triad) through the colour map (app index → camera index), into the back buffer; if `0x400400C8` is neither of ours, the GUI flipped: remember its value as the GUI's
  front buffer; then point the layer at ours.
- **Exit:** `0x400400C8` = the GUI's newest front buffer, buffers freed (v1 also wrote the saved palette back). Status screen and menu
  CRCs are identical before and after [C sim]; after a dial change during the app, the screen after exit equals stock's
  at the same step (needs the flip tracking; a version without it showed the stale status screen) [C sim].

### 2a. The flicker on the camera: the palette (agent "appflicker", 2026-11-14)

**Seen on the camera (filmsim2-app v1, SHA-1 `18f377ef…3056`):** the app runs (keys, SD file, 35 fps), but all text and
the square are red on black, and about once a second everything except the colour strip goes black for a moment.
The simulator showed navy / white / orange / yellow and no flash.

- **Cause: the app's palette never reached the screen [L].** Red text on black is exactly the camera's own palette at
  the app's indices [C]: the ROM table `0x10645B08` (256 × {Y, Cb, Cr, flag, class}, loaded through the pointer table
  `0xC0008308`, which points at it [C sim]) has 00 = black, **01 = `00 7F 7F` (black), 02–0E = `4E 56 FA` (red)**.
  The hello app uses 0 (black), 1 (background), 2 (text), 3 (grey), 4–9 (square), 10 (title): on the camera's palette
  that is black background, everything else red. The strip uses 16–255, which are mostly real colours in the camera's
  palette, so it still looks like a colour bar.
- **Why the writes are not shown: not known [G].** The firmware writes the palette once only, at boot, in
  `ScreenControl::LoadPalette` `0x1039956E` (only caller `ScreenControl::Init` `0x10393708`), at step 5.30 M, while
  the OSD layer is still off (`0x400400C0` = 0 at 5.2994 M, `0x4000` at 5.3444 M) [C sim]. No other code writes
  `0x40040400..7FF` (only `0x1053C3F4` writes it, only LoadPalette calls that) [C code]. So the camera's palette may be
  write-protected / latched while the layer scans, or need a commit the firmware does not use at run time. Nothing
  in the firmware says which; the app no longer depends on it.
- **The once-a-second flash: palette bit 27 = blink [L].** The flag that LoadPalette puts in bit 27 (source byte 3 = 1)
  is set exactly on the unused red slots **01–0E**, 13, 87, 8E, A4, E4–FE. The display controller is set up with
  `0x400400F2` = `0x1E` (30) and `0x400400F0` = 0 at boot [C sim]: 30 frames on, 30 off ≈ a 1 Hz blink [G]. Entries
  01–0E blinking to transparent (video layer behind: black) is what the camera showed: the whole app minus the strip.
  (The strip's last 28 columns, E4–FE, blink too.)
- **Not the cause [C sim]:** GUI redraws/flips (none while the app ran, also with `40`/`41`/`43`/`53` body frames sent
  every ~1 s, `test/flicker.scn`); palette rewrites by the firmware (none after boot); writes to the OSD layer registers
  `0x400400C0..CF` other than the app's own address flips (none in 6 s).
- **Fix (version 2, `src/app_launch.c`):** the palette is not touched. `set_palette()` maps each app colour (RGB →
  full-range BT.601 YCbCr) to the nearest **opaque, non-blinking** entry of the ROM palette (class 0, flag 0: 209
  entries, 206 distinct colours; distance 2·ΔY² + ΔCb² + ΔCr²), and `present()` writes those indices. Exit no longer
  restores anything. Hello's colours become: background `A0` (19, 10, 55), text `FF` white, grey `46`, title `31`
  (254, 179, 0), square `2A` (253, 203, 0), OK-red `67` (253, 73, 0); the camera has no good pink/magenta (`BF`). Cost: present() +4 table loads per 4 pixels (35 → 33 fps in the sim; **27 fps on the camera**, coordinator 2026-11-14: colours right, no flicker).
  For Doom this limits the 256 game colours to the camera's ~206; a real palette needs the hardware question above
  answered on a camera first.
- **Simulator (`agents/appflicker/sim-r19-palette.diff` vs `sim/src`, also `decomp/mods/app/test/sim-palette.diff`),
  both opt-in [G as to the mechanism, C as to what the camera showed]:** `-DlcdPalLock=true`: palette words written
  while that controller's OSD layer is on are stored and read back, but the scan-out keeps the old entry;
  `-DlcdBlink=true`: entries with bit 27 are hidden in every other period of `+0xF2` frames. With both, the sim shows
  version 1 as the camera did (`doc/flicker_v1_on.png`, `doc/flicker_v1_off.png`); version 2: `doc/flicker_v2.png`.
  The stock status screen and menu CRCs (`F73192C9`, `A8E62134`) do not change with them. The app tests turn both on
  (`test/lib.sh`, `HW=0` turns them off).
- **Regression test `test/flicker.sh`:** app 4 emulated s with periodic body frames, 16 shots: no palette write while
  the layer is on, everything but the counters identical in all 16, counters change, app colours present, no GUI flip,
  status screen identical after exit. Version 1: 4 of 5 checks fail; version 2: 5/5.

### 2b. The camera's idle timers while an app runs (agent "appvideo", 2026-11-14)

**Problem [C sim]:** ~30 s after the last camera key the GUI hid the OSD while the app ran (`GuiWindow::OnDisplayOnOff`
`0x10453D82` → all OSD index masks 0): app keys never reach SysCtl / App, which restart the timers. Control run with
the camera's build (filmsim2-app v2, `test/idle.scn`): app gone by 35 s (`doc/idle_v2_35s.png`), and the status
screen not back after the exit.

**The two timers [C sim + code]:**
- **LCD-off:** an Alarm at **App + 0x48** (App = `*(0x10487876() + 4)`, `0x805FBA34` in the sim, vptr `0x1059E4E8`).
  `App::RestartScreenTimeout` `0x1025000A`: `Alarm::Stop(App+0x48)`, `Alarm::Start(App+0x48, screen->GetTimeout())`
  (status screen 30000 ms, menus 60000). App::TaskMain calls it on flag **bit 2** of `App+0x310` (set by
  `App::OnKeyInfo` for every key) when `App+0x2C0 == 1`. On expiry TaskMain's path `0x1024E6B4` turns the OSD off.
  Body frames do not re-arm it: with `40/41/43/53` every second the stock LCD-off still comes 1555M steps after a key.
- **Auto power-off:** object `*(0x1048BB88() + 4)` (`0x805FBFD4`, vptr `0x105F30F8`; also `*(SysCtl+0x90)+0x34`),
  `+0x14` = time (60000 ms with the sim's settings), `+0xC` its Alarm. `0x1048B97A` restarts it, `0x1048B9AC` stops it.
  SysCtl restarts it from `0x104A50A6` on **every** 41 frame, also unchanged ones [C sim]. What it does on expiry
  was not seen (the sim never powers off by itself, as before) [G: SysCtl asks the body to power off].

**Fix (`app_launch.c`, version 3):** while an app runs both are **stopped** (`Alarm::Stop(App+0x48)`, `0x1048B9AC`), at
the start and again at most once a second from `present()`, `present_rgb_palette()` and `poll_event()` (a GUI redraw,
e.g. the mode dial, re-arms the screen alarm through ChangeScreen). At the exit the launcher does what a key does:
sets bit 2 of `App+0x310` (the App task re-arms the screen alarm itself) and calls `0x1048B97A`. Both objects are
checked by vptr; if either is not recognised it is left alone (`APP: camera timers not recognised`). Consequence: the
camera does not power itself off while an app runs (the main switch still works, `test/poweroff.sh`).

**Test `test/idle.sh` [C sim]:** app 66 emulated s with body frames every second: shots at 20/35/50/65 s all show the
app (`doc/idle_v3_65s.png`); MENU: status screen CRC `F73192C9`; then the camera's own LCD-off comes once, 1564M steps
after the exit re-armed the 30 s alarm (stock after a key: 1555M); the auto power-off alarm (`0x805FBFE0`, 60000) is
started again after the exit.

### 2c. Full colour: the video layer (agent "appvideo", 2026-11-14)

**Layer 0 at `0x40040010` [C sim + code]:** at idle (status screen, menus) it is **on** (`+0x10` = `0x4100`), mode
`+0x12` = `0x83`, 640 × 240 scanned, Y `+0x18`, Cb `+0x1C` = Y + 640·480, Cr `+0x20` = Cb + 320·240, Y stride
`+0x24` = 1280, C stride `+0x26` = 640, i.e. a 640 × 480 4:2:0 frame scanned every other line; chroma row = panel
line pair (kx-display.md §4) [L]. Under the opaque OSD nothing of it shows. In the snapshot it points at
`0x0F3C3C00` with `+0x28` = 0; after some screens the firmware sets `+0x28` bit 31.
- **`+0x28` bit 31 = video mute [L]:** `DCLcd::SetVideoMute` `0x1053E308` (6 callers in ScreenControl) sets or clears it,
  keeping the low 24 bits (a colour? 0 here). Set at idle, cleared when live view starts (527.86M in `lv_press.scn`).
  The app clears it while it owns the layer and puts the camera's value back at the exit. New opt-in sim model
  `-DlcdVideoMute=true` (`test/sim-palette.diff`): bit 31 set → the layer shows black. Only `test/video.sh` turns it
  on: it changes the stock menu CRC (`A8E62134` → `B11FA477`; the menu's transparent top shows the layer, muted there).
- **Live view flips [C sim]:** per frame `+0x12` = `0x83` (`0x1053DE50`), then Y, Cb, Cr (`0x1053E044/E0B0/E11C`),
  triple-buffered (`0x08BD8800`…, Y stride 2560 / C 1280 in LV). The app uses the same order.
- **OSD on top:** palette index **`0x7F`** (ROM class 2, alpha 0) is transparent, as live view's own overlay uses it
  [C sim; on the camera the LV overlay shows live video under it]. So the OSD stays on and is filled with `0x7F` where
  the video should show; text can be drawn over the video. Disabling the OSD layer is not needed.

**App API version 2 (`present_rgb_palette(src8, pal[256], w, h)`):** the first call saves the layer registers, allocates
3 frames (3 × 460,800 B, image pool), sets strides 1280 / 640, writes `+0x12` then Y/Cb/Cr, checks they read back (else
gives everything back and returns 0), clears the mute bit, and fills the OSD buffers with `0x7F`. Each call converts
`pal` (0x00RRGGBB → full-range BT.601, only the entries that changed) into a word LUT `Y<<24|Y<<16|Cb<<8|Cr` and writes
**only what the layer scans**: Y rows 0, 2, 4, … (each source pixel = 2 Y bytes; 320 → 640) and chroma rows 0, 2, 4, …
(one Cb and Cr byte per source pixel), word stores only; source rows are mapped 200 → 240 panel lines (Doom's 4:3);
a repeated source row is copied. If the camera moved the layer meanwhile, its new frame becomes the one to restore.
`video_off()` (also at exit) restores address, strides, `+0x28` and ctrl. `set_transparent(i)` makes fb index i show the
camera's `0x7F` in `present()`, for overlays.
- **Cost [C sim]:** `present_rgb_palette` = **0.99 M instructions** per 320 × 200 frame (first version writing every row:
  1.42 M). Hello's plasma demo (plasma 0.5 M + conversion + 1 overlay per second): **42 fps in the sim** (frame 1.76 M
  steps). Camera calibration (coordinator, 2026-11-14): the v2 OSD `present()` gave 27 fps on the camera vs 33 in the
  sim → expect ~0.8× → **~34 fps** for the demo on the camera [G]. The LUT lives in the pool-allocated state (SDRAM;
  whether that is cached is unknown); internal SRAM was not tried.
- **Unknown until the camera shows it [G]:** whether the layer takes our addresses outside live view (the OSD address
  flip does), whether chroma really is per line pair (if not: colour bands in the lower half), whether bit 31 is the
  mute, and full vs limited YCbCr range (full assumed, as the palette).

### 2d. Hypothesis B camera test: palette writes with the OSD layer off

`palette_test(index, rgb)` (API v2): `0x400400C0` = `0x8000` (stop, as `DCLcd::StopOsdLayer` `0x1053D74C(1)`), 40 ms,
write palette slot **0x01** (unused by the GUI: black `00 7F 7F` with the blink flag), ctrl back to `0x4000`, and show
app colour `index` through slot 01. At the exit slot 01 gets its ROM word back the same way (`0x0F007F7F`; checked by
`expect-mem` in `test/video.scn`). In the sim (`-DlcdPalLock`, which assumes exactly this) the box is magenta; the camera
decides. Hello: **PLAY** draws TEST (slot 01, written magenta) and REF (the camera's nearest magenta) boxes.

### Task, memory, time [C sim]
- `Task` object (firmware layout): `+0` id, `+4` prio, `+8` stack, `+0xC` size, `+0x10` vptr; body = vtable entry
  `+0x10`, called with `this`. `Task::Spawn` `0x101AF0F6(t, prio, stack size, pool)` → id (acre_tsk, stack from the
  pool, canary `0x5AA55AA5`); `Task::Activate` `0x101AF152` → act_tsk. `Task::EntryTrampoline` `0x101AF252` calls the
  body and then `ext_tsk`: the task goes dormant and is re-activated on the next launch (3 launches tested).
- Priority 20 (GUI pump 16, key task 11, CPUCOM 7): every camera service still preempts the app.
- Memory: `MemoryManager::Instance` `0x101AEB26()` = `0xC0009C6C`; `Alloc 0x101AEB58(mm, size, pool)`,
  `Free 0x101AEBA0(mm, p)`; pool 0 is the 247 MB image pool (frames come from it; ~140 MB free at idle per
  `kx-map-capture-mem.md`).
- **State anchor without any RAM of our own:** the state block (0x600 B in the prototype) is allocated at the first
  launch; our key listener object lives inside it and is registered in a free listener slot. The next launch (and every
  API call, which has no context argument) finds the state by scanning slots 1–3 for an object whose vptr is ours.
- Time: system time 64-bit at `0x6A014238` (low word `0x6A01423C`), +1 per OS tick. Tick = timer 0 reload `0x9E33`
  (40,499), TMCSR `0x1B` → **1 ms per tick** [L]. Sleep: `Task::Sleep` `0x101AF08E` = dly_tsk(ms).

### Files [C sim]
- **Correction to `kx-map-files.md` / `kx-names-files.tsv`:** `0x10552890` ("FileSys::Instance") returns a manager
  object (`0xC006423C`, vptr `0x1064E41C`); **the FileSys object the firmware calls is `*(manager + 0x10)`**
  (`0x80644A54` in the sim, vptrs `0x1064E34C/3AC/3EC`), as every firmware caller does (`ldi:8 0x10,r13; ld @(r13,r4)`).
  Passing the manager itself makes CurrentDriveIndex fail and jumps into garbage.
- `Open(fs, path, mode, &h)` → 1 / 0, mode 1 = read only (`0x1054FE3C`: 0 → `0x102` RDWR|CREAT, 1 → 0, 2 → 2, 3 → `0xA`).
  **`Read(fs, h, buf, n)` returns 1 / 0, not a byte count** (FatDrive::Read `0x1054F332` returns `(n >> 31) + 1`).
  `GetFileSize(fs, h, &size)` → 1 / 0. So the API keeps its own position and size per handle and never asks for more
  than is left. Seek `0x10551D20(fs, h, off, whence)` [L, not run].
- Paths `C:\APP\HELLO.TXT` (8.3). Read 37 bytes in a cold boot [C sim]. **Snapshot caveat:** the card's directory is
  cached in `idle420_configured_card.kxs`, so a file added to the card image later is not found from the snapshot;
  file tests use cold boots.
- Debug output: `dbg_puts` `0x101AF3A2` (string), `dbg_printf` `0x101AF3D4` works with an int in r5 [C sim]; the sim
  prints both as `SIO0` lines.

### Power-off [C sim]
- Body command `70 00` while the app runs: the DSP writes settings sector 2 and answers `70 05`; the saved parameter
  flash is byte-identical to a stock power-off from the status screen.

## 3. App API (`decomp/mods/app/src/kxapp.h`, version 2) and the Doom port

One function `int app_main(const KxApi *api)`, run in the app task; returning = exit. Everything goes through the
table (no firmware addresses in apps):

| Field | Doom use |
|---|---|
| `fb` 320 × 240 u8, `present()` | the panel is 960 × 240 dots = 320 × 240 RGB triads: Doom's 320 × 200 at 1:1 plus 20-line bars. `I_FinishUpdate` → copy the 8-bit screen, `present()` |
| `set_palette(rgb, first, n)` | OSD path only: nearest of the camera's ~206 colours (§2a) |
| v2: `present_rgb_palette(src8, pal, 320, 200)` | `I_FinishUpdate` + `I_SetPalette`: Doom's own palette in full colour on the video layer, palette changes per frame (§2c) |
| v2: `set_transparent(i)`, fb + `present()` | an overlay (menu text, FPS) over the video, if wanted |
| v2: `video_off()` | back to the OSD path (also at exit) |
| `poll_event(&ev)` press/release, `keys_held()` | `DG_GetKey`; 4-way = move/turn, OK = use, half/full press = fire, e-dial = weapon, AF = run, MENU = menu [suggestion] |
| `ticks_ms()`, `sleep_ms()` | `DG_GetTicksMs`, `DG_SleepMs` |
| `alloc/free` (image pool; freed at exit) | `Z_Init` zone (6–8 MB), WAD buffer |
| `fopen/fread/fseek/fsize/fclose` (read only) | `W_` file reads of `C:\APP\DOOM1.WAD` |
| `should_quit()`, `log()`, `memcpy/memset/sprintf` (firmware libc) | power switch, debug, libc glue |
| v2: `palette_test(i, rgb)` | camera test only (§2d) |

## 4. Flash sectors and power cuts [C sim]

- **Free flash used:** `0x10700000–0x1070FFFF` (code/const slots `0x10700000/0x10704000` launcher,
  `0x10708000/0x1070C000` hello). The `0x107F0000` sector only via the checksum word. No other mod uses these sectors
  or `0x101E0000`, so all mods combine.
- **Updater (`test/fwupdate.sh`):** app from stock rewrites exactly `0x101E0000`, `0x10700000`, `0x107F0000`;
  flash afterwards = image. filmsim-app **starting from film-sim v1 (the user's camera)** rewrites the same 3 sectors.
- **Executed before phase 2 of an update** (`-DsecCov`, stock update to 600 M): 48 sectors, among them `0x10540000`
  (film-sim's fatal one); **not** `0x101E0000`, `0x10700000`, `0x107F0000`.
- **Power cut during each rewritten sector (`test/powercut.sh`):** see the results table in §6. A cut in
  `0x101E0000` leaves a black screen on a normal boot (menus and status screen live there) but MENU + stock card brings
  up the updater and restores stock; a cut in the other two sectors boots normally. **No sector is fatal.**

## 5. Performance and clock

- **Sim, hello (C):** a frame = drawing ≈ 0.43 M instructions + `present()` ≈ 0.84 M (Softune: 44 instructions per
  4 fb pixels; 320 × 240 → 960 × 240) + dly_tsk(10). 34–35 fps of emulated time (`HELLO: exit after 109 frames,
  3094 ms`). Proto: 1.39 M per frame (firmware memset of 460 KB). The sim runs 64 M instructions per emulated second;
  **that is not the camera's speed**. present() is the first thing to optimise for Doom (assembly loop, or a resizer
  job like the GUI's 640 → 960 copy).
- **Clock hints:** peripheral clock **CLKP ≈ 81 MHz [L]**, from two independent constants: the OS tick (timer 0 reload
  40,500 at φ/2 = 1.000 ms) and the debug UART (`0x101AF310`: BGR 702 → 81.0 MHz / 703 = 115,220 baud). The SDRAM
  refresh count `0x5000000A = 533` is 6.6 µs at 81 MHz, consistent with an ~81 MHz bus [G]. `ReloadTimer::BusyWaitUs`
  uses 40 counts/µs (≈ 40.5 MHz). **No PLL or CPU-clock register was found** (the boot code writes `0x488–0x48A = 0x0F`,
  meaning unknown); no MHz strings. A Milbeaut FR81-class core usually runs at 2–3× the bus: 162–243 MHz [G].
- **Doom estimate [G]:** Doom needs ~2–4 M FR instructions per frame at 320 × 200 (x86 counts × ~1.5–2 for a
  load/store ISA). At 100 MIPS effective that is 25–50 fps, at 40 MIPS 10–20 fps; present() adds ~0.3 M. Data memory is
  the risk (SDRAM, no data cache known): keep colormaps / hot tables in internal SRAM (`0x6A01xxxx` pools) if needed.

## 6. Test results (2026-11-14, Mac, simulator r19 unmodified) [C sim]

`decomp/mods/app/test/all.sh`; logs `decomp/build/app/test_all.log`, `decomp/build/filmsim-app/test_part.log`.

| Test | app | filmsim-app | app-proto |
|---|---|---|---|
| `launch.sh`: trigger from status screen and menu, 4-way, OK, e-dial, MENU exit, status/menu CRCs identical after (`F73192C9`, `A8E62134`) | 7/7 | 7/7 | 6/6 |
| `file.sh`: `C:\APP\HELLO.TXT` 37 B read (cold boot), missing file handled | 4/4 | 4/4 | 4/4 |
| `shoot.sh`: not triggered = stock JPEG (5,381,290 B); app run + exit, then shot = stock at the same step | 2/2 | 2/2 | 2/2 |
| `poweroff.sh`: `70 00` while running → sector 2 saved, `70 05`, saved flash = stock | 3/3 | – | 3/3 |
| `dial.sh`: camera redraws during the app; app stays on top; after exit the newest camera screen | 2/2 | – | 2/2 |
| `filmsim_combined.sh`: film-sim's own `sim_shoot.sh` on the combined image | – | pass | – |
| `fwupdate.sh` (app from stock; filmsim-app from film-sim v1): erased = changed sectors, flash = image | 3/3 | 3/3 (3 sectors from film-sim v1) | 3/3 |
| `powercut.sh`: each rewritten sector recoverable with MENU + stock card | 3/3 sectors | 3/3 sectors | 3/3 sectors |

The e-dial check uses `edial 2` (two `41` frames with byte 9 = +1); the hello app grows its square by 2 steps.

**SHA-1 of `FWDC206B.BIN`** (simulation only): app `2cf8a637cd9cd992ac099f91fdd75243ccb8df1f`, filmsim-app `33b793b5b566a158208eed88ef9b0e3a6aa68522`, app-proto `dc7052c74a9d31e7007ac7f1ec037d111b7bb764`,
filmsim-app-proto `0a49a8ec2f175d7abf570ddd36d44e15aa919b57`.

**Film-sim v2 + app, version 3 (idle timers §2b, video layer §2c, palette test §2d; 2026-11-14) [C sim]:**
`decomp/build/filmsim2-app/FWDC206B.BIN` SHA-1 `bb9aa22421207245dc3c0fd6155f39a7ed4b1ab5` (version 2 kept as
`FWDC206B.v2.BIN` / `kx_main.v2.bin`); app alone `c4be1d5f856dd985bbc128e70aa937fffc4f96f1` (v2 kept as `FWDC206B.v2.BIN`).
`_app_dk_hook` still at `0x10701128` (HOOKPAD 2816). **From the camera's version 2 the updater rewrites only
`0x10700000` and `0x107F0000`** (`FROM=camera test/fwupdate.sh`), a power cut in either boots normally and MENU + stock
card restores stock. Tests (`BUILD=filmsim2-app FROM=camera test/all.sh`, log `decomp/build/filmsim2-app/test_v3.log`):
44/46 in the suite run; the two failures were harness issues, fixed and re-run (`test_v3_rerun.log`, 16/16): launch's
menu CRC changed only because the new `-DlcdVideoMute` model was on for every test (now video.sh only), and the flash
shot came after the 8-frame flash (OK now held during the shot). So 46/46: launch 7, file 4, shoot 2 (Off capture
byte-identical), poweroff 3, dial 2, flicker 5, video 9, idle 8, fwupdate 3, powercut 2 sectors, filmsim2_combined 2.
Control: version 2 on `test/idle.scn` loses the app by 35 s and fails the status-screen expect after the exit.

**Film-sim v2 + app, version 2 (the palette fix, §2a) [C sim]:** `decomp/build/filmsim2-app/FWDC206B.BIN` SHA-1
`a3783d3b5c5d3afe809dd1788c1a2d7cd4e6e860` (version 1 kept as `FWDC206B.v1.BIN`). `_app_dk_hook` is kept at
`0x10701128` (`HOOKPAD` in `app_launch.c`, checked by `build.sh`), so **from the camera's version 1 the updater
rewrites only `0x10700000` and `0x107F0000`** (`FROM=camera test/fwupdate.sh`); a power cut in either still boots
normally and MENU + stock card restores stock (`test/powercut.sh`). App alone, version 2: SHA-1
`2f677df07fc9642077f4cf9f66691d315e3f8a30`. The hand-assembled prototypes still write the palette (not updated). Tests
with the camera palette model on: filmsim2-app 29/29 (launch 7, file 4, shoot 2 incl. the Off capture byte-identical,
poweroff 3, dial 2, flicker 5, fwupdate 3 from the camera's image, powercut 2 sectors, filmsim2_combined 2; log
`decomp/build/filmsim2-app/test_v2.log`); app alone: launch, dial, flicker, poweroff 17/17.

**Film-sim v2 + app, version 1 (`decomp/build/filmsim2-app/FWDC206B.v1.BIN`, SHA-1 `18f377ef15daf809fcdcef14ff7f13ea628f3056`, 2026-11-14) [C sim].**
v2's patches (`0x103E5ACC`, `0x104E16F4`, wb_keep `0x10650040`) and the app's (`0x101E534E`, `0x10700000..`) share no byte
and no sector except the checksum word. From the v2 flash the updater rewrites exactly `0x101E0000`, `0x10700000`,
`0x107F0000`; a power cut in any of them is recoverable (`0x101E0000`: black screen on a normal boot, MENU + stock card
restores stock). App tests 18/18; v2's own `sim_shoot.sh` passes on the combined image, and all 8 v2 shots have the same
WB line and byte-identical JPEGs as v2 alone (`filmsim2_combined.sh`).

## 7. Left for the Doom port

Status 2026-11-14: Doom runs in the simulator from the card (`decomp/mods/doom/README.md`): title, demo, a game started
with the camera's keys, MENU-hold exit back to an identical status screen. Items 2 and 3 below are done in the sim.

1. Faster `present()` (see §5); the camera runs the v2 OSD `present()` at ~0.8× the sim's fps (27 vs 33). The video path costs 0.99 M per frame (§2c); an assembly loop could roughly halve it [G].
2. ~~Load apps from the card~~: done (`mods/doom/loader/app_doomldr.c`, relocating loader, `C:\APP\DOOM.BIN`). Open on
   the camera: freshly written code in image-pool SDRAM. The firmware never stores to the FR I-cache control register
   `0x3E7` (no `LDI #0x3E7` followed by a store anywhere in the image), so either the cache is off or it is managed elsewhere [G];
   only a camera run settles it. The RAM was never executed before, so stale lines are unlikely on a first launch [L].
3. ~~Toolchain~~: done. Softune compiles doomgeneric with `-B -K LONGLONG` (`mods/doom/tools/boxcc.sh`), plus `patches/kx.patch` for the two C89
   spots in doomgeneric; no FR GCC needed.
4. Real clock and memory speed: measure on a camera (e.g. frames of a fixed loop timed by the 1 ms tick).
5. Sound: not written yet. The hardware exists (speaker, audio unit `0x5C009000`, 32 kHz PCM); the driver API is mapped in `notes/kx-audio.md`.
