# K-x key map (fw 1.03, static analysis + simulator checks, 2026-11-05)

Confidence tags: **[C]** confirmed (a firmware label names it, or the simulator showed it), **[L]** likely (the consumer code makes it clear), **[G]** guess.

## Summary

- **There is no raw→logical remapping.** The "converter" at CpuSwitch vtable+0x20 is `0x103810D2`, a plain 10-byte copy (vtable `0x105DCD98`; +0x40 = `0x10381100` copies back). Logical key ids 0x00–0x20 *are* the CpuSwitch field indices of table `0x105DBB90` (8-byte entries `{u32 byte, u8 mask, u8 shift}`).
- **Key bits are active-low: 0 = pressed, 1 = released.** `isPressed` = `(~state[byte] & mask) != 0`. The key state is initialised to 0xFF (all released, `0x1039F32C` and `0x1039ED0A`). The exceptions are value fields: 0x08, 0x09, 0x12, 0x13 and 0x20 are read raw (`getValue` jump table `0x105DF8EC`).
  - **So an all-zero `41` message means every button is held**, including SW-S/SW-R (shutter half/full) and MENU.
- **The GPIO keys on port 0x5A0 bits 0–4 are the 4-way pad plus OK [C].** The firmware's own switch-test screen labels them. They overwrite CpuSwitch byte 2 bits 0–3 and byte 0 bit 6 before edge detection.
- **The firmware has a labelled switch-test screen** (`0x104CDFCC`, labels at `0x106041F8…`). It names most keys outright. This is the main naming source.

## Key table

Logical id = CpuSwitch field index (0x00–0x20) or a derived key (0x21–0x2B, table `0x105DF854`). UI code = index into the GUI table `0x105F0520` (UI code → logical id). The GUI press event = UI code; the release event = UI code + 0xC8.

| Source | Polarity | Logical id | UI code | Consumers (examples) | Likely button | Conf. |
|---|---|---|---|---|---|---|
| CpuSwitch b0.0 | low = pressed | 0x00 | 0x00 | switch test "SWS"; shooting handler `0x1024D54E` (+0x278); AF logic `0x103FFF86`, `0x1040007C` | **Shutter half-press (SW-S)** | [C] label |
| CpuSwitch b0.1 | low | 0x01 | 0x01 | "SWR"; press edge → release vcall +0x240 at `0x1024D7CE`; `0x103FFE94`, `0x10400106` | **Shutter full press (SW-R, release)** | [C] |
| CpuSwitch b0.2 | low | 0x02 | 0x02 | UI-mapped only; no switch-test label | Main power switch (body P08.2, `kx-bodycpu.md`) | [C] body side |
| CpuSwitch b0.3 | low | 0x03 | 0x03 | "CARD"; boot `0x104A0800` | **Card-cover switch** (0 = held/closed?) | [C] label; meaning [L] |
| CpuSwitch b0.4 | low | 0x04 | – | not in the UI table and not in the switch test | ? (unused on K-x?) | – |
| CpuSwitch b0.5 | low | 0x05 | 0x04 | "AF"; `0x1024D66A` (+0x27D), `0x1040009E`/`0x104000C8` (AF start if setting 0/1, AF cancel if setting 2, setting = `0x103CA7B2`), `0x1041111C` | **AF button = AE-L button** in AF mode (the K-x has no separate AF button) | label [C]; physical button [L] |
| **GPIO 0x5A0.0** (pin obj +0x88, id 0x11) → b0.6 | low = pressed | 0x06 | 0x05 | "4WOK" | **OK** | [C] |
| CpuSwitch b0.7 | low | 0x07 | 0x06 | UI-mapped; no label | ? | – |
| CpuSwitch b1 & 0x0F | value | 0x08 | – | getValue only; excluded from edges | value field (dial-related?) | [G] |
| CpuSwitch b1 & 0x70 (>>4) | value | 0x09 | – | capture `0x104154DC` (field 9 direct) | value field | [G] |
| **GPIO 0x5A0.2** (+0x90, id 0x13) → b2.0 | low | 0x0A | 0x07 | "4WR" | **4-way right** | [C] |
| **GPIO 0x5A0.1** (+0x8C, id 0x12) → b2.1 | low | 0x0B | 0x08 | "4WL" | **4-way left** | [C] |
| **GPIO 0x5A0.3** (+0x94, id 0x14) → b2.2 | low | 0x0C | 0x09 | "4WD" | **4-way down** | [C] |
| **GPIO 0x5A0.4** (+0x98, id 0x15) → b2.3 | low | 0x0D | 0x0A | "4WU" | **4-way up** | [C] |
| CpuSwitch b2.4 | low | 0x0E | 0x0B | "INFO" | **INFO** | [C] |
| CpuSwitch b2.5 | low | 0x0F | 0x0C | "DISP" | **Playback** (the only K-x button not otherwise labelled) | label [C]; button [G] |
| CpuSwitch b2.7 | low | 0x10 | 0x0D | "XVAVSET" | **Av / exposure-compensation button** | [C] |
| CpuSwitch b3.0 | low | 0x11 | 0x0E | "MENU"; power-on check `0x1049F336` | **MENU** | [C] |
| CpuSwitch b3 & 0x1E | value | 0x12 | – | "MODE:%02X"; `0x103CA400`, capture code; normalised into 0x24 | **Mode dial**: 00/02 AUTO PICT, 04 L(andscape), 06 PR(ortrait), 08 MO(ving obj.), 0A N(ight scene portrait), 0C MC (macro), 0E DF (flash off), 10 SC(ene), 12 P, 14/16 MV (movie), 18 Tv, 1A Sv, 1C Av, 1E M | [C] labels `-AP…-M` |
| CpuSwitch b4.0 | value | 0x13 | – | "AFMD:%02X" (switch test) | **AF/MF focus-mode lever** | [C] |
| CpuSwitch b4 & 0xC0 | low | 0x14 | – | not in the UI table | ? | – |
| CpuSwitch b5.1 | low | 0x15 | 0x13 | "FLPOP"; `0x103C9F76` (raw == 0 → flash state) | **Flash popped-up detector** | label [C]; meaning [L] |
| CpuSwitch b5.2 | low | 0x16 | 0x10, 0x14 | "POPUP/ERASE" | **Flash pop-up / Delete button** (one key, two UI codes) | [C] |
| CpuSwitch b5.3 | low | 0x17 | – | "DISPOP" | ? (display-related switch) | label [C]; meaning ? |
| CpuSwitch b5.5 | low | 0x18 | 0x16 | "GREEN"; `0x1024D63A`, `0x103FFF14` | **Green button** | [C] |
| CpuSwitch b6.6 | low | 0x19 | 0x1B | "LIVE"; press edge `0x1024DBAA` | **LV button** | [C] |
| CpuSwitch b7.0 | low | 0x1A | 0x1D (special toggle) | 17 direct field reads in AE/capture (`0x1040A396`…); changed() together with lens kind `0x1024D756` | lens/aperture-ring state ("IsRingAPosition"?), not a button | [G] |
| CpuSwitch b7.1 | low | 0x1B | 0x1E | treated as a second SW-S: `0x1024D57C`, `0x103FFEBE`, release edge `0x10400018` | **Remote / second half-press source** | role [L]; source [G] |
| CpuSwitch b7.2 | low | 0x1C | 0x1F | treated as a second SW-R: `0x1024D594`, `0x103FFEA8`, `0x1040011A` | **Remote / second release source** | role [L]; source [G] |
| CpuSwitch b7.5 / b7.6 / b7.7 | low | 0x1D / 0x1E / 0x1F | 0x21 / 0x22 / 0x23 | UI-mapped only | ? | – |
| CpuSwitch b9 | value | 0x20 | – | "RDL:%2d" (switch test) | **Rear e-dial counter** | [C] |
| GPIO 0x5A3 & 0x20 (pin obj +0x7C, id 0x29), or override `this+0x1F7` | low | 0x21 (b10.0) | 0x24 (special toggle) | `0x103A0338`; override set by `0x1039F612` / `0x1039F6B2` (also report the state to the CPU via `0x10383CB6`) | a latching switch (toggle handling in `0x104544D8`); unnamed | port [C], bit [L], name ? |
| GPIO 0x5A3 & 0x80 (pin obj +0x80, id 0x2B) | low | 0x22 (b10.1) | 0x25 | `0x103A035E`; `0x104A40D6` | ? | port [C], bit [L], name ? |
| constant 0 | always released | 0x23 (b10.2) | 0x26 | `0x103A0370` returns 0 | unused | [C] |
| normalised mode dial | value | 0x24 (b11) | – | `0x1039FFF6`: raw 0 → 2, 0x16 → 0x14, invalid → 0x12 (P) | mode dial (UI value) | [C] |
| `0x1039F5E2(dial)` | value | 0x25 (b12) | – | | dial-derived category | [L] |
| Mode msg field 0 | value | 0x26 (b13) | – | change events only | exposure/scene mode change | [L] |
| Lens field 1 (lens kind) | value | 0x27 (b14) | – | `0x1024D740` | lens attach/kind change | [L] |
| Lens field 5 | flag | 0x28 (b15.0) | – | | lens state change | [L] |
| Mode fields 0x37 / 0x38 / 0x3B | flags | 0x29 / 0x2A / 0x2B (b15.1–3) | 0x27 / 0x28 / 0x29 | | CPU state flags as pseudo-keys | [L] |
| CpuSwitch b1.7, b2.6, b3.5–7, b4.1–5, b5.0/4/6/7, b6 except bit 6, b7.3–4, b8 | – | – | – | not in any field | unused | – |

UI codes that map to logical ids ≥ 0x2C (0x0F, 0x11, 0x12, 0x15, 0x17–0x1A, 0x1C, 0x20, 0x2A…0x38) always read "not pressed": `isPressed` returns 0 for id ≥ 0x2C. They are buttons other Pentax bodies have and the K-x lacks. The GUI table is shared code.

## Event delivery path

1. **CPUCOM 0x41 frame** → `SetCpuSwitchInformationData` → event **0xA0015** → key manager `0x1039F508` (vtable `0x105DFA04`, instance `*(0x103A0374()+4)`, e.g. 0x805FD848 in the simulator). That handler:
   - sets flag `this+0x1CC` value 1;
   - starts the one-shot OS alarm `this+0x20` (`0x101AE41C`, 0x40 ticks).
2. **Key task loop** `0x1039F736` waits on flag `this+0x1CC`:
   - **value 1** → `0x1039F798` (full scan), then `0x103A00BC` (dispatch);
   - **value 2** (set by the alarm callback `0x1039F71E`) → `0x103A019C` (GPIO edge latch).
3. **Scan `0x1039F798`:**
   - Copy the previous CpuSwitch state from +0xE8 to +0xF8, then fetch the new state with `0x1037F5E6`.
   - Read the 5 GPIO pins and overwrite the bits named in `this+0x1D4` (byte offsets 2, 2, 2, 2, 0) and `this+0x1E8` (masks 02, 01, 04, 08, 40). The order is pins +0x8C, +0x90, +0x94, +0x98, +0x88. Write the result back with vtable+0x40.
   - For bytes 0–4: `cur = this+0x28`, `press = this+0x38 = ~new & old`, `release = this+0x48 = ~old & new`, `changed = this+0x58 = new ^ old`. Bytes 1 and 9 (value fields) get no edges.
   - Merge the GPIO latches `this+0x1ED[i]` (press) / `this+0x1F2[i]` (release) into press/release/changed.
   - Build the derived keys 0x21–0x2B (bytes 10–15).
   - Snapshot all four 16-byte arrays into the KeyInfo object `this+0x9C` (`0x1039EFE8`; class vtable `0x105DF8AC`).
4. **KeyInfo methods** (r5 = logical id; ids ≥ 0x2C return false):

   | vtable | Address | Method |
   |---|---|---|
   | +0x10 | `0x1039EE56` | isPressed |
   | +0x18 | `0x1039EEA2` | isReleased |
   | +0x20 | `0x1039EEF0` | pressEdge |
   | +0x28 | `0x1039EF1E` | releaseEdge |
   | +0x30 | `0x1039EF4C` | changed |
   | +0x38 | `0x1039EF7A` | getValue |

   `0x1039ED8C(id)` returns the `{byte, mask, shift}` descriptor: `0x105DBB90` for id < 0x21, `0x105DF854` for 0x21–0x2B. Pollers can take a snapshot at any time with `0x1039F570`.
5. **Dispatch `0x103A00BC`:** up to 4 listeners at `this+0x68..0x74` (registered by `0x1039F542`); each gets vcall +0x10 (enabled?), then +0x18 (handle(KeyInfo)). On K-x there is one listener, the system controller handler `0x1049ECC4` (registered at `0x104A32AA`). It forwards KeyInfo to:
   - the power/boot logic (`0x1049F1AC`, `0x104A0964`, …);
   - the active mode objects through vtable +0x28 (accept?) / +0x30 (handle). The shooting handler `0x1024D50A` is one of these.
6. **GUI layer:**
   - KeyInfo is copied into a UI-key object (vtable `0x105F06EC`: +0x10 isPressed `0x10454482`, +0x18 isReleased, +0x20 pressEdge `0x104544D8`, +0x28 releaseEdge `0x10454584`, +0x40 load `0x10454434`). These translate UI code → logical id through `0x105F0520`.
   - `0x10454CEA` walks UI codes 0x00–0x29 and queues GUI events in `obj+0x324` (8-byte entries `{code, 1}`, count at +0x4E4): **press → code, release → code + 0xC8**.
   - The 4-way codes 7–10 are handled separately (`0x10454AD8` / `0x10454B44`) so that only one direction is active at a time (`0xC0006940`).

### No independent GPIO poll

- The 0x5A0 pins are read only in `0x1039F798` (every 0x41 frame) and in `0x103A019C`. `0x103A019C` runs once, 0x40 ticks after each 0x41 frame (one-shot alarm). It only latches edges, which go out at the *next* 0x41 scan. No cyclic timer or port interrupt reads them.
- **A simulator GPIO test therefore needs a 41 frame while the pin is held, and another 41 after release.**
- The latch exists to catch a short press between two CPU frames. It implies the real body CPU sends 0x41 often, either periodically or at least on every DSP `01` poll; this is [G].

## Power-on key checks (the "0x23" result)

- **There is no 0x23 combination check.** 0x23 in byte 0 means SW-S, SW-R and AF are **released**. Every other bit is 0, so all other keys are **held**, MENU (b3.0) included.
- **SW-S/SW-R held (byte 0 bits 0/1 = 0) at boot:**
  - The first scan turns the initial 0xFF state into press edges.
  - The shooting handler `0x1024D50A` sees `pressEdge(SWR)` (`0x1024D7CE`) and calls its release method (vtable +0x240), so the camera tries to shoot.
  - With AF (b0.5) = 0, AF logic `0x104000A0` also starts AF.
  - That explains why bits 0, 1 and 5 all have to be 1.
- **MENU held at power-on (`0x1049F2FA`):**
  - If the start state (`0x104A40B8`) is not 7, 8, 10 or 11 and `isPressed(MENU)`, it calls `0x104A374A(this+0xA4, 2 or 7, 5000 ms)`. That is a request to the version/PC service, table `0x105F6638`.
  - Request 7 is chosen when `0x104A551A(this+0x98)` is true.
  - This is the 5-second task-55 wait described in the README. In the simulator it ends in the **Language menu**. Whether the version-service request itself draws that menu, or another MENU consumer does, is not traced. It may also show the firmware version on a real body [G].
  - The 0x23 boots held MENU and took this path.
- The CARD key (0x03) is read at boot by `0x104A07E4` → `0x104A0AB4` (card cover state).
- **Simulator checks** (own copy of the build; `st_b.txt` stubs; 560 M steps):
  - `41 FF 00 FF 13 C1 FF FF FF 00 00` (all released, dial = P): there is no 5 s wait (`1F`/`03` follow A6 at 109.7 M instead of 367 M). **Nothing is drawn** by 560 M.
  - Same frame with only MENU held (byte 3 = `0x12`): the 5 s wait comes back, and the **Language menu appears**. The screen CRC `1C464A97` is identical to the `41 23 00…` run. **So MENU held at power-on is the trigger for the Language menu [C]**. (Pentax: power on with MENU held → language setting.)
  - Port check: the pins read in the scan are `0x5A0` (5 reads) and `0x5A3` (pin objects +0x7C and +0x80). That matches the 0x5A3 masks 0x20/0x80 found earlier, so key 0x21 = 0x5A3 & 0x20 and key 0x22 = 0x5A3 & 0x80 [L; masks from the earlier probing].
  - GPIO OK test: `-Dkeys=455000000:5A0:1E:0` plus a `41` at 460 M. The scan wrote `cur[0] = 0xBF` and `press[0] = changed[0] = 0x40` (key 0x06 = OK) at `0x1039F9E8…`, then dispatched (`0x103A00F4`). The alarm-driven GPIO latch ran 3.9 M steps later (`0x103A019C`). **Confirms the OK mapping and polarity [C].** No GUI event was queued, because no GUI screen was active in that released-boot run.

## The switch-test screen

- `0x104CDFCC` draws each label when `KeyInfo.changed(id)` (vcall +0x30). It is reached from Development Menu 2 "SWITCH TEST" (`OPEN_DEBUG_MENU` strings at `0x10603118`).
- Label → id: SWS 0, SWR 1, AF 5, LIVE 0x19, GREEN 0x18, FLPOP 0x15, CARD 3, MENU 0x11, POPUP/ERASE 0x16, INFO 0x0E, 4WR 0x0A, 4WL 0x0B, 4WD 0x0C, 4WU 0x0D, 4WOK 6, DISP 0x0F, XVAVSET 0x10, RDL 0x20 (getValue), MODE 0x12 (getValue, names via jump table `0x10604300`), DISPOP 0x17, AFMD 0x13 (getValue). MPIN is Lens field 11 (mount pins), not a key.

## Corrections to earlier notes

- The vtable+0x20 "conversion" is an identity copy. There is no mapping table between raw bits and logical keys.
- CpuSwitch bits are active-low. The README and `kx-cpucom-semantics.md` assumption that "all-zero = nothing pressed" is wrong: all-zero = everything held.
- `kx-cpucom-semantics.md` says field 2 has "30 uses". Those hits are almost all `0x10381060(obj, 2)`, which is the CpuSwitch-copy **destructor** with delete flag 2, not a field read. Field 2 has no direct reader.
- In `kx-cpucom-fields.md`, the entries past field 0x20 (33–44) belong to the adjacent table `0x105DBC98` (Mode), not to CpuSwitch.
