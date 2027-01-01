# K-x roadmap

Started 2026-11-06. Ordered by dependency, not by date.

## Now (updated 2026-11-14)

The first three items are done: flash gate passed, film-sim and XPan on the camera (table below).

1. **F1 per-lens AF.** Built and simulation-verified (`decomp/mods/aflens/`). Next: the `A6` sign test on the body (±100 µm on a focus chart), then rebuild it on top of card 9 (combo mode in `mods/app/build.sh`) and flash.
2. **XPan loose ends.** INFO panel, status icon, instant-review centring; camera checks of magnify and of leaving LV / switching back to 12M.
3. **App launcher fix at the next flash:** stop treating logical key `0x02` (switch collar at PREVIEW) as the main switch. Doom v5 works around it in the app.
4. **F2 Auto ISO in M.** Built; highest risk (body flash, not covered by the SD loader). After F1.

## On the camera (2026-11-14)

Stage 1 done on the real body (backups in `backup/2026-11-14`, `KB492CPU.ADJ` not produced; MODSET.492 needs Av/+/- held at power-on). Gate 1 passed. Stock-over-stock was dropped (no version check; see the recovery plan). Stage 3 (stock 1.03, `cards/2-stock-1.03`) not needed so far. Card folders and SHA-1s: `cards/README.txt`.

| Card | Content | Result |
|---|---|---|
| 3 | Film-sim v1 | Works; presets turned blue indoors (stock Cross Processing forces its own WB) |
| 4 | Film-sim v2: presets keep the user's WB | Blue shift gone (`ref/camera/2026-11-14-filmsim`) |
| 5–7 | + app launcher (Av + MENU), palette and screen-on fixes | Works |
| 8 | + Doom loader; `APP/DOOM.BIN` on the card | Doom runs; v4 (cached `0x8` view) 45+ fps. New Doom builds = copy `DOOM.BIN`, no flash |
| **9** | **+ XPan size, LV letterbox masks** | **Current image.** 4288×1584 JPEGs clean, screennail letterboxed, black LV masks (`ref/camera/2026-11-14-xpan`). New builds start from card 9 |

Still unknown on a real body: what drives the SD-loader strap `0x5A3.6`, so the boot-block recovery card is unproven.

## Status 2026-11-12 (simulation; superseded for film-sim and XPan by the table above)

| Item | State | Where |
|---|---|---|
| SD recovery loader (boot block `0x100F0BE8`) | Restores a bricked DSP flash in the sim. Needs an SDSC ≤ 2 GB raw card; waits for card removal before writing. Strap `0x5A3.6` on a real body unknown (best guess: card cover open). Safe camera test written | `kx-sd-recovery.md` |
| Film-sim v1 | Ready, flash candidate after Gate 1 (3 sectors) | `decomp/mods/filmsim/` |
| **XPan 65:24** | **Built.** 5th JPEG size in Rec 1 › JPEG Recorded Pixels, 4288×1584, LV framelines, cropped previews, persists; XPan-off shots byte-identical. 5 sectors; a cut during `0x103D0000` or `0x10590000` is fatal for MENU + card (the boot-block SD loader would still cover it, once its strap is known). Combined film-sim + XPan = 7 sectors. INFO panel, status icon, instant-review centring not done. **2026-11-14:** LV now letterboxes to the band (opaque black masks, build switch for dim masks or lines only); camera combination `filmsim2-app-doom-xpan` = card 8 + xpan's five sectors | `decomp/mods/xpan/`, `kx-xpan-mod.md` |
| F1 per-lens AF | Built (unchanged); needs the A6 sign test on a body | `decomp/mods/aflens/` |
| **F2 Auto ISO in M** | **Built, body + DSP.** Gate passes in the emulated body (10/10): fixed-ISO M and P/Av/Tv byte-identical, M + AUTO picks ISO from brightness, EV comp works, updater writes both. Must flash body and DSP together. Highest-risk item: any body update rewrites all 512 KB; the SD loader doesn't cover the body | `agents/autoiso/`, `decomp/mods/autoiso/`, `kx-autoiso.md` |
| **F3 intervalometer** | **Feasible, DSP-only:** DSP command `79 00` makes the body release; while armed it produces a normal capture (1 JPEG in the sim). Multi-frame not working yet (re-arm after a triggered shot). Next: a separate timer task | `kx-interval.md`, `agents/interval/` |
| High-ISO NR / distortion engines | Mapped and modelled: ISO ≥ 1600 captures complete; chroma NR matches the camera. Luma NR at high ISO still missing; lens-correction chroma path missing. C14 Low/Med/High are identical in 1.03 | `kx-map-nr-dist.md` |
| Simulator | r18 published 2026-11-12; r19 = r18 + NR/dist model, emulated-body 41 frames for DSP keys, `-DbodyForce`, `-DprobeMem`, `-DshootReadyLevel` | `sim/base/` |

## Map the rest of the firmware

Goal: know which chip and which functions own each subsystem well enough to say whether a feature is a DSP patch, a body-CPU patch, or out of reach. Mapping means **named, with callers and data understood**; byte-matching C is a separate, slower track (`decomp/README.md`, 125 of 28,727 functions).

Questions to answer, each tied to a parked feature below:

| # | Question | Where to start | Unblocks |
|---|---|---|---|
| M1 | Is the exposure program (P-line, Auto ISO, Av/Tv limits) computed on the DSP or the body CPU? | DSP strings `[P-Line] IsNoLens / IsPermitAvRing`, `[Calc] NextAvd / CalcLvd`, `[Av] MinAv8 / MaxAv8`; the `05` settings frame (APEX ×8 values) and body AE tables at `0xE0000–0xEBAC0` | F2, F4 |
| M2 | AF focus shift: units, sign, persistence, and which DSP code sends `A6` (debug menu? adjustment data?) | `SetAfPintShiftInformationData`; body `A3A24` → `0x345EA`, echoed in `57 AfPintShift` ([kx-bodycpu.md](kx-bodycpu.md) §3) | F1 |
| M3 | Lens identification: full layout of the 67-byte `48 Lens` message (lens no., LC0…, focal length, distance) | table `0x105DC090`, [kx-cpucom-semantics.md](kx-cpucom-semantics.md) | F1 |
| M4 | Long-exposure dark frame and interval shooting: what forces the dark frame, and where interval timing lives | `STOREPREDARK`, `BULB_DARK_OFFSET`, `ENABLE_LONGEXP_HOB`, `[Bulb Dark Time (ms)]`, `INTERVAL`, `[Exposure Interval Count]` | F3 |
| M5 | Capture memory: raw buffer size and layout, how burst depth is decided, what blocks the next frame | [kx-capture-release.md](kx-capture-release.md), raw buffer `0x4000C248` | F5 |
| M6 | Body CPU subsystems: AE, AF loop, shake-reduction drive, mechanical sequencer (`S+0xA1`, `0xC4262`, `0xB8030`) | [kx-bodycpu.md](kx-bodycpu.md), `kr_kx_bodycpu_funcmap.tsv` | F2 (if M1 says body), F6 |

### Answers from mapping round 1 (2026-11-06, agents map-ae, map-af, map-dark, map-mem, body)

Details and addresses are in each note; names in `kx-names-<topic>.tsv`. A second round on other DSP topics (OS, UI, capture, files, playback, filters) runs from another session: `agents/ROUND-MAP2.md`.

| # | Answer | Note |
|---|---|---|
| M1 | **Body CPU.** It maps the dial to an AE program, runs the P-line and Auto ISO, and sends final TVD/AVD/SVD in `43`. The DSP only sends settings (`05` at boot, `1F sub value`). The `[P-Line]` strings belong to a live-view AE debug dump. **TAv already exists in the body as program 7** (unused on the K-x; one byte in dial table `0xE4514` enables it in the emulator, but the DSP has no UI for mode 0x0D). M mode disables Auto ISO at `0x9AD44`. | [kx-map-ae.md](kx-map-ae.md), [kx-map-body.md](kx-map-body.md) |
| M2 | `A6` = signed µm, stored in the DSP camera log ("PINT OFFSET"), editable only on a debug screen (10 µm steps). The body adds it, together with the factory offset and a 5-entry body lens table, to every phase-detect result (`0xC4F98`). Live-view contrast AF is unaffected [L]. **Sign unknown**: needs a ±100 µm test on a body. | [kx-map-af-lens.md](kx-map-af-lens.md) |
| M3 | `48` = maker-note LensInfo byte for byte. Lens identity = kind (`byte0 & 0x0F`) + lens no. (bytes 2–3); focal length decoded, updated by `46` while zooming. A DSP-only per-lens `A6` proof of concept works in the simulator (`agents/map-af/poc/`). | [kx-map-af-lens.md](kx-map-af-lens.md) |
| M4 | DSP-only. C13 Slow Shutter Speed NR: Off is honoured for every Tv; On = auto table by ISO, time, temperature. Bulb uses a separate segmented algorithm that ignores the setting. **No latent intervalometer** (the `INTERVAL` strings pace the AUTORUN script). One-branch patch points listed. | [kx-map-dark-interval.md](kx-map-dark-interval.md) |
| M5 | 256 MB SDRAM, ~190 MB for frames. Burst depth = "can one more frame be reserved", retried every 10 ms; 5 RAW in the simulator. The RAW file buffer reserves 18.8 MB per frame although a PEF is ~10.5 MB: right-sizing it could give ~7 RAW [L, needs a proven bound on compressed size]. 4.7 fps is mechanical. | [kx-map-capture-mem.md](kx-map-capture-mem.md) |
| M6 | AE `ae_calc` `0x93072` → `ae_publish_43` `0xA448A`; metering 16 segments → `0x3561A`; lens link on serial ch2; adjustment-block records classified. SR is a closed position loop in `0xAA000–0xAF000`; targets and coil registers not yet identified. The emulated body now runs a **full release to JPEG** in M mode. | [kx-map-body.md](kx-map-body.md) |

## Feature verdicts (re-evaluated 2026-11-06 after round 1)

The flash gate passed on 2026-11-14; items below still need their own camera tests. Ranked:

1. **F1 Per-lens AF correction: BUILT 2026-11-06, simulation-verified, not flashed.** Mod in `decomp/mods/aflens/` (README there); builds `decomp/build/aflens/` and `decomp/build/aflens-filmsim/`. Setup tab 4 → "AF Fine Adjust", ±200 µm, 8 lenses, stored in camera-log words 20–28 (sector 1). All tests pass, including run-all, byte-identical capture, the updater (with the flash-model fix `test/sim-KxFlash.vs-r17.diff`, since merged in `r18`/`sim/src/KxFlash.java`) and the film-sim shoot test on the combined image. Still needed: the A6 sign test on a camera, after the flash gate. The original plan for this item follows.
   DSP-only, and the proof of concept works in the simulator.
   - Remaining work: persistent storage (an unused bank-0 setting id survives the normal power-off save, per `kx-map-ui.md` [G]; or a file via `FileSys`), a UI (repurpose the debug AF-shift screen, or a C.Fn row), and lens-change handling (the `48` hook).
   - Camera test needed: the sign of `A6`, with ±100 µm on a focus chart.
2. **F2 Auto ISO in M: second, as a body + DSP patch.** Prefer "M with ISO = AUTO behaves like program 7" (body branch `0x9AD44`) over a TAv dial position. M already has the Tv/Av controls and screens; the DSP's M-mode ISO list needs an AUTO entry (a code patch, `kx-map-ui.md` §6).
   - Risk: any update rewrites the whole body flash anyway (`kx-fwupdate.md`), so a body patch adds content risk, not process risk. But the body powers the DSP, so a body that fails to boot is a brick. Gate: the patched body must boot and release in the emulated body (`-DbodyCpu=emulated`) before any flash.
   - Minimum shutter in Av/P (threshold `0x90546`) is a later add-on.
3. **F5 Deeper RAW burst (5 → ~7): later.** DSP patch to the RAW file-buffer reservation. Blocked on a proven upper bound for compressed PEF size, because an undersized buffer corrupts memory. Modest value.
4. **F3 Intervalometer: investigate cheaply first.** There is no latent feature, and the DSP sends no release command. The test: does `RELEASE_AGING` (factory auto-repeat release, Development Menu 2) make the emulated body release? If yes, an intervalometer is a DSP timer around that path; if not, it needs a body patch. NR bypass: nothing to do (Off works; only bulb ignores it).
5. **F4 RAW-aware exposure: dropped.** The body owns exposure and the payoff is small.
6. **F6 Pixel shift: parked indefinitely.** Body-only, the SR targets are unmapped, and every frame needs a full mechanical cycle.

## Parked features: round-1 evidence

What round 1 changed for each feature, against the first-pass assessment.

| # | Feature | First-pass verdict | After round 1 | Depends on |
|---|---|---|---|---|
| F1 | Per-lens AF correction: table in free flash, send `A6` on lens change. Manual calibration first, automatic later | Most promising; likely DSP-only | Confirmed DSP-only; simulator proof of concept works. Open: sign, storage for user edits, menu | M2, M3 |
| F2 | TAv / Auto ISO in M, minimum shutter speed in Av/P | High value for moving subjects; feasible only if the program is on the DSP | Program is on the body, but TAv is latent there (program 7). Clean version = body patch + DSP UI; DSP-only closed-loop fallback [L] | M1, M6 |
| F3 | Optional long-exposure NR bypass + built-in intervalometer (the K-x has no wired remote port) | Cheap if the condition is a DSP branch | NR: Off already works; bypass only matters for bulb. Intervalometer: no latent code, would be new DSP code replaying the release | M4 |
| F4 | RAW-aware exposure (test shot → set compensation from channel clipping) | Low payoff; an option inside F2 at most | Unchanged | M1 |
| F5 | Deeper burst / faster buffer clearing | Probably RAM- and mechanics-bound; measure before deciding | RAM-bound by conservative reservations; ~+2 RAW frames plausible as a DSP patch | M5 |
| F6 | Pixel shift via the SR unit | Not viable on what we know: body-CPU only, no electronic shutter | Not ruled out, still body-only and unmapped (SR targets unknown) | M6 |
| — | Multi-frame averaging / HDR / focus stacking | Do on a computer from normal bursts; F3 covers timed sequences | Unchanged | — |
| F7 | **Focus bracketing** (added 2026-11-14): N shots, moving focus a set step between each, for focus stacking on a computer | Needs (a) a DSP-side way to move the AF motor by a known amount; (b) a release per frame: the F3 finding (DSP cmd `79 00` releases while armed) plus its unsolved re-arm problem, or the stock LV still path; (c) UI for step size and count. Stacking itself stays on the computer | **Static pass 2026-11-14: DSP-only looks feasible, in live view only.** (a) is mapped: contrast AF sends `E0 01 pp pp ss ss ff` (signed pulses, speed) via `ContrastAf_DriveLens 0x104EEEDA`; the body runs it in `0xD4948` and replies with the pulses moved, but only from its LV loop. LV now runs in the simulator past `EF/EE` (packet protocol + serial FIFO, `agents/focusbracket/diffs/`, not merged): an LV shot saves a JPEG and LV resumes. PoC (`poc/caf_drive.patch`): `E0 01` round trip runs, the body executes its drive routine and answers `FFFF` (no lens in the emulated body). The stall without a poke was an emulator artifact: the emulated body's charge routine (`0xA1A08`) never finishes; the real release path is an output-compare interrupt (vector 38 → `0xC40F6`) the emulator lacked; with it modelled (`-DbodyOc=true -DbodyFlashUp=true`) the viewfinder release and the `E0` drive (34/34) work in one setup. The LV shot failed there because the simulator had no face-detect engine (`0x40170000`), which blocks the LV stop; with a minimal model (`KxFaceDet`) a full sequence runs: drives, LV shot, LV resume, drives. `01` byte 5 bit 0 is "readout in progress", set by the capture code, not a contrast-AF handshake. See [kx-focus-bracket.md](kx-focus-bracket.md) | F3 re-arm or LV still path; turning the bracket-loop PoC (`poc/lv_bracket.patch`: 3 frames, DSP-only, `79 00` as the LV release trigger, runs in the simulator) into a mod with state, UI and stop condition; a lens + AF motor model in the simulator |
