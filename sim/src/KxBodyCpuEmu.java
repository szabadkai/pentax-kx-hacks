import com.nikonhacker.disassembly.CPUState;
import com.nikonhacker.disassembly.OutputOption;
import com.nikonhacker.disassembly.fr.FrCPUState;
import com.nikonhacker.emu.KxFastEmu;
import com.nikonhacker.emu.MasterClock;
import com.nikonhacker.emu.Platform;
import com.nikonhacker.emu.memory.DebuggableMemory;
import com.nikonhacker.emu.memory.Memory;
import com.nikonhacker.emu.peripherials.interruptController.fr.FrInterruptController;
import com.nikonhacker.emu.trigger.BreakTrigger;
import com.nikonhacker.emu.trigger.condition.BreakCondition;

import java.io.*;
import java.util.*;

/**
 * The real K-x body-CPU firmware (fw/kx103_bodycpu.bin, Fujitsu MB91F647-class FR, flash 0x80000-0xFFFFF,
 * reset 0x8CFDC, TBR 0xFFC00) on a second FR core, next to the DSP.
 *
 * Own Platform / FrCPUState / DebuggableMemory / FrInterruptController; the peripherals are KxBodyIo.
 * It is stepped in lock-step from the DSP's watcher (KxBoot.Watcher): every DSP instruction adds
 * -DbodyCpuRatio (default 0.64: about 43 M body cycles per emulated second against 67 M DSP instructions) body clock cycles, so both sides share the simulator's one instruction clock.
 * All body-CPU time is in body cycles (its delays are calibrated busy loops; its timers tick from the same count).
 *
 *   standalone:   java KxBodyCpuEmu ~/pentax-kx-hacks/fw/kx103_bodycpu.bin MSTEPS     (no DSP; logs where it waits)
 *   with the DSP: KxBoot -DbodyCpu=emulated [-DbodyFw=PATH]                  (KxBodyLink replaces KxDevices.BodyCpu)
 */
public class KxBodyCpuEmu implements KxState.Saveable {
    static final int FLASH = 0x80000, RESET_PC = 0x8CFDC;
    static final boolean ON = "emulated".equals(System.getProperty("bodyCpu"));
    static KxBodyCpuEmu inst;
    static PrintStream log = System.out;

    final MasterClock dummyClock = new MasterClock();
    final Platform platform = new Platform(dummyClock);
    final FrCPUState cpu = new FrCPUState(RESET_PC);
    final DebuggableMemory mem = new DebuggableMemory(false);
    final FrInterruptController ic = new FrInterruptController(platform);
    final KxFastEmu emu;
    final KxBodyIo io;
    long steps;                  // body instructions executed
    long cycles;                 // body clock ticks given (onClockTick calls)
    double ratio = Double.parseDouble(System.getProperty("bodyCpuRatio", "0.64"));
    double acc;
    boolean stopped; String stopReason;

    // profile / stall detection
    final int[] histFlash = new int[0x80000 >>> 5];   // 32-byte blocks of the flash
    int histOther;                                     // RAM code (0x3E000) and anything else
    static final int WINDOW = 1 << 20;
    int lastHot, stuck;
    final boolean verbose = !"false".equals(System.getProperty("bodyLog"));

    KxBodyCpuEmu(File fw) throws IOException {
        mem.loadFile(fw, FLASH, false);
        adjustData();
        mem.map(0x30000, 0x10000, true, true, true);
        platform.setCpuState(cpu);
        platform.setMemory(mem);
        platform.setInterruptController(ic);
        io = new KxBodyIo(this);
        mem.addActivityListener(io);
        String w = System.getProperty("bodyWatch");          // -DbodyWatch=ADDR:LEN[,..] (hex addr, decimal len)
        if (w != null) mem.addActivityListener(new BodyWatch(w));
        String fo = System.getProperty("bodyForce");         // -DbodyForce=ADDR=HEXBYTES[@DSPSTEP],.. (autoiso: e.g. metered Bv 0x34780)
        if (fo != null && !fo.isEmpty()) mem.addActivityListener(new BodyForce(fo));
        emu = new KxFastEmu(platform, new Watcher());
        emu.setContext(mem, cpu, ic);
        emu.setOutputOptions(EnumSet.noneOf(OutputOption.class));
        emu.clearBreakConditions();
    }

    /**
     * Per-unit adjustment block 0xFB000-0xFB1FF (24 records, index 0xE6FB8, read through 0xC9020/0xD4930) is erased
     * (all FF) in the firmware image: on a camera it holds the factory calibration. [C] With FF, record 0x11 byte 4
     * makes 0xBD5F0 return 1 and the release state machine (0xBE16A -> 0xBD816) loops in metering for ever.
     * -DbodyAdj=FILE loads up to 0x200 bytes there; -DbodyAdjFill=XX fills it (default FF = keep the image; 00 breaks the
     * AE read-out timing of record 5: a negative-length clear in 0xBF0A6 wipes RAM).
     */
    void adjustData() {
        String f = System.getProperty("bodyAdj");
        int fill = Integer.parseInt(System.getProperty("bodyAdjFill", "FF"), 16);
        byte[] d = new byte[0x200];
        Arrays.fill(d, (byte) fill);
        if (f != null) try { byte[] x = java.nio.file.Files.readAllBytes(new File(f).toPath()); System.arraycopy(x, 0, d, 0, Math.min(x.length, d.length)); }
                       catch (IOException e) { log.println("BODY -DbodyAdj: " + e); }
        if (f != null || fill != 0xFF) {
            for (int i = 0; i < d.length; i++) mem.store8(0xFB000 + i, d[i] & 0xFF, null);
            log.printf("BODY adjustment block 0xFB000: %s%n", f != null ? f : String.format("filled with %02X", fill));
        }
        // -DbodyAdjPatch=ADDR=VAL,..: single bytes. Default FB154=00: record 0x11 byte 4 (read by 0xBD5F0) [G meaning]
        String pt = System.getProperty("bodyAdjPatch", "FB154=00");
        if (!pt.isEmpty()) for (String x : pt.split(",")) {
            String[] t = x.split("=");
            mem.store8(Integer.parseInt(t[0].trim(), 16), Integer.parseInt(t[1].trim(), 16), null);
            log.printf("BODY adjustment byte %s = %s%n", t[0].trim(), t[1].trim());
        }
    }

    class Watcher implements BreakCondition {
        public BreakTrigger getBreakTrigger() { return null; }
        public boolean matches(CPUState s, Memory m) {
            steps++;
            int pc = cpu.pc;
            int hi = (pc - FLASH) >>> 5;
            if (hi < histFlash.length) histFlash[hi]++; else histOther++;
            if (probes != null && probes.containsKey(pc)) probe(pc);
            if (cov != null) coverage(pc);
            if (steps >= traceFrom && steps < traceTo) {
                if (!tracing) { tracing = true; }
                log.printf("BT %d %05X r0=%X r1=%X r4=%X r5=%X r8=%X r9=%X r10=%X r11=%X r12=%X r13=%X%n", steps, pc, cpu.getReg(0), cpu.getReg(1), cpu.getReg(4), cpu.getReg(5), cpu.getReg(8), cpu.getReg(9), cpu.getReg(10), cpu.getReg(11), cpu.getReg(12), cpu.getReg(13));
            } else tracing = false;
            if ((steps & 0xFF) == 0) io.tick(steps);
            if ((steps & (WINDOW - 1)) == 0) window();
            return false;
        }
    }

    /** -DbodyCov=DSPSTEP: log each newly executed body code run (first execution of a PC whose predecessor was old) after that DSP step. */
    final BitSet cov = System.getProperty("bodyCov") == null ? null : new BitSet(0x80000);
    final long covFrom = Long.getLong("bodyCov", 0); int covPrev; boolean covPrevNew; int covLines;
    void coverage(int pc) {
        int i = pc - FLASH;
        if (i < 0 || i >= 0x80000) return;
        boolean isNew = !cov.get(i);
        if (isNew) {
            cov.set(i);
            if (!covPrevNew && KxBoot.step >= covFrom && covLines++ < Integer.getInteger("bodyCovMax", 4000))
                log.printf("BCOV dsp=%d body=%d pc=%05X from=%05X rp=%05X%n", KxBoot.step, steps, pc, covPrev, cpu.getReg(FrCPUState.RP));
        }
        covPrevNew = isNew; covPrev = pc;
    }

    /** -DbodyTraceFrom/-DbodyTraceTo (body instruction counts): instruction trace; I/O accesses are logged inside the window too. */
    final long traceFrom = Long.getLong("bodyTraceFrom", Long.MAX_VALUE), traceTo = Long.getLong("bodyTraceTo", Long.MAX_VALUE);
    boolean tracing;

    final Map<Integer, Integer> probes;
    { String p = System.getProperty("bodyProbe"); probes = p == null ? null : new HashMap<>(); if (p != null) for (String x : p.split(",")) probes.put(Integer.parseInt(x, 16), 0); }
    final int probeMax = Integer.getInteger("bodyProbeMax", 20);
    void probe(int pc) {
        int n = probes.merge(pc, 1, Integer::sum);
        if (n <= probeMax) log.printf("BPROBE %05X #%d step=%d dsp=%d r4=%08X r5=%08X r6=%08X r10=%X r11=%X rp=%05X sp=%05X %s%n", pc, n, steps, KxBoot.step,
                cpu.getReg(4), cpu.getReg(5), cpu.getReg(6), cpu.getReg(10), cpu.getReg(11), cpu.getReg(FrCPUState.RP), cpu.getReg(15), Boolean.getBoolean("bodyProbeBt") ? backtrace(6) : "");
    }

    void window() {
        int best = 0, hot = 0;
        for (int i = 0; i < histFlash.length; i++) if (histFlash[i] > best) { best = histFlash[i]; hot = FLASH + (i << 5); }
        if (histOther > best) { best = histOther; hot = 0x3E000; }
        int share = (int) (best * 100L / WINDOW);
        if (hot == lastHot && share > 70) stuck++; else stuck = 0;
        boolean every = (steps >> 20) % (KxBodyCpuEmu.ON ? Integer.getInteger("bodyLogEvery", 32) : 1) == 0;
        if (verbose && (stuck == 4 || (stuck & 63) == 0 && every || stuck == 0 && every))
            log.printf("BODY %5dM pc=%05X hot=%05X (%d%%) ILM=%d I=%d mode=%02X state=%s%s%n", steps >> 20, cpu.pc, hot, share, cpu.getILM(), cpu.getPS() >> 4 & 1,
                    mem.loadUnsigned8(0x34020, null), io.stateCode(), stuck >= 4 ? "  (waiting)" : "");
        if (verbose && Boolean.getBoolean("bodyBt")) log.println("BODY   bt: " + backtrace(12));
        lastHot = hot;
        Arrays.fill(histFlash, 0); histOther = 0;
    }

    /** Heuristic backtrace: RP, then code addresses found on the stack. */
    String backtrace(int n) {
        StringBuilder sb = new StringBuilder(String.format("rp=%05X", cpu.getReg(FrCPUState.RP)));
        int sp = cpu.getReg(15);
        for (int k = 0, f = 0; k < 128 && f < n && sp + 4 * k < 0x40000; k++) {
            int w = mem.load32(sp + 4 * k, null);
            if (w >= 0x80080 && w < 0xFC000 && (w & 1) == 0) { sb.append(String.format(" %05X", w)); f++; }
        }
        return sb.toString();
    }

    /** Lock-step hook: called once per DSP instruction. */
    // map-ae hack: -DbodyPoke=DSPSTEP:ADDR=VAL[;DSPSTEP:ADDR=VAL..] (hex ADDR/VAL, DSPSTEP decimal or with M) stores a byte in body memory
    // once the DSP instruction count reaches DSPSTEP. Simulates a DSP->body 1F sub-command (store only, no recompute call).
    final long[][] pokes = parsePokes(System.getProperty("bodyPoke"));
    int pokeNext;
    static long[][] parsePokes(String s) {
        if (s == null || s.isEmpty()) return new long[0][];
        String[] a = s.split(";"); long[][] r = new long[a.length][];
        for (int i = 0; i < a.length; i++) {
            String[] t = a[i].split("[:=]"); String st = t[0].trim().toUpperCase();
            long step = st.endsWith("M") ? Long.parseLong(st.substring(0, st.length() - 1)) * 1000000L : Long.parseLong(st);
            r[i] = new long[]{step, Long.parseLong(t[1].trim(), 16), Long.parseLong(t[2].trim(), 16)};
        }
        java.util.Arrays.sort(r, (x, y) -> Long.compare(x[0], y[0]));
        return r;
    }
    final void doPokes() {
        while (pokeNext < pokes.length && KxBoot.step >= pokes[pokeNext][0]) {
            long[] p = pokes[pokeNext++];
            log.printf("BODY poke dsp=%d body=%d %05X = %02X (was %02X)%n", KxBoot.step, steps, p[1], p[2], mem.loadUnsigned8((int) p[1], null));
            mem.store8((int) p[1], (int) p[2], null);
        }
    }

    final void dspStep() {
        if (pokeNext < pokes.length) doPokes();
        acc += ratio;
        while (acc >= 1) { acc -= 1; tickOnce(); }
    }

    final void tickOnce() {
        if (stopped) return;
        cycles++;
        try {
            emu.onClockTick();
        } catch (Exception e) {
            stopped = true; stopReason = String.valueOf(e);
            log.printf("BODY stopped at pc=%05X after %d instructions: %s%n", cpu.pc, steps, e);
        }
    }

    class BodyWatch implements com.nikonhacker.emu.memory.listener.MemoryActivityListener {
        final List<long[]> r = new ArrayList<>(); int lines;
        BodyWatch(String spec) { for (String x : spec.split(",")) { String[] t = x.split(":"); long a = Long.parseLong(t[0], 16); r.add(new long[]{a, a + Long.parseLong(t[1])}); } }
        public boolean matches(int a) { for (long[] x : r) if (a >= x[0] && a < x[1]) return true; return false; }
        public boolean isReadOnly() { return true; }
        void l(String k, int a, int v) { if (lines++ < 3000) log.printf("BWATCH %d pc=%05X %s %05X = %X%n", steps, cpu.pc, k, a, v); }
        public Byte onLoadData8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) { if (!Boolean.getBoolean("bodyWatchW")) l("R8", a, v & 0xFF); return null; }
        public Integer onLoadData16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { if (!Boolean.getBoolean("bodyWatchW")) l("R16", a, v); return null; }
        public Integer onLoadData32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { if (!Boolean.getBoolean("bodyWatchW")) l("R32", a, v); return null; }
        public void onLoadInstruction8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onStore8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) { l("W8", a, v & 0xFF); }
        public void onStore16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { l("W16", a, v & 0xFFFF); }
        public void onStore32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { l("W32", a, v); }
    }

    /**
     * autoiso: -DbodyForce=ADDR=HEXBYTES[@DSPSTEP][,..] makes body data loads of ADDR..ADDR+n-1 return HEXBYTES (from DSP step
     * DSPSTEP on, "M" suffix = millions; a later entry for the same ADDR replaces an earlier one once its step is reached).
     * Stores are not affected, so the firmware's own value comes back when no entry is active. Used to set the metered
     * brightness (0x34780, s16) that the AE sensor model cannot produce.
     */
    class BodyForce implements com.nikonhacker.emu.memory.listener.MemoryActivityListener {
        final List<Object[]> e = new ArrayList<>();   // {addr Integer, bytes byte[], step Long}
        int lo = Integer.MAX_VALUE, hi = 0; final Map<Integer, Integer> lastLogged = new HashMap<>();
        BodyForce(String spec) {
            for (String x : spec.split(",")) {
                String[] t = x.trim().split("[=@]");
                int a = Integer.parseInt(t[0], 16);
                byte[] v = new byte[t[1].length() / 2];
                for (int i = 0; i < v.length; i++) v[i] = (byte) Integer.parseInt(t[1].substring(2 * i, 2 * i + 2), 16);
                long st = 0;
                if (t.length > 2) { String q = t[2].toUpperCase(); st = q.endsWith("M") ? Long.parseLong(q.substring(0, q.length() - 1)) * 1000000L : Long.parseLong(q); }
                e.add(new Object[]{a, v, st}); lo = Math.min(lo, a); hi = Math.max(hi, a + v.length);
                log.printf("BODY force %05X = %s from dsp %d%n", a, t[1], st);
            }
        }
        /** Current forced byte at a, or -1. */
        int at(int a) {
            int r = -1; long best = -1; int idx = -1;
            for (int k = 0; k < e.size(); k++) {
                Object[] x = e.get(k); int b = (Integer) x[0]; byte[] v = (byte[]) x[1]; long st = (Long) x[2];
                if (a >= b && a < b + v.length && KxBoot.step >= st && st >= best) { best = st; r = v[a - b] & 0xFF; idx = k; }
            }
            if (idx >= 0 && !Integer.valueOf(idx).equals(lastLogged.get(a))) { lastLogged.put(a, idx); log.printf("BODY force active dsp=%d %05X -> %02X%n", KxBoot.step, a, r); }
            return r;
        }
        int ov(int a, int n, int v) {
            int r = 0; boolean any = false;
            for (int i = 0; i < n; i++) { int f = at(a + i); int orig = (v >>> (8 * (n - 1 - i))) & 0xFF; if (f >= 0) any = true; r = (r << 8) | (f >= 0 ? f : orig); }
            return any ? r : -1;
        }
        public boolean matches(int a) { return a + 3 >= lo && a < hi; }
        public boolean isReadOnly() { return true; }
        public Byte onLoadData8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) { int r = ov(a, 1, v & 0xFF); return r < 0 ? null : (byte) r; }
        public Integer onLoadData16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { int r = ov(a, 2, v & 0xFFFF); return r < 0 ? null : (int) (short) r; }
        public Integer onLoadData32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { int r = ov(a, 4, v); return r == -1 && at(a) < 0 && at(a+1) < 0 && at(a+2) < 0 && at(a+3) < 0 ? null : r; }
        public void onLoadInstruction8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onStore8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {}
        public void onStore16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onStore32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
    }

    // ---- save-state ------------------------------------------------------------------------------
    public void save(DataOutput o) throws IOException {
        o.writeLong(steps); o.writeLong(cycles); o.writeDouble(acc);
        KxState.saveCpu(cpu, o);
        KxState.saveEmu(emu, o);
        // interrupt controller: pending queue
        List<com.nikonhacker.emu.interrupt.InterruptRequest> q = ic.getInterruptRequestQueue();
        synchronized (q) {
            o.writeInt(q.size());
            for (com.nikonhacker.emu.interrupt.InterruptRequest r : q) {
                com.nikonhacker.emu.interrupt.fr.FrInterruptRequest fr = (com.nikonhacker.emu.interrupt.fr.FrInterruptRequest) r;
                o.writeInt(fr.getInterruptNumber()); o.writeBoolean(fr.isNMI()); o.writeInt(fr.getICR());
            }
        }
        // RAM 0x30000-0x3FFFF and the I/O page 0x0000-0xFFFF (register shadows)
        for (int page : new int[]{0x0000, 0x30000}) {
            byte[] p = mem.getPageForAddress(page);
            o.writeBoolean(p != null);
            if (p != null) o.write(p);
        }
        io.save(o);
    }
    public void load(DataInput in) throws IOException {
        steps = in.readLong(); cycles = in.readLong(); acc = in.readDouble();
        KxState.loadCpu(cpu, in);
        KxState.loadEmu(emu, in);
        List<com.nikonhacker.emu.interrupt.InterruptRequest> q = ic.getInterruptRequestQueue();
        synchronized (q) {
            q.clear();
            int n = in.readInt();
            for (int i = 0; i < n; i++) q.add(new com.nikonhacker.emu.interrupt.fr.FrInterruptRequest(in.readInt(), in.readBoolean(), in.readInt()));
        }
        for (int page : new int[]{0x0000, 0x30000}) {
            if (!in.readBoolean()) continue;
            if (mem.getPageForAddress(page) == null) mem.map(page, 0x10000, true, true, true);
            in.readFully(mem.getPageForAddress(page));
        }
        io.load(in);
    }

    /** Run the body alone (DSP held in reset) until it releases the DSP reset (P00.5), as on the real board. */
    void preRun() {
        long max = Math.round(Double.parseDouble(System.getProperty("bodyPreRunMax", "300")) * 1_000_000);
        long t0 = System.currentTimeMillis();
        while (!io.dspResetReleased && steps < max && !stopped) tickOnce();
        log.printf("BODY pre-run: %d instructions (%d ms) until %s; state %s%n", steps, System.currentTimeMillis() - t0,
                io.dspResetReleased ? "DSP reset release" : "limit (DSP never released, starting it anyway)", io.stateCode());
    }

    void report() {
        log.printf("%nBODY CPU: %d instructions, %d cycles, pc=%05X, state %s, mode bits %02X%s%n", steps, cycles, cpu.pc, io.stateCode(),
                mem.loadUnsigned8(0x34020, null), stopped ? ", stopped: " + stopReason : "");
        log.println("BODY   bt: " + backtrace(10));
        StringBuilder x = new StringBuilder("BODY ext-int");
        for (int k = 0; k < 4; k++) x.append(String.format("  bank%d EIRR=%02X ENIR=%02X ELVR=%04X", k, io.eirr[k], io.raw8(KxBodyIo.EXT_BASE[k] + 1), io.raw16(KxBodyIo.EXT_BASE[k] + 2)));
        log.println(x);
        log.printf("BODY sub-IC cache 0x34000: %02X %02X %02X %02X %02X  (model regs %02X %02X %02X %02X %02X)%n",
                mem.loadUnsigned8(0x34000, null), mem.loadUnsigned8(0x34001, null), mem.loadUnsigned8(0x34002, null), mem.loadUnsigned8(0x34003, null), mem.loadUnsigned8(0x34004, null),
                io.subIc[0], io.subIc[1], io.subIc[2], io.subIc[3], io.subIc[4]);
        if (Boolean.getBoolean("bodyReport")) io.report();
        else { for (int ch = 0; ch < 12; ch++) io.flushSio(ch); log.println("BODY serial bytes per channel: " + Arrays.toString(io.sioCount)); }
    }

    // ---- set-up from KxBoot ----------------------------------------------------------------------
    /** Body firmware path: -DbodyFw, else ~/pentax-kx-hacks/fw/kx103_bodycpu.bin, else kx103_bodycpu.bin in the working directory. */
    static File firmware() {
        String p = System.getProperty("bodyFw");
        if (p != null) return new File(p);
        File f = new File(System.getProperty("user.home"), "xpan/fw/kx103_bodycpu.bin");
        return f.exists() ? f : new File("kx103_bodycpu.bin");
    }

    // ---- standalone ------------------------------------------------------------------------------
    public static void main(String[] a) throws Exception {
        KxBodyCpuEmu b = new KxBodyCpuEmu(new File(a[0]));
        long max = Math.round(Double.parseDouble(a.length > 1 ? a[1] : "20") * 1_000_000);
        long t0 = System.currentTimeMillis();
        while (b.steps < max && !b.stopped) b.tickOnce();
        long ms = System.currentTimeMillis() - t0;
        System.out.printf("BODY done: %d instructions, %d cycles in %.1f s (%.1f MIPS), pc=%05X%n", b.steps, b.cycles, ms / 1000.0, b.steps / 1000.0 / Math.max(1, ms), b.cpu.pc);
        System.out.println(b.cpu);
        b.io.report();
    }
}
