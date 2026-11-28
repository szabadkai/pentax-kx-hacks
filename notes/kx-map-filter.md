# K-x 1.03 DSP: image look (digital filters, Image Tone, colour engine)

Agent `map-filter`, round map2, 2026-11-06. Names: `kx-names-filter.tsv` (about 380 rows). Workspace and tools: `~/pentax-kx-hacks/agents/map-filter/` (`tools/q.py` is a call/xref/vtable index over `decomp/analysis`; `tools/d.py ADDR` prints one function with string refs).

Tags: **[C]** read end to end, or seen running (coverage or a probe). **[L]** likely. **[G]** guess.

Builds on the tune agent's chain in `kx-capture-develop.md` §T (settings store → tuning struct → `0x103C360E`), on `kx-fw-tables.md` and on `decomp/src/color*.cpp`.

## 1. What matters for film simulations

There are **two separate look engines**:

| | Capture-time (every JPEG) | Playback digital filters (Retouch menu) |
|---|---|---|
| Entry | `CImageTuning::Run 0x103C360E`, called by the YCC service per shot | `DigitalFilterService::OnMessage 0x103AB204`, msg `0x1100001` |
| Hardware | Colour processor `0x40100000`: 3×3 matrix `+0x402`, RGB→YCbCr `+0xB02`, tone LUT `0x4010C000`, per-channel LUTs `0x4010D000/E000/F000` | Resizer `0x400F0000` via msg `0x708004`: YCbCr→RGB matrix + 3 per-channel 8-bit LUTs, or RGB→YCbCr + LUTs |
| Parameters | Tuning struct T (req+0x1AF8). Sources: the settings store, CColorDb defaults, the Cross Processing recipe | The request struct (msg+4) plus tables next to each filter class |

Where a new look can go **by data only**:

1. **Cross Processing recipe** [C]: 8 recipes, set by immediates in `CCrossProcess::ctor 0x1054B7B2`. Curves X/Y/Z are at `0x1064BED4/BFD4/C0D4`. Already used by film-sim v1.
2. **Look matrix by tone index** [C]: `0x10621B5C + 0x12·n`. The tune agent proved a patched Muted matrix changes the JPEG.
3. **Per-tone / per-scene default parameters** [C, new]: the 29 CColorDb records. These are **not** ROM data: `colordb_static_init 0x103C2894` writes them at boot as `stb` immediates. Watching `0xC0056780` in the simulator shows the writes at `0x103C2A32…0x103C2A54`. To change a tone's base sharpness or contrast, patch the `ldi:8` immediates there. The records are listed in §3.3.
4. **Playback**: Retro's three u8×256 curves `0x10642BAC/CAC/DAC` and the HDR-combine curves `0x1064608C+n·0x100` (×7) go straight into the resizer's per-channel LUTs (`0x10504FFC`/`0x105051C8`) [C path, L LUT semantics]. Replacing a Retro curve set gives a "film look" digital filter with no code.

The capture pipeline has no free per-hue control. Stage `0x40100560…6DC` (12 identical blocks, tune note) is still the only candidate for hue-selective colour, and it isn't programmed from any table found here [G].

## 2. Playback digital filters

### 2.1 Objects [C]

- **`DigitalFilterService`** (our name): ctor `0x103AA3CA`, 0x588 bytes, built at boot by `PipeServiceFactory::CreateServices 0x103A3B16` (map-play's name). Vtable `0x105E0614`:
  - `Init 0x103AA7BC`, `Start 0x103AA93C`, `Stop 0x103AAF92`: each calls the matching slot of every filter.
  - `OnCancelMsg 0x103AB0A2`, `OnMessage 0x103AB204`.
- **All filters are members** of the service. Each derives from `DigitalFilterServiceBase` (ctor `0x1050467C`, vtable `0x10642F64`, 0x2C bytes). The base is itself derived from `Iface_1057A980` (`0x101AE27C`, map-os).
  - Base fields: +0x08 resizer mailbox, +0x0C image-processor mailbox, +0x10 `0x10E0` mailbox, +0x1C reply object, +0x20/+0x24 event flag, +0x28 busy, +0x29 "run AfterCare" flag.
- **Filter vtable slots:**

  | Slot | Name | Called by |
  |---|---|---|
  | 1 | dtor | |
  | 2 | Init | Service Init |
  | 3 | Start | Service Start |
  | 4 | Stop | Service Stop |
  | 5 | Execute(req, msg) | `OnMessage` |
  | 6 | Release | Execute's exit; frees tagged buffers |

  The `(DigitalFilterXxx)` strings are **allocation owner tags**, passed to `CaptureMem_Alloc 0x104E0B80` / `CaptureMem_Free 0x104E0BA6`. They are not debug prints.

**Filter id → member** (jump table `0x105E0684`; request +0 = id) [C]:

| id | Class (member offset, ctor) | Execute |
|---|---|---|
| 0 | ToyCamera (+0x40C, `0x1051788A`) | `0x1051790A`: Custom ToneBreak + Shading + BaseMake step |
| 1 | Monotone (+0x27C, `0x10502E90`) | `0x10502F14`: MakeMono, then ApplyToning (Cb/Cr fill) |
| 2 | Retro (+0x2F0, `0x10503B16`) | `0x10503BAC`: matrix + curves via `0x10504FFC`/`0x105051C8` |
| 3 | Color (+0x4AC, `0x1054166E`) | `0x105416EA`: delegates to Custom `0x105003CC` (3×3 by jump table `0x106420E4`) |
| 4 | HighContrast (+0x478, `0x10541AB2`) | `0x10541B2E`: Custom StepHighContrast |
| 5 | SoftFocus (+0x444, `0x10541468`) | `0x105414E4`: Custom StepSoftFocus |
| 6 | ExtractColor (+0x210, `0x10501FA8`) | `0x10502020` (params `0x1064217C`) |
| 7 | Cross (+0x168, `0x104FD3B6`) | `0x104FD452`, 7.6 KB. Star burst [L]: uses floor/ceil of scaled values and resizer `0x708001/2` |
| 8 | WaterColor (+0x330, `0x10506A7E`) | `0x10506B06` (curves `0x106430AC…`) |
| 9 | FishEye (+0x4E0, `0x10541874`) | `0x105418F0`: Custom StepDistortion |
| 10 | Pastel (+0x2B8, `0x10503352`) | `0x105033D2`: CPU median/plane filters `0x10505AF8`/`0x10505CF8` |
| 11, 15 | Custom (+0x1BC, `0x104FF356`, vtable `0x1094C2F4`) | `0x104FF3F2`, see §2.2 |
| 12 | Miniature (+0x40, `0x1050C96C`) | `0x1050C9F8`, 6.4 KB (blur weights `0x10644464`) |
| 13 | Hdr (+0x240, `0x10502516`) | `0x10502596` |
| 14 | BaseMake (+0x128, `0x104FC072`) | `0x104FC0FA` |
| 16 | AfterCare (+0xDC, `0x104FBC6C`) | `0x104FBD0E`; also runs after every filter when +0x29 is set |
| 0x12, 0x13 | FilterDustAlart (+0x370) | `0x1050E4AC` (map-play's topic) |
| 20 | FreeRectRotation (+0x3B4, `0x1051541E`) | `0x10515490` |
| 21 | Bubble (+0x3E0, `0x10515DB6`) | `0x10515E28` (distortion map B) |
| ≥ 0x16, 17–19 | base object (+0x84) | no-op |

- Message `0x1100003` runs **CombineHighDynamicRangeImage** (+0x514, vtable `0x10646044`), Execute `0x10517B8A`, 5.5 KB [C]. It uses curves `0x1064608C+n·0x100` through the resizer LUT path. It is the capture-HDR combiner, reached through this service.
- **Replies** [C]: `0x1100004` (started), progress `0x1100006…0x110000D` from `ReportProgress 0x105068EA` (10…80 %), `0x1100001` (done).
- **Cancel** [C]: msg `0x1100002` or the service flag `+0x57C` (`IsCancelled 0x103AB4FC` / `SetCancel 0x103AB52A`). Execute checks it between steps (`CheckCancel 0x10506984`).
- **Caller** (map-play): `PlaybackService::OnCmd45 0x1048504C` → `PlaybackImageClient::CallDigitalFilter_1100001 0x10467D8E`.

### 2.2 Custom filter = the parametric engine [L]

`DigitalFilterCustom::Execute 0x104FF3F2` copies the image to a work buffer (`CopyImage 0x105054B8`, msg `0x708005` at scale 1:1). It then runs these steps, with a cancel check after each:

| Order | Step | Request byte | Progress |
|---|---|---|---|
| 1 | InvertColor `0x10501C44` | +0x31 | 20 % |
| 2 | HighContrast `0x1050192E` | +0x25 | 30 % |
| 3 | SoftFocus `0x105004F8` | +0x26 | 50 % |
| 4 | ToneBreak `0x1050144C` (table `0x1094C1F4`) | +0x1E | 60 % |
| 5 | Shading `0x104FF612` (vignette maps `0x10947FF4…0x1094BBF4`) | +0x1C/+0x1D | 70 % |
| 6 | Distortion `0x1050163A` (DistortMap A/B/C) | +0x2F/+0x30 | 90 % |

It then copies back. This matches the K-x Custom filter items. The single-purpose filters (HighContrast, SoftFocus, FishEye, Color, ToyCamera) call the same steps on the Custom object (pointer at their +0x30).

Request layout so far:

| Offset | Meaning |
|---|---|
| +0 | id |
| +0xC | mode (1 = reset scales `0x103AB4CC` and run AfterCare) |
| +0x18 | image descriptor (+0 addr, +0x10/+0x12/+0x14/+0x16/+0x18 geometry) |
| +0x20 | Monotone tint (−3…+3) |
| +0x1C… | the Custom bytes above |
| +0x3A | AfterCare parameter |

### 2.3 Engines the filters drive [C unless marked]

**Resizer service (msg `0x708001…6`, block `0x400F0000`).** Handled by `0x103ABAFA` (`ResizerServiceA`) and by map-play's `ResizerService 0x103B0FC6`. Which instance a filter's +0x08 points at is not resolved.

- `0x708004`:
  - `ResizerYccToRgbLut 0x10504FFC`: built-in YCbCr→RGB (0x100, 0, 0x167 / 0x100, −0x58, −0xB7 / 0x100, 0x1C6, 0), plus 3 optional LUT pointers with an enable byte each.
  - `ResizerRgbToYccLut 0x105051C8`: BT.601.
  - `ResizerMatrix 0x10505362`: caller-supplied matrix.
- `0x708005`: `CopyImage`.
- `0x708001/2/3`: blur, scale and remap variants [L].

**Image-processor service (msg `0x10E8001…5`, block `0x40060000`, `ImgProcService` in map-play).**

- `0x10E8003` fill: `FillChroma 0x10504D0C` (Monotone toning writes constant Cb/Cr) and `FillYCbCr 0x10504B50`.
- `0x10E8001/2`: blit-type operations [G].

**`0x10E0` service (msgs `0x10E0001…8`, handler `0x103A6B9A`, IRQ source 3 = block `0x400D0000`).** Used by WaterColor (`0x10504720`) [L].

## 3. Capture-time colour engine

### 3.1 Object and stages [C]

`CImageTuning` (ctor `0x103C310C`, vtable `0x105E4A5C`; the RAM object is `0xC0624B28` per the tune note):

- **Methods:** `Init 0x103C33AA`, `Prepare 0x103C3462`, `Finish 0x103C356C`, `Run 0x103C360E`.
- **Run** reads T, keeps change flags at `0xC00061DC…`, and calls each stage's `Run`.
- **Stages** each have a ctor, dtor, Init, Prepare, Finish and Run. They are the decomp's `CColorStage_<ctor>`:

| ctor | Our name | Run | Registers / data |
|---|---|---|---|
| `0x103C05F4` | Front | `0x103C0690` | `+0x000`, `+0x180…196` [G role] |
| `0x103C092A` | E00 | `0x103C09BC` | `+0xE00…`, 256-byte table at `0x40106000` [G] |
| `0x103C0B5C` | 900 | `0x103C0BEE` | 2 u8 tables + 6 u16 [G] |
| `0x103C0CE4` | **Matrix** | `0x103C0DC0` | base × look (`0x103C41FE` descriptor) × saturation × hue (`0x103C1180`) → `+0x402`; `BuildYccMatrix 0x103C1406` → `+0xB02` (hue rotates the chroma rows) |
| `0x103C154C` | **Sharpness** [L] | `0x103C15DE` | `+0x800`, LUTs `0x40103000/4000/5000`; sharpness moves `0x40105000/5800` (tune). Gain steps `0x105E340C` |
| `0x103C4390` | 300 | `0x103C4422` | 3 u16 tables [G] |
| `0x103C450E` | 700 | `0x103C45A0` | `+0x700/+0x902` [G] |
| `0x103C46F8` | Null | `0x103C478A` | none |
| `0x103C47AA` | **Tone** | `0x103C485C` | `BuildToneLut 0x103C4CA4` → `0x4010C000`; `BuildRolloffLut 0x103C4BD6` → `0x4010A000`; Cross Processing → `0x4010D/E/F000` (curve[C000[i]]) |

**Tone LUT data** [C refs, L semantics]:

- 80-knot x axis `0x105E4D70`.
- Two 13-entry curve-pointer tables `0x105E5414` and `0x105E5448`, pointing at curves A–D `0x1062B2C2…B4A2`. A third 13-entry table `0x105E547C` holds 20…7.
- Gammas `0x106252C2/0x106262C2/0x106272C2/0x106292C2`.
- 9 roll-off tables `0x1062B542+n·0x2000`.
- The 13 entries are probably indexed by the effective contrast step (tone base + user offset) [G].

**`CImageTuning::SelectLevelParams 0x103C4246`** [L]: level = sum of 4 u16s at arg+0x26 − 16, clamped to 0…0x6F. It reads six u16 tables `0x105E3524+n·0x380` (4 banks × 112 levels), which look like ISO-dependent NR/edge strengths.

**`lut_xor_scramble 0x104FB9C8`** [C behaviour, G purpose]: `Run` calls it twice around the 4 KB LUT copy at this+0x2364/+0x3364, keyed by **T+0x5C**. The words are XORed with the key and a counter that steps by `0x15E6B7`. Reading the LUT back from the object, rather than from the hardware, needs this.

### 3.2 Tuning struct T and the settings store

T is req+0x1AF8. The tune agent mapped it; this pass confirmed it from `0x103DFEA4` and `0x103C360E` [C]:

| Field | Meaning | Source |
|---|---|---|
| T+0x04 | sharpness | store k4 |
| T+0x08 | contrast | store k3 |
| T+0x0C | saturation, or the filter effect for Monochrome | store k1 |
| T+0x10 | hue, or toning for Monochrome | store k2 |
| T+0x14 | | setting 0xAD (fine sharpness?) [G] |
| T+0x18 | combines with T+0x04 and T+0x14 into the level index | |
| T+0x3C | tone index 0…6 | store k0 |
| T+0x5C | | scramble key |
| T+0x78 | | store k5 (Cross Processing writes "Hue2" here) |
| T+0x7C | key | store k8 |
| T+0x80 | | store k9 |
| T+0x94 | Cross Processing | setting 0x9E |

- **Cross Processing** (`CCrossProcess::Select 0x1054AE46`) overwrites T+0x3C/0C/10/78/08/04 when T+0x94 ≠ 0. It ran in `cp3_play` [C].
- **`GetCrossProcess 0x1054AE0E`** is called from `CImageTuning::Run` and from `CColorStageTone::Run`.

### 3.3 Image Tone defaults: CColorDb [C]

- `CColorDb::Instance 0x103C1952` (singleton `0xC005688C`) holds 29 entries.
- Each entry points at an 11-byte record (RAM `0xC005673C + 11·n`) and a 5-byte record.
- Getters `0x103C1998…0x103C1A5E` map record bytes onto store parameters. `store_load_tone_defaults 0x103E5FA4` uses them:

| Byte | Store parameter |
|---|---|
| 1 | k1 saturation |
| 2 | k2 hue |
| 3 | k4 sharpness |
| 4 | k5 |
| 5 | k3 contrast |
| 6 | k8 key |
| 7 | k9 |
| 8 | k0 tone index |
| 9 | k6 |
| 10 | k7 |

- `store_load_tone_defaults` loads **entry 1** (tone byte = 1). The K-x factory Image Tone is Bright, so this supports **index 1 = Bright, 2 = Portrait** [L]. That answers the open order question in `kx-fw-tables.md`.

Records 0…6, one per tone (columns are store parameters), read from the simulator RAM after boot:

| Entry (tone) | sat | hue | sharp | k5 | contrast | key | k9 |
|---|---|---|---|---|---|---|---|
| 0 Natural | 4 | 4 | 3 | 4 | 4 | 4 | 4 |
| 1 Bright | 4 | 4 | 5 | 4 | 5 | 4 | 4 |
| 2 Portrait | 4 | 4 | 4 | 4 | 4 | 4 | 4 |
| 3 Landscape | 4 | 4 | 5 | 4 | 5 | 4 | 4 |
| 4 Vibrant | 4 | 4 | 4 | 4 | 4 | 4 | 4 |
| 5 Muted | 4 | 4 | 2 | 8 | 1 | 4 | 4 |
| 6 Monochrome | 0 (filter none) | 4 | 3 | 4 | 4 | 4 | 4 |

- Entries 7…28 are scene/picture modes. Byte 8 (tone index) is 0–3 for them, and the rest are mostly sharp 5 / contrast 5. Entries 16 and 26 differ: contrast 6 / sharp 7, and hue 5.
- The values are written by **`colordb_static_init 0x103C2894`** as immediates, not copied from ROM.
- **Readers:**
  - menu `0x103791CA`;
  - the Custom Image screen bars `0x103CB7F8…0x103CBAE0` (tonecheck/configured only);
  - `0x1044BBEA`;
  - `store_load_tone_defaults`.

### 3.4 Coverage evidence

- `tonecheck` and `configured_*` only:
  - `CImageTuning_PreviewColor 0x103C1AE8` → `CColorStageMatrix::Run` and `0x103C1FF0`, called from `0x103CD542`. This is the Custom Image screen's own colour set-up [G].
  - The CColorDb getters `0x103CB864…`.
- Every shot (shoot_three ×3, cp3, mono):
  - `CImageTuning::Run` and all stage Runs;
  - `lut_xor_scramble` ×2;
  - `colordb_matrix_for_exif 0x103C1D8C`, 48× per shot from `0x1044A67C` (Exif/MakerNote area) [G purpose].
- `cp3_play` and `menu_then_shoot` only: `CCrossProcess::Select`, `xp_get_curves`.
- Digital filters: **no scenario runs any filter**, so everything in §2 is static.

## 4. Open questions

1. Filter request layout beyond the bytes above, and the playback caller that fills it (map-play's `PlaybackService::OnCmd45`).
2. Whether the resizer's `0x708004` LUTs apply before or after the matrix. 0x10504FFC uses YCC→RGB and 0x105051C8 uses RGB→YCC, so the LUTs are probably in RGB between the two passes [G]. A filter scenario with `-Dprobe` on `0x103F1FEA` would settle it.
3. What T+0x78 (store k5, recipe "Hue2", Muted's 8) actually drives. Also how the 13-entry curve tables are indexed (contrast + key?).
4. The purpose of `lut_xor_scramble` (anti-tamper? a DMA format?) and where T+0x5C comes from.
5. The roles of stages Front, E00, 900, 300 and 700, and the hue-sector block `0x40100560…6DC`.
6. Which Pentax menu names match Cross / Bubble / FreeRectRotation / BaseMake / Hdr, and which filters K-x actually exposes.

## 5. Seen elsewhere

- `0x103A6B9A`: handler for `0x10E0001…8`, driver `0x103EA39E`, IRQ source `0x80000003` → `0x1052DBBE` → block `0x400D0000`.
- `0x103EB546…`: IRQ-source → block-enable table (`0x105E95E4`): source 0 `0x40020000`, source 1 `0x400F0000`, source 3 `0x400D0000`.
- `0x103D204A`: DSP status field setter (named by others). `0x103D2018` is called around it in every service handler.
- `0x104FB556`/`0x104FB588` (5 callers in capture/settings): an object at `0x104FB8D8` (vtable `0x106410FC`) with a lock. It is not a filter.
- `0x1044A67C`: calls `CColorDb` and `0x103C1D8C` 48× per shot (Exif writer?).

## 6. Process note

Early in this session I ran `decomp/kx` with no arguments. Its default action is `build`: it rsyncs `decomp/src` to the box and starts a rebuild of `~/kxdecomp`. The local pipe closed after 30 lines; `raw.txt` was not pulled (still Nov 5). At 07:18 at least two other map2 agents did the same, and their builds were still running on the box at the time of checking. Only `./kx fn` is read-only.
