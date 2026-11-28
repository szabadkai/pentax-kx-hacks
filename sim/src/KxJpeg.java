import com.nikonhacker.emu.memory.DebuggableMemory;
import com.nikonhacker.emu.memory.listener.MemoryActivityListener;

import java.io.ByteArrayOutputStream;

/**
 * JPEG codec 0x40030000 (unit 0) / 0x40150000 (unit 1): encode (both units) and decode (playback, unit 0; see
 * decode() below; the Nikon FrJpegCodec is no longer consulted, -DjpegNikon=true restores it). Register use as the K-x driver programs it (encode start 0x103ED9DC, quant/Huffman load
 * 0x103EE4B0 / 0x103EF5A2, ISRs 0x103ECFB8 / 0x103ED096; see notes/kx-capture-develop.md):
 *
 *   core (8-bit): +0x00 mode (bits 2..0 sampling code, bit 3 = decode family (header parse /
 *                 decode: 0x88/0x89), bit 4 (Nikon decode paths), bit 5 = job+0x2C, bit 7), +0x01 core start
 *                 (1 = go; 4, 0x80, 2 = other control writes), +0x05/06 job+0x16 = restart interval in MCUs,
 *                 +0x07/08 height, +0x09/0A width, +0x0B..0D compressed byte count (read),
 *                 +0x0E core irq enable, +0x0F core irq status (writing 0 clears), +0x10 low nibble = decode
 *                 error code (0x1052F494), +0x12 decode output chroma format (2 = 4:2:0)
 *   tables:       +0x100/+0x140/+0x180/+0x1C0 quant tables 0..3, 64 bytes, NATURAL order (firmware writes
 *                 IJG-scaled 0x105E9888/0x105E98C8 in natural order);
 *                 +0x200/210/220/230 = DC-lum bits/vals, AC-lum bits/vals; +0x300/310/320/330 = chroma
 *   control:      +0x400 bit 14 = clock/power on (reads back with bit 15 = ready), bit 12 = enable;
 *                 +0x402 high byte irq enable (mask 0xBD00) / low byte status (mask 0xBD, W1C);
 *                 +0x40A bit 15 = soft reset (pulse)
 *   DMA:          +0xF00 bit 14 = DMA run, bits 5..4 = scale 1/2^n (encode: the DMA decimates the F04 x F06 source
 *                 to the core size +0x09/+0x07; the services' 1/8 trial encodes), bits 9..8 = job+0x28;
 *                 +0xF02 Y line width (stride), +0xF04/F06 width/height, +0xF08 CbCr stride,
 *                 +0xF10/F14/F18 Y/Cb/Cr plane (physical), +0xF20 bit 14 = second DMA run,
 *                 +0xF24 bitstream buffer size in 512-byte pages, +0xF28 bitstream address (physical),
 *                 +0xFF4 DMA irq enable (mask 0xF000), +0xFF6 DMA irq status (W1C)
 *
 * Encoding (MODELLED): a baseline sequential JPEG with the programmed quant and Huffman tables, written to
 * the bitstream address as a complete stream (SOI DQT SOF0 DHT SOS ... EOI). Whether the hardware emits the
 * markers itself or only the scan is NOT known; -DjpegScanOnly=true writes only the entropy-coded data.
 * Sampling: mode bits 2..0 = 1 -> 4:2:2 (H2V1), 2 -> 4:2:0, 0 -> 4:4:4, 3 -> grey (guessed mapping; the
 * driver writes 1 when job+0x28 == 1, else 2). When the chroma stride is at least the Y stride, 4:4:4 planes.
 * Restart interval: +0x05/06 (job+0x16) != 0 -> DRI segment after the DQTs and RSTn every that many MCUs, as in
 * the camera's own full-size JPEG (PEF preview: DRI 4, 4:2:2). -DjpegRst=false ignores it.
 * Completion: after -DjpegEncDelay steps (default 20000) the enabled core bits and 0x402 bit 7 (done; byte
 * count at +0x0B..0D) are set and the aggregator source bit is raised: FR 40, word 0x580 bit 9 (unit 0) /
 * bit 10 (unit 1) (dispatcher 0x103ED296). Buffer full (stream > +0xF24 x 512): the stream is cut at the buffer
 * end and ONLY 0xFF6 bit 13 is raised (no done bit); the firmware's handlers (0x103ED6CC unit 0, 0x103EEF92
 * unit 1) stop the codec and report size 0, and the JPEG services (0x103AE51E / 0x103AF2F4) re-encode at
 * quality - 2.00 until it fits. -DjpegOverflow=false restores the old silent truncation.
 */
public class KxJpeg implements MemoryActivityListener, KxFastMem.Paged {
    final DebuggableMemory mem;
    final int base, unit;
    final long delay;
    boolean pending, owned;          // owned: an encode was started on this unit (we answer status loads)
    long due; int jobs;
    int coreSt, dmaSt, ctlSt;         // status bits
    int bytes;                        // last compressed size
    boolean overflow;                 // last encode did not fit the bitstream buffer (+0xF24 pages)
    int dec = 1;                      // DMA decimation of the source planes for this job (scaled encode)
    static final boolean scaleOn = !"false".equals(System.getProperty("jpegScale"));   // -DjpegScale=false: old top-left crop for scaled encodes
    static final boolean rstOn = !"false".equals(System.getProperty("jpegRst"));   // -DjpegRst=false: ignore +0x05/06
    static final boolean overflowIrq = !"false".equals(System.getProperty("jpegOverflow"));   // -DjpegOverflow=false: old silent truncation
    KxDevices.Aggregator agg;
    MemoryActivityListener nikon;     // unit 0: the Nikon FrJpegCodec listener (decode), reached only through us
    static KxJpeg last;
    static int decodes; static final java.util.Set<String> decodedSizes = new java.util.LinkedHashSet<>();   // for expect-decoded
    // The Nikon FrJpegCodec (unit 0) decodes on +0x404 commands 0x8000/0x2000, which the K-x driver never issues
    // (it only writes 0x404 = 0x800 at power-up); its register view also shadowed F00/F20/+0x07..0A, so the
    // driver's read-modify-writes lost bits. Decode is modelled here; -DjpegNikon=true restores the forwarding.
    static final boolean useNikon = Boolean.getBoolean("jpegNikon");
    int dbg = Integer.getInteger("jpegDbg", 0);               // for the develop harness
    String lastFile;

    KxJpeg(DebuggableMemory mem, int base, long delay) {
        this.mem = mem; this.base = base; this.unit = base == 0x40150000 ? 1 : 0; this.delay = delay;
    }
    static void install(DebuggableMemory mem, KxDevices.Aggregator agg, java.util.List<KxJpeg> out, MemoryActivityListener nikonUnit0) {
        long d = Long.getLong("jpegEncDelay", 20_000);
        for (int b : new int[]{0x40030000, 0x40150000}) {
            KxJpeg j = new KxJpeg(mem, b, d);
            if (b == 0x40030000 && useNikon) j.nikon = nikonUnit0;   // see useNikon
            j.agg = agg;
            agg.line0.add(j::src);
            mem.addActivityListener(j);
            out.add(j);
        }
    }
    int src() { return irq() ? (unit == 0 ? 0x200 : 0x400) : 0; }
    boolean irq() {
        int core = coreSt & r8(0x0E), ctl = ctlSt & ((r16(0x402) >> 8) & 0xBD), dma = dmaSt & r16(0xFF4) & 0xF000;
        if ((core | ctl | dma) != 0 && dbg-- > 0) System.out.printf("JPEG%d irq pending: core %02X ctl %02X dma %04X (pc=%08X)%n", unit, core, ctl, dma, KxDevices.cpu.pc);
        return core != 0 || ctl != 0 || dma != 0;
    }
    int r8(int o) { return mem.loadUnsigned8(base + o, null); }
    int r16(int o) { return mem.loadUnsigned16(base + o, null); }
    int r32(int o) { return mem.load32(base + o, null); }
    static int ram(int phys) { return (phys & 0x0FFFFFFF) | 0xC0000000; }

    void tick() {
        if (!pending || KxBoot.step < due) return;
        pending = false;
        if (job != 0) { decodeDone(); return; }
        if (overflow && overflowIrq) {
            // bitstream buffer full: the DMA side raises 0xFF6 bit 13 and the codec stops; there is no "done"
            // (0x402 bit 7). Event handlers 0x103ED6CC (unit 0) / 0x103EEF92 (unit 1) then stop the codec and
            // post 0xE00002 / 0x02060002, whose listener stores size 0 -> the service re-encodes at a lower quality.
            dmaSt |= 0x2000;
        } else {
            coreSt |= r8(0x0E) | 0x40;
            ctlSt |= ((r16(0x402) >> 8) & 0xBD) | 0x80;   // 0x402 bit 7 = encode done (byte count at +0x0B..0D)
        }
        mem.store8(base + 0x01, 0, null);
        if (agg != null) agg.update();
        System.out.printf("JPEG%d encode #%d %s step=%d (irq %s)%n", unit, jobs, overflow && overflowIrq ? "BUFFER FULL" : "done",
                KxBoot.step, irq() ? "raised" : "not enabled");
    }

    // ---- listener -------------------------------------------------------------------------------
    public boolean matches(int a) { return (a & 0xFFFFF000) == base; }
    public boolean coversPage(int page) { return page == base >>> 16; }
    public boolean isReadOnly() { return false; }
    static final boolean trace = Boolean.getBoolean("jpegTrace");   // -DjpegTrace=true: log register accesses (not the tables)
    void tr(String k, int a, int v) {
        int o = a - base;
        if (trace && (o < 0x100 || o >= 0x400)) System.out.printf("JPEG%d %s +%03X %X pc=%08X step=%d%n", unit, k, o, v, KxDevices.cpu.pc, KxBoot.step);
    }
    public Byte onLoadData8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {
        Byte r = load8(p, a, v, s); if (trace) tr("r8 ", a, r != null ? r & 0xFF : v & 0xFF); return r;
    }
    public Integer onLoadData16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
        Integer r = load16(p, a, v, s); if (trace) tr("r16", a, r != null ? r : v); return r;
    }
    public Integer onLoadData32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
        Integer r = load32(p, a, v, s); if (trace) tr("r32", a, r != null ? r : v); return r;
    }
    Byte load8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {
        int o = a - base;
        if (!owned) return nikon != null ? nikon.onLoadData8(p, a, v, s) : null;
        if (o == 0x0F) return (byte) coreSt;
        if (o == 0x0B) return (byte) (bytes >> 16);
        if (o == 0x0C) return (byte) (bytes >> 8);
        if (o == 0x0D) return (byte) bytes;
        if (o < 0x10) return null;   // mode, sizes: what the firmware (or the decode model) wrote, not the Nikon codec's view
        return nikon != null ? nikon.onLoadData8(p, a, v, s) : null;
    }
    Integer load16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
        int o = a - base;
        if (o == 0x400 && (nikon == null || owned)) { int x = r16(0x400); return (x & 0x4000) != 0 ? x | 0x8000 : x; }
        if (!owned) return nikon != null ? nikon.onLoadData16(p, a, v, s) : null;
        if (o == 0x402) return (r16(0x402) & 0xFF00) | ctlSt;
        if (o == 0xFF6) return dmaSt;
        return nikon != null ? nikon.onLoadData16(p, a, v, s) : null;
    }
    Integer load32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
        int o = a - base;
        if (!owned || o != 0xF2C) return nikon != null ? nikon.onLoadData32(p, a, v, s) : null;
        return bytes;
    }
    public void onLoadInstruction8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {}
    public void onLoadInstruction16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
    public void onLoadInstruction32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
    public void onStore8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {
        if (trace) tr("w8 ", a, v & 0xFF);
        if (nikon != null) nikon.onStore8(p, a, v, s);
        int o = a - base, x = v & 0xFF;
        if (o == 0x0F) { coreSt &= x; if (agg != null) agg.update(); }
        else if (o == 0x01 && x == 1) {
            int mode = r8(0x00);
            if ((mode & 0x10) != 0) { owned = false; return; }   // (the store already went to the Nikon model)   // decode: leave it to the Nikon codec (unit 0)
            owned = true;
            if ((mode & 0x08) != 0 && decOn) decode(); else { job = 0; encode(); }
        }
    }
    public void onStore16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
        if (trace) tr("w16", a, v & 0xFFFF);
        if (nikon != null) nikon.onStore16(p, a, v, s);
        int o = a - base;
        if (o == 0x402) { ctlSt &= ~(v & 0xBD); if (agg != null) agg.update(); }
        else if (o == 0xFF6) { dmaSt &= ~(v & 0xF000); if (agg != null) agg.update(); }
        else if (o == 0x404 && (v & 0xA000) != 0) owned = false;   // Nikon decode commands 0x8000/0x2000
        else if (o == 0xFF4 || o == 0x40A) { if (agg != null) agg.update(); }
    }
    public void onStore32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { if (trace) tr("w32", a, v); if (nikon != null) nikon.onStore32(p, a, v, s); }

    // ---- encoder --------------------------------------------------------------------------------
    void encode() {
        jobs++; overflow = false;
        int mode = r8(0x00);
        int w = r8(0x09) << 8 | r8(0x0A), h = r8(0x07) << 8 | r8(0x08);
        if (w == 0 || h == 0) { w = r16(0xF04); h = r16(0xF06); }
        int ys = r16(0xF02), cs = r16(0xF08);
        int ya = ram(r32(0xF10)), cba = ram(r32(0xF14)), cra = ram(r32(0xF18)), out = ram(r32(0xF28));
        int maxBytes = (r32(0xF24) & 0x7FFFF) << 9;
        int samp = mode & 7;
        int hs, vs;                                       // chroma subsampling factors
        if (samp == 3) { hs = 0; vs = 0; }                // grey
        else if (samp == 2) { hs = 2; vs = 2; }
        else if (samp == 1) { hs = 2; vs = 1; }
        else { hs = 1; vs = 1; }
        if (hs == 2 && cs >= ys && ys > 0) { hs = 1; vs = 1; }   // full-width chroma planes -> 4:4:4
        // scaled encode: +0xF00 bits 5..4 = scale code (job+0x25); the DMA reads the full F04 x F06 planes and the core
        // codes width/2^code x height/2^code (the services' 1/8 trial encodes, 536x356 from 4288x2848) [C regs; box filter M]
        int sc = (r16(0xF00) >> 4) & 3;
        dec = scaleOn && sc > 0 && r16(0xF04) > w ? 1 << sc : 1;
        System.out.printf("JPEG%d encode #%d pc=%08X step=%d: %dx%d mode=%02X samp=%s Y=%08X/%d Cb=%08X Cr=%08X/%d -> %08X (max %d bytes) q0[0]=%d q1[0]=%d ri=%d%s%n",
                unit, jobs, KxDevices.cpu.pc, KxBoot.step, w, h, mode, hs == 0 ? "grey" : hs + "x" + vs, ya, ys, cba, cra, cs, out, maxBytes,
                r8(0x100), r8(0x140), r8(0x05) << 8 | r8(0x06), dec > 1 ? " scaled 1/" + dec + " from " + r16(0xF04) + "x" + r16(0xF06) : "");
        if (w <= 0 || h <= 0 || w > 8192 || h > 8192 || ys <= 0) { System.out.println("JPEG encode: bad geometry, nothing written"); fin(); return; }
        int[][] q = new int[2][64];
        for (int t = 0; t < 2; t++) for (int i = 0; i < 64; i++) { q[t][i] = r8(0x100 + 0x40 * t + i); if (q[t][i] == 0) q[t][i] = 1; }
        Huff dcL = huff(0x200, 0x210), acL = huff(0x220, 0x230), dcC = huff(0x300, 0x310), acC = huff(0x320, 0x330);
        int ri = rstOn ? (r8(0x05) << 8 | r8(0x06)) : 0;   // restart interval in MCUs (job+0x16; the camera's own JPEGs use DRI 4)
        byte[] jpg = encodeJpeg(w, h, hs, vs, ya, ys, cba, cra, cs, q, dcL, acL, dcC, acC,
                Boolean.getBoolean("jpegScanOnly"), ri);
        int n = jpg.length;
        overflow = maxBytes > 0 && n > maxBytes;
        if (overflow) { System.out.printf("JPEG encode: %d bytes exceed buffer %d: buffer full (DMA status bit 13)%n", n, maxBytes); n = maxBytes; }
        for (int i = 0; i < n; i++) mem.store8(out + i, jpg[i], null);
        bytes = n;
        System.out.printf("JPEG%d encode #%d: %d bytes written to %08X%n", unit, jobs, n, out);
        if (Boolean.parseBoolean(System.getProperty("jpegDump", "true"))) {
            try {
                java.io.File f = new java.io.File(KxBoot.OUT, String.format("jpeg%d_enc%02d_%dx%d.jpg", unit, jobs, w, h));
                f.getParentFile().mkdirs();
                java.nio.file.Files.write(f.toPath(), java.util.Arrays.copyOf(jpg, n));
                lastFile = f.getPath();
                System.out.println("JPEG encode: host copy " + f);
            } catch (java.io.IOException e) { System.out.println("JPEG dump failed: " + e); }
        }
        last = this;
        fin();
    }
    void fin() { pending = true; due = KxBoot.step + delay; }

    // ---- decoder (playback) -----------------------------------------------------------------------
    // The K-x drives decode without the Nikon +0x404 commands: driver 0x103EDE9A (unit 0, drv+0x34 = 2) programs
    // mode 0x88 (bit 3 + bit 7), +0x12 = 2, F28/F24 = the JPEG in SDRAM and its size in 512-byte pages, F20 = 0x4000,
    // F00 bit 0, enables 0x402 0x81, 0xFF4 0x4000, core 0x0E 0xCC, and writes +0x01 = 1. [C, trace]
    // Event handler 0x103ED6CC (mode 2): core 0x0F bit 3 = header parsed -> it reads +0x07/08 height, +0x09/0A width,
    // mode bits 2..0 = sampling code (0x1052F150), +0x0B..0D, stops the codec and posts 0xE00005;
    // 0x402 bit 7 + core bit 6 or 7 = decode done -> 0xE00003; core bit 2, core bit 5, 0xFF6 bit 14 = errors (0xE00004).
    static final boolean decOn = !"false".equals(System.getProperty("jpegDecode"));
    int job;                          // 0 encode, 1 header parse, 2 full decode, -1 failed
    int decW, decH, decSamp, decHdr; String decErr;

    /** Parse the stream at F28 (F24 pages): SOF dims + sampling, header length (up to the scan). */
    boolean parseHeader(byte[] d) {
        decErr = null; decW = decH = 0;
        if (d.length < 4 || (d[0] & 0xFF) != 0xFF || (d[1] & 0xFF) != 0xD8) { decErr = "no SOI"; return false; }
        int i = 2;
        while (i + 4 <= d.length) {
            if ((d[i] & 0xFF) != 0xFF) { decErr = String.format("no marker at +%X", i); return false; }
            int m = d[i + 1] & 0xFF;
            if (m == 0xFF) { i++; continue; }
            int len = (d[i + 2] & 0xFF) << 8 | (d[i + 3] & 0xFF);
            if (m == 0xC0 || m == 0xC1) {
                decH = (d[i + 5] & 0xFF) << 8 | (d[i + 6] & 0xFF); decW = (d[i + 7] & 0xFF) << 8 | (d[i + 8] & 0xFF);
                int nc = d[i + 9] & 0xFF, hv = d[i + 11] & 0xFF;
                decSamp = nc == 1 ? 3 : hv == 0x21 ? 1 : hv == 0x22 ? 2 : hv == 0x11 ? 0 : 1;
            } else if (m >= 0xC2 && m <= 0xCF && m != 0xC4 && m != 0xC8 && m != 0xCC) { decErr = String.format("SOF%X not baseline", m - 0xC0); return false; }
            else if (m == 0xDA) { decHdr = i + 2 + len; return decW > 0 && decH > 0 || (decErr = "SOS before SOF") == null; }
            i += 2 + len;
        }
        decErr = "no SOS in buffer"; return false;
    }

    void decode() {
        jobs++;
        int in = ram(r32(0xF28)), max = (r32(0xF24) & 0x7FFFF) << 9;
        boolean full = (r16(0xF00) & 0x4000) != 0;   // output DMA run: a real decode (else header parse only) [G]
        byte[] d = new byte[Math.max(0, Math.min(max, 16 << 20))];
        for (int i = 0; i < d.length; i++) d[i] = (byte) mem.loadUnsigned8(in + i, null);
        boolean ok = parseHeader(d);
        job = !ok ? -1 : full ? 2 : 1;
        if (!ok) mem.store8(base + 0x10, 1, null);   // error code register (+0x10 & 0xF, read by 0x103EE3A8) [G value]
        else mem.store8(base + 0x10, 0, null);
        System.out.printf("JPEG%d %s #%d pc=%08X step=%d: %08X max %d bytes, F00=%04X F20=%04X mode=%02X -> %s%n", unit, full ? "decode" : "header",
                jobs, KxDevices.cpu.pc, KxBoot.step, in, max, r16(0xF00), r16(0xF20), r8(0x00),
                ok ? String.format("%dx%d samp code %d, header %d bytes", decW, decH, decSamp, decHdr) : "ERROR " + decErr);
        if (job == 2 && !writePlanes(d)) job = -1;
        fin();
    }

    void decodeDone() {
        if (job < 0) coreSt |= (r8(0x0E) & 0x04) != 0 ? 0x04 : 0x20;   // error: core bit 2 (header job, 0xE00004 code 0x10) or bit 5 (decode job, code 0xD) [G]
        else {
            mem.store8(base + 0x07, decH >> 8, null); mem.store8(base + 0x08, decH, null);
            mem.store8(base + 0x09, decW >> 8, null); mem.store8(base + 0x0A, decW, null);
            mem.store8(base + 0x00, (r8(0x00) & ~7) | decSamp, null);
            bytes = decHdr;
            if (job == 1) coreSt |= 0x08;            // header parsed
            else { coreSt |= 0x40; ctlSt |= 0x80; }  // decode done (0x402 bit 7 + core bit 6)
        }
        mem.store8(base + 0x01, 0, null);
        if (agg != null) agg.update();
        System.out.printf("JPEG%d %s #%d done step=%d core=%02X ctl=%02X (irq %s)%n", unit, job == 2 ? "decode" : job == 1 ? "header" : "decode error",
                jobs, KxBoot.step, coreSt, ctlSt, irq() ? "raised" : "not enabled");
    }

    /** Full decode: ImageIO raw YCbCr raster (no colour conversion, chroma upsampled), optional 1/2^n box scale
     *  (F00 bits 5..4), written as planes: Y at F10 (stride F02), Cb/Cr at F14/F18 (stride F08), chroma width from
     *  the stride ratio, chroma height halved when +0x12 == 2 (4:2:0; the playback buffers are sized for it) [M]. */
    boolean writePlanes(byte[] d) {
        java.awt.image.Raster ras;
        try (javax.imageio.stream.ImageInputStream iis = javax.imageio.ImageIO.createImageInputStream(new java.io.ByteArrayInputStream(d))) {
            javax.imageio.ImageReader rd = javax.imageio.ImageIO.getImageReadersByFormatName("jpeg").next();
            rd.setInput(iis, true, true);
            ras = rd.readRaster(0, null);
            rd.dispose();
        } catch (Exception e) { decErr = "ImageIO: " + e; System.out.println("JPEG decode: " + decErr); return false; }
        int sc = (r16(0xF00) >> 4) & 3, f = 1 << sc;
        int W = ras.getWidth(), H = ras.getHeight(), nb = ras.getNumBands();
        int ow = Math.min((W + f - 1) / f, r16(0xF04) > 0 ? r16(0xF04) : 1 << 16), oh = Math.min((H + f - 1) / f, r16(0xF06) > 0 ? r16(0xF06) : 1 << 16);
        int ys = r16(0xF02), cs = r16(0xF08), fmt = r8(0x12);
        int ya = ram(r32(0xF10)), cba = ram(r32(0xF14)), cra = ram(r32(0xF18));
        int ch = ys > 0 && cs * 2 <= ys ? 2 : 1, cv = fmt == 2 ? 2 : 1;   // chroma decimation
        int[][] pl = new int[3][];
        for (int b = 0; b < 3; b++) pl[b] = nb == 1 && b > 0 ? null : ras.getSamples(0, 0, W, H, Math.min(b, nb - 1), (int[]) null);
        for (int y = 0; y < oh; y++) for (int x = 0; x < ow; x++) mem.store8(ya + y * ys + x, box(pl[0], W, H, x * f, y * f, f, f), null);
        int cw = (ow + ch - 1) / ch, chh = (oh + cv - 1) / cv;
        for (int y = 0; y < chh; y++) for (int x = 0; x < cw; x++) {
            mem.store8(cba + y * cs + x, pl[1] == null ? 128 : box(pl[1], W, H, x * f * ch, y * f * cv, f * ch, f * cv), null);
            mem.store8(cra + y * cs + x, pl[2] == null ? 128 : box(pl[2], W, H, x * f * ch, y * f * cv, f * ch, f * cv), null);
        }
        decodes++; decodedSizes.add(W + "x" + H);
        System.out.printf("JPEG%d decode #%d: %dx%d (%d bands) -> %dx%d 1/%d, Y %08X/%d, Cb %08X Cr %08X /%d chroma %dx%d (+0x12=%d)%n",
                unit, jobs, W, H, nb, ow, oh, f, ya, ys, cba, cra, cs, cw, chh, fmt);
        return true;
    }
    static int box(int[] p, int W, int H, int x0, int y0, int bw, int bh) {
        int s = 0, n = 0;
        for (int y = y0; y < Math.min(y0 + bh, H); y++) for (int x = x0; x < Math.min(x0 + bw, W); x++) { s += p[y * W + x]; n++; }
        return n == 0 ? 128 : (s + n / 2) / n;
    }

    static final int[] ZZ = {0, 1, 8, 16, 9, 2, 3, 10, 17, 24, 32, 25, 18, 11, 4, 5, 12, 19, 26, 33, 40, 48, 41, 34, 27, 20, 13, 6, 7, 14, 21,
            28, 35, 42, 49, 56, 57, 50, 43, 36, 29, 22, 15, 23, 30, 37, 44, 51, 58, 59, 52, 45, 38, 31, 39, 46, 53, 60, 61, 54, 47, 55, 62, 63};

    static class Huff {
        int[] bits = new int[16]; int[] vals; int[] code = new int[256], size = new int[256]; boolean ok;
    }
    /** Huffman table from the register file: 16 code-length counts then the symbol values. */
    Huff huff(int bitsOff, int valsOff) {
        Huff t = new Huff(); int n = 0;
        for (int i = 0; i < 16; i++) { t.bits[i] = r8(bitsOff + i); n += t.bits[i]; }
        if (n == 0 || n > 256) {   // not programmed: standard Annex K table (logged)
            System.out.printf("JPEG%d: Huffman table at +%X empty, using the standard one%n", unit, bitsOff);
            return stdHuff(bitsOff);
        }
        t.vals = new int[n];
        for (int i = 0; i < n; i++) t.vals[i] = r8(valsOff + i);
        build(t);
        return t;
    }
    static Huff stdHuff(int off) {
        int[][] B = {{0, 1, 5, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0}, {0, 2, 1, 3, 3, 2, 4, 3, 5, 5, 4, 4, 0, 0, 1, 0x7d},
                {0, 3, 1, 1, 1, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0}, {0, 2, 1, 2, 4, 4, 3, 4, 7, 5, 4, 4, 0, 1, 2, 0x77}};
        int k = (off == 0x200 ? 0 : off == 0x220 ? 1 : off == 0x300 ? 2 : 3);
        Huff t = new Huff(); t.bits = B[k];
        if (k == 0 || k == 2) { t.vals = new int[12]; for (int i = 0; i < 12; i++) t.vals[i] = i; }
        else {
            // standard AC tables (JPEG Annex K.3)
            int[] lum = {0x01, 0x02, 0x03, 0x00, 0x04, 0x11, 0x05, 0x12, 0x21, 0x31, 0x41, 0x06, 0x13, 0x51, 0x61, 0x07, 0x22, 0x71, 0x14, 0x32, 0x81, 0x91, 0xa1, 0x08,
                    0x23, 0x42, 0xb1, 0xc1, 0x15, 0x52, 0xd1, 0xf0, 0x24, 0x33, 0x62, 0x72, 0x82, 0x09, 0x0a, 0x16, 0x17, 0x18, 0x19, 0x1a, 0x25, 0x26, 0x27, 0x28,
                    0x29, 0x2a, 0x34, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3a, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48, 0x49, 0x4a, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59,
                    0x5a, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69, 0x6a, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7a, 0x83, 0x84, 0x85, 0x86, 0x87, 0x88, 0x89,
                    0x8a, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9a, 0xa2, 0xa3, 0xa4, 0xa5, 0xa6, 0xa7, 0xa8, 0xa9, 0xaa, 0xb2, 0xb3, 0xb4, 0xb5, 0xb6,
                    0xb7, 0xb8, 0xb9, 0xba, 0xc2, 0xc3, 0xc4, 0xc5, 0xc6, 0xc7, 0xc8, 0xc9, 0xca, 0xd2, 0xd3, 0xd4, 0xd5, 0xd6, 0xd7, 0xd8, 0xd9, 0xda, 0xe1, 0xe2,
                    0xe3, 0xe4, 0xe5, 0xe6, 0xe7, 0xe8, 0xe9, 0xea, 0xf1, 0xf2, 0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8, 0xf9, 0xfa};
            int[] chr = {0x00, 0x01, 0x02, 0x03, 0x11, 0x04, 0x05, 0x21, 0x31, 0x06, 0x12, 0x41, 0x51, 0x07, 0x61, 0x71, 0x13, 0x22, 0x32, 0x81, 0x08, 0x14, 0x42, 0x91,
                    0xa1, 0xb1, 0xc1, 0x09, 0x23, 0x33, 0x52, 0xf0, 0x15, 0x62, 0x72, 0xd1, 0x0a, 0x16, 0x24, 0x34, 0xe1, 0x25, 0xf1, 0x17, 0x18, 0x19, 0x1a, 0x26,
                    0x27, 0x28, 0x29, 0x2a, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3a, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48, 0x49, 0x4a, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58,
                    0x59, 0x5a, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69, 0x6a, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7a, 0x82, 0x83, 0x84, 0x85, 0x86, 0x87,
                    0x88, 0x89, 0x8a, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9a, 0xa2, 0xa3, 0xa4, 0xa5, 0xa6, 0xa7, 0xa8, 0xa9, 0xaa, 0xb2, 0xb3, 0xb4,
                    0xb5, 0xb6, 0xb7, 0xb8, 0xb9, 0xba, 0xc2, 0xc3, 0xc4, 0xc5, 0xc6, 0xc7, 0xc8, 0xc9, 0xca, 0xd2, 0xd3, 0xd4, 0xd5, 0xd6, 0xd7, 0xd8, 0xd9, 0xda,
                    0xe2, 0xe3, 0xe4, 0xe5, 0xe6, 0xe7, 0xe8, 0xe9, 0xea, 0xf2, 0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8, 0xf9, 0xfa};
            t.vals = k == 1 ? lum : chr;
        }
        build(t);
        return t;
    }
    static void build(Huff t) {
        int c = 0, k = 0;
        for (int l = 1; l <= 16; l++) {
            for (int i = 0; i < t.bits[l - 1]; i++, k++) { if (k < t.vals.length) { t.code[t.vals[k]] = c; t.size[t.vals[k]] = l; } c++; }
            c <<= 1;
        }
        t.ok = true;
    }

    // bit writer with byte stuffing
    static class BW {
        final ByteArrayOutputStream o = new ByteArrayOutputStream(1 << 20); long acc; int n;
        void put(int code, int len) {
            if (len == 0) return;
            acc = acc << len | (code & ((1L << len) - 1)); n += len;
            while (n >= 8) { int b = (int) (acc >> (n - 8)) & 0xFF; o.write(b); if (b == 0xFF) o.write(0); n -= 8; }
        }
        void flush() { if (n > 0) put(0x7F, 8 - n); }
    }

    byte[] encodeJpeg(int w, int h, int hs, int vs, int ya, int ys, int cba, int cra, int cs, int[][] q,
                      Huff dcL, Huff acL, Huff dcC, Huff acC, boolean scanOnly, int ri) {
        // fetch planes (bulk reads through the CPU view, no listeners)
        byte[] Y = plane(ya, ys, w, h);
        int cw = hs == 0 ? 0 : (w + hs - 1) / hs, ch = vs == 0 ? 0 : (vs == 2 ? (h + 1) / 2 : h);
        byte[] U = hs == 0 ? null : plane(cba, cs, cw, ch), V = hs == 0 ? null : plane(cra, cs, cw, ch);
        ByteArrayOutputStream hdr = new ByteArrayOutputStream();
        int ncomp = hs == 0 ? 1 : 3;
        if (!scanOnly) {
            hdr.write(0xFF); hdr.write(0xD8);
            for (int t = 0; t < (ncomp == 1 ? 1 : 2); t++) {
                hdr.write(0xFF); hdr.write(0xDB); hdr.write(0); hdr.write(67); hdr.write(t);
                for (int i = 0; i < 64; i++) hdr.write(q[t][ZZ[i]]);
            }
            if (ri > 0) { hdr.write(0xFF); hdr.write(0xDD); hdr.write(0); hdr.write(4); hdr.write(ri >> 8); hdr.write(ri); }
            hdr.write(0xFF); hdr.write(0xC0); int l = 8 + 3 * ncomp; hdr.write(l >> 8); hdr.write(l);
            hdr.write(8); hdr.write(h >> 8); hdr.write(h); hdr.write(w >> 8); hdr.write(w); hdr.write(ncomp);
            int mh = ncomp == 1 ? 1 : hs, mv = ncomp == 1 ? 1 : vs;
            hdr.write(1); hdr.write(mh << 4 | mv); hdr.write(0);
            if (ncomp == 3) { hdr.write(2); hdr.write(0x11); hdr.write(1); hdr.write(3); hdr.write(0x11); hdr.write(1); }
            Huff[] tabs = ncomp == 1 ? new Huff[]{dcL, acL} : new Huff[]{dcL, acL, dcC, acC};
            int[] ids = ncomp == 1 ? new int[]{0x00, 0x10} : new int[]{0x00, 0x10, 0x01, 0x11};
            for (int t = 0; t < tabs.length; t++) {
                int n = tabs[t].vals.length;
                hdr.write(0xFF); hdr.write(0xC4); hdr.write((19 + n) >> 8); hdr.write(19 + n); hdr.write(ids[t]);
                for (int i = 0; i < 16; i++) hdr.write(tabs[t].bits[i]);
                for (int i = 0; i < n; i++) hdr.write(tabs[t].vals[i]);
            }
            hdr.write(0xFF); hdr.write(0xDA); l = 6 + 2 * ncomp; hdr.write(l >> 8); hdr.write(l); hdr.write(ncomp);
            hdr.write(1); hdr.write(0x00);
            if (ncomp == 3) { hdr.write(2); hdr.write(0x11); hdr.write(3); hdr.write(0x11); }
            hdr.write(0); hdr.write(63); hdr.write(0);
        }
        BW bw = new BW();
        int mcuW = 8 * (ncomp == 1 ? 1 : hs), mcuH = 8 * (ncomp == 1 ? 1 : vs);
        int[] pred = new int[3];
        int[] blk = new int[64];
        int mcus = ((w + mcuW - 1) / mcuW) * ((h + mcuH - 1) / mcuH), mcu = 0, rst = 0;
        for (int my = 0; my < h; my += mcuH) for (int mx = 0; mx < w; mx += mcuW) {
            if (ri > 0 && mcu > 0 && mcu % ri == 0 && mcu < mcus) {   // RSTn: byte-align with 1 bits, marker, reset DC predictors
                bw.flush(); bw.o.write(0xFF); bw.o.write(0xD0 + (rst++ & 7)); pred[0] = pred[1] = pred[2] = 0;
            }
            mcu++;
            for (int by = 0; by < mcuH; by += 8) for (int bx = 0; bx < mcuW; bx += 8) {
                load(Y, w, h, mx + bx, my + by, blk);
                pred[0] = block(bw, blk, q[0], pred[0], dcL, acL);
            }
            if (ncomp == 3) {
                int cx = mx / hs, cy = my / vs;
                load(U, cw, ch, cx, cy, blk); pred[1] = block(bw, blk, q[1], pred[1], dcC, acC);
                load(V, cw, ch, cx, cy, blk); pred[2] = block(bw, blk, q[1], pred[2], dcC, acC);
            }
        }
        bw.flush();
        ByteArrayOutputStream all = new ByteArrayOutputStream(hdr.size() + bw.o.size() + 2);
        all.write(hdr.toByteArray(), 0, hdr.size());
        all.write(bw.o.toByteArray(), 0, bw.o.size());
        if (!scanOnly) { all.write(0xFF); all.write(0xD9); }
        return all.toByteArray();
    }
    byte[] plane(int a, int stride, int w, int h) {
        byte[] b = new byte[w * h];
        if (dec > 1) {   // box average of dec x dec source pixels
            int n = dec * dec;
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
                int sum = 0, base = a + y * dec * stride + x * dec;
                for (int j = 0; j < dec; j++) for (int i = 0; i < dec; i++) sum += mem.loadUnsigned8(base + j * stride + i, null);
                b[y * w + x] = (byte) ((sum + n / 2) / n);
            }
            return b;
        }
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) b[y * w + x] = (byte) mem.loadUnsigned8(a + y * stride + x, null);
        return b;
    }
    static void load(byte[] p, int w, int h, int x0, int y0, int[] blk) {
        for (int y = 0; y < 8; y++) {
            int yy = Math.min(y0 + y, h - 1);
            for (int x = 0; x < 8; x++) { int xx = Math.min(x0 + x, w - 1); blk[y * 8 + x] = (p[yy * w + xx] & 0xFF) - 128; }
        }
    }
    static final double[][] C = new double[8][8];
    static { for (int u = 0; u < 8; u++) for (int x = 0; x < 8; x++) C[u][x] = (u == 0 ? Math.sqrt(0.125) : 0.5) * Math.cos((2 * x + 1) * u * Math.PI / 16); }
    /** Forward DCT (separable, double), quantise with the natural-order table, Huffman code; returns new DC predictor. */
    static int block(BW bw, int[] blk, int[] q, int pred, Huff dc, Huff ac) {
        double[] t = new double[64]; int[] z = new int[64];
        for (int y = 0; y < 8; y++) for (int u = 0; u < 8; u++) { double s = 0; for (int x = 0; x < 8; x++) s += C[u][x] * blk[y * 8 + x]; t[y * 8 + u] = s; }
        for (int u = 0; u < 8; u++) for (int v = 0; v < 8; v++) { double s = 0; for (int y = 0; y < 8; y++) s += C[v][y] * t[y * 8 + u]; z[v * 8 + u] = (int) Math.round(s / q[v * 8 + u]); }
        int diff = z[0] - pred;
        int cat = bitsOf(diff); bw.put(dc.code[cat], dc.size[cat]); bw.put(mag(diff, cat), cat);
        int run = 0;
        for (int k = 1; k < 64; k++) {
            int c = z[ZZ[k]];
            if (c == 0) { run++; continue; }
            while (run > 15) { bw.put(ac.code[0xF0], ac.size[0xF0]); run -= 16; }
            int s = bitsOf(c), sym = run << 4 | s;
            bw.put(ac.code[sym], ac.size[sym]); bw.put(mag(c, s), s);
            run = 0;
        }
        if (run > 0) bw.put(ac.code[0], ac.size[0]);
        return z[0];
    }
    static int bitsOf(int v) { v = Math.abs(v); int n = 0; while (v != 0) { n++; v >>= 1; } return n; }
    static int mag(int v, int n) { return v >= 0 ? v : v + (1 << n) - 1; }
}
