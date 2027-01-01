# xpan: XPan 65:24 JPEG size (K-x firmware 1.03)

Adds a fifth JPEG size, **XPan = 4288 × 1584 (65:24)**, the centre band of the normal 4288 × 2848 frame. It is chosen
in the normal menu, framed in live view, and played back without squashing.

**Status: runs on the camera since 2026-11-14** as part of `filmsim2-app-doom-xpan` (`cards/9-filmsim2-app-doom-xpan`,
SHA-1 `ffe0cda9…68c1`, see "Build"). First real frames (`xpan/ref/camera/2026-11-14-xpan`): IMGP1610 = XPan,
4288 × 1584 (SOF and EXIF), clean picture, screennail letterboxed with black bars over rows 122–357 exactly as in the
simulator; IMGP1611 = 12M afterwards, normal. So the plane-offset encode works on the real JPEG engine. Live view
shows the black masks on the real LCD; magnify (INFO) and leaving LV / switching back to 12M behave as intended
(user, 2026-11-14).

Tags: [C] confirmed (ran it in the simulator, or read the code), [L] likely, [G] guess. Details and evidence:
`notes/kx-xpan-mod.md`; names: `notes/kx-names-xpanmod.tsv`.

## What the user sees [C sim]

- **Menu:** Rec 1 › JPEG Recorded Pixels has five entries: 12M, 10M, 6M, 2M, **XPan** (`doc/menu_dropdown_xpan.png`).
  XPan is a text entry; the stock four are icons. The closed row shows "XPan" (`doc/menu_row_xpan.png`).
  The shots-remaining count follows the size (33 for XPan against 18 for 12M on the test card).
- **Capture:** a 4288 × 1584 JPEG. EXIF PixelX/YDimension = 4288 × 1584. The makernote is unchanged, as for every
  stock size.
- **Previews:** the 640 × 480 screennail and the 160 × 120 thumbnail show the same band, centred and letterboxed with
  black bars (`doc/screennail.png`). The rows are 122–357 and 30–89. Playback shows the right shape from the first
  screennail frame onwards (`doc/play_screennail.png`).
- **Live view:** when XPan is selected, the picture is letterboxed to the band: opaque black masks cover LCD rows
  0–93 and 330–423 of the 424-row view, the 236-row band (94–329) stays clear, whatever Show Grid is set to
  (`doc/lv_xpan_osd.png`, the OSD layer). Status icons and the exposure scale are drawn over the masks.
  `doc/lv_modes_mock.png` is a mock (the simulator's OSD over a real K-x frame; the simulator draws no live picture)
  of the three build choices: black masks (default), half-transparent masks with framelines, framelines only (the
  2026-11-12 behaviour). In magnified view (INFO) the masks are hidden with the stock grid. With XPan off, the stock
  grid is unchanged.
- **Instant review:** the band is centred on LCD rows 96–331 (the 3:2 picture area of a stock review is rows
  0–425), with black above and below (`doc/instant_review.png`). Until 2026-11-14 it sat at the top (rows 0–235).
- **Persistence:** the size is the stock setting 0x4F with value 41. It is saved at power-off like the other sizes and
  survives a cold boot.

## Not done / limits

- **INFO control panel and status screen:** these were not extended.
  - The panel cell shows the 12M icon while XPan is set.
  - The panel's own JPEG Recorded Pixels screen (Scr0159) offers the stock four; OK there replaces XPan.
  - The status screen shows no size icon (its table covers values 1–7 only) (`doc/status_screen_xpan.png`).
  - All of these behave gracefully [C sim]: no crash, correct shot counts.
- **Going back to stock:** stock 1.03 maps the unknown id 41 to 640 × 480. Choose another size before reflashing
  stock, or the camera shoots 640 × 480 JPEGs until the size is changed [C sim, `test/persist.sh`].

## How it works

Setting 0x4F already holds the GetImageSize id, and the capture copies it into each request. So XPan is simply id 41,
and only the places that cannot cope with it are changed.

| Where | Patch | What |
|---|---|---|
| `0x103D24F2` (10 B, 8 changed) | `LDI:32 #xpan_gis_dflt,R12; JMP @R12` | GetImageSize default case: id 41 → 4288 × 1584, else 640 × 480 as stock |
| `0x103DD974` (4 B) | CalcCenterCrop call → `xpan_fres_crop` | PrepFRes, stage 0B: for a 4288 × 1584 request, the IPU's quarter-size copy (out2, the source of both previews) is cut to the band before the letterbox is computed. Plane-offset mode also clears the resize flag `req+0x49` |
| `0x103DDCB0` (8 B) | `LDI:32 #xpan_tramp_jpeg,R12; JMP @R12` | PrepJpegEncode, stage 0D. Plane-offset mode moves the main descriptor `req+0x9D0` 632 rows into the developed planes, with height 1584. Then the preview bars are filled black, then the 3 replaced instructions run |
| `0x103D6D22` (4 B) | job-message ctor call in `BackEndContractor::PostResize` → `xpan_review` | Instant review: once the review job's descriptors are built (mode 3: screennail rows `req+0x840/0x842` 1:1 to the top of the 640 × 480 4:2:0 review buffer), an XPan window (236 rows) gets the buffer painted black and its destination moved down 96 rows. The top row is a multiple of 4 because the video layer scans every other row and reads chroma row 2·(line/2); a band starting on an odd panel line shows one line of wrong colour at each edge (seen in the simulator with 94) |
| `0x102DB2FA` (8 B) | `LDI:32 #xpan_lv_hook,R12; JMP @R12` | LvOverlay_LayoutGrid. With XPan the Show Grid flag is forced on for the stock call; afterwards the six grid `GuiRect`s are reused: lines 4 and 6 move to the band edges, 3 and 5 are hidden, 1 and 2 become the masks above and below the band (fill = ROM palette index 0x00 opaque black, or 0x10 half-transparent). Before each stock call, lines 1/2 get the stock colour back and XPan leftovers (line 3 hidden while 1, 2, 4 or 6 shows) are hidden, so XPan off or a gated call (magnify) leaves the stock grid state |
| `0x10591450/60/68/70` (4 × 4 B) | RecMenu1 vtable slots 0x110/0x120/0x128/0x130 | BuildParts adds the item; GetDefaultFocus, OnFocusIn and OnFocusOut handle value 41. The vtable is patched in place, so the RecMenu1 object (built at boot) needs no change |
| `0x10680000` | code, 0xBF4 B | `src/xpan.c` (Softune C plus two assembly stubs; the review code follows the stubs so every entry point of the card-9 image keeps its address) |
| `0x10682000` | const, 0x9C B | GUI table, "XPan" message row, `g_xpan_cfg` |
| `0x107FFFF0` | checksum word | main-section sum = 0 |

Every hook passes straight through unless the request size is 4288 × 1584, or setting 0x4F is 41 in live view and
the menu. With XPan off, captures are byte-identical to stock [C sim].

### Main image: no resizer at 4288 px (default)

- The stock 16:9 sizes crop with resizer B. Whether the real resizer B accepts 4288-wide lines is unknown [G].
- The default mode avoids it. The JPEG encoder reads the band in place, the same way the stock 3:2 path encodes 4288
  of the 4352 columns.
- **Switch:** `XPAN_RESIZER=1 ./build.sh` builds the stock-path variant (`decomp/build/xpan-rz/`). It is the same
  source with `g_xpan_cfg.use_resizer = 1`.
  - At `_g_xpan_cfg` (finish.log; 0x10682090 in the current build) the first byte is `use_resizer`, the second
    `lv_lines` (LV framing on/off), the third `crop_preview`, the fourth `lv_mask` (0 framelines only, 1
    half-transparent masks + framelines, 2 opaque black masks; `XPAN_LVMASK=n`, default 2).
  - In the simulator both modes give byte-identical JPEGs (3,045,886 B) [C sim]. The resizer copies 1:1 there.

### Flash sectors

| Build | Sectors rewritten by the updater |
|---|---|
| xpan | **5**: `0x102D0000` (LV overlay code), `0x103D0000` (capture code), `0x10590000` (screen vtables, data), `0x10680000` (free flash), `0x107F0000` (checksum) |
| filmsim-xpan | 7: the above + `0x10540000`, `0x10650000` |
| aflens-filmsim-xpan | 10: the above + `0x102F0000`, `0x104A0000`, `0x10660000` |

- No boot or updater sector is touched: not the 8 KB sectors 0–7, not `0x100F0000`, not the parameter sectors 1–3.
- **Power cut while a sector is rewritten** [C sim, `test/powercut.sh`]: **2 of the 5 sectors are fatal.**
  - `0x103D0000` (capture code, unavoidable: GetImageSize lives there) and `0x10590000` (the vtables) are both needed
    before the update check. A cut while either is rewritten leaves no MENU + card recovery.
  - The other three recover with MENU + stock card.
  - A way to drop `0x10590000` is sketched (not built) in `notes/kx-xpan-mod.md` §6.
- **Free flash:** film-sim uses `0x10650000`, aflens `0x10660000`, xpan `0x10680000`.
  - The in-progress `mods/autoiso` uses `0x10670000`, which is why xpan is not there.
  - No two of the three mods share a patch site, so all three combine.

## Build

```
./build.sh            # -> decomp/build/xpan/FWDC206B.BIN
./build.sh filmsim    # -> decomp/build/filmsim-xpan/FWDC206B.BIN       (film-sim + xpan)
./build.sh all        # -> decomp/build/aflens-filmsim-xpan/FWDC206B.BIN (film-sim + aflens + xpan)
XPAN_RESIZER=1 ./build.sh    # -> decomp/build/xpan-rz/  (main image through resizer B)
XPAN_LVMASK=1 ./build.sh     # live-view masks half-transparent (0: framelines only; default 2: opaque black)
../app/build.sh filmsim2-doom-xpan   # -> decomp/build/filmsim2-app-doom-xpan/  (the camera's card-8 image + xpan)
```

- **Camera combination:** `filmsim2-doom-xpan` (in `mods/app/build.sh`) is film-sim v2 + app launcher + Doom loader +
  xpan. Against the camera's current image (`cards/8-filmsim2-app-doom`, `263fed5c`) it differs only in xpan's five
  sectors; the film-sim, app and loader bytes are identical.

- **Pipeline:** the same as film-sim and aflens. Only the mods' C is compiled, with Softune on the box in
  `~/kxdecomp-xpan`. Everything else is assembled from the image.
- **`finish.py`:**
  - applies `patches.txt`, checking the old bytes; `{_symbol}` values come from the linker map;
  - refuses any byte outside the patch sites, the compiled sections and the checksum word;
  - fixes the checksum;
  - then the file is encrypted and round-trip decrypted.
- **Box:** reached as the ssh alias `kxbox`.
- **Section padding:** the code section must be a multiple of 4 bytes. `build.sh` toggles the `PAD` NOP at the end of
  `xpan.c` itself.

## Tests (`test/`, Mac, simulator r18 + `test/sim-r18.diff`)

| Script | What |
|---|---|
| `static.sh` | all three builds: decrypt = image, checksum, body section = stock, every changed byte allowed, hook operands = map, other mods' bytes = their own builds |
| `shoot.sh` | menu LCD CRCs; XPan shot (SOF + EXIF 4288 × 1584, screennail and thumbnail band rows, playback decode 4288 × 1584); XPan off: 12M and 10M shots byte-identical to stock |
| `lv.sh` | XPan: masks over LCD rows 0–93 / 330–423 and a clear band in the OSD layer; XPan off + Show Grid: OSD layer identical to stock |
| `persist.sh` | select, power-off, saved byte, cold boot (row CRC, 4288 × 1584 shot); for the record, stock firmware on that flash |
| `fwupdate.sh` | Pentax updater (`-Dfwu=true`) with the file; flash = mod image; erased sectors = changed sectors |
| `powercut.sh` | a power cut during each sector's rewrite: normal boot? MENU + stock card recovery? |
| `regress.sh` | `capture-suite.sh` and `xpan-suite.sh` on stock and on the mod image with the simulator diff |
| `all.sh` | everything; `BUILD=filmsim-xpan test/shoot.sh` runs a test on a combined image |

**Simulator diff (`test/sim-r18.diff`, against `~/pentax-kx-hacks/sim/src` = r18; both options are already in the r19 `sim/` — the file is kept for reference only).** Both options are opt-in; defaults are
unchanged.

- **`-DprobeMem=PC:REG:OFF:LEN[;…]`** (KxBoot): dumps memory at a register plus an offset when PC executes.
- **`-DshootReadyLevel=true`** (KxRelease): a full press while the DSP already holds ready (0x5A7.7) low starts the
  exposure at once.
  - **Why it is needed.** The stock release model only reacts to a new falling edge.
  - In the scripted menu → status → shoot sequence with XPan, the CaptureProcess re-arms (ready low) about 30 M steps
    *before* the press. In the same sequence stock re-arms after it.
  - The difference is a race in the release-block flags (`CaptureProcess+0x360` 0x4000/0x8000; notes §5).
  - A real body samples the level [L], and stock is ready at idle too.

## Before flashing (not now)

The flash-recovery plan comes first.

**Unknown until a camera runs it:**
- the menu and LV drawing on the real LCD;
- the plane-offset encode on real hardware: the JPEG engine reading from a mid-plane address [L, the stock 3:2 path
  already does it with a column offset];
- the updater's behaviour on a real camera.

## Results (2026-11-14, Mac, simulator r19 = r18 + `test/sim-r18.diff` already in) [C sim]

**Tests** (live-view masks version; capture code unchanged since 2026-11-12).
- **`static.sh`:** all checks ok for xpan, filmsim-xpan and aflens-filmsim-xpan (all three rebuilt).
- **`shoot.sh`:** 6/6 on xpan and on filmsim2-app-doom-xpan. XPan JPEG 3,045,886 B; XPan off: 12M 5,381,290 B and
  10M 4,225,836 B, byte-identical to stock.
- **`lv.sh`:** 2/2 on xpan and on filmsim2-app-doom-xpan (masks; XPan off + Show Grid = stock OSD).
  `lv_mask` 1 and 0 (config byte patched in a copy): dim masks over the same rows / framelines at layer rows 47 and
  165, as in the 2026-11-12 build.
- **`persist.sh`:** 4/4. **`fwupdate.sh`:** 3/3.
- **filmsim2-app-doom-xpan:** Doom `title.sh` 3/3, app `launch.sh` 7/7. Film-sim v2 `sim_shoot.sh`
  (`app/test/filmsim2_combined.sh`, now honours `BUILD`): Off, Presets 1–3, Digital Filter and the Daylight shots
  byte-identical to v2 alone; **Random differs**: Random seeds `rand()` from the system tick at capture
  (`0x1054AE46`: OS time service, then `srand(tick·100)`), and the xpan capture hooks shift that tick. On the
  camera Random is random anyway. The same test on filmsim2-app-doom (no xpan) passes fully.
- **Not run this round:** `powercut.sh` (sectors unchanged), `regress.sh`, aflens's own tests.
- **Not testable in the simulator:** leaving LV and magnify (stock hangs there too).

**SHA-1 of `FWDC206B.BIN`** (2026-11-14 evening, with the instant-review centring; `shoot.sh` now also checks the
review band at rows 96–331, passing on xpan and filmsim2-app-doom-xpan; `static.sh`, `fwupdate.sh`, `lv.sh`,
`persist.sh`, Doom `title.sh` and app `launch.sh` pass again):

| Build | SHA-1 |
|---|---|
| xpan | `a504dfe2941f9e7e2cc7e18499f4ca4356741e0f` |
| filmsim-xpan | `ebdd26c936e432ddc81535f2b46f9d794cc6919e` |
| aflens-filmsim-xpan | `27687ead21e194d9e75565d359725ec504fd53e5` |
| xpan-rz | `044b73517adca69d74cc99cecc142d0177e559ee` |
| filmsim2-app-doom-xpan (`mods/app/build.sh`, `cards/10-filmsim2-app-doom-xpan2`) | `c32e3b2c1e7a6a3d867d9f48a8f9dcf9a38f811f` |
| card 9 (running on the camera, review top-aligned) | `ffe0cda95d032874982207c7dd31dd93f23368c1` |
