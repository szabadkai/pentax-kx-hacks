# K-x 1.03 menu crawl with function coverage (round cov2, agent `cov-menu`, 2026-11-06)

Tags: [C] seen in a simulator run (coverage, probe or screenshot), [L] likely, [G] guess.
Workspace `~/pentax-kx-hacks/agents/cov-menu/` (scenarios, variants, coverage, tools). Names: `~/pentax-kx-hacks/notes/kx-names-cov-menu.tsv`.

## 1. Method

- **Start state:** every variant loads `state/idle420_configured_card.kxs` (configured camera at the status screen, empty card; copied to `in/idle420.kxs`) with a private copy of `sim/sd/card.img` and of `eeprom_configured.bin`. Sources: `~/pentax-kx-hacks/agents/cov/src17` (r17 + `KxCov`), unchanged.
- **Recorders per run:** `-DfnCov` (function hits, first step, call edges) and three probes: `App::ChangeScreen` `0x1024FDB0` (r5 = App screen index), `CamSettings::Set` `0x103CF07C` and `settings_set` `0x10379BB6` (r5 = setting id, r6 = value, rp = writer). `py/attr.py` turns them into `events.tsv` (every screen change and settings write, with the scenario step it belongs to).
- **Menu model** (from screenshots, `out/x/x_tabs/t*.png`): MENU opens Rec 1 with the tab bar focused; RIGHT = next tab (order 2,3,4,5,6,7,8,9,10,12,13,14,15 = Rec1-4, Play1, Setup1-4, C.Fn1-4, wraps); DOWN enters the rows, greyed rows are skipped; RIGHT on a row opens its drop-down or sub-screen; OK commits; MENU cancels/backs out. **Closing the menu only redraws the status screen after the next body-CPU `43` frame** (same effect as the dial-change note in README): scenarios send `send 43 00…` after MENU, otherwise the next key is eaten as a wake-up and the LCD keeps showing the menu.
- **Attribution (`py/attr.py` → `attr.tsv`):** a function hit by the idle baseline (`idle`, 900M with no keys: 136 functions) is background. Otherwise: `only` = one variant; `row` = all variants of one menu row (row walk + its value variants); `tab` = one tab / the panel / the four-way family; `multi` = more. Every function also gets the **screen that was current at its first hit** (last `ChangeScreen` before `first_step`) and whether all variants agree; this separates page code from the tabs that navigation passes through. `first_action` = the next screenshot after the first hit, i.e. the key that triggered it.
- **Names (`py/names.py`):** (1) a function in a screen class's vtable (MenuScreen layout, slots shared by several classes excluded) that runs only for that page/row, or always first while that screen is current → `Class::<slot name>` [C]; (2) existing L/G `Scr*` names confirmed the same way → C; (3) unnamed functions inside a class's code range, called from the class and attributed to its screen → `Class::sub_ADDR` [L]; (4) class renames where the run shows what the screen is (section 4); (5) settings writers from the probes → `CamSettings::Set_<setting>` [C].

## 2. Scenarios and runs (all PASS, 443 runs, about 2 h 15 min of box wall time at PARALLEL 3)

Regenerate with `python3 py/gen.py rows|panel|fourway|values|extra|commit`; run with `./waitrun.sh variants_X.tsv 1100 out/X` (waits for box load ≤ 9, copies a fresh card/flash per variant on the box, then `boxrun.sh`). Analysis: `py/attr.py out/rows out/pf out/values out/values_p1 out/extra out/commit` → `attr.tsv`, `events.tsv`; `py/settings.py` → `settings_map.tsv`; `py/names.py` → names TSV; `py/report.py` → the row table; `py/steps.py out/R/VARIANT` = per-key attribution inside one run; `tools/mont.sh` = screenshot contact sheets.

| Family | Variants file → out dir | Runs | What each run does |
|---|---|---|---|
| explore | `explore*.tsv` → `out/x*` | 7 | tab walk (`x_tabs`: one shot per tab), drop-down/C.Fn/INFO/four-way/sub-screen probes that fixed the key model |
| `idle` | `variants_rows.tsv` → `out/rows` | 1 | 900M with no keys = background baseline |
| `pTT_<tab>` | same | 13 | page baseline: open the tab, focus every row, open nothing |
| `pTT_<tab>_<row>` | same | 63 | every enabled row: open it (RIGHT), DOWN x8, RIGHT, LEFT, MENU; no OK. One shot per key |
| `i_rRcC`, `i_panel` | `variants_panel.tsv` → `out/pf` | 16 | INFO control panel: go to a cell, OK opens it, RIGHT x6, DOWN x2, OK commits, INFO closes |
| `w_*`, `v_4w_*` | `variants_fourway.tsv` → `out/pf` | 42 | four-way UP/RIGHT/DOWN/LEFT/OK walks (+ e-dial/Av/Green), then one variant per value: open, move v, OK, status |
| `v_<tab>_<row>_<n>` | `variants_values.tsv` → `out/values` (+ `values_p1`) | 265 | one per setting value: drop-downs (54) and C.Fn values (55): RIGHT, DOWN x n, OK, leave, status (+ INFO panel for drop-downs); sub-screen operations (156): every toggle/list value of Custom Image, D-Range, Digital Filter, Multi-exposure, Movie, Live View, Status Screen, Instant Review, Green Button, Memory p1/p2, Playback Display, 20 languages, Date, World Time, Beep, Brightness, LCD colour, Copyright, and the "do it" actions Reset, Pixel Mapping, Dust Removal, Sensor Cleaning, Format, Reset C.Fn, Multi-exposure start |
| `i_left1..7`, `x_lens_*` | `variants_extra.tsv` → `out/extra` | 10 | panel cells reached by wrapping LEFT; `lens kit18-55` attached → Lens Correction row, Shake Reduction cell |
| `v_*_cNN` | `variants_commit.tsv` → `out/commit` | 26 | the 7 Image Tones and 9 Digital Filter positions (x2 wrap) committed with the second OK |

## 3. The menu as the simulator shows it [C, screenshots `out/x/x_tabs/t00..t12.png`]

| Tab (App idx, class) | Rows (greyed in the configured idle state in brackets) |
|---|---|
| Rec 1 (2, `Scr0E80_RecMenu1`) | Custom Image, File Format, JPEG Recorded Pixels, JPEG Quality, D-Range Setting, [Lens Correction: enabled with a DA lens] |
| Rec 2 (3, `Scr01D9_RecMenu2`) | Cross Processing, Digital Filter, HDR Capture, Multi-exposure, AF Mode, AE Metering, Select AF Point |
| Rec 3 (4, `Scr01DA_RecMenu3`) | Movie, Live View, Status Screen, Instant Review, Color Space, RAW File Format |
| Rec 4 (5, `Scr01DB_RecMenu4`, was "RecMenuInputFocalLength") | Green Button, Memory, [Shake Reduction], [Input Focal Length] |
| Playback 1 (6, `Scr01E0_PlayMenu1`) | [Slideshow], Playback Display Method, [Delete All Images] (empty card) |
| Setup 1 (7) | Language, Date Adjustment, World Time, Text Size, Guide Display, Beep |
| Setup 2 (8) | Brightness Level, LCD Color Tuning, Video Out, USB Connection, Folder Name, Copyright Information |
| Setup 3 (9) | Auto Power Off, Select Battery, Reset |
| Setup 4 (0x0A, `Scr01EB_SetupMenu4`, was "SetupMenuExit01EB") | Pixel Mapping, [Dust Alert], Dust Removal, Sensor Cleaning, Format |
| C.Fn 1-4 (0x0C-0x0F) | 1-7, 8-14, 15-21, 22 + Reset Custom Functions |

Drop-down rows change no screen; every other row opens its own App screen (column "Opens" below). Value counts: File Format 3, Pixels 4, Quality 3, Cross Processing 5 (Off, Random, Preset 1-3), HDR 3, AF Mode 3, AE Metering 3, AF Point 4, Color Space 2, RAW 2, Text Size 2, Guide Display 4, Video Out 2, USB 2, Folder Name 2, Auto Power Off 6, Battery 4; C.Fn: 2,2,2,3,2,2,4,3,2,4,2,2,2,4,4,2,2,2,2,3,2,2.

## 4. Screen index → class: corrections and new indices [C: index from the ChangeScreen probe at the key that opened it, class from the Enter/BuildParts that ran]

| App idx | Opened by | Class (new name) | Old name |
|---|---|---|---|
| 0x05 | Rec tab 4 | `Scr01DB_RecMenu4` | Scr01DB_RecMenuInputFocalLength |
| 0x0A | Setup tab 4 | `Scr01EB_SetupMenu4` | Scr01EB_SetupMenuExit01EB |
| 0x11 | four-way UP | `Scr0102_DriveMode` | Scr0102_MsgCancel0102 |
| 0x12 | four-way DOWN | `Scr0103_FlashMode` | Scr0103_MsgOkCancel0103 |
| 0x13 | four-way RIGHT | `Scr0104_IsoSetting` (confirmed) | |
| 0x14 | four-way LEFT | `Scr0105_WhiteBalance` (WB list) | Scr0105_MsgCancel0105 |
| 0x15 | RIGHT in the WB list | `Scr0106_WbFineTune` | Scr0106_WhiteBalance |
| 0x1A | leaving menus / four-way screens | `Scr0047_StatusScreen` (Enter `0x10223922`) | (index not parsed) |
| 0x1B | Rec 1 Custom Image row; panel cell 1 | `Scr0113_CustomImageMenu` (tone strip + sliders) | Scr0113_OkCancelDialog0113 |
| 0x24 | INFO on the status screen (and INFO inside menus) | `Scr0100_ControlPanel` (15-cell INFO panel) | Scr0100_CustomImage |
| 0x25 | panel Shake Reduction cell (lens attached) | `Scr0157_ShakeReduction` | |
| 0x2D | panel Shadow Correction cell | `Scr0184_ShadowCorrection` (Enter `0x1034FC00`) | (index not parsed) |
| 0x34 | Rec 1 Lens Correction (lens attached) | `Scr017D_LensCorrection` | |
| 0x38 | Rec 4 Green Button row | `Scr018C_GreenButtonSettings` (not a C.Fn) | Scr018C_CFn_GreenButton |
| 0x39 / 0x3A | Rec 4 Memory, pages 1 / 2 | `Scr017A_Memory017A` / `Scr017B_Memory017B` | (indices not parsed) |
| 0x4E | Setup 4 Pixel Mapping | `Scr0125_PixelMapping` | Scr0125_Screen0125 |
| 0x5A | C.Fn 8 WB When Using Flash | `Scr0144_CFn_WbWhenUsingFlash` | Scr0144_Screen0144 |
| 0x6A | INFO closing the panel | `Scr010B_Screen010B` ("no menu") | |

All other row → index pairs match map-ui's table (C.Fn 1-22 = 0x53-0x69, see the row table; note C.Fn 10 = 0x66, 18 = 0x68, 19 = 0x67, 20 = 0x64, 21 = 0x63, 22 = 0x65: the index order is not the C.Fn order).

## 5. Row → screen → setting attribution

"Fns run only for this row" = functions (outside the idle background) that ran only in this row's walk and value variants; "(new)" = never run in round r1. Settings: ids written by `CamSettings::Set`/`settings_set` whose last value differs between the row's value variants (`[sub]` = sub-row of a sub-screen). Ids 0x99/0x9B/0x9C (written by `0x1024C5F0` on every menu open/close) and 0x48 (written by `cpucom_build_settings_struct` = 0xFF on many commits) are left out. Full lists: `attr.tsv`, `settings_map.tsv`, `events.tsv`.

| Tab | Row | Opens (App idx, class) | Value variants | Fns run only for this row (new) | of which only in one value variant | Setting id(s): value per value variant |
|---|---|---|---|---|---|---|
| rec1 | custom_image | 0x1B Scr0113_CustomImageMenu | 12 | 17 (16) | 4 | 0x8A (c00=1 c01=0 c02=2 c03=3 c04=4 c05=5 c06=6 param1=- param2=- param3 ...) |
| rec1 | file_format | drop-down | 3 | 1 (1) | 0 | 0x4E (0=0 1=1 2=2) |
| rec1 | jpeg_pixels | drop-down | 4 | 1 (1) | 0 | 0x4F (0=1 1=2 2=4 3=7); 0x8E (0=1 1=1 2=1 3=-) |
| rec1 | jpeg_quality | drop-down | 3 | 1 (1) | 0 | 0x50 (0=0 1=1 2=2) |
| rec1 | drange | 0x32 Scr0175_DRangeSetting | 5 | 26 (25) | 0 | 0x35 [hl] (toggle=0); 0x36 [hl] (toggle=13); 0x37 [hl] (toggle=21); 0x38 [hl] (toggle=0); 0x39 [hl] (toggle=13); 0x3A [hl] (toggle=21); 0x3B [hl] (toggle=0); 0x3C [hl] (toggle=13); ... (all in settings_map.tsv) |
| rec2 | cross_proc | drop-down | 5 | 2 (0) | 0 | 0x4E (0=- 1=0 2=0 3=0 4=0); 0x60 (0=- 1=0 2=0 3=0 4=0); 0x8E (0=1 1=2 2=2 3=2 4=2); 0x9E (0=0 1=1 2=2 3=3 4=4) |
| rec2 | digital_filter | 0x1D Scr0110_DigitalFilterShoot | 19 | 9 (9) | 0 | 0x4E (c00=- c01=0 c02=0 c03=0 c04=0 c05=0 c06=0 c07=0 c08=0 c09=- c10=0  ...); 0x57 (c00=- c01=0 c02=0 c03=0 c04=0 c05=0 c06=0 c07=0 c08=0 c09=- c10=0  ...); ... (all in settings_map.tsv) |
| rec2 | hdr | drop-down | 3 | 1 (1) | 0 | 0x4E (0=- 1=0 2=0); 0x60 (0=0 1=1 2=2); 0x9E (0=- 1=0 2=0) |
| rec2 | multi_exp | 0x33 Scr014D_MultiExposure | 4 | 26 (25) | 2 | 0x5E (autoev=- start=2); 0x5F (autoev=1 start=-); 0x94 (autoev=- start=2); 0x9F (autoev=- start=0); 0x94 [shots] (1=9 3=7) |
| rec2 | af_mode | drop-down | 3 | 1 (1) | 0 | 0x90 (0=3 1=1 2=2) |
| rec2 | ae_metering | drop-down | 3 | 1 (1) | 0 | 0x91 (0=1 1=2 2=1) |
| rec2 | af_point | drop-down | 4 | 1 (1) | 0 | 0x92 (0=0 1=3 2=1 3=2) |
| rec3 | movie | 0x35 Scr0117_MovieSettings | 11 | 44 (41) | 0 | 0x78 [r0] (0=39 1=10); 0x79 [r1] (0=0 1=1 2=2); 0x48 [r2] (0=255 1=-); 0x7A [r2] (0=1 1=0); 0x7B [r3] (0=1 1=0); 0x48 [r4] (0=255 1=-); 0x7C [r4] (0=1 1=0) |
| rec3 | live_view | 0x36 Scr017C_LiveViewSettings | 7 | 26 (25) | 0 | 0x72 (t0=1 t1=0 t2=0 t3=0); 0x73 (t0=- t1=1 t2=0 t3=0); 0x74 (t0=- t1=- t2=1 t3=0); 0x75 (t0=- t1=- t2=- t3=1); 0x76 [af] (0=2 1=1 2=0) |
| rec3 | status_screen | 0x47 Scr0153_StatusScreenSetting | 11 | 16 (15) | 0 | 0x84 (color1=1 color10=4 color11=5 color2=2 color3=3 color4=4 color5=5 c ...) |
| rec3 | instant_review | 0x37 Scr0116_InstantReview | 6 | 22 (21) | 0 | 0x7E (bda=0 hist=1); 0x7F (bda=1 hist=-); 0x7D [time] (0=0 1=1 2=2 3=3) |
| rec3 | color_space | drop-down | 2 | 1 (1) | 0 | 0x64 (0=0 1=1) |
| rec3 | raw_format | drop-down | 2 | 1 (1) | 0 | 0x51 (0=0 1=1) |
| rec4 | green_button | 0x38 Scr018C_GreenButtonSettings | 8 | 6 (5) | 1 | 0x46 [ed] (0=0 1=1 2=2 3=3); 0x47 [m] (0=0 1=1 2=2) |
| rec4 | memory | 0x39 Scr017A_Memory017A, 0x3A Scr017B_Memory017B | 12 | 31 (29) | 0 | 0xE0 [p1] (0=- 1=1 2=- 3=- 4=- 5=- 6=-); 0xE1 [p1] (0=1 1=- 2=- 3=- 4=- 5=- 6=-); 0xE2 [p1] (0=- 1=- 2=- 3=1 4=- 5=- 6=-); 0xE3 [p1] (0=- 1=- 2=1 3=- 4=- 5=- 6=-); ... (all in settings_map.tsv) |
| play1 | play_display | 0x3C Scr0115_PlaybackDisplayMethod | 6 | 22 (21) | 0 | 0x48 (bda=255); 0xA2 (bda=1); 0xAA [qz] (0=0 1=1 2=2 3=3 4=4) |
| set1 | language | 0x43 Scr0123_LanguageList | 20 | 56 (2) | 0 | 0x112 (l00=0 l01=1 l02=2 l03=3 l04=4 l05=5 l06=7 l07=14 l08=6 l09=15 l10= ...) |
| set1 | date_adjust | 0x44 Scr011C_DateAdjustment | 7 | 32 (23) | 17 | 0x10C (complete=1 date=- h12=- time=-); 0x10D (complete=0 date=- h12=- time=-) |
| set1 | world_time | 0x45 Scr0128_WorldTime, 0x46 Scr0152_WorldTimeCity | 4 | 68 (60) | 8 | 0xF7 [dest] (city=0 dst=0 toggle=1); 0x10F [dest] (city=64 dst=62 toggle=-); 0x111 [dest] (city=0 dst=1 toggle=-); 0x48 [home] (city=255); 0xF7 [home] (city=0); 0x10E [home] (city=60); 0x110 [home] (city=0) |
| set1 | text_size | drop-down | 2 | 9 (9) | 0 | 0x115 (0=1 1=0) |
| set1 | guide_display | drop-down | 4 | 1 (1) | 0 | 0xF8 (0=1 1=2 2=3 3=0) |
| set1 | beep | 0x48 Scr011A_Beep | 6 | 16 (15) | 0 | 0xF0 (i0=- i1=- i2=- i3=- i4=- off=1); 0xF1 (i0=1 i1=- i2=- i3=- i4=- off=-); 0xF2 (i0=- i1=1 i2=- i3=- i4=- off=-); 0xF3 (i0=- i1=- i2=1 i3=- i4=- off=-); 0xF4 (i0=- i1=- i2=- i3=1 i4=- off=-); ... (all in settings_map.tsv) |
| set2 | brightness | 0x4A Scr0189_BrightnessLevel | 4 | 18 (17) | 0 | 0xF9 (m1=6 m2=5 p1=8 p2=9) |
| set2 | lcd_color | 0x49 Scr011F_LcdColorTuning | 4 | 39 (27) | 0 | 0xFA (ba=7 both=6 gm=9 reset=7); 0xFB (ba=9 both=6 gm=7 reset=7) |
| set2 | video_out | drop-down | 2 | 7 (2) | 6 | 0x113 (0=- 1=1) |
| set2 | usb | drop-down | 2 | 1 (1) | 0 | 0xFC (0=0 1=1) |
| set2 | folder_name | drop-down | 2 | 1 (1) | 0 | 0xFE (0=1 1=0) |
| set2 | copyright | 0x4B Scr0161_CopyrightInfo, 0x4C Scr0162_CopyrightTextEntry | 3 | 54 (46) | 0 | 0x48 (embed=255 holder=- photographer=-); 0x116 (embed=1 holder=0 photographer=0) |
| set3 | auto_power_off | drop-down | 6 | 2 (1) | 0 | 0xFD (0=0 1=1 2=2 3=3 4=4 5=5) |
| set3 | battery | drop-down | 4 | 2 (2) | 0 | 0x101 (0=0 1=2 2=3 3=1) |
| set3 | reset | 0x4D Scr0126_Reset | 1 | 43 (34) | 29 | 0x48 (do=255) |
| set4 | pixel_mapping | 0x4E Scr0125_PixelMapping | 1 | 23 (22) | 6 |  |
| set4 | dust_removal | 0x50 Scr011D_DustRemoval | 2 | 25 (24) | 9 | 0x48 (do=- startup=255); 0xFF (do=- startup=1) |
| set4 | sensor_cleaning | 0x51 Scr011B_SensorCleaning | 1 | 22 (21) | 4 |  |
| set4 | format | 0x52 Scr011E_Format | 1 | 449 (113) | 434 | 0x48 (do=255) |
| cfn1 | cfn01 | 0x53 Scr0131_CFn_EvSteps | 2 | 20 (19) | 2 | 0x122 (0=1 1=0) |
| cfn1 | cfn02 | 0x54 Scr0136_CFn_SensitivitySteps | 2 | 17 (16) | 0 | 0x123 (0=0 1=1) |
| cfn1 | cfn03 | 0x55 Scr0135_CFn_ExpandedSensitivity | 2 | 17 (16) | 0 | 0x36 (0=9 1=5); 0x39 (0=9 1=5); 0x3C (0=9 1=5); 0x14F (0=0 1=1) |
| cfn1 | cfn04 | 0x56 Scr0138_CFn_MeterOperatingTime | 3 | 17 (16) | 0 | 0x125 (0=0 1=1 2=2) |
| cfn1 | cfn05 | 0x57 Scr0129_CFn_AeLWithAfLocked | 2 | 17 (16) | 0 | 0x126 (0=0 1=1) |
| cfn1 | cfn06 | 0x58 Scr0137_CFn_LinkAeToAfPoint | 2 | 17 (16) | 0 | 0x127 (0=0 1=1) |
| cfn1 | cfn07 | 0x59 Scr012D_CFn_AutoBracketOrder | 4 | 15 (14) | 0 | 0x128 (0=0 1=1 2=2 3=3) |
| cfn2 | cfn08 | 0x5A Scr0144_CFn_WbWhenUsingFlash | 3 | 18 (17) | 0 | 0x12A (0=2 1=0 2=1) |
| cfn2 | cfn09 | 0x5B Scr0176_CFn_AwbTungsten | 2 | 17 (16) | 0 | 0x12B (0=0 1=1) |
| cfn2 | cfn10 | 0x66 Scr018B_CFn_AfAeLButton | 4 | 16 (15) | 0 | 0x12C (0=0 1=1 2=2 3=3) |
| cfn2 | cfn11 | 0x5C Scr012A_CFn_AfWithRemote | 2 | 17 (16) | 0 | 0x12F (0=0 1=1) |
| cfn2 | cfn12 | 0x5D Scr0177_CFn_RemoteInBulb | 2 | 17 (16) | 0 | 0x132 (0=0 1=1) |
| cfn2 | cfn13 | 0x5E Scr0139_CFn_SlowShutterNr | 2 | 17 (16) | 0 | 0x130 (0=0 1=1) |
| cfn2 | cfn14 | 0x5F Scr0133_CFn_HighIsoNr | 4 | 15 (14) | 0 | 0x14D (0=2 1=1 2=3 3=0) |
| cfn3 | cfn15 | 0x60 Scr0178_CFn_HighIsoNrStart | 4 | 17 (16) | 0 | 0x150 (0=0 1=2 2=3 3=4) |
| cfn3 | cfn16 | 0x61 Scr013D_CFn_ReleaseWhileCharging | 2 | 17 (16) | 0 | 0x13B (0=0 1=1) |
| cfn3 | cfn17 | 0x62 Scr0145_CFn_FlashWireless | 2 | 17 (16) | 0 | 0x131 (0=0 1=1) |
| cfn3 | cfn18 | 0x68 Scr013E_SavingRotationInfo | 2 | 17 (16) | 0 | 0x140 (0=0 1=1) |
| cfn3 | cfn19 | 0x67 Scr012C_AutoImageRotation | 2 | 17 (16) | 0 | 0x13F (0=0 1=1) |
| cfn3 | cfn20 | 0x64 Scr0150_PowerLamp | 3 | 17 (16) | 0 | 0x139 (0=0 1=2 2=3) |
| cfn3 | cfn21 | 0x63 Scr012E_CFn_CatchInFocus | 2 | 17 (16) | 0 | 0x147 (0=0 1=1) |
| cfn4 | cfn22 | 0x65 Scr012B_CFn_UsingApertureRing | 2 | 17 (16) | 0 | 0x142 (0=0 1=1) |
| cfn4 | cfn_reset | 0x69 Scr012F_CFn_ResetConfirm | 1 | 21 (20) | 8 | 0x06 (do=2); 0x07 (do=1); 0x09 (do=8); 0x0A (do=8); 0x36 (do=9); 0x37 (do=21); 0x39 (do=9); 0x3A (do=21); 0x3C (do=9); 0x3D (do=21); 0x48 (do=255) |

## 6. Four-way shortcuts and the INFO control panel

| Key on the status screen | Screen (idx) | Fns only here (new) | Setting written per value [C, probe] | Writer |
|---|---|---|---|---|
| UP | Drive Mode `Scr0102_DriveMode` (0x11): Single, Continuous Hi/Lo (DOWN under the icon), Self-timer 12 s/2 s, Remote, Exposure Bracketing (+ EV bar) | 42 (40) | 0x00 DriveMode: 0,1,3,5,8 for the 5 strip positions | `CamSettings::Set_DriveMode` `0x103C9B82` |
| RIGHT | ISO `Scr0104_IsoSetting` (0x13): AUTO range 200-1600/6400, DOWN = fixed ISO | 35 (34) | 0x36/0x39/0x3C (=9) and 0x37/0x3A/0x3D (=25/29): Auto-ISO lower/upper per bank [L]; 0x42/0x43 (32, 72/80) | `0x103C8E76`, `0x103C932E` (`CamSettings::Ids_…`) |
| DOWN | Flash Mode `Scr0103_FlashMode` (0x12): 5 selectable modes, wraps | 36 (34) | 0x08 FlashMode: 0,1,2,3,8 (Manual, Manual+red-eye, Slow sync, Slow sync+red-eye, Wireless) | `CamSettings::Set_FlashMode` `0x103C9D2A` |
| LEFT | WB list `Scr0105_WhiteBalance` (0x14), RIGHT → fine-tune `Scr0106_WbFineTune` (0x15) | 55 (51) | 0x0B WhiteBalance, written live while scrolling: list order Auto 0, Daylight 1, Shade 2, Cloudy 3, Fluorescent 4, Tungsten 7, Flash 8, CTE 16, Manual 9, then wraps [values C, labels from the list icons L] | `CamSettings::Set_WhiteBalance` `0x103C995E` |
| OK | Select AF Point `Scr018E_SelectAfPoint` (0x2B) | 1 (1) | 0x92: Auto5 0, Auto11 3, Select 1, Center 2 (same id from the Rec 2 row) | `CamSettings::Set_AfPointSelect` `0x103CA236` |
| e-dial, Av+e-dial, GREEN | no screen change (README: no screen reacts to the e-dial) | 1 | none | |

INFO opens `Scr0100_ControlPanel` (idx 0x24; 171 functions run only for panel variants, 128 new). Cell → screen [C]: Custom Image 0x1B, Cross Processing 0x31 (`Scr018D_CrossProcessing`, the stand-alone CP screen map-ui could not place), Digital Filter 0x1D, HDR 0x2C, Shake Reduction 0x25 (only with a lens), AE Metering 0x29, AF Mode (skipped: AF/MF lever reads MF), Select AF Point 0x2B, Highlight Correction 0x2E, Shadow Correction 0x2D, File Format 0x26, JPEG Pixels 0x27, JPEG Quality 0x28; the two remaining bottom-row cells were not reached (focus wraps by row; see open questions). Panel commits write the same ids as the menu rows.

## 7. Per-key attribution inside one run (`py/steps.py`)

- **Digital Filter strip** (`v_rec2_digital_filter_f08`, one shot per RIGHT): positions Off, Toy Camera, Retro, High Contrast, Extract Color, Soft, Star Burst, Fish-eye, Custom Filter (9, wraps). Functions that first run on each filter's parameter panel: Toy `0x103148C2`; Retro `0x10314FD4`, `0x1031517A`; Extract Color `0x10315342`; Soft `0x103154AC`; Star Burst `0x10314A8C/4C4C/4E0C`; Custom `0x10315666..0x10315D62` (5). High Contrast and Fish-eye reuse earlier code. Named `Scr0110_DigitalFilterShoot::ShowParams_*` [L].
- **The shooting digital filter is not stored through `settings_set`**: committing any filter writes only 0x60 (HDR) = 0, 0x57 = 0 and 0x4E (File Format) = 0 (`0x103CE618`, `0x103CC174`, `0x103CBBE2`), then `RecMenu2::RefreshRow6` rewrites 0x4E/0x60. Committing Off writes nothing. Where the filter id lives is open.
- **Image Tone strip**: 0x8A ImageTone is written live while scrolling (Bright 1, Natural 0, Portrait 2, Landscape 3, Vibrant 4, Muted 5, Monochrome 6) by `CamSettings::Set_ImageTone` `0x103CB7E4`; **the first OK only folds the strip, the second OK commits**, MENU restores the old value (0x8A=1 again). Monochrome alone runs `0x101EF46E` (`ShowMonochromeParams` [L]).
- **Cross Processing / HDR / Digital Filter exclusion**: committing CP or HDR also writes 0x4E and the other of 0x60/0x9E through `Scr01D9_RecMenu2::RefreshRow6` `0x101C6458` [C writes, L meaning: an active effect forces JPEG and switches the others off].
- **Cross Processing** row: 0x9E = 0..4 for Off, Random, Preset 1-3 (`ApplyRow0`); HDR 0x60 (`ApplyRow1`), AF Mode 0x90 = 3,1,2 for AF.A/AF.S/AF.C (`ApplyRow2`), AE Metering 0x91 (`ApplyRow3`), AF Point 0x92 (`ApplyRow4`): map-ui's ApplyRow0-4 confirmed and named.
- **Format → OK** (`v_set4_format_do`): 437 functions on the OK key, 434 of them only here (113 new): the SD driver (`SdCard::*` `0x1038xxxx`), the FAT/file-system layer `0x1054xxxx-0x1057xxxx` (~310 functions) and `0x1042xxxx` (31). The card is formatted and the status screen comes back. This is the only menu action that touches the card.
- **Reset → OK**: 71 functions on OK (29 only here); **Reset Custom Functions → OK** rewrites 0x06, 0x07, 0x09, 0x0A and the Auto-ISO limits 0x36-0x3D.
- **Pixel Mapping / Sensor Cleaning → OK**: the camera answers "Not enough battery power remaining to activate Pixel Mapping / to clean sensor" (shots `out/values/v_set4_*_do/c_after.png`): the simulated battery level is below the threshold for mirror/sensor actions. Dust Removal runs and returns to the menu.
- **Language**: 0x112 Language = 0,1,2,3,4,5,7,14,6,15,16,17,18,19,20,8,10,11,12,13 for the 20 entries in list order (English, Français, Deutsch, Español, Português, Italiano, Nederlands, Dansk, Svenska, Suomi, Polski, Čeština, Magyar, Türkçe, Ελληνικά, Русский, 한국어, 中文繁體, 中文简体, 日本語) [C]; id 9 is never offered. With 21 message-table columns this reads as column = language id [L], which fixes map-ui's column guesses: 0-8 agree (RU = 8 confirmed), but KO = 10, ZH-T = 11, ZH-S = 12, JA = 13, DA = 14, FI = 15, PL = 16, CS = 17, HU = 18, TR = 19, EL = 20, and column 9 is a language this body does not list.
- **D-Range Highlight Correction** on writes the Auto-ISO limits (0x36/39/3C = 13, i.e. minimum ISO raised) and 0x3F-0x45, 0x9A together [C writes; meaning L].
- **Brightness** 0xF9 = 5..9 for −2..+2; **LCD colour** 0xFA/0xFB (G-M / B-A, 7 = centre); **Status Screen colour** 0x84 = 0..5 (6 colours, RIGHT wraps); **Memory** page 1/2 flags 0xE0-0xEF (one id per checkbox).

## 8. Coverage

| | Functions | Of 28,727 |
|---|---|---|
| Round r1 (12 scenarios, `agents/cov/out/r1`) | 8,122 | 28.3 % |
| cov-menu runs alone (436 runs, from the snapshot) | 4,199 | 14.6 % |
| **r1 + cov-menu** (`agents/cov-menu/coverage.tsv`) | **9,917** | **34.5 %** (+1,795) |

Attribution of the 1,795 new functions: 278 only in one variant, 967 only in one row (walk + values), 230 only in one tab/family, 320 shared. Biggest new blocks by screen at first hit: Format 113 (+ the FAT layer), Digital Filter 45, Setup 1/2 pages 44/45, Drive Mode 43, Movie 41, World Time city 39, ISO 38, Reset 34, C.Fn pages ~30 each.

## 9. Names (`~/pentax-kx-hacks/notes/kx-names-cov-menu.tsv`, 1,720 rows)

- 1,171 new addresses: 686 C (vtable slots of screen classes that ran only for their screen, `Commit_*` writers, `CamSettings::Set_*`), 485 L (`Class::sub_ADDR` helpers inside a class's code, filter/tone panel builders).
- 549 existing addresses: 433 raised L/G → C (screen methods that ran exactly when their screen was used), 129 renamed by the 11 class renames of section 4 (names keep their method part).
- Setting writers: 24 C.Fn `Commit_CFnNN_*` (setting ids 0x122-0x150 listed in section 5), 30+ menu `Commit_*` and 9 `CamSettings::Set_*` wrappers in `0x103C8000..0x103D0000`.

## 10. Open questions

- Where the shooting Digital Filter choice is stored (no settings write names it); 0x57 and 0x8E (0x8E = 1/2/3 when the Custom Image / Cross Processing / Digital Filter screens open: a "last effect screen" marker? [G]).
- The two bottom-right INFO panel cells (probably High-ISO NR / Slow-shutter NR or Lens Correction) were not reached: panel focus wraps per row and LEFT from cell 0 went to Quality, Pixels, Format, Shadow, Highlight, AF Point, AE Metering.
- AF Mode cell/row with the lever on AF: needs the AF/MF lever bit (CpuSwitch b4.0) in the start state (`-DinputSwitches`); every run here had MF.
- Shake Reduction / Input Focal Length menu rows stay greyed even with `lens kit18-55` (the panel SR cell works); Dust Alert, Slideshow, Delete All greyed (no images on the card).
- Pixel Mapping and Sensor Cleaning need a higher simulated battery level (which body-CPU field?).
- Exact meaning of 0x42/0x43 and the six Auto-ISO ids (bank per exposure mode?).

## 11. Seen elsewhere

- `SdCard::*` (`0x1038A32E..0x1038C83A`, map-files/map-mem names, L/G) and the FAT layer `0x1054xxxx-0x1057xxxx` run only in the Format run: a format scenario confirms them (for map-files).
- Closing any menu: the status screen is redrawn only after the next `43` from the body (also true for four-way screens); a scripted body that never sends `43` leaves the menu picture on the LCD.
- `0x1024C5F0` (App, called by `App::TaskMain` on screen changes) writes 0x99/0x9B/0x9C on every menu entry/exit; `cpucom_build_settings_struct` writes 0x48 = 0xFF on many commits.
- LCD colour tuning on exit calls `0x1045C4BA` → `0x10461BD8` (display-controller side) — the panel colour apply path [L].

## 12. Failures and caveats

- No scenario failed (all 443 PASS; there are no expects). The first values batch was stopped after 9 runs and restarted with sub-screen operations first; the 8 finished runs are kept in `out/values_p1`.
- In `v_*_custom_image_toneN` and `v_*_digital_filter_fNN` a single OK did not commit (see 7); the `out/commit` batch redoes them with two OKs. Their status shots show the menu, not the status screen.
- `i_rRcC` names do not match the panel grid (DOWN/RIGHT wrap differently); the cell actually opened is in `events.tsv` / the shots.
- Attribution is by set difference over these runs only: a function marked "only in row X" may well run elsewhere in the firmware (capture, playback). Background = the idle run only.
