# K-x DSP map: storage and transfer (map2 `map-files`)

Names: `kx-names-files.tsv` (473 rows: 192 C, 178 L, 103 G). Tags: [C] ran it or read the code end to end, [L] likely, [G] guess.
Evidence runs (Mac, my workspace `agents/map-files/`): coverage from `agents/cov` (boot_idle, shoot_three, playback, ...); string-probe runs p1 (snapshot shot + PLAY), p2 (cold boot + shot + PLAY), p3/p4 (DCF probes, windowed coverage + call-sequence trace of the shot). The string probe (`-DprobeStr=true`, prints C strings at r4..r7) and `KxCov -DcovTo/-DseqLo/-DseqHi` are small hooks in `agents/map-files/src/KxBoot.java`, `KxCov.java` (against the cov src, not r17).

## Layers, top to bottom

```
StoreImage (task 28) / PlaybackService / PTP
   │  messages (bit IDs)                         ExifWriter / ImageFileWriter (0x1042E..0x1044D)
FileService  task 4, tbl 0x105EFEB0 ──► Dcf (0x10422..0x10428) ──► FileSys (singleton C006423C)
                                                                      │ vtable slots
                                                                FatDrive (vtbl 0x1064DF78 / iface 0x1064E050)
                                                                      │
                                                     ERTFS (EBS) 0x10565..0x10575: po_open, pc_mkdir, ...
                                                                      │ device callback FatDrive::DeviceIo 0x1054EF6A
                                                     SdCard / SdHost driver 0x1038A..0x1038E (SDHCI at 0x67000000)
```

### 1. SD host driver [C/L]
- `SdHost` register accessors 0x1038DA3A..0x1038E36A (object +8 = register base). All 105 named from the code, with SDHCI register and bit names [C].
- `SdCard::SendCommand` 0x1038AC12 [C]. One wrapper per command; the CMD index is the ldi to r5 (`idx<<8|flags`), e.g. 0x1038AF62 CMD17, 0x1038AFF6 CMD24, 0x1038B034 CMD25, 0x1038B188 CMD55, plus MMC CMD1/6/8/14/19 [C/L]. CMD36/37 wrappers exist but never run [G].
- Init: `SdCard::Mount` 0x1038A32E → `SdHost::Initialize` 0x1038CBE8 → `Identify` 0x1038CCE0 (CMD0, CMD8, ACMD41 loop) → `InitSequence` 0x1038CD96. The order matches the sim SD log (CMD2, 3, 9, 7, ACMD51, CMD6×3, reselect, ACMD42, ACMD13, CMD16, ACMD6) [L].
- Data: `ReadBlocks` 0x1038A54A and `WriteBlocks` 0x1038A634 [C]. They pick single or multi block, PIO or DMA, with or without CMD23. The DMA variants are the ones that run. The DMAC moves data through the data port.
- IRQ 47 handler 0x1038A402 [C]. The driver mostly polls.

### 2. ERTFS (EBS) file system [L]
- Identified by its strings: `CRERR_*` and "Type A to abort R to Retry" (critical error handler 0x10565EA0), exFAT format dump 0x1054DD10, reserved-name tables. The flag values confirm it: `po_open` 0x1056D548 gets 0x102 = PO_RDWR|PO_CREAT and mode 0x80 = PS_IWRITE [C].
- API named: po_open/close/read/write/lseek, pc_mkdir/rmdir/unlink/mv, pc_get/set_attributes, pc_stat/fstat, pc_free, pc_diskflush/diskclose; errno, mutex and drive-lookup helpers.
- Internals (FAT, cluster and block cache, 0x10565..0x10575) are not named.
- The device callback is `FatDrive::DeviceIo` 0x1054EF6A → `ReadSectors` 0x1054FC68 / `WriteSectors` 0x1054FB76 → SdCard.

### 3. FileSys / FatDrive (Pentax C++ facade) [C]
- `FileSys::Instance` 0x10552890. Each method takes the drive object and calls one virtual slot of iface 0x1064E050. Slots: +10 Mount, +18 Unmount, +20 Open, +28 Close, +30 Read, +38 Write, +40 Seek, +48 Delete, +50 MkDir, +58 RmDir, +60 Rename, +68/+70 Get/SetAttributes, +78 Stat, +80 FStat, +88 GetFreeSpace, +90/+98/+A0 FindFirst/Next/Close, +A8 FindFileByPattern, +B0 SetFileTime [G], +B8 GetLastError.
- Probes confirm the paths: Stat of `C:\KB492B.BIN`, `KB492.BIN`, `KB492C.BIN` (firmware-update files), `C:\MODSET.492` and `C:\MISC\AUTPRINT.MRK` at boot; MkDir `C:\DCIM`.
- A JPEG is written as Seek(0), Write(0xEF80 bytes: Exif header with thumbnail and screennail), Seek(0xEF80), then Write(main JPEG, 0x503273 bytes) in one call. Total 5,317,107 bytes [C].
- `FileInfo` 0x105514A6 (~50 callers) is a stat result object, not a lock [C].
- Aligned with map-play: `FindFileByPattern` = slot +A8; `Dcf::FindImageFile` 0x1042442C.

### 4. FileService (task 4) and DCF [C/L]
- `FileService::Execute` 0x1044F8A4 (= map-os task04). Table 0x105EFEB0 has 30 entries `{msg bit, reply 0x100xx, pmf}`:
  - 1 CreateImageFile, 2 FindImageFile, 4 CloseImageFile
  - 0x20000 UpdateRemaining (runs before each shot)
  - 0x800000 MountCard: Mount "C", MkDir `C:\DCIM`, scan
  - Others classified by which FileSys ops they reach (Delete, Protect, NewFolder, ...) [G/L].
- `Dcf::CreateImageFile` 0x10422DF2 [C]:
  1. `PrepareFolder`: folder name from `MakeFolderName` 0x10427852 = number + MMDD (`100_1105` with rtcTime 11-05; `100_0101` on a stock unset clock); MkDir if missing.
  2. `ScanFolder` with FindFirst `????????.???` and max file number.
  3. `DcfPath::SetFileName` 0x10427A54 copies `IMGP0001.JPG` into template 0x105EC580 (`" :\DCIM\        \        .   "`) at offset 0x11.
  4. `GetFullPath`, then Open.
- Name checks: `DcfNameChecker` 0x10428CCA, ctype table 0x1064F5B8. The file prefixes `IMGP` and `_IGP` (AdobeRGB) come from the firmware header (0x1000008E / 0x10000093) through getters 0x10369628 / 0x10369630.

### 5. Exif / MakerNote writer [L/G]
Shot trace (p4) from 530.0M to 531.98M:
1. `ExifWriter::BuildHeader` 0x1044CDC2 → `BuildIfdTree` 0x10446BA2.
2. Entries are created with `ExifIfd::AddDefaultEntry(tag)` 0x1042E4D8. It switches on the tag's high nibble to per-range default type/count tables, e.g. 0x1042E5BC: 829A RATIONAL×1, 8827 SHORT [C].
3. Values are filled by 0x104408DE / 0x10440CB8; the thumbnail IFD1 by 0x10441224.
4. The "Exif" APP1 signature is written by 0x104422AC.
5. Serialization runs in a separate active object (0x1044690E): TIFF header "MMII" 0x1044C894, IFD loop 0x1042EF78, `MakerNoteWriter::WriteEntries` 0x104448A6 (the counterpart of map-play's `MakerNoteReader::DispatchTag` 0x10438DE8), PrintIM 0x1044466A.
6. Finally `WriteToFile` 0x1044231A.

There are no literal tag tables: tags are immediates in code. `exiftags.txt` in my workspace lists the 141 functions with tag constants.
**For XPan:** PixelX/YDimension sit in `AddDefault_Axxx` 0x1042E90A and the fill functions; the thumbnail and screennail sizes are set in 0x10441224 and the MakerNote preview tags.

### 6. USB / PTP [G]
- No USB scenario, so this part is static only. About 100 vtables in 0x105F7E00..0x10602000 (ctors 0x104AD..0x104C1).
- Named:
  - `CPtpOperationFactory::Build` 0x104B8B18 (allocates about 25 operation objects)
  - `CUsbDeviceProtocolFactory::Create` 0x104BE89E
  - The `PtpFileService` FileSys users 0x104AC7DC..0x104AF404 (storage free space, delete, protection, DCIM folder, path building)
  - PTP date formatting 0x104B1E46
  - PictBridge DPS file-name table 0x1061590C
- The "(Class)" strings are CaptureMem_Alloc/Free tags (map-mem), not trace output.
- PTP opcodes are not present as immediates (only 10 hits), so the operation-to-class mapping is open.

## Open questions
- The USB device-controller driver and its interrupt were not found (map-os names task 57 `task57_usb_Run` and Int46Handler 0x104A70FE; is 46 USB?).
- PTP opcode-to-operation-class table; MTP support level.
- ERTFS internals (FAT/cluster/cache, LFN); exFAT is present but untested.
- FileSys::DriveOp30/38/58/60 (run around Mount at boot): probably write-protect or lock/unlock and media-change handling.
- PEF/DNG writer path (RAW shots not run). The DCF folder-number rollover (folder 101) sits in `Dcf::UpdateNextNumber` 0x10422FB6.
- FileService handlers 0x10..0x8000 and 0x80000..0x400000 [G].

## Seen elsewhere
- 0x10553BB4.. kernel hooks (map-os). 0x10559662 printf stub (map-os).
- 0x104E0B48/80/A6 CaptureMem (map-mem).
- AUTORUN script interpreter 0x104C2ADA / 0x104C2E5C (`C:\AUTORUN.%03d`, factory script; debug-mode session).
- Adjustment backup/restore 0x104C8CAC (`C:\KB%03dADJ.CSV`, the FileNotFound..OtherError texts are its error messages; debug-mode session).
- AVI/"mjpg" structures 0x10615CA8 (Movie, map-play).

## Process note
Early in the session I ran `./kx` with no argument once. It defaults to `build` (rsync and a box rebuild), and other agents did the same at that time. Use `./kx fn ADDR` only.
