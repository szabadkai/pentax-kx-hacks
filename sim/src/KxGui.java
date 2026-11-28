import javax.swing.*;
import java.awt.*;
import java.awt.event.*;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.HashMap;
import java.util.Map;

/**
 * Interactive window for the K-x simulator (-Dgui=true).
 *
 * The live LCD composite (KxDisplay, from the display-controller registers) is drawn in the
 * window; keyboard keys and on-screen buttons go to {@link KxInput}. The emulator keeps running in
 * its own thread: the GUI never calls into it. Every -DguiRefresh ms (default 100) the GUI raises
 * {@link #frameWanted}; the emulator thread composes the next frame after a vsync in
 * {@link #service()} and hands the image over, so memory is only read on the emulator thread.
 *
 * Keys: arrows = 4-way, Enter = OK, M = MENU, I = INFO, P = playback, L = LV, G = green,
 * A = AF/AE-L, V = Av/exposure comp., E/Delete/Backspace = flash pop-up/delete,
 * space = half-press, Shift+space = full press, 1-9 / 0 = mode dial, [ ] or , . = e-dial,
 * F5 = pause/resume, F6 = run 10M more then pause, F2 = save the LCD to OUT/gui_shot_STEP.png.
 * Mouse: press/hold an on-screen button; right-click latches it (click again to release).
 */
public class KxGui {
    static volatile boolean active, paused, frameWanted;
    static volatile long runUntil = -1;                 // F6: pause again at this step
    static volatile BufferedImage latest;
    static volatile long latestStep, latestCrc;
    static final int refreshMs = Integer.getInteger("guiRefresh", 100);
    static final int scale = Integer.getInteger("guiScale", 1);
    static final boolean closeWhenDone = Boolean.getBoolean("guiCloseWhenDone");   // tests: snapshot + close after the scenario

    static JFrame frame;
    static boolean closing;
    static LcdPanel lcd;
    static JLabel status, traffic;
    static JComboBox<KxInput.Dial> dialBox;

    /** Called from KxInput.install (main thread, before the clock starts). */
    static void start() {
        if (GraphicsEnvironment.isHeadless()) { System.out.println("GUI: headless environment, no window (drop -Djava.awt.headless / set DISPLAY)"); return; }
        active = true;
        try { SwingUtilities.invokeAndWait(KxGui::build); }
        catch (Exception e) { active = false; System.out.println("GUI failed to open: " + e); }
    }

    // ---- emulator thread -----------------------------------------------------------------------
    static long lastVsync = -1, wantedSince = -1;

    /** From KxInput.tick() on the emulator thread: pause, and compose a frame when one is wanted. */
    static void service() {
        if (!active) return;
        if (runUntil >= 0 && KxBoot.step >= runUntil) { runUntil = -1; paused = true; }
        if (paused) { compose(); while (paused && KxBoot.stopReason == null) sleep(30); }
        if (!frameWanted) { wantedSince = -1; return; }
        if (wantedSince < 0) wantedSince = KxBoot.step;
        long vs = KxBoot.vsync != null ? KxBoot.vsync.count : 0;
        if (vs == lastVsync && KxBoot.step - wantedSince < 2_000_000) return;   // wait for the next vsync (or 2M steps)
        lastVsync = vs;
        compose();
    }

    static void compose() {
        frameWanted = false; wantedSince = -1;
        BufferedImage img = KxScenario.image(KxInput.mem, "lcd");
        latestCrc = KxScenario.crcRgb(KxScenario.pixels(img));
        latestStep = KxBoot.step;
        latest = img;
        LcdPanel p = lcd;
        if (p != null) p.repaint();
    }

    static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }

    // ---- keyboard map (pure, tested headless) --------------------------------------------------
    /** Maps a key to a KxInput.Button, a KxInput.Dial, an Integer (e-dial clicks) or a String command; null = not ours. */
    static Object mapKey(int code, boolean shift) {
        switch (code) {
            case KeyEvent.VK_UP: return KxInput.Button.UP;
            case KeyEvent.VK_DOWN: return KxInput.Button.DOWN;
            case KeyEvent.VK_LEFT: return KxInput.Button.LEFT;
            case KeyEvent.VK_RIGHT: return KxInput.Button.RIGHT;
            case KeyEvent.VK_ENTER: return KxInput.Button.OK;
            case KeyEvent.VK_M: return KxInput.Button.MENU;
            case KeyEvent.VK_I: return KxInput.Button.INFO;
            case KeyEvent.VK_P: return KxInput.Button.PLAY;
            case KeyEvent.VK_L: return KxInput.Button.LV;
            case KeyEvent.VK_G: return KxInput.Button.GREEN;
            case KeyEvent.VK_A: return KxInput.Button.AF;
            case KeyEvent.VK_V: return KxInput.Button.AV;
            case KeyEvent.VK_E: case KeyEvent.VK_DELETE: case KeyEvent.VK_BACK_SPACE: return KxInput.Button.ERASE;
            case KeyEvent.VK_SPACE: return shift ? KxInput.Button.FULL : KxInput.Button.HALF;
            case KeyEvent.VK_1: return KxInput.Dial.AUTO_PICT;
            case KeyEvent.VK_2: return KxInput.Dial.P;
            case KeyEvent.VK_3: return KxInput.Dial.SV;
            case KeyEvent.VK_4: return KxInput.Dial.TV;
            case KeyEvent.VK_5: return KxInput.Dial.AV;
            case KeyEvent.VK_6: return KxInput.Dial.M;
            case KeyEvent.VK_7: return KxInput.Dial.SCENE;
            case KeyEvent.VK_8: return KxInput.Dial.MOVIE;
            case KeyEvent.VK_9: return KxInput.Dial.FLASH_OFF;
            case KeyEvent.VK_0: return KxInput.Dial.PORTRAIT;
            case KeyEvent.VK_OPEN_BRACKET: case KeyEvent.VK_COMMA: return -1;
            case KeyEvent.VK_CLOSE_BRACKET: case KeyEvent.VK_PERIOD: return 1;
            case KeyEvent.VK_F2: return "shot";
            case KeyEvent.VK_F5: case KeyEvent.VK_PAUSE: return "pause";
            case KeyEvent.VK_F6: return "run10M";
            default: return null;
        }
    }

    /** Keyboard state: which Button each physical key pressed (so Shift+space releases FULL even if Shift goes first). */
    static final Map<Integer, KxInput.Button> keyHeld = new HashMap<>();

    /** Handles one KeyEvent; true = consumed. Package-visible for the headless test. */
    static boolean handleKey(KeyEvent e) {
        int id = e.getID();
        if (id != KeyEvent.KEY_PRESSED && id != KeyEvent.KEY_RELEASED) return id == KeyEvent.KEY_TYPED && mapKey(KeyEvent.getExtendedKeyCodeForChar(e.getKeyChar()), false) != null;
        int code = e.getKeyCode();
        if (id == KeyEvent.KEY_RELEASED) {
            KxInput.Button b = keyHeld.remove(code);
            if (b != null) { KxInput.release(b); return true; }
            return mapKey(code, e.isShiftDown()) != null;
        }
        Object a = mapKey(code, e.isShiftDown());
        if (a == null) return false;
        if (a instanceof KxInput.Button) {
            if (!keyHeld.containsKey(code)) { keyHeld.put(code, (KxInput.Button) a); KxInput.press((KxInput.Button) a); }   // ignore auto-repeat
        } else if (a instanceof KxInput.Dial) {
            KxInput.setDial((KxInput.Dial) a);
            if (dialBox != null) dialBox.setSelectedItem(a);
        } else if (a instanceof Integer) {
            KxInput.eDial((Integer) a);
        } else command((String) a);
        return true;
    }

    static void releaseKeys() {
        for (KxInput.Button b : keyHeld.values()) KxInput.release(b);
        keyHeld.clear();
    }

    static void command(String c) {
        switch (c) {
            case "pause": paused = !paused; runUntil = -1; break;
            case "run10M": runUntil = KxBoot.stepPub + 10_000_000; paused = false; break;
            case "shot": {
                BufferedImage img = latest;
                if (img == null) break;
                File f = new File(KxBoot.OUT, String.format("gui_shot_%d.png", latestStep));
                KxScenario.writePng(img, f);
                System.out.printf("GUI shot -> %s (step %d, lcd crc %08X)%n", f, latestStep, latestCrc);
                break;
            }
            default: break;
        }
    }

    // ---- window ----------------------------------------------------------------------------------
    static class LcdPanel extends JComponent {
        LcdPanel() { setPreferredSize(new Dimension(640 * scale, 480 * scale)); setOpaque(true); }
        @Override protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0;
            g.setColor(Color.BLACK);
            g.fillRect(0, 0, getWidth(), getHeight());
            BufferedImage img = latest;
            if (img == null) {
                g.setColor(Color.GRAY);
                g.drawString("waiting for the first LCD frame...", 20, 30);
                return;
            }
            int w = getWidth(), h = getHeight(), dw = Math.min(w, h * 4 / 3), dh = dw * 3 / 4;
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, dw % 640 == 0 ? RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR : RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(img, (w - dw) / 2, (h - dh) / 2, dw, dh, null);
        }
    }

    /** A camera button: hold with the mouse; right-click latches. */
    static JButton camButton(String text, KxInput.Button b) {
        JButton j = new JButton(text);
        j.setToolTipText(b.label + " (" + b + ")");
        j.setFocusable(false);
        j.setMargin(new Insets(2, 6, 2, 6));
        j.addMouseListener(new MouseAdapter() {
            boolean latched;
            @Override public void mousePressed(MouseEvent e) {
                if (SwingUtilities.isRightMouseButton(e)) {
                    latched = !latched;
                    if (latched) KxInput.press(b); else KxInput.release(b);
                    j.setForeground(latched ? Color.RED : null);
                } else if (!latched) KxInput.press(b);
            }
            @Override public void mouseReleased(MouseEvent e) { if (!SwingUtilities.isRightMouseButton(e) && !latched) KxInput.release(b); }
        });
        return j;
    }

    static JButton cmdButton(String text, String tip, Runnable r) {
        JButton j = new JButton(text);
        j.setToolTipText(tip);
        j.setFocusable(false);
        j.setMargin(new Insets(2, 6, 2, 6));
        j.addActionListener(e -> r.run());
        return j;
    }

    /** The window content (lightweight only, so the headless test can build and paint it). */
    static JPanel buildContent() {
        lcd = new LcdPanel();
        JPanel side = new JPanel();
        side.setLayout(new BoxLayout(side, BoxLayout.Y_AXIS));

        JPanel top = new JPanel(new GridLayout(2, 3, 3, 3));
        top.setBorder(BorderFactory.createTitledBorder("buttons"));
        top.add(camButton("MENU", KxInput.Button.MENU));
        top.add(camButton("INFO", KxInput.Button.INFO));
        top.add(camButton("Play", KxInput.Button.PLAY));
        top.add(camButton("LV", KxInput.Button.LV));
        top.add(camButton("Del/Pop", KxInput.Button.ERASE));
        top.add(camButton("Av±", KxInput.Button.AV));
        side.add(top);

        JPanel pad = new JPanel(new GridLayout(3, 3, 3, 3));
        pad.setBorder(BorderFactory.createTitledBorder("4-way"));
        pad.add(new JLabel());
        pad.add(camButton("▲", KxInput.Button.UP));
        pad.add(new JLabel());
        pad.add(camButton("◀", KxInput.Button.LEFT));
        pad.add(camButton("OK", KxInput.Button.OK));
        pad.add(camButton("▶", KxInput.Button.RIGHT));
        pad.add(new JLabel());
        pad.add(camButton("▼", KxInput.Button.DOWN));
        pad.add(new JLabel());
        side.add(pad);

        JPanel shoot = new JPanel(new GridLayout(2, 2, 3, 3));
        shoot.setBorder(BorderFactory.createTitledBorder("shutter"));
        shoot.add(camButton("Half", KxInput.Button.HALF));
        shoot.add(camButton("Full", KxInput.Button.FULL));
        shoot.add(camButton("AF/AE-L", KxInput.Button.AF));
        shoot.add(camButton("Green", KxInput.Button.GREEN));
        side.add(shoot);

        JPanel dials = new JPanel(new BorderLayout(3, 3));
        dials.setBorder(BorderFactory.createTitledBorder("mode dial / e-dial"));
        dialBox = new JComboBox<>(KxInput.Dial.values());
        dialBox.setSelectedItem(KxInput.dialView);
        dialBox.setFocusable(false);
        dialBox.addActionListener(e -> { Object d = dialBox.getSelectedItem(); if (d != null) KxInput.setDial((KxInput.Dial) d); });
        dials.add(dialBox, BorderLayout.NORTH);
        JPanel ed = new JPanel(new GridLayout(1, 2, 3, 3));
        ed.add(cmdButton("◀ e", "rear e-dial one click left", () -> KxInput.eDial(-1)));
        ed.add(cmdButton("e ▶", "rear e-dial one click right", () -> KxInput.eDial(1)));
        dials.add(ed, BorderLayout.SOUTH);
        side.add(dials);

        JPanel run = new JPanel(new GridLayout(1, 3, 3, 3));
        run.setBorder(BorderFactory.createTitledBorder("emulator"));
        run.add(cmdButton("Pause", "pause / resume (F5)", () -> command("pause")));
        run.add(cmdButton("+10M", "run 10M instructions, then pause (F6)", () -> command("run10M")));
        run.add(cmdButton("Shot", "save the LCD to OUT/gui_shot_STEP.png (F2)", () -> command("shot")));
        side.add(run);
        for (Component k : side.getComponents()) k.setMaximumSize(new Dimension(Integer.MAX_VALUE, k.getPreferredSize().height));
        side.add(Box.createVerticalGlue());

        status = new JLabel(" ");
        traffic = new JLabel(" ");
        status.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        traffic.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
        JPanel bottom = new JPanel(new GridLayout(2, 1));
        bottom.setBorder(BorderFactory.createEmptyBorder(2, 6, 4, 6));
        bottom.add(status);
        bottom.add(traffic);

        JPanel content = new JPanel(new BorderLayout());
        content.add(lcd, BorderLayout.CENTER);
        content.add(side, BorderLayout.EAST);
        content.add(bottom, BorderLayout.SOUTH);
        return content;
    }

    // MIPS over a sliding second
    static long mipsStep = -1, mipsTime;
    static double mips;

    /** Status text: step, MIPS, emulated time, input state, LCD CRC. */
    static String statusText() {
        long now = System.nanoTime(), s = KxBoot.stepPub;
        if (mipsStep < 0) { mipsStep = s; mipsTime = now; }
        else if (now - mipsTime > 1_000_000_000L) {
            mips = (s - mipsStep) * 1000.0 / (now - mipsTime); mipsStep = s; mipsTime = now;
        }
        String emu = KxInput.clock != null ? String.format("%.3f s", KxInput.clock.getTotalElapsedTimePs() / 1e12) : "?";
        return String.format("step %.1fM  %.2f MIPS  emulated %s  |  %s  |  lcd crc %08X @%.1fM%s",
                s / 1e6, mips, emu, KxInput.stateText, latestCrc, latestStep / 1e6,
                paused ? "  [PAUSED]" : KxBoot.stopReason != null ? "  [stopped: " + KxBoot.stopReason + "]" : "");
    }

    static void tickUi() {
        frameWanted = true;
        status.setText(statusText());
        String t = KxInput.lastCpucom();
        traffic.setText(t.isEmpty() ? "CPUCOM: none yet" : "CPUCOM " + t);
        traffic.setToolTipText(t);
        if (closeWhenDone && !closing && KxScenario.done && latestStep > KxScenario.doneStep) {
            closing = true;
            snapshotWindow(new File(KxBoot.OUT, "gui_window.png"));
            close("GUI closed after scenario (-DguiCloseWhenDone)");
        }
    }

    static void snapshotWindow(File f) {
        Container c = frame.getContentPane();
        BufferedImage img = new BufferedImage(c.getWidth(), c.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        c.paint(g);
        g.dispose();
        KxScenario.writePng(img, f);
        System.out.println("GUI window snapshot -> " + f);
    }

    static void close(String why) {
        if (KxBoot.stopReason == null) KxBoot.stopReason = why;
        paused = false;
        if (frame != null) frame.dispose();
    }

    static void build() {
        frame = new JFrame("K-x simulator" + (System.getProperty("fw") != null ? " - " + new File(System.getProperty("fw")).getName() : ""));
        frame.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        frame.addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent e) { close("GUI window closed"); }
            @Override public void windowDeactivated(WindowEvent e) { releaseKeys(); }
        });
        frame.setContentPane(buildContent());
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(e -> frame.isActive() && handleKey(e));
        frame.pack();
        frame.setLocationByPlatform(true);
        frame.setVisible(true);
        new javax.swing.Timer(refreshMs, e -> tickUi()).start();
    }
}
