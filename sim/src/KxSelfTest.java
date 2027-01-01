import java.awt.event.KeyEvent;
import java.awt.image.BufferedImage;
import java.util.*;

/**
 * Headless logic tests for KxInput / KxGui / KxScenario / KxPatch (no emulator, no window, no robot):
 *   java -Djava.awt.headless=true -cp ... KxSelfTest [OUTDIR]
 * Uses a real KxDevices.BodyCpu queue and the real KxBoot.stubs map; drives KxInput.tick() by hand.
 */
public class KxSelfTest {
    static int fails, checks;
    static void eq(String what, Object got, Object want) {
        checks++;
        if (!Objects.equals(got, want)) { fails++; System.out.println("FAIL " + what + ": got " + got + ", want " + want); }
    }
    static String q() { StringBuilder s = new StringBuilder(); for (int[] m : KxInput.body.queue) s.append('[').append(KxInput.hex(m, 0)).append(']'); return s.toString(); }

    /** Run the emulator-thread side until the input queue is idle, consuming body-CPU frames like the DSP would. */
    static int ae43;
    static List<String> drain() {
        List<String> sent = new ArrayList<>();
        for (int i = 0; i < 10_000 && !(KxInput.idle() && KxInput.body.queue.isEmpty()); i++) {
            KxBoot.step += 0x1000;
            KxInput.tick();
            int[] m = KxInput.body.queue.pollFirst();       // the DSP takes one frame per tick
            if (m != null && m[0] == 0x43) { ae43++; continue; }   // emu-tools: the 43 after a dial change is checked on its own
            if (m != null) sent.add(KxInput.hex(m, 0) + gpioText());
        }
        return sent;
    }
    static String gpioText() {
        int[] a = KxBoot.stubs.get(0x5A0), b = KxBoot.stubs.get(0x5A3);
        return String.format(" | 5A0=%02X 5A3=%02X", a == null ? 0 : (a[0] & 0xFF), b == null ? 0 : (b[0] & 0xFF));
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("java.awt.headless", "true");
        String out = args.length > 0 ? args[0] : "out";
        KxBoot.stubs.put(0x5A0, new int[]{0x1F, 0xFFFFFFFF});
        KxBoot.stubs.put(0x5A3, new int[]{0xA0, 0xFFFFFFFF});
        KxDevices.BodyCpu body = new KxDevices.BodyCpu(new KxDevices.FrSerialStub());
        body.queue.add(new int[]{0x41, 0xFF, 0x10, 0xFF, 0x13, 0x01, 0x2E, 0x40, 0xE6, 0x00, 0x00});
        KxInput.install(null, body, null);
        body.queue.clear();

        // --- CpuSwitch buttons
        KxInput.press(KxInput.Button.MENU);
        KxInput.release(KxInput.Button.MENU);
        List<String> s = drain();
        eq("MENU press/release frames", s, Arrays.asList(
                "41 FF 10 FF 12 01 2E 40 E6 00 00 | 5A0=1F 5A3=A0",
                "41 FF 10 FF 13 01 2E 40 E6 00 00 | 5A0=1F 5A3=A0"));
        // --- GPIO pad: OK sets 5A0 bit 0 low while the press frame goes out, high again for the release frame
        KxInput.tap(KxInput.Button.OK);
        s = drain();
        eq("OK tap", s, Arrays.asList(
                "41 FF 10 FF 13 01 2E 40 E6 00 00 | 5A0=1E 5A3=A0",
                "41 FF 10 FF 13 01 2E 40 E6 00 00 | 5A0=1F 5A3=A0"));
        eq("5A0 AND mask keeps other bits", Integer.toHexString(KxBoot.stubs.get(0x5A0)[1]), "ffffffe0");
        KxInput.press(KxInput.Button.DOWN); KxInput.press(KxInput.Button.LEFT);
        KxInput.release(KxInput.Button.DOWN); KxInput.release(KxInput.Button.LEFT);
        s = drain();
        eq("DOWN+LEFT gpio", s.get(1), "41 FF 10 FF 13 01 2E 40 E6 00 00 | 5A0=15 5A3=A0");
        KxInput.tap(KxInput.Button.KEY22);
        eq("key 0x22 = 5A3 bit 7", drain().get(0), "41 FF 10 FF 13 01 2E 40 E6 00 00 | 5A0=1F 5A3=20");
        // --- shutter: FULL holds SW-S and SW-R; HALF stays when FULL is let go
        KxInput.press(KxInput.Button.HALF); KxInput.press(KxInput.Button.FULL); KxInput.release(KxInput.Button.FULL); KxInput.release(KxInput.Button.HALF);
        s = drain();
        eq("shutter sequence", s.toString(), "[41 FE 10 FF 13 01 2E 40 E6 00 00 | 5A0=1F 5A3=A0, 41 FC 10 FF 13 01 2E 40 E6 00 00 | 5A0=1F 5A3=A0, "
                + "41 FE 10 FF 13 01 2E 40 E6 00 00 | 5A0=1F 5A3=A0, 41 FF 10 FF 13 01 2E 40 E6 00 00 | 5A0=1F 5A3=A0]");
        // --- other body keys
        for (Object[] t : new Object[][]{{KxInput.Button.INFO, "41 FF 10 EF"}, {KxInput.Button.PLAY, "41 FF 10 DF"}, {KxInput.Button.AV, "41 FF 10 7F"},
                {KxInput.Button.GREEN, "41 FF 10 FF 13 01 0E"}, {KxInput.Button.ERASE, "41 FF 10 FF 13 01 2A"}, {KxInput.Button.LV, "41 FF 10 FF 13 01 2E 00"},
                {KxInput.Button.AF, "41 DF"}}) {
            KxInput.tap((KxInput.Button) t[0]);
            eq(t[0] + " frame", drain().get(0).startsWith((String) t[1]), true);
        }
        // --- dial: 41 with byte 3 bits 4:1, then 42 Mode with the program code
        KxInput.setDial(KxInput.Dial.AV);
        s = drain();
        eq("dial Av 41", s.get(0).substring(0, 14), "41 FF 10 FF 1D");
        eq("dial Av 42", s.get(1).substring(0, 8), "42 05 00");
        eq("42 length", s.get(1).split("\\|")[0].trim().split(" ").length, 20);
        eq("43 after the dial change", ae43, 1);
        KxInput.press(KxInput.Button.MENU); KxInput.setDial(KxInput.Dial.M); KxInput.release(KxInput.Button.MENU);
        s = drain();
        eq("MENU held + dial M", s.get(1).substring(0, 14), "41 FF 10 FF 1E");
        eq("MENU released + dial M", s.get(3).substring(0, 14), "41 FF 10 FF 1F");
        KxInput.setDial(KxInput.Dial.P);
        drain();
        KxInput.eDial(-1);
        s = drain();
        eq("e-dial -1", s.get(0).substring(0, 32), "41 FF 10 FF 13 01 2E 40 E6 00 FF");
        KxInput.setDial(KxInput.Dial.P);
        eq("same dial = no frame", drain().size(), 0);
        // --- spacing: the next action waits for delivery + gap
        KxInput.press(KxInput.Button.UP);
        KxInput.release(KxInput.Button.UP);
        KxBoot.step += 0x1000; KxInput.tick();
        eq("one frame in flight", KxInput.body.queue.size(), 1);
        KxInput.body.queue.pollFirst();
        long t0 = KxBoot.step;
        while (KxInput.body.queue.isEmpty()) { KxBoot.step += 0x1000; KxInput.tick(); }
        eq("release waits for the gap", KxBoot.step - t0 >= KxInput.gap, true);
        drain();

        // --- parsers
        eq("Dial.parse", KxInput.Dial.parse("scn"), KxInput.Dial.SCENE);
        eq("Button.parse", KxInput.Button.parse("ok"), KxInput.Button.OK);
        eq("num 200M", KxScenario.num("200M"), 200_000_000L);
        eq("num 1.5M", KxScenario.num("1.5M"), 1_500_000L);
        List<KxScenario.Cmd> sc = KxScenario.parse(Arrays.asList("# x", "at 200M press MENU", "wait 20M", "key DOWN", "shot initial_setting",
                "expect-crc lcd 642C3612", "expect-crc mem C0000000 16 1234ABCD", "hold-at-boot MENU", "dial av", "send 40 05 00 00 00 01 00", "end"));
        eq("scenario commands", sc.size(), 10);
        eq("scenario at", sc.get(0).at, 200_000_000L);
        for (String bad : new String[]{"pres MENU", "key NOPE", "expect-crc lcd", "at 5M hold-at-boot MENU", "expect-crc mem 0 16"}) {
            boolean threw = false;
            try { KxScenario.parse(Collections.singletonList(bad)); } catch (IllegalArgumentException e) { threw = e.getMessage().contains("line 1"); }
            eq("rejects '" + bad + "'", threw, true);
        }
        List<KxPatch.Patch> ps = KxPatch.parse(Arrays.asList("1049F2FA 9F8C  # comment", "0049F2FA E0 0A was E8 0F", "0x10000000: DEADBEEF"), 0x10000000);
        eq("patch addr", Integer.toHexString(ps.get(0).addr), "1049f2fa");
        eq("patch offset", Integer.toHexString(ps.get(1).addr), "1049f2fa");
        eq("patch was", ps.get(1).was.length, 2);
        eq("patch bytes", ps.get(2).bytes.length, 4);
        long crc = KxScenario.crcRgb(new int[]{0xFF0000, 0x00FF00});
        java.util.zip.CRC32 c = new java.util.zip.CRC32(); c.update(new byte[]{0, 0, (byte) 0xFF, 0, (byte) 0xFF, 0});   // B,G,R
        eq("crc rgb", crc, c.getValue());

        // --- GUI key map and dispatcher (KeyEvents built by hand, no robot)
        eq("space", KxGui.mapKey(KeyEvent.VK_SPACE, false), KxInput.Button.HALF);
        eq("shift+space", KxGui.mapKey(KeyEvent.VK_SPACE, true), KxInput.Button.FULL);
        eq("enter", KxGui.mapKey(KeyEvent.VK_ENTER, false), KxInput.Button.OK);
        eq("M", KxGui.mapKey(KeyEvent.VK_M, false), KxInput.Button.MENU);
        eq("5", KxGui.mapKey(KeyEvent.VK_5, false), KxInput.Dial.AV);
        eq("unmapped", KxGui.mapKey(KeyEvent.VK_Q, false), null);
        javax.swing.JPanel src = new javax.swing.JPanel();
        KeyEvent shiftSpace = new KeyEvent(src, KeyEvent.KEY_PRESSED, 0, KeyEvent.SHIFT_DOWN_MASK, KeyEvent.VK_SPACE, ' ');
        eq("consumed", KxGui.handleKey(shiftSpace), true);
        KxGui.handleKey(shiftSpace);                                                  // auto-repeat: ignored
        KxGui.handleKey(new KeyEvent(src, KeyEvent.KEY_RELEASED, 0, 0, KeyEvent.VK_SPACE, ' '));   // Shift already up
        s = drain();
        // FULL first sends the half-press (SW-S alone) and holds it for -DshootHalf, so a press(FULL) is 3 frames:
        // 41 FE (half), 41 FC (half + full), 41 FF (all released). Older code sent 2 frames (41 FC, 41 FF).
        eq("shift+space press/release", s.equals(Arrays.asList("41 FE 10 FF 13 01 2E 40 E6 00 00 | 5A0=1F 5A3=A0",
                "41 FC 10 FF 13 01 2E 40 E6 00 00 | 5A0=1F 5A3=A0", "41 FF 10 FF 13 01 2E 40 E6 00 00 | 5A0=1F 5A3=A0")), true);
        KxGui.handleKey(new KeyEvent(src, KeyEvent.KEY_PRESSED, 0, 0, KeyEvent.VK_DOWN, KeyEvent.CHAR_UNDEFINED));
        KxGui.releaseKeys();                                                          // focus lost
        s = drain();
        eq("focus loss releases", s.size() == 2 && s.get(0).contains("5A0=17") && s.get(1).contains("5A0=1F"), true);
        KxGui.handleKey(new KeyEvent(src, KeyEvent.KEY_PRESSED, 0, 0, KeyEvent.VK_4, '4'));
        eq("key 4 = dial Tv", drain().get(0).substring(0, 14), "41 FF 10 FF 19");

        // --- window content builds and paints headless
        javax.swing.JPanel content = KxGui.buildContent();
        BufferedImage frame = new BufferedImage(640, 480, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 480; y++) for (int x = 0; x < 640; x++) frame.setRGB(x, y, (x * 255 / 640) << 16 | (y * 255 / 480) << 8 | 0x40);
        KxGui.latest = frame;
        KxBoot.step = 123_400_000;
        KxGui.tickUi();
        eq("status mentions dial", KxGui.status.getText().contains("dial Tv"), true);
        content.setSize(content.getPreferredSize());
        layout(content);
        BufferedImage shot = new BufferedImage(content.getWidth(), content.getHeight(), BufferedImage.TYPE_INT_RGB);
        content.paint(shot.getGraphics());
        int mid = shot.getRGB(320, 240);
        eq("LCD drawn in panel", (mid & 0xFFFFFF) != 0, true);
        new java.io.File(out).mkdirs();
        javax.imageio.ImageIO.write(shot, "png", new java.io.File(out, "selftest_gui.png"));
        System.out.println("content " + content.getWidth() + "x" + content.getHeight() + " -> " + out + "/selftest_gui.png");

        System.out.printf("%nSELFTEST %s: %d checks, %d failed%n", fails == 0 ? "PASS" : "FAIL", checks, fails);
        System.exit(fails == 0 ? 0 : 1);
    }
    static void layout(java.awt.Container c) { c.doLayout(); for (java.awt.Component k : c.getComponents()) if (k instanceof java.awt.Container) layout((java.awt.Container) k); }
}
