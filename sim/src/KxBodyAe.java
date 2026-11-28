import java.io.DataInput;
import java.io.DataOutput;
import java.io.IOException;
import java.util.*;

/**
 * Exposure and lens state of the scripted body CPU (agent "emu-tools", 2026-11-06). Used by {@link KxRelease} for the
 * {@code 43} Ae message of a release, by {@link KxInput#setDial} (a dial change is followed by a 43, like the real body's
 * 40/41/42/43 sequence 0xA7FF6), and by the scenario commands {@code ae}, {@code ae-next} and {@code lens}.
 *
 * <h3>43 Ae encoding [C]</h3>
 * TVD = TV8 + 0x43 (0x43 = 1 s, 0x1B = 30 s; agent map-dark, from the DSP's rational table 0x105D6220 and EXIF; -DtvdOffset),
 * AVD = AV8 + 0x44, SVD = SV8 - 8, XVD = 0x40 - 8 x (exposure compensation in EV), where X8 = APEX x 8
 * (Tv = -log2 t, Av = 2 log2 N, Sv = log2(ISO / 3.125)). Source: the DSP's AE INFO dump (0x103D1594) prints TV8 = TVD-0x44 (one off),
 * AV8 = AVD-0x44, SV8 = SVD+8, XV8 = XVD-0x40; a simulated capture with 43 7C 6C 28 40 has EXIF 1/125 s, f/5.6, ISO 200,
 * bias 0; the body's own defaults for a zero 06 Tv/Av are 0x7C (1/125 s) and 0x74 (f/8). The legacy release values
 * 38 28 30 00 therefore mean 2.8 s (EXIF "3 s"), f/0.3, ISO 400, bias +8 EV: they only worked because the DSP does not check.
 *
 * <h3>Programs (only with -DshootModes=true or after a scenario "ae" command; otherwise the legacy values stay)</h3>
 * Mode from the body's own mode dial (KxInput.dial). Ev = Bv + Sv, target T = Ev - compensation.
 * <pre>
 *   P, AUTO, scenes, movie : Av = clamp(T/2 - 1, lens), Tv = clamp(T - Av, 30 s .. 1/4000)
 *   Sv                     : the same with the user ISO (no auto ISO)
 *   Tv                     : Tv = user Tv, Av = clamp(T - Tv, lens)
 *   Av                     : Av = clamp(user Av, lens), Tv = clamp(T - Av)
 *   M                      : user Tv and Av (bulb: tv=bulb, the shutter stays open while FULL is held)
 *   ISO auto (P/Av/Tv)     : 200, raised up to 1600 to keep Tv >= 1/60 (P, Av) or Av within the lens (Tv)
 * </pre>
 * User Tv/Av default to the body's defaults (1/125 s, f/8); a 06 frame from the DSP (bytes 1 = TVD, 2 = AVD [L]) replaces
 * them, scenario "ae tv=... av=..." sets them. The lens range defaults to f/3.5 .. f/22 [G].
 *
 * <h3>Options</h3>
 * -DshootModes=true, -DshootBv=6, -DshootIso=200|auto, -DshootTv=1/125|30|bulb, -DshootAv=8, -DshootXv=0 (EV),
 * -DshootLens=NAME|HEX (sent with the first release or dial change; names in {@link #LENSES}), -DinputDial43=false.
 */
public class KxBodyAe implements KxState.Saveable {
    static final KxBodyAe inst = new KxBodyAe();

    boolean modes = Boolean.getBoolean("shootModes");
    double bv = Double.parseDouble(System.getProperty("shootBv", "6"));
    boolean isoAuto;
    double iso = 200;
    boolean isoSet, xvSet;          // set by -DshootIso/-DshootXv or "ae iso=/xv=": otherwise the DSP's settings are used
    // DSP settings (05 bytes = 1F sub numbers, kx-map-ae.md): defaults = the configured camera's / factory values [L]
    boolean dspIsoAuto = true;      // sub 04 (FF = AUTO, else fixed SVD)
    int dspIsoSvd = 0x28, dspAutoMin = 0x28, dspAutoMax = 0x40, dspSvIso = 0x28, dspMIso = 0x28;   // subs 04, 05, 06, 02, 21
    int dspComp8;                   // sub 08: EV compensation x8, s8, + = brighter [L]
    double userTv = 7;              // APEX Tv (1/128 s ~ 1/125)
    boolean bulb;
    double userAv = 6;              // APEX Av (f/8)
    double xv;                      // exposure compensation, EV (+ = brighter)
    double avMin = 2 * log2(3.5), avMax = 2 * log2(22);
    int[] next43;                   // one-shot override for the next release: TVD AVD SVD XVD (raw), -1 = computed
    int[] lens;                     // 67-byte 48 payload last sent by us (null: none)
    boolean lensPending;
    int dsp06Tv = -1, dsp06Av = -1; // from the DSP's 06 frame
    /** Last computed exposure (APEX), for logs and the release timing. */
    double lastTv, lastAv, lastSv, lastComp;
    static double svApex(int svd) { return (svd + 8) / 8.0; }
    boolean isSetAutoM(String mode) { return isoSet && isoAuto && mode.equals("M"); }

    /** DSP 05 settings frame: bytes are indexed like the body's 1F subs (kx-map-ae.md) [C for 02/04/05/06/08/21 targets]. */
    void dsp05(int[] d) {
        if (d.length < 25) return;
        if (d[2] != 0xFF) dspSvIso = d[2];
        sub04(d[4]);
        dspAutoMin = d[5]; dspAutoMax = d[6]; dspComp8 = (byte) d[8]; dspMIso = d[24];
        log("DSP 05: ISO %s, auto range %s..%s, Sv ISO %s, M ISO %s, EV comp %+.2f", dspIsoAuto ? "AUTO" : KxCpucomTrace.iso(dspIsoSvd),
                KxCpucomTrace.iso(dspAutoMin), KxCpucomTrace.iso(dspAutoMax), KxCpucomTrace.iso(dspSvIso), KxCpucomTrace.iso(dspMIso), dspComp8 / 8.0);
    }
    void sub04(int v) { if (v == 0xFF) dspIsoAuto = true; else { dspIsoAuto = false; dspIsoSvd = v; } }
    /** DSP 1F sub value (one setting changed). */
    void dsp1F(int sub, int v) {
        switch (sub) {
            case 0x02: dspSvIso = v; break;
            case 0x04: sub04(v); break;
            case 0x05: dspAutoMin = v; break;
            case 0x06: dspAutoMax = v; break;
            case 0x08: dspComp8 = (byte) v; break;
            case 0x21: dspMIso = v; break;
            default: return;
        }
        log("DSP 1F %02X %02X: ISO %s, auto range %s..%s, Sv ISO %s, M ISO %s, EV comp %+.2f", sub, v, dspIsoAuto ? "AUTO" : KxCpucomTrace.iso(dspIsoSvd),
                KxCpucomTrace.iso(dspAutoMin), KxCpucomTrace.iso(dspAutoMax), KxCpucomTrace.iso(dspSvIso), KxCpucomTrace.iso(dspMIso), dspComp8 / 8.0);
    }

    KxBodyAe() {
        String s = System.getProperty("shootIso", "200");
        if (s.equalsIgnoreCase("auto")) { isoAuto = true; iso = 200; } else iso = Double.parseDouble(s);
        isoSet = System.getProperty("shootIso") != null; xvSet = System.getProperty("shootXv") != null;
        String t = System.getProperty("shootTv");
        if (t != null) setTv(t);
        String a = System.getProperty("shootAv");
        if (a != null) userAv = third(2 * log2(Double.parseDouble(a)));
        xv = Double.parseDouble(System.getProperty("shootXv", "0"));
        String l = System.getProperty("shootLens");
        if (l != null) { lens = lensPayload(l); lensPending = true; }
    }

    static double log2(double x) { return Math.log(x) / Math.log(2); }
    /** Nominal camera values sit on the 1/3-stop APEX grid: 1/30 s = Tv 5, f/5.6 = Av 5, 30 s = Tv -5. */
    static double third(double apex) { return Math.round(apex * 3) / 3.0; }

    // ---- lenses ---------------------------------------------------------------------------------------------
    static class Lens {
        final String name, desc; final int[] payload;
        Lens(String name, String desc, String hex) { this.name = name; this.desc = desc; this.payload = KxInput.parseHex(hex); }
    }
    /**
     * Named 48 Lens payloads. They are the maker-note LensInfo (tag 0x0207, 67 bytes) of real K-x files: the DSP writes
     * the 48 payload verbatim into that tag [C], so a camera file's LensInfo is what its body sent [L].
     */
    static final List<Lens> LENSES = List.of(
            new Lens("kit18-55", "LensType 7 222, 18-55 kit zoom at 26.25 mm (ref/raw/RAW_PENTAX_KX.PEF; f/4 1/6 s shot)",
                    "87 30 00 de 52 28 d6 15 f9 74 65 92 21 a8 89 60 30 01 3f 69 3b ff ff ff de 21 74 65 91 00 78 08 00 00 00 00 00 df ff de 80 00 02 00 00 00 00 00 00 00 00 02 a0 20 ee cf 68 24 54 29 f7 02 80 fe fb 09 03"),
            new Lens("kit18-55-b", "LensType 7 222, same lens, another zoom/focus position (ref/raw/IMGP6431.DNG)",
                    "87 30 00 de 52 28 d6 14 45 74 26 8f 21 59 ab 60 30 01 51 7c fb ff ff ff de 21 76 28 8c 20 9a 08 00 00 00 00 00 cf f0 de 80 00 9c 02 00 00 00 00 00 00 00 03 cf 97 0f 20 97 f3 f3 de 04 04 c0 0f f9 0c 03"),
            new Lens("none", "all zero: lens kind 0 (no lens / no CPU contacts) [G]", zeros(67)));

    static String zeros(int n) { StringBuilder s = new StringBuilder(); for (int i = 0; i < n; i++) s.append(i > 0 ? " 00" : "00"); return s.toString(); }

    /** NAME from {@link #LENSES}, or hex bytes (padded with zeros to 67). */
    static int[] lensPayload(String spec) {
        for (Lens l : LENSES) if (l.name.equalsIgnoreCase(spec.trim())) return l.payload.clone();
        int[] h = KxInput.parseHex(spec.replace(',', ' '));
        if (h.length > 67) throw new IllegalArgumentException("48 payload longer than 67 bytes");
        return Arrays.copyOf(h, 67);
    }
    static Lens lensFor(int[] msg48) {
        outer:
        for (Lens l : LENSES) {
            if (msg48.length - 1 < l.payload.length) continue;
            for (int i = 0; i < 4; i++) if ((msg48[1 + i] & 0xFF) != l.payload[i]) continue outer;
            return l;
        }
        return null;
    }

    /** Queue a 48 Lens frame (emulator thread or before the run; the body queue is drained by the DSP). */
    void sendLens(int[] payload) {
        lens = payload.clone(); lensPending = false;
        int[] m = new int[68];
        m[0] = 0x48;
        System.arraycopy(payload, 0, m, 1, 67);
        if (KxInput.body != null) { KxInput.body.queue.add(m); log("lens: queued 48 %s", KxInput.hex(m, 1)); }
    }
    void flushLens() { if (lensPending && lens != null) sendLens(lens); }

    // ---- settings ---------------------------------------------------------------------------------------------
    /** "1/250", "30", "2.5s", "bulb" -> user Tv. */
    void setTv(String s) {
        String u = s.trim().toLowerCase(Locale.ROOT).replace("s", "").replace("\"", "");
        if (u.equals("bulb") || u.equals("bulb") || u.equals("b")) { bulb = true; return; }
        bulb = false;
        userTv = third(-log2(seconds(u)));
    }
    static double seconds(String u) {
        if (u.contains("/")) { String[] t = u.split("/"); return Double.parseDouble(t[0]) / Double.parseDouble(t[1]); }
        return Double.parseDouble(u);
    }

    /** Scenario "ae k=v ...": bv iso tv av xv lens-min lens-max mode(=dial|legacy). Switches the program model on. */
    void apply(String[] kv) {
        modes = true;
        for (String a : kv) {
            String[] t = a.split("=", 2);
            if (t.length != 2) throw new IllegalArgumentException("expected key=value, got '" + a + "'");
            String k = t[0].toLowerCase(Locale.ROOT), v = t[1];
            switch (k) {
                case "bv": bv = Double.parseDouble(v); break;
                case "iso": isoSet = !v.equalsIgnoreCase("dsp"); if (v.equalsIgnoreCase("auto")) isoAuto = true; else if (isoSet) { isoAuto = false; iso = Double.parseDouble(v); } break;
                case "tv": setTv(v); dsp06Tv = -1; break;
                case "av": userAv = third(2 * log2(Double.parseDouble(v.replace("f/", "")))); dsp06Av = -1; break;
                case "xv": case "ev": xvSet = !v.equalsIgnoreCase("dsp"); if (xvSet) xv = Double.parseDouble(v); break;
                case "fmin": avMin = 2 * log2(Double.parseDouble(v)); break;
                case "fmax": avMax = 2 * log2(Double.parseDouble(v)); break;
                case "mode": modes = !v.equalsIgnoreCase("legacy"); break;
                default: throw new IllegalArgumentException("unknown ae key '" + k + "' (bv iso tv av xv fmin fmax mode)");
            }
        }
    }
    static void check(String[] kv) { new KxBodyAe().apply(kv); }

    /** Scenario "ae-next tv=.. av=.. iso=.. xv=.." or raw "ae-next 7C 6C 28 40": the 43 bytes of the next release only. */
    void applyNext(String[] a) { next43 = parseNext(a); log("next release 43 override: %s", hex4(next43)); }
    static int[] parseNext(String[] a) {
        int[] r = {-1, -1, -1, -1};
        if (a.length > 0 && !a[0].contains("=")) {
            for (int i = 0; i < a.length && i < 4; i++) r[i] = Integer.parseInt(a[i], 16);
            return r;
        }
        for (String s : a) {
            String[] t = s.split("=", 2);
            if (t.length != 2) throw new IllegalArgumentException("expected key=value or hex bytes, got '" + s + "'");
            String k = t[0].toLowerCase(Locale.ROOT), v = t[1].replace("f/", "");
            switch (k) {
                case "tv": r[0] = tvd(third(-log2(seconds(v.replace("s", ""))))); break;
                case "av": r[1] = avd(third(2 * log2(Double.parseDouble(v)))); break;
                case "iso": case "sv": r[2] = svd(log2(Double.parseDouble(v) / 3.125)); break;
                case "xv": case "ev": r[3] = xvd(Double.parseDouble(v)); break;
                case "tvd": r[0] = Integer.parseInt(v, 16); break;
                case "avd": r[1] = Integer.parseInt(v, 16); break;
                case "svd": r[2] = Integer.parseInt(v, 16); break;
                case "xvd": r[3] = Integer.parseInt(v, 16); break;
                default: throw new IllegalArgumentException("unknown ae-next key '" + k + "' (tv av iso xv tvd avd svd xvd)");
            }
        }
        return r;
    }

    /** DSP 06 frame seen (from the BodyCpu reply hook): user Tv/Av [L]. */
    void dsp06(int[] data) {
        if (data.length < 3) return;
        if (data[1] != 0xFF) dsp06Tv = data[1] == 0 ? 0x7C : data[1];
        if (data[2] != 0xFF) dsp06Av = data[2] == 0 ? 0x74 : data[2];
        log("DSP 06: user Tv %s, user Av %s", dsp06Tv < 0 ? "-" : KxCpucomTrace.tvText(dsp06Tv), dsp06Av < 0 ? "-" : KxCpucomTrace.avText(dsp06Av));
    }

    // ---- exposure -----------------------------------------------------------------------------------------------
    /** TVD zero point: 0x43 = 1 s (map-dark: rational table 0x105D6220 indexed by TVD-0x1B, EXIF) [C]; the AE INFO dump prints TVD-0x44. */
    static final int TVD0 = Integer.decode(System.getProperty("tvdOffset", "0x43"));
    static int tvd(double tv) { return clampByte((int) Math.round(tv * 8) + TVD0); }
    static int avd(double av) { return clampByte((int) Math.round(av * 8) + 0x44); }
    static int svd(double sv) { return clampByte((int) Math.round(sv * 8) - 8); }
    static int xvd(double ev) { return clampByte(0x40 - (int) Math.round(ev * 8)); }
    static int clampByte(int v) { return Math.max(0, Math.min(255, v)); }
    static final double TV_MIN = -5, TV_MAX = 12;   // 32 s .. 1/4096 (displayed 30 s .. 1/4000)

    double uTv() { return dsp06Tv >= 0 ? (dsp06Tv - TVD0) / 8.0 : userTv; }
    double uAv() { return dsp06Av >= 0 ? (dsp06Av - 0x44) / 8.0 : userAv; }

    /** 43 bytes TVD AVD SVD XVD for the current dial position (program model). */
    int[] compute(KxInput.Dial dial) {
        double sv = log2(iso / 3.125), tv, av, comp = xvSet ? xv : dspComp8 / 8.0;
        double autoMin = log2(200 / 3.125), autoMax = log2(1600 / 3.125);
        boolean autoIso = isoAuto;
        if (!isoSet) {                  // the DSP's ISO settings (05 / 1F subs)
            autoIso = dspIsoAuto; sv = svApex(dspIsoAuto ? dspAutoMin : dspIsoSvd);
            autoMin = svApex(dspAutoMin); autoMax = svApex(dspAutoMax);
            if (dial == KxInput.Dial.SV) sv = svApex(dspSvIso);
            if (dial == KxInput.Dial.M) sv = svApex(dspMIso);
        }
        String mode;
        switch (dial) {
            case TV: mode = "Tv"; break;
            case AV: mode = "Av"; break;
            case M: mode = "M"; break;
            case SV: mode = "Sv"; break;
            default: mode = "P"; break;
        }
        boolean auto = autoIso && !mode.equals("Sv") && !mode.equals("M");
        if (isSetAutoM(mode)) sv = log2(200 / 3.125);
        for (int pass = 0; ; pass++) {
            double t = bv + sv - comp;
            switch (mode) {
                case "Tv": tv = clamp(uTv(), TV_MIN, TV_MAX); av = clamp(t - tv, avMin, avMax); break;
                case "Av": av = clamp(uAv(), avMin, avMax); tv = clamp(t - av, TV_MIN, TV_MAX); break;
                case "M": tv = bulb ? TV_MIN : uTv(); av = uAv(); break;   // bulb: 43 says 32 s [G: what the real body sends is unknown]
                default: av = clamp(t / 2 - 1, avMin, avMax); tv = clamp(t - av, TV_MIN, TV_MAX); break;
            }
            boolean under = mode.equals("Tv") ? (t - tv) < avMin - 0.01 : tv < 6 - 0.01;
            if (!auto || !under || sv >= autoMax - 0.01 || pass > 20) break;
            sv = Math.min(sv + 1 / 3.0, autoMax);
        }
        lastTv = tv; lastAv = av; lastSv = sv;
        lastComp = comp;
        return new int[]{tvd(tv), avd(av), svd(sv), xvd(comp)};
    }
    static double clamp(double v, double lo, double hi) { return Math.max(lo, Math.min(hi, v)); }

    /** The 43 message (cmd + 24 bytes) for a release or a dial change, given the legacy values (KxRelease.computeAe). */
    int[] message(int[] legacy, boolean consumeNext) {
        int[] v;
        if (modes) v = compute(KxInput.dial);
        else { v = new int[]{legacy[0], legacy[1], legacy[2], 0}; lastTv = (v[0] - TVD0) / 8.0; }
        if (next43 != null) {
            for (int i = 0; i < 4; i++) if (next43[i] >= 0) v[i] = next43[i];
            lastTv = (v[0] - TVD0) / 8.0;
            if (consumeNext) { log("43 override used for this release: %s", hex4(next43)); next43 = null; }
        }
        int[] m = new int[25];
        m[0] = 0x43;
        for (int i = 0; i < 4; i++) m[1 + i] = v[i];
        if (modes) m[16] = (int) Math.round(lastComp * 8) & 0xFF;   // 43 b15 = EV comp (body 0x34673, from 05 b8 / sub 08) [L]
        return m;
    }

    /** Shutter-open time of a release in steps, from the TVD actually sent (modes / override); null = legacy timing. */
    long shutterSteps(int tvdSent, boolean legacyTiming) {
        if (legacyTiming) return -1;
        return Math.max(1_000_000L, Math.round(KxRelease.STEPS_PER_S * Math.pow(2, -(tvdSent - TVD0) / 8.0)));
    }

    static String hex4(int[] v) {
        StringBuilder s = new StringBuilder();
        for (int x : v) s.append(s.length() > 0 ? " " : "").append(x < 0 ? "--" : String.format("%02X", x));
        return s.toString();
    }
    static void log(String fmt, Object... a) { KxDevices.log.println(String.format("BODYAE step=%d ", KxBoot.step) + String.format(fmt, a)); }

    // ---- save-state ------------------------------------------------------------------------------------------------
    public void save(DataOutput o) throws IOException {
        o.writeInt(2);
        o.writeBoolean(modes); o.writeDouble(bv); o.writeBoolean(isoAuto); o.writeDouble(iso); o.writeDouble(userTv); o.writeBoolean(bulb);
        o.writeDouble(userAv); o.writeDouble(xv); o.writeDouble(avMin); o.writeDouble(avMax);
        o.writeInt(dsp06Tv); o.writeInt(dsp06Av);
        o.writeBoolean(next43 != null); if (next43 != null) for (int x : next43) o.writeInt(x);
        o.writeBoolean(lens != null); if (lens != null) for (int x : lens) o.writeByte(x);
        o.writeBoolean(lensPending);
        o.writeBoolean(dspIsoAuto); o.writeInt(dspIsoSvd); o.writeInt(dspAutoMin); o.writeInt(dspAutoMax); o.writeInt(dspSvIso); o.writeInt(dspMIso); o.writeInt(dspComp8);
        o.writeBoolean(isoSet); o.writeBoolean(xvSet);
    }
    public void load(DataInput in) throws IOException {
        if (in.readInt() != 2) throw new IOException("KxBodyAe: unknown state version");
        // Settings given on this run's command line win over the snapshot's.
        boolean m = in.readBoolean(); double b = in.readDouble(); boolean ia = in.readBoolean(); double isv = in.readDouble();
        double ut = in.readDouble(); boolean bu = in.readBoolean(); double ua = in.readDouble(); double x = in.readDouble();
        avMin = in.readDouble(); avMax = in.readDouble();
        dsp06Tv = in.readInt(); dsp06Av = in.readInt();
        next43 = in.readBoolean() ? new int[]{in.readInt(), in.readInt(), in.readInt(), in.readInt()} : null;
        int[] l = null; if (in.readBoolean()) { l = new int[67]; for (int i = 0; i < 67; i++) l[i] = in.readUnsignedByte(); }
        boolean lp = in.readBoolean();
        dspIsoAuto = in.readBoolean(); dspIsoSvd = in.readInt(); dspAutoMin = in.readInt(); dspAutoMax = in.readInt(); dspSvIso = in.readInt(); dspMIso = in.readInt(); dspComp8 = in.readInt();
        boolean is = in.readBoolean(), xs = in.readBoolean();
        if (System.getProperty("shootModes") == null) modes = m;
        if (System.getProperty("shootBv") == null) bv = b;
        if (System.getProperty("shootIso") == null) { isoAuto = ia; iso = isv; isoSet = is; }
        if (System.getProperty("shootTv") == null) { userTv = ut; bulb = bu; }
        if (System.getProperty("shootAv") == null) userAv = ua;
        if (System.getProperty("shootXv") == null) { xv = x; xvSet = xs; }
        if (System.getProperty("shootLens") == null) { lens = l; lensPending = lp; }
    }
}
