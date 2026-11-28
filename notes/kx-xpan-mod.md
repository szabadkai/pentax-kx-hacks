# K-x XPan 65:24 mod (agent "xpanmod", 2026-11-11/12)

Tags: **[C]** ran it in the simulator or read the code, **[L]** likely, **[G]** guess. Simulation and analysis only:
nothing here has been flashed, and nothing is meant to be flashed before the flash-recovery plan.

- **Mod:** `decomp/mods/xpan/` (README, `build.sh`, `src/xpan.c`, `patches.txt`, `test/`).
- **Builds:** `decomp/build/xpan/`, `decomp/build/filmsim-xpan/`, `decomp/build/aflens-filmsim-xpan/`, and the
  resizer-B variant `decomp/build/xpan-rz/`.
- **Names:** `kx-names-xpanmod.tsv`.
- **Workspace:** `agents/xpanmod/`: simulator copy `src/` = r18 + the diff, `re/` with disassembly helpers, `scn/`
  scratch scenarios.

Builds on `kx-map-xpan.md` (the earlier groundwork). Corrections to it are marked **(corr.)**.

## 1. Design: setting 0x4F = 41

**Why 41 [C].** Setting 0x4F holds the GetImageSize id, and BackEndReq_CopyCameraSettings copies it into every
capture request. A new value 41 therefore needs no new storage. Stock GetImageSize is a switch on 0..40 whose default
(640 × 480) also takes every id ≥ 41.

**Every reader of 0x4F was checked [C code].** Each one is a bounded switch or table with a default, so 41 is harmless
wherever it is not handled:

| Reader | Behaviour with 41 |
|---|---|
| 05 settings frame to the body (`0x1036B534`) | maps 2/4/7 → 0/1/2, anything else → 3, so XPan = the 12M code |
| PTP/remote property converters (`0x1049A9D0..0x1049AA4C`) | default index |
| Status-screen icon (`0x1022DCA6`) | `value-1 < 7`, so no icon |
| Estimators `0x103D253E` / `0x103D2702` | special-case only the small ids; 41 takes the generic W·H path through GetImageSize |
| Remaining shots | 33 against 18 for 12M [C sim] |
| JPEG main output buffer | scales with the estimate: 3,923,968 B against 7,055,872 B, the same headroom ratio as stock [C sim] |

**The option list → id map (traced, was open) [C].**
- Rec 1's drop-down items are GUI parts `0x0E80004B..4E` (type 2 icons 0x1CE/0x1C8/0x1CA/0x1CC) inside container
  `0x0E800009`, with frame `0x0E800056`.
- `sub_101C060A` (OnFocusIn/Out of the pixels row and items) maps item → value **1/2/4/7** into the pending byte
  `this+0xA4`.
- `sub_101C05D6` maps the committed value `this+0xA1` → item for GetDefaultFocus. That is also what the closed row
  shows.
- `Commit_JpegPixels` `0x101C090A` writes `+0xA4` to setting 0x4F.
- The INFO panel uses a separate screen, Scr0159 (App slot 0x27), with its own four parts.

**Menu item [C sim].** In place in the RecMenu1 vtable `0x1059133C`, four slots are wrapped:
- **BuildParts:** registers a GUI table (ids 0x7A50xxxx); creates a type-6 text "XPan" plus a type-4 highlight bar at
  (464, 368); adds it to the container with SetShiftInfo index 4; links 2M ↔ XPan ↔ 12M; resizes the frame to 164 × 244.
  - `GuiComponent::SetSize` crashes on the t13 container itself, which has no drawable at +0, so only the frame is
    resized.
- **GetDefaultFocus:** value 41 → our item.
- **OnFocusIn / OnFocusOut:** do for our item what `sub_101C060A` does for the stock items, with value 41.
- The vtable is patched rather than the constructor: RecMenu1 is built at boot, and the vtable patch also works with
  the simulator's boot snapshot.

## 2. Capture path [C sim]

**Plane descriptors.** `{u32 kind, Y, Cb, Cr, u16 W, H, Ystride}`, chroma 4:2:2 at stride/2.

| Offset in the request | Plane |
|---|---|
| `+0x9B4` | IPU out2: 1072 × 712, stride 1088, Y `0xCF051000` |
| `+0x9D0` / `+0x9EC` | main: 4288 × 2848, stride 4352, Y `0xCD860800` |
| `+0xA08` | screennail: 640 × 480, Y `0xCF048800` |
| `+0xA24` | thumbnail: 160 × 120 |

**Stages.**
- **0B, PrepFRes `0x103DD886`:** builds the FRes job (pointers to all the descriptors). It computes the screennail
  letterbox with CalcCenterCrop(out2, screennail) → `req+0x840` (top) and `+0x842` (rows). The thumbnail values
  `+0x844` and `+0x846` are halves of those.
- **0C:** SetupResizeJob.
- **0D, PrepJpegEncode `0x103DDCB0`:** main = `+0x9D0`.

**CalcCenterCrop `0x103C8272`** computes the *destination* letterbox rows: `s = srcW·256/dstW`,
`rows = (srcH·256/s) & ~1`, `top = (dstH − rows)/2`.

**XPan request = output size 4288 × 1584** (only id 41 gives height 1584). For such a request:
- **Stage 0B:** out2 is cut to its centre 396 of 712 rows (Y/Cb/Cr + 158 rows). Both previews and the stock letterbox
  values then follow automatically: screennail rows 122–357, thumbnail 30–89.
- **Plane-offset mode:** the resize flag `req+0x49` is cleared in stage 0B, before stage 0C reads it. In stage 0D the
  main descriptor `+0x9D0` is moved 632 rows down with height 1584.
  - The encoder log shows `4288x1584 … Y=CDB00000/4352` (= `0xCD860800 + 632·4352`).
  - No resizer B job runs.
- **Resizer mode (`-rz`):** resizer B copies 4288 × 1584 1:1 from the same band
  (`src=0DB00000 sstride=4352 → dstride=4288`). The JPEG is byte-identical to the plane-offset one in the simulator.
- **Black bars.** **out2 lies inside the screennail's own Y plane memory** (`0xCF051000 = 0xCF048800 + 0x8800`):
  FRes downscales in place. A pre-fill of the bars therefore destroys FRes's source (seen: corrupted top rows).
  - The mod fills the bars in stage 0D, after FRes.
  - Stock bars in the simulator are left-over memory (green/garbage) as well: the real fill mechanism is not modelled,
    or is hardware [G]. The mod fills only for XPan.
- **XPan off:** 12M (snapshot) and 10M (menu) shots are byte-identical to stock: 5,381,290 B and 4,225,836 B.

## 3. Live view [C sim]

`LvOverlay_LayoutGrid` `0x102DB2FA`:
- **Gates:** `this+0x33C` = setting 0x73 Show Grid (copied at Enter); `0x102D31CA` (magnify) and `this+0xAC`. A gated
  call with show = 1 returns without touching the lines.
- **Layout runs only while line 1 is hidden** (`GuiComponent::IsVisible` `0x101B1AF0` = byte +8); otherwise the six
  lines are only shown again.
- **Lines:** six type-3 `GuiRect` parts `0x015D0001..6`, fill palette index 0x10 (half-transparent black). Vertical
  lines 1–3 at `cx − W/2 + W/4·k − 1`; horizontal lines 4–6 at `cy − H/4 − 1`, `cy − 1` and `cy + H/4 − 1`. Here
  cx = `+0x30A`, cy = `+0x30C`, W = `+0x300` (640), H = `+0x302` (424), length `+0x304`. Show/hide = vslot 0x08.
- **`GuiRect` [C code]:** the part's drawable is at part+0; drawable `+0x3C` = fill palette index (setter vslot 0x80
  `0x101B7404`, getter 0x88), `+0x3E/+0x40` = w/h (`0x101B7410`). Part vslot 0x10 = SetPosition(Point *), Point and
  Size are `{u32, u32}` (`0x1036C148`, `0x1036C8C4`); `GuiComponent::SetSize` `0x101B3024` also sets the dirty byte
  +9. ROM palette (`0x10645B08`): 0x00 opaque black, 0x10 the only half-transparent black, 0x7F transparent.
- **The mod's hook (2026-11-14 version):**
  - pre: lines 1/2 get line 3's colour back (no-op in the stock state); XPan leftovers (line 3 hidden while 1, 2, 4
    or 6 shows; the stock grid shows all six or none) are hidden, which also makes the stock layout run; for XPan the
    grid flag is forced on.
  - post (XPan, and only if line 3 became visible, i.e. the stock gates let the grid show): lines 3 and 5 hidden;
    lines 4/6 placed at band top − 1 and band bottom − 1 (W × 2); lines 1/2 placed as the masks
    `(x0, y0, W, top − y0)` and `(x0, bottom, W, y0 + H − bottom)` with fill 0x00 (`lv_mask` 2, default; lines 4/6
    hidden) or 0x10 (`lv_mask` 1); `lv_mask` 0 hides 1/2 (framelines only, the 2026-11-12 look).
  - The 2026-11-12 version instead laid the grid out with H = 2 × 236; dropped because a gated or skipped layout could
    leave lines at the wrong place.
- **Result:** band = LCD rows 94–329 (236 rows = 424 · 1584/2848 rounded to even). OSD layer rows (LCD/2): masks 0–46
  and 165–211, band 47–164. Status icons and the exposure scale are drawn after the grid parts, so they sit on top
  of the masks.
- **Not testable in the simulator:** leaving LV (stock also hangs: black screen, no key response) and magnify (stock
  also stops responding after the third INFO press), so XPan → other size → LV again and magnify on/off were checked
  by reading the code only [L]. **Camera 2026-11-14 [C]:** masks show on the LCD, magnify works, switching back to
  12M leaves no masks.
- **Simulator caveat:** the r18/r19 simulator draws no live picture in LV (the video layer stays black, stock
  `lv_press` too), so the test reads the OSD layer.

## 4. Persistence and stock fallback [C sim]

- **Saving:** power-off (`70 00`) writes flash sector 2. Byte `0x4477` (settings image `0x428 + 0x4F`) = 0x29.
- **Cold boot from that flash:** no reset of the value. The menu shows XPan and the shot is 4288 × 1584.
- **Stock firmware on that flash** shoots **640 × 480** (stock default case). Reflashing stock needs the size set to
  something else first.

## 5. Simulator finding: release timing [C sim]

- **What happens.** In the scripted sequence menu → MENU → status-screen OK tap → full press, the XPan image arms the
  release about 30 M steps before the press, and the edge-only release model then waits forever. Stock arms after the
  press.
- **Where it happens.** In `CaptureProcess` (`this+0x360`):
  - bits 0x4000/0x8000 block arming;
  - they are cleared at `0x10403A00` when an event arrives with `+0x3B4 ≥ 1`;
  - stock sets 0x8000 again at 840.39 M (`0x10403F98`) just before that clear. Under XPan the event order differs by
    a few hundred thousand steps.
- **Why it is not a fault.** A real body samples the ready level [L], and stock is also ready at idle (730 M).
- **Simulator change.** `-DshootReadyLevel=true` (`test/sim-r18.diff`, opt-in) starts the exposure when the line is
  already low at the press.
- **Other note.** With the Mac loaded, a long IPU job can trip the 2 s stall detector; use `-DstopIdle=300`.

## 6. Updater and power cuts [C sim]

**Updater.** Pentax's updater (`-Dfwu=true`) accepts `decomp/build/xpan/FWDC206B.BIN`:
- it erases and programs exactly `0x102D0000`, `0x103D0000`, `0x10590000`, `0x10680000` and `0x107F0000` (flash log);
- the DSP flash afterwards equals the mod image outside sectors 1–3.

**Power cut 0.2 M steps after each sector's erase** (`test/powercut.sh`, summary
`decomp/build/xpan/test/powercut/summary.txt`):

| Sector | Content | Normal boot after the cut | MENU + stock card after the cut |
|---|---|---|---|
| `0x102D0000` | LV overlay code | status screen | prompt, update restores stock |
| `0x103D0000` | capture code (GetImageSize, PrepFRes, PrepJpegEncode) | **dead** | **no prompt (dead before the update check)** |
| `0x10590000` | screen vtables (data; RecMenu1 slots) | **dead** | **no prompt** |
| `0x10680000` | xpan code (free flash before) | status screen | prompt, update restores stock |
| `0x107F0000` | padding + checksum word | status screen | prompt, update restores stock |

**Fatal sectors: 2 of 5.**
- **`0x103D0000`** holds GetImageSize, SetOutputSize, PrepFRes and PrepJpegEncode, so every size change has to touch
  it. It is also executed before the update check, so a cut there is fatal. This is the same class of risk as
  film-sim's `0x10540000`: one 64 KB sector, a fraction of a second of real erase and program time [G].
- **`0x10590000`** (vtables) is also needed before the update check.
  - **Why it was used.** The RecMenu1 vtable slots are the four menu hooks, chosen because the vtable is data and the
    RecMenu1 object is built at boot.
  - **Possible reduction, not built and not tested.** Keep the menu item's code paths in RecMenu1's own sector
    `0x101C0000`:
    - put a trampoline in the 2-byte stub `0x101C05D4` that Enter calls after BuildParts, for "create the item once";
    - replace the value → item map `0x101C05D6`;
    - give the new item its own focus listener object instead of the screen's OnFocusIn/Out.
  - Whether `0x101C0000` is itself needed before the update check was not measured.
- The cuts land 0.2 M steps after each erase, about 3 % into programming. For `0x102D0000` the start of the sector
  was therefore already back, which includes the Scr015D constructor; a cut a little earlier could behave
  differently [L].

## 7. Open

- INFO panel cell (shows 12M), the panel's Scr0159 list, the status-screen icon: not extended.
- ~~Instant review top-aligned~~ **done 2026-11-14:** see §8.
- Real-hardware unknowns:
  - resizer B at 4288 px (only the `-rz` variant needs it) [G];
  - the JPEG engine reading a mid-plane start address [L];
  - the real screennail border fill [G].
- RAW+JPEG with XPan was not tested; whether the PEF's embedded preview takes the band is [G].

## 8. Instant review centring (2026-11-14) [C sim]

- **`BackEndContractor::PostResize` `0x103D6B4A`** (this, review buffer descriptor, mode). In a shot the mode is 3
  [C sim probe]. It builds on its stack a src descriptor = the screennail planes with window top `req+0x840`, rows
  `req+0x842` (desc +0x18 = top row), and a dst descriptor copied (`0x103A3806`) from the review buffer
  `{2, Y CF69F000, Cb CF6EA000, Cr CF6FCC00, 640, 480, 640}` (4:2:0: chroma 320 × 240) with H scaled to
  `480 · rows / 480`, i.e. 1:1, at the top. Mode 2 also sets dst +0x18 = full − rows. Then it posts 0x708005.
- **Engines [C sim log]:** Y = 2D copy (GFX op 6) 640 × rows from the screennail row `top`; Cb, Cr = resizer B
  320 × rows/2 with vertical step 0x200 from the 4:2:2 screennail chroma. Afterwards the review buffer is copied
  (GFX) into the video frame `0x0F308400`.
- **Makernote:** `PreviewImageBorders` (Pentax 0x003E) = 122/122 for XPan, 28/28 for 12M (real camera files), so
  `req+0x840/0x842` must not be rewritten for the review; the hook changes only PostResize's local dst copy.
- **Hook:** the LDI:32 operand at `0x103D6D22` (the job message's ctor `0x101AE228`, r4 = fp − 0x14). `xpan_review`
  requires fp − 0x5C == the src copy (true only on the paths that built it), dst W/H = src W/rows, dst +0x18 = 0, dst Y
  = buffer Y, rows = the XPan row count for the width. Then: buffer rows outside the band black (Y 0, C 0x80; CPU),
  dst Y/Cb/Cr += 96 rows.
- **Chroma siting [C sim display; L hardware]:** the video layer scans every other luma row and reads chroma row
  2·(line/2) (`KxDisplay` video path: `(sy >> 1) · Cstride` with Cstride = 2 rows). With top = 94 (panel line 47)
  the edges showed one panel line of luma with neutral chroma and one of chroma on black, although the buffer itself
  was right (`expect-mem` dump). Top = 96 (line 48) fixes it; stock images always start at line 0.
- **Sectors from card 9:** `0x103D0000` (3 bytes; fatal on a cut, simulator), `0x10680000`, `0x107F0000`. The new C
  sits after the asm stubs so no other hook operand moves.

