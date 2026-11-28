# Doom on the Pentax K-x (doomgeneric on the app launcher)

**Runs on the camera** since 2026-11-14 (the user flashed `filmsim2-app-doom`, `263fed5c`). New Doom builds are just a
new `APP/DOOM.BIN` on the card; nothing here gets flashed unless the user decides to.

Doom runs as a file on the SD card: the launcher in flash (`mods/app`, built with the loader `loader/app_doomldr.c`)
loads `C:\APP\DOOM.BIN`, relocates it into image-pool RAM and calls it with the app API (`mods/app/src/kxapp.h` v2).
A new Doom build is just a new file on the card. With no `DOOM.BIN` on the card the launcher runs the hello app.

## Files

- `src/doomgeneric_kx.c`: the front end (keys, timer, screen, fps readout, text screens, entry `kxdoom_main`).
- `src/kx_video.c`: the frame → the video layer. The launcher's `present_rgb_palette` takes the layer on the first
  frame; then this writes the launcher's 3 YCbCr frames itself with pixel-pair tables (two source pixels → Y0Y0Y1Y1
  and → Cb0Cb1Cr0Cr1, 2 × 256 KB per palette, all 16 slots in one 8 MB block because the launcher gives an app only
  16 allocations) and flips the registers. Anything unexpected → the launcher's present for that frame.
- `src/r_draw_kx.asm`: R_DrawColumn / R_DrawSpan in FR assembly (the C ones become `*_C` via `kx.patch`). `src/kx_libc.c`: malloc on the image pool, read-only stdio over the API's file calls,
  printf to the debug UART, `exit()` = longjmp back to the launcher. `src/w_file_kx.c`: the WAD read whole into RAM
  ("mapped"). `src/kx_stubs.c`: joystick and ENDOOM stubs.
- `patches/kx.patch`: the 6 doomgeneric files changed under `__KX__` (big-endian swaps, `I_Error` → `DG_Fatal`, zone
  8 MB, `I_FinishUpdate` → `DG_DrawFrame`, two C89 fixes, the C draw loops renamed).
- `include/`: the headers Softune's lib911 lacks (`stdint.h`, `inttypes.h`, `unistd.h`, ...).
- `tools/`: box compile/link scripts (Softune under Wine, `-K LONGLONG -B`; `src/*.asm` assembled as is), `fixasm.py` (`CALL32 #imm,Rn` →
  `LDI:32` + `CALL @Rn`), `mkdoombin.py` (S-record images linked at two bases → `DOOM.BIN` with a relocation table).
- `loader/app_doomldr.c`: the loader, linked into the launcher's own sector (`0x1070E000`).

## Build

```
mods/doom/build.sh                 # doomgeneric e257a09 (ext/doom/src/doomgeneric) + patches/ + src/ -> build/doom/DOOM.BIN
mods/app/build.sh filmsim2-doom    # film-sim v2 + launcher + loader -> build/filmsim2-app-doom/FWDC206B.BIN
```

Both compile on the box (`kxbox`, Softune in a distrobox). `DGSRC=dir` builds from an already patched tree.
Current `DOOM.BIN` (v2, fast present + assembly draw loops + fps readout): 405,756 B, SHA-1
`8378f5b625e267ea41e4a115310dbf48d2376435`. v1 (what first ran on the camera): `bd2494f5…`, kept as
`build/doom/DOOM.v1.BIN`. `filmsim2-app-doom/FWDC206B.BIN` SHA-1 `263fed5c206426f1a9fba034cb7ec6afc9a36ee2`.

**Against the camera's image** (filmsim2-app v3, `bb9aa224`) the launcher image differs in two sectors only:
`0x10700000` (launcher) and `0x107F0000` (checksum word), the same two as the v2 → v3 update.

## Card

`C:\APP\DOOM.BIN`, `C:\APP\DOOM1.WAD` (shareware 1.9, 4,196,020 B), optional `C:\APP\DOOMARGS.TXT` (extra command
line, e.g. `-warp 1 1`, `-timedemo demo1`). No WAD → a message screen, any key returns to the camera.

## Keys

| Camera | Doom |
|---|---|
| Av held + MENU | start (the launcher's trigger) |
| 4-way | walk / turn; menus: move |
| Av held | strafe modifier |
| OK | use; menus: select / yes |
| shutter half / full | use / fire |
| AF/AE-L | run |
| LV | low / high detail (Doom's own toggle: half the horizontal resolution, faster) |
| GREEN | frame-rate readout on / off (top right; on at start) |
| e-dial | next / previous weapon; menus: left / right |
| INFO | automap |
| PLAY | Doom menu / back |
| MENU held 1 s | quit to the camera (a short press shows "HOLD MENU TO QUIT") |
| power switch | quit, the camera powers off |
| shutter while Doom runs | fire / use only; the camera does not shoot |

## Memory, files, sound

Zone 8 MB, small-block arena 1.5 MB, the WAD 4 MB, the image 0x98264 B: all image-pool blocks, all freed at exit.
Files are read-only: no save games, no config file (`M_SaveDefaults` fails silently). Sound effects (no music): `src/kx_sound.c` (doomgeneric's sound module, registered by `patches/kx2-sound.patch`)
on top of `src/kx_audio.c` (32 kHz 16-bit BE mono through the firmware's audio driver, 8 x 32 ms ring, buffers
chained from the driver's end-of-buffer interrupt; see `notes/kx-audio.md`). The same code played Doom's sounds
perfectly on the camera in `mods/tone` PLAY (2026-11-15); Doom itself with sound is not yet tried on the camera.

## Tests (simulator, Mac, cold boot with a Doom card)

- `test/title.sh`: loader, WAD mapped, title and demo drawn.
- `test/play.sh`: OK opens the menu, OK ×3 starts E1M1 on Hurt Me Plenty, UP walks, the shutter fires (ammo 50 → 49),
  INFO toggles the automap, MENU held quits; the status screen afterwards has the same CRC as before the launch.
- From `mods/app/test` with `BUILD=filmsim2-app-doom`: `launch.sh` (hello app without `DOOM.BIN`), and
  `FROM=camera3 fwupdate.sh` / `powercut.sh` (update from the camera's v3; a cut in either rewritten sector).

- `test/timedemo.sh`: `-timedemo demo3` (E1M7), uncapped, in emulated time: v1 **27.7 fps** (2134 tics in 2699
  realtics) → v2 **38.5 fps** (1941). The fps line on the UART also counts frames by present path.

Profile (sim, `agents/doom/simprof`: a private simulator copy with PC sampling, `prof.sh NAME` + `sym.py`). v1: the
launcher's present 38 % of frame time, R_DrawColumn 25 %, R_DrawSpan 10 %, R_RenderSegLoop 6.5 %, FixedDiv's 64-bit
divide 4 %. v2: converter ~18 %, R_DrawColumn 16 %, R_DrawSpan 8 %, R_RenderSegLoop 6 %, `__udivll` 4 %.
Camera: v1 felt "pretty slow"; v2 shows **~7 fps** on the camera, ~6x below the sim (the flash-resident hello and
plasma apps ran at 0.6-0.8x of the sim). Doom's code and data all sit in SDRAM at `0xC...`; `0x8...` is the same
SDRAM through the other (cached or uncached) view. `src/kx_bench.c` (+ `kx_bench_loops.asm`) measures instruction
fetch and data rates through both views and from internal SRAM (MemoryManager pool 5) when `C:\APP\BENCH.TXT`
exists, before Doom starts (`test/bench.sh` in the sim, where every cell is ~80-140 since it has no caches).

**Camera benchmark (2026-11-14):** code from `0xC` SDRAM 48 M instr/s, from SRAM 116, from `0x8` SDRAM **164**;
reads of a 64 KB buffer (code at `0x8`): via `0xC` 62 MB/s, via `0x8` 100, SRAM 64; writes 161 MB/s through either
view. So `0x8` is the cached view (instructions and data), `0xC` uncached; writes look buffered / write-through
(same speed both ways). With code at `0xC`, reads via `0xC` drop to 8 MB/s: Doom v1-v3 ran entirely uncached.

**v4 (`75a041e8`): `src/kx_cache.c`.** Stage 1 (the DOOM.BIN entry, uncached) copies the image to a new block,
relocates it for that block's `0x8` view and jumps there; allocations are used through `0x8`; card reads land through
`0xC` with a data-cache eviction (512 KB read through `0x8`) before and after; the video layer stays at `0xC`; eviction
before anything is freed. A guard before the copy (magic, sum of the relocated copy, size, launch time) runs the copy
uncached if a different build executed there since power-on (stale instruction cache); `C:\APP\UNCACHED.TXT`
skips stage 1. Sim: `test/relaunch.sh` (two launches, both cached, clean exits), play and timedemo unchanged. **Camera: 45+ fps** (v3: 7).

**v6: `src/kx_shutter.c`.** A shutter press in the game fired the camera and pushed Doom behind the instant review
(camera, 2026-11-16, dim room). Parking the DSP's key handler stops the DSP's own release, and with the built-in flash
down the body's normal release path waits for the DSP, so nothing happens. But with the flash popped up and charging
(the K-x pops it on a half-press in low light; half-press = Doom's "use") the body runs a release from its charge loop
(`0x82052` → `0xB8FF8`) on its own. Doom now sets DSP status byte 5 bit 0 while it runs (the "readout" bit: the body
stops charging, so the charge loop never releases) and puts it back at exit. `test/shutter.sh` (emulated body CPU,
flash up = the failing case; `SUFFIX=_down EXTRA="-DbodyOc=true -DbodyFlashUp=true"` for flash down). (v5's
preview-switch filter was a wrong guess: key 0x02 is the main switch, and the launcher's quit-and-forward is what
powers the camera off; removed. Reporting playback in status byte 0 was tried and is not needed.)
