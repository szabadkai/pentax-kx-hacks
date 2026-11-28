# K-x simulator: plan

**Goal:** run the real K-x 1.03 firmware on a computer, see the rear screen, press the camera's buttons, and feed it raw sensor frames, so that patches can be tested before they go anywhere near the camera.

## What the firmware says about the hardware (static analysis)

| Item | Value |
|---|---|
| Reset | The vector table is at `0x10001C00` (TBR); the reset vector, entry 255, points to `0x100F03BE` |
| Reset code | Sets SP to `0x6A017000` (on-chip SRAM), sets TBR, runs init routines `0x100F0000`, `0x100F00A4` and `0x100F0BE8` (the last copies `.data` into RAM at `0xC0000000`), then jumps to `0x100F2376` |
| Interrupts | FR interrupt numbers 14, 16–48 and 63–64 have real handlers; the rest share a default handler at `0x100FA7B8`. `INT #0x40` is used as `ldi:32 fn,r12; int 0x40`, a trampoline-style syscall rather than Nikon's REALOS numbering |
| Kernel | Around `0x100F0000–0x100FFFFF`. Strings show the system as C++ "Service" objects; there's no ITRON naming |
| RAM | `0xC0000000…` (SDRAM; objects and `.data`); `0x6A010000–0x6A017000` (on-chip SRAM, stack) |
| FR built-in I/O | `0x0000–0x0FFF`. The 32-bit timer area `0x100–0x1BF` and the interrupt-control area `0x400+` are heavily used, the same layout as Nikon's EXPEED (Fujitsu Milbeaut) |
| Display controller | **`0x40040000`** ("DCLcdDmaDriver", "DCVideoDmaDriver"). It has two outputs, `0x40040000` (LCD) and `0x40040800` (probably TV out). Each output has layers: `+0x10` with three 32-bit buffer addresses at `+0x18/+0x1C/+0x20` (Y/Cb/Cr), `+0x40` and `+0x80` with four addresses each, and `+0xC0` with one address plus 20 half-word registers at `+0xCC…+0xF2` (probably the OSD and its palette or blending) |
| Image processing blocks | `0x40020000` / `0x400F0000` (resolution converters), `0x40030000` / `0x40150000` (JPEG codecs), `0x40060000` (image processor), `0x40100000`, `0x40120000`, `0x40140000`, `0x40160000`, `0x40170000`, `0x401C0000`. The first four match the EXPEED register blocks the Nikon emulator already models |
| Body CPU | A separate microcontroller handling buttons, mode dial, shutter, power and lens. It talks to the DSP over serial (`CPUCOM` messages with command and size fields; error strings at `0x105DB4D4`). That firmware isn't in the update file (the debug menu's `CPU_ROM_STORE` dumps it) |

## Base to build on: the Nikon Hacker emulator

[simeonpilgrim/nikon-firmware-tools](https://github.com/simeonpilgrim/nikon-firmware-tools), `Java/Emulator`, is cloned to `~/pentax-kx-hacks/ext/` and covered by BSD-style licences. It's about 75k lines of Java and provides:
- a Fujitsu FR CPU core and disassembler;
- a GUI with disassembly, breakpoints, memory and hex views, a call stack and a **screen emulator**;
- models of the FR interrupt controller, reload timers, serial ports, DMA, SD controller, JPEG codec, resolution converter, an image sensor (Sony IMX071) and the Nikon body CPU (a Toshiba TX19).

It was built for the Nikon D5100 and D7000, which use the same Fujitsu Milbeaut chip family, with the same two-chip structure as the K-x (image processor plus body CPU).

Its screen emulator simply draws YCbCr 4:2:2 buffers from fixed memory addresses. For the K-x, we'd read those addresses from the display-controller registers above instead.

Reusing it is far quicker than writing a new FR emulator. The CPU core and the shared Fujitsu peripherals are already debugged on real camera firmware.

## Milestones

1. **Boot trace.**
   - Build the emulator.
   - Add a "K-x" platform: flash at `0x10000000`, SDRAM at `0xC0000000`, SRAM at `0x6A010000`, start at the reset vector.
   - Run until it gets stuck, logging every unknown I/O access.
   - Result: a list of the hardware the boot actually waits for.
2. **Boot to idle.** Implement or stub what step 1 reveals: clocks, the Milbeaut built-ins (shared with EXPEED), and a **fake body CPU** that answers `CPUCOM` messages. Work out its protocol from the firmware's sender and receiver. This is the biggest unknown.
3. **Screen.**
   - Draw the LCD layers from the `0x40040018…` buffer addresses, plus the OSD layer and its palette.
   - Feed button presses through the fake body CPU.
   - Result: navigating the real menus on a computer, and testing UI patches such as renamed tones and new menu items.
4. **SD card.** An SD controller backed by a disk image, for saving files and testing `MODSET.492` / `AUTORUN.492`.
5. **Sensor and capture.**
   - When the firmware starts a capture, place a real K-x raw frame (from a PEF or DNG) in its destination buffer and raise the completion interrupt.
   - Implement the image-pipeline hardware in software from the register values the firmware writes: white balance, colour matrix, curves, sharpening, then YCbCr out to the JPEG codec.
   - Result: patched firmware turns a real raw into a JPEG on the computer. The film-look simulator becomes this pipeline model.
6. **Live view** (optional): the same as step 5, with a stream of frames.

## Risks

- **The body-CPU protocol.** The firmware probably waits on it early (power, battery, mode dial). It has to be worked out from the DSP side only.
- **Undocumented image hardware.** Only registers the firmware actually programs need modelling, and only well enough to produce a plausible image. Step 5's accuracy is only as good as our understanding of those registers.
- **FR80 instructions** the Nikon core may lack. They show up as emulator errors in step 1, and each is quick to add.
- **Effort:**
  - Steps 1–3: weeks of focused work.
  - Step 5: longer.
  - Each step is useful on its own.
