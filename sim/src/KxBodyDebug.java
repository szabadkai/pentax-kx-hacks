import java.io.File;
import java.nio.file.Files;

/**
 * Body-CPU side of the DSP's debug data transfers (agent "debugmode", 2026-11-06), for the scripted body CPU.
 * Used by the Development Menu items CPU ADJ DAT CAMERA=>SD and CPU ROM DAT CAMERA=>SD and by their MODSET
 * keywords (CPU_ADJ_DAT_READ, CPU_ROM_STORE, ...). Protocol, from the DSP side of fw 1.03 and checked by running it:
 *
 *  - 80 00 (0x10386F88) opens and 81 00 (0x10386FAC) closes the transfer. Each waits (0x10387D14) for a
 *    CPU-initiated acknowledgement frame with the same command and no data (table 0x105DD7C2: 80 00 / 81 00) [C].
 *  - F3 01 SEL (0x10386934; cmd/len pair F3 01 at 0x105DD650) asks where the body's adjustment block is. The answer
 *    is clocked back IN THE SAME FRAME: the body's length byte (6) makes the DSP clock 8 bytes, and the DSP then reads
 *    address (u32 BE) and length (u16 BE) from data bytes 0-5 (0x10386A46) [C: with this answer the DSP goes on to
 *    read, with a later CPU-initiated F3 frame it gives up after ~10k steps and writes an empty KB492CPU.ADJ].
 *    CPU ADJ (0x104D0C1A) requires length == 0x4000 (0x104D0C9E). The body's handler (0xC8432) answers *(0x342DC)
 *    and a length from 0xC90DC when 0x342D7 == 3, else 0/0 [C code]; the real address is not traced. Default here:
 *    0x000F8000 / 0x4000, the 16 KB body-flash sector with the {id, offset, length} directory at 0xF8000 and the
 *    per-unit adjustment block 0xFB000-0xFB1FF [G].
 *  - 60 06 ADDR(4 BE) LEN(2 BE) (0x10385B52; pair 60 06 at 0x105DD63C) reads body memory in pieces of 0x40 bytes.
 *    Also in-frame: the body answers 60, length 0x46, the 6 header bytes, then the 0x40 data bytes; the DSP takes
 *    the data from data index 6 on (0x105DD63D = 6) [C: KB492CPU.BIN = the body image byte for byte].
 *    CPU ROM (0x104D09DA) reads 0x20 x 0x4000 bytes from 0x80000, the whole 512 KB body flash.
 *
 * Contents: the body image -DbodyRom (default ~/pentax-kx-hacks/fw/kx103_bodycpu.bin, 512 KB at 0x80000) with the adjustment
 * block replaced by -DbodyAdj=FILE (at 0xFB000, as in KxBodyIo) if given; outside the image FF.
 * -DbodyDebug=false: off. -DbodyDbgAdjAddr / -DbodyDbgAdjLen change the F3 answer.
 */
public class KxBodyDebug {
    static final int ROM_BASE = 0x80000;
    static byte[] rom = new byte[0];
    static int reads, bytes, mode;          // mode = DSP command of the frame being answered (0 = not ours)
    static final int[] hdr = new int[6];
    static int adjAddr, adjLen;

    static int romByte(int a) { int o = a - ROM_BASE; return o >= 0 && o < rom.length ? rom[o] & 0xFF : 0xFF; }

    static void install(KxDevices.BodyCpu body) {
        if ("false".equals(System.getProperty("bodyDebug")) || KxBodyCpuEmu.ON) return;
        try {
            File f = new File(System.getProperty("bodyRom", System.getProperty("user.home") + "/xpan/fw/kx103_bodycpu.bin"));
            if (f.exists()) rom = Files.readAllBytes(f.toPath());
            String adj = System.getProperty("bodyAdj");
            if (adj != null && rom.length >= 0x7B200) {
                byte[] a = Files.readAllBytes(new File(adj).toPath());
                System.arraycopy(a, 0, rom, 0xFB000 - ROM_BASE, Math.min(a.length, 0x200));
            }
        } catch (Exception e) { System.out.println("BODYDBG cannot load body image: " + e); }
        adjAddr = Integer.decode(System.getProperty("bodyDbgAdjAddr", "0x000F8000"));
        adjLen = Integer.decode(System.getProperty("bodyDbgAdjLen", "0x4000"));
        body.inFrame = (i, out) -> {
            if (i == 0) {
                mode = 0;
                if (out == 0x60 || out == 0xF3) { mode = out; body.cur = null; }   // the answer has priority over queued
                                                                                // CPU messages (a 41 piggybacked here broke the transfer)
                if (out == 0x80 || out == 0x81) System.out.printf("BODYDBG step=%d transfer %s%n", KxBoot.step, out == 0x80 ? "open (80)" : "close (81)");
                return mode != 0 ? mode : -1;
            }
            if (mode == 0xF3) {
                if (i == 1) return 6;
                if (i == 2) System.out.printf("BODYDBG step=%d F3 (adjustment block?) -> %08X len %X%n", KxBoot.step, adjAddr, adjLen);
                int[] r = {adjAddr >>> 24, adjAddr >>> 16 & 0xFF, adjAddr >>> 8 & 0xFF, adjAddr & 0xFF, adjLen >>> 8, adjLen & 0xFF};
                return i - 2 < 6 ? r[i - 2] : 0;
            }
            if (mode == 0x60) {
                if (i == 1) return 0x46;
                if (i < 8) { hdr[i - 2] = out & 0xFF; return out & 0xFF; }      // echo the request header
                int a = hdr[0] << 24 | hdr[1] << 16 | hdr[2] << 8 | hdr[3], n = hdr[4] << 8 | hdr[5], k = i - 8;
                if (k == 0) { if (reads++ < 2 || (reads & 0x7FF) == 0) System.out.printf("BODYDBG step=%d read %08X+%X (#%d)%n", KxBoot.step, a, n, reads); bytes += Math.min(n, 0x40); }
                return k < n ? romByte(a + k) : 0;
            }
            return -1;
        };
        // 80/81 wait for an acknowledgement: a CPU-initiated frame with the same command and no data (DSP reply
        // table 0x105DD868 -> 0x105DD7C2: 80 00, 81 00; send-and-wait 0x10387D14 waits for event 2 after the frame).
        // Without it the close (81) hangs the debug task for ever, so the menu never comes back [C].
        java.util.function.BiFunction<Integer, int[], int[]> prev = body.dynamicReply;
        body.dynamicReply = (cmd, data) -> {
            int[] r = prev != null ? prev.apply(cmd, data) : null;
            if (r == null && (cmd == 0x80 || cmd == 0x81)) r = new int[]{cmd};
            return r;
        };
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { if (reads > 0) System.out.printf("BODYDBG %d body-memory reads (60), %d bytes%n", reads, bytes); }));
    }
}
