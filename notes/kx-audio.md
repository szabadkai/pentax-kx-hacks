# K-x audio output (fw 1.03)

Mapped 2026-11-14 for Doom sound. **Camera-confirmed 2026-11-15** with `decomp/mods/tone`: a clean 1 kHz tone from the
speaker, 64,000 B mono played in about 1 s. 2026-11-15: Doom's sounds through `kx_audio.c` (mixing, 11 kHz → 32 kHz, buffers chained from the end-of-buffer
interrupt callback) also played perfectly on the camera (mods/tone PLAY). Not tested on the camera: stereo, the address views. The simulator
does not model `0x5C009000`. Confidence tags as elsewhere: [C] confirmed by two independent paths,
[L] read from the code, [G] guess.

## Hardware

- **Speaker** with 6 volume levels: the manual's movie playback page lists the e-dial for volume (6 levels).
- **Audio unit at `0x5C009000`** inside the DSP [L]: 16-bit control registers plus two bus-master
  channels that read and write sample buffers in SDRAM. Its interrupt comes through the FR int-50 dispatcher
  `0x10521B06` as event `0x4D` (status `+0x00` bits 1|3 and 0|2).
- **External audio IC** ("25 : AUDIO IC 1" in the factory self-test), set up over GPIO pin objects
  (`0x1051C1BA` clear, `0x1051C1FE` set, `0x1051C23C` read: port byte at obj+0x10, mask at obj+0x1C) [L].
  There are two chip classes: vtbl `0x1064BB50` (ctor `0x105443D8`) and ctor `0x105459AE`. The driver ctor
  picks one from a board id (0xE gives the second class) [L]. The volume levels are this chip's register values.
- **Format: 32 kHz, PCM.** AudioService's SetFormat `0x104F1014` accepts only rate 32000 and format 1. Its
  default is 32000/1/1-or-2 channels. The buffers are 0x1F400 B, and the block's default count is
  0x7D00 = 32000 words, so one buffer is 1 s of 16-bit stereo [L]. Mono or stereo is set by `+0x02` bit 11.
  **Camera: 16-bit big-endian mono at 32 kHz** (64,000 B in about 1 s; little-endian samples buzz).

## Registers (base `0x5C009000`, from the accessors at `0x104D7E66..0x104D8318`) [L]

| Off | Size | Use |
|---|---|---|
| +0x00 | 16 | control: b3 = channel A IRQ enable/run, b2 = channel B, b4/b5 = mode bits set with `+0x04` C000, b6/b7 cleared on event 0x2A, b11, b10 + field 9:8 (init 0x200), b15 + field 14:12 (init 0x4000) |
| +0x02 | 16 | b11 = stereo (from the format), b12 = set before every channel start, b2/b6/b10/b14 set at init |
| +0x04 | 16 | init 0x0005; bits 15:14 (C000) set before a start, cleared at stop |
| +0x06 | 16 | command and status: write 0x22 = start A, 0x14 = start B, 0x12 = stop; read b3 = A done, b0 = B done |
| +0x0C, +0x10 | 32 | channel A buffer address (both written with the same value) |
| +0x14, +0x18 | 32 | channel B buffer address |
| +0x1C / +0x1E | 16 | channel A / B length in 32-bit words (bytes >> 2; init 0x7D00) |
| +0x20..+0x26 | 16 | data registers (their addresses are taken too) |
| +0x28, +0x08, +0x0A | 16 | not traced |
| +0xC0 | 16 | init clears bits 0x1001, then writes 0x1001 (a reset pulse: 0x1001 = running, judging by the order) |
| +0xC8 | 16 | b0: clock select, depends on a system mode `0x103E98B2` |

**Channel A = playback, channel B = recording [C]:**
- PlaybackMovie (`0x1050B2B8`) → AudioService flag 0x10000 or 0x40000 (seek) → driver `0x104D7308` / `0x104D73B6` → channel A.
- Movie recording (`Movie::Prepare`) → `0x104F0F5A(0)` → flag 1 → driver `0x104D725A` → channel B.
- Only the channel A paths set the volume first.

## Driver API

**Getting the driver:** `drv = 0x101AD81C(0x101AD7B0(), 0xE6)`. 0x101AD7B0 returns the device registry, and the
driver registers itself under id 0xE6 (the same lookup AudioService does at `0x104F1FE6`) [C, sim]. Check that drv+4
holds the vtable `0x10615B14`. Driver object (0x38 B): vtable +4, mode +0x14, codec IC object +0x1C, unit object
+0x20, client +0x2C, lock +0x30.

`0x104D7AC8` is not the driver. It returns the audio *device manager* singleton `0xC0063520` (vtable `0x10615B6C`;
+4 = the driver, +8 = the 0x5C009000 unit object, +0xC = the codec IC object, +0x18..+0x24 = GPIO pins). Passing
it to the driver methods crashed the simulator.

Every method takes the lock at drv+0x30 [L]. Call them from a task, not from an interrupt.

| Address | Call | Does |
|---|---|---|
| `0x104D709E` | `PowerOn(drv)` | codec chip + block init (`0x104D77B6`), once (flag drv+0x18) |
| `0x104D721C` | `SetFormat(drv, 1, stereo)` | drv+0x11 = stereo, `+0x02` b11 |
| `0x104D769E` | `SetVolume(drv, 0..5)` | codec gain from table `0x10615B0C` = {0, 45, 48, 51, 54, 57}; `0x104D7506` is the same, clamped to 5 |
| `0x104D7308` | `PlayOnce(drv, addr, bytes)` | mode 1, `+0x04` C000, `+0x00` b5, start channel A (`0x104D7902`). Sim registers while running: 00=4228 04=C005 06=0022 1C=bytes/4 |
| `0x104D743E` / `0x104D748E` | `PlayLoop` / `Rearm(drv, addr, bytes)` | channel A with `+0x04` C000 and `+0x00` b5; AudioService re-arms it on each event (`0x104F1AF6`, `0x104F1B2A`) |
| `0x104D736E` / `0x104D74BE` | `Stop(drv)` | stop channel A |
| `0x104D75F0` | `?(drv)` | codec method 0x78 with 0x2D; AudioService calls it at task start and after every stop |

**Completion:** int 50 → event 0x4D → `0x104D7140`. In mode 1, when `+0x06` b3 is set, it stops channel A
and posts `0x30D1001` to the client object at drv+0x2C. AudioService registers itself there at task start
(`0x104F120C`). Without hooking that, a caller can poll `+0x00` b3, which the handler clears.

## AudioService (`0x104F11B0`, task 50) entry points [L]

`0x104F1014` SetFormat(fmt*) · `0x104F104A` queue a buffer · `0x104F10A8` play (flag 0x10000) ·
`0x104F10F0(a, b)` play from position (0x40000) · `0x104F10CC` stop (0x20000) · `0x104F0F5A(0)` start
recording (flag 1) · `0x104F0F20` / `0x104F0F34` queue reset/count · `0x104F1D58` volume.

## Beep

Not found on the DSP side. Beep settings 0xF0–0xF5 are read only by the Setup menu screens (`0x101D60BA`,
`0x101E30BC`), and no audio code reads them. The beep is probably made by the body CPU [G].

## For an app (Doom)

Test app: `decomp/mods/tone` (`APP/DOOM.BIN`; see its README). This path worked on the camera for one buffer (step 3's polling, buffer as allocated at `0xC…`):
1. Look up the driver (id 0xE6), `PowerOn(drv)`, `SetFormat(drv, 1, 0)`, `SetVolume(drv, 3)`. Set drv+0x2C to 0
   while playing so the end-of-buffer events don't reach AudioService, and restore it afterwards.
2. Mix to 32 kHz 16-bit mono in two buffers of N bytes (Doom's 11025 Hz samples × ~2.9). Start with
   `PlayOnce(drv, buf, N)`. Poll `0x5C009000` b3; when it reads 0, start the other buffer. Expect a small gap
   at every switch. To remove it, try `PlayLoop` + `Rearm`, as AudioService does.
3. First camera test: a 1 kHz square wave, both byte orders. The channel reads SDRAM directly, so fill the
   buffer through the uncached `0xC…` view, or evict the D-cache first. (The camera bench showed `0x8…` is the
   cached view; see the Doom memory and `kx_cache.c`.)
