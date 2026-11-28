import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.util.List;

/**
 * Decoded CPUCOM trace (agent "emu-tools", 2026-11-06): {@code -DcpucomTrace=FILE} writes every DSP <-> body-CPU frame,
 * in both directions, with the instruction step and the emulated time, and decodes the known messages field by field.
 * Unknown commands and unknown bytes are printed as raw hex. Hook: {@code KxDevices.BodyCpu.endFrame()} (scripted body and
 * {@code -DbodyCpu=emulated}, whose link class inherits it).
 *
 * <pre>
 *   #12 step=154014758 t=2.298s  DSP>CPU 05 settings[39]: 00 FF 28 ...   | b1(0x34622)=FF b2(0x3466E)=28 ...
 *                                CPU>DSP 00 (empty)
 * </pre>
 * Field sources (tags as in the notes: [C] confirmed, [L] likely, [G] guess):
 *  - 40 State, 41 CpuSwitch, 42 Mode, 45 Battery, 4E, 58, 57: notes/kx-bodycpu.md section 4 (body builders) [C layout].
 *  - 43 Ae: TVD/AVD/SVD/XVD bytes 0-3 [C labels]; conversions TV8 = TVD-0x43 (map-dark; the dump prints TVD-0x44), AV8 = AVD-0x44, SV8 = SVD+8, XV8 = XVD-0x40
 *    from the DSP's own AE INFO dump (0x103D1594) [C], checked against the EXIF of simulated captures (43 7C 6C 28 ->
 *    1/125 s, f/5.6, ISO 200) [C]. Exposure bias in EXIF = -XV8/8.
 *  - 44 Af, 48 Lens, 49 Strobe: dump labels at 0x103CFE58.. (kx-cpucom-semantics.md) [C labels]. The 48 payload is
 *    written verbatim into the JPEG maker note as LensInfo (tag 0x0207) [C, emu-tools]; lens series = byte 0 & 0x0F and
 *    model = byte 3 match maker-note LensType (0x003F) of real K-x files [L].
 *  - 05 settings (39 B) / 06 partial (9 B): body unpackers 0xA24A0 / 0xA28EA [C destinations]. 06 byte 1 = user Tv (TVD,
 *    body default 0x7C = 1/125 s when 0), byte 2 = user Av (AVD, default 0x74 = f/8) [L]. 05 byte 27 high nibble = image
 *    tone (1 Bright, 6 Monochrome, seen) [C values]. Everything else in 05 is printed with its body destination address.
 *  - A5 (u8) / A6 (s16 AF focus shift), echoed by 57 AfPintShift [C, kx-bodycpu.md].
 *  - 4A-4D Lv / PreALv / PreBLv / BvadDiff: 16 x u8, meanings unknown [L sizes].
 * Options: -DcpucomTrace=FILE (relative paths go to the out dir), -DcpucomTraceRepeats=false: collapse identical
 * consecutive frames into a count (default: every frame is written).
 */
public class KxCpucomTrace {
    static PrintStream out;
    static boolean collapse;
    static long frames;
    static String lastKey; static long repeats;

    static void init() {
        String f = System.getProperty("cpucomTrace");
        if (f == null || out != null) return;
        try {
            java.io.File file = new java.io.File(f);
            if (!file.isAbsolute() && KxBoot.OUT != null) file = new java.io.File(KxBoot.OUT, f);
            file.getAbsoluteFile().getParentFile().mkdirs();
            out = new PrintStream(new FileOutputStream(file), false);
            collapse = "false".equals(System.getProperty("cpucomTraceRepeats"));
            out.println("# K-x CPUCOM trace: step = DSP instructions, t = emulated seconds. DSP>CPU = the DSP's bytes, CPU>DSP = the body's.");
            Runtime.getRuntime().addShutdownHook(new Thread(() -> { flushRepeats(); out.flush(); }));
        } catch (IOException e) { System.out.println("CPUCOM trace: cannot open " + f + ": " + e); }
    }

    /** Hook from BodyCpu.endFrame: the raw byte lists of one full-duplex frame (cmd, size, data...). */
    static void frame(List<Integer> dsp, List<Integer> cpu) {
        if (out == null) { if (System.getProperty("cpucomTrace") == null) return; init(); if (out == null) return; }
        frames++;
        int[] d = msg(dsp), c = msg(cpu);
        String key = KxInput.hex(d, 0) + "|" + KxInput.hex(c, 0);
        if (collapse && key.equals(lastKey)) { repeats++; return; }
        flushRepeats();
        lastKey = key;
        out.printf("#%d step=%d t=%s%n", frames, KxBoot.step, time());
        out.println("   DSP>CPU " + decode(true, d));
        out.println("   CPU>DSP " + decode(false, c));
        if (frames % 64 == 0) out.flush();
    }
    static void flushRepeats() { if (repeats > 0) out.printf("   (same frame %d more times)%n", repeats); repeats = 0; }

    static String time() {
        if (KxInput.clock != null) return String.format("%.4fs", KxInput.clock.getTotalElapsedTimePs() / 1e12);
        return String.format("~%.4fs", KxBoot.step / KxRelease.STEPS_PER_S);
    }

    /** cmd + the sender's own data (its size byte), from the full-duplex byte list. */
    static int[] msg(List<Integer> l) {
        if (l.size() < 2) return l.isEmpty() ? new int[]{0} : new int[]{l.get(0)};
        int n = Math.min(l.get(1), l.size() - 2);
        int[] m = new int[1 + n];
        m[0] = l.get(0);
        for (int i = 0; i < n; i++) m[1 + i] = l.get(2 + i);
        return m;
    }

    // ---- decoding -------------------------------------------------------------------------------------
    static String decode(boolean fromDsp, int[] m) {
        int cmd = m[0], n = m.length - 1;
        String raw = n > 0 ? KxInput.hex(m, 1) : "";
        String name = name(fromDsp, cmd);
        StringBuilder s = new StringBuilder(String.format("%02X %s[%d]", cmd, name, n));
        if (n == 0 && cmd == 0) return s.append(" (empty)").toString();
        if (n > 0) s.append(": ").append(raw);
        String f = "";
        try { f = fromDsp ? fieldsDsp(cmd, m) : fieldsCpu(cmd, m); } catch (RuntimeException e) { f = "(decode error " + e + ")"; }
        if (!f.isEmpty()) s.append("\n            | ").append(f);
        return s.toString();
    }

    static String name(boolean fromDsp, int cmd) {
        if (fromDsp) {
            switch (cmd) {
                case 0x00: return "receive";
                case 0x01: return "status";
                case 0x02: return "status2";
                case 0x03: return "counts";
                case 0x04: return "version";
                case 0x05: return "settings";
                case 0x06: return "settings-partial";
                case 0x1F: return "sub-command";
                case 0x45: return "request-battery";
                case 0xA5: return "A5";
                case 0xA6: return "af-shift";
                default: return cmd >= 0x40 && cmd <= 0x5F ? "request-" + String.format("%02X", cmd) : "?";
            }
        }
        switch (cmd) {
            case 0x00: return "";
            case 0x40: return "State";
            case 0x41: return "CpuSwitch";
            case 0x42: return "Mode";
            case 0x43: return "Ae";
            case 0x44: return "Af";
            case 0x45: return "Battery";
            case 0x46: return "46";
            case 0x47: return "Strobe47";
            case 0x48: return "Lens";
            case 0x49: return "Strobe";
            case 0x4A: return "Lv";
            case 0x4B: return "PreALv";
            case 0x4C: return "PreBLv";
            case 0x4D: return "BvadDiff";
            case 0x4E: return "Version";
            case 0x4F: return "Bvd";
            case 0x51: return "Debug";
            case 0x52: return "ReleaseCounts";
            case 0x53: return "Temperature";
            case 0x54: return "Bvad";
            case 0x56: return "ICcdOffset";
            case 0x57: return "AfPintShift";
            case 0x58: return "PowerOn";
            case 0x59: return "ShakeReduction";
            case 0x5A: return "LensCpu";
            case 0x5C: return "CameraSpec";
            case 0x5D: return "Adjust";
            case 0xA5: return "A5-ack";
            case 0xA6: return "A6-ack";
            default: return "?";
        }
    }

    static int b(int[] m, int i) { return 1 + i < m.length ? m[1 + i] & 0xFF : -1; }
    static int s8(int v) { return (byte) v; }

    // ---- DSP -> CPU ------------------------------------------------------------------------------------
    static String fieldsDsp(int cmd, int[] m) {
        int n = m.length - 1;
        switch (cmd) {
            case 0x01: if (n < 8) return "";
                return String.format("dsp-state(b1)=%02X%s shoot-flag(b5.1)=%d b4.5=%d [b1 01->02 at a release: C; names G]",
                        b(m, 1), b(m, 1) == 0x0B || b(m, 1) == 0x0C ? " (special AE program)" : "", (b(m, 5) >> 1) & 1, (b(m, 4) >> 5) & 1);
            case 0x02: return n < 1 ? "" : String.format("b0=%02X (echoed in State byte 3; bit5 blocks body sends, bit3 skips sub-IC read)", b(m, 0));
            case 0x03: return n < 4 ? "" : String.format("u16 %d, u16 %d [shots remaining in b2-3 after a shot: C value; G]", b(m, 0) << 8 | b(m, 1), b(m, 2) << 8 | b(m, 3));
            case 0x04: return n < 6 ? "" : String.format("DSP firmware %d.%02d, %02X %02X %02X %02X", b(m, 0), b(m, 1), b(m, 2), b(m, 3), b(m, 4), b(m, 5));
            case 0x05: return settings05(m);
            case 0x06: return settings06(m);
            case 0x1F: return n < 1 ? "" : sub1F(b(m, 0), n > 1 ? b(m, 1) : -1);
            case 0xA5: return n < 1 ? "" : String.format("u8 %d -> body 0x345E8 (echoed in 57 byte 2)", b(m, 0));
            case 0xA6: return n < 2 ? "" : String.format("AF focus shift %d (s16 -> body 0x345EA, echoed in 57 AfPintShift)", (short) (b(m, 0) << 8 | b(m, 1)));
            default:
                if (cmd >= 0x40 && cmd <= 0x5F) return "the DSP asks the body to send message " + String.format("%02X", cmd);
                return "";
        }
    }

    /** 1F sub value: one setting (body handlers 0xE48A8; meanings from kx-map-ae.md [C/L]). */
    static String sub1F(int sub, int v) {
        String what;
        switch (sub) {
            case 0x02: what = "Sv-mode ISO = " + iso(v); break;
            case 0x03: what = "sub 03 (-> 0x34672) = " + v; break;
            case 0x04: what = "ISO setting = " + (v == 0xFF ? "AUTO" : iso(v)); break;
            case 0x05: what = "auto-ISO min = " + iso(v); break;
            case 0x06: what = "auto-ISO max = " + iso(v); break;
            case 0x08: what = String.format("EV compensation = %+.2f EV [L]", (byte) v / 8.0); break;
            case 0x1F: what = "ISO expansion max Sv = " + iso(v) + " [L]"; break;
            case 0x20: what = "ISO expansion min Sv = " + iso(v) + " [L]"; break;
            case 0x21: what = "M-mode ISO = " + iso(v); break;
            case 0x3E: case 0x01: what = "program code = " + v; break;
            default: what = String.format("sub 0x%02X = %s (meaning unknown)", sub, v < 0 ? "-" : String.format("%02X", v));
        }
        return what + " (body table 0xE48A8)";
    }

    /** 05 settings: body unpacker 0xA24A0, byte -> body RAM. Byte k carries the same setting as 1F sub k (kx-map-ae.md). */
    static final String[] S05 = {
            "0x3456A", "0x34622(FF=keep, scene no.?)", "0x3466E Sv-mode ISO", "0x34672(FF=keep)", "ISO setting FF=AUTO via 0xA3C32", "0x3456B auto-ISO min", "0x3456C auto-ISO max", "0x34651",
            "0x34673 EV comp x8 (->43 b15)", "0x3456F", "lo 0x3457D hi 0x3457C", "lo 0x3457E", "0x3462D(FF=keep)", "0x34634", "0x3463C", "0x34640",
            "lo 0x34643 hi 0x34656", "lo 0x34645 hi 0x345A3", "0x34659", "lo 0x3465C hi 0x3465F", "lo 0x34583 hi 0x34584",
            "lo 0x34585 hi 0x34586", "lo 0x34587 hi 0x3458A", "lo 0xA3C7E hi 0xA3CBC", "0x3466F M-mode ISO", "lo 0x3458B hi 0x3458C",
            "lo 0x3458D hi 0x3458E", "lo 0x3458F hi 0x34590 (image tone)", "lo 0x34591 hi 0x345B2", "lo 0x34593 hi 0x34594",
            "lo 0x34595 hi 0x34596", "lo 0x34599 hi 0x3459A", "lo 0x3459B hi 0x3459C", "lo 0x345AF hi 0x3459F", "lo 0x345AA hi 0x345A2"};
    static final String[] TONES = {"Natural?", "Bright", "Portrait?", "Landscape?", "Vibrant?", "Muted?", "Monochrome", "Reversal?", "Cross?"};

    static String settings05(int[] m) {
        int n = m.length - 1;
        StringBuilder s = new StringBuilder();
        if (n >= 25) s.append(String.format("ISO %s, auto %s..%s, Sv-mode ISO %s, M-mode ISO %s, EV comp %+.2f; ", b(m, 4) == 0xFF ? "AUTO" : iso(b(m, 4)),
                iso(b(m, 5)), iso(b(m, 6)), iso(b(m, 2)), iso(b(m, 24)), (byte) b(m, 8) / 8.0));
        if (n >= 28) { int t = b(m, 27) >> 4; s.append(String.format("image tone %d%s; ", t, t < TONES.length ? " (" + TONES[t] + ")" : "")); }
        s.append("bytes -> body:");
        for (int i = 0; i < n; i++) s.append(String.format(" b%d=%02X%s", i, b(m, i), i < S05.length ? "(" + S05[i] + ")" : ""));
        return s.toString();
    }

    static String settings06(int[] m) {
        int n = m.length - 1;
        if (n < 9) return "";
        return String.format("b0=%02X(0x34622) user Tv %s (b1 TVD %02X -> 0x34662) user Av %s (b2 AVD %02X -> 0x34665) b3=%02X(0x34676) "
                        + "b4=%02X(0x34672) b5=%02X(0x3466E) b6=%02X(0x3462D) b7=%02X(0x34634) b8=%02X(0x34638) [Tv/Av: L]",
                b(m, 0), b(m, 1) == 0xFF ? "keep" : tvText(b(m, 1) == 0 ? 0x7C : b(m, 1)), b(m, 1),
                b(m, 2) == 0xFF ? "keep" : avText(b(m, 2) == 0 ? 0x74 : b(m, 2)), b(m, 2),
                b(m, 3), b(m, 4), b(m, 5), b(m, 6), b(m, 7), b(m, 8));
    }

    // ---- CPU -> DSP ------------------------------------------------------------------------------------
    static final String[] STATE = {"reset-init", "standby", "standby-dsp-awake", "power-up", "start-up", "camera-on", "shutdown",
            "special7", "special8", "special9", "special10", "special11", "special12", "special13", "special14", "?"};

    static String fieldsCpu(int cmd, int[] m) {
        int n = m.length - 1;
        switch (cmd) {
            case 0x40: if (n < 6) return "";
                return String.format("code %d (%s) exposure-seq(b0.4)=%d b1=%02X b2=%02X echo02(b3)=%02X idle(b4.0)=%d b4=%02X",
                        b(m, 0) & 15, STATE[b(m, 0) & 15], (b(m, 0) >> 4) & 1, b(m, 1), b(m, 2), b(m, 3), b(m, 4) & 1, b(m, 4));
            case 0x41: return n < 10 ? "" : cpuSwitch(m);
            case 0x42: return n < 1 ? "" : String.format("program code %02X (%s) b1=%02X sub-mode %d%s", b(m, 0), mode42(b(m, 0)), b(m, 1), b(m, 1) & 31,
                    n > 2 ? " rest " + KxInput.hex(m, 3) : "");
            case 0x43: return n < 16 ? (n < 5 ? "" : ae43(m)) : ae43(m) + String.format(", EV comp(b15) %+.2f", (byte) b(m, 15) / 8.0);
            case 0x44: return n < 12 ? "" : String.format("select area %d, in-focus area %d, predictor %d, defocus %d, integ %d ms, cal %d, contrast %d, precal %d, sensor %d",
                    b(m, 0) & 7, b(m, 2) & 7, b(m, 4), s8(b(m, 6)), 2 * b(m, 7), b(m, 8), b(m, 9), b(m, 10), b(m, 11));
            case 0x45: return n < 14 ? "" : String.format("kind %d state %d, level body %d grip %d, A/D %d %d %d %d %d %d",
                    b(m, 0) & 15, b(m, 0) >> 4, b(m, 1) >> 4, b(m, 1) & 15, b(m, 2) << 8 | b(m, 3), b(m, 4) << 8 | b(m, 5),
                    b(m, 6) << 8 | b(m, 7), b(m, 8) << 8 | b(m, 9), b(m, 10) << 8 | b(m, 11), b(m, 12) << 8 | b(m, 13));
            case 0x48: return n < 14 ? "" : lens48(m);
            case 0x49: case 0x47: return n < 4 ? "" : String.format("status %02X mode %d ext mode %d mag %d%s", b(m, 0), b(m, 1) & 15, b(m, 2) & 0x3F, b(m, 3),
                    n >= 12 ? String.format(" TTL DA A up/down %d/%d B up/down %d/%d", b(m, 8), b(m, 9), b(m, 10), b(m, 11)) : "");
            case 0x4A: case 0x4B: case 0x4C: case 0x4D: {
                StringBuilder s = new StringBuilder("16 x u8 (meanings unknown):");
                for (int i = 0; i < n; i++) s.append(' ').append(b(m, i));
                return s.toString();
            }
            case 0x4E: return n < 7 ? "" : String.format("body firmware %d.%02d, %02X %02X, id %02X %02X %02X", b(m, 0), b(m, 1), b(m, 2), b(m, 3), b(m, 4), b(m, 5), b(m, 6));
            case 0x53: return n < 3 ? "" : String.format("count %d, %d, %d", b(m, 0), s8(b(m, 1)), b(m, 2));
            case 0x57: return n < 4 ? "" : String.format("AF focus shift %d (s16, from A6), A5 value %d, %02X %02X", (short) (b(m, 0) << 8 | b(m, 1)), b(m, 2), b(m, 3), n > 4 ? b(m, 4) : 0);
            case 0x58: return n < 3 ? "" : String.format("previous off cause %d flag %d, wake source %s", b(m, 0) & 15, (b(m, 0) >> 4) & 1, wake(b(m, 1)));
            case 0x5C: return n < 4 ? "" : "constant " + KxInput.hex(m, 1);
            default: return "";
        }
    }

    static String wake(int v) {
        switch (v) { case 0xFF: return "FF cold reset"; case 0: return "0 main switch"; case 1: return "1 card cover"; case 2: return "2 USB/ext?";
            case 3: return "3 DISP held"; case 5: return "5 INFO held"; default: return String.valueOf(v); }
    }

    static String mode42(int v) {
        switch (v) { case 0: return "P/scene"; case 1: return "AUTO PICT"; case 2: return "P variant"; case 3: return "?3"; case 4: return "Tv";
            case 5: return "Av"; case 6: return "?6"; case 7: return "?7"; case 8: case 9: return "M"; case 0xA: return "ring off A"; case 0xB: case 0xC: return "special";
            case 0xD: return "?D"; case 0xF: return "Sv"; case 0x10: case 0x11: return "flash/bulb? [G]"; default: return "?"; }
    }

    static String cpuSwitch(int[] m) {
        StringBuilder held = new StringBuilder();
        for (KxInput.Button bt : KxInput.Button.values())
            if (bt.byteIx >= 0 && bt.mask != 0 && bt != KxInput.Button.HALF && bt != KxInput.Button.FULL && (b(m, bt.byteIx) & bt.mask) == 0) held.append(' ').append(bt);
        int sw = b(m, 0) & 3;
        String shutter = sw == 3 ? "" : sw == 2 ? " HALF" : " FULL";
        int dialIdx = (b(m, 3) >> 1) & 15;
        return String.format("held:%s%s dial %s (%02X) af/mf(b4.0)=%d ring-off-A(b7.0)=%d main-switch(b0.2)=%d card(b0.3)=%d e-dial %+d",
                shutter.isEmpty() && held.length() == 0 ? " none" : shutter, held, KxInput.Dial.fromIndex(dialIdx), b(m, 3) & 0x1E,
                b(m, 4) & 1, b(m, 7) & 1, (b(m, 0) >> 2) & 1, (b(m, 0) >> 3) & 1, s8(b(m, 9)));
    }

    static String ae43(int[] m) {
        int tvd = b(m, 0), avd = b(m, 1), svd = b(m, 2), xvd = b(m, 3);
        return String.format("TVD %02X = %s (TV8 %d), AVD %02X = %s (AV8 %d), SVD %02X = ISO %s (SV8 %d), XVD %02X = bias %+.1f EV, AEB XVD %02X, program mode(b6>>3) %d%s",
                tvd, tvText(tvd), tvd - KxBodyAe.TVD0, avd, avText(avd), avd - 0x44, svd, iso(svd), svd + 8, xvd, -(xvd - 0x40) / 8.0, b(m, 4), b(m, 6) >> 3,
                m.length > 17 ? String.format(", b15-16 %02X %02X", b(m, 15), b(m, 16)) : "");
    }

    static String lens48(int[] m) {
        KxBodyAe.Lens l = KxBodyAe.lensFor(m);
        return String.format("kind %d (b0 %02X), lens no. %d (b2), b3 %02X, LC0 %02X, LC2 %02X, LC8 %02X; LensType %d %d%s",
                b(m, 0) & 15, b(m, 0), b(m, 2), b(m, 3), b(m, 5), b(m, 7), b(m, 13), b(m, 0) & 15, b(m, 3), l != null ? " = " + l.name : "");
    }

    // ---- units -------------------------------------------------------------------------------------------
    static String tvText(int tvd) {
        double t = Math.pow(2, -(tvd - KxBodyAe.TVD0) / 8.0);
        return t >= 0.5 ? String.format("%.1f s", t) : String.format("1/%d s", Math.round(1 / t));
    }
    static String avText(int avd) { return String.format("f/%.1f", Math.pow(2, (avd - 0x44) / 16.0)); }
    static String iso(int svd) { return String.valueOf(Math.round(3.125 * Math.pow(2, (svd + 8) / 8.0))); }
}
