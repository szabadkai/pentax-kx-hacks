import com.nikonhacker.emu.memory.DebuggableMemory;

/**
 * Firmware image tuning for the development harness (KxDevelop, -DdevTest): instead of the harness writing the
 * colour matrix and tone LUTs, the FIRMWARE's own code derives the tuning parameters from the settings store and
 * programs the colour processor 0x40100000. Default with -DdevTest; -DdevTuning=harness restores the old stand-in.
 *
 * The chain is the one BackEndContractor 0x103D507A runs before it sends message 0x600001 (notes, "firmware tuning"):
 *   1. settings store  = request+0x284+0x178 (byte +0x9C+k = image-tone parameter k, +0xB2+id = setting id);
 *      written here from -DdevTone etc. (in the camera 0x103D390E copies it from the shooting message)
 *   2. 0x103DCEE2(req, 0, 1): firmware fills the request: WB defaults req+0x4064, 0x103DFBBC, 0x103DFE10,
 *      0x103DFEA4 (tuning struct T = req+0x1AF8 from the store), 0x103E0342
 *   3. 0x103C360E(tuning obj, T, req+0x1B98, job+0x8C, [sp] job+0xA0): the image tuning "Write" that the YCC
 *      service 0x103A7726 calls when job+0x81 != 0 (same arguments, same object *(svc+0x30))
 *   4. 0x103E8C4E(drv, req+0x4064): the WB setter the YCC service calls when job+0x80 != 0 (gains from the PEF)
 * Then KxDevelop runs the YCC driver and JPEG driver as before.
 *
 * Options: -DdevTone=0..6 (store tone index: 0 Natural 1 Bright 2 Portrait 3 Landscape 4 Vibrant 5 Muted
 *   6 Monochrome; order from the K-r, [L]), -DdevSat -DdevHue -DdevContrast -DdevSharp -DdevToning
 *   -DdevKey (0..8, 4 = neutral; tone parameters 1,2,3,4,5,8), -DdevTp=k:v[,k:v] (any tone parameter),
 *   -DdevXp=0..3|r (Cross Processing off / preset 1..3 / random -> setting 0x9E = 0, 2..4, 1),
 *   -DdevSet=id:v[,id:v] (any byte setting +0xB2+id), -DdevReq=ADDR (request object).
 */
public class KxTune {
    static final boolean fw = !"harness".equals(System.getProperty("devTuning", "fw"));
    static final int REQ_VT = 0x105E825C, YCC_SVC = 0xC060E15C, YCC_VT = 0x105E021C;
    static DebuggableMemory mem;
    static int req, store, T, tuneObj, step;

    static int r32(int a) { return mem.load32(a, null); }
    static int r16(int a) { return mem.loadUnsigned16(a, null); }
    static int r8(int a) { return mem.loadUnsigned8(a, null); }
    static void w8(int a, int v) { mem.store8(a, v, null); }
    static void w16(int a, int v) { mem.store16(a, v, null); }
    static int c(int a) { return (a & 0x0FFFFFFF) | 0xC0000000; }

    /** Next firmware call of the tuning sequence (KxDevelop.call); false when the sequence is done. */
    static boolean next(DebuggableMemory m, int[] wb) {
        mem = m;
        switch (step++) {
            case 0: {
                req = (int) Long.parseLong(System.getProperty("devReq", "C0607E88"), 16);
                if (r32(req + 0x4164) != REQ_VT) throw new IllegalStateException(String.format("no request object at %08X (vptr %08X)", req, r32(req + 0x4164)));
                if (r32(YCC_SVC) != YCC_VT) throw new IllegalStateException("YCC service not at " + Integer.toHexString(YCC_SVC));
                tuneObj = c(r32(YCC_SVC + 0x30));
                store = req + 0x284 + 0x178; T = req + 0x1AF8;
                setupStore();
                KxDevelop.call(0x103DCEE2, req, 0, 1, 0);
                return true;
            }
            case 1: {
                dumpT("firmware filled tuning struct T");
                int job = req + 0xEE8;
                System.out.printf("TUNE: job+0x84..A0 = %08X %08X %08X %08X ; tuning object %08X (vptr %08X, slot +0x28 -> %08X)%n",
                        r32(job + 0x84), r32(job + 0x88), r32(job + 0x8C), r32(job + 0xA0), tuneObj, r32(tuneObj), r32(r32(tuneObj) + 0x2C));
                KxDevelop.call(0x103C360E, tuneObj, r32(job + 0x84), r32(job + 0x88), r32(job + 0x8C), r32(job + 0xA0));
                return true;
            }
            case 2: {
                // (job+0x90)[0..3] = gains R, Gr, Gb, B (the settings default at job+0x8C reads 1A4 100 100 140);
                // 0x103E8C4E writes them to 0x40100140, 144, 146, 142 (KxImageProc: 140 R, 144 Gr, 146 Gb, 142 B)
                int g = req + 0x4064;
                w16(g, wb[0]); w16(g + 2, 0x100); w16(g + 4, 0x100); w16(g + 6, wb[1]);
                String w4 = System.getProperty("devWb4");   // fidelity: R,Gr,Gb,B hex (e.g. a capture's 15C,104,104,2A8)
                if (w4 != null) { String[] t = w4.split(","); for (int k = 0; k < 4; k++) w16(g + 2 * k, Integer.parseInt(t[k].trim(), 16)); }
                KxDevelop.call(0x103E8C4E, KxDevelop.OBJ, g, 0, 0);
                return true;
            }
            default:
                report();
                return false;
        }
    }

    static int prop(String k, int d) { return Integer.getInteger(k, d); }
    static void setupStore() {
        copyStore();
        int[] tp = new int[10];
        tp[0] = prop("devTone", 0);
        tp[1] = prop("devSat", 4); tp[2] = prop("devHue", 4); tp[3] = prop("devContrast", 4); tp[4] = prop("devSharp", 4);
        tp[5] = prop("devToning", 4); tp[8] = prop("devKey", 4); tp[9] = prop("devTp9", 4);
        String extra = System.getProperty("devTp");
        if (extra != null) for (String kv : extra.split(",")) { String[] t = kv.split(":"); tp[Integer.parseInt(t[0])] = Integer.parseInt(t[1]); }
        for (int k = 0; k < 10; k++) w8(store + 0x9C + k, tp[k]);
        String xp = System.getProperty("devXp", "0");
        int xpv = xp.equals("r") ? 1 : Integer.parseInt(xp) == 0 ? 0 : Integer.parseInt(xp) + 1;
        w8(store + 0xB2 + 0x9E, xpv);
        String set = System.getProperty("devSet");
        if (set != null) for (String kv : set.split(",")) { String[] t = kv.split(":"); w8(store + 0xB2 + Integer.parseInt(t[0], 16), Integer.parseInt(t[1])); }
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < 10; k++) sb.append(tp[k]).append(' ');
        System.out.printf("TUNE: request %08X, settings store %08X: tone params [%s], cross process setting %d; T = %08X%n", req, store, sb.toString().trim(), xpv, T);
        setupExposure();
    }

    /**
     * isoidx: -DdevStoreFrom=FILE copies a captured settings store into the harness request before the dev options are
     * applied. FILE is a dump of a capture's request taken after 0x103DCEE2 (e.g. capture with MSTEPS 346 and
     * -DramDump=FILE:C05D9754:4200); bytes store+0x80 .. store+0x23C (u16 block, tone params, byte settings; no pointers)
     * are copied. The tone parameters and Cross Processing setting are then written from -DdevTone etc. as usual.
     */
    static void copyStore() {
        String f = System.getProperty("devStoreFrom");
        if (f == null) return;
        try {
            byte[] b = java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(f));
            int so = store - req, n = 0;
            for (int o = so + 0x80; o < so + 0x23C; o++) { w8(req + o, b[o] & 0xFF); n++; }
            System.out.printf("TUNE: copied settings store +80..+23C (%d bytes) from %s%n", n, f);
        } catch (java.io.IOException e) { throw new RuntimeException(e); }
    }

    /**
     * isoidx: exposure info as in a capture. In the camera the body CPU's "43 Ae" message (Tv Av Sv, APEX x8) is kept in a
     * global object (0x8064592C in a capture) and copied (0x1037F6E8) into the request's exposure object at req+0x29C
     * (vptr 0x105DC7F8; bytes +4.. = Tv, Av, Sv). 0x103DFEA4 reads Sv with getter 0x103812F6(obj, 2) into T+0x18, and
     * 0x103C360E passes it on as A+0x26 (the ISO index of the sharpening rows, 0x103C15DE). The harness request never gets
     * that copy, so Sv was 0. Options: -DdevIso (default 200; 0 = leave the bytes alone, old behaviour), -DdevBv (default 6),
     * -DdevAe=TV,AV,SV (hex) forces the bytes. Same P-mode program as KxRelease.computeAe, so the defaults give 38 28 30.
     */
    static void setupExposure() {
        int ae = req + 0x29C;
        double iso = Double.parseDouble(System.getProperty("devIso", "200"));
        String f = System.getProperty("devAe");
        if (f == null && iso <= 0) return;
        int tv, av, sv;
        if (f != null) {
            String[] t = f.split(",");
            tv = Integer.parseInt(t[0].trim(), 16); av = Integer.parseInt(t[1].trim(), 16); sv = Integer.parseInt(t[2].trim(), 16);
        } else {
            double bv = Double.parseDouble(System.getProperty("devBv", "6"));
            sv = (int) Math.round(8 * Math.log(iso / 3.125) / Math.log(2));
            int ev = (int) Math.round(8 * bv) + sv;
            av = Math.max(29, Math.min(64, ev / 2 - 8));
            tv = Math.max(0, Math.min(96, ev - av));
        }
        w8(ae + 4, tv); w8(ae + 5, av); w8(ae + 6, sv);
        System.out.printf("TUNE: exposure object %08X (vptr %08X): Tv %02X Av %02X Sv %02X (APEX x8; ISO %.0f)%n", ae, r32(ae), tv, av, sv, 3.125 * Math.pow(2, sv / 8.0));
    }
    static void dumpT(String what) {
        StringBuilder sb = new StringBuilder();
        for (int o = 0; o < 0xA0; o += 4) sb.append(String.format(o % 32 == 0 ? "%n   +%02X:" : "", o)).append(String.format(" %08X", r32(T + o)));
        System.out.println("TUNE: " + what + ":" + sb);
    }

    /** What the firmware programmed (colour processor summary). */
    static void report() {
        final int P = 0x40100000;
        StringBuilder m = new StringBuilder(), y = new StringBuilder();
        for (int i = 0; i < 9; i++) m.append(s(r16(P + 0x402 + 2 * i), 12)).append(' ');
        for (int i = 0; i < 9; i++) y.append(s(r16(P + 0xB02 + 2 * i), 9)).append(' ');
        System.out.printf("TUNE: firmware programmed: WB %03X %03X %03X %03X, matrix on=%X [%s], YCbCr [%s]%n",
                r16(P + 0x140), r16(P + 0x142), r16(P + 0x144), r16(P + 0x146), r16(P + 0x400), m.toString().trim(), y.toString().trim());
        StringBuilder l = new StringBuilder();
        for (int base : new int[]{0x4010C000, 0x4010D000, 0x4010E000, 0x4010F000}) {
            l.append(String.format(" %04X:", base & 0xFFFF));
            for (int i = 0; i < 4096; i += 512) l.append(' ').append(r8(base + i));
            l.append(' ').append(r8(base + 4095));
        }
        StringBuilder a = new StringBuilder(" A000:");
        for (int i = 0; i < 4096; i += 512) a.append(String.format(" %X", r16(0x4010A000 + 2 * i)));
        System.out.println("TUNE: LUTs" + l + a);
        StringBuilder o = new StringBuilder();
        for (int off : new int[]{0x002, 0x180, 0x240, 0x300, 0x500, 0x520, 0x560, 0x700, 0x800, 0x900, 0xA00, 0xC00, 0xE00})
            o.append(String.format(" %03X=%04X,%04X,%04X,%04X", off, r16(P + off), r16(P + off + 2), r16(P + off + 4), r16(P + off + 6)));
        System.out.println("TUNE: blocks" + o);
    }
    static int s(int v, int bits) { return v << (32 - bits) >> (32 - bits); }

    /** -DramDump=FILE[:ADDR:LEN]: at the end of the run write a raw memory dump (default 0xC0000000, 32 MB). */
    static void endOfRun(DebuggableMemory mem) throws java.io.IOException {
        String specs = System.getProperty("ramDump");
        if (specs == null) return;
        for (String spec : specs.split(";")) {   // fidelity: several FILE:ADDR:LEN separated by ';'
        String[] t = spec.split(":");
        long a = t.length > 1 ? Long.parseLong(t[1], 16) : 0xC0000000L;
        int n = t.length > 2 ? Integer.parseInt(t[2], 16) : 0x2000000;
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) mem.loadUnsigned8((int) (a + i), null);
        java.nio.file.Files.write(java.nio.file.Paths.get(t[0]), b);
        System.out.printf("RAMDUMP %08X+%X -> %s%n", a, n, t[0]);
        }
    }
}
