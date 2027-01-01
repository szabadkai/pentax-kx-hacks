# aflens: per-lens AF fine adjustment (K-x firmware 1.03)

The mod stores an AF focus correction for each lens inside the camera and applies it automatically whenever that lens is on the body.

**Status: built and tested in the simulator only. It has never been run on a camera and is not a flash candidate.** Nothing here has been flashed or sent to a camera. The direction of the correction on a real body is still unknown (see "Sign").

Tags: [C] confirmed (ran it, or read the code), [L] likely, [G] guess.

## What it does

- **What the body is sent.** The body adds `A6` (signed 16-bit, µm) to every phase-detect AF result (`notes/kx-map-af-lens.md`). The mod sends
  `A6 = param[2] + 10 µm × steps[lens]`. Here `param[2]` is the stock "PINT OFFSET" service value in the camera-log store; it stays as the base.
- **When it is sent** [C sim]:
  - at boot, by replacing the stock boot send;
  - every time the body sends a `48` lens record, through the lens event 0xA0009.
  - Zoom frames (`46`) send nothing.
- **Which lens.** The lens key is `kind = byte0 & 15` plus `lens no. = bytes 2-3` of the `48` record (the exiftool LensType, e.g. 7-222).
  - A kind-0 record (no lens, or no CPU contacts) gets `param[2]` only.
  - So does a lens that is not in the table.
- **Range.** −200 … +200 µm in 10 µm steps. There are 8 lens slots, kept with the most recently adjusted first. Adjusting a 9th lens drops the least recently adjusted one. Setting a lens back to 0 frees its slot.

## Using it (simulator)

1. Press MENU, go to the Setup tab 4 (the wrench tab, page 4) and select the new 6th row, **AF Fine Adjust**. Pressing UP on the tab bar wraps straight to it.
2. Press OK or RIGHT to open **AF Fine Adjustment** (`doc/afl_p40.png`). The screen shows:
   - the lens on the body, e.g. "Lens 7-222", or "No CPU lens";
   - the correction with its sign, e.g. `+40um`.
3. Edit the value:
   - LEFT/RIGHT change it in 10 µm steps;
   - the GREEN button resets it to 0.
4. Leave the screen:
   - **OK saves the value for this lens and sends A6 at once**, then returns to Setup 4 with the row still selected;
   - **MENU cancels**: nothing is stored or sent;
   - a half or full shutter press leaves the menus without saving;
   - with no CPU lens, the value cannot be edited.
5. The table is written to flash by the camera's normal power-off save (body `70 00`).

Text is plain English in every language (UI strings are stored as ASCII−9). The screen does not show focal length; that was optional and is not done.

### Sign

The screen shows the raw A6 sign: `+40um` means A6 is 40 higher. Whether + moves focus forward or back is **unknown** [G]: the body's drive direction was never traced.

**Camera test needed:**
- Mount a lens on a focus chart at 45°, with phase-detect AF and the centre point.
- Set +100 µm, shoot. Set −100 µm, shoot. Compare each with 0.
- Whichever way the plane of focus moves for +100 gives the label for the help text, e.g. "+ = focus further".

## Design choices (and why)

### Storage: camera-log store words 20…28 (flash sector 1, `0x10002000`)

| Word | Content |
|---|---|
| 20 | `'A' 'F' 01 xsum` (xsum = 0x5A ^ all bytes of words 21–28) |
| 21–28 | `kind<<24 \| lensNo<<8 \| (u8)steps`, most recently adjusted first, 0 = empty |

- **Why this store.** `param[2]` already lives here, so the service value and the per-lens table persist together.
- **When it is written.** The stock power-off save writes sector 1 together with sector 2. A sector whose contents did not change is skipped.
- **Reset and firmware update.** Menu Reset does not touch it [L]. The updater never rewrites sectors 1–3 [C sim, fwupdate notes].
- **Why not bank-0 setting ids.** Settings are per-byte, so 8 lenses would need about 32 ids proven unused. Reset and model-dependent setting banks also make those harder to prove [G].
- **Unused [C code].** Every stock call to `ParamStore_Get/Set` uses a constant index: 0, 1, 2, 3 or 30–33. On a configured camera, words 4–29 are 0.
  - The only variable-index or bulk writers are a host-driven debug command interpreter (`0x1049B334`) and a whole-store default/copy path.
  - A bad header means "no table": every lens gets 0 and nothing is misapplied. The next save rewrites all nine words.
- **Persisted [C sim].** The test sets +40 for lens 7-222 in the UI and powers off with `70 00`.
  - Sector 1 then holds `41460187 0700DE04` at words 20/21.
  - A cold boot from that flash sends `A6 +40` at boot.

### Hooks: three 4-byte patches

| Address | Was | Now | Purpose |
|---|---|---|---|
| `0x104A11A8` | `101AE6BC` | `afl_evt` (`0x10660442`) | The lens event listener `0x104A115E` sets flag 0x10 for event 0xA0009 (posted after each `48` is stored). The call now goes to `afl_evt`, which makes the stock call and then sends A6 for the current lens |
| `0x104A459A` | `10387582` | `afl_boot` (`0x10660424`) | Boot A6 in `0x104A448E`: same arguments (sender, `param[2]`); sends `param[2] + shift` |
| `0x102F7D86` | `105BB8A0` | `g_afl_s4_vt` (`0x10662384`) | The Setup-4 page ctor installs a copy of its vtable with five overrides: BuildParts, GetDefaultFocus, OnFocusIn, OnFocusOut, OnKey |
| `0x10660000` | free | code, 0xDF8 bytes | `src/afl.c` (Softune C) |
| `0x10662000` | free | const, 0x8C4 bytes | GUI tables, ASCII−9 strings and message rows, the two vtables (generated `src/afl_gen.h`) |
| `0x107FFFF0` | FF | checksum word | main-section sum = 0 |

**Flash sectors touched (aflens alone): 4.**
- `0x102F0000` (UI code: the Setup-4 ctor);
- `0x104A0000` (camera-control code: both A6 hooks);
- `0x10660000` (free flash);
- `0x107F0000` (checksum).

The combined film-sim + aflens build adds film-sim's `0x10540000` and `0x10650000`, for 6 sectors.

### UI design

- **Why Setup 4.** It is a normal menu page, and its rows open sub-screens, which is exactly this pattern. The new row is built in the page's BuildParts from a second GUI table with id prefix 0x7AF0. It is linked into the up/down chain Format ↔ AF Fine Adjust ↔ tab bar.
- **Why not reuse the debug AF TEST screen.** Its class (`0x10593AF4`) has no visible sign: its "+/−" are type-17 parts that do not draw. Its range is ±120. Its other row drives A5, a factory AF test mode.
- **What the screen is instead.** A small screen of its own: a MenuScreen subclass with GUI table prefix 0x7AF1.
  - Its object is created once, when the Setup-4 page builds its parts. It is found again through the row label's text row pointer (GuiText `+0x68`), because the page has no spare field.
  - It is shown through App screen slot **0x3D** (the AF TEST slot) and occupies that slot only while on screen: `afl_open` swaps it in and its Leave puts the stock object back.
  - The debug AF TEST screen is therefore unchanged: same LCD CRC as stock after AF Fine Adjust was used [C sim, `test/debug_screen.sh`].
- **Why the first design was replaced.** It hooked the CPUCOM `0x48` jump table (sector `0x105D0000`) and enlarged the Setup-4 object (`0x10240000`). In the simulator the updater stalled on both sectors. That turned out to be a simulator flash-model bug (next section), but the event hook is simpler (no asm) and touches one sector fewer.

### Updater and a simulator fix

- **The bug.** With `-Dfwu`, the r17 flash model decodes the program-data write a second time as a command cycle:
  - data `xx98` at an address ending in `AA` turns on CFI mode, and DQ7 polling never ends;
  - `xxAA` at an address ending in `AAA` loses the next word, so verify fails and the update aborts.
- **The fix.** `test/sim-KxFlash.vs-r17.diff` (diff against `~/pentax-kx-hacks/sim/base/r17/KxFlash.java`) skips the store that the pc hook already completed. It is already merged in the r18+ `sim/src/KxFlash.java` (`hookedStore`); the diff is kept for reference only.
- **Results with the fix [C sim]:**
  - the stock fwupdate suite still passes;
  - the formerly stalling single-sector files for `0x10240000` and `0x105D0000` complete;
  - the aflens update passes (5 expects), and the DSP flash afterwards equals the mod image outside sectors 1–3.
- **Without the fix,** the aflens file aborts after the `0x102F0000` sector, because that sector holds `C1AA` at `0x102F0AAA`.
- **Not settled:** whether the real chip has any such quirk. Real AMD-style NOR treats the cycle after `A0` as data [L].

## Build

```
./build.sh            # -> decomp/build/aflens/FWDC206B.BIN          (sha1 bf33ca23…)
./build.sh combined   # -> decomp/build/aflens-filmsim/FWDC206B.BIN  (film-sim + aflens, sha1 1fffffc9…)
```

- **Where it runs.** Same pipeline as film-sim: Softune on the box in `~/kxdecomp-aflens`, borrowing `~/kxdecomp`'s Softune and Wine prefix read-only. The build waits while the box load is above 9.
- **What `finish.py` does:**
  - applies `patches.txt` (old bytes checked; new values like `{_afl_evt}` come from the linker map);
  - refuses any byte outside the expected ranges;
  - fixes the checksum and lists the changed sectors.
- **Then** encrypt and round-trip decrypt.
- **Code section padding.** The code section must be a multiple of 4 bytes. The NOP at the end of `afl.c` is there for that; `build.sh` fails if the size changes and the padding needs adjusting.

## Tests (`test/`, Mac, simulator r17 sources compiled privately) — all pass, 2026-11-06

| Script | What | Result |
|---|---|---|
| `static.sh` | both builds: decrypt = `kx_dec.bin`; checksum 0; body section = stock; every changed byte in the expected ranges; patch sites hold the map addresses; aflens bytes identical in both builds; film-sim bytes = its own build | 16/16 ok |
| `lens_switch.sh` | flash with `param[2]` = +15, 7/222 = +40, 7/223 = −60; boot with A, then B, unknown 7/291, no lens, A, zoom. A6 from the CPUCOM trace | mod: 55, 55 (boot) / −45 / 15 / 15 / 55 / none on zoom; stock: 15 at boot only. Same result on the combined image (`BUILD=aflens-filmsim`) |
| `ui_persist.sh` | menus → row → screen; RIGHT/LEFT/GREEN; OK; reopen; MENU cancel; power-off; cold boot; stock baseline | 11 LCD CRC expects pass (`ui.scn`); A6 +40 within 30M steps of OK, none after cancel; table saved; cold boot sends +40; flash diff vs stock run = only sector-1 bytes `0x2054–0x205B` (the stock run changes `0x44C4` too, as does the mod run) |
| `debug_screen.sh` | AF TEST debug screen after using ours | identical CRC 90160DF9 |
| `regress.sh capture` | scripted release, stock vs mod | JPEG byte-identical (5,381,290 B) |
| `regress.sh fwupdate` | camera's updater with `decomp/build/aflens/FWDC206B.BIN` | PASS with the flash-model fix; flash = mod image |
| `regress.sh combined` | film-sim's `test/sim_shoot.sh` (path substituted, not edited) on the combined image | 19/19 ok |
| `regress.sh runall` | `MAC=1 scenarios/run-all.sh "-Dfw=<aflens kx_main.bin>"` | ALL SUITES PASS (final build; also for the first build) |

- **`all.sh`** runs everything; outputs go to `decomp/build/aflens/test/`.
- **LCD CRCs:**

  | Screen | CRC |
  |---|---|
  | Setup 4 with the row | `0E3A5416` |
  | row focused | `34A9C35B` |
  | screen at 0 | `3266D04D` |
  | +40 | `BF954264` |
  | −20 | `81302123` |
  | +60 | `59DB1DD4` |

- **Screenshots:** `doc/s4row.png`, `doc/afl_p40.png`, `doc/afl_m20.png`.

## Not verified

- Anything on a real camera: the A6 sign, the real AF effect (the simulator has no AF sensor or lens model), and real `48` timing.
- The updater's success on a real camera.
- Whether any stock or service code ever writes camera-log words 20–28: [L] none, from the constant-index callers. The header and xsum would catch that.
- **Concurrency:**
  - The lens event handler and the UI read and write the store from different tasks without a lock. The worst case is one A6 sent with a stale value [L].
  - A6 is also sent from the UI task, as the stock debug screen does.
- **Third-party lenses** can share a LensType, and there is no serial number, so two copies of one model share a slot.
- **App fields.** The fields copied into the new screen object (`+0x34`, `+0x40`, `+0x50…+0x63`, `+0x80`) are copied from the stock slot-0x3D object. Which App code sets them was not traced.
- **Leaving without OK** (half-press, menu timeout) discards the edit. That is a choice, documented here.
