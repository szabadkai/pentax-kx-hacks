import java.util.*;

/**
 * Scenario commands of agent "emu-tools" (2026-11-06), kept out of {@link KxScenario} so that file only carries hooks.
 *
 * <pre>
 *   ae k=v ...            body exposure state (KxBodyAe); switches the release 43 from the legacy fixed values to the
 *                         program model: bv=APEX iso=200|auto tv=1/250|30|bulb av=8 xv=-0.7 fmin=3.5 fmax=22 mode=dial|legacy
 *   ae-next k=v ...       43 for the next release only: tv= av= iso= xv= (units) or tvd= avd= svd= xvd= (hex); or 4 raw hex bytes
 *   lens NAME|HEX...      send a 48 Lens message: kit18-55, kit18-55-b, none (KxBodyAe.LENSES), or up to 67 hex bytes
 *   continuous on|off     body re-fires while FULL is held (continuous drive, -DshootFps)
 *   burst N [TIMEOUT]     hold FULL with continuous drive until N frames are exposed (or the DSP stops accepting them),
 *                         release, wait until they are on the card; an expect (N exposed and written)
 *   expect-exif PATH|last exposure=1/125 fnumber=5.6 iso=200 bias=-0.7 program=3 focal=26.25
 *                         EXIF of a card JPEG (exposure within 8 %, ISO/program exact, others within 3 %)
 *   shoot [TIMEOUT] [hold=STEPS]   (KxScenario) hold= keeps FULL down that long from the command: bulb exposures
 * </pre>
 */
public class KxScenarioTools {
    static final Set<String> VERBS = new HashSet<>(Arrays.asList("ae", "ae-next", "lens", "burst", "continuous", "expect-exif", "cov-mark", "memhex"));
    static final Set<String> SYNCED = new HashSet<>(Arrays.asList("burst", "expect-exif", "cov-mark"));

    static boolean holdArg(String x) { return x.toLowerCase(Locale.ROOT).startsWith("hold="); }

    static void check(String verb, String[] a) {
        switch (verb) {
            case "ae": KxScenario.need(a, 1); KxBodyAe.check(a); break;
            case "ae-next": KxScenario.need(a, 1); KxBodyAe.parseNext(a); break;
            case "lens": KxScenario.need(a, 1); KxBodyAe.lensPayload(String.join(" ", a)); break;
            case "burst": KxScenario.need(a, 1); Integer.parseInt(a[0]); if (a.length > 1) KxScenario.num(a[1]); break;
            case "continuous": KxScenario.need(a, 1); if (!a[0].matches("(?i)on|off")) throw new IllegalArgumentException("continuous on|off"); break;
            case "expect-exif": KxScenario.need(a, 2); for (int i = 1; i < a.length; i++) exifCond(a[i]); break;
            default: break;
        }
    }

    /** Executes one command; false = it blocks (burst). */
    static boolean run(KxScenario.Cmd c) {
        String[] a = c.args;
        switch (c.verb) {
            case "ae": KxBodyAe.inst.apply(a); KxBodyAe.log("scenario ae %s -> modes %s", String.join(" ", a), KxBodyAe.inst.modes); break;
            case "ae-next": KxBodyAe.inst.applyNext(a); break;
            case "lens": {
                int[] p = KxBodyAe.lensPayload(String.join(" ", a));
                KxBodyAe.inst.lens = p; KxBodyAe.inst.lensPending = false;
                int[] msg = new int[68]; msg[0] = 0x48; System.arraycopy(p, 0, msg, 1, 67);
                KxInput.sendRaw(msg);
                break;
            }
            case "continuous": KxRelease.continuous = a[0].equalsIgnoreCase("on"); break;
            case "burst": {
                KxRelease r = KxRelease.inst;
                if (r == null) { KxScenario.expect(c, false, "no release sequencer"); break; }
                KxRelease.continuous = true;
                burstCmd = c; burstWant = Integer.parseInt(a[0]); burstExp0 = r.exposures; burstFile0 = r.written; burstReleased = false;
                burstAborted0 = r.aborted; burstFrom = KxBoot.step; r.burstMax = burstWant;
                burstUntil = KxBoot.step + (a.length > 1 ? KxScenario.num(a[1]) : 400_000_000L + 300_000_000L * burstWant);
                KxInput.press(KxInput.Button.FULL);
                return false;   // blocks until burstTick() is done
            }
            case "expect-exif": expectExif(c); break;
            case "cov-mark": KxCov.mark(); break;
            case "memhex": {   // cov-shoot: memhex ADDR LEN [ADDR2 LEN2] -> "MEMHEX addr: bytes" lines (16 per line)
                for (int k = 0; k + 1 < a.length; k += 2) {
                    int ad = KxScenario.addr(a[k]); int len = (int) KxScenario.num(a[k + 1]);
                    for (int o = 0; o < len; o += 16) {
                        StringBuilder sb = new StringBuilder(String.format("MEMHEX %08X:", ad + o));
                        for (int j = o; j < Math.min(len, o + 16); j++) sb.append(String.format(" %02X", KxInput.mem.loadUnsigned8(ad + j, null)));
                        System.out.println(sb);
                    }
                }
                break;
            }   // cov-shoot: start the OUT.shot.tsv coverage window here
            default: break;
        }
        return true;
    }

    static KxScenario.Cmd burstCmd;
    static int burstWant, burstExp0, burstFile0, burstAborted0;
    static long burstUntil, burstFrom;
    static boolean burstReleased;

    /**
     * "burst N [TIMEOUT]": hold FULL with continuous drive on; release after N exposures, or when the body sequencer
     * stops the burst (the DSP did not signal ready again), or at the timeout; then wait until every exposed frame is
     * on the card. Passes when N frames were exposed and written.
     */
    static boolean burstTick(long now) {
        KxRelease r = KxRelease.inst;
        int got = r.exposures - burstExp0;
        boolean ended = got > 0 && r.phase == KxRelease.Phase.IDLE;          // the sequencer stopped the burst
        boolean neverReady = got == 0 && r.aborted > burstAborted0;
        if (!burstReleased && (got >= burstWant || ended || neverReady || now > burstUntil)) {
            KxInput.release(KxInput.Button.FULL); burstReleased = true;
            System.out.printf("SCENARIO burst: %d frame(s) exposed, releasing FULL at step %d%n", got, now);
        }
        if (!burstReleased) return false;
        boolean filesDone = r.written - burstFile0 >= got && r.phase == KxRelease.Phase.IDLE;
        if (!filesDone && now <= burstUntil + 600_000_000L) return false;
        KxScenario.Cmd c = burstCmd; burstCmd = null; KxScenario.cursor = now; r.burstMax = 0;
        KxScenario.expect(c, got == burstWant && r.written - burstFile0 >= got,
                String.format("%d of %d frames exposed, %d written, last %s %d bytes, %.1fM steps", got, burstWant, r.written - burstFile0,
                        r.lastPath, r.lastSize, (now - burstFrom) / 1e6));
        return true;
    }

    static void exifCond(String s) {
        if (!s.toLowerCase(Locale.ROOT).matches("(exposure|fnumber|iso|bias|program|focal)=[-+0-9./]+"))
            throw new IllegalArgumentException("bad EXIF condition '" + s + "' (exposure=1/125 fnumber=5.6 iso=200 bias=-0.7 program=3 focal=26.25)");
    }

    /** "expect-exif PATH|last exposure=1/125 fnumber=5.6 iso=200 bias=0 program=3 focal=26.25" on a card JPEG. */
    static void expectExif(KxScenario.Cmd c) {
        String[] a = c.args;
        String path = KxScenario.cardPath(a[0]);
        try (KxCard k = KxCard.open()) {
            if (k == null) { KxScenario.expect(c, false, "no card (-DsdImage)"); return; }
            KxCard.Entry e = path.isEmpty() ? null : k.find(path);
            if (e == null || e.dir) { KxScenario.expect(c, false, path + " not on the card"); return; }
            Map<Integer, Double> x = exif(k.read(e));
            StringBuilder d = new StringBuilder(e.path);
            boolean ok = true;
            for (int i = 1; i < a.length; i++) {
                String[] t = a[i].toLowerCase(Locale.ROOT).split("=");
                int tag = t[0].equals("exposure") ? 0x829A : t[0].equals("fnumber") ? 0x829D : t[0].equals("iso") ? 0x8827
                        : t[0].equals("bias") ? 0x9204 : t[0].equals("program") ? 0x8822 : 0x920A;
                double want = KxBodyAe.seconds(t[1]);
                Double got = x.get(tag);
                double tol = tag == 0x829A ? 0.08 * want : tag == 0x8827 || tag == 0x8822 ? 0.5 : Math.max(0.03 * Math.abs(want), 0.051);
                boolean m = got != null && Math.abs(got - want) <= tol;
                ok &= m;
                d.append(String.format(" %s=%s%s", t[0], got == null ? "missing" : fmt(tag, got), m ? "" : " (want " + t[1] + ")"));
            }
            KxScenario.expect(c, ok, d.toString());
        } catch (Exception ex) { KxScenario.expect(c, false, path + ": " + ex); }
    }
    static String fmt(int tag, double v) {
        if (tag == 0x829A && v < 0.5) return "1/" + Math.round(1 / v);
        return v == Math.rint(v) ? String.valueOf((long) v) : String.format("%.2f", v);
    }

    /** Minimal EXIF reader: rational/short/long values of IFD0 and the Exif IFD, by tag. */
    static Map<Integer, Double> exif(byte[] j) {
        Map<Integer, Double> r = new HashMap<>();
        int i = 2;
        while (i + 4 < j.length && (j[i] & 0xFF) == 0xFF) {
            int mk = j[i + 1] & 0xFF, len = (j[i + 2] & 0xFF) << 8 | (j[i + 3] & 0xFF);
            if (mk == 0xE1 && j[i + 4] == 'E' && j[i + 5] == 'x') { readIfd(j, i + 10, i + 10, true, r); break; }
            if (mk == 0xDA) break;
            i += 2 + len;
        }
        return r;
    }
    static void readIfd(byte[] j, int tiff, int at, boolean first, Map<Integer, Double> r) {
        boolean be = j[tiff] == 'M';
        java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(j).order(be ? java.nio.ByteOrder.BIG_ENDIAN : java.nio.ByteOrder.LITTLE_ENDIAN);
        int ifd = first ? tiff + b.getInt(tiff + 4) : at;
        int n = b.getShort(ifd) & 0xFFFF;
        for (int k = 0; k < n; k++) {
            int p = ifd + 2 + 12 * k, tag = b.getShort(p) & 0xFFFF, typ = b.getShort(p + 2) & 0xFFFF;
            if (tag == 0x8769) { readIfd(j, tiff, tiff + b.getInt(p + 8), false, r); continue; }
            double v;
            switch (typ) {
                case 3: v = b.getShort(p + 8) & 0xFFFF; break;
                case 4: v = b.getInt(p + 8) & 0xFFFFFFFFL; break;
                case 5: { int o = tiff + b.getInt(p + 8); long den = b.getInt(o + 4) & 0xFFFFFFFFL; v = den == 0 ? 0 : (b.getInt(o) & 0xFFFFFFFFL) / (double) den; break; }
                case 10: { int o = tiff + b.getInt(p + 8); int den = b.getInt(o + 4); v = den == 0 ? 0 : b.getInt(o) / (double) den; break; }
                default: continue;
            }
            r.put(tag, v);
        }
    }

}
