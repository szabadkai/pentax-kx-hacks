# Pentax K-r 1.15 vs K-x 1.03 firmware

Everything here comes from static analysis of the two update files; nothing has been tried on a camera. Confidence tags are the same as in the other notes: **[C]** confirmed, **[L]** likely, **[G]** guess.

## Files and how to reproduce

| File | What |
|---|---|
| `fw/kr115/fwdc208b.bin`, `fw/kr115/readme.txt` | Ricoh download `kr_v115m.zip`, unzipped untouched |
| `fw/kr115_dec.bin` | Decrypted K-r image (11,010,048 bytes) |
| `fw/kr115_main.bin` | 0x000000–0x9FFFFF, the DSP image (load at `0x10000000`) |
| `fw/kr115_bodycpu.bin` | 0xA00000–0xA7FFFF, the body-CPU image (load at `0x80000`) |
| `notes/kr_kx_funcmap.tsv` | DSP function map, K-x → K-r (19,883 rows) |
| `notes/kr_kx_bodycpu_funcmap.tsv` | Body-CPU function map, K-x → K-r (2,738 rows) |
| `notes/kr_kx_named.tsv` | Every K-x address named in the notes (342), with its K-r equivalent and how it was found |
| `tools/fr_funcmatch.py` | The matcher (new). Read-only on the images |

```
python3 -I tools/kx_fw.py decrypt fw/kr115/fwdc208b.bin fw/kr115_dec.bin      # "checksum OK"
python3 -I tools/fr_funcmatch.py fw/kx103_main.bin fw/kr115_main.bin 0x10000000 OUT.tsv \
   --a-code 0x100F0000-0x100FFFF0,0x101ACD8C-0x1057A49A \
   --b-code 0x100F0000-0x100FFFF0,0x1020E240-0x1069DDA0 \
   --ram 0x80000000-0x90000000,0xC0000000-0xD0000000 --map ADDRS.txt MAP.tsv   # about 70 s
python3 -I tools/fr_funcmatch.py fw/kx103_bodycpu.bin fw/kr115_bodycpu.bin 0x80000 OUT.tsv \
   --a-code 0x80100-0xD97F0,0xFC000-0xFFC00 --b-code 0x80100-0xE7F50,0xFC000-0xFFC00 --ram 0x0-0x80000
```

**`kx_fw.py` needed no change.** The K-r file has the same size, the same `Copyright` at 0x24 and the same key derivation from the first 16 bytes of each section. The main-section word sum is 0 after decryption, and the encrypt/decrypt round trip is identical. I only added a docstring line saying so.

## 1. Layout

The container is the same as the K-x one. Every block moved, because the K-r code is larger.

| Item | K-x 1.03 | K-r 1.15 |
|---|---|---|
| Header model / Pentax ID (+0x10 / +0x14) | `0x1EC` (492) / `0x12DFE` | `0x1F8` (**504**) / `0x12E6C` |
| Version word (+0x18) | `01 03 15 10` | `01 0F 18 15` (1.15) |
| Header strings | `PENTAX K-x`, `DSC_K-x` | `PENTAX K-r`, `DSC_K-r` |
| Debug-file names | `KB492*.BIN`, `MODSET.492`, `FWDC206?.BIN` | `KB504*.BIN`, `KB%03dCPU.ADJ`, `FWDC208?.BIN`, new `FWLS???.BIN` (lens firmware) |
| Vector table (TBR) | `0x10001C00–0x10001FFF` | same place |
| Reset vector | `0x100F03BE` | `0x100F03DE` |
| Header blocks (trailer `A55A5AA5`) | 0x0100, 0x0200, 0x1000/0x1438, 0x2000, 0x4000, 0xAC70 | same, plus new blocks at 0x3000 and 0x8800–0x8FF0. 0x3000 holds `PENTAX` and a service-centre list (`PENTAX_Itabashi JP`, `…_Shinjuku JP`, `…_Osaka JP`, `…_France`, `…_UK`, `…_Germany`, `…_USA`, `…_Canada`, `…_China`) |
| Header data | ends `0x1000CCE8` | **16 baseline JPEGs, 320×240**, at `0x10010000–0x1004FE48` (not on the K-x; purpose unknown) |
| Header padding (0xFF) | `0x1000CCE8–0x10030004` | `0x1004FE48–0x10070004` |
| Boot block + trailer | `0x100F0000–0x100FFFFF` | same |
| Fonts, UI text, other data | `0x10100000–0x101ACD8C` (English UI around `0x10196000`) | `0x10100000–0x1020E240` (English UI around `0x101EA000–0x101FCF00`; "Natural" at `0x101F75E1`) |
| Code | `0x101ACD8C–0x1057A49A` (3.94 MB) | `0x1020E240–0x1069DDA0` (**4.63 MB**) |
| Read-only data | `0x1057A49A–0x1064FFD2` | `0x1069DDA0–0x107712D2` |
| **Free flash (0xFF)** | `0x1064FFD2–0x107FFFF8` (1.7 MB) | **`0x107712D2–0x107FFFF8` (572 KB)** |
| Code-block trailer | `0x107FFFF8` `01EC01EC A55A5AA5` | `0x107FFFF8` `01F801F8 A55A5AA5` |
| Resource block | `0x10800000–0x1094C32C` (1.3 MB) | `0x10800000–0x109D9F5C` (1.9 MB) |
| Free in resource block | 719 KB | 152 KB |
| Resource trailer | `0x109FFFF0` | `0x109FFFF0` (`010F1815 01F801F8 A55A5AA5`) |
| Main checksum | u32 word sum of 0–0x9FFFFF = 0 | same, verified |
| Body CPU | file `0xA00000`, 512 KB | same place and size, see §4 |

- The first code function is the same trailer self-check in both images: K-x `0x101ACD8C` and K-r `0x1020E240`. It compares the header and trailer model words.
- The C library and soft-float helpers sit at the end of the code in both. For example, K-x `0x10576348` is K-r `0x10699FF2`.

## 2. DSP function matching

**Function starts** are the direct call targets plus prologues (`st rp,@-r15`, `enter`, `stm1`) right after a return or jump. This finds 21,910 functions on the K-x and 25,827 on the K-r.

The `ldi:32 X,rN ; jmp @rN` pair is **not** a function start: Softune uses it for long branches inside a function. Counting it as a call (my first attempt) split about 5,000 functions in two.

**Hashing:**
- **strict:** ROM addresses in `ldi:32`/`ldi:20` and the `call label12` offsets are masked; other constants are kept.
- **loose:** every immediate is masked.

**Matching, in this order:**
1. Unique strict hash.
2. Unique loose hash.
3. Rounds of reference propagation:
   - the ordered callees of matched pairs;
   - references sitting at aligned instructions (difflib over the opcode stream);
   - parallel vtable slots.
4. Unique string signature.
5. Link-order gaps: 1:1 between two matched neighbours when the counts agree, otherwise a similarity DP.

**Results**

| | Count | Share |
|---|---|---|
| K-x functions matched | **19,883 / 21,910** | **90.7 %** (85.1 % of code bytes) |
| exact / loose hash | 7,554 / 1,349 | 40.6 % |
| callgraph / xref / vtable / strings | 2,539 / 1,293 / 675 / 81 | 20.9 % |
| neighbour / aligned / aligned-weak | 3,838 / 2,488 / 66 | 29.2 % |
| Confidence **high** (hash match in link order, or similarity ≥ 0.8 in link order) | 18,543 | 69 % of K-x code bytes |
| medium (similarity ≥ 0.5) | 1,113 | 10 % |
| low (< 0.5; mostly functions that really changed, e.g. image setup `0x103C360E`, 2.8 KB on K-x → 6.6 KB on K-r) | 227 | 6 % |
| Pairs in link order (longest increasing subsequence) | 19,365 / 19,883 | 97.4 %. Most of the rest are whole modules that moved, e.g. K-x `0x10269E6A…` → K-r `0x104045B6…` |
| Functions referencing strings with identical / overlapping / disjoint string lists | 307 / 94 / 17 | |
| K-r functions with no K-x partner | 5,944 | 1.34 MB of new code (§3.4) |

The `similarity` column ignores register allocation. Treat `low` rows as leads to check, not as facts.

## 3. Names carried across

### 3.1 The named K-x addresses

All 342 addresses from `sim/README.md`, `kx-keys.md`, `kx-cpucom-semantics.md` (and the other kx notes) are in `kr_kx_named.tsv`:
- **279** are mapped;
- **15** more are approximate (`~0x…`): the K-x instruction is not aligned, so the address counts instructions from the nearest aligned one;
- the rest are font/resource data or code in unmatched functions.

The most useful entries:

| What | K-x | K-r | Basis |
|---|---|---|---|
| Reset | `0x100F03BE` | `0x100F03DE` | exact + vector table |
| OS one-shot alarm | `0x101AE41C` | `0x1020F8D2` | exact |
| Font: zero-run expander / glyph renderer | `0x101B8CBC` / `0x101B96DC` | `0x1021AB0E` / `0x1021B6E4` | xref |
| Font table / Huffman table (ROM) | `0x1011E504` / `0x1011E4DE` | `0x1013FFE4` / `0x1013FFBE` | data refs |
| **CPUCOM** dispatch table (cmd, size) | `0x105DB9E0` | `0x107137C0` | data refs; table decoded below |
| CPU→DSP handlers | `0x1037FF22` | `0x104533EC` | neighbour 0.90, refs the dispatch table |
| Info getters base / CpuSwitch / Mode / PowerOn | `0x1037F58A` / `0x1037F5E6` / `0x1037F642` / `0x1037FCB2` | `0x10452884` / `0x104528E0` / `0x1045293C` / `0x10452FAC` | callgraph / xref |
| `Set…InformationData` | `0x103803AE` | `0x104538A4` | loose |
| Field tables State / CpuSwitch / Mode / Ae / Af / Lens / Strobe / Battery | `0x105DBA88` / `BB90` / `BC98` / `BE78` / `BFE0` / `C090` / `C3AC` / `B778` | `0x10713878` / `3980` / `3AA0` / `3C98` / `3E20` / `3F30` / `4218` / `3574` | data refs |
| Labelled info dump ("--- <AE INFO> ---") | `0x103CFE58` | `0x104A7834` | aligned 0.88 |
| Key manager handler / key task / scan / dispatch | `0x1039F508` / `0x1039F736` / `0x1039F798` / `0x103A00BC` | `0x10474E0E` / `0x10475048` / `0x104750AA` / `0x10475990` | neighbour / aligned |
| KeyInfo isPressed … getValue | `0x1039EE56`, `EEA2`, `EEF0`, `EF1E`, `EF4C`, `EF7A` | `0x1047473C`, `4788`, `47D6`, `4804`, `4832`, `4860` | callgraph |
| KeyInfo vtable / key-manager vtable / GUI key table | `0x105DF8AC` / `0x105DFA04` / `0x105F0520` | `0x1071853C` / `0x107186D0` / `0x1072A240` | data refs |
| GPIO pin read | `0x1051C23C` | `0x1060F760` | exact |
| Switch-test screen | `0x104CDFCC` | `0x105B54C4` | neighbour 0.52; the K-r one has a new "DOOR" label |
| Shooting handler | `0x1024D50A` | `0x102B0CEA` | inside vtable match 0.80 |
| System-controller key listener / MENU-at-power-on | `0x1049ECC4` / `0x1049F2FA` | `0x105871DC` / `0x10587760` | neighbour / strings |
| Board-test object / settings routine | `0x1048C4D4` / `0x1049F00E` | `0x105745F2` / `0x10587480` | both call the GPIO read; "BOARD TEST START" printer `0x1048C392` ↔ `0x105744A4` |
| Version/PC service loop / request table | `0x104A387A` / `0x105F6638` | `0x1058C252` / `0x107302F0` | vtable / data |
| `IndexProcessPipeService` | `0x10455CCA` | `0x1053AC1A` | exact |
| Display IRQ handler / bit dispatch | `0x103EB430` / `0x103ED296` | `0x104C62A0` / `0x104C8106` | exact |
| Capture/AE event post / display wait | `0x103B0FC8` / `0x103940EC` | `0x104877FC` / `0x10468234` | exact / aligned |
| PowerOn consumer → `0x1049EBE4` | `0x1048B860` | `0x10573972` → `0x105870E4` | exact |
| **GetImageSize** / jump table | `0x103D22FC` / `0x105E76E0` | `0x104A9CF0` / `0x107214F8` | callgraph 0.86 |
| Colour setup / 3×3 multiply / HW setters | `0x103C0DC0` / `0x103C1180` / `0x105280FC…0x10528A5A` | `0x10497048` / `0x104975BA` / `0x1061B6C0…0x1061C168` | |
| Matrix selector / jump table | `0x103C41FE` / `0x105E4B10` | `0x1049B824` / `0x1071ED04` | aligned 0.91 |
| Colour-descriptor init / RAM descriptors | `0x104E869C` / `0xC0063824` (stride 0x24) | `0x105CFB5A` / `0xC006AD88` (stride **0x2C**) | neighbour 0.74, checked by hand |
| CrossProcess(obj, mode, out) | `0x1054AE46` | `0x10654D06` | by hand: the only K-r code that loads curves X/Y/Z. It shrank from 2,146 to 1,014 bytes, the debug print `---CrossProcessRecipet---` is gone, and it is now called from `0x104811C4` instead of the image setup |
| CrossProcess constructor / recipe and object vtables | `0x1054B7B2` / `0x1064C1D4`, `0x1064C1E4` | `0x1063F414` / `0x10768728`, `0x10768738` | by hand. K-r recipes store curve **indices** 0/1/2 at +8/+C/+10, not pointers |
| Curves X / Y / Z | `0x1064BED4` / `BFD4` / `C0D4` | `0x10768428` / `8528` / `8628` | byte-identical |
| Retro filter curves | `0x106428AC…0x10642DAC` | `0x1075F0A4…0x1075F5A4` | byte-identical |
| Saturation ladder | `0x10621BEC` | `0x107523E8` | byte-identical |
| MODSET parser / development menus / AUTORUN engine / SYSPARAM parser | `0x104C86E2` / `0x104CA190` / `0x104C2B5E` / `0x103904BC` | `0x105B1262` / `0x105B2E08` / `0x105AB61E` / `0x104640A8` | |
| RAM: 4-way exclusivity flag / pipeline flag | `0xC0006940` / `0xC00575E8` | `0xC000677C` / `0xC005CBD0` | RAM-ref votes |

**Not carried:**
- **The K-r tuning tables differ.** None of these is byte-identical on the K-r, so they need their code references traced first:
  - base gamma `0x106292C2`;
  - the 80-knot curves `0x1062B2C2…`;
  - highlight roll-off `0x1062D542`;
  - HDR curves `0x1064608C`;
  - base camera matrix `0x10621B38` (it is `0x10752310` on the K-r, with different numbers).
- **CpuSwitch is not compatible.** The K-r frame is 11 bytes and its field table has 40 entries, laid out differently from the K-x's 33. So K-x logical key IDs do **not** carry over; the K-r table is at `0x10713980`.

### 3.2 Image Tone: the K-r settles the K-x index question

The K-r has 9 look descriptors. Its selector (`0x1049B824`) maps index → descriptor as **0,1,2,3,4,7,8,9,5**. The K-x selector maps **0,1,2,3,4,7,5**. The descriptor contents:

| Descriptor | K-x matrix | K-r matrix | Notes |
|---|---|---|---|
| d0 | identity `…1B5C` | identity `0x10752334` | Natural |
| d1–d4 | `…1B6E`, `…1B80`, `…1B92`, `…1BA4` | `0x10752346`, `…358`, `…36A`, `…37C` | retuned on the K-r; same roles |
| **d5** | identity `…1BB6` + two 9-step ladders `0x10621D32` (36…−40) / `0x10621D44` (−12…32) | identity `0x1075238E` + **the same two ladders** (`0x1075252E/40`) | **Monochrome:** an identity matrix plus a ±4 toning ladder in two chroma axes **[L]** |
| d7 | `…1BDA` (diag 0.71/0.84/0.83) | `0x107523B2` (0.73/0.89/0.81) | **Muted** |
| d8 | — | `0x107523C4` (1.02/1.03/1.11) | new; K-r index 6 = **Reversal Film** **[L]** (the K-r menu reads Natural, Bright, Portrait, Landscape, Vibrant, Muted, Reversal Film, Monochrome) |
| d9 | — | `0x107523D6` (0.60/0.78/0.60, heavy cross-terms) + two per-hue wave tables `0x10752576` / `0x10752588` | new; K-r index 7. Not in the tone menu. Probably **Bleach Bypass** (the string exists) **[G]** |

So on the K-x, **index 5 = Muted and index 6 = Monochrome**: the K-x notes guessed this, and the toning ladders now make it **[L]**. The K-r UI strings are in index order (Monochrome last), which suggests 1 = Bright and 2 = Portrait on both bodies **[G]**.

### 3.3 Other K-r findings that help with the K-x

- **CPUCOM dispatch on the K-r** (`0x107137C0`, cmd:size): 43:25, 44:19, 57:5, 54:34, 4D:16, 4F:34, 51:39, 56:4, **46:91**, 4A:16, 42:23, 4B:16, 4C:16, 40:5, **47:39**, 53:3, 4E:7, 58:2, 41:11, 59:6, 5A:6, 5B:8, 5C:2, 5D:8, **5E:180** (new).
  - 0x48 (67 B), 0x49 (23 B), 0x52 and 0x55 are gone.
  - 91 = 67 + 23 + 1, which suggests that the K-r merged the K-x Lens (0x48) and Strobe (0x49) blocks into 0x46. That fits the K-x guess that 0x48 = Lens and 0x49 = Strobe **[G]**.
  - 0x5E at 180 bytes is probably the O-GPS1 / ASTROTRACER data **[G]**.
- **The size table grew** from 41 to 64 IDs. The decode is heuristic: the 3:2, 4:3, 1:1 and 16:9 families are unchanged except that 4:3 drops 3712×2784, and IDs 40–63 add 640×480 entries, 1920×1088, 1920×1080, 1024×576, 3808×2848 and **4288×2400**.
  - This shows how Pentax itself extended `GetImageSize`: new entries go after the old families, with the bound check raised (`cmp 0x29` → `ldi 0x40`).
  - That is the pattern to copy for an XPan family.
- **K-r debug labels in matched functions.**
  - ContrastAF: `[CAF FlameRate]`, `[CAF StepWidth]`, `[RomType]`, `[LensNumber]`, `[FocalLength]`, `[RollDirection]`, `[BackLashCorrect]`, `[Peak …]`, `[m_dwDigitalGain256]`. Their code is K-r `0x105D33C0`, matched to K-x `0x104EB678`, so they name the K-x contrast-AF log fields.
  - Bulb/ASTROTRACER: `[Bulb Exposure … (ms)]` at K-r `0x104D609C`, matched to K-x `0x103FB294`.
  - Few new C/C++ names: only `_dc3VObjAnl*()` (the vObject parser for IrSimple) and `m_dwDigitalGain256`. The K-r drops one K-x tag, `(CPtpOperationFactory)`.
- **Class tags** `(Xxx)`: the K-x has 68 and the K-r 69.
  - New: `DigitalFilterPosterization`, `IrObexService`, `MovieDigitalFilterParamServer`.
  - Both have the same 19 `DigitalFilter*` classes otherwise.

### 3.4 What the K-r has that the K-x lacks

From the UI strings (decoded with ASCII−9) and the unmatched code clusters:

- **Image Tone:** Reversal Film; a ninth matrix that is probably Bleach Bypass. "Bleach Bypass", "Sketch Filter", "Scratch Effect" and "Posterization" are all new strings.
- **Cross Processing:** "Save as Favorite 1/2/3" from a cross-processed image; the recipes are restructured (see above).
- **GPS (O-GPS1):**
  - ASTROTRACER (including Bulb, timed exposure and calibration);
  - Electronic Compass;
  - Simple Navigation, a destination manager (`GPS_DAT?.TXT`, `C:\GPS`) and a GPS-unit firmware update.
  - The largest new code is three clusters with no K-x partner, about 300 KB in K-r `0x103EBE66–0x1043CCFE`. They hold coordinate, angle and time formatters (`%02d.%03d'`, `-%03dm`, `%02d:%02d'%02d"`), so they are probably the GPS, navigation and ASTROTRACER UI **[L]**.
- **IrSimple** infrared transfer:
  - `IrObexService`, IrDA/TinyTP/IrLMP strings and vCard/vNote parsing (`0x106647AE–0x10677DB4`);
  - "Dueling Images", an IR game between two cameras.
- **Interval Shooting**, Night Scene HDR, Movie Editing (divide or extract segments), Save RAW data from a JPEG, Create New Folder, Save Menu Location, AA battery type, Superimpose AF Area, AF.S / AF.C priority, AF assist light, AF Fine Adjustment, ISO 100–25600 expansion, E-dial in Program, One Push File Format.
- **New SYSPARAM switches:** `ACTIVE_VFPN_*` and `ACTIVE_30COLUMN_*` (sensor fixed-pattern correction), `DISABLE_AFE_CH_GAIN_CORRECT`, `CIS_REG_FIXED_DELAY_NSUB`.
- **New MODSET keywords:** `CFDOOR_OPEN EN/DIS`, `LIVE_VIEW_TEST_MODE EN/DIS`, `SI_ALL_ON` ("SUPERIMPOSE ALL ON"), plus "GPS F/W UPDATE" and "LENS PROGRAM UPDATE" (`FWLS???.BIN`).
- **Embedded ICC profile** ("PENTAX Adobe RGB", `acspAPPL`).

## 4. Body CPU

| Item | K-x | K-r |
|---|---|---|
| First 16 bytes (the XOR key seed) | `PENTAX K-x` | `OIOSMUO` (arbitrary text; it only seeds the key) |
| Header | Copyright HOYA, `PENTAX K-x`, model `0x1EC` / `0x12DFE`, trailer at +0x70 | same layout: `PENTAX K-r`, `0x1F8` / `0x12E6C` |
| +0x7C…+0xFF | 132 bytes that look random | same (not part of the XOR; perhaps a digest **[G]**) |
| Code | `0x80100–0xD97F0` | `0x80100–0xE7F50` (+58 KB) |
| Loader `0xFC000–0xFFC00` | | almost byte-identical to the K-x one |
| Trailers | `0xF7FF8` and `0xFFBF0` (`… 01031510 49812200`) | same places (`… 010F1815 4B802200`) |
| Reset / default handler | `0x8CFDC` / `0xCD35C` | `0x8C868` / `0xCBA64` |
| Strings | `<< Assertion failed >>`, `Line = %d` only | same; no new debug strings |
| Checksum | not understood | still not understood. A plain u8/u16/u32 sum over the obvious ranges is not 0 in either image, so the second sample doesn't help with the simple hypotheses |

**Interrupt vectors** (FR number: K-x → K-r):
- #17 `CD1A2` → `CB85C`
- #18 `CD200` → `CB8B2`
- #19 `CD262` → `CB90E`
- #38 `CD108` → `CB7C2`
- #41 `CD2E0` → `CB96C`
- #45 `CD15C` → `CB816`
- #51 `CD0AC` → `CB6E6`
- #53 `CD0DA` → `CB70A`

The K-r adds handlers for **#20, #50, #54, #56, #57 and #58**, which are new interrupt sources (GPS? AF assist? **[G]**).

**Matching:** 2,738 of 3,066 K-x functions match (89.3 %, 90.3 % of bytes): 935 exact, 414 loose, the rest by propagation.
- Only 2,039 are high confidence, and 11 % of pairs are out of link order.
- The K-r body CPU was **rebuilt with different code generation.** For example, the K-x bitfield setter `0x83CDC` uses `lduh/and/or/sth`, and its K-r match `0x845BC` uses `ldub/lsl2/lsr2/stb`. Instruction-level similarity is therefore low, even where the call graph clearly agrees.

## 5. Surprises and cautions

- **Free space is much tighter on the K-r:** 572 KB in the code block, against 1.7 MB on the K-x.
- The K-r recipe and look tables were **retuned**, not copied: matrices 1–4, the base matrix, gamma and the 80-knot curves all differ. Only the cross-process curves, the Retro curves and the saturation ladder are byte-identical. K-x tuning offsets therefore need re-deriving through the code map, not by content search.
- The match is strong around the system, CPUCOM, keys, OS, font and UI-framework code (mostly exact). It is weaker in the image pipeline, which Pentax reworked for the K-r.
- `low`-confidence rows and every `aligned-weak` row need a manual look before you rely on them.
