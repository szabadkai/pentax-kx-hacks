import com.nikonhacker.emu.memory.DebuggableMemory;
import com.nikonhacker.emu.memory.listener.MemoryActivityListener;

import java.awt.image.BufferedImage;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Rear-LCD output of the K-x display controller ("DCLcdDmaDriver", 0x40040000), composed from the
 * live controller registers, plus a pixel model of the resizers (0x40020000 / 0x400F0000).
 *
 * How the firmware drives the screen (traced 2026-11-05, see the notes at the end of this file):
 *  - The UI is drawn as 640x480 8-bit palette indices at 0xCF378C00, every glyph row doubled.
 *  - A resizer job (format 0x15) scales it 1.5x horizontally into a 960x480 index buffer
 *    (double-buffered: phys 0x0F515400 / 0x0F4A4C00), and the OSD layer is flipped to it.
 *  - The OSD layer scans that buffer as 960x240 with stride 1920 (every other line), one index per
 *    panel dot; the panel timing (0x4004011C/11E) is 960x240 dots = 230k.
 *  - Video layer 0 is 4:2:0 planar YCbCr 640x480 (Y, Cb, Cr planes), scanned as 640x240 with a
 *    doubled stride, and stretched to the panel width.
 *  - Palette 0x40040400: bit 27 = flag (unknown), bits 26..24 = 3-bit alpha (0 = transparent,
 *    7 = opaque), then Y, Cb, Cr bytes, full-range BT.601. Confirmed 2026-11-06 from the ROM source table
 *    0x10645B08 (256 x {Y, Cb, Cr, flag, alpha class 0/1/2 -> 7/3/0}, loaded by 0x1039956E through
 *    0x1053C3F4): all 256 entries are in RGB gamut in this order, 91 are not with Cb/Cr swapped, and
 *    0x8F/0x14 are exactly full-range red/yellow. -DlcdSwapCbCr is kept only for comparison.
 *  - The UI buffer, the OSD buffers and the video frames are cleared by the 2D fill/copy engine at
 *    0x40060100 (KxGfx), not by the resizers or the CPU.
 *  - The same layout at 0x40040800 drives TV out; writeComposite() also writes tv_composite.png when it is on.
 *
 * Hooks (KxBoot): writeComposite() at the end of a run; install() before the run for -DlcdEvery=N;
 * Resizer in place of KxDevices.Engine for the two resizers.
 */
public class KxDisplay {
    static final int LCD = 0x40040000, TV = 0x40040800;   // same register layout, palette at +0x400
    static final int OUT_W = 640, OUT_H = 480;     // aspect-correct view of the 4:3 panel
    static final boolean swapCbCr = Boolean.getBoolean("lcdSwapCbCr");   // wrong order on purpose (Y|Cr|Cb), for comparison only
    static final boolean maskOn = !"false".equals(System.getProperty("lcdMask"));   // -DlcdMask=false: ignore the index mask

    static int ram(int phys) { return 0xC0000000 | (phys & 0x0FFFFFFF); }   // phys 0x0Fxxxxxx = SDRAM
    static int r16(DebuggableMemory m, int a) { return m.loadUnsigned16(a, null); }
    static int r32(DebuggableMemory m, int a) { return m.load32(a, null); }
    static int u8(DebuggableMemory m, int a) { return m.loadUnsigned8(a, null); }
    static int clamp(double v) { return v < 0 ? 0 : v > 255 ? 255 : (int) v; }
    static int ycc(int Y, int cb, int cr) {
        int U = cb - 128, V = cr - 128;
        return clamp(Y + 1.402 * V) << 16 | clamp(Y - 0.344 * U - 0.714 * V) << 8 | clamp(Y + 1.772 * U);
    }

    // ---- layers ---------------------------------------------------------------------------------
    /** One scan-out layer. Offsets are relative to 0x40040000. */
    static class Layer {
        final String name; final int base; final boolean osd;
        final int[] addrOff, strideOff; final int prioOff;
        int ctrl, mode, w, h, prio; int[] addr = new int[3]; int[] stride = new int[3];
        Layer(String name, int base, boolean osd, int[] addrOff, int[] strideOff, int prioOff) {
            this.name = name; this.base = base; this.osd = osd; this.addrOff = addrOff; this.strideOff = strideOff; this.prioOff = prioOff;
        }
        boolean on() { return (ctrl & 0x4000) != 0; }
        void read(DebuggableMemory m, int dc) {
            ctrl = r16(m, dc + base); mode = r16(m, dc + base + 2);
            w = r16(m, dc + base + 4); h = r16(m, dc + base + 6);
            prio = r16(m, dc + prioOff) & 3;
            for (int i = 0; i < addrOff.length; i++) addr[i] = r32(m, dc + addrOff[i]);
            for (int i = 0; i < strideOff.length; i++) stride[i] = r16(m, dc + strideOff[i]) & (osd ? 0x3FF0 : 0xFFFF);
        }
        String describe() {
            StringBuilder s = new StringBuilder(String.format("  %-6s %s ctrl=%04X mode=%04X %dx%d prio=%d", name, on() ? "ON " : "off", ctrl, mode, w, h, prio));
            for (int i = 0; i < addrOff.length; i++) s.append(String.format(" a%d=%08X", i, addr[i]));
            for (int i = 0; i < strideOff.length; i++) s.append(String.format(" s%d=%d", i, stride[i]));
            return s.toString();
        }
    }

    static List<Layer> layers(DebuggableMemory m, int dc) {
        List<Layer> L = new ArrayList<>();
        // video layer 0: Y/Cb/Cr addresses, Y stride and one chroma stride
        L.add(new Layer("video0", 0x10, false, new int[]{0x18, 0x1C, 0x20}, new int[]{0x24, 0x26, 0x26}, 0x3C));
        // layers 0x40 / 0x80 have four addresses (the 4th is unknown) and three strides
        L.add(new Layer("video1", 0x40, false, new int[]{0x48, 0x4C, 0x50}, new int[]{0x58, 0x5A, 0x5C}, 0x7C));
        L.add(new Layer("video2", 0x80, false, new int[]{0x88, 0x8C, 0x90}, new int[]{0x98, 0x9A, 0x9C}, 0xBC));
        L.add(new Layer("osd", 0xC0, true, new int[]{0xC8}, new int[]{0xCC}, 0xFC));
        for (Layer l : L) l.read(m, dc);
        return L;
    }

    /**
     * Palette entry -> rgb, alpha 0..7. The OSD's 256-bit mask at +0xD0..+0xEE (one bit per index; the
     * firmware writes all 0s or all 1s: all 1s on the output that shows the UI, all 0s on the other one)
     * is applied as "index visible"; the bit order (LSB = lowest index) is a guess.
     */
    static int[] palette(DebuggableMemory m, int dc, int[] alpha) {
        int[] rgb = new int[256];
        for (int i = 0; i < 256; i++) {
            int e = r32(m, dc + 0x400 + 4 * i);
            boolean visible = !maskOn || (r16(m, dc + 0xD0 + 2 * (i >> 4)) >> (i & 15) & 1) != 0;
            alpha[i] = visible ? (e >>> 24) & 7 : 0;
            rgb[i] = swapCbCr ? ycc((e >>> 16) & 0xFF, e & 0xFF, (e >>> 8) & 0xFF) : ycc((e >>> 16) & 0xFF, (e >>> 8) & 0xFF, e & 0xFF);
        }
        return rgb;
    }

    /** False when (nearly) every sampled byte of all three planes is 0, i.e. no picture was ever put there. */
    static boolean planeWritten(DebuggableMemory m, Layer l) {
        long n = 0, nz = 0;
        for (int p = 0; p < 3; p++) {
            int a = ram(l.addr[p]), rows = p == 0 ? l.h : (l.h + 1) / 2, bytes = p == 0 ? l.w : l.w / 2;
            for (int y = 0; y < rows; y += 3) for (int x = 0; x < bytes; x += 7, n++)
                if (u8(m, a + y * l.stride[p] + x) != 0) nz++;
        }
        return nz * 100 > n;   // more than 1 % non-zero
    }

    /** Compose the panel image (one int RGB per panel dot). info collects a text summary. */
    static int[] compose(DebuggableMemory m, int dc, int[] dim, StringBuilder info) {
        List<Layer> L = layers(m, dc);
        int pw = r16(m, dc + 0x11E), ph = r16(m, dc + 0x11C);        // timing generator active area (LCD: 960x240)
        if (pw < 64 || pw > 2048 || ph < 64 || ph > 2048) {           // not programmed: use the largest layer
            pw = 0; ph = 0;
            for (Layer l : L) if (l.on()) { pw = Math.max(pw, l.w); ph = Math.max(ph, l.h); }
            if (pw == 0) { pw = 960; ph = 240; }
        }
        dim[0] = pw; dim[1] = ph;
        int[] out = new int[pw * ph];                                 // background: black
        int[] alpha = new int[256];
        int[] pal = palette(m, dc, alpha);
        boolean blankZero = !"false".equals(System.getProperty("lcdBlankVideo"));
        info.append(String.format("%s %dx%d, ctrl +0x02=%04X, video0 +0x28=%08X, OSD index mask +0xD0=%04X%n", dc == LCD ? "LCD panel" : "TV out", pw, ph, r16(m, dc + 2), r32(m, dc + 0x28), r16(m, dc + 0xD0)));
        L.sort((a, b) -> a.prio != b.prio ? a.prio - b.prio : a.base - b.base);   // back to front
        for (Layer l : L) {
            info.append(l.describe());
            if (!l.on() || l.w == 0 || l.h == 0 || l.w > 4096 || l.h > 4096) { info.append('\n'); continue; }
            if (l.osd) {
                int a = ram(l.addr[0]); long opaque = 0, partial = 0;
                int[] hist = new int[256];
                for (int y = 0; y < ph; y++) {
                    int sy = y * l.h / ph;
                    for (int x = 0; x < pw; x++) {
                        int idx = u8(m, a + sy * l.stride[0] + x * l.w / pw), al = alpha[idx];
                        hist[idx]++;
                        if (al == 0) continue;
                        int i = y * pw + x;
                        if (al == 7) { out[i] = pal[idx]; opaque++; continue; }
                        out[i] = blend(out[i], pal[idx], al);
                        partial++;
                    }
                }
                info.append(String.format("  -> %d opaque, %d blended dots; most used indices:", opaque, partial));
                for (int k = 0; k < 8; k++) {
                    int best = -1;
                    for (int i = 0; i < 256; i++) if (hist[i] > 0 && (best < 0 || hist[i] > hist[best])) best = i;
                    if (best < 0) break;
                    info.append(String.format(" %02X=%08X(%d)", best, r32(m, dc + 0x400 + 4 * best), hist[best]));
                    hist[best] = 0;
                }
                info.append('\n');
            } else {
                if (blankZero && !planeWritten(m, l)) { info.append("  -> planes all zero (never written): shown as black\n"); continue; }
                int ya = ram(l.addr[0]), cba = ram(l.addr[1]), cra = ram(l.addr[2]);
                for (int y = 0; y < ph; y++) {
                    int sy = y * l.h / ph;
                    for (int x = 0; x < pw; x++) {
                        int sx = x * l.w / pw;
                        int Y = u8(m, ya + sy * l.stride[0] + sx);
                        int cb = u8(m, cba + (sy >> 1) * l.stride[1] + (sx >> 1));   // 4:2:0 chroma
                        int cr = u8(m, cra + (sy >> 1) * l.stride[2] + (sx >> 1));
                        out[y * pw + x] = ycc(Y, cb, cr);
                    }
                }
                info.append("  -> drawn\n");
            }
        }
        return out;
    }

    static int blend(int under, int over, int al) {
        int r = ((over >> 16 & 0xFF) * al + (under >> 16 & 0xFF) * (7 - al)) / 7;
        int g = ((over >> 8 & 0xFF) * al + (under >> 8 & 0xFF) * (7 - al)) / 7;
        int b = ((over & 0xFF) * al + (under & 0xFF) * (7 - al)) / 7;
        return r << 16 | g << 8 | b;
    }

    /** Panel dots -> 640x480 4:3 view (box filter horizontally, line doubling vertically). */
    static BufferedImage view(int[] dots, int pw, int ph) {
        BufferedImage img = new BufferedImage(OUT_W, OUT_H, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < OUT_H; y++) {
            int sy = y * ph / OUT_H;
            for (int x = 0; x < OUT_W; x++) {
                int x0 = x * pw / OUT_W, x1 = Math.max(x0 + 1, (x + 1) * pw / OUT_W);
                int r = 0, g = 0, b = 0;
                for (int sx = x0; sx < x1; sx++) { int p = dots[sy * pw + sx]; r += p >> 16 & 0xFF; g += p >> 8 & 0xFF; b += p & 0xFF; }
                int n = x1 - x0;
                img.setRGB(x, y, (r / n) << 16 | (g / n) << 8 | b / n);
            }
        }
        return img;
    }

    /**
     * End-of-run hook: writes OUT/lcd_composite.png (640x480 4:3 view of the rear LCD) and OUT/lcd_panel.png
     * (native panel dots). When the TV-out controller (0x40040800) has a layer on, also tv_composite.png.
     */
    public static void writeComposite(DebuggableMemory mem, String outDir) {
        new File(outDir).mkdirs();
        write(mem, LCD, outDir, "lcd");
        if ((r16(mem, TV + 0x10) & 0x4000) != 0 || (r16(mem, TV + 0xC0) & 0x4000) != 0) write(mem, TV, outDir, "tv");
    }

    static void write(DebuggableMemory mem, int dc, String outDir, String name) {
        try {
            StringBuilder info = new StringBuilder();
            int[] dim = new int[2];
            int[] dots = compose(mem, dc, dim, info);
            System.out.print("\n== " + name.toUpperCase() + " composite ==\n" + info);
            File f = new File(outDir, name + "_composite.png");
            javax.imageio.ImageIO.write(view(dots, dim[0], dim[1]), "png", f);
            BufferedImage raw = new BufferedImage(dim[0], dim[1], BufferedImage.TYPE_INT_RGB);
            raw.setRGB(0, 0, dim[0], dim[1], dots, 0, dim[0]);
            javax.imageio.ImageIO.write(raw, "png", new File(outDir, name + "_panel.png"));
            System.out.println("wrote " + f + " (and " + name + "_panel.png, " + dim[0] + "x" + dim[1] + ")");
        } catch (Exception e) {
            System.out.println(name + " composite failed: " + e);
        }
    }

    // ---- periodic frames ------------------------------------------------------------------------
    /** -DlcdEvery=N: write OUT/lcd_frame_NNNNN.png every N LCD frames, only when the picture changed. */
    public static void install(DebuggableMemory mem, String outDir) {
        int every = Integer.getInteger("lcdEvery", 0);
        if (every > 0) mem.addActivityListener(new Frames(mem, outDir, every));
    }

    /** Counts LCD frame interrupts by the firmware's acknowledge (W1C store to 0x40040006). */
    static class Frames implements MemoryActivityListener {
        final DebuggableMemory mem; final String outDir; final int every; long frames; int lastHash; int written;
        Frames(DebuggableMemory mem, String outDir, int every) { this.mem = mem; this.outDir = outDir; this.every = every; new File(outDir).mkdirs(); }
        public boolean matches(int a) { return a == LCD + 6; }
        public boolean isReadOnly() { return true; }
        void frame() {
            if (++frames % every != 0) return;
            try {
                int[] dim = new int[2];
                int[] dots = compose(mem, LCD, dim, new StringBuilder());
                int h = java.util.Arrays.hashCode(dots);
                if (h == lastHash && written > 0) return;
                lastHash = h; written++;
                File f = new File(outDir, String.format("lcd_frame_%05d.png", frames));
                javax.imageio.ImageIO.write(view(dots, dim[0], dim[1]), "png", f);
                System.out.printf("LCD frame %d (step %d) -> %s%n", frames, KxBoot.step, f.getName());
            } catch (Exception e) { System.out.println("LCD frame failed: " + e); }
        }
        public Byte onLoadData8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) { return null; }
        public Integer onLoadData16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { return null; }
        public Integer onLoadData32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { return null; }
        public void onLoadInstruction8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onStore8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {}
        public void onStore16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { if ((v & 0x8C88) != 0) frame(); }
        public void onStore32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
    }

    // ---- resizer pixel model ----------------------------------------------------------------------
    /**
     * Resizer (0x40020000 / 0x400F0000) with pixels: a single-plane 8-bit scaler. Replaces
     * KxDevices.Engine (same start/enable/done/interrupt behaviour; the copy happens at start).
     * Registers as the firmware programs them (one plane per job):
     *   +0x10/+0x12 format (0x15/00 = UI indices -> OSD, 0x0E/6E = indices -> TV, 0x8E/6E = Y, 0x4E/3E = Cb/Cr)
     *   +0x14 H step, +0x16 V step: source pixels per output pixel x 256
     *   +0x18/+0x1A output width/height, +0x20 source stride, +0x22 destination stride
     *   +0x30 source plane, +0x40 destination plane (physical); +0x34..3C / +0x44..4C always 0
     *   +0x24/+0x26/+0x2C/+0x2E unknown (0/0/1/0 for the OSD job, 0/0/1/4 for the TV job)
     * Sampling is nearest-neighbour (exact for palette indices; the real block probably filters Y/C).
     */
    static class Resizer extends KxDevices.Engine {
        final DebuggableMemory mem;
        static final boolean verbose = !"false".equals(System.getProperty("rzLog"));
        // widest job the model copies. 4096 was arbitrary; the firmware programs 4288 for a 4288-wide crop (XPan agent). [M]
        static final int RZ_MAX = Integer.getInteger("rzMax", 8191);
        Resizer(DebuggableMemory mem, String name, int base, int srcBit, long delay) {
            super(name, base, 0x02, 0x4000, 0x0A, 0x0C, 0x8000, srcBit, delay);
            this.mem = mem;
        }
        @Override public void onStore16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
            long before = jobs;
            super.onStore16(p, a, v, s);
            if (jobs != before) run();
        }
        void run() {
            int fmt = r16(mem, base + 0x10), fmt2 = r16(mem, base + 0x12);
            int hs = r16(mem, base + 0x14), vs = r16(mem, base + 0x16);
            int ow = r16(mem, base + 0x18), oh = r16(mem, base + 0x1A);
            int sst = r16(mem, base + 0x20), dst = r16(mem, base + 0x22);
            int src = r32(mem, base + 0x30), dest = r32(mem, base + 0x40);
            int iw = (int) ((long) ow * hs >> 8), ih = (int) ((long) oh * vs >> 8);
            String what = String.format("%s pixels: fmt=%02X/%02X step=%X/%X out=%dx%d (from ~%dx%d) sstride=%d dstride=%d src=%08X dst=%08X x2C=%X x2E=%X",
                    name, fmt, fmt2, hs, vs, ow, oh, iw, ih, sst, dst, src, dest, r16(mem, base + 0x2C), r16(mem, base + 0x2E));
            if (ow == 0 || oh == 0 || ow > RZ_MAX || oh > RZ_MAX || hs == 0 || vs == 0 || src == 0 || dest == 0 || sst == 0 || dst < ow) {
                System.out.println(what + " -> not copied (unexpected registers)");
                return;
            }
            int sa = ram(src), da = ram(dest);
            for (int y = 0; y < oh; y++) {
                int sy = (int) ((long) y * vs >> 8);
                int srow = sa + sy * sst, drow = da + y * dst;
                for (int x = 0; x < ow; x++) mem.store8(drow + x, u8(mem, srow + (int) ((long) x * hs >> 8)), null);
            }
            if (verbose) System.out.println(what + " -> copied");
        }
    }
}

/*
 * Register map of 0x40040000 as confirmed so far (offsets; R/W from firmware traces 2026-11-05):
 *   +0x02 global control (0x8048 after init)       +0x04 irq enable (0x8C80), +0x06 status W1C (bit 15 = frame)
 *   layer bases 0x10 (video0), 0x40, 0x80, 0xC0 (OSD); per layer:
 *     +0 control: bit 14 = on (start), bit 15 written as a stop request, bit 8 (video0) unknown, bit 0 (0x40/0x80) mode
 *     +2 mode bits (0x83 video0, 0x80 OSD), +4/+6 width/height
 *   video0: Y/Cb/Cr 0x18/0x1C/0x20, Y stride 0x24, C stride 0x26, +0x28 bit 31 + 24-bit value (mute/bg colour?),
 *           0x30..0x38 Y/Cb/Cr byte pairs (the "[Y]/[Cb]/[Cr]" lines of CheckRegister), 0x3A 2x6-bit (fps-derived), 0x3C prio (2 bits)
 *   0x40/0x80: addresses +8..+0x14, strides +0x18..+0x1C, 0x60/0xA0 (15 bit), 0x62/0xA2 (10 bit), 0x68/0xA8 2x6-bit, prio 0x7C/0xBC
 *   OSD: address 0xC8, stride 0xCC (mask 0x3FF0), 0xD0..0xEE = 256-bit mask (one bit per palette index, all 0 or all 1),
 *        0xF0 (mask 0x3C0), 0xF2 (mask 0x3FE, = 0x1E), 0xF8 2x6-bit, prio 0xFC (2)
 *   palette 0x400 + 4*i: bit 27 flag (source byte 3 == 1), bits 26..24 alpha (source class 0/1/2 -> 7/3/0), Y, Cb, Cr
 *   (order confirmed from the ROM table 0x10645B08, see the header; no RGB->YCbCr conversion in the firmware)
 *   0x40040800 = TV-out controller, same layout: video0 640x480 progressive (strides 640/320), OSD 720x480 stride 720,
 *   palette 0xC00. With the default cpu-msgs.txt the UI ("No card") goes to TV out and the LCD OSD mask is all 0.
 *   timing: 0x112 = 1716 (h total?), 0x11C/0x11E = 240/960 active
 */
