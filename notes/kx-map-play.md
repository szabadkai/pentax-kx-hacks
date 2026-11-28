# K-x DSP map: playback and media (map2 / `map-play`, 2026-11-06)

Names: [kx-names-play.tsv](kx-names-play.tsv) (410 rows). Tags: **[C]** read end to end or seen in a run, **[L]** likely, **[G]** guess.
Evidence runs: box coverage `agents/cov/out/r1` (copied to `agents/map-play/cov/`). Scenario `playback` (one shot, then PLAY at step 465.0M; PASS, decodes 640x480 then 4288x2848) and `configured_mono` (also ends in PLAY) give the playback set. **839 functions run only in those two** (diff against the other 9 scenarios). `cp3_play` ran **none** of them: its PLAY key was not acted on, so its `expect-decoded` failure is not a decoder problem.

Tools in `agents/map-play/`: `lib.py` (objdump-based call/const DB), `vt.py`/`vtabs.pkl` (cfront vtables), `covset.py` (coverage diff and edges), `tree.py`, `slots.py`, `layout.py`.

## 1. Framework: pipe services and active objects

- **Active object** [C]. A service class has three bases: +0 (ctor `0x101AE27C`), +4 an event-listener interface (`0x101AE16E`, one virtual: OnEvent), +8 a Task/ActiveObject (`0x101AEA14`; vptr at object+0x18, mailbox at +0x1C). The task runs `Task::EntryTrampoline 0x101AF252` → `ActiveObject::Run 0x101AEAE2` (map-os names), which loops `Mailbox::Receive` and calls the task vtable's entry 3 = **Execute(msg)**.
- **Primary vtable shape** for pipe services [C]: 1 dtor, 2 Start (`Task::Spawn(this+8, prio, 0x1000, 3)`), 3 IsReady (returns 1), 4 nop, 5 OnEvent(id, val) (system broadcasts 0xE00001..5, 0x20x0001), 6 Execute. Exceptions: FaceDetectPipeService has 7 slots (Execute = slot 5, slot 6 = interrupt handler on an interrupt-chain subobject).
- **Message** [C]: `{listener*, cookie, cmd, param*...}`. Sync call pattern (all `PlaybackImageClient::Call*`, 0x104675A8..0x10467D8E): `Message ctor`, `EventFlag::Clear(bit2)`, `ActiveObject::Post(service+8, msg)`, `EventFlag::WaitOr(bit2, *0x1057AADC)`. The service answers by calling `listener->vtbl[2](cookie-adjusted, replyId, cookie)`, i.e. the client's OnEvent, which sets the flag.
- **Command / reply IDs** [C for the ones listed]: JpegCodec 0xC00001..7; Resizer 0x708001..9 → replies 0x302000N; ShootingInfo 0x708001 → 0x3030001; ImgProc 0x10E8001..5 → 0x305000N; DigitalFilterService 0x1100001..E; IndexProcess 0x2020001/2; StoreImage 0x800001..9; Movie 0x30A000N; Audio 0x304xxxx/0x30Dxxxx; FaceDetect 0x30F000N.

### PipeServiceFactory (`g_PipeServiceFactory` 0xC00566CC, `Instance` 0x103A3ADE, `CreateServices` 0x103A3B16) [C]

| off | ctor | Execute | class (owner) |
|---|---|---|---|
| +0x04..+0x24 | 103A38BA … 103AB77C | | capture services incl. BayerFrameOperation +0x10, DpcService +0x1C, FRes +0x24 (map-capture) |
| +0x28 | 103ADF0E | **103AE0B4** | **JpegCodecService** (encode + playback decode) |
| +0x2C | 103AEF38 | 103AF0FA | second JPEG service (unit 1, encode; sim note 0x103AF2F4) |
| +0x30 | 103AFCA6 | 103AFDE4 | ? |
| +0x34 | 103AFECA | 103B0006 | GfxHuffService (0x40090000 font/graphics Huffman decoder; UI) |
| +0x38 | 103B0E4C | **103B0FC6** | **ResizerService** (RESIZE-B) |
| +0x3C | 103B2ABC | 103B2BFA | ShootingInfo (tag in same class block) |
| +0x40 | 103B6954 | 103B6B78 | Suppre |
| +0x44 | 103B6D54 | **103B6E96** | ImgProcService (0x40060000 block) |
| +0x48..+0x54 | 105485E2, 103B74CC, 103B9A5C, 103B9F80 | | ? |
| +0x58 | 103B3730 | 103B3E8E | StoreImage (also writes movie chunks) |
| +0x5C | 103AA3CA | 103AB204 | DigitalFilterService (map-filter; owns FilterDustAlart) |
| +0x60 | 1045615E | 1045633C | **IndexProcessPipeService** |
| +0x64 | 104E983A | 104E9C26 | **TrackObjectPipeService** |
| +0x68 | 104F2890 | 104F2C5E | **FaceDetectPipeService** |

## 2. Playback: classes

- **PlaybackService** [L name, C structure]: vtbl 0x105F1A34, ctor 0x1046A7D8. Its own task body is **`PlaybackService::Run` 0x1046C3D8** [C] (the function list has a split error: 0x1046C3D8 is inside "fn 0x1046C3AC"). Run waits on an event flag at this+0x44:
  - bits 0..9 = commands 1..10 (bit0 → `DisplayImage` 0x1047AB0C; bit6 → 0x1047B6D0; bit7 → `BuildFileList`; bit8 → `SelectImage`; bit9 → 0x1047B794);
  - bit 10 (0x400) = "command in this+0x28", 11..47, dispatched through `tbl_PlaybackService_CmdJump` 0x105F1B0C to `OnCmd11..47` (0x1047B7BA..0x1048560E).
- **Public API** [C]: 0x1046B3A0..0x1046C32E, about 50 `Request_cmdN` functions (OwnedLock::Acquire, store args and cmd, EventFlag::Set). Each is called by one UI proxy at 0x1026A960..0x1026C936. `Enter` 0x1046B358 / `Leave` 0x1046B36A are called by `Scr01E0_PlayMenu1::Enter/Leave` and by 0x1026B764 at the PLAY key.
- **Buffers** [C]: `AllocWorkBuffers` 0x10468816 makes 4 CaptureMem pools and a 0x21A8-byte context tagged "(PlaybackService)". Per-image buffers come from `AllocImageBuffer` 0x1045B0E6 (retries with Task::Sleep) and `FreeImageBuffer` 0x1045B19A.
- **PlaybackImageClient** [C]: ctor 0x10467E18, vtbl 0x105F154C. It copies five service pointers from the factory: +0x10 JpegCodec, +0x14 Resizer, +0x18 ShootingInfo, +0x1C ImgProc, +0x20 DigitalFilter. Sync wrappers: `ParseHeader` 0x104666A8 → 0xC00004, `Decode` 0x104665FA → 0xC00002, `Encode` → 0xC00001, `Resize5/6/2`, `ImgProc5`. Reply sink: `OnEvent` 0x1046643E.
- **ImageFileReader** [L]: active object, ctor 0x10437C56, vtbl 0x105EDB68, `Execute` 0x10437F24. It is built by 0x10438164 together with a format object: **ImageFileJpeg** (vtbl 0x105ED940, `Load` 0x10435198) [C, it ran]; TypeB 0x104341C4 and TypeC 0x10435EF8 are probably PEF/DNG [G].
- **JpegCodecService** [C]: cmd 0xC00004 = header parse (core mode 0x88; reply 0xC00007 with w/h/size from `JpegHw_GetHeaderInfo` 0x103EE432). cmd 0xC00002 = decode (mode 0x89). 0xC00001 = encode with retry. 0xC00003 = multi-output encode. Before decoding, `CheckDecodeParams` 0x103AEE64 rejects w/h > 0x2000, sizes not a multiple of the MCU, and data > 0xFED260 bytes. The HW layer at 0x1052E9D4..0x1052F4D8 (≈75 register accessors, all [C]) matches the KxJpeg register description: core 0x40030000, control 0x400/0x404/0x40A, DMA 0xF00..0xF28, tables 0x100..0x330.

## 3. Playback flow (scenario `playback`, steps in M instructions) [C unless marked]

1. 474.85 PLAY → 0x1026B764: `AllocWorkBuffers`, `Enter` → `OpenSession` 0x1045B958 → `PlaybackMovie::Create` 0x1045B9CA. This builds the AVI reader (`AviReader` ctor 0x104D8946) on every PLAY, even for stills.
2. 476.99 cmd7 → 0x1047B6D0 (waits on flags; media ready [G]).
3. 477.14 cmd8 → **`BuildFileList` 0x1045BFE0** [L]: `Dcf_FindImageFile` 0x1042442C (`FileSys::FindFileByPattern`, the first file operation, 477.23; FAT directory reads follow), date conversion 0x10464FB2 (tbl 0x105D87C4: 2009 plus days per month), ImageFileReader open. The newest file becomes current [G: the scenario had one file].
4. 477.36–478.39 **ImageFileJpeg::Load**: `ReadApp1Exif` 0x10435626 ("Exif"), `ReadTiffHeader` 0x104356E6 ("MMII"), IFD walk (`TiffIfd::ReadEntry` 0x1043AA8C, 131 entries, each by FileSys Seek+Read), EXIF tag store, then **Pentax MakerNote**: `MakerNoteReader::DispatchTag` 0x10438DE8 switches on 38 tag ids (2, 3, 4, 5, 8, 0xC … 0x7B; exiftool names in the TSV). **Tags 0x0003/0x0004 PreviewImageLength/Start give the screennail location.**
5. 478.42 cmd9 → `SelectImage`; 478.49 cmd1 → **`DisplayImage` 0x1047AB0C → `DecodeAndShow` 0x1047B060** (pass 1, screennail):
   - `ReadPreview` 0x1043779E (FileSys::Read, 478.51);
   - `DecodeJpeg` 0x1046DA26: `ParseHeader` (0xC00004; sim "JPEG0 header #1 … 640x480" at 478.68), then `AllocPlaneBuffers`, then `Decode` (0xC00002; "decode #2" 478.71: Y at 0xC9027000, 4:2:0);
   - `ScaleForDisplay` 0x1046E578 → `ResizeToScreen` 0x1046F318: ImgProc 0x10E8005, Resizer cmd5 0x708005, Resizer cmd6 0x708006 (`ResizerService::Cmd6` 0x103B25E2 → 0x103F24B0 → 0x103F2B1C → 0x103F2F56 → `ResizerHw_Start` 0x10533CA8; sim RESIZE-B jobs #6–#11 at 479.07–479.79), then the OSD redraw (GfxHuff decodes #65–67). LCD shows the image by 495M.
6. 481.55 pass 2, **main image**: `ReadMainImage` 0x1043781A (1.1 MB, multi-block SD reads until about 490.0). Header parse 4288x2848 (490.42), full-size decode at 1/1 scale (490.46; Y 0xC9027000/4288), `ResizeMainImage` 0x1047115E [G], RESIZE-B #13–#24 (490.66–492.35). The LCD CRC does not change: the full decode feeds zoom/quality, not the first view [L].
7. 480.10 cmd10 → 0x1047B794 (post-display bookkeeping [G]).

So **screennail vs main**: the screennail is the 640x480 JPEG that the MakerNote PreviewImage tags point to. It is read, decoded and resized first. The main JPEG is then read whole and decoded at full size into the same plane buffer.

## 4. Other playback-side services

- **IndexProcessPipeService** [C structure]: Execute handles 0x2020001 (→ `Process` 0x10456450 → `AllocBuffers` 0x10456A76) and 0x2020002. It is driven by PlaybackService `OnCmd39` 0x10480270 (9336 B, the index/thumbnail view) [L]. It did not run in the scenarios.
- **PlaybackMovie** (movie playback) [L/G]: tag functions 0x1045B9CA, 0x1045BAAE, 0x10486024, 0x10486204, 0x1050A580, 0x1050AFE6; reader chain 0x104DD7B8 (vtbl 0x106161B4 slot 10) → `AviReader` (vtbl 0x10615CCC, `ParseHeader` 0x104D8A60 memcmp "AVI hdrlINFOISFThydthymnJUNKmovi"). Audio playback uses `AudioService::BeginRecord`-family calls from 0x1050B2B8 [G].
- **JpegDecoder** (0x101B9EC4 singleton) [L]: a UI-level helper with two "(JpegDecoder)" buffers (0x9FDE, 0x70880) that posts 0xC00002 / 0x708001 to the factory services. Callers are 0x101E4F00/0x101E4F78 in the UI menu area (start-up image? [G]).

## 5. Movie recording [L, static only: no scenario records video]

- **MovieService** (vtbl 0x106162A0, ctor 0x104DDAA4, built by 0x1040ADDE in the live-view/capture area). `Start` 0x104DDA22 spawns its task; `Run` 0x104DDE5E (its own loop on event flags, ids 0x30A0001..6) is the recorder.
- **Per clip**:
  - `Movie::Prepare` 0x104DE308: "(Movie)" buffers, AVI writer, audio capture start;
  - `OpenFile` 0x104DEC82: StoreImage 0x800006;
  - per frame, `RequestFrameScale` 0x104DE9DE (0x708001) and `WriteChunk` 0x104DEAF2 (StoreImage 0x800007);
  - stop: `CloseFile` 0x104DED00 (0x800008), `Finish` 0x104DF222 / 0x104DEFC0 (constant 0x16E360), `ReleaseBuffers` 0x104DEE30.
  - `OnEvent` 0x104DDDB6 turns StoreImage replies 0x800006..9 and ShootingInfo 0x3030001 back into mailbox messages.
- **AviWriter** (vtbl 0x10615F84, ctor 0x104DA97C): `WriteHeader` 0x104DAE40 writes the FourCCs JUNK/LIST/hydt/hymn/movi; `WriteFrame` 0x104DB0A4 writes "00dc" video and "01wb" audio chunks. So the movie format is AVI with JPEG frames and PCM audio [L].
- **AudioService** (vtbl 0x1063FD64, ctor 0x104F0CEC, made by `AudioManager` 0x104F1F92 / static 0xC0063AD8): Start, Alloc/FreeBuffers tagged "(AudioService)", OnEvent ids 0x3040001/0x30D0001/0x30D1001, Run 0x104F11B0. The codec driver class is around 0x104D7000 (vtbls 0x10615B14/0x10615B6C) [G].

## 6. Detection and dust

- **TrackObjectPipeService** (factory+0x64, prio 19): `AllocBuffers` (vslot 3) runs at every boot (10 tagged buffers, 0x34..0x58). Execute uses HW 0x40140000 [L]; OnEvent id 0x2070001.
- **FaceDetectPipeService** (factory+0x68): `Start` allocates 4 tagged buffers at boot; Execute 0x104F2C5E (0x30F0001/2); interrupt handler 0x104F2CFE uses HW 0x40170000 [L].
- **FilterDustAlart** is a DigitalFilter (map-filter named its vtable slots). Its body is `Process` 0x1050E4AC, reached from `DigitalFilterService::OnMessage` 0x103AB204. Stages 0x1050EBB2 (downscale via Resizer 0x708003 / ImgProc 0x10E8002), 0x1050F23C, 0x1050F748, 0x1051016C [G]. Not run in any scenario.
- **"DUST REDUCTION"** is only a debug-menu title: `DevMenu5_Screen` 0x104CBAA2 ("Development Menu5": board ver, DSP chip ver, DUST REDUCTION TEST, MEDIA/DISPLAY/MEMORY TEST). The dust-shake mechanics are on the body CPU (not mapped here).

## Open questions

- Semantics of `OnCmd11..46` [mostly G]: which are zoom, scroll, delete, protect, rotate, resize/crop, DPOF, filter. One run per key (zoom, next image, INFO) would name them cheaply. The handlers and their UI proxies are already paired in the TSV.
- Bit meanings of cmd 2..6 (0x1047B5DA..0x1047B6AA) and of cmd7/cmd10.
- Which of ImageFileTypeB/C is PEF and which DNG (or AVI)? Check with a PEF on the card.
- `0x103AF0FA` second JPEG service (unit 1): is it used for playback re-encode (resize/crop save)?
- The 0x16E360 constant in `Movie::Finish` (1.5 M: byte or time limit?). What is the K-x clip size limit?
- 0x1046C3AC "SignalStop": confirm the split. 0x1046C3D8 needs its own entry in `functions.txt`.

## Seen elsewhere (not chased)

- 0x103EBB52: 0x2A-case switch on ids 0x80000001.. driving clock/power gates of every IP block (calls 0x1052DAE2 …); map-os / capture.
- Name conflicts with map-os:
  - 0x103B0FC6 is "CaptureAeModule::Execute" in kx-names-os. Here it is ResizerService (Cmd6 chain to RESIZE-B 0x10533CA8, seen in the run; map-filter agrees).
  - 0x103B0006 "task13_capturePrep_Execute" calls the 0x40090000 graphics Huffman decoder.
- 0x103B3730 StoreImage: commands 0x800001..9; 0x800006..9 are also the movie file open/write/close path (map-capture).
- 0x1040ADDE builds MovieService (live-view side; see the live-view session). LV and playback share ResizerService and ImgProcService.
- 0x1042A36A / 0x1042AB9A date formats and 0x1042A444 "Job %03d %03d - %04d %s" (PictBridge/DPOF print job?): map-files / USB.
- 0x1044E8A8 extension table JPG/PEF/DNG/THM/SCN/AVI; 0x1048BEC0..0x1048DD4A board test strings (debugmode session).
- 0x104CB608 Development Menu4 lens ROM copy; 0x104CC506..0x104D3F88 EEPROM/RAM editors, release counter, AF pint offset, version screens (debugmode session).
- 0x104EA566 ContrastAfService (map-af).
- `cp3_play`: the PLAY key ran no playback code, so the 4288x2848 expectation fails before decode (scenario issue, not codec).
