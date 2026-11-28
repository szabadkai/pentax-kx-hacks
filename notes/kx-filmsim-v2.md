# K-x film-sim v2: Cross Processing presets keep the camera's white balance (agent "filmsim2", 2026-11-14)

Tags: **[C]** ran it in the simulator or read the code, **[L]** likely, **[G]** guess. Simulation and offline work
only: nothing was flashed, and nothing here is an instruction to flash.

- **Mod:** `decomp/mods/filmsim2/` (v1 copy + `patches-v2.txt`; `build.sh` with `LOCAL=1`; tests in `test/`).
  v1 (`decomp/mods/filmsim/`, build `decomp/build/filmsim/`) is untouched and still reproducible.
- **Build:** `decomp/build/filmsim-v2/FWDC206B.BIN`, SHA-1 `aff3804393bf210fc79a3faec9fe905dbe2a5d23`.
- **Names:** `kx-names-filmsim2.tsv`. **Workspace:** `agents/filmsim2/` (`v2tools/run.sh` probe runner, `fwu/` updater
  rehearsal and power-cut scripts).

## 1. Cause: Cross Processing forces the white balance twice

Real camera (v1, set2 IMGP1594-1600): every preset = Off × constant per-channel gain (R ×~0.85, B ×~1.25-1.3).
The simulator shows the same on stock 1.03, so it is Pentax behaviour, not the mod [C].

1. **AWB switches to CTE [C].** `CAwb::Estimate 0x104E16B2` reads its input struct `in` (= the tuning struct T filled
   by `BackEnd_fill_tuning_struct 0x103DFEA4`; `0x805DBEF4` in the sim):
   ```
   0x104E16F0  if (in->cp /* +0x94, setting 0x9E */ != 0) in->wb_mode /* +0x20, setting 0x0B */ = 0x10;
   ```
   WB mode 16 is CTE (the WB list order is Auto 0, Daylight 1, ... CTE 16; `kx-map-cov-menu.md`). It is why the
   block loop's sub-object type is 4 instead of 1 (sim probe 0x104E5B44 r5: Off 1, P1 4, v2 P1 1) [C]. The input
   struct differs between Off and P1 only in +0x94 (0 vs 2) before this line; the probe at 0x104E16FE shows
   +0x20 = 0x10 after it in P1 [C]. CTE also explains the look: CTE strengthens the dominant cast instead of removing
   it [L].
   - `T+0x94` is written once per shot (`0x103E003C`, from store 0x9E) and read twice: here (0x104E16F2) and by
     `CCrossProcess::Select 0x1054AE46` (its r6 is the same struct) [C watch + probe]. So the field itself can't be
     cleared; the AWB check has to change.
2. **The set WB is replaced by Auto [C].** `BackEnd_ApplyShotOverrides 0x103E54FC` adjusts the per-shot settings copy
   (`store+0xB2+id`, `0x805DA7F8` in the sim). In the still-capture path (r6 = 0), `0x103E5AC6`: if store 0x9E != 0
   it sets a force flag `[r14-32]`, `r11` and `[r14-20]`; the tail `0x103E5B32` then writes store 0x0B (WB) = 0.
   Sim: WB Daylight, then CP Preset 1: store 0x0B written 1 at 953.40M, then 0 at 953.42M from rp 0x103E5B46 [C].
   - The UI agrees: with Cross Processing on, the WB key shows "This function is not available in the current mode",
     and the status screen shows AWB [C sim screenshots].
   - A second copy of the block for r6 = 0xA (`0x103E5572`) is not reached by any simulated shot; it also has a
     second condition (`0x103E5F5C`) [C code, G meaning]. v2 leaves it alone.

Also checked and ruled out [C]: `CAwb::ApplyPreset 0x104E7BC2` runs in neither case; the CAwb object `0x80618FC0`
is not written per shot; no function of sector 0x10540000 runs between the T fill and the AWB (fn trace).

## 2. The v2 patch (Random keeps stock behaviour)

Random (0x9E = 1) is kept exactly as stock: fixed CTE WB, WB forced to Auto. Presets 1-3 (2-4) take the Off path.

| Address | Old | New | What |
|---|---|---|---|
| `0x104E16F4` | `A80C E203` | `A81C E303` | `cmp #0,r12; beq` -> `cmp #1,r12; bne`: CTE only when CP == 1 |
| `0x103E5ACC` | `C010 3F80 C01B 3FB0` | `9F8C 1065 0040 971C` | `LDI:32 #wb_keep,R12; CALL @R12` |
| `0x10650040` | FF ×14 | `C010 C01B 3FB0 A814 E301 3F80 9720` | `wb_keep`: r0 = 1; r11 = 1; [r14-20] = 1; if (r4 == 1) [r14-32] = 1; ret |
| `0x107FFFF0` | `BBF535AC` (v1) | `226064A9` | checksum fix-up word |

- Same registers/flags at exit as stock in every case: CP 0 untouched (the call sits after the `beq`); CP 1 identical
  stores; CP 2-4 skip only `[r14-32]` (force WB Auto). r12/RP clobbers are dead (reloaded / saved by the function) [C].
- No branch targets inside the replaced bytes (scanned ±0x500 and absolute words) [C].
- An in-place version of the second patch needs 16 bytes where 12 are free, hence the 14-byte helper in the mod's
  own free-flash sector (non-critical, see §4).
- Not possible without these sectors [C]: the AWB call chain (0x103B9D52 vcall, vtable `0x105E54F0`, 0x103C6698,
  0x104E16B2) lives in 0x103B/0x103C/0x105E/0x104E, all early-boot-critical (§4). Hooking from `film_load` (RAM vptr
  swap) fails: the CCrossProcess singleton is built at 840.99M, after that shot's AWB at 836.42M, so the first CP
  shot of each power-on would keep the CTE WB.
- An "Auto WB only" variant is the first row alone (one critical sector instead of two); not built.

## 3. Simulator tests (r19, Mac) [C]

`decomp/mods/filmsim2/test/sim_shoot.sh`: stock / v1 / v2 × Off, Random, Preset 1-3; Digital Filter Toy Camera;
WB Daylight set before CP Off / Preset 1. IPU log WB = R/Gr/Gb/B gains.

All 44 checks pass (run `decomp/build/filmsim-v2/shoot-20261114-154725`, ~7 min):

| Shot | stock WB | v1 WB | v2 WB | v2 JPEG |
|---|---|---|---|---|
| Off (AWB) | 17A/104/104/211 | same | same | byte-identical to stock |
| Random | 26A/104/104/14F | same | same | identical to v1 |
| Preset 1 / 2 / 3 | 26A/104/104/14F | 26A/104/104/14F | **17A/104/104/211** (= Off) | film_load + CP curves run; differs from stock and v1 |
| Digital Filter Toy Camera | 17A/104/104/211 | - | same | byte-identical to stock |
| WB Daylight, then CP Off | 1EE/104/104/179 | - | same | byte-identical to stock |
| WB Daylight, then CP Preset 1 | 26A/104/104/14F | - | **1EE/104/104/179** (= Daylight) | |

- HDR Capture: the simulator writes no file for HDR (stock too: 3 IPU jobs, no JPEG), so no JPEG comparison. The
  probe at 0x104E16F4 shows T+0x94 = 0 in HDR and Digital Filter shots: the menu makes CP, HDR and Digital Filter
  exclusive (`kx-map-cov-menu.md`), so both patched sites take their stock path [C].
- `test/ctor_test.sh` on v2: constructor and recipes unchanged (all ok).
- Re-render: `decomp/build/filmsim-v2/rerender/v1_camera_vs_v2_predicted.png`, top = camera (IMGP1594 Off, 1595-1597
  v1 Preset 1-3), bottom = `looks.py preview` of the Off frame (what v2 should give: the looks on the Off WB). The
  preview is approximate (matrix in linear sRGB, no camera pipeline) [L].

## 4. Updater rehearsal v1 -> v2 and power-cut risk [C sim]

`agents/filmsim2/fwu/`: flash = v1 image (`decomp/build/filmsim/kx_dec.bin` first 0xA00000), card = v2
FWDC206B.BIN, `fw_update_v2.scn` (8 expects PASS). Phase 2 rewrites exactly four 64 KB sectors, in this order:
`0x103E0000` (628.27M), `0x104E0000` (634.93M), `0x10650000` (643.63M), `0x107F0000` (653.54M); the flash then equals
the v2 image byte for byte. Phase 1 (whole body-CPU flash) runs as in every update.

| Sector | What | Power cut while rewriting (`fwu/powercut.sh`) |
|---|---|---|
| `0x103E0000` | BackEnd code (patch 2) | **fatal**: normal boot runs into erased flash at 0x103EFFFE within 4M steps; MENU + card never reaches the updater |
| `0x104E0000` | CAwb code (patch 1) | **fatal**: same, at 0x104F0000 |
| `0x10650000` | mod code (wb_keep) | boots normally; MENU + v2 card re-runs the update -> flash == v2 |
| `0x107F0000` | checksum word | boots normally; update re-run -> flash == v2 |

Erasing a sector in a v1 image and holding MENU with the v2 card (`fwu/erased.sh`): 0x103B, 0x103C, 0x103E, 0x104E,
0x105E dead before the update prompt; 0x107F reaches it. Earlier (`kx-fwupdate.md`): 0x10540000 fatal, 0x10190000,
0x10650000, 0x107F0000 recoverable. v1's own install exposed one critical sector (0x10540000); v1 -> v2 exposes two
(0x103E0000, 0x104E0000), and going back to stock from v2 rewrites three critical ones (0x103E, 0x104E, 0x1054).
The only way back after a fatal cut would be the boot-ROM SD loader (`kx-fwupdate.md`, [L], never run).

## 5. Not verified
- Anything on a real camera (updater timing per sector, the WB on real scenes).
- The kind-0xA path of 0x103E54FC (not patched; which shots use it is unknown [G]: if Cross Processing is used there,
  presets would get Auto WB + no CTE, i.e. still not the fixed CP WB).
- CTE as the meaning of WB mode 0x10 in CAwb is from the menu value order [L]; the effect (fixed CP gains) is [C].
- Random: v2 output identical to v1 in the sim; its randomness was not studied.
