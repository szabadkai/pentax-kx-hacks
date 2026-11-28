import com.nikonhacker.emu.memory.DebuggableMemory;

/**
 * Raw (Bayer) engine at 0x40061000, a sub-block of the image processor 0x40060000 (agent map-dark, 2026-11-06).
 * Seen only for the long-exposure NR dark frame: after the dark readout, BackEnd 0x103DBA08 / service 0x103A6B9A ->
 * 0x103A7180 -> driver 0x103EA40A programs it (register writers 0x1052CAA2..0x1052D366) and starts it with
 * +0x00 |= 0x4000 (0x1052C916). Completion is the image processor's (source 0x80000003: 0x40060010 bit 0/1, FR 38),
 * which KxDevices.ImageProcDone raises; this class logs the job and keeps the start bit self-clearing.
 * Registers as written for the first dark job [C values, meanings G]:
 *   +0x00 ctrl 0x000C -> 0x004C, start bit 14       +0x04 width 0x1100 (4352)   +0x06 height 0xB34 (2868)
 *   +0x08 / +0x0E stride 0x1980 (6528, 12-bit packed)   +0x10 source 0x093D9000 (dark frame), +0x1C dest = same
 *   +0x14 / +0x18 second source / ? (0)          +0x22..+0x30 eight gains 0x80 (x1.0 in 1/128?)  +0x32 clip 0xFFF
 *   +0x56 0x200, +0x76 0x2020, +0x82..+0x88 0x3FFF, +0x94..+0x9A 0xFFF
 * The pixel operation is not modelled (the job is logged and completes); -DrawProcLog=false silences it.
 * cov-play (2026-11-06): a second instance at 0x40065000 (channel 1 of driver 0x103E9D1A; completion = source
 * 0x80000003 status bit 1 -> event 0x2030002) is used by the playback digital filters (PipeSvc307 0x10E0002).
 * Same register model, own register file.
 */
public class KxRawProc {
    static final int B = 0x40061000;
    static final boolean log = !"false".equals(System.getProperty("rawProcLog"));
    static final int B1 = 0x40065000;
    static final int[][] file = { new int[0x800], new int[0x800] };
    static int[] regs = file[0];
    static boolean is(int a) { a &= 0xFFFFF000; return a == B || a == B1; }
    static long jobs;

    static Integer load16(DebuggableMemory m, int a) {
        int[] regs = file[(a & 0xFFFFF000) == B1 ? 1 : 0];
        int o = (a & 0xFFF) >> 1;
        return o >= 0 && o < regs.length ? regs[o] : null;
    }
    /** Returns true when the write starts a job. */
    static boolean store(DebuggableMemory m, int a, int v) {
        regs = file[(a & 0xFFFFF000) == B1 ? 1 : 0];
        int o = (a & 0xFFF) >> 1;
        if (o < 0 || o >= regs.length) return false;
        boolean start = o == 0 && (v & 0x4000) != 0;
        regs[o] = start ? v & ~0x4000 : v & 0xFFFF;   // the start bit reads back as 0 (done) [G]
        if (!start) return false;
        jobs++;
        if (log) {
            StringBuilder sb = new StringBuilder();
            for (int i = 1; i < 0x60; i++) if (regs[i] != 0) sb.append(String.format(" +%02X=%04X", 2 * i, regs[i]));
            System.out.printf("RAWPROC%s #%d step=%d ctrl=%04X src=%04X%04X dst=%04X%04X src2=%04X%04X%s%n", regs == file[1] ? "@40065000" : "", jobs, KxBoot.step, v,
                    regs[8], regs[9], regs[14], regs[15], regs[10], regs[11], sb);
        }
        return true;
    }
}
