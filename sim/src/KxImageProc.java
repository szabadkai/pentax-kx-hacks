import com.nikonhacker.emu.memory.DebuggableMemory;
import com.nikonhacker.emu.memory.listener.MemoryActivityListener;

/**
 * The YCC development pipeline: colour processor 0x40100000 plus its DMA/bander 0x40128000 (driver
 * 0x103E83B2, service 0x103A7726 = message 0x600001, ISR 0x103EC8CE, irq source 0x80000008).
 * Bayer (or YCC) input from SDRAM -> WB -> demosaic -> colour matrix -> tone LUTs -> RGB->YCbCr -> output
 * planes in SDRAM. See notes/kx-capture-develop.md for the register map and what is confirmed.
 *
 * Registers used here (all values are read from the register file = plain memory the firmware wrote):
 *   0x40128100 bit 14  input DMA start (written last by the driver) -> the job runs here
 *   0x40128102 bits 15..14 input format code (job+0x00: 0->0, 1->8000, 2->C000, 3->4000)
 *   0x40128104 input address (physical)          0x40128108 low byte job+0x10 (bit depth? MODELLED)
 *   0x4012810A input stride (bytes, &0x7FF0)
 *   0x4012810C input width: (n<<12)|(r<<6): n = extra 1024-px blocks, r = last block /64 (0 = 1024)
 *   0x4012810E margin lines (driver writes 20), 0x40128110 = input height + margin
 *   0x40128204/208/20C output 1 Y/Cb/Cr (physical), 0x40128210 Y stride, 0x40128216 C stride
 *   0x40128212 (blocks<<13 | px-per-block&0x780), 0x40128214 last-block width (&0x7E0): output 1 width
 *   0x40128224/228/22C output 2 Y/Cb/Cr, 0x40128230/236 strides, 0x40128232/234 width (same coding)
 *   0x40128202 output enables/formats (job+0x1C out1 on -> bit 8 [0x100], job+0x34 out2 on -> 0x200)
 *   0x40128002 irq enable (mask 0x1F01), 0x40128004 irq status (W1C)  -> FR 40, word 0x580 bit 8
 *   0x40100002 mode: 0x300 = bayer input (job+0x08 == 0), 0x200 = YCbCr input
 *   0x40100140/142/144/146  WB gains R / B / Gr / Gb (11 bit; 0x100 = 1.0 MODELLED scale)
 *   0x40100400 bit 8 + 0x40100402..412  colour matrix 3x3, signed 12 bit, 1.0 = 0x100 (the firmware makes
 *                 rows sum to 2*gain with gain 0x80 = 1.0 at base ISO, 0x103C0F5A)
 *   0x4010C000  tone LUT, 4096 x u8, 12-bit linear -> 8 bit (firmware fallback writes i>>4, 0x103C4CD6)
 *   0x4010D000/E000/F000  per-channel R/G/B LUTs 4096 x u8 (Cross Processing writes curve[C000[i]], 0x103C4B46)
 *   0x40100B02..B12  RGB->YCbCr 3x3, signed 9 bit, 1/256 (firmware loads BT.601 0x105E3290 first)
 * Not modelled (logged when non-default): 0x4010A000 u16 LUT (firmware default 0x800 everywhere),
 *   0x40100500 3x3 (9 bit), 0x40100520..54C, the 12 hue-sector blocks 0x40100560..6DC, 0x180..196, 0x300..306,
 *   0x700..706, 0x800..80E (+LUT 0x40103000/4000/5000), 0x900, 0xC00, sharpening, NR, resize filter taps
 *   0x40100D02..D20 / F02..F20 (output 2 is box-scaled instead).
 */
public class KxImageProc implements MemoryActivityListener, KxFastMem.Paged {
    static final int P = 0x40100000, D = 0x40128000;
    final DebuggableMemory mem;
    final long delay;
    int status; boolean pending; long due; int jobs;
    KxDevices.Aggregator agg;
    static KxImageProc inst;
    String cfa = System.getProperty("ipCfa", "BGGR");   // bayer phase: BGGR = K-x (checked against the PEF's own preview); RGGB, GRBG, GBRG, auto
    int lastW, lastH;

    KxImageProc(DebuggableMemory mem, long delay) { this.mem = mem; this.delay = delay; inst = this; }
    static KxImageProc install(DebuggableMemory mem, KxDevices.Aggregator agg) {
        KxImageProc p = new KxImageProc(mem, Long.getLong("ipJobDelay", 50_000));
        p.agg = agg;
        agg.line0.add(p::src);
        mem.addActivityListener(p);
        return p;
    }
    int src() { return (status & r16(D + 0x002) & 0x1F01) != 0 ? 0x100 : 0; }
    int r16(int a) { return mem.loadUnsigned16(a, null); }
    int r32(int a) { return mem.load32(a, null); }
    static int ram(int phys) { return (phys & 0x0FFFFFFF) | 0xC0000000; }
    static int s(int v, int bits) { return v << (32 - bits) >> (32 - bits); }
    String hex16(int a, int n) { StringBuilder b = new StringBuilder(); for (int i = 0; i < n; i++) b.append(i == 0 ? "" : " ").append(String.format("%03X", r16(a + 2 * i))); return b.toString(); }

    void tick() {
        if (!pending || KxBoot.step < due) return;
        pending = false;
        // release agent: report only "frame end" (0x100 out1, 0x400 out2). The ISR 0x103E8318 maps bits 9/11 to
        // 0x200001/0x200002 with r6 = 0, and the YCC service 0x103A76B2 then sets svc+0x34 = 1 = run another pass (endless loop).
        status |= 0x0100 | (r16(D + 0x002) & 0x0400);
        if (agg != null) agg.update();
        System.out.printf("IPU job #%d done step=%d (irq %s)%n", jobs, KxBoot.step, src() != 0 ? "raised" : "not enabled");
    }

    public boolean coversPage(int page) { return page == D >>> 16; }
    public boolean matches(int a) { return a == D + 0x004 || a == D + 0x100 || a == D + 0x002; }
    public boolean isReadOnly() { return false; }
    public Byte onLoadData8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) { return null; }
    public Integer onLoadData16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
        if (a == D + 0x004) return status;
        if (a == D + 0x100) return r16(a) & ~0x4000;      // start bit self-clears
        return null;
    }
    public Integer onLoadData32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { return null; }
    public void onLoadInstruction8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {}
    public void onLoadInstruction16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
    public void onLoadInstruction32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
    public void onStore8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {}
    public void onStore16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
        if (a == D + 0x004) { status &= ~v; if (agg != null) agg.update(); }
        else if (a == D + 0x002) { if (agg != null) agg.update(); }
        else if (a == D + 0x100 && (v & 0x4000) != 0) { run(); pending = true; due = KxBoot.step + delay; }
    }
    public void onStore32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}

    static int blockWidth(int v, int unit) {   // 0x810C coding
        int n = v >>> 12, r = (v >>> 6) & 0x3F;
        return r == 0 ? (n + 1) * unit : n * unit + r * 64;
    }
    static int outWidth(int a, int b) {        // 0x8212/0x8214 coding
        int blocks = a >>> 13, ppb = a & 0x780, rem = b & 0x7E0;
        if (ppb == 0) return 0;
        return blocks * ppb + (rem == 0 ? ppb : rem);
    }

    void run() {
        jobs++;
        int fmt = (r16(D + 0x102) >> 14) & 3, depth = r16(D + 0x108) & 0xFF;
        int in = ram(r32(D + 0x104)), stride = r16(D + 0x10A) & 0x7FF0;
        int w = blockWidth(r16(D + 0x10C), 1024), h = (r16(D + 0x110) & 0x1FFF) - (r16(D + 0x10E) & 0x1F);
        int mode = r16(P + 0x002) & 0x300;
        int oy = ram(r32(D + 0x204)), ocb = ram(r32(D + 0x208)), ocr = ram(r32(D + 0x20C));
        int oys = r16(D + 0x210) & 0x3FE0, ocs = r16(D + 0x216);
        int ow = outWidth(r16(D + 0x212), r16(D + 0x214));
        int en = r16(D + 0x202);
        System.out.printf("IPU job #%d pc=%08X step=%d: in %08X %dx%d stride=%d fmt=%d depth=%d mode=%03X -> out1 Y=%08X/%d Cb=%08X Cr=%08X/%d w=%d (en %04X)%n",
                jobs, KxDevices.cpu.pc, KxBoot.step, in, w, h, stride, fmt, depth, mode, oy, oys, ocb, ocr, ocs, ow, en);
        if (w <= 0 || h <= 0 || w > 8192 || h > 8192 || stride == 0) { System.out.println("IPU: bad input geometry, nothing done"); return; }
        if (ow <= 0 || ow > w) ow = w;
        lastW = ow; lastH = h;
        // Mode 0x200 is not (only) YCbCr input: every live-view job runs with 0x200 on the raw sensor frame the
        // firmware just read out (input = KxSensor's LV destination, 12-bit packed bayer) [C, XPan agent]. It is
        // processed as bayer; -DipMode200=skip restores the old behaviour.
        if (mode == 0x200 && "skip".equals(System.getProperty("ipMode200"))) { System.out.println("IPU: YCbCr input mode not modelled"); return; }
        long t0 = System.currentTimeMillis();
        // ---- input: bayer samples to 12 bit ----
        int bpp = stride >= 2 * w ? 16 : stride * 2 >= 3 * w ? 12 : 8;
        int shift = bpp == 16 ? (depth == 14 ? 2 : depth == 16 ? 4 : 0) : 0;
        int[] raw = new int[w * h];
        byte[] row = new byte[stride];
        for (int y = 0; y < h; y++) {
            int ra = in + y * stride;
            for (int i = 0; i < stride; i++) row[i] = (byte) mem.loadUnsigned8(ra + i, null);
            for (int x = 0; x < w; x++) {
                int v;
                if (bpp == 16) v = ((row[2 * x] & 0xFF) << 8 | (row[2 * x + 1] & 0xFF)) >> shift;
                else if (bpp == 12) { int o = (x >> 1) * 3; v = (x & 1) == 0 ? (row[o] & 0xFF) << 4 | (row[o + 1] & 0xF0) >> 4 : (row[o + 1] & 0x0F) << 8 | (row[o + 2] & 0xFF); }
                else v = (row[x] & 0xFF) << 4;
                raw[y * w + x] = Math.min(v, 4095);
            }
        }
        // ---- CFA phase ----
        String pat = cfa;
        if ("auto".equalsIgnoreCase(pat)) pat = guessCfa(raw, w, h);
        int[] colorAt = new int[4];   // index (y&1)*2+(x&1) -> 0 R, 1 G, 2 B
        for (int i = 0; i < 4; i++) { char c = pat.toUpperCase().charAt(i); colorAt[i] = c == 'R' ? 0 : c == 'G' ? 1 : 2; }
        // ---- WB (on the mosaic) ----
        int gR = r16(P + 0x140) & 0x7FF, gB = r16(P + 0x142) & 0x7FF, gGr = r16(P + 0x144) & 0x7FF, gGb = r16(P + 0x146) & 0x7FF;
        if (gR == 0 && gB == 0 && gGr == 0 && gGb == 0) { gR = gB = gGr = gGb = 0x100; System.out.println("IPU: WB gains not programmed, using 1.0"); }
        final int rnd8 = KxImageFx.round ? 128 : 0;   // fidelity
        int rowOfR = -1;
        for (int i = 0; i < 4; i++) if (colorAt[i] == 0) rowOfR = i >> 1;
        // ---- black offsets 0x40100100 + 8*e + 2*k (agent awb): 0x103E8B4A writes -black & 0x7FF, k = R, B, Gr, Gb
        // (same order as the WB gains); entry e = 0 is the one the YCC service fills from job+0x90[4..7] [C writes;
        // entries 1..4 and the add-before-WB order are MODELLED]. -DipBlack=false ignores them.
        int oR = 0, oB = 0, oGr = 0, oGb = 0;
        if (!"false".equals(System.getProperty("ipBlack"))) {
            oR = s(r16(P + 0x100) & 0x7FF, 11); oB = s(r16(P + 0x102) & 0x7FF, 11); oGr = s(r16(P + 0x104) & 0x7FF, 11); oGb = s(r16(P + 0x106) & 0x7FF, 11);
        }
        System.out.printf("IPU: black offsets R %d B %d Gr %d Gb %d (0x40100100..126: %s)%n", oR, oB, oGr, oGb, hex16(P + 0x100, 20));
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            int c = colorAt[(y & 1) * 2 + (x & 1)];
            boolean gr = (y & 1) == rowOfR;
            int g = c == 0 ? gR : c == 2 ? gB : (gr ? gGr : gGb);
            int o = c == 0 ? oR : c == 2 ? oB : (gr ? oGr : oGb);
            raw[y * w + x] = Math.min(4095, Math.max(0, raw[y * w + x] + o) * g + rnd8 >> 8);   // fidelity: rnd8 = 128 rounds (-DipRound)
        }
        // ---- colour matrix, tone LUTs, RGB->YCbCr ----
        int[] m = new int[9]; boolean mOn = (r16(P + 0x400) & 0x100) != 0;
        boolean mAny = false;
        for (int i = 0; i < 9; i++) { m[i] = s(r16(P + 0x402 + 2 * i) & 0xFFF, 12); if (m[i] != 0) mAny = true; }
        if (!mOn || !mAny) { m = new int[]{256, 0, 0, 0, 256, 0, 0, 0, 256}; System.out.println("IPU: colour matrix off/empty -> identity"); }
        byte[] lc = lut(0x4010C000), lr = lut(0x4010D000), lg = lut(0x4010E000), lb = lut(0x4010F000);
        boolean perCh = nonZero(lr) || nonZero(lg) || nonZero(lb), base = nonZero(lc);
        if (!perCh && !base) { lc = defaultLut(); System.out.println("IPU: tone LUT 0x4010C000 empty -> built-in gamma 2.2 (MODELLED)"); }
        if (!perCh) { lr = lc; lg = lc; lb = lc; }
        int[] y2 = new int[9]; boolean yAny = false;
        for (int i = 0; i < 9; i++) { y2[i] = s(r16(P + 0xB02 + 2 * i) & 0x1FF, 9); if (y2[i] != 0) yAny = true; }
        if (!yAny) y2 = new int[]{77, 150, 29, -43, -85, 128, 128, -107, -21};
        logUnmodelled();
        boolean c444 = ocs >= oys;
        int x0 = (w - ow) / 2;
        int[] rgb = new int[3];
        int[] fY = new int[ow * h], fCb = new int[ow * h], fCr = new int[ow * h];   // fidelity: full-res planes for KxImageFx
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < ow; x++) {
                demosaic(raw, w, h, x + x0, y, colorAt, rgb);
                int R = clamp12((m[0] * rgb[0] + m[1] * rgb[1] + m[2] * rgb[2] + rnd8) >> 8);
                int G = clamp12((m[3] * rgb[0] + m[4] * rgb[1] + m[5] * rgb[2] + rnd8) >> 8);
                int B = clamp12((m[6] * rgb[0] + m[7] * rgb[1] + m[8] * rgb[2] + rnd8) >> 8);
                int r8 = lr[R] & 0xFF, g8 = lg[G] & 0xFF, b8 = lb[B] & 0xFF;
                int Y = clamp8((y2[0] * r8 + y2[1] * g8 + y2[2] * b8 + 128) >> 8);
                int Cb = clamp8(((y2[3] * r8 + y2[4] * g8 + y2[5] * b8 + 128) >> 8) + 128);
                int Cr = clamp8(((y2[6] * r8 + y2[7] * g8 + y2[8] * b8 + 128) >> 8) + 128);
                fY[y * ow + x] = Y; fCb[y * ow + x] = Cb; fCr[y * ow + x] = Cr;
            }
        }
        KxImageFx.apply(mem, fY, fCb, fCr, ow, h);
        for (int y = 0; y < h; y++) {
            int ya = oy + y * oys, ca = ocb + y * ocs, cra = ocr + y * ocs;
            int sumCb = 0, sumCr = 0;
            for (int x = 0; x < ow; x++) {
                int i = y * ow + x, Cb = fCb[i], Cr = fCr[i];
                mem.store8(ya + x, fY[i], null);
                if (c444) { mem.store8(ca + x, Cb, null); mem.store8(cra + x, Cr, null); }
                else {
                    sumCb += Cb; sumCr += Cr;
                    if ((x & 1) == 1) { mem.store8(ca + (x >> 1), (sumCb + 1) >> 1, null); mem.store8(cra + (x >> 1), (sumCr + 1) >> 1, null); sumCb = sumCr = 0; }
                }
            }
        }
        System.out.printf("IPU job #%d: wrote %dx%d YCbCr %s (cfa %s, WB %03X/%03X/%03X/%03X, M=%s, LUT %s) in %d ms%n", jobs, ow, h,
                c444 ? "4:4:4" : "4:2:2", pat, gR, gGr, gGb, gB, java.util.Arrays.toString(m), perCh ? "per-channel D/E/F000" : base ? "C000" : "default",
                System.currentTimeMillis() - t0);
        // ---- output 2: box-scaled copy (resize filter not modelled) ----
        if ((en & 0x0200) != 0) out2(oy, oys, ocb, ocr, ocs, ow, h, c444);
        if (Boolean.parseBoolean(System.getProperty("ipDump", "true"))) dumpPng(oy, oys, ocb, ocr, ocs, ow, h, c444, "ipu_out1");
    }
    void out2(int oy, int oys, int ocb, int ocr, int ocs, int w, int h, boolean c444) {
        int a = ram(r32(D + 0x224)), cb = ram(r32(D + 0x228)), cr = ram(r32(D + 0x22C));
        int ys = r16(D + 0x230) & 0x3FE0, cs = r16(D + 0x236);
        int w2 = outWidth(r16(D + 0x232), r16(D + 0x234));
        if (w2 <= 0 || w2 > w || ys == 0) { System.out.println("IPU: output 2 enabled but geometry unknown, skipped"); return; }
        int h2 = (int) ((long) h * w2 / w) & ~1;
        boolean c2 = cs >= ys;
        for (int y = 0; y < h2; y++) for (int x = 0; x < w2; x++) {
            int sx = x * w / w2, sy = y * h / h2;
            mem.store8(a + y * ys + x, mem.loadUnsigned8(oy + sy * oys + sx, null), null);
            int cx = c444 ? sx : sx >> 1;
            if (c2 || (x & 1) == 0) {
                int dx = c2 ? x : x >> 1;
                mem.store8(cb + y * cs + dx, mem.loadUnsigned8(ocb + sy * ocs + cx, null), null);
                mem.store8(cr + y * cs + dx, mem.loadUnsigned8(ocr + sy * ocs + cx, null), null);
            }
        }
        System.out.printf("IPU: output 2 %dx%d at %08X (box scale, MODELLED)%n", w2, h2, a);
    }
    static final boolean mhc = "mhc".equals(System.getProperty("ipDemosaic", "mhc"));   // fidelity: -DipDemosaic=bilinear|mhc
    /** Malvar-He-Cutler gradient-corrected linear demosaic (fidelity agent) [M: a typical hardware-class
     *  interpolator, chosen because it matches the camera's luma detail far better than bilinear, see
     *  notes/kx-fidelity.md]. Falls back to bilinear within 2 px of the border. */
    static void demosaic(int[] raw, int w, int h, int x, int y, int[] colorAt, int[] rgb) {
        if (!mhc || x < 2 || y < 2 || x >= w - 2 || y >= h - 2) { bilinear(raw, w, h, x, y, colorAt, rgb); return; }
        int i = y * w + x, c = colorAt[(y & 1) * 2 + (x & 1)], v = raw[i];
        int n = raw[i - w], s = raw[i + w], we = raw[i - 1], e = raw[i + 1];
        int nn = raw[i - 2 * w], ss = raw[i + 2 * w], ww = raw[i - 2], ee = raw[i + 2];
        int nw = raw[i - w - 1], ne = raw[i - w + 1], sw = raw[i + w - 1], se = raw[i + w + 1];
        if (c == 1) {
            int ch = colorAt[(y & 1) * 2 + ((x + 1) & 1)];          // colour of the horizontal neighbours
            int dg = nw + ne + sw + se;
            int hor = (10 * v + 8 * (we + e) - 2 * dg - 2 * (ww + ee) + (nn + ss) + 8) >> 4;   // colour in this row
            int ver = (10 * v + 8 * (n + s) - 2 * dg - 2 * (nn + ss) + (ww + ee) + 8) >> 4;    // colour in this column
            rgb[1] = v;
            if (ch == 0) { rgb[0] = clamp12(hor); rgb[2] = clamp12(ver); } else { rgb[2] = clamp12(hor); rgb[0] = clamp12(ver); }
        } else {
            int g = (8 * v + 4 * (n + s + we + e) - 2 * (nn + ss + ww + ee) + 8) >> 4;
            int o = (12 * v + 4 * (nw + ne + sw + se) - 3 * (nn + ss + ww + ee) + 8) >> 4;
            rgb[c] = v; rgb[1] = clamp12(g); rgb[2 - c] = clamp12(o);
        }
    }
    static void bilinear(int[] raw, int w, int h, int x, int y, int[] colorAt, int[] rgb) {   // bilinear (MODELLED)
        int c = colorAt[(y & 1) * 2 + (x & 1)];
        int v = raw[y * w + x];
        int xm = x > 0 ? x - 1 : x + 1, xp = x < w - 1 ? x + 1 : x - 1, ym = y > 0 ? y - 1 : y + 1, yp = y < h - 1 ? y + 1 : y - 1;
        int r1 = KxImageFx.round ? 1 : 0, r2 = KxImageFx.round ? 2 : 0;   // fidelity: round the averages (-DipRound)
        int hv = (raw[y * w + xm] + raw[y * w + xp] + r1) >> 1, vv = (raw[ym * w + x] + raw[yp * w + x] + r1) >> 1;
        int dg = (raw[ym * w + xm] + raw[ym * w + xp] + raw[yp * w + xm] + raw[yp * w + xp] + r2) >> 2;
        if (c == 1) {
            int ch = colorAt[(y & 1) * 2 + ((x + 1) & 1)];          // colour of the horizontal neighbours
            rgb[1] = v;
            if (ch == 0) { rgb[0] = hv; rgb[2] = vv; } else { rgb[2] = hv; rgb[0] = vv; }
        } else {
            rgb[c] = v; rgb[1] = (hv + vv + r1) >> 1; rgb[2 - c] = dg;
        }
    }
    static String guessCfa(int[] raw, int w, int h) {
        long[] s = new long[4]; long n = 0;
        for (int y = h / 4; y < 3 * h / 4; y += 2) for (int x = w / 4; x < 3 * w / 4; x += 2) {
            s[0] += raw[y * w + x]; s[1] += raw[y * w + x + 1]; s[2] += raw[(y + 1) * w + x]; s[3] += raw[(y + 1) * w + x + 1]; n++;
        }
        // greens: the diagonal pair that is closest; of the others, the darker one is R (WB-ed later, daylight)
        boolean diag03 = Math.abs(s[0] - s[3]) < Math.abs(s[1] - s[2]);
        String p;
        if (diag03) p = s[1] < s[2] ? "GRBG" : "GBRG";
        else p = s[0] < s[3] ? "RGGB" : "BGGR";
        System.out.printf("IPU: CFA guess %s from means %d %d %d %d%n", p, s[0] / n, s[1] / n, s[2] / n, s[3] / n);
        return p;
    }
    byte[] lut(int a) { byte[] b = new byte[4096]; for (int i = 0; i < 4096; i++) b[i] = (byte) mem.loadUnsigned8(a + i, null); return b; }
    static boolean nonZero(byte[] b) { for (byte x : b) if (x != 0) return true; return false; }
    static byte[] defaultLut() {
        byte[] b = new byte[4096];
        for (int i = 0; i < 4096; i++) b[i] = (byte) clamp8((int) Math.round(255 * Math.pow(i / 4095.0, 1 / 2.2)));
        return b;
    }
    void logUnmodelled() {
        StringBuilder sb = new StringBuilder();
        int a0 = r16(0x4010A000); boolean flat = true;
        for (int i = 0; i < 4096; i++) if (r16(0x4010A000 + 2 * i) != a0) { flat = false; break; }
        if (!flat || a0 != 0x800 && a0 != 0) sb.append(String.format(" A000-LUT(%s,first=%X)", flat ? "flat" : "varying", a0));
        for (int o : new int[]{0x500, 0x560, 0x180, 0x300, 0x700, 0x800, 0x900, 0xC00, 0xD00, 0xF00})
            if (r16(P + o) != 0 || r16(P + o + 2) != 0) sb.append(String.format(" %03X=%04X,%04X", o, r16(P + o), r16(P + o + 2)));
        if (sb.length() > 0) System.out.println("IPU: programmed but not modelled:" + sb);
    }
    void dumpPng(int oy, int oys, int ocb, int ocr, int ocs, int w, int h, boolean c444, String name) {
        try {
            int step = Math.max(1, w / 1024);
            int pw = w / step, ph = h / step;
            java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(pw, ph, java.awt.image.BufferedImage.TYPE_INT_RGB);
            for (int y = 0; y < ph; y++) for (int x = 0; x < pw; x++) {
                int sx = x * step, sy = y * step, cx = c444 ? sx : sx >> 1;
                int Y = mem.loadUnsigned8(oy + sy * oys + sx, null), U = mem.loadUnsigned8(ocb + sy * ocs + cx, null) - 128, V = mem.loadUnsigned8(ocr + sy * ocs + cx, null) - 128;
                img.setRGB(x, y, clamp8((int) (Y + 1.402 * V)) << 16 | clamp8((int) (Y - 0.344 * U - 0.714 * V)) << 8 | clamp8((int) (Y + 1.772 * U)));
            }
            java.io.File f = new java.io.File(KxBoot.OUT, String.format("%s_%02d_%dx%d.png", name, jobs, w, h));
            f.getParentFile().mkdirs();
            javax.imageio.ImageIO.write(img, "png", f);
            System.out.println("IPU: preview " + f);
        } catch (Exception e) { System.out.println("IPU preview failed: " + e); }
    }
    static int clamp12(int v) { return v < 0 ? 0 : v > 4095 ? 4095 : v; }
    static int clamp8(int v) { return v < 0 ? 0 : v > 255 ? 255 : v; }
}
