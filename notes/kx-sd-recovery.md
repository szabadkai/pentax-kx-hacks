# K-x boot-block SD recovery: rehearsed in the simulator (2026-11-11)

Tags: **[C]** ran it in the simulator or read the code, **[L]** likely, **[G]** guess. Simulation and analysis only; nothing here has run on a camera.

Workspace `~/pentax-kx-hacks/agents/sdrecovery/`: `run.sh` (merged sim + the diff below), `cards/` (raw card, bricked flash), `runs/r1…r5`, `diffs/card-eject.vs-sim.diff` (new scenario commands `card-eject` / `card-insert`; not merged into `~/pentax-kx-hacks/sim`).

## Result

**A flash bricked by a power cut in the `0x10540000` sector (fwupdate cut "c", dead at boot and unable to reach the update screen) is fully restored by the boot-block loader from a raw SD card.** Afterwards it equals stock 1.03 except camera-log sector 1, which keeps the camera's own bytes. It boots to the same screens as stock (LCD CRC `E8643A54` at 450M, region `6F5A1FDF` at 460M, same as an unmodified stock boot).

Run: `-Dfw=cards/bricked_c.bin -Dfwu=true -DsdSdsc=true -DsdImage=<raw card> -DflashImage=… -Dscenario=eject.scn` (scenario: `hold-at-boot MENU`, `at 420M card-eject`). Default `kx-stubs.txt` (`5A3 A0`) leaves 0x5A3.6 low.

## How the loader works [C code + sim]

Reset `0x100F03BE` → `0x100F0BE8`, before any main-firmware code:

1. **Gate:** GPIO `0x5A3.6` low (`0x100F0C80`) **and** `0x5A8.0` high = MENU held at power-on (`0x100F0C94`). Otherwise it returns and the camera boots normally.
2. **Init** (`0x100F03EE`), then reads **sector 0** of the card into SDRAM `0x84000000` (`0x100F0E4C`, mode 0).
3. **Header check** `0x100F0CB0(0)`: model word at image `+0x10` must equal the camera's own `0x10000010` (`0x1EC` = 492), plus the `A55A5AA5` block-marker table at `0x100F233C`. **Fail → returns, normal boot.** (Sim: passes at 30.8M steps.)
4. **Full read** of 10 MB (`0x100F0E4C`, mode 1) and **full check** `0x100F0CB0(1)` over all blocks. **Fail → `0x100F0DA4` and a dead loop (power off to leave).** (Sim: passes at 396M.)
5. GPIO signalling on `0x5A0`/`0x5A7` (`0x100F0D3A`, `0x100F0D5C`), then **`0x100F0ED2` waits until the card is REMOVED** (SDHCI present-state bit 16 clears). Nothing is written until then.
6. `0x100F0D70`, `0x100F0D84` (more GPIO), copy the flasher to RAM `0xC0000000` (`0x100F0424`), jump `0xC0000002`.
7. **RAM flasher** (code at `0x100F0466`): for each sector, compare with the image and **erase + program only if different**, up to 3 passes. Sectors it handles: 8 KB sectors **0, 2, 4–7**; `0x10010000`, `0x10020000`; `0x10100000`–end of both chips; **the boot block `0x100F0000`**.
   - **Never written:** sector 1 (camera log), sector 3 (module records, incl. the debug flag), `0x10030000–0x100EFFFF` (per-camera calibration).
   - **Sector 2 (user settings) IS rewritten** from the image. With a card made from the camera's own Stage-1 dump, that restores the settings as they were at the dump.
   - Sim, bricked cut "c": rewrote `0x10190000`, `0x10540000` and sector 2; 21M steps (~0.5 s emulated; real flash time unknown).
8. **Done:** an endless loop that toggles **GPIO `0x5AF.0`** with delays (`0x100F0514` → RAM `0xC00000B0`). Probably the LED [G]. There is no reboot: power off.

## What this means for a real camera

- **The card must be SDSC (standard capacity, ≤ 2 GB).** The loader's driver sends ACMD41 without HCS and addresses CMD17 in bytes [C sim log]. An SDHC/SDXC card would not finish initialisation, or would read wrong blocks: the header check then fails and the camera just boots normally [L]. (The simulator emulated SDHC by default; it failed after 128 KB until `-DsdSdsc=true`.) Main-firmware updates and normal use work with SDHC; this limit is only for the recovery path.
- **The card is raw:** the 10 MB image from LBA 0, no file system. Two ways to make one:
  - On the Mac: `dd` the decrypted 10 MB image (Stage-1 `KB492DSP.BIN`, or `fw/kx103_main.bin`) onto the raw SDSC card device.
  - In the camera: `CRE_RECOVERY_FW` (MODSET) does the same from `C:\KB492`. Not needed, and it needs a working camera.
- **Which image:** the camera's own `KB492DSP.BIN` from Stage 1 is best: same model word, own sector 2. Stock `kx103_main.bin` also passes the checks [C sim]; it would put a blank settings sector back [L].
- **Procedure as the code reads it [L]:** card in, the strap, MENU held, power on → (about 8 s in the sim) → **take the card out** → flashing → LED blinks → power off.
- **Still unknown: what pulls `0x5A3.6` low on a real K-x.**
  - The main firmware reads the same pin as its "service update" strap (`0x1039D838`, pin object +0x234, accessor `0x1051C23C`); no other reader of that pin object was found in a quick search.
  - The K-r service manual's service-firmware and data-init procedures both say **power on with the SD card cover open** (access lamp blinks ~3 s). **Best guess: `0x5A3.6` = the card-cover switch, low when open [G].** This fits "remove the card" in step 5.
  - The debugmode agent found a separate card-door bit in the body's `41` frame (byte 0 bit 3); both can exist.
  - Not tested on a camera. The main firmware's service path that a low strap also triggers was traced on 2026-11-11 (section below): with an ordinary card it does nothing, so a cover-open test is safe as described there.

## Sim gaps

- SD card electricals, SDSC timing, real erase/program time, the meaning of `0x5AF.0` and of the `0x5A0`/`0x5A7` writes in steps 5–6 are not modelled or known.
- A power cut **during** the recovery flash was not simulated; it re-runs from the card as long as the boot block itself is intact [L] (the boot block is rewritten only if the card's differs, which it never does for 1.03 images).
- Phase 1 of an update (body CPU) is still the unrecoverable case: this loader restores only the DSP flash.

## The strap-low boot in the main firmware: service path (traced 2026-11-11, Linux box)

Runs: `~/pentax-kx-hacks/agents/svcpath/` (`boxrun.sh` = `sim/boxrun.sh` pointed at the build box; variants `v.tsv`, `v2.tsv`, `v4.tsv`; logs in `out/`). Simulator = merged sim + `diffs/card-eject.vs-sim.diff`, which now also adds `-DsdStrictHcs=true` (an SDHC card stays busy when ACMD41 has no HCS bit, as the SD spec says).

- **`update_check_at_boot` `0x1039CAC0` takes the service branch whenever `0x5A3.6` is low, with or without MENU** [C code + sim]. The customer branch (MENU + `FWDC206*.BIN`) is only reached when the pin is high.
- **The service branch is a no-op unless the card holds a service file** [C sim]:
  - No card: `0x1055248C` fails and it returns at once.
  - Normal FAT card: it scans for `C:\KB492.BIN`, `C:\KB492C.BIN`, `C:\KB492B.BIN` (`0x1039E598`, handlers `0x1039D028`, `0x1039CD70`, `0x1039CEA2`; `C:\KBCHG.BIN` at `0x1039CC20`), finds none, and boots normally.
  - Body-link traffic is identical to a strap-high boot (same commands and counts); the only difference is ~0.5 s of card scanning before CPUCOM starts. No flash writes in any variant.
  - What the service handlers do *with* those files (service firmware install, presumably K-r-style) is not traced. Never put a file with those names on a card.
- **Boot-block loader with a normal card** [C sim]:
  - SDSC FAT card: the header check fails on the MBR and it returns; normal boot.
  - SDHC card (strict model): ACMD41 stays busy, the loader gives up after **100 tries (~1 s)** and returns; normal boot. The main firmware then initialises the card the modern way (HCS set) and uses it normally.
- So with an ordinary card, a strap-low power-on (with or without MENU) is harmless in the simulator: it boots to the same screen as stock (LCD `E8643A54`) and writes nothing.

### A safe camera test for "is 0x5A3.6 the card cover?" (after Stage 1 only)

The only clearly visible effect of the strap is the boot-block loader holding a valid raw card. So:

1. Make an **SDSC (≤ 2 GB) raw card from your own Stage-1 `KB492DSP.BIN`** (not the stock image: that would put a blank settings sector back if it ever flashed).
2. Card in, **cover open**, hold MENU, power on.
3. **If the cover is the strap:** the loader reads 10 MB and then waits for the card to be removed. The camera won't boot normally (blank screen; maybe a lamp pattern from the `0x5A0`/`0x5A7` writes). **Turn the power off without touching the card.** Nothing is written before the card leaves the slot [C code].
   - If the card is pulled by mistake, it flashes the camera's own dump back. With your own dump that only rewrites sectors that differ (mainly the settings sector, back to the dump's state).
4. **If the cover is not the strap:** the camera boots normally (or shows the MENU version screen); the raw card is ignored. Power off.

Real-camera unknowns that remain: whether the slot powers the card with the cover open, the lamp behaviour, and timing.
