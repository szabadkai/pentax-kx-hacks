import com.nikonhacker.emu.memory.DebuggableMemory;

/**
 * Agent "nrdist" (2026-11-11): two capture-path image engines that had no model, so captures that use them stalled.
 *
 *  - 0x400A0000  high-ISO noise reduction ("Suppre", stage 0A, msg 0x10E8001). Programmed by HighIsoNr_Program400A
 *    0x103F34B4; start = +0x02 bit 14; IRQ enable +0x04 bit 8, status +0x04 bit 0 (cleared by writing it back with
 *    bit 0 set); aggregator line 0 (FR 40) source bit 22, ISR 0x103EC7CC -> callback source 0x80000005.
 *    Input = the YCC job's 4:2:2 planes (Y +0x24 / stride +0x28; Cb +0x2C, Cr +0x30 / stride +0x3C,+0x3E),
 *    output = Cb/Cr written back in place (+0x34/+0x38 = input - 16 bytes), work buffer +0x40.
 *  - 0x40160000  geometry engine (lens distortion / lateral CA correction, Fish-eye and Star Burst filters;
 *    DistortionService msg 0x708001). Programmed by Distortion_Program4016 0x103E6BD4; start = +0x02 bit 14;
 *    IRQ enable +0x04 bit 15, status +0x04 bit 7 (written back with bit 7 set to clear); aggregator bit 19,
 *    ISR 0x103EC878 -> source 0x80000007.
 *
 * Options: -DnrEngine=false (no model at all: the old stall), -DnrDelay / -DdistDelay (instructions from start to
 * completion), -DnrModel=none|chroma (pixels: none = completion only, planes untouched; chroma = fitted edge-aware
 * chroma smoothing, the default; see chromaNr), -DnrR/-DnrKy/-DnrKc model knobs, -DdistModel=copy|none
 * (geometry: identity copy of the plane, the default, or completion only), -DnrLog=false.
 * Dev harness: -DdevNr=true applies the chroma model to the harness planes with the firmware's own NR parameters
 * for the harness request, or -DdevNrT0/-DdevNrT1/-DdevNrT4 (ISO 2000 Medium capture: 16/16/6).
 * Existing captures never start either engine (only a boot-time read of +0), so they are unaffected.
 */
class KxNrDist {
    static final boolean ON = !"false".equals(System.getProperty("nrEngine"));
    static final boolean LOG = !"false".equals(System.getProperty("nrLog"));
    static Eng nr, dist;

    static void install(DebuggableMemory mem, KxDevices.Aggregator agg) {
        if (!ON) return;
        nr = new Eng(mem, "NR 0x400A0000", 0x400A0000, 0x0100, 0x0001, 1 << 22, Long.getLong("nrDelay", 2_000_000));
        dist = new Eng(mem, "GEOM 0x40160000", 0x40160000, 0x8000, 0x0080, 1 << 19, Long.getLong("distDelay", 2_000_000));
        for (Eng e : new Eng[]{nr, dist}) {
            e.agg = agg; agg.line0.add(e::src); mem.addActivityListener(e);
        }
        KxState.register("nrEngine", nr);
        KxState.register("distEngine", dist);
    }

    static void tick() { if (nr != null) { nr.tick(); dist.tick(); } }

    /** Start/IRQ part of both engines: +0x02 control (bit 14 start), +0x04 IRQ enable/status. */
    static class Eng extends KxDevices.Device {
        final DebuggableMemory mem; final String name; final int enMask, stMask, srcBit; final long delay;
        int ctrl, ien, st; boolean pending; long due, jobs;
        KxDevices.Aggregator agg;
        Eng(DebuggableMemory mem, String name, int base, int enMask, int stMask, int srcBit, long delay) {
            super(base, 8); this.mem = mem; this.name = name; this.enMask = enMask; this.stMask = stMask; this.srcBit = srcBit; this.delay = delay;
        }
        int src() { return (st & stMask) != 0 && (ien & enMask) != 0 ? srcBit : 0; }
        int r16(int off) { return mem.loadUnsigned16(base + off, null); }
        int r32(int off) { return mem.load32(base + off, null); }
        void tick() {
            if (!pending || KxBoot.step < due) return;
            pending = false;
            if (this == nr) nrJob(this); else if (this == dist) distJob(this);
            ctrl &= ~0x4000; st |= stMask;
            if (LOG) KxDevices.log.printf("%s job #%d done step=%d (irq %s)%n", name, jobs, KxBoot.step, (ien & enMask) != 0 ? "raised" : "masked");
            if (agg != null) agg.update();
        }
        @Override Integer read(int off, int width) {
            if (width == 16 && off == 2) return ctrl;
            if (width == 16 && off == 4) return ien | st;
            if (width == 32 && off == 4) return (ien | st) << 16 | r16(6);
            if (width == 32 && off == 0) return r16(0) << 16 | ctrl;
            return null;
        }
        @Override void write(int off, int v, int width) {
            if (width == 32) { if (off == 0) w16(2, v & 0xFFFF); else if (off == 4) w16(4, v >>> 16); return; }
            if (width == 16) w16(off, v);
        }
        void w16(int off, int v) {
            if (off == 2) {
                boolean start = (v & 0x4000) != 0 && (ctrl & 0x4000) == 0;
                ctrl = v;
                if (start) {
                    pending = true; due = KxBoot.step + delay; jobs++;
                    if (LOG) KxDevices.log.printf("%s job #%d started pc=%08X step=%d%n", name, jobs, KxDevices.cpu.pc, KxBoot.step);
                }
            } else if (off == 4) {
                ien = v & enMask;
                if ((v & stMask) != 0) st = 0;
                if (agg != null) agg.update();
            }
        }
    }

    // ---- 0x400A: high-ISO NR -----------------------------------------------------------------
    static void nrJob(Eng e) {
        int mode = e.r16(0x10), sel = e.r16(0x20);
        int w = e.r16(0x1C), h = e.r16(0x1E), ys = e.r16(0x28), cs = e.r16(0x3C), cs2 = e.r16(0x3E);
        int ya = e.r32(0x24), cbi = e.r32(0x2C), cri = e.r32(0x30), cbo = e.r32(0x34), cro = e.r32(0x38), wk = e.r32(0x40);
        if (LOG) {
            StringBuilder lut = new StringBuilder();
            if ((mode & 0x100) != 0) for (int i = 0; i < 256; i += 32) lut.append(String.format(" %02X", e.mem.loadUnsigned8(0x400A0100 + i, null)));
            KxDevices.log.printf("NR 0x400A job #%d: %dx%d mode10=%04X sel20=%04X th08=%04X th0A=%04X c0C=%d c14=%d g16=%d  Y=%08X/%d Cb=%08X Cr=%08X/%d,%d -> Cb=%08X Cr=%08X work=%08X%s%n",
                    e.jobs, w, h, mode, sel, e.r16(8), e.r16(0xA), e.r16(0xC), e.r16(0x14), e.r16(0x16),
                    ya, ys, cbi, cri, cs, cs2, cbo, cro, wk, lut.length() > 0 ? " lut" + lut : "");
        }
        String m = System.getProperty("nrModel", "chroma");
        if (m.equals("none")) return;
        if (m.equals("chroma")) chroma(e, w, h, ya, ys, cbi, cri, cs, cbo, cro);
    }

    static int cpu(int phys) { return (phys & 0x0FFFFFFF) | 0xC0000000; }

    static void chroma(Eng e, int w, int h, int ya, int ys, int cbi, int cri, int cs, int cbo, int cro) {
        chromaNr(e.mem, w, h, cpu(ya), ys, cpu(cbi), cpu(cri), cs, cpu(cbo) + 16, cpu(cro) + 16,
                e.r16(8) & 0xFF, e.r16(0xA) & 0xFF, e.r16(0xC) & 0x1F);
    }

    /**
     * Dev harness (-DdevNr=true, KxDevelop): the firmware's own NR parameters for the harness request (the struct
     * CImageTuning::SelectNrParams 0x103C4246 fills at req+0x3FF4, read by CaptureRequest::PrepSuppre), then the
     * same chroma model on the harness planes. Default off: harness output unchanged.
     */
    static void harness(DebuggableMemory mem, int req, int w, int h, int ya, int ys, int cba, int cra, int cs) {
        if (!Boolean.getBoolean("devNr")) return;
        int S = req + 0x3FF4;
        int mode = mem.load32(S, null), t0 = mem.loadUnsigned16(S + 4, null), t1 = mem.loadUnsigned16(S + 8, null);
        int t4 = mem.loadUnsigned16(S + 0x18, null), on = mem.loadUnsigned8(req + 0x47, null);
        KxDevices.log.printf("DEV NR: request %08X enable(req+0x47)=%d S: mode=%d T0=%d T1=%d c14=%d g16=%d T4=%d T5=%d%n", req, on, mode, t0, t1,
                mem.loadUnsigned16(S + 0xE, null), mem.loadUnsigned16(S + 0x10, null), t4, mem.loadUnsigned16(S + 0x1A, null));
        t0 = Integer.getInteger("devNrT0", t0); t1 = Integer.getInteger("devNrT1", t1); t4 = Integer.getInteger("devNrT4", t4);
        if (System.getProperty("nrModel", "chroma").equals("none")) return;
        chromaNr(mem, w, h, ya, ys, cba, cra, cs, cba, cra, t0, t1, t4);
    }

    /**
     * [M] Fitted stand-in for the 0x400A chroma NR (the engine writes only Cb/Cr): a luma-guided sigma filter on the
     * 4:2:2 chroma planes. A neighbour in a (2r+1)x(2r+1) chroma window is averaged in when its luma differs by at
     * most yTol and its chroma (|dCb|+|dCr|) by at most cTol. Defaults tie the tolerances to the firmware's
     * thresholds: yTol = nrKy*T1 (1.0), cTol = nrKc*T0 (2.0) (T0 = +0x08 low byte, T1 = +0x0A low byte), radius
     * -DnrR, default ceil(5*T4/3) capped at 16 (T4 = +0x0C). Fitted at ISO 2000 / NR Medium only (T0=T1=16, T4=6
     * -> r=10: chroma noise and chroma detail within 3-6 % of the camera JPEG); the T4 -> radius law is a guess.
     * Nothing is done when T0 <= 2 and T4 == 0 (the low-ISO rows). All CPU addresses.
     */
    static void chromaNr(DebuggableMemory mem, int w, int h, int yA, int ys, int uA, int vA, int cs, int uO, int vO, int t0, int t1, int t4) {
        long t0ms = System.currentTimeMillis();
        int cw = w / 2;
        if (w <= 0 || h <= 0 || cw > cs || w > ys) { KxDevices.log.printf("NR model: bad geometry %dx%d strides %d/%d%n", w, h, ys, cs); return; }
        double ky = Double.parseDouble(System.getProperty("nrKy", "1.0")), kc = Double.parseDouble(System.getProperty("nrKc", "2.0"));
        int rx = Integer.getInteger("nrR", Math.max(1, Math.min(16, (t4 * 5 + 2) / 3))), ry = Integer.getInteger("nrRy", rx);
        int yTol = Integer.getInteger("nrYTol", (int) Math.round(ky * t1)), cTol = Integer.getInteger("nrCTol", (int) Math.round(kc * t0));
        if (t4 == 0 && t0 <= 2 && System.getProperty("nrR") == null) { KxDevices.log.printf("NR model: T0=%d T4=0, nothing to do%n", t0); return; }
        byte[] Y = new byte[cw * h], U = new byte[cw * h], V = new byte[cw * h];
        for (int y = 0; y < h; y++) for (int x = 0; x < cw; x++) {
            int i = y * cw + x;
            Y[i] = (byte) ((mem.loadUnsigned8(yA + y * ys + 2 * x, null) + mem.loadUnsigned8(yA + y * ys + 2 * x + 1, null) + 1) >> 1);
            U[i] = (byte) mem.loadUnsigned8(uA + y * cs + x, null);
            V[i] = (byte) mem.loadUnsigned8(vA + y * cs + x, null);
        }
        byte[] U2 = new byte[U.length], V2 = new byte[V.length];
        final int fyTol = yTol, fcTol = cTol, frx = rx, fry = ry;
        // rows are independent: run them on -DnrThreads worker threads (default min(4, cores)); same result as serial
        int nt = Integer.getInteger("nrThreads", Math.min(4, Runtime.getRuntime().availableProcessors()));
        java.util.concurrent.ForkJoinPool pool = new java.util.concurrent.ForkJoinPool(Math.max(1, nt));
        try {
            pool.submit(() -> java.util.stream.IntStream.range(0, h).parallel().forEach(y -> {
                int y0 = Math.max(0, y - fry), y1 = Math.min(h - 1, y + fry);
                for (int x = 0; x < cw; x++) {
                    int i = y * cw + x, yc = Y[i] & 0xFF, uc = U[i] & 0xFF, vc = V[i] & 0xFF;
                    int x0 = Math.max(0, x - frx), x1 = Math.min(cw - 1, x + frx);
                    int su = 0, sv = 0, n = 0;
                    for (int yy = y0; yy <= y1; yy++) {
                        int row = yy * cw;
                        for (int j = row + x0, je = row + x1; j <= je; j++) {
                            int dy = (Y[j] & 0xFF) - yc;
                            if (dy > fyTol || -dy > fyTol) continue;
                            int uj = U[j] & 0xFF, vj = V[j] & 0xFF;
                            if (Math.abs(uj - uc) + Math.abs(vj - vc) > fcTol) continue;
                            su += uj; sv += vj; n++;
                        }
                    }
                    U2[i] = (byte) ((su + n / 2) / n); V2[i] = (byte) ((sv + n / 2) / n);
                }
            })).get();
        } catch (Exception ex) { throw new RuntimeException(ex); } finally { pool.shutdown(); }
        for (int y = 0; y < h; y++) for (int x = 0; x < cw; x++) {
            mem.store8(uO + y * cs + x, U2[y * cw + x], null);
            mem.store8(vO + y * cs + x, V2[y * cw + x], null);
        }
        KxDevices.log.printf("NR model chroma: %dx%d T0=%d T1=%d T4=%d -> r=%d/%d yTol=%d cTol=%d in %d ms%n", cw, h, t0, t1, t4, rx, ry, yTol, cTol, System.currentTimeMillis() - t0ms);
    }

    // ---- 0x4016: geometry --------------------------------------------------------------------
    /**
     * Geometry job. Registers [C]: +0x10 source (phys), +0x14 source stride, +0x16 width, +0x18 height, +0x20
     * destination, +0x24 destination stride, +0x02 bits 6-7 format (P+0), +0x40 flags/0xFF, +0x42 table length,
     * +0x44 table address, +0x50 0x40. The remap itself is not decoded, so -DdistModel=copy (default) copies the
     * source plane to the destination unchanged [M: identity geometry]; none = completion only.
     */
    static void distJob(Eng e) {
        int src = e.r32(0x10), ss = e.r16(0x14), w = e.r16(0x16) & 0x1FFF, h = e.r16(0x18) & 0x1FFF, dst = e.r32(0x20), ds = e.r16(0x24);
        if (LOG) {
            StringBuilder s = new StringBuilder();
            for (int off = 0; off < 0x54; off += 2) {
                if (off == 2 || off == 4) continue;
                int v = e.r16(off);
                if (v != 0) s.append(String.format(" %02X=%04X", off, v));
            }
            KxDevices.log.printf("GEOM 0x4016 job #%d: ctrl=%04X %dx%d %08X/%d -> %08X/%d regs:%s%n", e.jobs, e.ctrl, w, h, src, ss, dst, ds, s);
        }
        if (!System.getProperty("distModel", "copy").equals("copy")) return;
        if (w == 0 || h == 0 || ss < w || ds < w || src == 0 || dst == 0) { KxDevices.log.println("GEOM model: unexpected registers, not copied"); return; }
        int sa = cpu(src), da = cpu(dst);
        byte[] row = new byte[w];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) row[x] = (byte) e.mem.loadUnsigned8(sa + y * ss + x, null);
            for (int x = 0; x < w; x++) e.mem.store8(da + y * ds + x, row[x], null);
        }
        if (LOG) KxDevices.log.printf("GEOM model: identity copy %dx%d%n", w, h);
    }
}
