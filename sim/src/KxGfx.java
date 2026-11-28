import com.nikonhacker.emu.memory.DebuggableMemory;

/**
 * 2D fill / copy engine at 0x40060100 (a sub-block of the image processor 0x40060000). The menus use it
 * to clear the UI buffer, paint the menu background and the selection frame, and to clear and copy
 * video frames. Completion is the image processor's: status 0x40060012 bit 4 (enable 0x40060010 bit 4),
 * FR 38, which KxDevices.ImageProcDone already raises after any job-register write. This class only does
 * the pixel work, at the moment the start bit is written.
 *
 * Registers (driver 0x10535036..0x105352DE; field masks from the accessor functions):
 *   +0x00 control: bit 14 start (cleared by the firmware after completion), bits 13/12/11 unknown
 *         (written 0), bits 10..8 operation (7 = fill with a constant, 6 = copy), bits 7..0 fill value
 *   +0x02 bits 12..8 / 4..0: two 5-bit fields, always 8/8 (bits per pixel of source / destination?)
 *   +0x04, +0x08: 32-bit, always 0xFF000000 (byte-lane or colour masks?)
 *   +0x0C source stride (mask 0x7FF0), +0x0E destination stride (mask 0x7FF0)
 *   +0x10 width, +0x12 height (mask 0x1FFF each)
 *   +0x14 source address, +0x18 destination address (physical, mask 0x3FFFFFFF)
 *   +0x1C low byte + bit 15 (written 0 before every job)
 * Seen (Initial Setting / Language menu, 2026-11-06):
 *   fill 0x7F over the whole 640x480 UI buffer 0x0F378C00 (0x7F = transparent index) on every screen change,
 *   fill 0x98 640x364 from row 64 (menu body), nested fills A0 / 57 / 78 for the selection frame,
 *   fill 03 / 80 / 80 of a 640x480 4:2:0 frame (Y, Cb, Cr: black), then copy 640x720 of it into the video layer.
 */
public class KxGfx {
    static final int B = 0x40060100;
    static final boolean verbose = !"false".equals(System.getProperty("gfxLog"));
    static long jobs;

    static int ram(int phys) { return 0xC0000000 | (phys & 0x0FFFFFFF); }

    /** Called by ImageProcDone for a 16-bit store of v to B (+0x00). */
    static void store(DebuggableMemory m, int v) {
        if ((v & 0x4000) == 0) return;
        int op = v >> 8 & 7, val = v & 0xFF;
        int bpp = m.loadUnsigned16(B + 0x02, null);
        int sst = m.loadUnsigned16(B + 0x0C, null) & 0x7FF0, dst = m.loadUnsigned16(B + 0x0E, null) & 0x7FF0;
        int w = m.loadUnsigned16(B + 0x10, null) & 0x1FFF, h = m.loadUnsigned16(B + 0x12, null) & 0x1FFF;
        int src = m.load32(B + 0x14, null) & 0x3FFFFFFF, dest = m.load32(B + 0x18, null) & 0x3FFFFFFF;
        int k1 = m.load32(B + 0x04, null), k2 = m.load32(B + 0x08, null);
        jobs++;
        String what = String.format("GFX #%d step=%d op=%d val=%02X bpp=%04X k=%08X/%08X %dx%d src=%08X/%d dst=%08X/%d",
                jobs, KxBoot.step, op, val, bpp, k1, k2, w, h, src, sst, dest, dst);
        boolean plain = bpp == 0x0808 && k1 == 0xFF000000 && k2 == 0xFF000000;
        if (w == 0 || h == 0 || dest == 0 || dst < w || !plain || (op != 7 && op != 6) || (op == 6 && (src == 0 || sst < w))) {
            System.out.println(what + " -> not modelled");
            return;
        }
        int da = ram(dest), sa = ram(src);
        for (int y = 0; y < h; y++) {
            int d = da + y * dst;
            if (op == 7) for (int x = 0; x < w; x++) m.store8(d + x, val, null);
            else { int s = sa + y * sst; for (int x = 0; x < w; x++) m.store8(d + x, m.loadUnsigned8(s + x, null), null); }
        }
        if (verbose) System.out.println(what + (op == 7 ? " -> filled" : " -> copied"));
    }
}
