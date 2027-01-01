# app: app launcher + hello-world app (K-x firmware 1.03)

Step 1 of "run our own programs on the K-x": hold **Av (±)** and press **MENU** on the status screen or in any menu
page, and an app takes over the whole rear LCD and every button; it returns to the camera exactly where it left off.
The app API (`src/kxapp.h`) is shaped for a later doomgeneric port: 8-bit palette framebuffer, key press/release events,
a millisecond tick, SD-card file reads, clean exit.

**Status: SIMULATION ONLY. Never flash it.** Built with Softune (2026-11-14) and tested in the simulator; never run on
a camera. Details, addresses and evidence: `notes/kx-app-launcher.md` ([C]/[L]/[G] tags); names:
`notes/kx-names-app.tsv`.

## What the user sees

- **Start:** hold Av, press MENU (status screen or any menu page). Stock firmware does nothing special with Av held,
  so Av + MENU just opens or closes the menu there; with the mod it starts the app instead.
- **Hello app (`src/app_hello.c`):** "HELLO K-X", a square moved by the 4-way pad (OK changes its colour, the e-dial
  its size), tick / FPS / frame counters, the last key event, the first line of `C:\APP\HELLO.TXT`, a 240-colour strip.
- **Version 2 (API v2):** **INFO** = video-layer demo: a 320 × 200 plasma in full colour (pink / magenta / cyan, which
  the camera's OSD palette lacks) with a cycling palette, OK = a red "damage" flash, FPS on a see-through OSD overlay,
  INFO again = back (`doc/video_plasma.png`, `doc/video_flash.png`). **PLAY** = palette camera test: TEST box = the
  camera's unused palette slot 01 rewritten magenta with the OSD layer switched off for the write, REF box = the
  camera's nearest magenta (`doc/palette_test.png`). The screen no longer goes dark after ~30 s while the app runs.
- **Exit:** MENU. The status screen or menu page that was showing comes back pixel for pixel; MENU, shooting and
  playback work as before. Turning the camera off while the app runs is safe (settings saved as on stock).
- Screenshots (simulator): `doc/hello_app0.png` (just started), `doc/hello_app1.png` (after RIGHT), `doc/hello_ok.png`
  (OK), `doc/hello_dial.png` (e-dial +2), `doc/hello_file.png` (with `C:\APP\HELLO.TXT`), `doc/status_before.png` =
  `doc/status_after.png`, `doc/menu_before.png` = `doc/menu_after.png`; `doc/proto_*.png` = the hand-assembled prototype.

## How it works

| Where | What |
|---|---|
| `0x101E534E` (8 B) | `MenuScreen::DispatchKey` entry → `LDI:32 #_app_dk_hook,R12; JMP @R12`. Every menu page and the status screen get their unhandled keys here. The stub asks `app_trigger()` (MENU press code `0x0E` + key manager says Av held); otherwise it runs the 4 replaced instructions and continues at `0x101E5356` |
| `0x10700000` | launcher code (`src/app_launch.c`), const at `0x10704000` |
| `0x10708000` | hello app code (`src/app_hello.c`), const at `0x1070C000` |
| `0x107FFFF0` | checksum fix-up word |

- **No RAM is reserved in the firmware.** The state block (task object, key listener, event queue, saved palette,
  API table) is allocated from the image pool at the first launch. It is found again through our key listener, which
  sits in a free slot (1–3) of the key manager's listener table and is disabled while no app runs.
- **Keys:** while an app runs, listener slot 0 (SysCtl, which feeds the App and the GUI) is parked, so no key reaches
  the camera. Our listener turns 41-frame edges into events; the 4-way pad and OK are polled from GPIO `0x5A0`. A change
  of the main switch makes the app quit and is passed on to SysCtl.
- **Screen:** the OSD layer address (`0x400400C8`) is pointed at two buffers of our own (960 × 240 dots, stride 1920).
  The camera's palette is not touched: on a real K-x the palette words written while the screen is on are not shown
  (version 1 came out red on black, flashing once a second; notes §2a). `set_palette()` maps each app colour to the
  nearest opaque, non-blinking colour of the camera's own palette (206 colours) and `present()` writes those indices.
  The GUI's own buffers are never touched. If the
  camera redraws while the app runs (e.g. the mode dial), `present()` notices the flip, remembers the GUI's new front
  buffer and takes the layer back; at exit the GUI's newest buffer is restored.
- **Idle timers [C sim]:** while an app runs, the screen's LCD-off alarm (App + 0x48) and the auto power-off timer are
  stopped (again at most once a second, a GUI redraw re-arms the first); at exit they are restarted as a key press
  would (App flag bit 2, `0x1048B97A`), so the camera's own LCD-off / auto power-off count from the exit. The camera does
  not power itself off while an app runs.
- **Video layer (API v2) [C sim, camera unknown]:** `present_rgb_palette(src8, pal, w, h)` takes video layer 0
  (`0x40040010`): 3 frames of our own (640 × 480 4:2:0, the firmware's idle layout), mode/Y/Cb/Cr written in live view's
  order, mute bit `+0x28` cleared, the OSD filled with the transparent index `0x7F`; returns 0 (app falls back to the
  OSD) if the registers do not read back. `video_off()` / exit restore every register. Notes §2c.
- **Task:** created once (`Task::Spawn`, priority 20, 64 KB stack from the image pool), re-activated per launch
  (`act_tsk`); the app returning = `ext_tsk`. All app memory comes from the image pool and is freed at exit.

## Flash sectors and power cuts [C sim]

| Build | Sectors the updater rewrites | Fatal on a power cut |
|---|---|---|
| app | 3: `0x101E0000`, `0x10700000`, `0x107F0000` | none (a cut in `0x101E0000` leaves no status screen, but MENU + card recovers) |
| filmsim-app, from stock | 5: the above + `0x10540000`, `0x10650000` | `0x10540000` (film-sim's, known) |
| filmsim-app, from film-sim v1 | 3: `0x101E0000`, `0x10700000`, `0x107F0000` | none |
| filmsim2-app, from film-sim v2 | 3: `0x101E0000`, `0x10700000`, `0x107F0000` | none |
| filmsim2-app version 2, from version 1 (the user's camera, `FWDC206B.v1.BIN`) | 2: `0x10700000`, `0x107F0000` | none |
| filmsim2-app version 3 (timers, video layer, palette test), from version 2 (the user's camera, `FWDC206B.v2.BIN`, `a3783d3b…`) | 2: `0x10700000`, `0x107F0000` | none |

None of the three sectors executes before phase 2 of an update (`-DsecCov` coverage of a stock update, see notes).

## Build

```
./build.sh            # -> decomp/build/app/FWDC206B.BIN          (Softune on the box, ~/kxdecomp-app)
./build.sh filmsim    # -> decomp/build/filmsim-app/FWDC206B.BIN  (film-sim v1 + app)
./build.sh filmsim2   # -> decomp/build/filmsim2-app/FWDC206B.BIN (film-sim v2 + app; v2's patches at 0x103E5ACC,
                      #    0x104E16F4, 0x10650040 do not touch any app sector)
LOCAL=1 ./build.sh    # patches.txt-only rebuild on the Mac from the last linked image
```

Same pipeline as film-sim/xpan: only the mod's C is compiled; `finish.py` applies `patches.txt` (old bytes checked,
`{_symbol}` from the linker map), fixes the checksum and refuses any byte outside the compiled sections, the patch
sites and the checksum word. `gen.py` writes the 5×7 font `src/app_font.h`. The C must not use writable static data
(the mod build has no RAM sections); everything mutable lives in the pool-allocated state or on the app's stack.

- **The hook stays at `0x10701128`:** its address is patched into `0x101E5350`, so if it moved every app update would
  rewrite sector `0x101E0000` too. `;	HOOKPAD n` in `app_launch.c` (n bytes of NOPs before the stub, expanded by
  `build.sh`) keeps it there; `build.sh` stops with the needed change of n if it moves.
- **Section sizes must be multiples of 4:** `build.sh` toggles each file's `PAD` NOP (code) and grows its
  `app_kpad_*` array (const) and recompiles.
- **Softune quirk:** at -O4 a `CALL(constant)` inside a loop can be hoisted into `CALL32:D #imm,R12`, which fasm911s
  rejects ("Addressing mode not permitted"). Call such firmware functions through a small helper (`ki_pressed`).

**Prototype (written while the box was down):** `agents/applaunch/asm/proto.s`, assembled by `agents/applaunch/asm/fr_as.py`
(every instruction cross-checked against objdump), packed by `agents/applaunch/mkproto.sh [app|filmsim]` into
`decomp/build/app-proto/` and `decomp/build/filmsim-app-proto/` through this mod's own `finish.py`. It does what the
C launcher does, with a minimal app (a square, file read to the UART, no text).

## Tests (`test/`, Mac, simulator r19 + `test/sim-palette.diff`)

Note: `-DlcdPalLock`/`-DlcdVideoMute` are already in the current `sim/src`; the diff is kept for reference only.

`BUILD=app|filmsim-app|filmsim2-app test/all.sh` (`FROM=camera` for filmsim2-app's updater tests: from version 2; `FROM=camera1`: from version 1). `lib.sh` copies
`~/pentax-kx-hacks/sim/src` to `decomp/build/app/simsrc-hw`, applies `test/sim-palette.diff` (opt-in `-DlcdPalLock`: palette
writes while the OSD layer is on are not shown; `-DlcdBlink`: bit-27 entries blink every 30 frames) and runs every test
with both on, as the camera behaves (`HW=0`: off). The prototypes (`app-proto`, `filmsim-app-proto`) still write the
palette and fail the colour checks.

| Script | What |
|---|---|
| `launch.sh` | Av + MENU on the status screen starts the app; 4-way moves the square; OK changes colour; MENU exits; status screen CRC identical; MENU opens the menu; Av + MENU starts it again from the menu; exit returns to the identical menu |
| `file.sh` | cold boots: `C:\APP\HELLO.TXT` read (37 bytes, first line logged); without the file the app reports it and runs normally |
| `shoot.sh` | app never triggered: 12M JPEG byte-identical to stock; app run and exited, then a shot: byte-identical to stock released at the same step |
| `poweroff.sh` | body power-off (`70 00`) while the app runs: sector 2 saved, `70 05` sent, saved flash identical to a stock power-off |
| `dial.sh` | the camera redraws while the app runs (mode dial): the app stays on top; after exit the camera's newest screen shows, as on stock |
| `video.sh` | API v2: plasma on the video layer (magenta + cyan, moves, red flash, overlay), back to the OSD, palette test; after exit status screen, video registers, palette slot 01 as before |
| `idle.sh` | 66 s of app with body frames every second: app on screen at 20/35/50/65 s; after exit the camera's LCD-off comes once, as long after the exit as stock after a key; auto power-off re-armed |
| `flicker.sh` | the camera's palette behaviour (below) and body frames every ~1 s: 4 s of app, 16 shots: no palette write, no blink (all but the counters identical), counters change, app colours, no GUI flip |
| `fwupdate.sh` | Pentax updater: flash = mod image afterwards; erased sectors = changed sectors (`FROM=filmsim` / `filmsim2` / `camera` start from film-sim v1 / v2 / filmsim2-app version 1) |
| `filmsim_combined.sh`, `filmsim2_combined.sh` | film-sim v1's / v2's own `sim_shoot.sh` on the combined image; v2: WB lines and JPEGs compared with v2 alone |
| `powercut.sh` | a power cut in each rewritten sector: normal boot? MENU + stock card recovery? |

The hello app's own checks (key events in the log, file line) switch on automatically when its log lines appear.

## Not done / unknown

- `present()` as compiled costs ~0.84 M instructions per frame (44 per 4 pixels): fine for hello, worth an assembly
  loop or a resizer job for Doom.
- TV-out: the app draws on the LCD layer only.
- Live view: launching from the LV screen was not tested.
- Real hardware (camera, version 1): the layer flip, keys, SD reads and 35 fps work; palette writes during scan-out do
  not show (why is unknown, notes §2a), so the OSD path is limited to the camera's ~206 palette colours. Version 2
  (palette fix): colours right, no flicker, 27 fps on the camera vs 33 in the sim (~0.8×).
- Video layer on the real camera: not seen yet (addresses outside live view, chroma per line pair, mute bit, YCbCr
  range are [L]/[G], notes §2c). Sim: 0.99 M instructions per 320 × 200 frame, hello demo 42 fps (camera ~0.8×).
- Palette hypothesis B: only testable on the camera (hello, PLAY).
- What the auto power-off does on expiry was never seen (the sim does not power off by itself).
