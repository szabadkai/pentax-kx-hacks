import com.nikonhacker.emu.memory.DebuggableMemory;
import com.nikonhacker.emu.peripherials.interruptController.fr.FrInterruptController;

/**
 * K-x still-capture front end: the sensor-input write DMA at 0x4000C000 (release agent, 2026-11-06).
 *
 * What the firmware programs for a still (traced in the simulator, see notes/kx-capture-release.md):
 *   0x4000C200 + 0x100*k, k = 0..5 ("channels" C2..C7; event sources 0x8000000D..0x80000012, FR int 36):
 *     +0x10 interrupt enable (bits 0x9000)      +0x12 status, write-1-to-clear (bits 0x9000; 0x8000 = frame done)
 *     +0x40 control: 0x0428 idle, |0x4000 = start  +0x42/+0x44 window x/y in the sensor array (0x4C, 0x0A)
 *     +0x48 destination (physical, 0x0ACA1E00)    +0x4C lines (0xB34 = 2868)   +0x4E pixels (0x1100 = 4352)
 *     +0x50 line stride in bytes (0x1980 = 6528 = 4352 * 12 / 8): 12-bit packed
 *   Only channel C2 is started for a still. Its completion is reported on FR 36 (handler 0x103EB430 ->
 *   0x103ECA80 reads 0x4000C212 & 0x9000, posts 0x8000000D -> 0x103F8CBC -> capture-done flag 0x80600944+0xA58).
 *   0x4000D000 + 0x100*k: a second write DMA (+0x40 start 0x1000, +0x68/+0x6C = 0x0BE7CC00/0x0BE80C00,
 *   i.e. the 16 KB right after the raw frame): not modelled beyond plain registers.
 *
 * On a start this model writes a real K-x raw frame (KxPef: PEF or DNG, -DsensorRaw=FILE or the older -Dpef=FILE,
 * default ~/pentax-kx-hacks/ref/raw/RAW_PENTAX_KX.PEF)
 * or, if that fails or -DsensorChart=true, a synthetic BGGR test chart, into the destination as 12-bit packed
 * big-endian (two pixels in three bytes: P0[11:4] | P0[3:0]P1[11:8] | P1[7:0]) [packing order guessed], then
 * after -DsensorDelay steps sets status 0x8000 and raises FR 36 while (status & enable) != 0.
 */
public class KxSensor extends KxDevices.Device {
    static final int BASE = 0x4000C000;
    final DebuggableMemory mem;
    final FrInterruptController ic;
    final int[] enable = new int[6], status = new int[6], ctrl = new int[6];
    final long[] due = new long[6];
    long frames;
    /** Live view (XPan agent): ctrl bit 0 = continuous readout. Destination latched at VD; one VD + frame per period. [M] */
    final int[] latched = new int[6];
    final long lvPeriod = Long.getLong("sensorLvPeriod", 2_200_000);   // ~1/30 s at 67 M steps/s [G]
    static final boolean lvLog = !"false".equals(System.getProperty("sensorLvLog"));
    long lvFrames;
    final long delay = Long.getLong("sensorDelay", 2_000_000);
    /** 0x4000C00A: bits 15/14 = enable of the two sensor-sync sources 0x8000000B/0x8000000C, bits 7/6 = their status (W1C). */
    int syncEn, syncSt;
    final long[] vdDue = new long[6];
    final ExtBank2 bank2 = new ExtBank2();
    /**
     * Second external-interrupt bank at 0xB0 (EIRR) / 0xB1 (ENIR), K-x specific (the Nikon model has its bank 2 at 0xF0).
     * The firmware enables channel 2 together with 0x4000C00A bit 15 before a still; channel n is assumed to be FR 32+n
     * (FR 32-35 carry external-interrupt objects, handler 0x10521E7E, whose listener 0x8062A460 / 0x103EB430 then reads
     * 0x4000C00A and posts 0x8000000B). Mapping guessed from the handler table; it is what makes the capture proceed.
     */
    class ExtBank2 extends KxDevices.Device {
        int eirr, enir;
        ExtBank2() { super(0xB0, 2); }
        Integer read(int off, int w) { if (w != 8) return null; return off == 0 ? eirr : enir; }
        void write(int off, int v, int w) {
            if (w != 8) return;
            if (off == 0) eirr &= v; else enir = v;
            for (int c = 0; c < 8; c++) if ((eirr & enir & 1 << c) == 0) ic.removeRequest(32 + c);
        }
        void raise(int c) { eirr |= 1 << c; if ((enir & 1 << c) != 0) ic.request(32 + c); }
    }
    /** Sensor vertical sync: status 0x4000C00A bit 7 (if enabled) and external interrupt bank 2 channel 2. */
    void vd() {
        if ((syncEn & 0x8000) != 0) syncSt |= 0x80;
        bank2.raise(2);
        for (int k = 0; k < 6; k++) latched[k] = mem.load32(BASE + 0x248 + 0x100 * k, null);
        if (lvLog || lvFrames < 4) KxDevices.log.printf("SENSOR VD step=%d C00A=%04X enir2=%02X%n", KxBoot.step, syncEn | syncSt, bank2.enir);
    }
    static KxPef pef;          // not part of a save-state (static)
    /**
     * A K-x DNG is already black-subtracted (BlackLevel ~0..9, PEF 48) and its last columns are not optical black.
     * To look like sensor output it gets a pedestal: sample - blackCfa + sensorPedestal (default 48 = the PEF's
     * makernote 0x200), and the 12 rightmost columns (dark ~48 in the PEF) are set to the pedestal [guess].
     */
    static int pedestal = Integer.getInteger("sensorPedestal", 48);
    static boolean pefTried;

    KxSensor(DebuggableMemory mem, FrInterruptController ic) { super(BASE, 0x800); this.mem = mem; this.ic = ic; }

    int reg16(int a) { return mem.loadUnsigned16(a, null); }

    Integer read(int off, int w) {
        if (off == 0x0A && w == 16) return syncEn | syncSt;
        off -= 0x200;
        int k = off >> 8, r = off & 0xFF;
        if (k < 0 || k > 5) return null;
        if (r == 0x12 && w == 16) return status[k];
        if (r == 0x10 && w == 32) return enable[k] << 16 | status[k];
        if (r == 0x40 && w == 16) return ctrl[k];
        return null;
    }

    void write(int off, int v, int w) {
        if (off == 0x0A && w == 16) { syncEn = v & 0xC000; syncSt &= ~(v & 0xC0); return; }
        off -= 0x200;
        int k = off >> 8, r = off & 0xFF;
        if (k < 0 || k > 5) return;
        if (w == 32 && r == 0x10) { write(off + 0x200, v >>> 16, 16); write(off + 0x202, v & 0xFFFF, 16); return; }
        if (w != 16) return;
        if (r == 0x10) { enable[k] = v & 0x9000; update(); }
        else if (r == 0x12) { status[k] &= ~(v & 0x9000); update(); }
        else if (r == 0x40) {
            boolean start = (v & 0x4000) != 0 && (ctrl[k] & 0x4000) == 0;
            ctrl[k] = v & 0xFFFF;
            if ((v & 0x4000) == 0) { due[k] = 0; vdDue[k] = 0; }          // stop (live view off) [G]
            if (start) {
                latched[k] = mem.load32(BASE + 0x248 + 0x100 * k, null);
                due[k] = KxBoot.step + delay;
                vdDue[k] = KxBoot.step + delay / 2;
                KxDevices.log.printf("SENSOR ch%d start pc=%08X step=%d%n", k, KxDevices.cpu.pc, KxBoot.step);
            }
        }
    }

    void update() {
        boolean any = false;
        for (int k = 0; k < 6; k++) if ((status[k] & enable[k]) != 0) any = true;
        if (any) ic.request(36); else ic.removeRequest(36);
    }

    /** Called from KxBoot.tickDevices(). */
    void tick() {
        if (hotX != null && KxBoot.step >= nextHotReport) { nextHotReport = KxBoot.step + Long.getLong("sensorHotEvery", 50_000_000L); hotReport("periodic"); }
        for (int k = 0; k < 6; k++) {
            if (vdDue[k] != 0 && KxBoot.step >= vdDue[k]) { vdDue[k] = 0; vd(); }
            if (due[k] == 0 || KxBoot.step < due[k]) continue;
            due[k] = 0;
            boolean cont = (ctrl[k] & 1) != 0 && Boolean.parseBoolean(System.getProperty("sensorLv", "true"));
            fill(k);
            if (cont) { lvFrames++; due[k] = KxBoot.step + lvPeriod; vdDue[k] = KxBoot.step + lvPeriod / 2; }
            else ctrl[k] &= ~0x4000;
            // Live view needs bit 12 as well: LiveViewService's DMA handler 0x1040EFCC raises its frame flag 0x10
            // (this+0x37A8) only for source 0x8000000D with status bit 0x1000 [C code]. Which edge bit 12 means
            // on the hardware (frame end in continuous mode?) is [G]; a still only ever needed 0x8000.
            status[k] |= cont ? 0x9000 : 0x8000;
            frames++;
            if (!cont || lvLog || lvFrames < 4)
                KxDevices.log.printf("SENSOR ch%d frame done step=%d status=%04X enable=%04X%s%n", k, KxBoot.step, status[k], enable[k], cont ? " (continuous, LV frame " + lvFrames + ")" : "");
            if (!cont) hotReport("frame");
            update();
        }
    }

    void fill(int k) {
        int c = BASE + 0x200 + 0x100 * k;
        int dst = ((latched[k] != 0 ? latched[k] : mem.load32(c + 0x48, null)) & 0x0FFFFFFF) | 0xC0000000;
        int x0 = reg16(c + 0x42), y0 = reg16(c + 0x44), lines = reg16(c + 0x4C), px = reg16(c + 0x4E), stride = reg16(c + 0x50);
        // Live-view readout: +0x4E counts sensor columns (4416), the line holds 1/3 of them as 12-bit packed
        // (stride 2208 = 1472 px). Store what fits in the stride (XPan agent) [M: 3:1 subsampling read from the geometry].
        if (stride != 0 && stride < px * 3 / 2) px = stride * 2 / 3 & ~1;
        boolean quiet = (ctrl[k] & 1) != 0 && !lvLog && lvFrames >= 4;
        if (!quiet) KxDevices.log.printf("SENSOR ch%d raw %dx%d stride %d window (%d,%d) -> %08X (%d bytes)%n", k, px, lines, stride, x0, y0, dst, stride * lines);
        if (px == 0 || lines == 0 || px > 8192 || lines > 8192 || stride < px * 3 / 2) {
            KxDevices.log.printf("SENSOR ch%d: unsupported geometry, nothing written%n", k);
            return;
        }
        if (!pefTried && !Boolean.getBoolean("sensorChart")) {
            pefTried = true;
            String p = System.getProperty("sensorRaw", System.getProperty("pef", System.getProperty("user.home") + "/xpan/ref/raw/RAW_PENTAX_KX.PEF"));
            try { pef = new KxPef(p); KxDevices.log.printf("SENSOR loaded %s: %s %dx%d %d-bit black %d%s%n", p, pef.dng ? "DNG" : "PEF", pef.width, pef.height, pef.bps, pef.black,
                    pef.dng ? " -> pedestal " + pedestal : ""); }
            catch (Exception e) { KxDevices.log.println("SENSOR PEF load failed (" + e + "): synthetic chart"); }
        }
        boolean dark = darkFrame();
        lastDark = dark;
        if (dark) { darkFrames++; lastDarkDst = dst; } else { lastLightDst = dst; }
        KxDevices.log.printf("SENSOR ch%d %s frame (KxRelease %s)%n", k, dark ? "DARK" : "light", KxRelease.inst == null ? "off" : KxRelease.inst.phase);
        byte[] line = new byte[stride];
        for (int y = 0; y < lines; y++) {
            for (int x = 0; x + 1 < px; x += 2) {
                int a = px(dark, x, y, px, lines), b = px(dark, x + 1, y, px, lines), o = x * 3 / 2;
                line[o] = (byte) (a >> 4); line[o + 1] = (byte) ((a & 0xF) << 4 | b >> 8); line[o + 2] = (byte) b;
            }
            int base = dst + y * stride;
            for (int i = 0; i < stride; i += 4)
                mem.store32(base + i, (line[i] & 0xFF) << 24 | (line[i + 1] & 0xFF) << 16 | (line[i + 2] & 0xFF) << 8 | (line[i + 3] & 0xFF), null);
        }
        KxStats.frame(mem, dst, px, lines, stride, x0, y0);   // AE/AWB integrator + OB (agent awb)
    }

    // ---- dark-frame readout (agent map-dark) ------------------------------------------------------------
    // A readout that is not inside a KxRelease exposure (KxRelease idle, i.e. the body did not open the shutter) is a
    // closed-shutter frame: the long-exposure NR dark frame. -DsensorDark=never (default) | auto | always.
    // Dark content: pedestal (-DsensorPedestal, 48) + deterministic noise (+-sensorDarkNoise, 2) + hot pixels.
    // -DsensorHot=N (default 0): N hot pixels at fixed pseudo-random positions, +sensorHotLevel (600) in dark frames
    // and in light frames alike (so the firmware's dark subtraction can be checked in the raw buffer).
    static final String darkMode = System.getProperty("sensorDark", "never");   // merge-map1: opt-in; "auto" misreads scripted (cpu-msgs) releases as dark
    static final int hotN = Integer.getInteger("sensorHot", 0), hotLevel = Integer.getInteger("sensorHotLevel", 600),
            darkNoise = Integer.getInteger("sensorDarkNoise", 2);
    static int[] hotX, hotY;
    long darkFrames; boolean lastDark; int lastDarkDst, lastLightDst;
    static boolean darkFrame() {
        if ("always".equals(darkMode)) return true;
        if ("never".equals(darkMode)) return false;
        return KxRelease.inst != null && KxRelease.inst.phase == KxRelease.Phase.IDLE;
    }
    static void initHot(int w, int h) {
        if (hotX != null || hotN <= 0) return;
        hotX = new int[hotN]; hotY = new int[hotN];
        long r = 12345;
        for (int i = 0; i < hotN; i++) {
            r = r * 6364136223846793005L + 1442695040888963407L; hotX[i] = 100 + (int) ((r >>> 33) % (w - 200));
            r = r * 6364136223846793005L + 1442695040888963407L; hotY[i] = 100 + (int) ((r >>> 33) % (h - 200));
        }
    }
    static boolean isHot(int x, int y) {
        if (hotX == null) return false;
        for (int i = 0; i < hotX.length; i++) if (hotX[i] == x && hotY[i] == y) return true;
        return false;
    }
    int px(boolean dark, int x, int y, int w, int h) {
        initHot(w, h);
        int v;
        if (dark) { int n = (x * 7919 + y * 104729) & 0xFFFF; v = pedestal + (darkNoise > 0 ? n % (2 * darkNoise + 1) - darkNoise : 0); }
        else v = sample(x, y, w, h);
        if (hotX != null && isHot(x, y)) v = Math.min(4095, v + hotLevel);
        return v;
    }
    /** 12-bit value at (x, y) of a packed frame at CPU address dst (stride 6528). */
    int peek(int dst, int x, int y, int stride) {
        int o = dst + y * stride + x / 2 * 3;
        int b0 = mem.loadUnsigned8(o, null), b1 = mem.loadUnsigned8(o + 1, null), b2 = mem.loadUnsigned8(o + 2, null);
        return (x & 1) == 0 ? b0 << 4 | b1 >> 4 : (b1 & 0xF) << 8 | b2;
    }
    /** Log the hot-pixel values in the last light and dark buffers (called after every frame and from KxBoot at the end). */
    void hotReport(String when) {
        if (hotX == null || lastLightDst == 0) return;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(8, hotX.length); i++) {
            sb.append(String.format(" (%d,%d)=%d", hotX[i], hotY[i], peek(lastLightDst, hotX[i], hotY[i], 6528)));
            if (lastDarkDst != 0) sb.append('/').append(peek(lastDarkDst, hotX[i], hotY[i], 6528));
        }
        KxDevices.log.printf("SENSOR hot %s step=%d light@%08X%s:%s%n", when, KxBoot.step, lastLightDst, lastDarkDst != 0 ? String.format(" dark@%08X", lastDarkDst) : "", sb);
    }
    long nextHotReport;

    /** 12-bit sample at DMA pixel (x, y). The PEF/DNG raw area has exactly the DMA geometry (4352 x 2868), BGGR. */
    int sample(int x, int y, int w, int h) {
        if (pef != null) {
            int sx = pef.width == w ? x : x * pef.width / w, sy = pef.height == h ? y : y * pef.height / h;
            sx = sx & ~1 | (x & 1); sy = sy & ~1 | (y & 1);   // keep the CFA phase
            if (!pef.dng) return pef.at(sx, sy) & 0xFFF;
            if (sx >= pef.width - 12) return pedestal;
            int v = pef.at(sx, sy) - pef.blackCfa[(sy & 1) * 2 + (sx & 1)] + pedestal;
            return v < 0 ? 0 : v > 4095 ? 4095 : v;
        }
        // Synthetic chart: 8 vertical colour bars over a horizontal grey ramp, on a BGGR mosaic.
        if (x >= w - 12) return 64;   // 12 optical-black columns at the chart's black level, as in the PEF (KxStats OB)
        int bar = x * 8 / w;
        double r = (bar & 4) != 0 ? 1 : 0.1, g = (bar & 2) != 0 ? 1 : 0.1, b = (bar & 1) != 0 ? 1 : 0.1, l = 0.15 + 0.85 * y / (double) h;
        boolean ex = (x & 1) == 0, ey = (y & 1) == 0;
        double v = ex && ey ? b : !ex && !ey ? r : g;
        return 64 + (int) (v * l * 3000);
    }
}
