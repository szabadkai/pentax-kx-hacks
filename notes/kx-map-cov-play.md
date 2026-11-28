# K-x DSP map: playback actions run on the box (round cov2, agent `cov-play`, 2026-11-06)

Names: [kx-names-cov-play.tsv](kx-names-cov-play.tsv) (188 rows: 34 new, 89 confidence raises, 84 renames/refinements). Workspace `~/pentax-kx-hacks/agents/cov-play/`. Tags: **[C]** seen in a run, **[L]** likely, **[G]** guess.

## 1. Set-up and how to re-run

- **Card and snapshot.** `scenarios/base_jpg.scn` starts from `state/idle420_configured_card.kxs` (configured camera, empty card), takes three JPEGs, presses PLAY and saves **`in/play1300.kxs`** at 1300M: playback of IMGP0003 with IMGP0001..3 on **`in/card_play.img`** (the kept card). On the box the master is `~/kxsim/agents/cov-play/run/card_play.img`; each variant gets a private copy `card_<name>.img`.
- **Runner.** `./batch.sh BATCH MSTEPS STATE -- scn...` writes `variants_BATCH.tsv`, copies the card on the box, runs `boxrun.sh cov-play src/ ...` with PARALLEL 3 and prints the CRCs. `EXTRA="-D..."` adds options; `CARD=` picks another base card. Scenarios come from `gen.py` (`all_scenarios`, `extra_scenarios`, `long_scenarios`; `pal(i)` opens palette item i, `filt(k)` selects filter k).
- **Analysis.** `cov.py` (new functions of a run), `attrib.py` (→ `attrib.tsv`: every new function and the runs that hit it; `attrib_summary.txt`), `handlers.py` and `cmdmap.py` (which runs hit each PlaybackService handler and request), `fn.py ADDR` (containing function and name), `sheet.sh` (contact sheets of the shots).
- **Simulator change (`src/`, diff `src.diff`).** The digital filters run their steps on a **second raw engine at 0x40065000**, which the r17 sim did not model, so every filter hung in its first preview. `KxRawProc` now also takes 0x40065000 (own register file; start bit self-clears; completion through the existing image-processor status/FR 38, bit 1). This is 3 lines in `KxDevices` plus `KxRawProc.is()`. The pixels are not modelled, so filter output is wrong (mostly green), but the control flow runs.
- **Batch D** also passes `-DjpegOverflow=false`. The thumbnail of a full-size filter result (160x120, with garbage pixels) overflows the 8 KB / 40 KB unit-0 buffers. Unit 0 does not enable the overflow IRQ, so JpegCodecService waited forever. With the option, the encode is truncated and completes.

## 2. Scenarios (all from `play1300.kxs` unless noted)

| Group | Scenarios (folder `out/<batch>/`) | What happens [C from the shots] |
|---|---|---|
| single view | `A/pb_idle`, `pb_next`, `pb_prev`, `pb_next3`, `pb_green`, `pb_av`, `pb_ok`, `pb_up` | RIGHT/LEFT change image (the 3 images are identical, so the CRC stays the same; coverage shows cmd2/cmd3). GREEN/AV/OK/UP do nothing visible |
| info | `A/pb_info1..3`, `pb_info_next`, `pb_info_hist_next`, `C/pb_brightdark` | INFO cycles histogram (RGB) → detailed info → no info → standard. Bright/Dark Area set on through the menu (alert not visible on the synthetic image) |
| zoom | `A/pb_zoom1`, `pb_zoom_max`, `pb_zoom_scroll`, `pb_zoom_out`, `pb_zoom_ok`, `pb_zoom_info`, `pb_zoom_green`, `C/pb_zoom_next`, `C/pb_quickzoom` | e-dial right zooms; arrows scroll; Quick Zoom x16 from the menu works |
| index | `A/pb_index`, `pb_index_more`, `pb_index_info`, `pb_index_nav`, `pb_index_back`, `pb_index_erase`, `pb_index_av` | e-dial left gives the index view; more clicks stay there. INFO opens "Multi-img Display Setting". OK opens the selected image. ERASE → Select & Delete deletes one (3 → 2) |
| delete | `A/pb_erase`, `pb_erase_cancel`, `pb_erase_all`, `pb_menu_delall`, `C/pb_erase_protected` | expect-files 2 / 3 / 0 / 0 PASS |
| exits | `A/pb_af`, `pb_half`, `pb_play_again`, `pb_lv` | AF and half-press go to the status screen. **LV starts live view from playback** (432 functions only here; out of scope, see Seen elsewhere) |
| playback menu | `A/pb_menu`, `pb_menu_slideshow`, `pb_menu_dispmethod`, `C/pb_menu_slideshow2` | Tab ▶1 has Slideshow, Playback Display Method (Bright/Dark Area, Quick Zoom), Delete All Images |
| palette (DOWN) | `B/pp_rotate`, `pp_rotate_down`, `pp_resize`, `pp_resize_small`, `pp_crop`, `pp_crop_adjust`, `D/pl_crop`, `B/pp_slideshow`, `pp_compare`, `pp_rawdev`, `pp_indexprint`, `pp_indexprint_layout`, `D/pl_indexprint`, `pp_protect`, `pp_protect_all`, `pp_dpof`, `pp_dpof_all`, `pp_exit` | Palette order (4x3 grid): Image Rotation, Digital Filter, Resize, Cropping / Slideshow, Image Comparison, RAW Development, Index / Protect, DPOF. Resize and crop save a new file (PASS) |
| digital filters | `B/df_<filter>` ×16, `df_combo`, `df_param`, `df_cancel`; `C/dl_*` (hung, see §6), `D/dl_<filter>` ×13 (long, saved) | List = 2×8 grid, row-major: Toy Camera, Monochrome / Retro, Color / High Contrast, Soft / Extract Color, Star Burst / Water Color, Fish-eye / Pastel, Slim / Miniature, HDR / Base Parameter Adj, Custom |
| RAW base | `base_raw/base_raw` (from idle420) | Rec menu → File Format → RAW+ is set, but the release never arms (§6) |
| exploration | `b1/v_*`, `x1/x_pal_*`, `x2`, `x3/x_flist_*`, `p1/p_filter_probe`, `E/x_recmenu`, `E/x_infopanel` | Screen discovery; also counted in the coverage |

## 3. PlaybackService commands (handler = jump table `0x105F1B0C`) [C unless marked]

| cmd | Handler | Action (scenarios) |
|---|---|---|
| 1 | Request `0x1046B3A0` | show current image again after a view change (L) |
| 2 / 3 | Requests `0x1046B41A` / `0x1046B456` | next / previous image (pb_next, slideshow / pb_prev, pp_rawdev) |
| 4 | Request `0x1046B492` | multi-image view (index, comparison) |
| 7–10 | | run in almost every action (generic set-up and redraw; map-play's descriptions stand) |
| 11, 13 | `0x1047B7BA`, `0x1047BE0A` | **not reached** |
| 12 | `0x1047B808` | index draw, once per cursor move or layout change (L) |
| 14 / 15 | `0x1047C200` | delete current / delete all |
| 16 | `0x1047C41C` | Select & Delete (index) |
| 17 / 18 | `0x1047C310` | protect current / protect all |
| 19 / 20 | `0x1047C618` | DPOF all images (cmd 20 ran; cmd 19 [G] clear all) |
| 21 / 22 | `0x1047C744` / `0x1047C83E` | DPOF single: set (at OK) / get (when the screen opens, L) |
| 23 | `0x1047C872` | rotate image |
| 24 | `0x1047AD98` | redraw of the view at a new region or overlay: zoom, INFO detail/none, after palette/filter/index (L) |
| 25 / 26 / 42 | `0x1047CA4E` / `0x1047D608` / `0x10484B42` | digital filter: preview of the highlighted filter / Save as / enter the filter screen |
| 27 | `0x1047DB3C` | resize: Save as |
| 45 / 28 / 29 | `0x1048504C` / `0x1047DF30` / `0x1047E51A` | cropping: enter / OK on frame (L) / Save as (L). **Correction:** map-play had 45 as digital filter |
| 33 | `0x1047F484` | INFO display mode |
| 34 | `0x1047FE44` | image comparison |
| 39 | `0x10480270` | **index print** ("Create an image"). **Correction:** map-play had it as the index view. IndexProcessPipeService (`0x10456450`) runs only here |
| 41 | `0x10482A04` | index view entry / layout set (L) |
| 30–32, 35–38, 40, 43, 44, 46 | | **not reached.** Likely RAW development (no RAW on the card), movie playback/edit (no AVI), and slideshow/compare sub-steps [G] |
| "47" | `0x10468230` | **Not a handler.** It is called from more than 10 sites, including UI code; it is a rect helper (`PlaybackService::CalcRect` [G]) |

Each Request_cmdN has exactly one UI proxy, `PlaybackUi::Request*` (0x1026A960..0x1026C936); the ones that ran are named in the TSV. Enter/Leave: `0x1026B764` / `0x1026B792`.

## 4. Digital filters: map-filter's classes confirmed

Each filter's Execute ran only once its own list entry was reached. Path: OnCmd42 (enter), then per highlighted entry OnCmd25 → `0x1047D3FC` → `RunDigitalFilter 0x10474EF8` → `CallDigitalFilter 0x104672DA` → `DigitalFilterService::OnMessage 0x103AB204` (0x1100001) → filter Execute. Save as: OnCmd26 → full-size filter → JPEG encode → file. **11 of 13 long runs wrote the file** (14 SD writes each); FishEye and Star Burst did not save (§6).

| Menu entry | Class (Execute) | Note |
|---|---|---|
| Toy Camera | ToyCamera `0x1051790A` | |
| Monochrome | Monotone `0x10502F14` | |
| Retro | Retro `0x10503BAC` | |
| Color | Color `0x105416EA` + Custom 3x3 `0x105003CC` | |
| High Contrast | HighContrast `0x10541B2E` | |
| Soft | SoftFocus `0x105414E4` | |
| Extract Color | ExtractColor `0x10502020` | |
| **Star Burst** | **"Cross" `0x104FD452`** | renamed DigitalFilterStarBurst |
| Water Color | WaterColor `0x10506B06` | |
| Fish-eye | FishEye `0x105418F0` + StepDistortion, DistortMap* | |
| Pastel | Pastel `0x105033D2` | |
| **Slim** | **no DigitalFilterService class**: `PlaybackService::FilterSlim 0x104751AC` | double-precision ratio + Resizer cmd6 |
| Miniature | Miniature `0x1050C9F8` | |
| HDR | Hdr `0x10502596` | |
| **Base Parameter Adj** | **"BaseMake" `0x104FC0FA`** | renamed DigitalFilterBaseParamAdj |
| Custom | Custom `0x104FF3F2` (+ StepInvertColor) | |

- **AfterCare** runs after every filter except the Toy Camera and Monochrome previews.
- **Never ran:** FreeRectRotation `0x10515490` (not even for crop; probably crop with a non-zero rotation angle [G]), Bubble `0x10515E28`, FilterDustAlart, CombineHighDynamicRangeImage (capture HDR).
- **Engine:** the 0x10E0 service that the filters drive is **`PipeSvc10E0B::Execute 0x103BA0F8`** (task 27; replies 0x307000N). It uses **raw engine channel 1 at 0x40065000** (probe: `RawEngine_Program` base register = 0x40065000). The ISR `0x103E9CCE` maps source 0x80000003 status bit 0 → event 0x2030001 (engine 0x40061000) and bit 1 → 0x2030002 (0x40065000).

## 5. Coverage

- **Before:** r1 = 8,122 of 28,727 functions (28.3%).
- **After merging r1 with my 135 runs:** **10,285 (35.8%), +2,163 functions, +661 KB**. `coverage.tsv` in my folder; `merge.txt` has the per-run "only here" counts.
- **New functions** (vs r1 + base_jpg + pb_idle, `attrib.tsv`) grouped by the one family that ran them:

| Family | Only here | Touched |
|---|---|---|
| LV from playback | 432 | 516 |
| digital filters | 258 | 517 |
| index view | 153 | 270 |
| DPOF | 142 | 234 |
| delete | 91 | 297 |
| crop | 83 | 262 |
| index print | 78 | 208 |
| info display | 77 | 177 |
| compare | 59 | 152 |
| zoom | 36 | 165 |
| playback menu | 28 | 223 |
| rotate | 24 | 167 |
| protect | 24 | 153 |
| resize | 23 | 220 |
| rawdev (no-RAW path) | 19 | 104 |

- **Screens named by their run** (Scr03xx classes): 0307 zoom, 0304 detailed info, 0332 index view, 0310 Select & Delete, 0313 delete confirm, 0314 delete all, 0315/0316/0317 protect, 0318/0319/031A DPOF, 0321 cropping, 0339 crop settings, 032D Save as, 031B/031C slideshow run/settings, 0323 index print, 0301/0333 RAW development, 0306 rotation.

## 6. Failures and limits

- **Batch C `dl_*`** (stock src without `-DjpegOverflow=false`): every full-size save hung in JpegCodecService (`0x103AE246`), "BUFFER FULL (irq not enabled)". Kept for coverage; the batch D re-runs completed.
- **Batch D `dl_*`** report INCOMPLETE because MSTEPS 4500 ended before the final `expect-files` line. The SD writes and the redrawn playback screen show the file was saved for 11 filters. **Star Burst:** its preview (7.6 KB CPU Execute) keeps the UI busy, so the key presses after it are not taken within 300M; no save. **Fish-eye:** no save within the limit.
- **`pp_indexprint`/`pl_indexprint`:** "Data being processed" never finishes within 3500M; no file. IndexProcess/0x103A39F8 run [cause not chased].
- **`pp_crop_adjust`:** GREEN reset plus OK did not reach Save as.
- **RAW development:** the RAW+ setting works, but the release never arms ("DSP never signalled ready (0x5A7.7)"), even with the cp3_play OK workaround. Only the "No image can be processed" path ran. Cmds 30–32 are untested.
- **`pb_menu_slideshow`:** stuck in the Interval drop-down (key script); `pb_menu_slideshow2` runs the slideshow.
- **`pb_erase_protected`:** stayed on the Protect dialog, so the "protected" erase message did not run.
- The highlight alert (Bright/Dark Area) cannot show on the synthetic colour-bar image.

## 7. Open questions

- Cmds 11, 13, 19, 30–32, 35–38, 40, 43, 44, 46: a RAW file on the card (RAW capture in the sim) and an AVI clip would name most of them.
- cmd 12 vs 41 split in the index view; cmd 24 exact role.
- FreeRectRotation: try cropping with a non-zero rotation angle (crop INFO page).
- Why the index print never completes (the 0x103A39F8 service with `floor`, as Star Burst also uses).
- A real model of the 0x40065000 engine operations (the modes in `RAWPROC@40065000` lines: ctrl 40A1, gains +0x22..) would make the filter output meaningful.

## Seen elsewhere

- `pb_lv`: LV in playback starts live view: 432 functions only there, including `Scr015D_LiveViewMsg`, LvOverlay_Update and `Movie::FinishShort` (xpan / live-view session).
- `FatDrive::RmDir`/`pc_rmdir` run when the last image is deleted: the empty `100_1105` folder is removed (pb_erase_all, pb_menu_delall).
- DPOF set and delete runs also call `FileSys::Delete` (AUTPRINT.MRK rewrite [G]).
- `-DjpegOverflow` default: unit-0 small encodes have no overflow IRQ enabled; with real pixels this probably never overflows, but any sim run with unmodelled pixels can hang the same way.
