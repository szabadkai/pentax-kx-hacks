import com.nikonhacker.emu.MasterClock;
import com.nikonhacker.emu.memory.DebuggableMemory;

import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Live camera input for the K-x simulator: buttons, mode dial and rear e-dial, as the body CPU and
 * the DSP's own GPIO pad would report them.
 *
 * <ul>
 * <li>Body-CPU keys live in the 10-byte CpuSwitch state (active low, notes/kx-keys.md). Every change
 *     queues a {@code 41} frame through {@link KxDevices.BodyCpu}, which raises INT2 / piggybacks it
 *     on the next DSP frame as it does for cpu-msgs lines.</li>
 * <li>OK and the 4-way pad are DSP GPIO port 0x5A0 bits 0-4; keys 0x21/0x22 are port 0x5A3 bits 5/7
 *     (all active low, released = 1, read only in the 41-frame scan). They are set through the
 *     {@link KxBoot#stubs} entries and a {@code 41} frame is sent so the key task samples them.
 *     If the stub file has no line for a port, install() adds the released state (-DinputGpioDefaults=false: don't).</li>
 * <li>The mode dial is CpuSwitch byte 3 bits 4:1 (MENU is bit 0). A dial change also sends a
 *     {@code 42} Mode message with the program code the body CPU would derive ([L], -DinputMode42=false
 *     turns it off).</li>
 * </ul>
 *
 * Thread model: the public methods may be called from any thread (GUI, scenario). They only enqueue.
 * {@link #tick()} runs on the emulator thread (from KxBoot's watcher, every 4096 instructions) and
 * applies one action at a time: the next action waits until the previous one's frames have been
 * taken by the DSP plus {@code -DinputGap} instructions (default 10M), so the key task sees every
 * press and release edge (it scans once per 41 event and latches GPIO edges 0x40 ticks later).
 * Measured: with a 4M gap every second 4-way press in the Language list was lost (the GPIO latch,
 * about 4M instructions after the press frame, saw the release first); 10M and 12M lose none.
 *
 * This class is also the session glue for the GUI ({@link KxGui}) and scenarios ({@link KxScenario}):
 * {@link #install}, {@link #keepRunning()}, {@link #exitCode()}.
 */
public class KxInput {
    /** Released frame from the body-CPU firmware: all keys up, main switch on, dial P, AF, ring at A. */
    static final int[] RELEASED = {0xFF, 0x10, 0xFF, 0x13, 0x01, 0x2E, 0x40, 0xE6, 0x00, 0x00};
    static final int GPIO_PORT = 0x5A0, GPIO_PORT2 = 0x5A3;
    /** DSP GPIO inputs read in the 41-frame scan: port -> mask of our active-low key bits (released = 1). */
    static final int[][] GPIO_KEYS = {{GPIO_PORT, 0x1F}, {GPIO_PORT2, 0xA0}};

    /** Camera buttons. byteIx/mask = CpuSwitch bits (active low); gpio = port 0x5A0 bits (active low). */
    public enum Button {
        HALF("half-press (SW-S)", 0, 0x01, 0),
        FULL("full press (SW-S + SW-R)", 0, 0x03, 0),
        AF("AF / AE-L", 0, 0x20, 0),
        OK("OK", -1, 0, 0x01),
        LEFT("4-way left", -1, 0, 0x02),
        RIGHT("4-way right", -1, 0, 0x04),
        DOWN("4-way down", -1, 0, 0x08),
        UP("4-way up", -1, 0, 0x10),
        /** GPIO 0x5A3 bit 5 = key 0x21 (latching switch, unnamed) [port C, name ?] */
        KEY21("key 0x21 (GPIO 0x5A3 bit 5)", -1, 0, 0x20, 0x5A3),
        /** GPIO 0x5A3 bit 7 = key 0x22 [port C, name ?] */
        KEY22("key 0x22 (GPIO 0x5A3 bit 7)", -1, 0, 0x80, 0x5A3),
        INFO("INFO", 2, 0x10, 0),
        PLAY("playback", 2, 0x20, 0),
        AV("Av / exposure comp.", 2, 0x80, 0),
        MENU("MENU", 3, 0x01, 0),
        ERASE("flash pop-up / delete", 5, 0x04, 0),
        GREEN("green", 5, 0x20, 0),
        LV("live view", 6, 0x40, 0);
        public final String label; final int byteIx, mask, gpio, port;
        Button(String label, int byteIx, int mask, int gpio) { this(label, byteIx, mask, gpio, GPIO_PORT); }
        Button(String label, int byteIx, int mask, int gpio, int port) { this.label = label; this.byteIx = byteIx; this.mask = mask; this.gpio = gpio; this.port = port; }
        static Button parse(String s) {
            String u = s.trim().toUpperCase(Locale.ROOT);
            switch (u) {
                case "SWS": case "S1": case "HALFPRESS": return HALF;
                case "SWR": case "S2": case "SHUTTER": case "RELEASE": return FULL;
                case "AEL": case "AE-L": return AF;
                case "ENTER": return OK;
                case "DEL": case "DELETE": case "POPUP": return ERASE;
                case "PLAYBACK": case "DISP": return PLAY;
                case "LIVE": case "LIVEVIEW": return LV;
                case "EV": case "XVAVSET": return AV;
                default: return valueOf(u);
            }
        }
    }

    /** Mode dial positions: index = CpuSwitch byte 3 bits 4:1 (notes/kx-bodycpu.md); mode42 = 42 Mode byte 0 [L]. */
    public enum Dial {
        AUTO_PICT("AUTO PICT", 0, 0x01), LANDSCAPE("Landscape", 2, 0), PORTRAIT("Portrait", 3, 0),
        MOVING("Moving object", 4, 0), NIGHT_PORTRAIT("Night scene portrait", 5, 0), MACRO("Macro", 6, 0),
        FLASH_OFF("Flash off", 7, 0), SCENE("SCN", 8, 0), P("P", 9, 0), MOVIE("Movie", 10, 0),
        TV("Tv", 12, 0x04), SV("Sv", 13, 0x0F), AV("Av", 14, 0x05), M("M", 15, 0x08);
        public final String label; final int index, mode42;
        Dial(String label, int index, int mode42) { this.label = label; this.index = index; this.mode42 = mode42; }
        int raw() { return index << 1; }   // the "MODE:%02X" value
        static Dial parse(String s) {
            String u = s.trim().toUpperCase(Locale.ROOT).replace('-', '_');
            switch (u) {
                case "AUTO": return AUTO_PICT;
                case "L": return LANDSCAPE;
                case "PR": return PORTRAIT;
                case "MO": case "SPORT": return MOVING;
                case "N": case "NIGHT": return NIGHT_PORTRAIT;
                case "MC": return MACRO;
                case "DF": return FLASH_OFF;
                case "SC": case "SCN": return SCENE;
                case "MV": case "VIDEO": return MOVIE;
                default: return valueOf(u);
            }
        }
        static Dial fromIndex(int idx) {
            for (Dial d : values()) if (d.index == idx) return d;
            return idx == 1 ? AUTO_PICT : idx == 11 ? MOVIE : P;
        }
    }

    // ---- session -------------------------------------------------------------------------------
    static KxDevices.BodyCpu body;
    static DebuggableMemory mem;
    static MasterClock clock;
    static volatile boolean started;
    static final long gap = Long.getLong("inputGap", 10_000_000);
    static final boolean mode42 = !"false".equals(System.getProperty("inputMode42"));
    static final boolean dial43 = !"false".equals(System.getProperty("inputDial43"));
    static boolean dialChanged;
    static final long dial43Delay = Long.getLong("inputDial43Delay", 10_000_000);

    /**
     * Hook from KxBoot.main, after the body-CPU messages are loaded and before the clock starts.
     * Takes the initial switch state from the last 41 frame of the start-up messages, then loads
     * -Dscenario and opens -Dgui.
     */
    static void install(DebuggableMemory m, KxDevices.BodyCpu b, MasterClock c) throws java.io.IOException {
        mem = m; body = b; clock = c;
        if (!"false".equals(System.getProperty("inputGpioDefaults")))     // released defaults if the stub file lacks them
            for (int[] pk : GPIO_KEYS) if (!KxBoot.stubs.containsKey(pk[0])) {
                KxBoot.stubs.put(pk[0], new int[]{pk[1], 0xFFFFFFFF});
                log(String.format("stub file has no %03X line: GPIO keys %02X set released", pk[0], pk[1]));
            }
        for (int[] msg : b.queue) if (msg.length == 11 && msg[0] == 0x41) sw = Arrays.copyOfRange(msg, 1, 11);
        String swo = System.getProperty("inputSwitches");     // emu-tools: override the released 41 state (10 hex bytes)
        if (swo != null) { int[] v = parseHex(swo.replace(',', ' ')); if (v.length == 10) sw = v; else log("-DinputSwitches needs 10 bytes: ignored"); }
        dial = Dial.fromIndex((sw[3] >> 1) & 0xF);
        stateText = describe();
        KxBodyAe.inst.flushLens();                          // -DshootLens: 48 Lens after the start-up messages (emu-tools)
        String scn = System.getProperty("scenario");
        if (scn != null) KxScenario.load(new java.io.File(scn));
        String g = System.getProperty("gui", "false");
        if (!"false".equals(g)) KxGui.start();
        started = true;
    }

    /** true while a GUI or a scenario decides when the run ends (no "stuck in loop" stop). */
    static boolean keepRunning() { return KxGui.active || KxScenario.active(); }

    /** Process exit code: scenario result (0 pass, 1 an expect failed, 2 incomplete). */
    static int exitCode() {
        return KxScenario.active() || KxScenario.loaded ? KxScenario.finish() : 0;
    }

    // ---- state (emulator thread) ---------------------------------------------------------------
    static int[] sw = RELEASED.clone();          // CpuSwitch bytes, without held-button bits cleared
    static Dial dial = Dial.P;
    static final EnumSet<Button> held = EnumSet.noneOf(Button.class);
    static final Map<Integer, Integer> gpio = new HashMap<>();   // port -> key bits as last set (only ports we touched)

    interface Action { void apply(); String text(); }
    static final java.util.concurrent.ConcurrentLinkedDeque<Action> pending = new java.util.concurrent.ConcurrentLinkedDeque<>();
    static final List<int[]> inFlight = new ArrayList<>();
    static long readyAt;                          // step from which the next action may be applied
    static volatile boolean busy;                 // frames in flight or inside the input gap

    // ---- public API (any thread) ---------------------------------------------------------------
    public static void press(Button b) {
        // Shutter (agent "shoot", notes/kx-capture-release.md section S):
        // - the DSP only starts a release from a half-press made while the shooting screen has the keys, so
        //   KxRelease.prepareShutter() first leaves the status screen (tap OK) or the review/menu (short half-press);
        // - a single 41 frame with SW-S + SW-R only acts as a half-press, so FULL first sends SW-S alone and holds it
        //   for -DshootHalf steps (default 30M, the gap of scripts/release-full.txt) before SW-R.
        if ((b == Button.FULL || b == Button.HALF) && !isHeld(Button.HALF) && !isHeld(Button.FULL) && KxRelease.inst != null)
            post("check screen before " + b, () -> KxRelease.prepareShutter(0));
        if (b == Button.FULL) post("press HALF (before FULL)", () -> {
            if (!held.contains(Button.FULL) && held.add(Button.HALF)) { autoHalf = true; update(); delayUntil = KxBoot.step + halfLead; }
        });
        post("press " + b, () -> { if (held.add(b)) update(); });
    }
    public static void release(Button b) {
        post("release " + b, () -> {
            boolean ch = held.remove(b);
            if (b == Button.FULL && autoHalf) { held.remove(Button.HALF); ch = true; }
            if (b == Button.FULL || b == Button.HALF) autoHalf = false;
            if (ch) update();
        });
    }
    static boolean autoHalf;   // HALF was added by press(FULL) and goes with its release
    static long delayUntil;    // an action may hold back the next one (SW-S lead before SW-R)
    static final long halfLead = Long.getLong("shootHalf", 30_000_000);
    /** Hold back the next queued input action by STEPS (no frame is sent). */
    public static void pause(long steps) { post("pause " + steps, () -> delayUntil = KxBoot.step + steps); }
    /** Press, then release once the press frame is in (plus the input gap). */
    public static void tap(Button b) { press(b); release(b); }
    public static void setDial(Dial d) {
        post("dial " + d, () -> {
            if (d == dial) return;
            dial = d; dialChanged = true;
            send(frame(0));
            if (mode42) { int[] m = new int[20]; m[0] = 0x42; m[1] = d.mode42; send(m); }
            // emu-tools: the real body follows a dial change with 40/41/42/43 (0xA7FF6); the DSP redraws the status
            // screen for the new mode only when the 43 arrives [C]. -DinputDial43=false: old behaviour.
        });
        if (dial43) {   // separate action: the DSP must have scanned the new dial position first (input gap + pause)
            pause(dial43Delay);
            post("43 Ae after the dial change", () -> {
                if (!dialChanged) return;
                dialChanged = false; KxBodyAe.inst.flushLens(); send(KxBodyAe.inst.message(KxRelease.computeAe(), false));
            });
        }
    }
    /** Rear e-dial: one 41 frame whose byte 9 carries a signed click count [G: count is per frame]. */
    public static void eDial(int clicks) { post("edial " + clicks, () -> send(frame(clicks))); }
    /** Raw body-CPU message (cmd, data...), e.g. {0x40, 5, 0, 0, 0, 1, 0}. */
    public static void sendRaw(int[] msg) { post("send " + hex(msg, 0), () -> send(msg.clone())); }
    /** Release everything that is held (GUI focus loss). */
    public static void releaseAll() { post("release all", () -> { if (!held.isEmpty()) { held.clear(); update(); } }); }

    /**
     * Power on with these buttons held: rewrites the 41 frames still waiting in the start-up
     * queue. Call before the clock starts (scenario "hold-at-boot", e.g. MENU = Language menu).
     */
    static void holdAtBoot(Button b) {
        if (started) throw new IllegalStateException("hold-at-boot must come before the run starts");
        held.add(b);
        if (b.mask != 0) for (int[] msg : body.queue) if (msg.length == 11 && msg[0] == 0x41) msg[1 + b.byteIx] &= ~b.mask;
        if (b.gpio != 0) setGpio(b.port, gpioBits(b.port) & ~b.gpio);
        log("hold-at-boot " + b);
    }

    /** No queued or undelivered input. */
    public static boolean idle() { return pending.isEmpty() && !busy; }
    public static boolean isHeld(Button b) { return heldView.contains(b); }
    static volatile Set<Button> heldView = Collections.emptySet();
    static volatile Dial dialView = Dial.P;
    static volatile String stateText = "";

    static void post(String text, Runnable r) { pending.add(action(text, r)); }
    static Action action(String text, Runnable r) { return new Action() { public void apply() { r.run(); } public String text() { return text; } }; }
    /** Emulator thread, from inside an action: run these actions next, before anything already queued. */
    static void pushFront(List<Action> acts) { for (int i = acts.size() - 1; i >= 0; i--) pending.addFirst(acts.get(i)); }

    // ---- emulator thread -----------------------------------------------------------------------
    /** Hook from KxBoot's watcher every 4096 instructions (emulator thread). */
    static void tick() {
        if (body == null) return;
        KxScenario.tick();
        KxGui.service();
        if (!inFlight.isEmpty()) {
            inFlight.removeIf(f -> { for (int[] q : body.queue) if (q == f) return false; return true; });
            if (!inFlight.isEmpty()) return;
            readyAt = Math.max(readyAt, KxBoot.step + gap);   // delivered: give the key task time to scan
        }
        if (KxBoot.step < readyAt) return;
        Action a = pending.poll();
        if (a == null) { busy = false; return; }
        busy = true;
        a.apply();
        if (inFlight.isEmpty()) { log(a.text() + " (no change)"); readyAt = KxBoot.step; }
        else log(a.text());
        if (delayUntil > KxBoot.step) { readyAt = delayUntil; delayUntil = 0; }   // pause / SW-S lead
        heldView = held.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(EnumSet.copyOf(held));
        dialView = dial;
        stateText = describe();
    }

    static void update() {
        for (int[] pk : GPIO_KEYS) {
            int g = pk[1];
            for (Button b : held) if (b.port == pk[0]) g &= ~b.gpio;
            if (g != gpioBits(pk[0])) setGpio(pk[0], g);
        }
        send(frame(0));
        KxRelease.switches(held.contains(Button.FULL));   // release sequencer: arms on the full-press edge
    }

    /** The current 41 frame: cmd + 10 bytes. */
    static int[] frame(int edial) {
        int[] m = new int[11];
        m[0] = 0x41;
        for (int i = 0; i < 10; i++) m[1 + i] = sw[i];
        m[4] = (m[4] & ~0x1E) | dial.raw();
        for (Button b : held) if (b.mask != 0) m[1 + b.byteIx] &= ~b.mask;
        m[10] = edial & 0xFF;
        return m;
    }

    static void send(int[] msg) {
        body.queue.add(msg);
        inFlight.add(msg);
        KxDevices.log.printf("INPUT step=%d queued %s%n", KxBoot.step, hex(msg, 0));
    }

    static int keyMask(int port) { for (int[] pk : GPIO_KEYS) if (pk[0] == port) return pk[1]; return 0; }
    static int gpioBits(int port) { Integer v = gpio.get(port); return v != null ? v : keyMask(port); }

    /** GPIO stub for a key port: keep the other bits of the existing entry, force our key bits to {@code bits}. */
    static void setGpio(int port, int bits) {
        int km = keyMask(port);
        gpio.put(port, bits & km);
        int[] old = KxBoot.stubs.get(port);
        int or = old == null ? 0 : old[0], and = old == null ? 0xFFFFFFFF : old[1];
        KxBoot.stubs.put(port, new int[]{(or & ~km) | (bits & km), and & ~km});
    }

    static String describe() {
        StringBuilder s = new StringBuilder("dial ").append(dial.label);
        if (!held.isEmpty()) { s.append(", held:"); for (Button b : held) s.append(' ').append(b); }
        return s.toString();
    }

    static void log(String s) { KxDevices.log.printf("INPUT step=%d %s%n", KxBoot.step, s); }

    static String hex(int[] m, int from) {
        StringBuilder s = new StringBuilder();
        for (int i = from; i < m.length; i++) s.append(i > from ? " " : "").append(String.format("%02X", m[i] & 0xFF));
        return s.toString();
    }
    static int[] parseHex(String s) {
        String[] t = s.trim().split("\\s+");
        int[] m = new int[t.length];
        for (int i = 0; i < t.length; i++) m[i] = Integer.parseInt(t[i], 16);
        return m;
    }

    // ---- status for the GUI (copied on the emulator thread) ------------------------------------
    static String lastCpucom() {
        KxDevices.BodyCpu b = body;
        if (b == null) return "";
        String l = b.lastLine;
        return b.repeats > 0 ? l + "  (x" + (b.repeats + 1) + ")" : l;
    }
}
