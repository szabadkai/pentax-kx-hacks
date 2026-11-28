import com.nikonhacker.emu.memory.DebuggableMemory;

import com.nikonhacker.disassembly.fr.FrCPUState;

import java.io.RandomAccessFile;
import java.nio.file.Files;

/**
 * Development-path test harness and model hook-up (KxImageProc + KxJpeg).
 *
 * install(): always adds the two models (IPU = 0x4010/0x4012 pipeline, JPEG encoder on 0x40030000/0x40150000).
 *
 * With -DdevTest=STEP the harness drives the development path without a shutter press:
 *   1. puts a raw frame into SDRAM (-DdevRaw=file.PEF or .DNG, decoded by KxPef; black level subtracted per
 *      CFA position; a DNG's DefaultCrop origin replaces the centred crop when its size is 4288 x 2848)
 *   2. programs the tone/colour block the way the firmware's image-tuning code does (stand-in, see below)
 *   3. calls the FIRMWARE's YCC job driver 0x103E83B2(drv, ctx, job) by CPU-call injection: the firmware's
 *      own HAL code programs 0x40128xxx/0x40100002/0x40100000 and starts the job; KxImageProc runs it
 *   4. calls the FIRMWARE's JPEG encode driver 0x103ED9DC(drv, ctx, params): it loads the IJG-scaled quant
 *      tables (0x103EE4B0) and the Huffman tables into the codec and starts it; KxJpeg encodes
 *   5. writes the bitstream to OUT/dev_IMGP0001.JPG (host side; the FAT write through StoreImage is not run)
 * Injection: when the idle task enters 0x100FA9F4 (a function entry, never a delay slot) after STEP, all
 * registers are saved, r4..r6 set, RP = 0x10700000 (free flash), PC = target. When PC reaches the magic
 * return address the registers are restored and the idle function runs normally. The driver objects are
 * zero-filled fakes in SDRAM (their semaphore id 0 makes the OS calls fail with E_ID instead of blocking).
 *
 * Default (KxTune, -DdevTuning=fw): step 2 IS the firmware: 0x103DCEE2 fills the tuning struct from the request's
 * settings store, 0x103C360E programs 0x40100000, 0x103E8C4E sets the WB; then -DdevStore=true adds the thumbnail
 * (unit 1) and writes the file through the firmware's FAT layer (KxStore). With -DdevTuning=harness:
 * step 2 is NOT firmware code: the harness writes what the firmware's image tuning (0x103C360E ->
 * 0x103C0DC0 colour, 0x103C485C gamma) would write, using tables read from the emulated ROM, so a patched
 * firmware image changes the result:
 *   WB 0x40100140.. from the PEF's own WB (makernote 0x201) or -DdevWb=R,B (x256)
 *   matrix 0x40100402.. = ROM base matrix 0x10621B38 x look matrix -DdevTone=0..6 (0x10621B5C + 0x12*i
 *     table from notes/kx-fw-tables.md), 8192 -> 0x100
 *   tone LUT 0x4010C000: -DdevGamma=srgb (default, a stand-in for 0x103C4CA4's curve) | flat (i>>4, the
 *     firmware's own flat path) | rom (0x1062D542 roll-off then 1/2.2 gamma)
 *   per-channel LUTs 0x4010D000/E000/F000 with -DdevXp=1|2|3: Cross Processing preset curves read from ROM
 *     (X 0x1064BED4, Y 0x1064BFD4, Z 0x1064C0D4; order R/G/B = XYZ, ZYX, ZXY for presets 1..3), applied as
 *     D000[i] = curve[C000[i]] exactly like 0x103C4B46
 *   RGB->YCbCr 0x40100B02.. = ROM 0x105E3290 (BT.601, 1/256)
 */
public class KxDevelop {
    static DebuggableMemory mem;
    static FrCPUState cpu;
    static KxImageProc ipu;
    static final java.util.List<KxJpeg> jpeg = new java.util.ArrayList<>();
    static final int IDLE = 0x100FA9F4, MAGIC = 0x10700000;
    static final int RAW = 0xC8000000, YB = 0xCA000000, CBB = 0xCB800000, CRB = 0xCC400000, JB = 0xCD000000, OBJ = 0xCE000000;
    static long testStep = Long.getLong("devTest", -1);
    static int phase = 0;              // 0 idle, 1 = YCC call running, 2 = JPEG call running, 3 = done
    static int[] saved = new int[22], wb = {0x100, 0x100}; static int savedPs, savedPc;
    static final int STACK = 0xCE0F0000;   // private stack for injected calls (the idle task's own stack is small)
    static boolean inCall; static int lastRet;
    static int outW = 4288, outH = 2848, rawW, rawH, inX, inY;

    static void install(DebuggableMemory m, FrCPUState c, KxDevices.Aggregator agg, com.nikonhacker.emu.memory.listener.MemoryActivityListener nikonJpeg0) {
        mem = m; cpu = c;
        ipu = KxImageProc.install(m, agg);
        KxJpeg.install(m, agg, jpeg, nikonJpeg0);
        KxState.register("jpeg0nikon", nikonJpeg0);   // KxImageProc/KxJpeg are memory listeners: registered automatically
        if (testStep >= 0) System.out.printf("DEV: development test armed at step %d (raw %s)%n", testStep, System.getProperty("devRaw"));
    }
    static void tick() { ipu.tick(); for (KxJpeg j : jpeg) j.tick(); }

    /** Called before every instruction by KxBoot.Watcher (cheap unless armed). */
    static void step() {
        if (testStep < 0 || KxBoot.step < testStep) return;
        int pc = cpu.pc;
        if (inCall) {
            if (pc == MAGIC) ret();
            return;
        }
        if (pc != IDLE || phase == 3) return;
        try {
            if (phase == 0) { prepare(); if (KxTune.fw) phase = 10; else { call(0x103E83B2, OBJ, OBJ + 0x400, OBJ + 0x800); phase = 1; return; } }
            if (phase == 10) { if (!KxTune.next(mem, wb)) { call(0x103E83B2, OBJ, OBJ + 0x400, OBJ + 0x800); phase = 1; } }   // firmware tuning first
            else if (phase == 1) { if (ipu.pending) return; KxNrDist.harness(mem, KxTune.req, outW, outH, YB, outW, CBB, CRB, outW / 2); call(0x103ED9DC, OBJ + 0x1000, OBJ + 0x400, OBJ + 0x1800); phase = 2; }
            else if (phase == 2) { for (KxJpeg j : jpeg) if (j.pending) return; finish(); phase = KxStore.on ? 20 : 3; if (phase == 3) stop(); }
            if (phase == 20) { for (KxJpeg j : jpeg) if (j.pending) return; if (!KxStore.next(mem)) { phase = 3; stop(); } }   // thumbnail + card write
        } catch (Exception e) { e.printStackTrace(System.out); phase = 3; }
    }
    static void call(int fn, int r4, int r5, int r6) { call(fn, r4, r5, r6, 0); }
    /** Firmware call from the idle task; stack arguments (5th..) go on a private stack (deep callees, e.g. tuning). */
    static void call(int fn, int r4, int r5, int r6, int r7, int... stk) {
        for (int i = 0; i < 22; i++) saved[i] = cpu.getReg(i);
        savedPs = cpu.getPS(); savedPc = cpu.pc;
        cpu.setReg(4, r4); cpu.setReg(5, r5); cpu.setReg(6, r6); cpu.setReg(7, r7);
        if (stk.length > 0 || KxTune.fw) {
            int sp = STACK - 4 * stk.length;
            for (int i = 0; i < stk.length; i++) w32(sp + 4 * i, stk[i]);
            cpu.setReg(15, sp);
        }
        cpu.setReg(FrCPUState.RP, MAGIC);
        cpu.pc = fn; inCall = true;
        System.out.printf("DEV: step %d: calling firmware %08X(r4=%08X r5=%08X r6=%08X) from the idle task%n", KxBoot.step, fn, r4, r5, r6);
    }
    static void ret() {
        int r4 = cpu.getReg(4);
        for (int i = 0; i < 22; i++) if (i != 15) cpu.setReg(i, saved[i]);
        cpu.setReg(15, saved[15]);
        cpu.setPS(savedPs, false);
        cpu.pc = savedPc; inCall = false; lastRet = r4;
        System.out.printf("DEV: step %d: firmware call returned r4=%08X%n", KxBoot.step, r4);
    }

    // ------------------------------------------------------------------------------------------------
    static void w8(int a, int v) { mem.store8(a, v, null); }
    static void w16(int a, int v) { mem.store16(a, v, null); }
    static void w32(int a, int v) { mem.store32(a, v, null); }
    static int r16(int a) { return mem.loadUnsigned16(a, null); }
    static int s16(int a) { return (short) mem.loadUnsigned16(a, null); }
    static int phys(int a) { return a & 0x0FFFFFFF; }

    static void prepare() throws Exception {
        String path = System.getProperty("devRaw");
        int[] crop = null;
        if (path != null) {
            KxPef pef = new KxPef(path);   // PEF or DNG (shared loader, BGGR from (0,0))
            rawW = pef.width; rawH = pef.height;
            int stride = rawW * 2;
            for (int y = 0; y < rawH; y++) {
                byte[] row = new byte[stride];
                for (int x = 0; x < rawW; x++) { int v = Math.max(0, (pef.raw[y * rawW + x] & 0xFFFF) - pef.blackCfa[(y & 1) * 2 + (x & 1)]); row[2 * x] = (byte) (v >> 8); row[2 * x + 1] = (byte) v; }
                for (int i = 0; i < stride; i++) mem.store8(RAW + y * stride + i, row[i], null);
            }
            if (pef.wb[0] > 0) { wb[0] = pef.wb[0] * 256 / pef.wb[1]; wb[1] = pef.wb[3] * 256 / pef.wb[1]; }
            if (pef.cropX >= 0 && pef.cropW == outW && pef.cropH == outH && (pef.cropX | pef.cropY) % 2 == 0) crop = new int[]{pef.cropX, pef.cropY};
            System.out.printf("DEV: %s %dx%d black %s WB R/G/B %d/%d/%d -> SDRAM %08X%n", pef.dng ? "DNG" : "PEF", rawW, rawH,
                    pef.dng ? java.util.Arrays.toString(pef.blackCfa) : "" + pef.black, pef.wb[0], pef.wb[1], pef.wb[3], RAW);
        } else {   // synthetic test chart: colour bars as an RGGB mosaic
            rawW = 4352; rawH = 2868;
            for (int y = 0; y < rawH; y++) for (int x = 0; x < rawW; x++) {
                int bar = x * 8 / rawW, lvl = 4095 * (rawH - y) / rawH;
                int r = (bar & 4) != 0 ? lvl : 0, g = (bar & 2) != 0 ? lvl : 0, b = (bar & 1) != 0 ? lvl : 0;
                int v = (y & 1) == 0 ? ((x & 1) == 0 ? r : g) : ((x & 1) == 0 ? g : b);
                w16(RAW + (y * rawW + x) * 2, v);
            }
            System.setProperty("ipCfa", "RGGB"); ipu.cfa = "RGGB";
            System.out.println("DEV: no -DdevRaw, synthetic colour bars in SDRAM");
        }
        String wbp = System.getProperty("devWb");
        if (wbp != null) { String[] t = wbp.split(","); wb[0] = Integer.parseInt(t[0]); wb[1] = Integer.parseInt(t[1]); }
        inX = (rawW - outW) / 2 & ~1; inY = (rawH - outH) / 2 & ~1;
        if (crop != null) { inX = crop[0]; inY = crop[1]; System.out.printf("DEV: DNG DefaultCrop origin (%d,%d)%n", inX, inY); }
        if (KxTune.fw) System.out.printf("DEV: tuning by the firmware (WB %03X/%03X is the harness's input); -DdevTuning=harness for the old stand-in%n", wb[0], wb[1]);
        else tuning(wb);
        // ---- fake driver objects (zero = no semaphore -> OS calls fail with E_ID, never block) ----
        for (int i = 0; i < 0x3000; i += 4) w32(OBJ + i, 0);
        int ycc = OBJ, intObj = OBJ + 0x2000;
        w32(ycc + 0x0C, OBJ + 0x2800); w32(ycc + 0x10, OBJ + 0x2900); w32(ycc + 0x14, intObj);
        int jd = OBJ + 0x1000;
        w32(jd + 0x14, OBJ + 0x2A00); w32(jd + 0x18, intObj);
        // ---- YCC job (layout from 0x103E83B2, see notes) ----
        int j = OBJ + 0x800, stride = rawW * 2;
        w32(j + 0x00, 1);                 // input format index -> 0x8102 bits 15..14 (value seen in no capture yet)
        w32(j + 0x04, 2);                 // -> 0x8100 bits 5..4 (2 = the HAL default)
        w32(j + 0x08, 0);                 // input type 0 = bayer -> 0x40100002 = 0x300
        w32(j + 0x0C, phys(RAW + inY * stride + inX * 2));
        w16(j + 0x10, 12);                // -> 0x8108 low byte (bit depth, guess)
        w16(j + 0x12, stride);
        w16(j + 0x14, outW); w16(j + 0x16, outW); w16(j + 0x18, outH);
        w8(j + 0x1A, 0); w8(j + 0x1B, 0);
        w8(j + 0x1C, 1); w32(j + 0x20, 0);
        w32(j + 0x24, phys(YB)); w32(j + 0x28, phys(CBB)); w32(j + 0x2C, phys(CRB));
        w16(j + 0x30, outW); w16(j + 0x32, outW / 2);
        w8(j + 0x34, 0); w8(j + 0x4C, 0); w8(j + 0x60, 0);
        // ---- JPEG params (layout from 0x103ED9DC) ----
        int p = OBJ + 0x1800;
        w32(p + 0x00, phys(YB)); w32(p + 0x04, phys(CBB)); w32(p + 0x08, phys(CRB)); w32(p + 0x0C, phys(JB));
        w16(p + 0x10, outW); w16(p + 0x12, outW); w16(p + 0x14, outH); w16(p + 0x16, 0);
        w32(p + 0x18, 0x00C00000);       // 12 MB bitstream buffer
        w32(p + 0x20, Integer.getInteger("devQuality", 9500));   // quality x100 (IJG scaling in 0x103EE4B0)
        w8(p + 0x24, 0); w8(p + 0x25, 0);
        w32(p + 0x28, 1);                // 1 -> sampling code 1 (4:2:2 here)
        w8(p + 0x2C, 0);
    }

    /** Stand-in for the firmware image tuning (see class comment). */
    static void tuning(int[] wb) {
        final int P = 0x40100000;
        w16(P + 0x140, wb[0] & 0x7FF); w16(P + 0x142, wb[1] & 0x7FF); w16(P + 0x144, 0x100); w16(P + 0x146, 0x100);
        int tone = Integer.getInteger("devTone", 0);
        int[] lookAddr = {0x10621B5C, 0x10621B6E, 0x10621B80, 0x10621B92, 0x10621BA4, 0x10621BDA, 0x10621BB6};
        double[][] base = mat(0x10621B38), look = mat(lookAddr[Math.max(0, Math.min(6, tone))]);
        double[][] m = new double[3][3];
        for (int i = 0; i < 3; i++) for (int k = 0; k < 3; k++) for (int l = 0; l < 3; l++) m[i][k] += look[i][l] * base[l][k];
        w16(P + 0x400, 0x100);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 9; i++) { int v = (int) Math.round(m[i / 3][i % 3] * 256); w16(P + 0x402 + 2 * i, v & 0xFFF); sb.append(v).append(' '); }
        for (int i = 0; i < 9; i++) w16(P + 0xB02 + 2 * i, s16(0x105E3290 + 2 * i) & 0x1FF);
        String g = System.getProperty("devGamma", "srgb");
        int[] c = new int[4096];
        for (int i = 0; i < 4096; i++) {
            double x = i / 4095.0;
            if (g.equals("flat")) c[i] = i >> 4;
            else if (g.equals("rom")) { double r = r16(0x1062D542 + 2 * i) / 4095.0; c[i] = (int) Math.round(255 * Math.pow(Math.min(1, r), 1 / 2.2)); }
            else c[i] = (int) Math.round(255 * (x <= 0.0031308 ? 12.92 * x : 1.055 * Math.pow(x, 1 / 2.4) - 0.055));
            w8(0x4010C000 + i, Math.max(0, Math.min(255, c[i])));
        }
        int xp = Integer.getInteger("devXp", 0);
        String[] orders = {"", "XYZ", "ZYX", "ZXY"};
        for (int ch = 0; ch < 3; ch++) for (int i = 0; i < 4096; i++) w8(0x4010D000 + 0x1000 * ch + i, 0);
        if (xp >= 1 && xp <= 3) {
            for (int ch = 0; ch < 3; ch++) {
                char k = orders[xp].charAt(ch);
                int curve = k == 'X' ? 0x1064BED4 : k == 'Y' ? 0x1064BFD4 : 0x1064C0D4;
                for (int i = 0; i < 4096; i++) w8(0x4010D000 + 0x1000 * ch + i, mem.loadUnsigned8(curve + (c[i] & 0xFF), null));
            }
        }
        System.out.printf("DEV: tuning stand-in: WB %03X/%03X, tone %d matrix [%s], gamma %s, cross-process %s%n",
                wb[0], wb[1], tone, sb.toString().trim(), g, xp == 0 ? "off" : "preset " + xp + " " + orders[xp]);
    }
    static double[][] mat(int a) {
        double[][] m = new double[3][3];
        for (int i = 0; i < 9; i++) m[i / 3][i % 3] = s16(a + 2 * i) / 8192.0;
        return m;
    }

    static void finish() throws Exception {
        KxJpeg j = KxJpeg.last;
        if (j == null) { System.out.println("DEV: no JPEG was encoded"); return; }
        byte[] b = new byte[j.bytes];
        int a = 0xC0000000 | (mem.load32(j.base + 0xF28, null) & 0x0FFFFFFF);
        for (int i = 0; i < b.length; i++) b[i] = (byte) mem.loadUnsigned8(a + i, null);
        java.io.File f = new java.io.File(KxBoot.OUT, "dev_IMGP0001.JPG");
        Files.write(f.toPath(), b);
        java.awt.image.BufferedImage img = javax.imageio.ImageIO.read(f);
        System.out.printf("DEV: development test done: %d bytes from SDRAM %08X -> %s (%s)%n", b.length, a, f,
                img == null ? "ImageIO could NOT decode it" : "decodes as " + img.getWidth() + "x" + img.getHeight());
    }
    static void stop() {
        if (Boolean.parseBoolean(System.getProperty("devStop", "true"))) KxBoot.stopReason = "development test done";
    }
}
