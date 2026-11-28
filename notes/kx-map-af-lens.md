# K-x map: AF focus shift (M2) and lens identification (M3)

Agent map-af, round map1, 2026-11-06. Firmware 1.03 (DSP `kx103_main.bin`, body `kx103_bodycpu.bin`).
Tags: **[C]** confirmed (read the code and/or ran it), **[L]** likely, **[G]** guess.
Workspace: `~/pentax-kx-hacks/agents/map-af/` (PoC in `poc/`, helper scripts in `work/`). Names: `kx-names-af-lens.tsv`.

## Summary

- **A6 = AF focus shift, signed 16-bit µm, big-endian.** The DSP keeps it as `param[2]` ("PINT OFFSET") of its camera-log parameter store and sends it once per boot (`A6 02 00 00` = 0 in the simulator). The body adds it, together with the factory sensor offset and a body-side per-lens table, to every phase-detect defocus result. Live view (contrast AF) is not affected.
- **`48 Lens` is the body's 67-byte lens record, byte for byte the same as PEF maker-note tag 0x0207 LensInfo.** Lens identity = `byte0 & 0x0F` (kind) + u16 bytes 2–3 (lens no.), i.e. exiftool's LensType "7 222". The current focal length comes from byte 13 (LC8), plus byte 41 for kind 7, and `46` frames update it while zooming.
- **A DSP-only per-lens AF adjustment works in the simulator.** The proof of concept hooks dispatch case `0x48` and the boot A6 send, looks up `(kind, no)` in a table in free flash, and sends `A6(param[2] + shift)`. Sending A6 from inside the CPUCOM receive task did not deadlock, and the boot scenario still passes.

## M2: AF focus shift

### DSP side

| What | Where | Conf |
|---|---|---|
| A6 sender `CpuCom_SendA6(sender, u16)` | `0x10387582`: puts the value big-endian into 2 bytes and calls the generic sender `0x10387D14` with index 0x26. The command table `0x105DD71C` holds {cmd, tx size} for 0x80–0xD9 and `0x105DD7C2` the rx sizes. It is fire-and-forget: there is no wait, because the rx pointer and the wait byte are both 0 | [C] |
| A5 sender `CpuCom_SendA5(sender, u8)` | `0x1038755E` (index 0x25, 1 byte) | [C] |
| **Boot sender** | `0x104A448E` (camera-control/settings object, task 55, called from the boot settings routine `0x1049F00E`). It does `A6(param[2])`, with `param[2] = 0x104E007C(*(0x1037A35C()+0x24), 2)`. Sim: `A6 02 00 00` at step 79.98 M, `rp=104A45A2` | [C] ran |
| Boot order | `0x104A1234`, also from `0x1049F00E`, waits up to 1000 ms for event flag bit 0x10, which the lens listener sets on message `0x48`. So the **lens record arrives before the boot A6**. Sim: 48 at 79.73 M, A6 at 79.98 M | [C] ran |
| Setter `SetAfPintShift(obj, v)` | `0x103CC966`: `param[2] = v` (both the RAM copy at `obj+0xC` and the backing block `*(obj+8)`, via `0x104E0028`), then `A6(v)` | [C] |
| Getter `GetAfPintShift(obj)` | `0x103CC99C`: reload the RAM copy from the backing block (`0x104DFF9A`, 0x90 bytes), return `param[2]` | [C] |
| `SetAfPintMode(obj, 0..3)` → A5 | `0x103CC8DA`. `GetAfPintMode` `0x103CC91C` requests `57` and returns its byte 2 | [C] |
| Parameter store | `{vtbl, ?, *backing, ram[0x90]}`. Value n is a u32 at `+4+4n` (`0x104DFCB0` set, `0x104DFCFE` get). Indices: 0 = TOTAL COUNT, 1 = WIRELESS CH, 2 = PINT OFFSET (labels in the CAMERA LOG DATA screen `0x104D2C0A`). Indices 3 and 30–33 are used elsewhere | [C] labels; whether it is EEPROM-backed is [L] |
| **Only writer of the shift: a debug screen** | UI screen class with vtable `0x10593AF4` (ctor `0x101E0510`, created by the screen factory `0x102483CE`). Init `0x101E05A8` reads the A5 mode. Fields: `+0x90` = A5 mode (0–3, cycles), `+0x94` = delta (±10 per click, clamped to **±120**: `0x101E10C2`), `+0x98` = dirty. Exit `0x101E0672`: `A5(mode)`, then `SetAfPintShift(param[2] + delta)`. The display `0x101E0FCA` shows the current `param[2]` with a sign | [C] code; how it is reached (debug menu / MODSET) is [G] |
| AF PINT DISP (debug menu item `AF_PINT_DISP`) | `0x104D29A4` requests `56` and `57` (`0x1037FF14` = request message by index; table `0x105DB9A8`) and prints `ICCD PINT %4d[UM]`, `OBJ 2M %4d[MM]` (from 56), and `PINT SHIFT %5d[UM]` = 57 s16 bytes 0–1, `COLOR CORT %5d[UM]` = 57 s16 bytes 3–4 | [C] |
| `57 AfPintShift` (5 B) | s16 BE shift (0–1), u8 A5 mode (2), s16 "color correction" (3–4; the body sends 0) | [C] |
| `SetAfPintShiftInformationData` | `0x10380B58` (dispatch case 0x57). The only readers of 57 are the debug screens above (`0x103CC91C`, `0x104D29A4`); no AF/LV code reads it | [C] |
| **Nothing else sends A6** | Only `0x103CC966` (debug) and `0x104A448E` (boot) call `0x10387582`. Nothing reads a flash parameter sector or factory data for it, apart from the camera-log store | [C] |

### Body side

| What | Where | Conf |
|---|---|---|
| A6 handler | `0xA3A24`: `0x345EA = u16 rx`, `0x3460B \|= 0x10`. Not saved to flash; the DSP resends it every boot | [C] |
| A5 handler | `0xA39F6`: `0x345E8 = u8`. If it is non-zero and `0x34553` bit 2 is set, `0x346BD` bit 0 is set. `0xBF998` uses mode 2 / 3 to select AF sensor lines 0–8 / 9–19 (it clears the flag nibbles in `0x34F10[i]`), so A5 looks like a **factory AF test/adjust mode** | [C] code; meaning [L] |
| **Where the shift is applied** | `0xC4F98`, called from the phase-detect AF step `0xC55C8`: `def(0x34BAC) = raw(0x34CC0) − 0x100`; `corr = ICCD(0x34E0E) + shift(0x345EA) + lensTab(0x34E76)` (each term can be switched off by `0x34CAD` bits 2/3/4, all off if `0x34E1E` bit 2); `corr >>= 2` (asr); optionally `− adj7[4]`; `def += corr·256/K` (`0xC5186`: sign-magnitude, saturates at 0x7FFF; K = `0x34CC4`, a per-AF-sensor-line coefficient from `0xE7078+0x70`). Then `0x34B70 += def` | [C] |
| Units | **µm**: the DSP prints the same value as `PINT SHIFT … [UM]`, and it is summed with the ICCD offset, also printed in `[UM]`. The defocus path itself works in 4 µm steps (asr 2) and is then scaled per sensor line, so one A6 unit is 1 µm of image-side defocus with 4 µm resolution | [L] (strong) |
| Sign | Positive is added to the defocus. Whether that moves focus forward or back is not traced (the drive direction comes from `0x34B70` and `0x34B53` bit 7 in `0xC575E`) | [G], test on a body: +100 / −100 |
| Limits | Body: s16, no clamp; the conversion saturates. DSP debug UI: ±120 µm per edit in 10 µm steps, but it adds to the stored value | [C] |
| Per AF point | The same µm value for every point, converted with each line's own K | [L] |
| Contrast / live-view AF | Not affected: the DSP has no reader of 57 or `param[2]` outside the debug screens, and the body applies it only in the phase-detect path | [L] |
| **Body's own per-lens table** | `0xC50BE` (called after the ICCD offset is loaded, `0xC07DE`): adjustment record 0x0F (`0xC8F52(0xF)`) holds up to 5 entries `{selector 1/2/4 at +4+i, lens id at +0x18+i, s16 µm at +0x2C+2i}`. The selector picks which lens byte (`0x3412B`, `0x3412A`, `0x34113`) to compare. The match goes to `0x34E76`. This is factory body flash (the DSP's `CPU_ADJ_DAT_WRITE` could write it), so it is not the route for a user feature | [C] code |
| ICCD offset | `0x34E0E = 0xBAA5C()` (adjustment data), also sent as `56` byte 0–1 | [C] |

## M3: lens identification

### `48 Lens` layout (67 B). Body builder `0xA8E74`, DSP table `0x105DC090`, accessor `0x103815CC`

| Bytes | Body source | Meaning | Conf |
|---|---|---|---|
| 0 | `0x3451C` | bits 0–3 **LENS KIND** (= LensType series, 7 for DA L 18-55), bits 4–7 flags (0x8 set in the sample) | [C] |
| 1 | `0x3451D` | fields 6–9: bits 0–1, 2–3 (field 7 indexes a ×10/×5 multiplier table `0x105D5D78` in the focal calc, probably a converter), bit 4, bit 5 | [C] layout, meaning [G] |
| 2–3 | `0x3451E/F` | **LENS NO.**, u16 BE (field 10 is special-cased as 16-bit). The sample has 0x00DE = 222 | [C] |
| 4 | `0x34129` | Sub-IC aperture-ring state (bit 0 = ring off A) | [C] source, [L] meaning |
| 5–36 | `0x34100–0x3411F` | **Lens ROM LC0…LC31** (LC0 = byte 5, LC2 = byte 7, LC8 = byte 13; labels in the DSP dump) | [C] |
| 37–50 | `0x34140–0x3414D` | 2nd lens data block (extended/KAF3 data) | [C] source |
| 51–66 | `0x34160–0x3416F` | 3rd lens data block | [C] source |

- **Ground truth.** `RAW_PENTAX_KX.PEF` maker note **0x0207 LensInfo is 67 bytes**: `87 30 00 DE 52 28 D6 15 F9 74 65 92 21 A8 89 …`. Tag 0x003F LensType is `07 DE`. In the same file, 0x0205 (19 B), 0x0206 (24 B) and 0x0208 (23 B) have the sizes of `42`, `43` and `49`, so the DSP copies the body messages into the maker notes. [C] (parser `work/mn.py`. The DNG has a PENTAX-private block that the parser doesn't handle.)
- **Current focal length.** `0x10369944` = `table_u32 0x105D58F8[LC8 − 0x40]` (1/100 mm). For kind 7 it adds or subtracts `0x105D5D98[byte41 & 0x7F]` (bit 7 = sign), and has special cases for a few old lenses. For the sample: LC8 = 0xA8 → 2625 = **26.25 mm, the same as maker-note FocalLength 0x0A41**. [C]
  - **`46` (17 B) updates the zoom.** Handler `0x10381696` writes its bytes to lens bytes {0,1,2,3,4,7,13,14,16,17,18,19,22,29,35,41,46} (table `0x105DC368`). So LC8 and byte 41 follow zooming without a new `48`. [C] code + ran (the 46 path ran in the sim)
- **Unique ID.** `(kind, lensNo)` is the Pentax LensType. Third-party lenses can share IDs (exiftool lists several Sigma/Tamron entries under one ID) [L], and there is no serial number, so a table can't tell two copies of the same model apart. Secondary keys if needed: LC3/LC4 (fixed bytes) or the min/max focal length.
- **Distance.** The AE object has `Distance`/`FocalLength` at `+0x30/+0x34` (debug print `0x103BAC9E`), filled from lens bytes. Byte 14 (LC9, nibbles = fields 25/26, also carried in `46`) is the likely distance encoder. [G]
- **Body ↔ lens link.** `0x9CE90(cmd, dst, len)`: the command byte goes out on port pins (`0x8A0FE/0x8A15E/0x8A11E`, `0x8728C/0x87422`). The data bytes come in on **MFS serial ch2** (`0x84A76(2)`, RDR read `0x85624`), with an error/retry byte at `0x34122`. Examples: cmd 0x31 → 8 B at `0x34100`, 0x39 → 4 B at `0x34115`, 0x64 → 2 B at `0x34119`. The lens code is at `0x9B000–0x9E500`. [C] calls, [L] the pin roles.

### What the DSP does with a `48` (simulator)

- Dispatch case `0x48` (`0x1038007C`) → `SetLensInformationData(this, data, 1)` (`0x10380570`, full copy into the double buffer at `cpuinfo+0x74`).
- The notifier `0x10380276` then sends index 9 to listener `0x104A115E`, which posts **event 0xA0009 → flag bit 0x10** of the camera-control object (only waited on at boot, `0x104A152C`).
- `46` (index 8) has no listener. [C] ran with `-Dprobe`.
- In an idle simulated camera nothing else reacts. The AE/UI readers (`0x1048EC42`, `0x10415154`, …) run only during metering, UI or capture.
- The CPU-info object is `*(0xC0055680 + 0x1C)`, i.e. `*(0x1037E1DC()+0x1C)`. [C] ran (watch).

## Design sketch: per-lens AF fine adjustment, DSP only

1. **Hook A, lens received.** Point the jump-table entry `0x105DD318` (case 0x48) at a stub in free flash. The stub runs the original case (`0x103899F2`, `0x10380570(this, data, 1)`), calls `afl_send(data)`, and jumps to the original tail `0x10380262` (r4 = 0x20). This runs in the CPUCOM task (task 8). Sending A6 from there is safe because the A6 path does not wait; this was **verified in the simulator**.
2. **Hook B, boot.** Retarget the `ldi:32` at `0x104A459A` (the boot A6) to a stub. The stub copies the current lens with `0x1038153E` (ctor, 0x48-byte stack object), the getter `0x1037F756(*(0x1037E1DC()+0x1C), obj)`, and then calls `afl_send(obj+4)` (dtor `0x10381598(obj, 2)`). This keeps the stock ordering and still includes `param[2]`.
3. **`afl_send(p)`.** Compute `key = (p[0]&15, p[2]<<8|p[3])`. Look it up in a table of `{u8 kind, u8 0, u16 no, s16 µm}`, ended by 0xFF, giving `shift` (0 if absent). Send `A6(param[2] + shift)`; `param[2]` keeps any service adjustment.
   - Optionally skip the send when the value hasn't changed (needs 2 bytes of RAM).
   - Zoom-dependent shift: also hook case `0x46` and key on LC8 (byte 13) bands. Not needed for v1.
4. **Where the table and menu live.**
   - Defaults: free flash (the PoC uses `0x10660400`; the filmsim mod uses `0x10650000`).
   - User-edited values need storage. Options:
     - (a) reflash with a new table (simplest);
     - (b) a small SD-card file read at boot into RAM;
     - (c) spare words in the camera-log store (35 u32; indices 0–3 and 30–33 are used, the rest unverified [G]).
   - **Menu: reuse the debug AF-shift screen** (vtable `0x10593AF4`). It already does ±120 µm in 10 µm steps and shows the current value. Patch its exit handler `0x101E0672` to store the delta into the current lens's table slot (key from the getter as in hook B) instead of `param[2]`, and point a reachable menu item at the screen factory id that builds it.
5. **Limits.** Keep the user range to about ±200 µm (the body has no clamp). Test the sign on a real body before it ships ([G]).

### Proof of concept (simulation only, never for a camera)

- **Files.**
  - `~/pentax-kx-hacks/agents/map-af/poc/mkpatch.py` hand-assembles 248 bytes at `0x10660000` plus a table. It writes `afl_poc.patch` (`-DpatchFile` format, with `was` checks on both hook sites) and `afl_poc.bin` (checked with objdump).
  - `poc/msgs-lens.txt` = default cpu-msgs plus the PEF lens record (7/222), a `46` zoom update at 250 M, lens 7/223 at 300 M and lens 7/0x123 at 340 M.
  - `poc/run.sh` reruns it.
- **Result** [C]: `A6 02 00 28` twice at boot (hook A, then hook B: +40 µm for 7/222), `A6 02 FF C4` at 300 M (−60 for 7/223), `A6 02 00 00` at 340 M (unknown lens). The rest of the boot command sequence is unchanged. `scenarios/boot_initial_setting.scn` with the patch: **PASS (3 expects)**, same CRCs as stock; the stock cpu-msgs have no 48, so hook B sent `A6 00 00`.

## What the emulator still lacks for this

- The scripted body only acks A6. To see the shift act on AF, a body-side model would need the AF sensor (ch0/ch4), the lens link (ch2) and the `0xC55C8` path. `KxBodyCpuEmu` runs the body firmware, but the AF sensor and lens are not modelled.
- `46`/`48` are only sent from scripts. Lens attach/detach (State/CpuSwitch bits) is not modelled; emu-tools' injection commands will cover sending them.
- The camera-log store's persistence (`*(store+8)` backing → EEPROM?) was not traced. The `-Dflash` image could show where `param[2]` lives.
