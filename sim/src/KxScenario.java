import com.nikonhacker.emu.memory.DebuggableMemory;

import java.awt.image.BufferedImage;
import java.io.File;
import java.util.*;
import java.util.zip.CRC32;

/**
 * Scripted scenario runner (-Dscenario=FILE) for regression tests. One command per line, '#' comments.
 *
 * <pre>
 *   at 200M press MENU          # absolute: run when the instruction count reaches 200M
 *   wait 20M                    # the next command runs 20M instructions after the previous one ran
 *   key DOWN                    # press + release (KxInput spaces them by the input gap)
 *   press B / release B         # buttons: see KxInput.Button (MENU OK UP DOWN LEFT RIGHT INFO PLAY ...)
 *   dial AV                     # mode dial (KxInput.Dial)
 *   edial -1                    # rear e-dial clicks
 *   send 40 05 00 00 00 01 00   # raw body-CPU message (cmd + data)
 *   hold-at-boot MENU           # power on with MENU held (rewrites the start-up 41 frames; applied at load)
 *   sync                        # wait until every queued input has been delivered
 *   shot NAME [lcd|panel|tv|region|ui]        # OUT/NAME.png
 *   crc lcd|panel|tv|region|ui|mem ADDR LEN   # print a CRC32
 *   expect-crc TARGET HEX       # fail on mismatch (writes OUT/FAIL_lineN_TARGET.png for images)
 *   expect-mem ADDR HEXBYTES    # memory bytes (CPU address)
 *   expect-nonblank [lcd]       # fail when the LCD view is all black
 *   shoot [TIMEOUT]             # full press via KxInput; KxRelease plays the body side; release the button after
 *                               # the exposure; continue once a new file is complete on the card (counts as an expect;
 *                               # default timeout 400M, fails on timeout or when the DSP never signals ready)
 *   expect-file PATH|last [size=N] [size>N] [size<N] [chroma<X] [chroma>X] [absent]
 *                               # a file on the SD card (-DsdImage); 'last' = the file of the last shoot;
 *                               # chroma = mean sqrt(dCb^2+dCr^2) of the decoded JPEG (0 = grey; KxCard.chroma)
 *   expect-files N              # number of complete (size > 0) files in the DCIM sub-folders
 *   expect-decoded [WxH]        # the JPEG decode model (KxJpeg, playback) has finished a full decode (of WxH)
 *   card-get PATH|last NAME     # copy a file from the card to OUT/NAME
 *   log TEXT                    # print a line
 *   end                         # stop here (the run also stops after the last command)
 * </pre>
 * Numbers take K/M suffixes (200M = 200,000,000 instructions). shot/crc/expect/end first wait for
 * {@link KxInput#idle()} so a screen is never taken while a key frame is still in the queue.
 * CRCs of images are CRC32 over B,G,R bytes per pixel, row-major: exactly what -DdumpRegion prints.
 *   lcd    = 640x480 4:3 view of the LCD composite (KxDisplay), panel = native panel dots, tv = TV-out view;
 *   region = UI draw buffer 0xCF378C00 640x480 through the OSD palette = -DdumpRegion=CF378C00:640:480:640:pal;
 *   dev = the same for 0xCF4EFC00, where the MODSET screen and the Development Menus draw;
 *   ui     = the same buffer's raw palette indices (CRC of the 307200 bytes; independent of the palette);
 *   mem ADDR LEN = raw bytes.
 * Exit code (also without a GUI): 0 = all expects passed, 1 = an expect failed, 2 = incomplete
 * (instruction limit hit before the last command).
 */
public class KxScenario {
    static final int UI_BUF = 0xCF378C00, UI_W = 640, UI_H = 480;
    /** "dev" target: the Development Menu / MODSET screens draw into this 640x480 buffer, not UI_BUF (debugmode). */
    static final int DEV_BUF = 0xCF4EFC00;

    static class Cmd {
        final int line; final long at; final String verb; final String[] args; final String text;
        Cmd(int line, long at, String verb, String[] args, String text) { this.line = line; this.at = at; this.verb = verb; this.args = args; this.text = text; }
    }

    static final List<Cmd> cmds = new ArrayList<>();
    static String name = "scenario";
    static boolean loaded, done;
    static int idx, failures, expects;
    static long cursor;           // step the next relative command is due
    static volatile long doneStep = -1;
    static final List<String> failText = new ArrayList<>();

    static boolean active() { return loaded && !done; }

    static void load(File f) throws java.io.IOException {
        name = f.getName();
        List<Cmd> parsed = parse(java.nio.file.Files.readAllLines(f.toPath()));
        for (Cmd c : parsed) {
            if (c.verb.equals("hold-at-boot")) { for (String a : c.args) KxInput.holdAtBoot(KxInput.Button.parse(a)); continue; }
            cmds.add(c);
        }
        loaded = true;
        System.out.printf("SCENARIO %s: %d commands%n", name, cmds.size());
    }

    static final Set<String> VERBS = new HashSet<>(Arrays.asList("press", "release", "key", "dial", "edial", "send", "hold-at-boot",
            "wait", "sync", "shot", "crc", "expect-crc", "expect-mem", "expect-nonblank", "log", "end",
            "shoot", "expect-file", "expect-files", "card-get", "card-eject", "card-insert", "expect-decoded"));
    static { VERBS.addAll(KxScenarioTools.VERBS); }   // emu-tools: ae ae-next lens burst continuous expect-exif
    static final Set<String> SYNCED = new HashSet<>(Arrays.asList("sync", "shot", "crc", "expect-crc", "expect-mem", "expect-nonblank", "end",
            "shoot", "expect-file", "expect-files", "card-get", "card-eject", "card-insert", "expect-decoded"));
    static { SYNCED.addAll(KxScenarioTools.SYNCED); }

    /** Parse and check a scenario; throws IllegalArgumentException with the line number on errors. */
    static List<Cmd> parse(List<String> lines) {
        List<Cmd> out = new ArrayList<>();
        for (int n = 0; n < lines.size(); n++) {
            String l = lines.get(n).replaceAll("#.*", "").trim();
            if (l.isEmpty()) continue;
            String[] t = l.split("\\s+");
            int k = 0; long at = -1;
            try {
                if (t[0].equalsIgnoreCase("at")) { at = num(t[1].replaceAll(":$", "")); k = 2; }
                if (k >= t.length) throw new IllegalArgumentException("missing command");
                String verb = t[k].toLowerCase(Locale.ROOT);
                if (!VERBS.contains(verb)) throw new IllegalArgumentException("unknown command '" + t[k] + "'");
                String[] args = Arrays.copyOfRange(t, k + 1, t.length);
                Cmd c = new Cmd(n + 1, at, verb, args, l);
                check(c);
                out.add(c);
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("scenario line " + (n + 1) + ": " + e.getMessage() + "  [" + l + "]");
            }
        }
        return out;
    }

    static void check(Cmd c) {
        String[] a = c.args;
        switch (c.verb) {
            case "press": case "release": case "key": need(a, 1); KxInput.Button.parse(a[0]); break;
            case "hold-at-boot": need(a, 1); for (String x : a) KxInput.Button.parse(x); if (c.at >= 0) throw new IllegalArgumentException("hold-at-boot takes no time"); break;
            case "dial": need(a, 1); KxInput.Dial.parse(a[0]); break;
            case "edial": need(a, 1); Integer.parseInt(a[0].replace("+", "")); break;
            case "send": need(a, 2); KxInput.parseHex(String.join(" ", a)); break;
            case "wait": need(a, 1); num(a[0]); break;
            case "shot": need(a, 1); if (a.length > 1) what(a[1]); break;
            case "crc": need(a, 1); target(a, 0); break;
            case "expect-crc": need(a, 2); { int i = target(a, 0); if (i >= a.length) throw new IllegalArgumentException("missing CRC"); Long.parseLong(a[i], 16); } break;
            case "expect-mem": need(a, 2); Long.parseLong(a[0].replace("0x", ""), 16); hexBytes(a, 1); break;
            case "shoot": for (String x : a) num(KxScenarioTools.holdArg(x) ? x.substring(5) : x); break;
            case "expect-file": need(a, 1); for (int i = 1; i < a.length; i++) fileCond(a[i]); break;
            case "expect-files": need(a, 1); Integer.parseInt(a[0]); break;
            case "card-get": need(a, 2); break;
            case "card-eject": case "card-insert": break;
            case "expect-decoded": break;
            default: if (KxScenarioTools.VERBS.contains(c.verb)) KxScenarioTools.check(c.verb, a); break;
        }
    }
    static void need(String[] a, int n) { if (a.length < n) throw new IllegalArgumentException("needs " + n + " argument(s)"); }
    static String what(String w) {
        String x = w.toLowerCase(Locale.ROOT);
        if (!Arrays.asList("lcd", "panel", "tv", "region", "ui", "mem", "dev").contains(x)) throw new IllegalArgumentException("unknown target '" + w + "' (lcd panel tv region ui mem dev)");
        return x;
    }
    /** Validates "lcd" / "mem ADDR LEN" at a[i]; returns the index after the target. */
    static int target(String[] a, int i) {
        if (what(a[i]).equals("mem")) {
            if (a.length < i + 3) throw new IllegalArgumentException("mem needs ADDR LEN");
            Long.parseLong(a[i + 1].replace("0x", ""), 16); Integer.decode(a[i + 2]);
            return i + 3;
        }
        return i + 1;
    }

    /** 200M, 20K, 1.5M, 123456 */
    static long num(String s) {
        String u = s.trim().toUpperCase(Locale.ROOT).replace("_", "");
        double mul = 1;
        if (u.endsWith("M")) { mul = 1e6; u = u.substring(0, u.length() - 1); }
        else if (u.endsWith("K")) { mul = 1e3; u = u.substring(0, u.length() - 1); }
        return Math.round(Double.parseDouble(u) * mul);
    }
    static byte[] hexBytes(String[] a, int from) {
        String h = String.join("", Arrays.copyOfRange(a, from, a.length)).replace("0x", "");
        if (h.length() % 2 != 0 || h.isEmpty()) throw new IllegalArgumentException("odd number of hex digits");
        byte[] b = new byte[h.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(h.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    // ---- running (emulator thread) -------------------------------------------------------------
    static void tick() {
        if (!active()) return;
        long now = KxBoot.step;
        if (shootCmd != null && !shootTick(now)) return;
        if (KxScenarioTools.burstCmd != null && !KxScenarioTools.burstTick(now)) return;
        while (idx < cmds.size()) {
            Cmd c = cmds.get(idx);
            long due = c.at >= 0 ? c.at : cursor;
            if (now < due) return;
            if (SYNCED.contains(c.verb) && !KxInput.idle()) return;
            if (c.at >= 0 && c.at < cursor) System.out.printf("SCENARIO warning line %d: 'at %d' is earlier than the previous command%n", c.line, c.at);
            cursor = now;
            System.out.printf("SCENARIO step=%d line %d: %s%n", now, c.line, c.text);
            idx++;
            if (!run(c)) break;
        }
        if (idx >= cmds.size() && !done && shootCmd == null && KxScenarioTools.burstCmd == null) {
            doneStep = now;
            done = true;
            System.out.printf("SCENARIO %s done at step %d: %s%n", name, now, verdict());
            if (!KxGui.active) KxBoot.stopReason = "scenario done";
        }
    }

    /** Executes one command; false ends the scenario. */
    static boolean run(Cmd c) {
        String[] a = c.args;
        DebuggableMemory m = KxInput.mem;
        switch (c.verb) {
            case "press": KxInput.press(KxInput.Button.parse(a[0])); break;
            case "release": KxInput.release(KxInput.Button.parse(a[0])); break;
            case "key": KxInput.tap(KxInput.Button.parse(a[0])); break;
            case "dial": KxInput.setDial(KxInput.Dial.parse(a[0])); break;
            case "edial": KxInput.eDial(Integer.parseInt(a[0].replace("+", ""))); break;
            case "send": KxInput.sendRaw(KxInput.parseHex(String.join(" ", a))); break;
            case "wait": cursor = KxBoot.step + num(a[0]); break;
            case "sync": break;
            case "log": System.out.println("SCENARIO log: " + String.join(" ", a)); break;
            case "shot": {
                String w = a.length > 1 ? what(a[1]) : "lcd";
                File f = new File(KxBoot.OUT, safe(a[0]) + ".png");
                writePng(image(m, w), f);
                System.out.printf("SCENARIO shot %s -> %s  crc %s %08X%n", a[0], f, w, crc(m, w, 0, 0));
                break;
            }
            case "crc": {
                String w = what(a[0]);
                long v = w.equals("mem") ? crc(m, w, addr(a[1]), Integer.decode(a[2])) : crc(m, w, 0, 0);
                System.out.printf("SCENARIO crc %s = %08X%n", String.join(" ", a), v);
                break;
            }
            case "expect-crc": {
                String w = what(a[0]);
                boolean isMem = w.equals("mem");
                long v = isMem ? crc(m, w, addr(a[1]), Integer.decode(a[2])) : crc(m, w, 0, 0);
                long want = Long.parseLong(a[isMem ? 3 : 1], 16);
                expect(c, v == want, String.format("crc %s = %08X, expected %08X", isMem ? String.join(" ", Arrays.copyOf(a, 3)) : w, v, want));
                if (v != want && !isMem) writePng(image(m, w), new File(KxBoot.OUT, "FAIL_line" + c.line + "_" + w + ".png"));
                break;
            }
            case "expect-mem": {
                int ad = addr(a[0]);
                byte[] want = hexBytes(a, 1);
                StringBuilder got = new StringBuilder();
                boolean ok = true;
                for (int i = 0; i < want.length; i++) {
                    int v = m.loadUnsigned8(ad + i, null);
                    got.append(String.format("%02X", v));
                    if (v != (want[i] & 0xFF)) ok = false;
                }
                expect(c, ok, String.format("mem %08X = %s", ad, got));
                break;
            }
            case "expect-nonblank": {
                int[] px = pixels(image(m, a.length > 0 ? what(a[0]) : "lcd"));
                int lit = 0;
                for (int p : px) if ((p & 0xFFFFFF) != 0) lit++;
                expect(c, lit > 0, String.format("%d of %d pixels not black", lit, px.length));
                break;
            }
            case "expect-decoded": {   // [WxH]: the JPEG decode model (KxJpeg, playback) finished a full decode (of that size)
                String want = a.length > 0 ? a[0] : null;
                expect(c, KxJpeg.decodes > 0 && (want == null || KxJpeg.decodedSizes.contains(want)),
                        String.format("%d decodes: %s", KxJpeg.decodes, KxJpeg.decodedSizes));
                break;
            }
            case "end": idx = cmds.size(); return false;
            case "shoot": {
                KxRelease r = KxRelease.inst;
                if (r == null) { expect(c, false, "no release sequencer (-Drelease=false or -DbodyCpu=emulated)"); break; }
                shootCmd = c; shootStage = 1;
                shootExp = r.exposures + 1; shootFile = r.written + 1; shootAborted = r.aborted;
                long to = 400_000_000L; shootHold = 0;   // emu-tools: "shoot [TIMEOUT] [hold=STEPS]" (bulb)
                for (String x : a) { if (KxScenarioTools.holdArg(x)) shootHold = num(x.substring(5)); else to = num(x); }
                shootFrom = KxBoot.step; shootUntil = KxBoot.step + to + shootHold;
                KxInput.press(KxInput.Button.FULL);
                return false;   // blocks until shootTick() is done
            }
            case "expect-file": expectFile(c); break;
            case "expect-files": {
                int n = -1;
                try (KxCard k = KxCard.open()) { if (k != null) { n = 0; for (KxCard.Entry e : k.images()) if (e.size > 0) n++; } }
                catch (java.io.IOException e) { n = -1; }
                expect(c, n == Integer.parseInt(a[0]), n < 0 ? "no card (-DsdImage)" : n + " files in DCIM");
                break;
            }
            case "card-eject": if (KxSd.last != null) KxSd.last.setPresent(false); break;
            case "card-insert": if (KxSd.last != null) KxSd.last.setPresent(true); break;
            case "card-get": {
                try (KxCard k = KxCard.open()) {
                    KxCard.Entry e = k == null ? null : k.find(cardPath(a[0]));
                    if (e == null) { System.out.println("SCENARIO card-get: " + a[0] + " not on the card"); break; }
                    File f = new File(KxBoot.OUT, safe(a[1]));
                    java.nio.file.Files.write(f.toPath(), k.read(e));
                    System.out.printf("SCENARIO card-get %s (%d bytes) -> %s%n", e.path, e.size, f);
                } catch (java.io.IOException e) { System.out.println("SCENARIO card-get failed: " + e); }
                break;
            }
            default: if (KxScenarioTools.VERBS.contains(c.verb)) return KxScenarioTools.run(c); break;   // emu-tools
        }
        return true;
    }

    // ---- shoot / card checks (agent "shoot") -----------------------------------------------------------
    static Cmd shootCmd;
    static int shootStage, shootExp, shootFile, shootAborted;
    static long shootFrom, shootUntil, shootHold;

    /** A shoot in progress: true when it is over (the scenario goes on), false while it still blocks. */
    static boolean shootTick(long now) {
        KxRelease r = KxRelease.inst;
        Cmd c = shootCmd;
        String fail = null;
        if (shootStage == 1 && (r.exposures >= shootExp || shootHold > 0 && now >= shootFrom + shootHold)) { KxInput.release(KxInput.Button.FULL); shootStage = 2; }
        if (r.aborted > shootAborted) fail = "the DSP never signalled ready (0x5A7.7)";
        else if (shootStage == 2 && r.written >= shootFile) {
            shootCmd = null;
            cursor = now;
            expect(c, true, String.format("%s %d bytes, %.1fM steps", r.lastPath.isEmpty() ? "(no card)" : r.lastPath, r.lastSize, (now - shootFrom) / 1e6));
            return true;
        } else if (now > shootUntil) fail = shootStage == 1 ? "timeout before the exposure finished" : "timeout: no new complete file on the card";
        if (fail == null) return false;
        if (shootStage == 1) KxInput.release(KxInput.Button.FULL);
        shootCmd = null;
        cursor = now;
        expect(c, false, fail);
        return true;
    }

    static String cardPath(String p) {
        if (p.equalsIgnoreCase("last")) return KxRelease.inst != null ? KxRelease.inst.lastPath : "";
        return p;
    }

    static void fileCond(String s) {
        if (s.equalsIgnoreCase("absent")) return;
        String l = s.toLowerCase(Locale.ROOT);
        if (!l.matches("(size[=<>]\\d+[km]?|chroma[<>][0-9.]+)")) throw new IllegalArgumentException("bad condition '" + s + "' (size=N size>N size<N chroma<X chroma>X absent)");
    }

    static void expectFile(Cmd c) {
        String[] a = c.args;
        String path = cardPath(a[0]);
        try (KxCard k = KxCard.open()) {
            if (k == null) { expect(c, false, "no card (-DsdImage)"); return; }
            KxCard.Entry e = path.isEmpty() ? null : k.find(path);
            boolean wantAbsent = Arrays.stream(a).anyMatch(x -> x.equalsIgnoreCase("absent"));
            if (e == null || e.dir) { expect(c, wantAbsent, path + " not on the card"); return; }
            if (wantAbsent) { expect(c, false, path + " exists"); return; }
            StringBuilder d = new StringBuilder(e.path + " " + e.size + " bytes");
            boolean ok = true; double[] st = null;
            for (int i = 1; i < a.length; i++) {
                String l = a[i].toLowerCase(Locale.ROOT);
                char op = l.charAt(l.startsWith("size") ? 4 : 6);
                if (l.startsWith("size")) {
                    long v = num(l.substring(5));
                    ok &= op == '=' ? e.size == v : op == '>' ? e.size > v : e.size < v;
                } else {
                    if (st == null) { st = KxCard.chroma(k.read(e)); d.append(String.format(", %.0fx%.0f, mean Y %.1f, chroma %.2f (|Cb| %.2f |Cr| %.2f)", st[0], st[1], st[2], st[5], st[3], st[4])); }
                    double v = Double.parseDouble(l.substring(7));
                    ok &= op == '<' ? st[5] < v : st[5] > v;
                }
            }
            expect(c, ok, d.toString());
        } catch (Exception x) { expect(c, false, path + ": " + x); }
    }

    static void expect(Cmd c, boolean ok, String detail) {
        expects++;
        System.out.printf("SCENARIO %s line %d: %s  (%s)%n", ok ? "PASS" : "FAIL", c.line, c.text, detail);
        if (!ok) { failures++; failText.add("line " + c.line + ": " + detail); }
    }

    static String verdict() {
        if (failures > 0) return String.format("FAIL (%d of %d expects failed)", failures, expects);
        return String.format("PASS (%d expects)", expects);
    }

    /** Called at the very end (KxBoot exit). Prints the result line and returns the exit code. */
    static int finish() {
        int code;
        String v;
        if (!done) { code = 2; v = String.format("INCOMPLETE: stopped (%s) at line %d of %d, %s", KxBoot.stopReason, idx < cmds.size() ? cmds.get(idx).line : -1, cmds.size(), verdict()); }
        else { code = failures > 0 ? 1 : 0; v = verdict(); }
        System.out.println("\nSCENARIO RESULT " + name + ": " + v);
        for (String f : failText) System.out.println("SCENARIO   " + f);
        return code;
    }

    // ---- images and CRCs ---------------------------------------------------------------------------
    static int addr(String s) { return (int) Long.parseLong(s.replace("0x", ""), 16); }
    static String safe(String s) { return s.replaceAll("[^A-Za-z0-9._-]", "_"); }

    /** lcd/tv = 640x480 4:3 view; panel = native panel dots; ui = UI buffer through a grey ramp. */
    static BufferedImage image(DebuggableMemory m, String what) {
        if (what.equals("ui") || what.equals("region") || what.equals("dev")) {
            int buf = what.equals("dev") ? DEV_BUF : UI_BUF;
            int[] pal = new int[256];
            for (int i = 0; i < 256; i++) pal[i] = what.equals("ui") ? i << 16 | i << 8 | i : KxBoot.palRgb(m, i);
            BufferedImage img = new BufferedImage(UI_W, UI_H, BufferedImage.TYPE_INT_RGB);
            for (int y = 0; y < UI_H; y++) for (int x = 0; x < UI_W; x++) img.setRGB(x, y, pal[m.loadUnsigned8(buf + y * UI_W + x, null)]);
            return img;
        }
        int dc = what.equals("tv") ? KxDisplay.TV : KxDisplay.LCD;
        int[] dim = new int[2];
        int[] dots = KxDisplay.compose(m, dc, dim, new StringBuilder());
        if (what.equals("panel")) {
            BufferedImage raw = new BufferedImage(dim[0], dim[1], BufferedImage.TYPE_INT_RGB);
            raw.setRGB(0, 0, dim[0], dim[1], dots, 0, dim[0]);
            return raw;
        }
        return KxDisplay.view(dots, dim[0], dim[1]);
    }

    static int[] pixels(BufferedImage img) { return img.getRGB(0, 0, img.getWidth(), img.getHeight(), null, 0, img.getWidth()); }

    static long crcRgb(int[] px) {
        CRC32 c = new CRC32();
        byte[] row = new byte[px.length * 3];   // B, G, R per pixel: the same CRC as KxBoot's -DdumpRegion line
        for (int i = 0; i < px.length; i++) { row[3 * i] = (byte) px[i]; row[3 * i + 1] = (byte) (px[i] >> 8); row[3 * i + 2] = (byte) (px[i] >> 16); }
        c.update(row);
        return c.getValue();
    }

    static long crc(DebuggableMemory m, String what, int addr, int len) {
        CRC32 c = new CRC32();
        if (what.equals("mem") || what.equals("ui")) {
            if (what.equals("ui")) { addr = UI_BUF; len = UI_W * UI_H; }
            byte[] b = new byte[len];
            for (int i = 0; i < len; i++) b[i] = (byte) m.loadUnsigned8(addr + i, null);
            c.update(b);
            return c.getValue();
        }
        return crcRgb(pixels(image(m, what)));
    }

    static void writePng(BufferedImage img, File f) {
        try { f.getAbsoluteFile().getParentFile().mkdirs(); javax.imageio.ImageIO.write(img, "png", f); }
        catch (java.io.IOException e) { System.out.println("SCENARIO cannot write " + f + ": " + e); }
    }
}
