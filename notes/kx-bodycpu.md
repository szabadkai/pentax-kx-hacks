# K-x body CPU firmware (fw 1.03): map, CPUCOM sender side, emulation plan

Static analysis of `fw/kx103_bodycpu.bin` (the last 0x80000 bytes of `fw/kx103_dec.bin`), 2026-11-05. The image is Pentax/HOYA code: keep it and any dumps local.

Confidence tags: **[C]** read directly from the code; **[L]** likely, from structure and usage; **[G]** guess. The chip is reportedly an MB91F647. I had no datasheet, so peripheral names come from register layouts that match other Fujitsu FR parts. The best match is the Nikon emulator's own `ExpeedIoListener` (EXPEED FR peripherals), which uses identical offsets for the serial port, external interrupts, ICRs, reload timers and clock dividers.

## 1. The image

### 128 bytes were still encrypted

- `tools/kx_fw.py` decrypts the second section (file 0xA00000) from +0x100. But +0x80…+0xFF of that section is encrypted with the same key: the same `_mangle()` with `start = 0x80` turns it into normal FR code (`8F E0 17 81 0F 01 8B 49 9B 3A 40 00 …` = `stm1; st rp,@-r15; enter 4; mov r4,r9; ldi:20 0x34000,r10…`). **[C]**
  - That block is a real function at `0x80080`, called from `0x8025A` (`ldi r4,9; call 0x80080`).
  - The K-r 1.15 image (`fw/kr115_dec.bin`) has the same flaw at the same offset.
  - In the main section, +0x80…+0xFF is plaintext (model strings), so +0x100 is correct there.
- **With that block decrypted, the big-endian u32 word sum of the whole 512 KB body image is 0.** This is the same zero-sum rule as the main section, so the "unknown checksum" in `kx_fw.py`'s docstring is solved. **[C]**
  - The word at +0x7C (`0x1016A640`, plaintext) is probably the balancing word. **[L]**
- Fix: in `kx_fw.py` `transform()`, change `_mangle(buf, MAIN_END, 0x100, 0x80000 - 0x100)` to `_mangle(buf, MAIN_END, 0x80, 0x80000 - 0x80)`. The round trip stays byte-identical. **Applied 2026-11-05:** `fw/kx103_dec.bin`, `kr115_dec.bin` and both `*_bodycpu.bin` were regenerated with the fixed tool; both checksums verify, and `./kx fw` still rebuilds the Pentax release byte-identical.
- I worked on a corrected copy. To recreate it:

  ```
  python3 -c "import importlib.util as u;s=u.spec_from_file_location('k','tools/kx_fw.py');k=u.module_from_spec(s);s.loader.exec_module(k);d=bytearray(open('fw/kx103_dec.bin','rb').read());k._mangle(d,0xA00000,0x80,0x80);open('fw/kx103_bodycpu_fixed.bin','wb').write(d[0xA00000:])"
  ```

### Header (file +0x00…+0x7F, address 0x80000)

| Offset | Content |
|---|---|
| +0x00 | `"PENTAX K-x"`, `"Copyright (C) HOYA CORPORATION"`, `"PENTAX K-x"` |
| +0x60 | `000001EC 00012DFE 00000001 00000000 01EC01EC A55A5AA5` |
| +0x78 | `FFFFFFFF 1016A640` (checksum balance word [L]) |

- `0x12DFE` = 77310 is Pentax's K-x model ID: the EXIF PentaxModelID, and the same value in the DSP resource trailer `0001 2DFE 0103 1510 01EC01EC A55A5AA5`. **[L]**
- `00000001` is probably the section kind (body CPU). `01EC01EC A55A5AA5` is the generic block marker. **[L]**
- **Code starts at 0x80080, right after the header.** There is no compression. **[C]**

### Flash layout (0x80000–0xFFFFF)

| Range | Content |
|---|---|
| `0x80080–0x8AB30` | Code: power/mode state machine (0x80xxx), sub-IC bus, peripheral drivers |
| `0x8AB32–0x8CA7A` | Generated **port-bit accessor library**: about 530 tiny functions of the form get/set PDRn.b, DDRn.b, PFRn.b, 0x42n.b. The scratchpad `portlib.json` names all of them |
| `0x8CFDC` | Reset entry: SP = 0x3FFFC; clear .bss 0x34000+0xC000; copy .data `0xFCAB4→0x3F338` (0x1AC); copy **RAM code** `0xFC000→0x3E000` (0xA52) and `0xFCA54→0x3EA54` (0x60), probably flash programming; call `main` = `0xCC33A` |
| `0x8D0B4–0xD97F0` | Rest of the code |
| `0xCD0AC–0xCD35C` | Interrupt handlers (see §2) |
| `0xE0000–0xEBAC0` | Constant data: peripheral descriptor tables (§2), CPUCOM tables (§3), AE tables, … |
| `0xF8000–0xF80C0` | Small table of `{id, offset, length}` records. Probably an adjustment-data directory [G] |
| `0xFC000–0xFCC60` | Load images for RAM code and .data |
| `0xFFBF0` | `01EC01EC A55A5AA5` followed by the **body firmware version `01 03 15 10 49 81 22`** (the 4E payload) |
| `0xFFC00–0xFFFFF` | Vector table; TBR = 0xFFC00, the FR reset default |

- **RAM:** 0x34000–0x3FFFF. Main state block `S` = 0x34014. CPUCOM buffers are at 0x342C0–0x344A4 (§3). RAM code is at 0x3E000. SP top is 0x3FFFC.
- **There is no RTOS.** The code is one main loop plus interrupt handlers. Delays are calibrated busy loops: `0xCA198` (about µs) and `0xCA31C(ms)`. Their loop count depends on the clock mode `(0x511 & 3) == 2`, so the CPU runs a slow clock in standby and a fast one when the camera is on. **[L]**

## 2. Memory / I/O map

All I/O is in 0x000–0xFFF, as on other FR MCUs. Most drivers do not use literal addresses. Instead, `get_desc(n)` returns a ROM descriptor whose fields point at the registers. These are the descriptor tables:

| Unit | Registers | Descriptor (accessor) | Channels / use | Name | Conf. |
|---|---|---|---|---|---|
| **I/O ports** | PDRn = `0x000+n`, DDRn = `0x400+n`, PFRn = `0x4A0+n`, extra `0x420+n` (only some ports) | `0xE0D9C` (`0x8728C(port)`; 16 B: DDR, PFR, PDR, 0x42n) | Ports 0x00–0x14 (P00–P20) | 0x42n is a pull-up enable or second function register: the key scan sets it before reading. Its exact role is [G] | [C] layout |
| Port-like extras | `0x480–0x483`, `0x048–0x066` | entries 21–25 of the same table | | Overlaps the reload timer and serial ch0 addresses, so these are not plain ports | ? |
| **Serial (MFS-style, 12 ch)** | ch0–7: `0x60, 0x68, 0x74, 0x80, 0x8C, 0x98, 0xA4, 0xB0` {SCR +0, SMR +1, SSR +2, ESCR +3, RDR/TDR +4 (16-bit), BGR +6}; ch8–11: `0xD0, 0xE0, 0xF0, 0x100`, which add FCR1/FCR0 at +0xC/+0xD | `0xE06B8` (`0x84A76(ch)`) | **ch11 (0x100) = CPUCOM**; ch2 (0x74) has 69 uses (lens or AF sensor link [G]); ch0 (0x60) has 2 uses | Fujitsu multi-function serial. Layout is identical to Nikon `ExpeedIoListener` SCR0 = 0x60 … FCR0 = 0x6D | [C] layout |
| **External interrupts** | EIRR/ENIR/ELVR: INT0–7 at `0x40/0x41/0x42`, INT8–15 at `0x110–0x112`, INT16–23 at `0x114–0x116`, INT24–31 at `0x118–0x11A` | `0xE0B04` (`0x86D04(ch)`); 0x86D0E enable, 0x86DB2 clear, 0x86DE0 flag, 0x86E1A ELVR | Used: 0, 1, 4, 5, **9 (DSP REQ)**, 11, 13, 16, 17, **21**, 24–29 | Standard FR external interrupt unit. Nikon EIRR0 = 0x40 matches; the Nikon second bank is at 0xF0, so that part differs | [C] |
| **ICR00–ICR47** | `0x440–0x46F` | `0xE0CB8` (index 0x2D+) | | Standard FR interrupt-level registers (Nikon ICR00 = 0x440) | [C] |
| Per-source config bytes | `0x4B8–0x4DB` | `0xE0C04` (`0x86EBA(idx)`); `0x86EC4` writes them | CPUCOM init writes `0x0A` to idx 0x11 = `0x4C9` and 0 to idx 0x1D = `0x4D5` | Possibly interrupt or DMA request routing, or input noise filters [G] | ? |
| DMA-like | `0x200–0x26C`, `0x380–0x3FC` | `0xE0C8C`, `0xE11AC` | | [G] | ? |
| **Reload timers** | `0x48/0x4A/0x4E`, `0x50/0x52/0x56`, `0x58/0x5A/0x5E` | port-table tail | | TMRLR / TMR / TMCSR ×3, the same as Nikon `REGISTER_TMRLRA0` = 0x48 | [L] |
| DICR, clock dividers | `0x44`; `0x488–0x48B`; `0x180–0x185`, `0x4F0` | `0xE0718` | | Delay interrupt; DIVR0–2 (Nikon 0x488–0x48A) | [L] |
| **16-bit timers ("base timers", 16 ch)** | ch0–3: `0x140/0x150/0x160/0x170`; ch4–15: `0xF40…0xFF0`, step 0x10. Fields: +0 control (16-bit), +2/+3 control, +5 status (bit 0 = expired), +8 reload | `0xE0180` (`0x83C94(ch)`) | All 16 are used. **ch6 (0xF60) = CPUCOM handshake timeout**; ch7 → vector 51; ch0xB → vector 53 | Multi-function timer, used as reload timers. Exact type unknown [G] | [C] layout |
| Capture/compare (8 ch) | data `0x234+4k`, ctrl `0x244/0x246/0x258/0x25A`; `0x20C+4k`, ctrl `0x21D/0x21F/0x231/0x233` | `0xE0458` (`0x846B6(ch)`) | ch0/1 → vector 45, ch5–7 → vector 38 | Input capture plus output compare, probably motor or encoder timing [G] | ? |
| PPG-like (8 ch) | `0xC00+0x10k` (+0, +4, +6, +8, +0xC); shared `0xDF6–0xDF8` | `0xE073C` (`0x85EDA`) | ch0, ch2 | PPG or PWM, for motor drive [G] | ? |
| Small timers or counters (4 ch) | `0x1C0/0x1D0/0x1E0/0x1F0` {+2, +0, +7, +4} | `0xE1160` (`0x894E2`) | ch1, ch3 | [G] | ? |
| 32-bit blocks | `0x600–0x6CC` (4×4) | `0xE08C4` (`0x867F2`) | | 32-bit timers or counters [G] | ? |
| **A/D converter** (2 units) | unit 0 `0x120–0x13A`, unit 1 `0x190–0x1AA`; channel enable bits through `0x83538/0x8354E` (`0xE0000` bit table) | `0xE0100` (`0x8358A(unit)`) | unit 0: **battery = channel 0x13** (P0A.3 set as analogue input), plus channels 0x1B–0x1F enabled at start-up (metering and temperature [G]); unit 1: 2 uses | | [L] |
| Clock control | `0x510–0x516`. `0x511 & 3` = clock mode; 2 = fast | `0xE0440` (`0x842A4`) | vector 41 | Clock supervisor or oscillator control [G] | [L] |
| Watch counter | `0x518` (6-bit), `0x519` (6-bit), `0x51A` control: bit 7 run, bit 1 IE, bit 0 IRQ flag, bits 3:2 mode | `0xE11A0` (`0x8988C`) | vector 41. CPUCOM masks its IRQ (bit 1) during a frame | Seconds/minutes watch timer. Probably the auto-power-off and wake timer [G] | [L] |

### Vectors (non-default)

Vector n is at `0xFFC00 + 0x3FC − 4n`. Every other vector points at `0xCD35C` (`reti`).

| Vec | Handler | Sources it checks |
|---|---|---|
| 17 | `0xCD1A2` | INT9 → `0xA657C` (**CPUCOM, DSP REQ edge**), INT13 → `0xC2AF8`, INT11 → `0xA65D4` (P03.3 sample capture into 0x36000, about 3 K samples; gyro/SR? [G]) |
| 18 | `0xCD200` | INT16/17 → `0xCBF9A(n)`, INT21 → `0xA66C2` (only clears the flag) |
| 19 | `0xCD262` | INT24–27 → `0xCBF9A(n)` |
| 38 | `0xCD108` | capture ch5 → `0xC40F6`, ch6, ch7 → `0xC4222` |
| 41 | `0xCD2E0` | clock unit 0x510, watch counter 0x518 → `0x82696` |
| 45 | `0xCD15C` | capture ch0 → `0xC29D6`, ch1 → `0xC2A5A` |
| 51 | `0xCD0AC` | timer ch7 → `0xD6572` |
| 53 | `0xCD0DA` | timer ch0xB → `0x8A7C6` |

So on this part, vectors 16/17/18/19 are the INT0–7/8–15/16–23/24–31 groups. **[L]**

### The sub-IC on port 17 (switches and power)

- Port 0x11 (P17) is a **4-bit bus to an external companion chip**:
  - `0x89A58(reg)` reads register `reg` (0…4), one nibble at a time, with strobes on P17.4 and above, into `0x34000+reg`.
  - `0x89C4E(reg,val)` and `0x89DA8(reg,val)` write registers. Start-up writes values such as reg 0xD = 0x289, reg 0x1D = 0x2C0, reg 6 = 0x0F/0x50, reg 8 = 0xD4/0xFF.
  - The interface is used about 60 times. **[C]** for the mechanism.
- The chip holds most of the buttons and the mode dial, and probably power control. Which Pentax/Mitsumi ASIC it is: [G].

### DSP power-up sequence (`0x8D4BE`) [C]

P0E.0 = 1, 2 ms, P0F.6 = 1, 2 ms, P0E.1 = 1, sub-IC read, P05.4 = 1, 1 ms, P0E.3 = 1, about 800 µs, P0E.6 = 1, 10 ms, **P00.5 = 1 (DSP reset release [L])**, 40 ms. It then sets `S+0x7C` bit 0, the "DSP powered" flag that gates every send.

## 3. The CPUCOM driver

### Electrical

- **Serial: MFS ch11 at 0x100, CSIO *master*.** [C]
  - Set-up is `0xA6DAE`: SMR = (SMR & 0x1F) | 0x40, giving MD = CSIO; SCINV = 0; BDS = 0, i.e. LSB first [L]; SCKE = 1; SOE = 1.
  - SCR: MS = 0 (master), RXE = TXE = 1. ESCR: 8-bit. SSR.REC is cleared. BGR = 0x0E.
  - Pins: PFR05 |= 0x50 during a frame and is restored to &0x8F afterwards. **SCK/SOT = P05.4/P05.6 and SIN = P05.5** [L].
  - The DSP is the CSIO slave, which matches its serial port 2 being in slave mode.
- **P04.1 = CPU→DSP strobe**, an output (`0x8B46E`). This is the DSP's "CPU ACK" (GPIO 0x5A7 bit 2) and, by its rising edge, DSP INT2. [C] for the CPU side; [L] that one net drives both DSP inputs.
- **P03.1 = DSP→CPU REQ**, an input (`0x8B23C`), also **INT9**, set to rising edge (ELVR value 2). [C]
- Pin initialisation is `0x8DC5E`: P04.3 = 0, P04.1 = 0, DDR04.1 = 1, PFR04.1 = 0, DDR03.1 = 0, INT9 off; P05.4/5/6 left as GPIO between frames.
- **Timeout:** timer ch6 (0xF60), reload `0xB71A`, flag `0xF65` bit 0. The tick rate is unknown; tens of ms [G].
- While it waits for the DSP, the driver keeps running the mechanical sequencer (`S+0xA1` = 1–3 → `0xC4262`, 4 → `0xB8030`). [C]

### Per-byte handshake (CPU view, `0xA6F8A` / `0xA7000`)

1. P04.1 ← 1.
2. Wait until P03.1 = 1, or time out (error 2).
3. Write TDR. As master, this clocks the byte.
4. P04.1 ← 0.
5. Wait for SSR.RDRF (0x102 bit 2), then clear the INT9 flag.
6. Read RDR.
7. Wait until P03.1 = 0, or time out (error 3).

From the DSP side: the DSP loads its byte and raises REQ; the CPU clocks it and drops ACK; the DSP drops REQ; the CPU raises ACK for the next byte. That is exactly the 4-phase sequence the simulator models. **[C]**

### Who starts a frame

- **CPU-initiated** (every 0x4x message): `cpucom_send(cmd)` = `0xA6B54` → `0xA6CCA`.
  - It masks INT9 and the watch IRQ, sets `0x342D5` bit 1, and raises P04.1. That rising edge is the INT2 attention.
  - It then waits for the DSP to start clocking. The DSP answers with its own command byte, normally `00` ("receive").
  - Each send blocks. In normal link mode (`0x3F338 == 0`) a timeout **drops the message without retrying**.
- **DSP-initiated:** the DSP raises REQ while P04.1 is low → INT9 → `0xA657C`. If P03.1 is high, it calls `cpucom_send(0)`.
  - **So the body's reply to a DSP command (01, 04, 05, …) is `cmd 00, size 00`, with zero data bytes for the DSP's length.** [C]
  - The CPU never puts a 0x4x message into the DSP's 01 frame. Our `on 01: 40 …` is a shortcut the DSP happens to accept.

### Frame engine

`0xA6CCA` and `0xA6D58` (with a caller-supplied size):

1. `0xA6DAE`: configure the SIO.
2. `0xA728A(0xB71A)`: arm the timeout.
3. `0xA6F8A`: byte 0. Sends the TX cmd from `0x342D4` and stores the RX cmd at `0x342CE`.
4. `0xA70A0`: byte 1. TX size = `size_table[txcmd]` (`0xA7138`), or 1 if the RX cmd is `0xEF`. The RX size goes to `0x342C4`; the count `0x342C0` = max of the two.
5. `0xA71B0`, data phase:
   - call the **TX builder** `0xE5184[txcmd]`, which fills the TX buffer `0x343E4`;
   - exchange count bytes: send `TX[i]` or 0, store `RX[i]` into `0x34324` while i < RX size;
   - call the **RX handler** `0xE5584[rxcmd]`.
6. Restore the pins (`0xA6E84`), wait for REQ low, stop the timer.

Error codes are in `0x342CD`: 1 = no RDRF, 2 = REQ never rose, 3 = REQ never fell.

Variable-size TX commands (`0xA7138`): 0x60 → n+6, 0x62 → 2n+4, 0x67 → n+4, where n = `[0x342E0]` (u16).

### Tables [C]

**TX size table, `0xE4F84 + cmd`**, as bytes:

| Range | Sizes |
|---|---|
| 07/08/0B/0C | 1 / 2 / 1 / 1 |
| **40–5D** | `06 0A 13 18 13 0E 11 07 43 17 10 10 10 10 07 20 0E 20 00 03 20 00 04 05 03 04 06 08 04 08` |
| 7B | 2 |
| 92 | 1 |
| AB | 2 |
| C0–D9 | `19 28 01 02 09 43 17 28 01 02 02 00 02 05 00 01 0A 18 08 1C 08 02 02 00 00 3C` |
| EE/EF | 1 / 1 |
| F2–F6 | `06 06 04 04 01` |

- That is 40/6, 41/10, 42/19, 43/24, 44/19, **45/14**, 46/17, 47/7, 48/67, 49/23, 4A–4D/16, 4E/7, 4F/32, **50/14**, 51/32, **52/0**, 53/3, 54/32, **55/0**, 56/4, 57/5, 58/3, 59/4, 5A/6, 5B/8, 5C/4, 5D/8.
- These agree with the DSP's table `0x105DB9E0` except:
  - 45 and 50 do not exist on the DSP side;
  - 52 (DSP expects 4) and 55 (DSP expects 1) have size 0 here. Their builders are empty (`0xA906C` is a bare `ret`), so the body never sends their contents.

**TX builders `0xE5184[cmd]`** (default `0xC8908`):

| Cmd | Builder | Cmd | Builder | Cmd | Builder | Cmd | Builder |
|---|---|---|---|---|---|---|---|
| 40 | `A847E` | 41 | `A87BE` | 42 | `A8948` | 43 | `A8A58` |
| 44 | `A8BBA` | 45 | `A8D14` | 46 | `A8D7C` | 47 | `A8E20` |
| 48 | `A8E6A` | 49 | `A8F0E` | 4A | `A8F70` | 4B | `A8F9C` |
| 4C | `A8FC2` | 4D | `A8FE8` | 4E | `A9038` | 4F | `A5106` |
| 50 | `A8D14` (same as 45) | 51 | `A5152` | 52 | `A9062` (empty) | 53 | `A906E` |
| 54 | `A90B4` | 56 | `A90D2` | 57 | `A90F2` | 58 | `A9118` |
| 59 | `A9136` | 5A | `A91CE` | 5B | `A925C` | 5C | `A92BC` |
| 5D | `A519E` | | | | | | |

Also 07/08/0B/0C, 7B, C0/C1/C4–C7, CF, D0–D6, EE (`A94FE`) and EF (`A94A4`).

**RX handlers `0xE5584[DSP cmd]`** (default `0xA23A2` = `ret`):

| DSP cmd | Handler | What it does |
|---|---|---|
| **01** | `A23A4` | 8 status bytes → `0x34550…57`. Byte 4 bit 5 → `0x346BD` bit 7. These bytes feed many body routines; `0x34551` = DSP state (0x0B/0x0C select special AE programs) |
| **02** | `A2406` | 2 bytes → `0x34558/59`. **`0x34558` bit 5 blocks every CPU send**; bit 3 skips the sub-IC read. `0x34558` is echoed back in State byte 3 |
| **03** | `A2436` | 4 bytes → `0x3455A/5B`, `0x3455C/5D`; sets `0x345F8` bit 0 |
| **04** | `A2464` | 6 bytes (DSP version `01 03 15 10 06 00`) → `0x34560…65` |
| **05** | `A24A0` | 39-byte settings frame unpacked into the AE/AF/flash settings at `0x3456A…0x34687`. `FF` means "no change" for several bytes |
| 06 | `A28EA` | 9-byte partial settings update |
| 0A/0C/0D | `A9332`, `A9352`, `A9360` | |
| **1F** | `A29F8` | Sub-command dispatch on data[0] through table `0xE48A8` (sub 0x00–0x60). E.g. `1F 02 16 01` runs sub 0x16 = `0xA2F62` |
| 20, 21, 2F, 50 | | |
| 60/61, 67/68 | | Data blocks |
| 70, 7B–7F, 82–AB, B1–BF, C7–CF, D1–D7, E1/E2, F2–F6 | | |
| A5 | `A39F6` | u8 → `0x345E8` |
| **A6** | `A3A24` | u16 → `0x345EA`, flag `0x3460B` bit 4. This is the **AF focus-shift value**, which the body echoes in **57 AfPintShift** (s16 `0x345EA`, u8 `0x345E8`, 0, 0). The DSP's `A6 02 00 00` sets the shift to 0 |

### Follow-ups after a session [C]

After every session, `0xC7D38` dispatches on the DSP's command, using its high nibble (table `0xE68DC`):

| DSP cmd | Body follow-up |
|---|---|
| **0x40–0x5F** | **The DSP is requesting that message.** The body sends that same command straight away as a new CPU-initiated frame (`0xA6CCA(rxcmd)`; 0x50 has an extra check, `0xC7D9C`). The DSP can pull any status message this way |
| 0x60–0x68 | Data-block replies (`0xC7E04`) |
| 0x70–0xBF | Table `0xE5984` sets "pending" bits in `0x342E2…0x342F0`. For **A5/A6**, the INT9 ISR then calls `0xA66CE`, which **acknowledges with a CPU-initiated `A5 00` / `A6 00` frame** (size-table entry 0) right after the DSP's frame |
| 0xC0–0xDF | Table `0xE5AC4` |
| 0xEx, 0xF2–F6 | `0xC8038`, `0xC80BA` |

- **The DSP's `A6 02 00 00` therefore expects an `A6 00` frame back.** Our script never sends one. That may be part of the version/PC-service wait and the 5-second timeout seen in the simulator. [L]

### Send wrappers

`0xC75CC + 0xE·k` = `cpucom_send(cmd)` for 06–0D, 40, 41 (two copies: `C764A`, `C7658`), 42…5C, 70…D8, E0. `0xC7D04` sends E1, `0xC7D12` sends EF (link-mode change). The note's names `SEND_xx` refer to these.

### Gates on every send [C]

- `S+0x7C` (`0x34090`) bit 0 = 1: DSP powered.
- bit 1 = 0: link inhibited.
- `0x34558` bit 5 = 0.

### Power-on message order [C]

Main = `0xCC33A`. The main loop's modes set one bit in `S+0xC` (`0x34020`), and that bit becomes the State code:

| Mode function | Bit | State code | Role |
|---|---|---|---|
| `0xCC374` | 0 | 0 | Reset init |
| `0x80414` → `0x80476` | 2 | 1 | Standby |
| `0x805CE` | 3 | 2 | Standby with DSP awake |
| `0x808EC` | 4 | 3 | Power-up |
| `0xCC462` | 5 | 4 | Start-up |
| `0x81B38` | 6 | 5 | **Camera on, main loop** |
| `0xCC5CE` | 7 | 6 | Shutdown |

Bit 1 (the `0x80414` wrapper) maps to no code.

1. **Power-up** (`0x808EC`, code 3): `0x8D400` powers the DSP (sequence in §2). Then `0x8DC5E` sets up the link pins, and **`0xA7DDC` sends `58 PowerOn, 4E Version, 45 Battery, 41 CpuSwitch, 42 Mode, 43 Ae, 56 ICcdOffset, 57 AfPintShift`**. **No State in this burst.** The same burst also runs from `0xCC4F4` and `0x8172A`.
2. **Start-up** (`0xCC462`, code 4): `0xA7E34` sends **`40 State` (code 4), 41, 42, 43**, then optionally 08 / 0B / 72 / 45 / 47 / 56 / 57 / 51 depending on flags. If the DSP was off, it powers it and sends the step-1 burst plus **`48 Lens`** (`0xA8308`). Then another 41 (`0xCC53C`).
3. **Main loop** (`0x81B38`, code 5): from then on, State/41/42/43/… are re-sent on events by the sequences at `0xA7F0A` (40 41 42 43 46 47 53 5B …), `0xA7FF6` (40 41 42 [46 47 59 5B 08 0B 72 45] 43/4A) and `0xA80D8` (40 4B 4C 44 48 53 59 5B 41 4D 4F 54 51 49). Examples:
   - a 41 on key or dial changes;
   - a 40 whenever `0x341D3` bit 7 (exposure-sequence flag) changes (`0xA1E6E` / `0xA1EBE`);
   - 0x70 at power-off (`0x8D95C`).

## 4. Message contents (body side)

The send buffer is `0x343E4`. Fields are listed as body RAM sources.

### 40 State (6 B), builder `0xA8488`

| Byte | Bits | Source | Meaning |
|---|---|---|---|
| 0 | 3:0 | Mode bits of `0x34020`, first match in order bit 0 → 0, bit 2 → 1, bit 3 → 2, bit 4 → 3, bit 5 → 4, bit 6 → 5, bit 7 → 6 (otherwise unchanged). Overrides: `0x34627 == 2 && 0x34023.0` → 0xD; `0x34021.4` → 0xE; `0x34209.7` → 7; `0x34024.4` → 8 | **State code** [C mapping]. **5 = camera on (main loop)**, 4 = start-up, 3 = power-up, 6 = shutdown, 0 = reset init, 1/2 = standby. Codes 7–14 are special states (the DSP groups 7–12 as busy) |
| 0 | 4 | `0x341D3` bit 7 | Exposure/mirror sequence running [L] |
| 0 | 5 | `0x34D80` bit 6 | ? |
| 0 | 6 | 0 | |
| 0 | 7 | `0x34022` bit 0 | ? |
| 1 | 0 | `S+0x2B` bit 0 | Battery-grip or external-power related [G] |
| 1 | 1 | `0x348DE` bit 4 | |
| 1 | 2 | `0x34027.6` or `0x34028.4` | |
| 1 | 3 | `0x34026.4` | |
| 1 | 4 | `0x34025.5` | |
| 1 | 7:5 | `0x34525` bits 7:5 | |
| 2 | 2:0 | kept (cleared by `0xC7FBC`) | |
| 2 | 3 | `0x342E2.1` | |
| 2 | 4 | `0x34022.4` or `0x34021.1` | |
| 2 | 5 | `0x34092.6` | |
| 2 | 7 | `0x342E2.4` | |
| 3 | all | `0x34558` | **Echo of the DSP's 02 byte 0** |
| 4 | 0 | NOT `0x341D3` bit 7 | 1 when idle |
| 4 | 2 | `0x34029.6` | |
| 4 | 3 | `0x34029.6` or `.4` | |
| 4 | 4 | `0x34092.0` (conditional) | |
| 4 | 5 | `0x34627` ∈ {8, 9} and `0x34909` ≠ 0 | |
| 5 | | 0 | |

**Realistic values:**
- First State, sent from start-up: **`40 04 00 00 00 01 00`**.
- Camera on and idle: **`40 05 00 00 00 01 00`**, with byte 3 replaced by whatever the DSP last sent in 02 byte 0.
- **Our all-zero State says code 0 = "reset init", and it never moves to 5.** That is the likeliest reason the released boot draws nothing. The DSP code tests `== 2`, `== 13` and 7–12 (kx-cpucom-semantics), so it clearly acts on this code. [L]

### 41 CpuSwitch (10 B), builder `0xA87D4`

Key polarity: pull-ups, active low. The key scan `0xCA56A` turns pull-ups on (`0x42n`), sets DDR to input, waits 3×20 µs and reads whole ports. **[C]**

| Byte | Bits | Source | Released / idle value |
|---|---|---|---|
| 0 | 6:0 | **PDR08** (`S+0x2C`). b0.0 SW-S = P08.0, b0.1 SW-R = P08.1, b0.2 = **P08.2 = main power switch** (the power-on path needs it = 1 = ON [C]), b0.3 CARD = P08.3 (a 0 at wake gives wake source 1), b0.4 = P08.4, b0.5 AF/AE-L = P08.5, b0.6 = P08.6 (the DSP overwrites it with OK) | |
| 0 | 7 | P06.7 (`S+0x34` bit 7) | |
| 0 | all | | **FF** |
| 1 | 3:0 | `S+0x3B`, cleared at every scan | |
| 1 | 4 | always 1 | |
| 1 | all | | **10** (field 9 = 1) |
| 2 | | Sub-IC reg0 (`0x34000`, bits 4/5/7 forced to 1 after reading) and P07. b2.0 4WR = reg0.2, b2.1 4WL = reg0.3, b2.2 4WD = reg0.1, b2.3 4WU = reg0.0 (on the DSP these four are overwritten by its own GPIO pad), b2.4 INFO = P07.0, b2.5 DISP/Play = P07.1, **b2.6 = always 1**, b2.7 XVAVSET = reg0.6 | **FF** |
| 3 | 4:0 | `S+0x3C` & 0x1F = **sub-IC reg1**: bit 0 MENU, bits 4:1 mode dial | **13** for P |
| 4 | 0 | `S+0x3C` bit 5 = AF/MF lever (raw value) | **01** [G for which level is AF]. Bits 7:1 are always 0 |
| 5 | 1, 2, 3, 5 | Sub-IC reg2 (`0x34002`): b5.1 FLPOP = reg2.1, b5.2 POPUP/ERASE = reg2.0, b5.3 DISPOP = reg2.3, b5.5 GREEN = P0A.5 (`S+0x33` bit 5). Other bits are 0 | **2E** |
| 6 | 6 | Sub-IC reg3 bit 6 = LIVE. Other bits are 0 | **40** |
| 7 | 0 | `0x34129` bit 0 = sub-IC reg2 bit 5 (raw, not active low). The AE adds 9 to the program index when it is set, i.e. **aperture ring off A** [L] | **0** for a DA lens or ring at A |
| 7 | 1, 2 | `0x34090` bits 2, 3 = second SW-S/SW-R (remote) sources, active low | 1, 1 |
| 7 | 7:5 | P0C.1–3 | 1 [G] |
| 7 | all | | **E6** |
| 8 | | 0 | 00 |
| 9 | | `0x340A1` = signed e-dial count | 00 |

**Realistic released frame: `41 FF 10 FF 13 01 2E 40 E6 00 00`.** Differences from our current `FF 00 FF 13 C1 FF FF FF 00 00`:
- b1 has bit 4 set;
- b4 is only bit 0;
- b5/b6 have only their defined bits;
- **b7.0 = 0.** We send 1, which tells the DSP the aperture ring is off A. kx-keys counts 17 AE/capture reads of that bit.

**Mode dial:** sub-IC reg1 bits 4:1. Index = (b3 >> 1) & 0xF: 0/1 AUTO PICT, 2 L, 3 PR, 4 MO, 5 N, 6 MC, 7 DF, 8 SC, **9 P**, 10/11 MV, 12 Tv, 13 Sv, 14 Av, 15 M. The body maps index → AE program through `0xE4514` = `FF FF 00 00 00 00 00 00 00 00 00 00 03 06 02 08`, i.e. AUTO = FF, scenes/P/movie = 0, Tv = 3, Sv = 6, Av = 2, M = 8; +9 when the ring is off A; special cases when DSP status byte 1 = 0x0B/0x0C. [C]

### 42 Mode (19 B), builder `0xA8952`

The body's AE program state, much of it echoing the DSP's 05 settings.

| Byte | Source |
|---|---|
| 0 | `0x34500` = program code from `0x34620` via jump table `0xE49E4`: 0 → 0 (or 2), 1 → 3, 2 → 5, 3 → 4, 4 → 7, 5 → 6, 6 → 0xF, 7 → 0xD, 8 → 8/9, 9–16 → 0xA, 17 → 0xB/0xC, FF → 1. The resulting Mode code is **0 for P**, 4 Tv, 5 Av, 0xF Sv, 8/9 M, 1 AUTO PICT |
| 1 | `0x34501` (low 5 bits = `0x34624` sub-mode) |
| 2–5 | `0x34502…05` |
| 6 | `0x34666` |
| 7 | `0x34506` |
| 8 | `0x34632` |
| 9, 10 | `0x34507`, `0x34508` |
| 11 | 0 |
| 12, 13 | `0x3450B`, `0x3450C` |
| 14–16 | `0x34660`, `0x34663`, `0x3466C` |
| 17, 18 | `0x3450E`, `0x3450D` |

Bytes 6, 8 and 14–16 are copies of DSP settings. At power-on, with the dial on P and before any 05 frame, **all zeros is realistic**.

### 4E Version (7 B), builder `0xA9038`

Copies `0xFFBF8`: **`01 03 15 10 49 81 22`** [C]. `01 03` = 1.03. `15 10` is also in the DSP resource trailer. `49 81 22` is unknown (build ID or checksum [G]).

### 58 PowerOn (3 B), builder `0xA9118`

| Byte | Source | Meaning |
|---|---|---|
| 0 | `S+0x91` (`0x340A5`) | Low nibble = previous off/on cause. 0 at cold start; 1 is set (`0x8075C`) when the camera went to standby with the DSP alive; 4 = auto-power-off path (`0x82C12`). Bit 4/5 flags are cleared at wake (`0x81480`) [L] |
| 1 | `S+0x9D` (`0x340B1`) | **Wake source:** FF = cold reset (`0xCC42A`), 0 = main switch (`0x80778`, `0x80F5E`), 1 = P08.3 (CARD) low, 2 = `S+0x7C` bit 6 or `S+0x1A` bit 4 (USB or external event [G]), 3 = P07.1 (DISP/Play) held, 5 = P07.0 (INFO) held [C values; names L/G] |
| 2 | | 0 |

**Realistic: `58 00 00 00`** for a battery-in, main-switch-on start.

### 5C CameraSpec (4 B), builder `0xA92BC`

The constant **`00 10 00 00`** [C]. No code calls the 5C send wrapper directly, so the body sends it only when the DSP requests 0x5C (see §3, follow-ups). 5A LensCpu and 52 are the same: request only.

### 45 Battery check (14 B; also sent as 50), builder `0xA8D14`

This is the DSP's "BATT INFO" layout (`0x105DB778`); it simply has no entry in the DSP's 0x40–0x5D table.

| Byte | Source |
|---|---|
| 0 | `0x3426F << 4 | 2`. So KIND (low nibble) is always 2; the high nibble is a state from `0xB1760` |
| 1 | `0x34084 << 4 | (0x34085 & 0xF)` = body / grip level |
| 2–13 | u16 `0x340C4`, `0x340C0`, `0x340C6`, `0x340C2`, `0x34250`, `0x34258` = no-load/load A/D pairs |

- The A/D values come from unit 0 channel 0x13. P04.7 / P04.5 / P03.5 switch the test load (`0xB1910`).
- The battery *type* comes from the DSP: `0x34553` (01 byte 3) bits 7:6 → `S+0x6D` = 0–3; 4 if `S+0x10` bit 7.
- Realistic: `45 02 00 <u16 x6>`, with level 0 [G = full] and A/D counts of a few hundred. The scale is unknown.

### 43 Ae (24 B) and others

- **43 Ae** (`0xA8A58`) is not decoded on the body side. Zeros or the earlier guess are fine.
- 53 Temperature: `[bd458(), (s8)0x34730, bd474()]`.
- 54 Bvad: 16 × u16 from `0x3561A`.
- 56 ICcdOffset: u16 `0xBAA5C()`, u16 `0xBD490()`.
- 57 AfPintShift: s16 `0x345EA` (set by DSP A6), u8 `0x345E8` (set by A5), 0, 0.
- 48 Lens (67 B, `0xA8E6A`) and 49 Strobe (23 B) are not decoded here.

## 5. Inputs summary

| Item | Detail |
|---|---|
| Direct switch ports (active low, pull-ups) | **P08** (shutter half/full, main switch, card cover, AF/AE-L), **P06.7**, **P07.0/1** (INFO, DISP), **P0A.5** (GREEN), **P0C.1–3**. Read by `0xCA56A` |
| Sub-IC registers over P17 (`0x8A2A0`) | reg0 = 4-way + Av; **reg1 = MENU + mode dial + AF/MF**; reg2 = flash pop-up/delete/DISPOP + aperture-ring A switch (bit 5); reg3 = LV |
| Mode dial | sub-IC reg1 bits 4:1, raw code as in `kx-keys.md` (0x12 = P) |
| Battery | A/D unit 0 channel 0x13 with switched load (P04.7); type comes from the DSP |
| Other A/D channels | 0x1B–0x1F, enabled at start-up (`0x80100`): metering sensor / temperature [G] |

## 6. Emulation assessment

### What carries over from the Nikon emulator

- **The FR core has no fixed memory map.**
  - `FrEmulator`, `FrCPUState` and `DebuggableMemory` take any layout. Our harness already loads at 0x10000000.
  - A second `Platform` with its own memory and `FrCPUState(0x8CFDC)` can be added to the same `MasterClock` (`clock.add(emu2, …)`). That is how Nikon runs FR + TX side by side.
  - The emulator package has no static state. `KxBoot`'s static fields (`step`, `cpu`, `bodyCpu`) would need to become per-instance.
- **The peripherals are the same Fujitsu family as EXPEED's FR side.**
  - `ExpeedIoListener` already decodes EIRR0/ENIR0/ELVR0 = 0x40–0x42, DICR = 0x44, reload timers at 0x48/0x50/0x58, MFS serial ch0 at 0x60…0x6F, DIVR at 0x488, and ICR at 0x440. These are exactly the body CPU's addresses. `FrInterruptController`, `FrReloadTimer`, `FrSerialInterface` and `FrIoPort` can be reused.
  - Missing:
    - external interrupt banks at 0x110/0x114/0x118 (Nikon has a second bank at 0xF0, and only 16 channels);
    - serial ch1–11 at the K-x addresses, ch11 in CSIO **master** mode;
    - 21 ports with the 0x4A0/0x42n registers;
    - the 16 "base timer" channels;
    - A/D;
    - the 0x510/0x518 clock/watch units.

### Minimum to boot and talk to the DSP model

1. **Memory:** flash 0x80000–0xFFFFF (the fixed image), RAM 0x30000–0x3FFFF, and an I/O page with a lenient default (unknown registers act as RAM). Reset PC is `0x8CFDC`, TBR `0xFFC00`.
2. **Clock mode:** `0x511` reads 2, so the delay loops use fast-mode counts. The delays are pure instruction counting, so no timer is needed for them.
3. **Ports:** PDR/DDR/PFR/0x42n for P00–P20, with an input model:
   - P08 = `0xFF` (switch on);
   - P06/P07/P0A/P0C idle high;
   - **P03.1 = DSP REQ**; P04.1 → DSP ACK/INT2.
4. **Sub-IC model on P17:** a 4-bit bus state machine. Read regs 0–4 return key bytes: reg0 = FF, reg1 = 0x13 | 0x20 (AF), reg2 = FF with bit 5 = 0, reg3 = FF. Writes are logged. This is the most bespoke piece: a few hundred lines once the strobe protocol is traced (`0x89A58` / `0x8A076` / `0x8A01E` / `0x8A19E`).
5. **External interrupts** INT0–31: at least INT9 with rising edge, ENIR/EIRR, and vector 17.
6. **MFS ch11 CSIO master:** a TDR write completes immediately, sets RDRF, and exchanges a byte with the DSP model's CSIO slave. Bridge it to `BodyCpu`'s pin model. Timing can be instant, because both sides handshake.
7. **Timer ch6 (0xF60)** for the timeout. It can stay unexpired.
8. Stubs:
   - A/D always "done", returning plausible battery counts;
   - the watch counter;
   - the capture/compare, PPG and base timers that mechanical sequences poll. The shutter, mirror, AF motor and lens link (serial ch2) will block exposures but probably not boot.

### Effort

- Getting to "the body boots and sends the real power-on burst" is roughly **1–2 weeks** of the same kind of iteration as the DSP side:
  - the core and the interrupt, timer and port models already exist;
  - the sub-IC and the CSIO bridge are the real work;
  - expect a long tail of busy-waits on mechanical hardware.
- Full fidelity (mirror, shutter, AF, lens communication, flash) is open-ended.
- **Cheaper path, recommended first:** keep the scripted body. With the values above it is close to what the real CPU sends, and the remaining unknowns are mostly AE and lens data that the DSP only stores.

## 7. Corrected start-up script for `sim/cpu-msgs.txt`

Order and contents follow §3–4. Starred values are guesses.

```
# --- power-up burst, 0xA7DDC (body mode code 3); no State in it ---
58 00 00 00                           # PowerOn: prev-off cause 0, wake source 0 = main switch, pad
4E 01 03 15 10 49 81 22               # Version: body fw 1.03 (ROM 0xFFBF8)
#45 02 00 00 00 00 00 00 00 00 00 00 00 00 00  # Battery (14 B). The DSP table has no 45; leave out unless needed
41 FF 10 FF 13 01 2E 40 E6 00 00      # CpuSwitch: all released, main switch on, dial P (13), AF*, ring at A (b7.0 = 0)
42 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00   # Mode: program code 0 = P
43 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00   # Ae: not decoded
56 00 00 00 00                        # ICcdOffset*
57 00 00 00 00 00                     # AfPintShift: shift 0
# --- start-up, 0xA7E34 (mode code 4) ---
40 04 00 00 00 01 00                  # State: code 4 start-up, idle (byte 4 bit 0)
41 FF 10 FF 13 01 2E 40 E6 00 00
42 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00
43 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00
# --- main loop (mode code 5) ---
40 05 00 00 00 01 00                  # State: code 5 = camera on
after 5C: 5C 00 10 00 00              # CameraSpec: constant, sent only when the DSP requests it (no other caller of the 5C wrapper)
after A6: A6                          # body acknowledges the DSP's A6 with an empty A6 frame
# The real body answers DSP-initiated frames (01, 04, 05, ...) with "00 00".
# Keep this shortcut only if the queued State is not delivered in time:
#on 01: 40 05 00 00 00 01 00
```

## Open items

- Exact semantics of State byte 1/2 flags and of PowerOn byte 0. These need the standby state machine traced further (`0x80414…0x81670`).
- Ae (43), Lens (48) and Strobe (49) builders, field by field.
- The sub-IC: chip identity, strobe protocol, write registers. 0x89DA8 regs 0x0D/0x15/0x16/0x1D are probably power rails or backlight.
- Base-timer clock, and so the real CPUCOM timeout.
- Whether the DSP handles 45/50 (battery) through some other path.

## Addresses quick reference

| What | Address |
|---|---|
| Reset | `0x8CFDC` |
| main | `0xCC33A` |
| System state block S | `0x34014` |
| Mode bits (`S+0xC`) | `0x34020` |
| Link/DSP flags (`S+0x7C`) | `0x34090` |
| CPUCOM send | `0xA6B54` |
| Frame engine | `0xA6CCA` / `0xA6D58` |
| Byte 0 / byte 1 / data phase | `0xA6F8A` / `0xA70A0` / `0xA71B0` |
| Handshake waits | `0xA730C` (REQ high) / `0xA7394` (REQ low) / `0xA7422` (RDRF) |
| SIO on/off | `0xA6DAE` / `0xA6E84` |
| INT9 ISR | `0xA657C` |
| Pin init | `0x8DC5E` |
| Size table | `0xE4F84` |
| TX builders | `0xE5184` |
| RX handlers | `0xE5584` |
| Send wrappers | `0xC75CC…` |
| Power-on burst | `0xA7DDC` |
| Start-up set | `0xA7E34` |
| DSP power-up | `0x8D4BE` |
| Key scan | `0xCA56A` |
| Sub-IC read | `0x89A58` / `0x8A2A0` |
| Battery | `0x8D558`, `0xB1910`, `0xB1A26` |
| Dial → program | `0x9B2A0` + table `0xE4514` |
