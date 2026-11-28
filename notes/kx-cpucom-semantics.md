# K-x CPUCOM message semantics (static analysis, fw 1.03)

This continues [kx-cpucom-fields.md](kx-cpucom-fields.md), which has the raw `{byte, mask, shift}` tables. Confidence is marked on every row:
- **[C]** confirmed: a debug label names the field.
- **[L]** likely: from data size and structure.
- **[G]** guess.

## How the data flows

- **Messages in.** Each received message goes to `Set<X>InformationData` (`0x103803AE…`), which keeps a double-buffered copy inside the CPU-information object.
- **Getters.** `0x1037F58A` + n·0x5C, with one step of 0x54 at `0x1037FBA6`. The 26 getters follow the setter order: State, CpuSwitch, Mode, Ae, Af, Lens, Strobe, Lv, PreALv, PreBLv, BvadDiff, Version, Bvd, Debug, ReleaseCounts, Temperature, Bvad, ILcdAdjust, ICcdOffset, AfPintShift, PowerOn, ShakeReduction, LensCpu, AutoHorizontal, CameraSpec, Adjust. Confirmed points: `0x1037F5E6` = CpuSwitch, `0x1037F642` = Mode and `0x1037FCB2` = PowerOn (each matched to the buffer it reads in a watch trace).
- **Field accessors.** `accessor(info*, fieldIndex)` returns `(data[off] & mask) >> shift`, with the data starting at `info+4`. Some accessors special-case a multi-byte field first (for example Mode field 10 and State field 0x20).
- **Labelled dump.** The function at `0x103CFE58` dumps the CPU information with labels ("--- <AE INFO> ---" and so on). It calls each info object's virtual field getter (`vtable+0x10`, index in r5). That is where every **[C]** label below comes from.

## Table ↔ message mapping

| Table | Accessors | Bytes used | Message | Basis |
|---|---|---|---|---|
| `0x105DBA88` | `0x10380F10`, `0x10380F5C` | 0–4 | **State 0x40** (6 B) | [L] size |
| `0x105DBB90` | `0x10381060`, `0x10381094`, `0x103810B2` | 0–9 | **CpuSwitch 0x41** (10 B) | [C] callers use getter `0x1037F5E6` |
| `0x105DBC98` | `0x1038119C`, `0x103811E4` | 0–18 | **Mode 0x42** (19 B) | [C] Mode getter `0x1037F642`; watch saw bytes 0 and 18 read via `0x103811D2` |
| `0x105DBE78` | `0x103812C2`, `0x103812F6`, `0x10381314` | 0–23 | **Ae 0x43** (24 B) | [C] dump labels (AE INFO) |
| `0x105DBFE0` | `0x103813CA`, `0x103813FE` | 0–17 | **Af 0x44** (19 B) | [C] dump labels (AF INFO) |
| `0x105DC090` | `0x103815CC`, `0x10381614` | 0–41 | **Lens** (42+ B; probably cmd **0x48**, 67 B) | [C] dump labels (LENS INFO); command [L] |
| `0x105DC3AC` | `0x10381758`, `0x1038178C` | 0–22 | **Strobe** (23 B, probably cmd **0x49**) | [C] dump labels (STROBE INFO); command [L] by size |
| `0x105DC4C8` | `0x10381B5A` | 16 × u8 | Lv / PreALv / PreBLv / BvadDiff (16 B) | [L] |
| `0x105DC548`, `0x105DC5C8` | `0x10381FC8`, `0x103823B6` | 16 × u16 | Bvd / Debug / Bvad (32 B); `C5C8` is used with the Bvad getter `0x1037FB4A` | [L] |
| `0x105DC648` | `0x103827F8`, `0x1038282C` | 0–1 | **PowerOn 0x58** (3 B) | [C] consumer `0x1048B860` |
| `0x105DC660` | `0x103828EC`, `0x1038293E` | 0–3 | a 4-byte message (ReleaseCounts / ICcdOffset / ShakeReduction / CameraSpec) | [G] |
| `0x105DC6D0` | `0x10382BB4`, `0x10382C06` | 0–7 | an 8-byte message (AutoHorizontal 0x5B or Adjust 0x5D) | [G] |
| `0x105DC730` | `0x10382CDC` | 0 | ILcdAdjust 0x55 (1 B) | [L] |
| `0x105DC738` | — | 0, 4, 6 | **Version 0x4E** (7 B) | [L] size and layout |
| `0x105DB778` | `0x1037DD58…0x1037DF90` | 0–12 | **Battery check** (DSP side, 13 B) | [C] dump labels (BATT INFO). Not in the 0x40–0x5D dispatch table; it is probably the payload of a reply to a DSP command |

The dispatch handlers for 0x46 (17 B), 0x47 (7 B), 0x48 (67 B) and 0x49 (23 B) don't call a `Set…` function directly (blocks `0x10380060`, `0x1038013A`, `0x1038007C`, `0x10380156`). Lens and Strobe are their likely targets.

## Field meanings

### Ae (0x43, 24 bytes), table `0x105DBE78`

| Field | Byte / mask | Meaning | Confidence |
|---|---|---|---|
| 0 | byte 0 | **TVD**: shutter time, APEX ×8 probably | [C] label; ×8 is [L] |
| 1 | byte 1 | **AVD**: aperture | [C] |
| 2 | byte 2 | **SVD**: sensitivity | [C] |
| 3 | byte 3 | **XVD**: exposure compensation | [C] |
| 4 | byte 4 | **AEB XVD**: bracketing step | [C] |
| 8 | byte 6 bits 3–7 | **PROGRAM MODE** | [C] label; encoding unknown |
| 24, 25 | bytes 15–16 | Heavily used by AE/capture (`0x10409008`, `0x1040A2B0`, `0x10415156`, …) | ? |

All dump labels come from `0x103CFEAA…0x103CFFEC`. The DSP's `05` settings frame contains `…28 40 FF 28 40…`, values that look like APEX ×8 (0x28 = 5.0, 0x40 = 8.0).

### Af (0x44, 19 bytes), table `0x105DBFE0`, labels at `0x103D0044…`

| Field | Byte / mask | Meaning | Confidence |
|---|---|---|---|
| 0 | byte 0 & 0x07 | SELECT AREA | [C] |
| 3 | byte 2 & 0x07 | IN FOCUS AREA | [C] |
| 8 | byte 4 | PREDICTOR | [C] |
| 9 | byte 6 | DEFOCUS | [C] |
| 10 | byte 7 | INTEG TIME (2 ms steps) | [C] |
| 11 | byte 8 | CAL FLAG | [C] |
| 12 | byte 9 | CONTRAST FLAG | [C] |
| 13 | byte 10 | PRECAL FLAG | [C] |
| 14 | byte 11 | SELECT SENSOR | [C] |

### Lens, table `0x105DC090`, labels at `0x103D029E…`

| Field | Byte / mask | Meaning | Confidence |
|---|---|---|---|
| 1 | byte 0 & 0x0F | **LENS KIND**; 0 presumably means no lens or a non-CPU lens | [C] label; value meaning [G] |
| 10 | byte 2 | **LENS NO.** (lens ID) | [C] |
| 12 | byte 5 | **LC0** (KAF lens ROM byte 0) | [C] |
| 14 | byte 7 | **LC2** | [C] |
| 22 | byte 13 | **LC8** | [C] |

The remaining bytes are probably the rest of the lens ROM (LC1…LC*), plus focal length and distance (the AE string list mentions `[Lens] Distance / FocalLength`, `IsRingAPosition`).

### Strobe (23 bytes), table `0x105DC3AC`, labels at `0x103D0400…`

| Field | Byte / mask | Meaning | Confidence |
|---|---|---|---|
| 0 | byte 0 | STATUS | [C] |
| 7 | byte 1 & 0x0F | MODE | [C] |
| 10 | byte 2 & 0x3F | EXT MODE | [C] |
| 12 | byte 3 | MAG | [C] |
| 17–20 | bytes 8–11 | TTL DA A/B channel up/down | [C] |

### Temperature and SR, from the dump at `0x103D0F58` and `0x103D0FB2`

| Item | Meaning | Confidence |
|---|---|---|
| Temperature, field 0 | COUNT (raw temperature) | [C] |
| Shake Reduction, field 0 | RESULT | [C] |
| Shake Reduction, field 12 | SWS-SWR time | [C] |

### Battery check (DSP side), table `0x105DB778`, dump at `0x103D0D2C…`

| Field | Byte / mask | Meaning | Confidence |
|---|---|---|---|
| 0 | byte 0 & 0x0F | KIND | [C] |
| 3 | byte 1 high nibble | STATE LEVEL BODY | [C] |
| 2 | byte 1 low nibble | STATE LEVEL GRIP | [L]; the pattern suggests it |
| 4–9 | bytes 2, 4, 6, 8, 10, 12 | Body/grip no-load and load A/D values | [L] |

### PowerOn (0x58, 3 bytes), table `0x105DC648`

| Field | Byte / mask | Meaning | Confidence |
|---|---|---|---|
| 0 | byte 0 & 0x0F | Power-on reason or source | [G] |
| 1 | byte 0 bit 4 | A flag | [G] |
| 2 | byte 1 | Another value | [G] |

The only consumer is `0x1048B860`, on event `0xA0014`. It stores the three fields at `obj+0x1C/+0x20/+0x24` (as `obj+0x20+{0,4}` and `+0x28`) and notifies with `0xD0004` → `0x1049EBE4`. A sweep of byte 0 over 0–31 changed nothing in boot, so the fields aren't checked during start-up.

### State (0x40, 6 bytes), table `0x105DBA88`

| Field | Byte / mask | Meaning | Confidence |
|---|---|---|---|
| 0 | byte 0 & 0x0F | **Camera state code**. `0x103CBF48` tests `== 2`, `0x103CBF98` tests `== 13`, and `0x104A55DA` groups 7–12 together (special or "busy" states). 0 or 1 is probably normal | [L] structure; value names [G] |
| 1, 2, 3, 4 | byte 0 bits 4, 5, 6, 7 | Flags, each tested `== 1` or `== 0` (`0x1048B5E6`, `0x103CA2AA`, `0x104A5364`, `0x103CBF00`, `0x104C68D0`, `0x104D2516`) | [G] |
| 8, 9, 13, 14 | byte 1 and later bits | Flags | [G] |

### Mode (0x42, 19 bytes), table `0x105DBC98`

| Field | Byte / mask | Meaning | Confidence |
|---|---|---|---|
| 0 | byte 0 | Mode code, 17 uses. `0x1048FD18` treats **0x10 and 0x11** specially and then forces a shutter value of 0xB4 (180 → 1/180 s, the K-x flash-sync speed). So 0x10/0x11 are probably flash or bulb-related modes; 0x0F also appears | [G] |
| 3 | byte 1 bit 5 | Used by AE and display (`0x103A164E`, `0x103A1B70`, …) | ? |
| 8 | byte 3 & 0x0F | Compared with 0 and 2 (`0x1040E924`, `0x10416272`) | ? |
| 10 | — | Multi-byte special case inside the accessor (via `0x1037EA1A`) | — |
| 45 | byte 13 bit 1 | Used by 8 consumers | ? |
| 53, 54 | bytes 16–17 | Used | ? |

The exposure-mode dial (P/Sv/Tv/Av/M/Auto/scene) isn't identified. It is probably Mode field 0, or Ae field 8 (PROGRAM MODE).

### CpuSwitch (0x41, 10 bytes), table `0x105DBB90`

Mostly one-bit fields:
- fields 0–7 = byte 0 bits 0–7;
- 10–16 = byte 2 bits;
- 19 = byte 4 bit 0;
- 21–24 = byte 5 bits 1, 2, 3 and 5;
- 26–31 = byte 7 bits.

Most used are field 2 (byte 0 bit 2, 30 uses), field 26 (byte 7 bit 0, 17 uses, in a switch with jump table `0x105EBCE8`), field 18 (byte 3 & 0x1E, 19 uses) and field 9 (byte 1 bits 4–6). The firmware's own SWITCH TEST screen (strings `SW00-`/`SW07-`, `0x101F9850`) prints these raw bytes. **Which bit is which button is not known statically.** An emulator bit sweep, timed after the UI is up, would identify them faster.

## Messages at power-on

From the emulator trace:
1. DSP `04` with 6 bytes (`01 03 15 10 06 00`, version and date).
2. DSP `01` status polls (8 bytes). These must be answered with a State (`40`) message, otherwise the DSP retries forever.
3. DSP `05`, 39 bytes of settings.
4. `01` again.
5. `A6 02 00 00`.

The CPU's own messages come through `00` receive frames after a rising edge on INT2. No consumer checks PowerOn, Mode or CpuSwitch contents during start-up; zero data is accepted.

## Suggested start-up message set (`cpu-msgs.txt` format)

Assumed situation: camera on, mode dial at P, lens attached, card present, battery full, nothing pressed. Values marked [G] are guesses.

```
58 01 00 00                                                          # PowerOn: reason 1 [G]
40 01 00 00 00 00 00                                                 # State: code 1 = normal [G]
42 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00          # Mode: all zero (avoid 0x10/0x11 in byte 0)
41 00 00 00 00 00 00 00 00 00 00                                     # CpuSwitch: nothing pressed (all-zero assumed released) [G]
43 38 28 28 00 00 00 08 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00   # Ae: Tvd 0x38 (1/128 s), Avd 0x28 (f/5.6), Svd 0x28 (ISO 100), Xv 0; PROGRAM MODE 1 [G]
48 02 00 01 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00   # Lens(?): kind 2, lens no. 1 [G]; 67 bytes
5C 00 00 00 00                                                       # CameraSpec
4E 00 00 00 00 00 00 00                                              # Version
on 01: 40 01 00 00 00 00 00                                          # answer DSP status polls with State
```

The byte counts have been checked against the dispatch sizes (0x58 = 3, 0x40 = 6, 0x42 = 19, 0x41 = 10, 0x43 = 24, 0x48 = 67, 0x5C = 4, 0x4E = 7).

## Still open

- Button bit assignments, best found with an emulator sweep once the UI draws.
- Mode-dial encoding: Mode field 0 vs Ae field 8.
- State code names.
- Which command carries the battery-check data (probably the reply to a DSP command).
- 0x46/0x47 contents.
