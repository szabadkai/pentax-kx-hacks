import java.util.*;

/**
 * -DbodyCpu=emulated: the DSP's body-CPU link wired to the emulated body CPU (KxBodyCpuEmu) instead of the
 * scripted KxDevices.BodyCpu. Same DSP-side registers and the same CPUCOM frame log, so everything that
 * looks at KxBoot.bodyCpu (KxInput, KxGui, the end-of-run summary) keeps working.
 *
 * Wiring (notes/kx-bodycpu.md section 3; [C] for the body side, [L] that these are the same nets):
 *   DSP GPIO 0x5A7 bit 6 (out, REQ "byte ready")  -> body P03.1 input, body INT9 (rising edge)
 *   body P04.1 (out, ACK / strobe)                 -> DSP GPIO 0x5A7 bit 2 (in) and DSP INT2 (rising edge = attention)
 *   body ch11 CSIO master (0x100) TDR write        -> one byte clocked: body TX -> DSP serial 2 RDR, DSP TDR -> body RDR
 *   body P00.5 (DSP reset, [L])                    -> KxBoot holds the DSP until it rises (pre-run)
 *   body P04.3 -> DSP, DSP -> body P03.3 / INT11   [G] power-up handshake: modelled as P03.3 = NOT P04.3 once the DSP
 *                                                    has started its CPUCOM driver (first 0x5A7 write)
 *
 * The 41-frame based input of KxInput is translated back into body switch inputs (KxBodyIo.applySwitches):
 * messages put into {@link #queue} are consumed on the next tick instead of being sent.
 */
public class KxBodyLink extends KxDevices.BodyCpu implements KxFastMem.Paged {
    /** Only GPIO 0x5A7 (page 0). Needed: javac adds a public bridge matches() to this public subclass, so
     *  KxFastMem would otherwise treat it as an unknown listener and check it on every access. */
    public boolean coversPage(int page) { return page == 0; }
    final KxBodyCpuEmu body;
    boolean dspTouched;         // the DSP has written 0x5A7 (its CPUCOM pins are initialised)
    boolean ackHigh;            // body P04.1
    long lastByteDsp;           // DSP step of the last byte
    long bytes;
    final boolean int2All = !"attention".equals(System.getProperty("bodyInt2"));
    final boolean frameDebug = Boolean.getBoolean("bodyLinkDebug");

    KxBodyLink(KxDevices.FrSerialStub sio, KxBodyCpuEmu body) {
        super(sio);
        this.body = body;
        body.io.link = new KxBodyIo.Link() {
            public int exchange(int tx) { return clocked(tx); }
            public void ack(boolean high) { setAckLine(high); }
            public void dspReset(boolean released) { KxDevices.log.printf("CPUCOM body P00.5 (DSP reset) %s at body step %d, DSP step %d%n", released ? "released" : "asserted", body.steps, KxBoot.step); }
            public void pin(int port, int bits) { if (port == 4) p043(); }
        };
        pdr = 0x80;
        if (System.getProperty("gpioLog") != null) KxBoot.memRef.addActivityListener(new GpioLog(Long.getLong("gpioLog", 0)));
    }

    /** -DgpioLog=FROMSTEP: log DSP writes that change GPIO data/direction registers 0x5A0-0x5DF (debug). */
    static class GpioLog implements com.nikonhacker.emu.memory.listener.MemoryActivityListener, KxFastMem.Paged {
        final long from; final int[] last = new int[0x40]; { java.util.Arrays.fill(last, -1); }
        GpioLog(long from) { this.from = from; }
        public boolean coversPage(int page) { return page == 0; }
        public boolean matches(int a) { return a >= 0x5A0 && a < 0x5E0; }
        public boolean isReadOnly() { return true; }
        void w(int a, int v) { int i = a - 0x5A0; if (i < 0 || i >= 0x40) return; if (last[i] != v && KxBoot.step >= from) KxDevices.log.printf("GPIO step=%d pc=%08X %03X: %02X -> %02X%n", KxBoot.step, KxBoot.cpu.pc, a, last[i] & 0xFF, v); last[i] = v; }
        public Byte onLoadData8(byte[] p, int a, byte v, com.nikonhacker.emu.memory.DebuggableMemory.AccessSource s) { return null; }
        public Integer onLoadData16(byte[] p, int a, int v, com.nikonhacker.emu.memory.DebuggableMemory.AccessSource s) { return null; }
        public Integer onLoadData32(byte[] p, int a, int v, com.nikonhacker.emu.memory.DebuggableMemory.AccessSource s) { return null; }
        public void onLoadInstruction8(byte[] p, int a, byte v, com.nikonhacker.emu.memory.DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction16(byte[] p, int a, int v, com.nikonhacker.emu.memory.DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction32(byte[] p, int a, int v, com.nikonhacker.emu.memory.DebuggableMemory.AccessSource s) {}
        public void onStore8(byte[] p, int a, byte v, com.nikonhacker.emu.memory.DebuggableMemory.AccessSource s) { w(a, v & 0xFF); }
        public void onStore16(byte[] p, int a, int v, com.nikonhacker.emu.memory.DebuggableMemory.AccessSource s) { w(a, v >> 8 & 0xFF); w(a + 1, v & 0xFF); }
        public void onStore32(byte[] p, int a, int v, com.nikonhacker.emu.memory.DebuggableMemory.AccessSource s) { for (int k = 0; k < 4; k++) w(a + k, v >>> (24 - 8 * k) & 0xFF); }
    }

    // ---- DSP side: GPIO 0x5A7 ---------------------------------------------------------------
    @Override Integer read(int off, int w) {
        int v = (pdr & ~0x04) | ((attnAt >= 0 ? ackVisible : ackHigh) ? 0x04 : 0);
        if (int0FromP043) v = (v & ~0x01) | extLevel[0];           // 0x5A7.0 = INT0 level (pin object 0x80653BE4)
        return v;
    }
    @Override void write(int off, int v, int w) {
        int old = pdr; pdr = v & 0xFF;
        if (!dspTouched) { dspTouched = true; p043(); }
        if (((old ^ pdr) & 0xBB) != 0) KxDevices.log.printf("LINK step=%d DSP 0x5A7 %02X -> %02X%n", KxBoot.step, old, pdr);   // bit 7 low = DSP "ready to expose"
        if (((old ^ pdr) & 0xB0) != 0) dspLines();
        if (((old ^ pdr) & 0x40) != 0) {
            boolean req = (pdr & 0x40) != 0;
            if (req && attnAt >= 0) { attnAt = -1; ackVisible = ackHigh; }   // the DSP starts its own frame: the body's pending attention joins it
            if (frameDebug) KxDevices.log.printf("LINK step=%d DSP REQ=%d%n", KxBoot.step, req ? 1 : 0);
            body.io.setInput(3, 1, req);            // P03.1, INT9
            // The DSP's per-byte waits time out within ~100 DSP instructions (1037C106/C0C0/C07A), far less than the
            // body needs at lock-step speed: let the body run ahead until it answers (clocks the byte / moves ACK).
            // REQ rise: until the byte is clocked and ACK is low; REQ fall inside a frame: until ACK is high again.
            if (burst > 0 && (req || !frameOut.isEmpty())) {
                long b0 = bytes;
                int i = 0;
                if (req) while (i++ < burst && !(bytes != b0 && !ackHigh)) body.tickOnce();
                else while (i++ < burst && !ackHigh && !frameOut.isEmpty()) body.tickOnce();
                burstCycles += i;
                if (i >= burst) burstTimeouts++;
            }
        }
    }

    final long attnDelay = Long.getLong("bodyAttnDelay", !"false".equals(System.getProperty("bodyRelLines")) ? 30000 : 0);
    long attnAt = -1; boolean ackVisible;
    void attnTick() {
        if (attnAt >= 0 && KxBoot.step >= attnAt) {
            attnAt = -1;
            if (ackHigh) { ackVisible = true; if (int2All) ic.setExternalInterruptChannelValue(2, 1); else { ic.setExternalInterruptChannelValue(2, 0); ic.setExternalInterruptChannelValue(2, 1); } }
        }
    }
    final Map<Integer, Integer> txPatch;
    { String t = System.getProperty("bodyTxPatch"); txPatch = t == null ? null : new HashMap<>();
      if (t != null) for (String x : t.split(",")) { String[] a = x.split("[:=]"); int c = Integer.parseInt(a[0], 16); int i = a[1].equals("*") ? 0xFF : Integer.parseInt(a[1]); txPatch.put(c << 8 | i, Integer.parseInt(a[2], 16)); } }
    final long txPatchFrom = Long.getLong("bodyTxPatchFrom", 0), txPatchTo = Long.getLong("bodyTxPatchTo", Long.MAX_VALUE);
    final int burst = Integer.getInteger("bodyBurst", 200000);   // max body cycles run ahead per DSP REQ edge (0 = pure lock-step)
    long events, burstCycles, burstTimeouts;
    void setAckLine(boolean high) {
        ackHigh = high; events++;
        if (frameDebug) KxDevices.log.printf("LINK step=%d body ACK=%d%n", KxBoot.step, high ? 1 : 0);
        // INT2: by default only the attention edge (P04.1 rising between frames, DSP REQ low) reaches the DSP, as in the
        // scripted model; default: every per-byte edge passes (the DSP steps its byte engine on them; -DbodyInt2=attention breaks the link).
        if (ic == null) return;
        // -DbodyAttnDelay=N (default 30000 with the release lines): a CPU-initiated frame's attention edge (P04.1 rising
        // between frames) reaches the DSP N steps late, unless the DSP starts a frame of its own first. [G] Without it the
        // body's State frame after the readout collides with the DSP's 03 frame (DSP "CPUCOM ERROR Out Cmd:03") and the
        // DSP never saves the picture.
        if (attnDelay > 0 && high && frameOut.isEmpty() && (pdr & 0x40) == 0 && linkUp) { attnAt = KxBoot.step + attnDelay; ackVisible = false; return; }
        attnAt = -1; ackVisible = high;
        if (int2All) ic.setExternalInterruptChannelValue(2, high ? 1 : 0);
        else if (high && frameOut.isEmpty() && (pdr & 0x40) == 0) { ic.setExternalInterruptChannelValue(2, 0); ic.setExternalInterruptChannelValue(2, 1); }
    }

    /** [G] DSP answer on P03.3 to the body's P04.3: low while P04.3 is high, once the DSP runs its CPUCOM driver. */
    boolean lastP043;
    void p043() {
        boolean p043 = body.io.out(4, 3);
        if (p043 != lastP043) {
            lastP043 = p043; KxDevices.log.printf("LINK step=%d body P04.3 = %d (body step %d)%n", KxBoot.step, p043 ? 1 : 0, body.steps);
            if (int0FromP043 && dspTouched) setExt(0, p043 ? 1 : 0);
            // P04.3 in a release: rise = mirror up (DSP INT0 edge), fall = exposure start, rise = readout start, fall = done
            if (linkUp && shutterModel) {
                if (p043 && relPhase == 0) relPhase = 1;
                else if (!p043 && relPhase == 1) { relPhase = 2; shutterAt = KxBoot.step + shutterTime(); }
                else if (p043 && relPhase == 2) relPhase = 3;
                else if (!p043) relPhase = 0;
            }
        }
        if (!p033FromDsp) body.io.setInput(3, 3, !(dspTouched && p043));
        else dspLines();
    }

    // ---- release lines (agent "body", 2026-11-06) ---------------------------------------------
    // -DbodyRelLines=true (default with -DbodyCpu=emulated): [G] wiring of the release handshake
    //   DSP 0x5A7.7 (out, "ready", low after SW-R)   -> body P03.3 (in, INT11); the body raises P04.3 and waits for it
    //   DSP 0x5A7.4 (out, high while the DSP boots)  -> body P08.7 (in); the body refuses to release while it is high
    //   body P04.3 (out, release request / exposure) -> DSP INT0 and 0x5A7.0 (pin object 0x80653BE4)
    // Before the DSP drives 0x5A7 (DDR 0x5C7) the lines read their pull-ups; during the power-up handshake (P04.3 raised
    // before the DSP's CPUCOM task runs) P03.3 keeps the old NOT P04.3 answer.
    final boolean relLines = !"false".equals(System.getProperty("bodyRelLines"));
    final boolean p033FromDsp = relLines, int0FromP043 = relLines;
    final String p087Src = System.getProperty("bodyP087", relLines ? "dsp7" : ""), p033Src = System.getProperty("bodyP033", "dsp4");
    boolean linkUp;   // first CPUCOM byte seen: the DSP's CPUCOM task is up
    void dspLines() {
        int ddr = dspTouched ? 0xF0 : 0;                 // the DSP sets DDR 0x5C7 = F0 right after its first 0x5A7 write
        boolean d7 = (ddr & 0x80) == 0 || (pdr & 0x80) != 0, d4 = (ddr & 0x10) != 0 && (pdr & 0x10) != 0, d5 = (ddr & 0x20) != 0 && (pdr & 0x20) != 0;
        boolean[] d = {d4, d5, d7};
        int i3 = "dsp7".equals(p033Src) ? 2 : "dsp5".equals(p033Src) ? 1 : 0;
        if (p033FromDsp) body.io.setInput(3, 3, linkUp ? d[i3] : !(dspTouched && body.io.out(4, 3)));
        if (p087Src.startsWith("dsp")) body.io.setInput(8, 7, p087Src.equals("dsp4") ? d4 : p087Src.equals("dsp5") ? d5 : d7);
        else if (!p087Src.isEmpty()) body.io.setInput(8, 7, !p087Src.equals("0"));
    }

    // ---- one clocked byte (body is the CSIO master) -------------------------------------------
    int clocked(int tx) {
        int out = sio.lastTx[port];                       // DSP's byte (loaded before it raised REQ)
        long now = KxBoot.step;
        if (!frameOut.isEmpty() && now - lastByteDsp > Long.getLong("bodyFrameGap", 3_000_000)) {
            KxDevices.log.printf("CPUCOM partial frame dropped (%d bytes, gap %d)%n", frameOut.size(), now - lastByteDsp);
            endFrame();
        }
        lastByteDsp = now; lastActivity = now; bytes++; events++;
        if (!linkUp) { linkUp = true; dspLines(); }
        if (txPatch != null && !frameIn.isEmpty() && now >= txPatchFrom && now < txPatchTo) {   // window: -DbodyTxPatchFrom/-DbodyTxPatchTo (DSP steps, agent interval)          // -DbodyTxPatch=CMD:IDX=VAL,.. (debug: overwrite body TX data bytes; IDX 0 = first data byte)
            int cmd = frameIn.get(0), idx = frameIn.size() - 2;
            Integer pv = txPatch.get(cmd << 8 | idx & 0xFF);
            if (idx >= 0 && pv != null) tx = pv; else if (idx >= 0 && txPatch.containsKey(cmd << 8 | 0xFF)) tx = txPatch.get(cmd << 8 | 0xFF);
        }
        frameOut.add(out); frameIn.add(tx);
        sio.receive(port, tx);
        if (frameOut.size() >= 2 && frameOut.size() >= 2 + Math.max(frameOut.get(1), frameIn.get(1))) endFrame();
        return out;
    }

    // ---- scripted-body API, used by KxInput / KxBoot ------------------------------------------
    @Override void loadMessages(java.io.File f) {
        KxDevices.log.println("CPUCOM emulated body CPU: -DcpuMsgs script " + f + " not used");
    }
    // [G] Focal-plane shutter: the curtains run after the body drops P04.3 (mirror up, exposure start); the second curtain
    // closes the exposure time later and its switch pulls DSP INT3 (falling edge). Exposure time from the body's own
    // Tvd (43 byte 0 = 0x34527; TVD = 8*Tv + 0x44, notes/kx-map-ae.md: 0x7C = 1/125 s): t = 2^-((Tvd-0x44)/8) s,
    // at -DbodyStepsPerSec (67M) DSP steps per second, at least 1M.
    final boolean shutterModel = relLines && !"false".equals(System.getProperty("bodyShutter"));
    long shutterAt = -1;
    int relPhase;
    long shutterTime() {
        int tvd = body.mem.loadUnsigned8(0x34527, null);
        double t = Math.pow(2, -(tvd - 0x44) / 8.0);
        long st = Math.max(1_000_000L, Math.round(Double.parseDouble(System.getProperty("bodyStepsPerSec", "67e6")) * t));
        KxDevices.log.printf("LINK step=%d shutter open: Tvd %02X (%.5f s) -> second curtain in %d steps%n", KxBoot.step, tvd, t, st);
        return st;
    }
    @Override void tick() {
        attnTick();
        if (shutterAt >= 0 && KxBoot.step >= shutterAt) {
            shutterAt = -1;
            KxDevices.log.printf("LINK step=%d second curtain closed: DSP INT3 pulse%n", KxBoot.step);
            setExt(3, 0); setExt(3, 1); setExt(3, 0);
        }
        // KxInput queues 41 frames (and 42 / raw messages): apply 41s to the body's switches, drop the rest.
        int[] m;
        while ((m = queue.poll()) != null) {
            if (m.length == 11 && m[0] == 0x41) body.io.applySwitches(Arrays.copyOfRange(m, 1, 11));
            else KxDevices.log.printf("CPUCOM emulated body: message %02X from the input layer not sent (the real body builds its own)%n", m[0]);
        }
    }
    @Override int respond(int i, int out) { return 0; }
}
