# K-x DSP map: capture control flow (map2, agent `map-capture`)

2026-11-06. Scope: who calls whom and which messages pass, from the release press to the file write. Buffer sizes are in `kx-map-capture-mem.md`, dark frame/bulb in `kx-map-dark-interval.md`, the pipe-service framework, `PipeServiceFactory` and StoreImage IDs in `kx-map-play.md`, the colour engine in `kx-map-filter.md`.

Names: `kx-names-capture.tsv` (471 rows: 79 C, 337 L, 55 G). Tags: **[C]** ran it (shoot trace) or read the code end to end, **[L]** likely, **[G]** guess.

## Evidence

- **Shoot trace [C].** One Mac run (stock cold boot, card, `shoot_idle.scn`, r1-era tree from `agents/cov/src`) with the function-entry trace extended to print `vptr(r4)` and `*(r5+8)` (the message ID): `agents/map-capture/runs/t1/run.log` (662k entries, 300M–470M). Changed file: `agents/map-capture/src/KxBoot.java` (FN printf only).
- Coverage diff: `shoot_three` minus the six non-shooting scenarios = 1,695 capture-only functions (`agents/map-capture/cov/capture_only.txt`).
- Tools: `agents/map-capture/tools/` (`fr.py` call/const/xref DB over `insns.txt`, `classes.py` cfront vtables from constructors, `byvp.py` this-class per traced function, `trace.py` post→receiver matcher, `gen/gen.py` builds the TSV and skips every address another names file already has).

## 1. Objects and tasks [C unless marked]

| Object | vt | Task (pri) | Role |
|---|---|---|---|
| `App` 0x805FBA34 | 0x1059E4E8 | 52 (16) | "Capture Application Base" (map-ui `App`); `OnKeyInfo` 0x1024D50A sees SW-R |
| `CaptureProcess` 0x805FDCE4 | 0x105EAD0C | 41 (9) | shot state machine; `Run` 0x10400DD2, `OnEvent` 0x103FF43E (0xD000xx) |
| `CBS` 0x80600944 | 0x105EA138 | 40 (6) | sensor/readout sequencer (dark agent calls it `Capture_*`); `OnInterrupt` 0x103F6530, `OnEvent` 0x103F6706, task 0x103F6E5A. Class name from the `(CBS BULB)` tag in its bulb method [L] |
| `ReleaseSync` 0x80606DE4 | 0x105EBDF0 | – | body handshake: ready line 0x5A7.7, INT0 levels, Ae/Strobe message flags [name G, role C] |
| `GpioIntLine` 0x8062AA00 | 0x10646DE8 | – | port 0x5A7 pins + external INT0 [name G] |
| `BackEndService` 0x80607ADC | 0x105E8844 | 33 (12) | development pipeline sequencer; task 0x103E2D10 |
| `BackEndBrowser` 0x80607DFC | none | – | request pool/queue at BackEndService+0x320; queue object 0x8060BFF0 [L] |
| `CaptureRequest` 0x805D9754… | 0x105E825C (+0x4164) | – | one per frame (ctor 0x103D72B4); `ShootingInfo` data member at +0x284 (ctor 0x103B2D00, `(ShootingInfo)` tag) |
| `BackEndContractor` 0xC0056F08 | 0x105E7E34 | 34 (16) | reply decoder + post-store jobs (review image); `Run` 0x103D507A not entered in a shot |
| `CaptureCommand` | 0x105F2914 | 51 (16) | 27-opcode command dispatcher 0x10487F10 (packet +0x858/+0x859); never ran in any scenario [L] |

Interfaces (all cfront, `{delta16,0,fn}` entries, first slot at vt+8): +4 = listener (`OnEvent(id,val)`), +8 = ActiveObject (vptr at +0x18, Execute = its slot 0x18), +0xC on interrupt-driven classes = `CInterruptChain` listener (slot 0x10 = OnInterrupt(source,status)). Slot names follow map-play (dtor, Start, IsReady, Nop, OnEvent, Execute).

## 2. Release → raw frame [C]

```
41 frame SW-R → App::OnKeyInfo 1024D50A
   → CaptureProcess::RequestRelease 103FFE60 → PostReleaseFlag 10400000 (flag 0x10000)
CaptureProcess::Run 10400DD2 → Step 1040358A
   → PrepareNextFrame 104015E6 → BufferGate → ReserveFrameBuffers 104016B0
        → BackEnd_GetRequest 103E13FA → BackEndBrowser::AllocRequest 103E198C → CaptureRequest ctor
   → ArmRelease 104030EA → CBS::ArmRelease 103F70AE → ReleaseSync::SetReady 1041E80C
        (0x5A7.7 low, INT0 rising enabled)                                   330.72M
body INT0↑ → CInterruptMultipleChainBase::Notify → GpioIntLine::OnInterrupt 1051BA64
   → (0x40001) ReleaseSync::OnEvent 1041E6BE → (0x80001) CBS::OnEvent 103F6706
   → (0xD00002) CaptureProcess::OnEvent 103FF43E → OnExposureStart 10402220   332.72M
Run → CaptureFrame 1040235E
   → CBS::PrepareExposure 103F70C2: WaitAeMessage 1041E8A8 (43 frame, 1 s), ProgramSensor 103F9AE2
   → LatchShootingParams, CollectSettings 10402CBC, CaptureRequest::SetupForShot 103DA122
        (ShootingInfo::Snapshot 103B32B6, NR/DPC decisions, output size)
   → Capture_Expose 103F721A: SensorDma_ConfigAll, WaitInt0Low/High, INT3 (CBS::OnInterrupt src 3),
        StartReadout 103F9C30 (raw 0xCACA1E00), WaitVD 103F8E7A
sensor DMA done → ImageIntAggregator → CBS::OnInterrupt(0x8000000D) → OnWriteDmaDone 103F8CBC
   → ReadObStats 103F9DE2 → (0xD00005) CaptureProcess::OnReadoutDone 10402294    342.06M
   → SubmitToBackEnd 1040232A → BackEndService::Submit 103E350C                   345.00M
```

Event IDs carry the sender's class code in the high half: 0x4 GpioIntLine, 0x8 ReleaseSync, 0xA CPUCOM (Ae 0xA0001, Strobe 0xA0010), 0xD0 CBS→CaptureProcess, 0x20 YCC driver, 0xE0/0x206 JPEG drivers, 0xF0 BackEndService broadcasts.

## 3. Raw → file: the BackEnd stage machine [C]

`BackEndService` task 0x103E2D10 reads the request's next stage code and switches through **`tbl_BackEndService_stage_switch` 0x105E8A78** (codes 0x03–0x21). Each stage calls a `CaptureRequest::Prep*` job builder, then `ActiveObject::Post(service+8, req+8, 2)` with the request's message header (`+0` reply-to, `+4` job, `+8` ID, `+0xC` request). Each service answers through `BackEndService::OnReply` 0x103E265C (listener), which calls a `CaptureRequest::Done*` and advances. One stock JPEG shot ran, in this order:

| Step (M) | Stage | Message → service (Execute) | Work in this shot |
|---|---|---|---|
| 345.14 | 05 | 0x10E0001 → BayerFrameOperation (0x103A6B9A) | no-op, replies 0x20D0001 |
| 345.23 | 04 | 0x1180001 → DpcService (0x103A7C1A) | DPC level check |
| 345.54 | 06 | 0x608001 → PreStageService (0x103B9BDC), held at BackEndService+0x78 | `PrepPreStage` 0x103DCEE2 builds WB/tuning; service does ~1k heap ops |
| 346.68 | 07 | 0x600001 → YccService (0x103A7726) | YCC job, `CImageTuning::Run` |
| 347.18 | 09 | 0x10E0001 → PipeSvc307 (0x103BA0F8) | no-op |
| 347.25 | 0A | 0x10E8001 → Suppre (0x103B6B78) | no-op |
| 347.35 | 0B | 0x708001 → FRes (0x103ABAFA) | ResizerDriver/ImgProcDriver jobs (screennail/thumb planes) [L] |
| 348.32 | 0C | 0x708001 → PipeSvc20C (0x103A5232) | no-op |
| 348.38 | 16 | event 0xF00005, CaptureProcess::OnBackEndDone | |
| 348.50 | 0D | 0xC00002 → JpegCodecService1 (0x103AF0FA, unit 1) | trial/main/screennail/thumb encodes |
| 348.95 | 21 | 0x800001 → StoreImage (0x103B3E8E) via `Stage_Store` 0x103E3F4C | EXIF + FAT write (map-files) |
| 349.17 | – | 0x10E8005 → ImgProcService, 0x708005 → ResizerService (posted by BackEndContractor) | instant review |

Not run in this shot: stage 03, 08, 11–15, 18–1C (StoreImage 0x800002/0x800005), 1D/1E (DigitalFilterService 0x1100001/0x1100003, map-filter). `BackEndContractor::OnReply` 0x103D2D98 lists the whole reply alphabet: 0x20C/0x20D/0x20F, 0x300–0x307, 0x600002, 0x800001–3, 0x110000x, 0x1160001, 0xF0000x.

## 4. Name conflicts (not my rows; for the merge)

- 0x103A6B9A: filter `Blk400DService::OnMessage`, os task 12 `Blk400DService`. Its own Start/Nop slots (0x103A6AE2/0x103A6B44) carry the `(BayerFrameOperation)` tag, so the class is **BayerFrameOperation** [L]. os's "11 BayerFrameOperation" is a sibling class (vt 0x105E007C).
- 0x103ABAFA: filter `ResizerServiceA::Execute`. Slots 0x10/0x20 carry `(FRes)`, so the class is **FRes** (a resizer service; both names fit).
- 0x103F6530: xpan `CaptureObj_OnEvent` = `CBS::OnInterrupt`; 0x103E2D10: capture-mem `BackEndService_Handler` = task body (Execute is a 2-byte stub).
- 0x1048AD8A: os `CaptureCommand::Execute` (vt 0x105F2E28, task 5). The `(CaptureCommand)` tags are in cases of 0x10487F10 (vt 0x105F2914, task 51), which play listed as `PlaybackService_task51`. I treat 0x105F2914 as CaptureCommand [L]; 0x105F2E28 is unresolved.
- 0x103B2D00/0x103B30EA `ShootingInfo` are a non-virtual data class inside the request; the pipe service at factory+0x3C (play: ShootingInfo/ImgOpService) is a different class.
- Task numbers: os and map-mem's `tasks.txt` number the pipe tasks differently; the tasks.txt class labels for tasks 9–29 come from nearby tags and are partly wrong (task 18 is JpegCodecService, not ShootingInfo).

## Open questions

- Stage-list construction: which code writes the per-request stage codes (BackEndContractor or CaptureRequest `SetupForShot`), and which settings select stages 03/08/18–1E (RAW, NR, digital filters).
- PreStageService 0x608001: what it does beyond buffer arrangement (G).
- CaptureProcess `OnEvent2` 0x103FFBD8 (0x1110001…) and the 0xD00001/0xD00010/0xD0001F cases.
- Real names for PipeSvc307 (vt 0x105E10B0) and PipeSvc20C (vt 0x105DFFD4).
- `ReleaseSync::WaitBodyFlag` 0x1041E8FC: which body message it waits for (Strobe 49 per the release note) [G].

## Seen elsewhere

- 0x1039BCF2/0x1039BE24/0x1039B276: UI review display posting 0x10E8003/2 and 0x708001 (map-ui).
- 0x103440C8, 0x101B8D06: Icon/Font decoders posting 0x4 to GfxHuffService (map-play).
- 0x10455CCA…0x10456066: IndexProcessPipeService self-posts during the shot (map-play).
- 0x103D204A `DspStatus_SetField` is the busy/status writer called around every stage (map-mem/dark).
- 0x103D1E60 + 0x103D1E92…0x103D1EC4: a debug-trace singleton (vt 0x105E76C0) with empty per-service hooks in the release build.
