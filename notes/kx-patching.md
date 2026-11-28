# Patching the K-x firmware and testing it in the simulator

**Status (2026-11-05):** verified end to end in the simulator. A two-string text patch shows up on the Initial Setting screen (`sim/out/patch_demo.png`). Nothing here has been, or should be, flashed to a camera.

## 1. Write a patch file

`patches/*.patch`; one patch per line, `#` starts a comment:

```
101986BC text "XPan Setting"      # UI string, encoded ASCII-9 like the firmware's own strings
10198F5F text "Film sim ready!"   # must fit in the existing zero-terminated string
10xxxxxx hex  0011AABB            # raw bytes
10xxxxxx u32  12345678            # big-endian word
```

Addresses are DSP addresses (`0x10000000` = start of `fw/kx103_main.bin`). To find a UI string, search for its ASCII−9 encoding, e.g. in Python: `bytes((c-9)&0xFF for c in b"Monochrome")`.

## 2. Build the patched image

```
python3 -I tools/kx_patch.py apply fw/kx103_main.bin OUT.bin patches/NAME.patch
```

- **Text length:** text patches longer than the original string are refused.
- **Checksum:** the main-section word sum (all 10 MB, big-endian u32) is brought back to 0 through a spare word, by default `0x107FFFF0` in free flash. `--spare ADDR` chooses another. The tool checks the word is unused.
- **Trailers:** both block trailers (`0x107FFFF8`, `0x109FFFF8`) are checked to be unchanged.
- **Bigger changes:** for C code, use the decomp rebuild (`decomp/kx`, Softune on the box), and the film-sim session's `decomp/mods/filmsim/`. Its output `kx_main.bin` goes into the same simulator commands.

## 3. Run it in the simulator

- **Linux box:** `FW=OUT.bin sim/boxrun.sh NAME sim/src VARIANTS.tsv MSTEPS 1 OUTDIR msgs.txt`.
- **Mac:** pass the image as the first `KxBoot` argument.
- Every run writes `lcd_composite.png`. For a screen with text, use the default `sim/cpu-msgs.txt` plus a MENU press:
  ```
  at 200000000: 41 FF 10 FF 12 01 2E 40 E6 00 00
  at 230000000: 41 FF 10 FF 13 01 2E 40 E6 00 00
  ```
  That shows Initial Setting at about 330M instructions.
- The default `sim/kx-stubs.txt` must contain `000005A3 A0`; without it, keys are ignored.

## 4. Update-file format (comparison only)

```
python3 -I tools/kx_patch.py fwfile OUT.bin fw/kx103_dec.bin OUT_FWDC.BIN
```

- This appends the body-CPU section and re-encrypts with `tools/kx_fw.py`.
- **Checked:** the unpatched image rebuilds byte-identical to Pentax's `FWDC206B.BIN`; a patched one decrypts back to the patched image.
- **Not known yet:** what else the camera's updater checks (version rules, the body-CPU update path, recovery). See the K-r service manual notes in `ref/README.md`. **Do not flash** until a recovery path is established.
