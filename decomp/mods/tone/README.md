# Audio test app (K-x)

Plays a 1 kHz sine through the firmware's own audio driver to check the speaker path mapped in
`notes/kx-audio.md`, before Doom gets sound. It measures how long a buffer takes to play, which gives the real
sample rate and sample size, and it shows the audio unit's registers. It writes nothing to flash or the card.

It is built as an `APP/DOOM.BIN` because that is the only file the launcher loads.

## Build and test

```
mods/tone/build.sh          # Softune on the box -> decomp/build/tone/DOOM.BIN (4,228 B)
mods/tone/test/smoke.sh     # simulator: launch, OK, GREEN, MENU; exit back to the same status screen
```

The simulator doesn't model `0x5C009000`, so there it shows "NO END AFTER 4 S". The smoke test only checks that the
driver lookup, the calls and the exit work.

## On the camera

1. On the card, rename `APP/DOOM.BIN` (Doom) to `APP/DOOMV5.BIN`, then copy `decomp/build/tone/DOOM.BIN` to
   `APP/DOOM.BIN`.
2. Av held + MENU starts it. It runs uncached from where the loader puts it.
3. Keys:

| Key | Does |
|---|---|
| OK | play 1 s (64,000 B) |
| UP / DOWN | big- / little-endian samples |
| LEFT / RIGHT | volume 0..5 |
| INFO | mono / stereo |
| ERASE | buffer address passed to the unit: as allocated (`0xC…`), the `0x8…` view, or `0x0…` physical |
| GREEN | 24 buffers of 0.125 s back to back (gap test) |
| PLAY | Doom sound test through `doom/src/kx_audio.c` (Doom's own output code): eight sounds from `C:\APP\DOOM1.WAD` one by one, then 3 s of overlapping sounds. The screen then shows buffers, callbacks, underruns and the chaining mode |
| AV | pump every 60 ms instead of 10 for the PLAY test (a slow Doom frame rate) |
| MENU | quit |

4. Note what you hear for each setting, and read off the screen "PLAYED IN … MS" and the register line taken while
   it plays.
   - 1000 ms for mono 16-bit means 32 kHz, 2 bytes per sample, as expected.
   - 500 ms would mean the unit reads 4 bytes per sample (stereo frames).
   - "NO END" means the end-of-buffer interrupt never cleared `+0x00` bit 3.

   The correct byte order sounds like a clean tone; the wrong one sounds harsh or buzzy.
   PLAY passes when the sounds are clean and gap-free, CALLBACKS is close to BUFFERS, UNDERRUNS is 0 and the mode
   reads "CALLBACK CHAINING". "POLLING" means the interrupt callback never came (it still works, with small gaps).
   "STUCK" means the channel never ended (that's what the simulator shows).
5. Swap Doom back (`DOOMV5.BIN` → `DOOM.BIN`) and power-cycle before starting it. Doom's stage 1 guards against a
   stale instruction cache, but a power cycle is the safe way.
