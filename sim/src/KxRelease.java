import java.io.DataInput;
import java.io.DataOutput;
import java.io.IOException;
import java.util.*;

/**
 * Release sequencer (agent "shoot", 2026-11-06): plays the body-CPU side of a still release whenever the shutter
 * button is fully pressed through {@link KxInput} (GUI Shift+space, scenario "press FULL" / "shoot", KxInput.press).
 * It replaces the hand-timed "when 5A7.7=0 ..." lines of scripts/release-full.txt (notes/kx-capture-release.md §2).
 *
 * Sequence, per full-press edge (KxInput sends the 41 frame with SW-S + SW-R held):
 * <pre>
 *   ARMED   wait for the DSP to drive GPIO 0x5A7 bit 7 low ("ready", ~0.7M steps after the 41 frame) = t0
 *   t0+2.0M INT0 high                         (DSP pin ISR 0x1051BA70 -> CaptureProcess)          [mirror up, G]
 *   t0+2.1M 43 Ae: Tv Av Sv Xv (APEX x8)      (DSP waits 1 s for it, event 0xA0001)
 *   t0+6.0M INT0 low                          (polled by 0x1051BDC8)                              [1st curtain, G]
 *   +T      INT3 pulse (falling edge, FR 19)  T = exposure time 2^-Tv s at 67M steps/s, at least 1M [2nd curtain, G]
 *   +2.0M   INT0 high                         (DSP starts the readout DMA; KxSensor fills the raw frame)
 *   frame done (KxSensor) +2.7M: INT0 low, +2.9M: 49 Strobe (zeros)  -> the DSP develops and writes the file
 *   WRITE   poll the card image (KxCard) until a new complete DCIM file appears
 * </pre>
 * Timings relative to t0 are the ones of release-full.txt (only their order is known to matter).
 *
 * Exposure values: program AE as in P mode [G: the body's own AE is not traced]. Sv from -DshootIso (default 200),
 * scene brightness -DshootBv (APEX, default 6), program line Av = Ev/2 - 1 clamped to f/3.5 .. f/16, Tv = Ev - Av
 * clamped to 1 s .. 1/4000. The defaults give exactly the release-full.txt values 43 38 28 30 (1/128 s, f/5.6,
 * ISO 200), so stock captures stay byte-identical. -DshootAe=TV,AV,SV (hex APEX x8 bytes) forces the values.
 * The DSP's last 05 settings frame is logged with every release (its exposure fields are not decoded yet).
 *
 * Screens: a half-press only leads to a release when the shooting screen (or a dialog such as Select AF Point) has
 * the keys; from the status screen, the review of the last shot or a menu it does not (notes/kx-capture-release.md,
 * section S). Before every KxInput half/full press, {@link #prepareShutter} therefore taps OK (status screen) or
 * makes a short half-press (review, menu) first; -DshootStatusFix=false turns that off, -DshootStatusPause (40M).
 * Options: -Drelease=false (off; also off with -DbodyCpu=emulated, where the real body firmware drives the lines),
 * -DshootReadyTimeout=300M steps (give up when the DSP never signals ready: menu open, no card, busy).
 * Save-states: implements KxState.Saveable; take snapshots while it is idle (no release in progress).
 */
public class KxRelease implements KxState.Saveable {
    static KxRelease inst;
    static final long M = 1_000_000L;
    static final double STEPS_PER_S = 67e6;   // emulated DSP instructions per second (kx-bodycpu-emu.md)

    enum Phase { IDLE, ARMED, EXPOSE, READOUT, NEXT }
    // actions in the schedule
    static final int A_INT0_HI = 1, A_INT0_LO = 2, A_AE = 3, A_INT3 = 4, A_STROBE = 5, A_DONE = 6;

    final KxDevices.BodyCpu body;
    final KxSd sd;
    Phase phase = Phase.IDLE;
    boolean fullHeld;
    long armedAt, t0;
    long sensorFramesAtStart;
    long readoutAt;
    int[] ae = new int[3];
    /** Pending actions: {due step, action}. */
    final List<long[]> sched = new ArrayList<>();
    int presses, exposures, aborted;
    // card watch
    int cardBase = -1, written;
    long nextPoll, lastSectors = -1; int lastCount = -1;
    String lastPath = ""; long lastSize; long lastWrittenStep;
    int[] last05;   // DSP's last 05 settings frame (data bytes); transient
    // emu-tools additions (transient: take snapshots while idle)
    int[] aeMsg;                 // the 43 sent with the current exposure
    boolean bulbOpen;            // bulb: the second curtain waits for the FULL release
    long bulbFrom;
    int frameNo, burstFrames;    // frames in the current held press
    boolean readySeen;           // continuous drive: ready edge seen while waiting for the frame interval
    long nextDue, nextUntil;
    static boolean continuous = Boolean.getBoolean("shootContinuous");
    int burstMax;                // frames per held press (0 = until FULL is released or the DSP stops)
    static final double fps = Double.parseDouble(System.getProperty("shootFps", "4.7"));
    static final long burstWait = Long.getLong("shootBurstWait", 400 * M);
    static final boolean pinLog = Boolean.getBoolean("shootPinLog");
    /** -DshootReadyLevel=true (xpanmod): a press while the DSP already holds ready low starts the exposure at once
     *  (the body samples the level), instead of waiting for a new falling edge. Default off: unchanged behaviour. */
    static final boolean readyLevel = Boolean.getBoolean("shootReadyLevel");
    int lastPin = 0xFF;
    static final boolean realTiming = Boolean.getBoolean("shootRealTiming");
    // Dark frame (long-exposure NR): after the exposure the DSP arms a second, shutter-closed capture and waits up to 5 s
    // for INT3 from the body (kx-map-dark-interval.md). Its 01 status shows it: data byte 4 = 0x04 just before, 0x08
    // during the wait [C map-dark]. The body pulses INT3 -DshootDarkDelay steps after it sees 0x08 [G timing].
    // -DshootDark=false: never answer (the DSP then times out after 5 s and still completes).
    static final boolean darkOn = !"false".equals(System.getProperty("shootDark"));
    static final long darkDelay = Long.getLong("shootDarkDelay", 1_000_000L);
    long lastDone = -1; int darkFrames; boolean darkArmed;
    // The DSP reports its status (01) only on link traffic, so after a long exposure (>= 1 s for the DSP, program model or
    // override only) the body re-sends its 41 every -DshootDarkPoll steps (25M) for -DshootDarkWindow (600M) to see it [G].
    static final long darkPoll = Long.getLong("shootDarkPoll", 25_000_000L), darkWindow = Long.getLong("shootDarkWindow", 600_000_000L);
    boolean darkPolling; long nextDarkPoll;

    final long readyTimeout = Long.getLong("shootReadyTimeout", 300 * M);

    KxRelease(KxDevices.BodyCpu body, KxSd sd) { this.body = body; this.sd = sd; }

    /** Hook from KxBoot.main after the devices exist. */
    static void install(KxDevices.BodyCpu body, KxSd sd) {
        KxState.register("bodyae", KxBodyAe.inst);    // emu-tools: exposure/lens state of the scripted body
        if ("false".equals(System.getProperty("release")) || KxBodyCpuEmu.ON) return;
        inst = new KxRelease(body, sd);
        java.util.function.BiFunction<Integer, int[], int[]> prev = body.dynamicReply;
        int[] batt = battery();
        body.dynamicReply = (cmd, data) -> {
            if (cmd == 0x05 && inst != null) inst.last05 = data.clone();
            if (cmd == 0x06) KxBodyAe.inst.dsp06(data);   // user Tv/Av [L] (emu-tools; the K-x DSP never sends 06)
            if (cmd == 0x05) KxBodyAe.inst.dsp05(data);   // ISO / auto range / EV comp settings (emu-tools)
            if (cmd == 0x1F && data.length >= 2) KxBodyAe.inst.dsp1F(data[0], data[1]);
            if (cmd == 0x01 && inst != null) inst.status01(data);
            int[] r = prev != null ? prev.apply(cmd, data) : null;
            // The DSP polls the battery (DSP cmd 45, no data) every ~4.6 s emulated; a real body answers with a 45
            // Battery frame (kx-bodycpu.md section 3, follow-ups 0x40-0x5F). Unanswered, the DSP refuses every later
            // release (0x5A7.7 never goes low): first seen with the configured camera, whose first poll is at ~295M.
            if (r == null && cmd == 0x45 && data.length == 0 && batt != null) { r = batt.clone(); log("battery request (45 00): answered %s", KxInput.hex(r, 0)); }
            return r;
        };
        KxState.register("release", inst);
    }

    static boolean enabled() { return inst != null; }

    /** Key-dispatch root (fw 1.03): the current screen object is at +4; its key handler is vtable entry +0x108. */
    static final int SCREEN_HOLDER = 0x806553E0, STATUS_KEY_HANDLER = 0x1022346A;
    static final boolean statusFix = !"false".equals(System.getProperty("shootStatusFix"));
    static final long statusPause = Long.getLong("shootStatusPause", 40 * M);

    /** Address of the current screen's key handler (0 if unknown). */
    static int screenKeyHandler() {
        com.nikonhacker.emu.memory.DebuggableMemory m = KxInput.mem;
        if (m == null) return 0;
        int scr = m.load32(SCREEN_HOLDER + 4, null);
        if ((scr & 0xB0000000) != 0x80000000) return 0;     // SDRAM object, 0x8xxxxxxx or its 0xCxxxxxxx alias
        int vt = m.load32(scr, null);
        if ((vt & 0xFF000000) != 0x10000000) return 0;
        return m.load32(vt + 0x108 + 4, null);
    }

    static final int SHOOT_KEY_HANDLER = 0x10212B2E, REVIEW_KEY_HANDLER = 0x10208030, AF_POINT_KEY_HANDLER = 0x1035F060;

    /**
     * Emulator thread (a KxInput action, before the half-press of a release): make the shooting screen current.
     * Status screen -> tap OK (Select AF Point dialog; a half-press from there works) [C];
     * review screen of the last shot (0x10208030) [C], a menu or any other screen [L] -> a short half-press (leaves it),
     * then check again. Shooting screen (0x10212B2E) and Select AF Point (0x1035F060): go. At most 4 rounds.
     */
    /** Status-screen variants that need OK first: 0x1022346A (idle) [C]; more via -DstatusHandlers=HEX,HEX.
     *  (0x101E431E is the handler while a half-press is held, seen when a release is armed; not a status screen.) */
    static final java.util.Set<Integer> STATUS_HANDLERS = new java.util.HashSet<>(java.util.List.of(STATUS_KEY_HANDLER));
    static {
        String x = System.getProperty("statusHandlers");
        if (x != null) for (String t : x.split(",")) if (!t.isBlank()) STATUS_HANDLERS.add((int) Long.parseLong(t.trim().replace("0x", ""), 16));
    }
    static boolean isStatusScreen(int h) { return STATUS_HANDLERS.contains(h); }

    static void prepareShutter(int round) {
        int h = screenKeyHandler();
        java.util.List<KxInput.Action> acts = new java.util.ArrayList<>();
        String what;
        if (!statusFix || round >= 4 || h == SHOOT_KEY_HANDLER || h == AF_POINT_KEY_HANDLER) what = null;
        else if (h == 0) what = "no screen has the keys yet (screen change in progress): wait";   // e.g. right after closing the menu
        else if (isStatusScreen(h)) {
            what = "status screen: tap OK first";
            acts.add(KxInput.action("press OK (status screen)", () -> { if (KxInput.held.add(KxInput.Button.OK)) KxInput.update(); }));
            acts.add(KxInput.action("release OK (status screen)", () -> { if (KxInput.held.remove(KxInput.Button.OK)) KxInput.update(); }));
        } else {
            what = (h == REVIEW_KEY_HANDLER ? "review screen" : "not the shooting screen") + ": short half-press to leave it";
            acts.add(KxInput.action("press HALF (leave review)", () -> { if (KxInput.held.add(KxInput.Button.HALF)) KxInput.update(); }));
            acts.add(KxInput.action("release HALF (leave review)", () -> { if (KxInput.held.remove(KxInput.Button.HALF)) KxInput.update(); }));
        }
        if (what == null) { log("before the release: screen key handler %08X, no preparation needed", h); return; }
        log("before the release: screen key handler %08X, %s", h, what);
        acts.add(KxInput.action("pause " + statusPause, () -> KxInput.delayUntil = KxBoot.step + statusPause));
        acts.add(KxInput.action("check screen again", () -> prepareShutter(round + 1)));
        KxInput.pushFront(acts);
    }


    /** -DbatteryReply=HEX (cmd 45 + 14 bytes; "none" = don't answer). Default: kind 2, level 0, A/D pairs 0x0300 [G values]. */
    static int[] battery() {
        String s = System.getProperty("batteryReply", "45 02 00 03 00 03 00 03 00 03 00 03 00 03 00");
        return s.equalsIgnoreCase("none") ? null : KxInput.parseHex(s);
    }

    // ---- hooks ----------------------------------------------------------------------------------------
    /** From KxInput.update(), emulator thread: the held set changed. Arms on the full-press edge. */
    static void switches(boolean full) {
        KxRelease r = inst;
        if (r == null) return;
        boolean edge = full && !r.fullHeld;
        r.fullHeld = full;
        if (!edge) return;
        r.presses++;
        if (r.phase == Phase.NEXT) r.phase = Phase.IDLE;   // a new press ends a burst that was waiting for its next frame
        if (r.phase != Phase.IDLE) { log("full press while a release is in progress (%s): ignored", r.phase); return; }
        r.phase = Phase.ARMED;
        r.armedAt = KxBoot.step;
        r.frameNo = 0; r.burstFrames = 0; r.darkPolling = false;   // a new press ends the dark-frame watch
        KxBodyAe.inst.flushLens();
        if (r.cardBase < 0) r.cardBase = r.completeImages(null) - r.written;   // files already on the card don't count
        log("armed (press #%d, screen key handler %08X), waiting for the DSP ready line 0x5A7.7", r.presses, screenKeyHandler());
        if (readyLevel && (r.lastPin & 0x80) == 0) { log("ready line already low at the press (-DshootReadyLevel)"); r.startExposure(); }
    }

    /** From BodyCpu.write: the DSP changed GPIO 0x5A7. */
    void pin(int old, int now) {
        lastPin = now;
        if (pinLog) log("DSP ready line 0x5A7.7 = %d (phase %s)", (now >> 7) & 1, phase);
        boolean fall = (old & 0x80) != 0 && (now & 0x80) == 0, rise = (old & 0x80) == 0 && (now & 0x80) != 0;
        // Continuous drive. The DSP withdraws ready for a moment after a file write (agent map-mem, kx-map-capture-mem.md):
        // a frame whose ready goes away again before the mirror-up line (INT0, t0 + 2M) is cancelled, and the body
        // waits for ready to come back. A ready edge while waiting for the frame interval starts the frame once it is due.
        if (rise && phase == Phase.EXPOSE && burstFrames > 0 && KxBoot.step < t0 + 2 * M) {
            sched.clear(); phase = Phase.NEXT; nextDue = KxBoot.step; nextUntil = KxBoot.step + burstWait; frameNo--;
            log("continuous drive: the DSP withdrew ready %d steps after it; frame cancelled, waiting for ready again", KxBoot.step - t0);
            return;
        }
        if (fall && phase == Phase.NEXT && fullHeld && KxBoot.step >= nextDue) { armedAt = KxBoot.step; startExposure(); return; }
        if (phase != Phase.ARMED || (old & 0x80) == 0 || (now & 0x80) != 0) return;
        startExposure();
    }

    /** Ready edge seen (or already low for the next frame of a burst): play the body side of one exposure. */
    void startExposure() {
        t0 = KxBoot.step; darkArmed = false;
        phase = Phase.EXPOSE;
        ae = computeAe();
        KxBodyAe b = KxBodyAe.inst;
        boolean legacy = !b.modes && b.next43 == null;
        boolean bulbNow = b.modes && b.bulb && KxInput.dial == KxInput.Dial.M;
        aeMsg = b.message(ae, true);
        // Legacy timing reads the TVD as plain APEX x 8 (0x38 -> 15 ms) although the DSP takes it as 2.6 s (TVD0 = 0x43).
        // Kept by default so existing runs keep their step budgets; -DshootRealTiming=true uses the DSP's meaning.
        long expo = legacy && !realTiming ? Math.max(M, Math.round(STEPS_PER_S * Math.pow(2, -ae[0] / 8.0))) : b.shutterSteps(aeMsg[1], false);
        bulbOpen = bulbNow;
        sched.clear();
        at(t0 + 2 * M, A_INT0_HI);
        at(t0 + 2 * M + 100_000, A_AE);
        at(t0 + 6 * M, A_INT0_LO);
        if (!bulbOpen) {
            at(t0 + 6 * M + expo, A_INT3);
            at(t0 + 8 * M + expo, A_INT0_HI);
        }
        sensorFramesAtStart = KxBoot.sensor != null ? KxBoot.sensor.frames : 0;
        frameNo++;
        if (legacy) log("DSP ready (0x5A7.7 low) %d steps after the %s; 43 Ae %02X %02X %02X (Tv %s, Av f/%.1f, ISO %d), shutter %d steps; DSP 05 settings: %s",
                t0 - armedAt, burstFrames > 0 ? "frame interval (burst frame " + frameNo + ")" : "press", ae[0], ae[1], ae[2], tvText(ae[0]),
                Math.pow(2, ae[1] / 16.0), Math.round(3.125 * Math.pow(2, ae[2] / 8.0)), expo, last05 == null ? "none" : KxInput.hex(last05, 0));
        else log("DSP ready (0x5A7.7 low) %d steps after the %s; dial %s, 43 Ae %02X %02X %02X %02X (%s), shutter %s; DSP 05 settings: %s",
                t0 - armedAt, burstFrames > 0 ? "frame interval" : "press", KxInput.dial, aeMsg[1], aeMsg[2], aeMsg[3], aeMsg[4],
                KxCpucomTrace.ae43(aeMsg).replaceAll(", AEB.*", ""), bulbOpen ? "open while FULL is held (bulb)" : expo + " steps (" + String.format("%.2f s", expo / STEPS_PER_S) + ")",
                last05 == null ? "none" : KxInput.hex(last05, 0));
    }

    void at(long due, int a) { sched.add(new long[]{due, a}); }

    /** DSP 01 status frame: answers the dark-frame wait with an INT3 pulse (once per exposure). */
    void status01(int[] d) {
        if (!darkOn || d.length < 5 || !darkArmed || (phase != Phase.IDLE && phase != Phase.NEXT)) return;
        if ((d[4] & 0x08) == 0) return;
        darkArmed = false; darkPolling = false; darkFrames++;
        log("dark frame: DSP status %s (byte 4 bit 3 = dark exposure waits for INT3); INT3 pulse in %d steps (dark frame #%d)",
                KxInput.hex(d, 0), darkDelay, darkFrames);
        at(KxBoot.step + darkDelay, A_INT3);
    }

    /** From KxBoot.tickDevices(), every 4096 steps. */
    static void tick() { if (inst != null) inst.run(); }

    void run() {
        long now = KxBoot.step;
        if (bulbOpen && phase == Phase.EXPOSE && now >= t0 + 7 * M && !fullHeld) {   // bulb: FULL released -> second curtain
            bulbOpen = false;
            log("bulb: FULL released, shutter was open %d steps (%.2f s)", now - t0 - 6 * M, (now - t0 - 6 * M) / STEPS_PER_S);
            at(now, A_INT3);
            at(now + 2 * M, A_INT0_HI);
        }
        if (darkPolling && phase == Phase.IDLE && now >= nextDarkPoll) {
            if (now - lastDone > darkWindow || !darkArmed) darkPolling = false;
            else if (body.queue.isEmpty() && KxInput.idle() && KxInput.held.isEmpty()) { body.queue.add(KxInput.frame(0)); nextDarkPoll = now + darkPoll; }
        }
        if (phase == Phase.NEXT) {
            if (!fullHeld) { phase = Phase.IDLE; log("continuous drive: FULL released after %d frame(s)", frameNo); }
            else if (now >= nextDue && (body.pdr & 0x80) == 0) { armedAt = now; startExposure(); }
            else if (now >= nextUntil) { phase = Phase.IDLE; log("continuous drive: the DSP did not signal ready for frame %d within %d steps (buffer full or single drive)", frameNo + 1, burstWait); }
        }
        if (phase == Phase.ARMED && now - armedAt > readyTimeout) {
            aborted++;
            phase = Phase.IDLE;
            log("no ready edge from the DSP within %d steps: release abandoned (menu or playback open, no card, card full?)", readyTimeout);
        }
        for (Iterator<long[]> it = sched.iterator(); it.hasNext(); ) {
            long[] s = it.next();
            if (now < s[0]) continue;
            it.remove();
            act((int) s[1]);
            break;   // one action per tick keeps the order for equal due steps
        }
        if (phase == Phase.READOUT && sched.isEmpty()) {
            long frames = KxBoot.sensor != null ? KxBoot.sensor.frames : 0;
            boolean done = frames > sensorFramesAtStart, late = now - readoutAt > 40 * M;
            if (done || late) {
                if (late && !done) log("no sensor frame 40M steps after the readout start: finishing the sequence anyway");
                at(now + 2_700_000, A_INT0_LO);
                at(now + 2_900_000, A_STROBE);
                at(now + 2_900_001, A_DONE);
                phase = Phase.EXPOSE;
            }
        }
        if (written < exposures && now >= nextPoll) { nextPoll = now + 2 * M; pollCard(); }
    }

    void act(int a) {
        switch (a) {
            case A_INT0_HI:
                body.setExt(0, 1);
                if (now() > t0 + 7 * M) { phase = Phase.READOUT; readoutAt = KxBoot.step; }
                break;
            case A_INT0_LO: body.setExt(0, 0); break;
            case A_AE: {
                int[] m = aeMsg != null ? aeMsg.clone() : new int[25];
                if (aeMsg == null) { m[0] = 0x43; m[1] = ae[0]; m[2] = ae[1]; m[3] = ae[2]; }
                body.queue.add(m);
                break;
            }
            case A_INT3: body.setExt(3, 0); body.setExt(3, 1); body.setExt(3, 0); break;
            case A_STROBE: { int[] m = new int[24]; m[0] = 0x49; body.queue.add(m); break; }
            case A_DONE:
                lastDone = KxBoot.step; darkArmed = true;
                darkPolling = darkOn && aeMsg != null && (KxBodyAe.inst.modes || realTiming) && aeMsg[1] <= KxBodyAe.TVD0;
                nextDarkPoll = KxBoot.step + darkPoll;
                exposures++;
                phase = Phase.IDLE;
                log("exposure #%d done (%d steps from the ready edge)%s", exposures, KxBoot.step - t0, sd == null || !sd.present ? "; no card" : "");
                nextPoll = KxBoot.step + 2 * M;
                if (sd == null || !sd.present) written = exposures;
                if (continuous && fullHeld && (burstMax == 0 || frameNo < burstMax)) {           // continuous drive: the next frame of the held press
                    phase = Phase.NEXT; burstFrames++;
                    nextDue = Math.max(KxBoot.step, t0 + Math.round(STEPS_PER_S / fps));
                    nextUntil = nextDue + burstWait;
                    log("continuous drive: FULL still held, next frame due at step %d (%.1f fps)", nextDue, fps);
                }
                break;
            default: break;
        }
    }
    static long now() { return KxBoot.step; }

    /** P-mode program AE [G]: {Tv, Av, Sv} in APEX x8. */
    static int[] computeAe() {
        String f = System.getProperty("shootAe");
        if (f != null) {
            String[] t = f.split(",");
            return new int[]{Integer.parseInt(t[0].trim(), 16), Integer.parseInt(t[1].trim(), 16), Integer.parseInt(t[2].trim(), 16)};
        }
        double iso = Double.parseDouble(System.getProperty("shootIso", "200"));
        double bv = Double.parseDouble(System.getProperty("shootBv", "6"));
        int sv = (int) Math.round(8 * Math.log(iso / 3.125) / Math.log(2));
        int ev = (int) Math.round(8 * bv) + sv;
        int av = Math.max(29, Math.min(64, ev / 2 - 8));      // f/3.5 .. f/16
        int tv = Math.max(0, Math.min(96, ev - av));          // 1 s .. 1/4000 s
        return new int[]{tv, av, sv};
    }
    static String tvText(int tv8) {
        double t = Math.pow(2, -tv8 / 8.0);
        return t >= 0.5 ? String.format("%.1f s", t) : String.format("1/%d s", Math.round(1 / t));
    }

    // ---- card watch -----------------------------------------------------------------------------------
    /** Number of DCIM files with a non-zero size; the newest goes to out[0] (if given). */
    int completeImages(KxCard.Entry[] newest) {
        if (sd == null || !sd.present) return 0;
        try (KxCard c = KxCard.open()) {
            if (c == null) return 0;
            int n = 0;
            for (KxCard.Entry e : c.images()) if (e.size > 0) { n++; if (newest != null) newest[0] = e; }
            return n;
        } catch (IOException e) { return 0; }
    }

    void pollCard() {
        KxCard.Entry[] last = new KxCard.Entry[1];
        int n = completeImages(last);
        long sec = sd.sectorsWritten;
        boolean stable = n == lastCount && sec == lastSectors;
        lastCount = n; lastSectors = sec;
        if (!stable || n - cardBase <= written) return;
        written = n - cardBase;
        if (last[0] != null) { lastPath = last[0].path; lastSize = last[0].size; }
        lastWrittenStep = KxBoot.step;
        log("file written: %s, %d bytes (%d new on the card)", lastPath, lastSize, written);
    }

    static void log(String fmt, Object... a) {
        String s = String.format("RELEASE step=%d ", KxBoot.step) + String.format(fmt, a);
        KxDevices.log.println(s);
    }

    // ---- save-state ------------------------------------------------------------------------------------
    public void save(DataOutput o) throws IOException {
        o.writeInt(4);
        o.writeInt(phase.ordinal()); o.writeBoolean(fullHeld);
        o.writeLong(armedAt); o.writeLong(t0); o.writeLong(sensorFramesAtStart); o.writeLong(readoutAt);
        for (int v : ae) o.writeInt(v);
        o.writeInt(sched.size()); for (long[] s : sched) { o.writeLong(s[0]); o.writeLong(s[1]); }
        o.writeInt(presses); o.writeInt(exposures); o.writeInt(aborted);
        o.writeInt(cardBase); o.writeInt(written); o.writeLong(nextPoll); o.writeLong(lastSectors); o.writeInt(lastCount);
        o.writeUTF(lastPath); o.writeLong(lastSize); o.writeLong(lastWrittenStep);
    }
    public void load(DataInput in) throws IOException {
        if (in.readInt() != 4) throw new IOException("KxRelease: unknown state version");
        phase = Phase.values()[in.readInt()]; fullHeld = in.readBoolean();
        armedAt = in.readLong(); t0 = in.readLong(); sensorFramesAtStart = in.readLong(); readoutAt = in.readLong();
        for (int i = 0; i < 3; i++) ae[i] = in.readInt();
        sched.clear(); for (int i = in.readInt(); i > 0; i--) sched.add(new long[]{in.readLong(), in.readLong()});
        presses = in.readInt(); exposures = in.readInt(); aborted = in.readInt();
        cardBase = in.readInt(); written = in.readInt(); nextPoll = in.readLong(); lastSectors = in.readLong(); lastCount = in.readInt();
        lastPath = in.readUTF(); lastSize = in.readLong(); lastWrittenStep = in.readLong();
        // The card image is not in the snapshot: count its files afresh on the next press.
        if (phase == Phase.IDLE && written >= exposures) cardBase = -1;
    }
}
