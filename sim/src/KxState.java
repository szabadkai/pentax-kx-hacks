import com.nikonhacker.disassembly.StatementContext;
import com.nikonhacker.disassembly.fr.FrCPUState;
import com.nikonhacker.emu.Clockable;
import com.nikonhacker.emu.Emulator;
import com.nikonhacker.emu.KxClock;
import com.nikonhacker.emu.KxFastEmu;
import com.nikonhacker.emu.MasterClock;
import com.nikonhacker.emu.Platform;
import com.nikonhacker.emu.interrupt.InterruptRequest;
import com.nikonhacker.emu.interrupt.fr.FrInterruptRequest;
import com.nikonhacker.emu.memory.DebuggableMemory;
import com.nikonhacker.emu.memory.listener.MemoryActivityListener;
import com.nikonhacker.emu.peripherials.interruptController.fr.FrInterruptController;

import java.io.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Save-states for the K-x simulator.
 *
 *   -DsaveState=FILE -DsaveAt=STEP   write a snapshot after instruction STEP (and the rest of its clock step)
 *   -DloadState=FILE                 resume from a snapshot; MSTEPS then counts from the snapshot's step
 *   -DloadMsgs=FILE                  after loading, add body-CPU messages from FILE (same syntax as cpu-msgs.txt;
 *                                    "at STEP:" lines are absolute steps). The -DcpuMsgs script of the loading
 *                                    run is replaced by the snapshot's body-CPU state.
 *   -DloadStateKeepRom=true          keep the ROM pages (0x10000000..0x109FFFFF) of the firmware file given on
 *                                    the command line instead of the snapshot's (patched code after a stock boot)
 *
 * What a snapshot holds: every mapped memory page (RAM, ROM, I/O shadow pages; aliased SDRAM pages once),
 * the CPU (registers, PC, PS = CCR/SCR/ILM, TBR, RP, SSP/USP, MDH/MDL), the emulator's statement context
 * (delay slot: nextPc / nextReturnAddress / delaySlotDone, remaining cycles of the current instruction,
 * total cycles), the interrupt controller (pending request queue, EIRR/ENIR/ELVR, external channel levels),
 * the MasterClock (registered clockables in order, their thresholds, the schedule and the position in it,
 * elapsed time), the Nikon peripherals (timers, clock generator, shared interrupt circuit, ports, serial,
 * JPEG, resizer, SD and image-transfer models: their fields, by reflection), the harness state in KxBoot
 * (step counter, stubs as changed by -Dkeys, profile window, I/O statistics) and every registered device.
 *
 * Registering a device (one line, after constructing it):
 *     KxState.register("eeprom", eeprom);
 * Memory activity listeners are registered automatically (name = class name + "#" + occurrence).
 * The device's instance fields are then saved by reflection: primitives, Strings, enums, arrays, collections
 * and maps of those, plain data objects (nested, in place), and references to other registered objects (by
 * name). Final primitive/String fields are treated as configuration and not restored. Streams, files and
 * lambdas are skipped (wiring made at set-up). If a device holds state the reflection can't capture (for
 * example a queue of lambdas), implement KxState.Saveable instead; a save that meets such state while it is
 * non-empty is postponed to a later step and says so.
 */
public class KxState {

    /** Custom state for a device whose fields the reflective codec can't capture. */
    public interface Saveable {
        void save(DataOutput out) throws IOException;
        void load(DataInput in) throws IOException;
    }

    static final Map<String, Object> roots = new LinkedHashMap<>();
    static final IdentityHashMap<Object, String> rootNames = new IdentityHashMap<>();

    /** Add an object to the snapshot under a stable name. */
    public static void register(String name, Object o) {
        if (o == null) return;
        if (roots.containsKey(name)) throw new IllegalArgumentException("KxState: name already registered: " + name);
        if (rootNames.containsKey(o)) return;   // already registered under another name
        roots.put(name, o);
        rootNames.put(o, name);
    }

    static long saveAt = Long.getLong("saveAt", -1);
    static final boolean debug = Boolean.getBoolean("stateDebug");   // -DstateDebug=true: list the saved objects and sizes
    static final String saveFile = System.getProperty("saveState");
    static Emulator emulator;
    static Platform platform;
    static DebuggableMemory mem;
    static boolean deferredNoted;
    static long retryAt;

    // ---- set-up -------------------------------------------------------------------------------------
    static void registerDefaults(Platform p, DebuggableMemory m, KxDevices.FrI2c i2c, KxSd sd) throws Exception {
        platform = p; mem = m;
        register("platform", p);
        register("clock", p.getMasterClock());
        register("mem", m);
        register("cpu", p.getCpuState());
        register("ic", p.getInterruptController());
        register("clockgen", p.getClockGenerator());
        register("sharedIc", p.getSharedInterruptCircuit());
        reg("timer", p.getProgrammableTimers());
        reg("serial", p.getSerialInterfaces());
        reg("ioport", p.getIoPorts());
        reg("jpeg", p.getJpegCodec());
        reg("rc", p.getResolutionConverter());
        reg("sdc", p.getSdController());
        register("itc", p.getImageTransferCircuit());
        register("lcdc", p.getLcd());
        register("boot", new BootState());
        for (KxDevices.I2cSlave s : i2c.slaves) register("i2c:" + s.name(), s);
        register("sd", sd);
        // every memory activity listener, in registration order
        Field f = DebuggableMemory.class.getDeclaredField("activityListeners");
        f.setAccessible(true);
        Map<String, Integer> seen = new HashMap<>();
        for (Object l : new ArrayList<>((List<?>) f.get(m))) {
            String n = l.getClass().getName();
            int k = seen.merge(n, 1, Integer::sum) - 1;
            register(n + "#" + k, l);
        }
    }
    static void reg(String prefix, Object[] a) { if (a != null) for (int i = 0; i < a.length; i++) register(prefix + ":" + i, a[i]); }

    // ---- saving ------------------------------------------------------------------------------------------
    /** From the Watcher, at step == saveAt: save after this clock step. */
    static void requestSave() {
        if (saveFile == null) return;
        retryAt = 0;
        KxClock.hook = KxState::afterStep;
        KxClock.armed = true;
    }

    static class Deferred extends RuntimeException { Deferred(String m) { super(m, null, false, false); } }

    static void afterStep(KxClock c, int nextIndex) {
        if (KxBoot.step < retryAt) return;
        try {
            long t0 = System.currentTimeMillis();
            byte[] body = encodeRoots(c, nextIndex);            // throws Deferred if a device is mid-operation
            File f = new File(saveFile);
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(new FileOutputStream(f), 1 << 16) {{ def.setLevel(1); }}, 1 << 16))) {
                out.writeUTF("KXSTATE1");
                out.writeLong(KxBoot.step);
                out.write(body);
                saveMemory(out);
            }
            KxClock.armed = false;
            System.out.printf("STATE saved %s at step %d (%d ms, %d KB)%n", f, KxBoot.step, System.currentTimeMillis() - t0, f.length() >> 10);
        } catch (Deferred d) {
            if (!deferredNoted) System.out.printf("STATE save at step %d postponed: %s%n", KxBoot.step, d.getMessage());
            deferredNoted = true;
            retryAt = (KxBoot.step | 0xFFF) + 1;               // try again after the next device tick
        } catch (IOException e) {
            KxClock.armed = false;
            System.out.println("STATE save failed: " + e);
        }
    }

    static byte[] encodeRoots(KxClock c, int nextIndex) throws IOException {
        if (emulator != null && !roots.containsKey("emu")) register("emu", emulator);
        ByteArrayOutputStream bo = new ByteArrayOutputStream(1 << 20);
        DataOutputStream out = new DataOutputStream(bo);
        notCaptured.clear();
        out.writeInt(roots.size() - 1);   // mem is written last, separately
        for (Map.Entry<String, Object> e : roots.entrySet()) {
            if (e.getValue() == mem) continue;
            ByteArrayOutputStream b1 = new ByteArrayOutputStream();
            DataOutputStream o1 = new DataOutputStream(b1);
            saveRoot(e.getKey(), e.getValue(), o1, c, nextIndex);
            o1.flush();
            out.writeUTF(e.getKey());
            out.writeInt(b1.size());
            b1.writeTo(out);
            if (debug) System.out.printf("STATE   %-40s %8d bytes%n", e.getKey(), b1.size());
        }
        out.flush();
        if (!notCaptured.isEmpty() && notedOnce.addAll(notCaptured)) System.out.println("STATE not captured (wiring or transient): " + notCaptured);
        return bo.toByteArray();
    }

    static void saveRoot(String name, Object o, DataOutputStream out, KxClock c, int nextIndex) throws IOException {
        if (o instanceof Saveable) { ((Saveable) o).save(out); return; }
        if (o instanceof Platform) return;
        if (o instanceof MasterClock) { saveClock((MasterClock) o, out, nextIndex); return; }
        if (o instanceof FrCPUState) { saveCpu((FrCPUState) o, out); return; }
        if (o instanceof Emulator) { saveEmu((Emulator) o, out); return; }
        if (o instanceof FrInterruptController) {
            FrInterruptController ic = (FrInterruptController) o;
            List<InterruptRequest> q = ic.getInterruptRequestQueue();
            synchronized (q) {
                out.writeInt(q.size());
                for (InterruptRequest r : q) {
                    FrInterruptRequest fr = (FrInterruptRequest) r;
                    out.writeInt(fr.getInterruptNumber()); out.writeBoolean(fr.isNMI()); out.writeInt(fr.getICR());
                }
            }
            writeFields(o, out, name, Collections.singleton("interruptRequestQueue"));
            return;
        }
        writeFields(o, out, name, Collections.emptySet());
    }

    // ---- loading ---------------------------------------------------------------------------------------
    static void load(File f, KxClock c) throws Exception {
        if (emulator != null && !roots.containsKey("emu")) register("emu", emulator);
        long t0 = System.currentTimeMillis();
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(new FileInputStream(f), 1 << 16), 1 << 16))) {
            if (!"KXSTATE1".equals(in.readUTF())) throw new IOException("not a KxState file: " + f);
            long st = in.readLong();
            int n = in.readInt();
            Set<String> missing = new LinkedHashSet<>(roots.keySet());
            missing.remove("mem");
            for (int i = 0; i < n; i++) {
                String name = in.readUTF();
                byte[] b = new byte[in.readInt()];
                in.readFully(b);
                Object o = roots.get(name);
                missing.remove(name);
                if (o == null) { System.out.println("STATE: snapshot has '" + name + "', which this run doesn't have: skipped"); continue; }
                loadRoot(name, o, new DataInputStream(new ByteArrayInputStream(b)), c);
            }
            loadMemory(in);
            if (!missing.isEmpty()) System.out.println("STATE: not in the snapshot, left as set up: " + missing);
            KxBoot.step = st;
            KxBoot.stepPub = st;
        }
        // timed key events: those already applied before the snapshot are in the restored stub map
        long lastTick = KxBoot.step & ~0xFFFL;
        KxBoot.keyNext = 0;
        while (KxBoot.keyNext < KxBoot.keyEvents.size() && KxBoot.keyEvents.get(KxBoot.keyNext)[0] <= lastTick) KxBoot.keyNext++;
        String extra = System.getProperty("loadMsgs");
        if (extra != null) KxBoot.bodyCpu.loadMessages(new File(extra));
        System.out.printf("STATE loaded %s: step %d (%d ms)%n", f, KxBoot.step, System.currentTimeMillis() - t0);
        if (saveFile != null && saveAt <= KxBoot.step) System.out.println("STATE: -DsaveAt=" + saveAt + " is not after the loaded step: nothing will be saved");
    }

    static void loadRoot(String name, Object o, DataInputStream in, KxClock c) throws Exception {
        if (o instanceof Saveable) { ((Saveable) o).load(in); return; }
        if (o instanceof Platform) return;
        if (o instanceof MasterClock) { loadClock((MasterClock) o, in, c); return; }
        if (o instanceof FrCPUState) { loadCpu((FrCPUState) o, in); return; }
        if (o instanceof Emulator) { loadEmu((Emulator) o, in); return; }
        if (o instanceof FrInterruptController) {
            FrInterruptController ic = (FrInterruptController) o;
            List<InterruptRequest> q = ic.getInterruptRequestQueue();
            synchronized (q) {
                q.clear();
                int n = in.readInt();
                for (int i = 0; i < n; i++) q.add(new FrInterruptRequest(in.readInt(), in.readBoolean(), in.readInt()));
            }
            readFields(o, in, name);
            return;
        }
        readFields(o, in, name);
    }

    // ---- CPU ---------------------------------------------------------------------------------------------
    static void saveCpu(FrCPUState cpu, DataOutput out) throws IOException {
        out.writeInt(cpu.pc);
        out.writeInt(cpu.getPS());
        int n = cpu.getNumStdRegisters();
        Field rv = field(com.nikonhacker.disassembly.CPUState.class, "regValue");
        Object[] regs = (Object[]) get(rv, cpu);
        out.writeInt(regs.length);
        for (int i = 0; i < regs.length; i++) out.writeInt(regs[i] == null ? 0 : cpu.getReg(i));
    }
    static void loadCpu(FrCPUState cpu, DataInput in) throws IOException {
        int pc = in.readInt(), ps = in.readInt();
        Field rv = field(com.nikonhacker.disassembly.CPUState.class, "regValue");
        Object[] regs = (Object[]) get(rv, cpu);
        int n = in.readInt();
        int[] v = new int[n];
        for (int i = 0; i < n; i++) v[i] = in.readInt();
        for (int i = 0; i < Math.min(n, regs.length); i++) if (i != FrCPUState.SP && regs[i] != null) cpu.setReg(i, v[i]);
        cpu.setPS(ps, false);          // S selects whether R15 is SSP or USP (both restored above)
        cpu.pc = pc;
    }

    // ---- emulator: delay slot and cycle state --------------------------------------------------------
    static void saveEmu(Emulator e, DataOutput out) throws IOException {
        StatementContext c = KxFastEmu.contextOf(e);
        out.writeLong(e.getTotalCycles());
        out.writeInt(c.cycleIncrement);
        out.writeBoolean(c.delaySlotDone);
        writeNInt(out, c.nextPc); writeNInt(out, c.nextReturnAddress); writeNInt(out, c.nextReturnAddressTargetRegister);
        out.writeUTF(String.valueOf(c.getStoredDelaySlotType()));
    }
    static void loadEmu(Emulator e, DataInput in) throws IOException {
        StatementContext c = KxFastEmu.contextOf(e);
        KxFastEmu.setTotalCycles(e, in.readLong());
        c.cycleIncrement = in.readInt();
        c.delaySlotDone = in.readBoolean();
        c.nextPc = readNInt(in); c.nextReturnAddress = readNInt(in); c.nextReturnAddressTargetRegister = readNInt(in);
        String t = in.readUTF();
        if (!"null".equals(t)) c.setStoredDelaySlotType(com.nikonhacker.disassembly.Instruction.DelaySlotType.valueOf(t));
    }
    static void writeNInt(DataOutput o, Integer v) throws IOException { o.writeBoolean(v != null); if (v != null) o.writeInt(v); }
    static Integer readNInt(DataInput i) throws IOException { return i.readBoolean() ? i.readInt() : null; }

    // ---- MasterClock --------------------------------------------------------------------------------
    static String clockableName(Clockable k) {
        String n = rootNames.get(k);
        if (n == null) throw new IllegalStateException("clockable not registered with KxState: " + k);
        return n;
    }
    static void saveClock(MasterClock mc, DataOutput out, int nextIndex) throws IOException {
        KxClock.Schedule s = KxClock.capture(mc);
        out.writeInt(s.clockables.size());
        for (int i = 0; i < s.clockables.size(); i++) {
            out.writeUTF(clockableName(s.clockables.get(i)));
            for (int v : s.entryInts.get(i)) out.writeInt(v);
        }
        out.writeInt(s.steps.size());
        for (long[] r : s.steps) { out.writeInt(r.length); for (long v : r) out.writeLong(v); }
        out.writeBoolean(s.reschedule);
        out.writeLong(s.tickPs);
        out.writeLong(s.totalPs);
        out.writeInt(s.reschedule ? 0 : nextIndex);
    }
    static void loadClock(MasterClock mc, DataInput in, KxClock c) throws IOException {
        KxClock.Schedule s = new KxClock.Schedule();
        int n = in.readInt();
        for (int i = 0; i < n; i++) {
            String name = in.readUTF();
            Object k = roots.get(name);
            if (!(k instanceof Clockable)) throw new IOException("snapshot clockable '" + name + "' not found in this run");
            s.clockables.add((Clockable) k);
            int[] v = new int[6];
            for (int j = 0; j < 6; j++) v[j] = in.readInt();
            s.entryInts.add(v);
        }
        int ns = in.readInt();
        for (int i = 0; i < ns; i++) { long[] r = new long[in.readInt()]; for (int j = 0; j < r.length; j++) r[j] = in.readLong(); s.steps.add(r); }
        s.reschedule = in.readBoolean();
        s.tickPs = in.readLong();
        s.totalPs = in.readLong();
        KxClock.restore(mc, s);
        c.startIndex = in.readInt();
    }

    // ---- memory -----------------------------------------------------------------------------------------
    static byte[][][] tables() {
        try {
            Class<?> am = Class.forName("com.nikonhacker.emu.memory.AbstractMemory");
            byte[][][] t = new byte[3][][];
            String[] names = {"readableMemory", "writableMemory", "executableMemory"};
            for (int i = 0; i < 3; i++) { Field f = am.getDeclaredField(names[i]); f.setAccessible(true); t[i] = (byte[][]) f.get(mem); }
            return t;
        } catch (Exception e) { throw new RuntimeException(e); }
    }
    static void saveMemory(DataOutputStream out) throws IOException {
        byte[][][] t = tables();
        IdentityHashMap<byte[], Integer> first = new IdentityHashMap<>();
        int n = 0;
        for (int p = 0; p < 0x10000; p++) if (t[0][p] != null) n++;
        out.writeInt(n);
        for (int p = 0; p < 0x10000; p++) {
            byte[] pg = t[0][p];
            if (pg == null) continue;
            out.writeInt(p);
            out.writeBoolean(t[1][p] == pg && t[2][p] == pg);
            Integer q = first.get(pg);
            if (q != null) { out.writeByte(1); out.writeInt(q); continue; }
            first.put(pg, p);
            boolean zero = true;
            for (byte b : pg) if (b != 0) { zero = false; break; }
            if (zero) { out.writeByte(2); continue; }
            out.writeByte(0);
            out.write(pg);
        }
    }
    static void loadMemory(DataInputStream in) throws IOException {
        byte[][][] t = tables();
        boolean keepRom = Boolean.getBoolean("loadStateKeepRom");
        int n = in.readInt();
        byte[] scratch = new byte[0x10000];
        for (int i = 0; i < n; i++) {
            int p = in.readInt();
            boolean rwx = in.readBoolean();
            int kind = in.readByte();
            boolean rom = p >= (KxBoot.ROM_BASE >>> 16) && p < ((KxBoot.ROM_BASE + 0xA00000) >>> 16);
            if (keepRom && rom) { if (kind == 0) in.readFully(scratch); else if (kind == 1) in.readInt(); continue; }
            if (kind == 1) {   // alias of an earlier page
                int q = in.readInt();
                if (t[0][p] != t[0][q]) for (int k = 0; k < 3; k++) t[k][p] = t[k][q];
                continue;
            }
            byte[] pg = t[0][p];
            if (pg == null) {
                pg = new byte[0x10000];
                t[0][p] = pg;
                if (rwx) { t[1][p] = pg; t[2][p] = pg; }
            }
            if (kind == 0) in.readFully(pg); else Arrays.fill(pg, (byte) 0);
        }
    }

    // ---- KxBoot statics ------------------------------------------------------------------------------------
    static class BootState implements Saveable {
        public void save(DataOutput o) throws IOException {
            o.writeLong(KxBoot.step);
            o.writeInt(KxBoot.stuckWindows); o.writeInt(KxBoot.lastHot);
            writeIntMap(o, KxBoot.stubs.keySet(), KxBoot.stubs);
            // profile window in progress
            o.writeInt(KxBoot.histN);
            for (int k = 0; k < KxBoot.histN; k++) {
                int b = KxBoot.histOrder[k], i = (b - KxBoot.ROM_BASE) >>> 6;
                o.writeInt(b); o.writeInt(i < KxBoot.histRom.length ? KxBoot.histRom[i] : KxBoot.histOther.get(b));
            }
            o.writeInt(KxBoot.probes.size());
            for (Map.Entry<Integer, Integer> e : KxBoot.probes.entrySet()) { o.writeInt(e.getKey()); o.writeInt(e.getValue()); }
            // I/O statistics
            o.writeInt(KxBoot.regs.size());
            for (Map.Entry<Integer, KxBoot.Reg> e : KxBoot.regs.entrySet()) {
                KxBoot.Reg r = e.getValue();
                o.writeInt(e.getKey()); o.writeLong(r.r); o.writeLong(r.w); o.writeInt(r.firstPc); o.writeLong(r.firstStep); o.writeInt(r.lastVal); o.writeInt(r.width);
            }
            o.writeInt(KxBoot.firstSeen.size()); for (String s : KxBoot.firstSeen) o.writeUTF(s);
            o.writeLong(KxBoot.ioCount);
            for (int i = 0; i < 40; i++) { o.writeLong(KxBoot.ioStep[i]); o.writeInt(KxBoot.ioPc[i]); o.writeInt(KxBoot.ioAddr[i]); o.writeInt(KxBoot.ioVal[i]); o.writeInt(KxBoot.ioKind[i]); }
            synchronized (KxBoot.deviceWarnings) { o.writeInt(KxBoot.deviceWarnings.size()); for (String s : KxBoot.deviceWarnings) o.writeUTF(s); }
            o.writeInt(KxBoot.watchLines);
            o.writeInt(KxBoot.ramPages.size());
            for (Map.Entry<Integer, long[]> e : KxBoot.ramPages.entrySet()) { o.writeInt(e.getKey()); for (long v : e.getValue()) o.writeLong(v); }
        }
        public void load(DataInput in) throws IOException {
            KxBoot.step = in.readLong();
            KxBoot.stuckWindows = in.readInt(); KxBoot.lastHot = in.readInt();
            Map<Integer, int[]> stubs = new HashMap<>();
            int n = in.readInt();
            for (int i = 0; i < n; i++) { int a = in.readInt(); stubs.put(a, new int[]{in.readInt(), in.readInt()}); }
            for (Map.Entry<Integer, int[]> e : KxBoot.stubs.entrySet()) {
                int[] s = stubs.get(e.getKey());
                if (s == null || s[0] != e.getValue()[0] || s[1] != e.getValue()[1])
                    System.out.printf("STATE: stub %08X differs from this run's stub file; the snapshot's value is used%n", e.getKey());
            }
            KxBoot.stubs.clear(); KxBoot.stubs.putAll(stubs);
            KxBoot.histReset();
            n = in.readInt();
            for (int k = 0; k < n; k++) {
                int b = in.readInt(), c = in.readInt(), i = (b - KxBoot.ROM_BASE) >>> 6;
                KxBoot.histFirst(b);
                if (i < KxBoot.histRom.length) KxBoot.histRom[i] = c; else KxBoot.histOther.put(b, c);
            }
            n = in.readInt();
            for (int i = 0; i < n; i++) { int pc = in.readInt(), c = in.readInt(); if (KxBoot.probes.containsKey(pc)) KxBoot.probes.put(pc, c); }
            KxBoot.regs.clear();
            n = in.readInt();
            for (int i = 0; i < n; i++) {
                int a = in.readInt(); KxBoot.Reg r = new KxBoot.Reg();
                r.r = in.readLong(); r.w = in.readLong(); r.firstPc = in.readInt(); r.firstStep = in.readLong(); r.lastVal = in.readInt(); r.width = in.readInt();
                KxBoot.regs.put(a, r);
            }
            KxBoot.firstSeen.clear(); n = in.readInt(); for (int i = 0; i < n; i++) KxBoot.firstSeen.add(in.readUTF());
            KxBoot.ioCount = in.readLong();
            for (int i = 0; i < 40; i++) { KxBoot.ioStep[i] = in.readLong(); KxBoot.ioPc[i] = in.readInt(); KxBoot.ioAddr[i] = in.readInt(); KxBoot.ioVal[i] = in.readInt(); KxBoot.ioKind[i] = in.readInt(); }
            synchronized (KxBoot.deviceWarnings) { KxBoot.deviceWarnings.clear(); n = in.readInt(); for (int i = 0; i < n; i++) KxBoot.deviceWarnings.add(in.readUTF()); }
            KxBoot.watchLines = in.readInt();
            KxBoot.ramPages.clear(); n = in.readInt();
            for (int i = 0; i < n; i++) { int a = in.readInt(); KxBoot.ramPages.put(a, new long[]{in.readLong(), in.readLong(), in.readLong()}); }
        }
        static void writeIntMap(DataOutput o, Set<Integer> keys, Map<Integer, int[]> m) throws IOException {
            o.writeInt(keys.size());
            for (Integer k : keys) { int[] v = m.get(k); o.writeInt(k); o.writeInt(v[0]); o.writeInt(v[1]); }
        }
    }

    // ---- reflective field codec -------------------------------------------------------------------
    // Value tags
    static final int T_NULL = 0, T_BOOL = 1, T_BYTE = 2, T_SHORT = 3, T_CHAR = 4, T_INT = 5, T_LONG = 6, T_FLOAT = 7, T_DOUBLE = 8,
            T_STRING = 9, T_ENUM = 10, T_PARRAY = 11, T_OARRAY = 12, T_LIST = 13, T_MAP = 14, T_SET = 15, T_SB = 16,
            T_REF = 17, T_OBJ = 18, T_SKIP = 19;

    static final Set<String> notCaptured = new TreeSet<>(), notedOnce = new HashSet<>();

    static List<Field> fieldsOf(Class<?> c) {
        List<Field> out = new ArrayList<>();
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            Field[] fs = k.getDeclaredFields();
            Arrays.sort(fs, Comparator.comparing(Field::getName));
            for (Field f : fs) {
                int m = f.getModifiers();
                if (Modifier.isStatic(m) || f.isSynthetic()) continue;
                f.setAccessible(true);
                out.add(f);
            }
        }
        return out;
    }
    static Field field(Class<?> c, String name) {
        try { Field f = c.getDeclaredField(name); f.setAccessible(true); return f; } catch (Exception e) { throw new RuntimeException(e); }
    }
    static Object get(Field f, Object o) { try { return f.get(o); } catch (IllegalAccessException e) { throw new RuntimeException(e); } }

    static boolean configField(Field f) {
        Class<?> t = f.getType();
        return Modifier.isFinal(f.getModifiers()) && (t.isPrimitive() || t == String.class || Number.class.isAssignableFrom(t) || t == Boolean.class);
    }
    static boolean isLambda(Object v) { return v.getClass().isSynthetic() || v.getClass().getName().contains("$$Lambda"); }
    static boolean wiringType(Object v) {
        return v instanceof OutputStream || v instanceof InputStream || v instanceof Writer || v instanceof Reader || v instanceof RandomAccessFile
                || v instanceof File || v instanceof Thread || v instanceof Class || v instanceof java.text.Format || isLambda(v);
    }
    /** Classes whose instances may be saved field by field when not registered: harness and emulator data objects. */
    static boolean dataClass(Class<?> c) {
        if (c.isArray() || c.isEnum() || c.isPrimitive()) return false;
        String n = c.getName();
        return n.indexOf('.') < 0 || n.startsWith("com.nikonhacker.");
    }

    static void writeFields(Object o, DataOutputStream out, String path, Set<String> exclude) throws IOException {
        List<Field> fs = fieldsOf(o.getClass());
        int n = 0;
        for (Field f : fs) if (!exclude.contains(f.getName()) && !configField(f)) n++;
        out.writeInt(n);
        for (Field f : fs) {
            if (exclude.contains(f.getName()) || configField(f)) continue;
            out.writeUTF(f.getDeclaringClass().getSimpleName() + "." + f.getName());
            writeValue(get(f, o), out, path + "." + f.getName(), new IdentityHashMap<>(Collections.singletonMap(o, Boolean.TRUE)));
        }
    }

    static void writeValue(Object v, DataOutputStream out, String path, IdentityHashMap<Object, Boolean> visiting) throws IOException {
        if (v == null) { out.writeByte(T_NULL); return; }
        String rn = rootNames.get(v);
        if (rn != null) { out.writeByte(T_REF); out.writeUTF(rn); return; }
        if (v instanceof Boolean) { out.writeByte(T_BOOL); out.writeBoolean((Boolean) v); return; }
        if (v instanceof Byte) { out.writeByte(T_BYTE); out.writeByte((Byte) v); return; }
        if (v instanceof Short) { out.writeByte(T_SHORT); out.writeShort((Short) v); return; }
        if (v instanceof Character) { out.writeByte(T_CHAR); out.writeChar((Character) v); return; }
        if (v instanceof Integer) { out.writeByte(T_INT); out.writeInt((Integer) v); return; }
        if (v instanceof Long) { out.writeByte(T_LONG); out.writeLong((Long) v); return; }
        if (v instanceof Float) { out.writeByte(T_FLOAT); out.writeFloat((Float) v); return; }
        if (v instanceof Double) { out.writeByte(T_DOUBLE); out.writeDouble((Double) v); return; }
        if (v instanceof String) { out.writeByte(T_STRING); writeLongUTF(out, (String) v); return; }
        if (v instanceof Enum) { out.writeByte(T_ENUM); out.writeUTF(((Enum<?>) v).getDeclaringClass().getName()); out.writeUTF(((Enum<?>) v).name()); return; }
        if (v instanceof StringBuilder) { out.writeByte(T_SB); writeLongUTF(out, v.toString()); return; }
        if (wiringType(v)) { notCaptured.add(path + " (" + (isLambda(v) ? "lambda" : v.getClass().getSimpleName()) + ")"); out.writeByte(T_SKIP); return; }
        Class<?> c = v.getClass();
        if (c.isArray() && c.getComponentType().isPrimitive()) {
            out.writeByte(T_PARRAY); out.writeUTF(c.getName());
            int n = Array.getLength(v); out.writeInt(n);
            if (v instanceof byte[]) out.write((byte[]) v);
            else if (v instanceof int[]) for (int x : (int[]) v) out.writeInt(x);
            else if (v instanceof long[]) for (long x : (long[]) v) out.writeLong(x);
            else if (v instanceof boolean[]) for (boolean x : (boolean[]) v) out.writeBoolean(x);
            else if (v instanceof short[]) for (short x : (short[]) v) out.writeShort(x);
            else if (v instanceof char[]) for (char x : (char[]) v) out.writeChar(x);
            else if (v instanceof float[]) for (float x : (float[]) v) out.writeFloat(x);
            else for (double x : (double[]) v) out.writeDouble(x);
            return;
        }
        if (visiting.containsKey(v)) { notCaptured.add(path + " (cycle)"); out.writeByte(T_SKIP); return; }
        visiting.put(v, Boolean.TRUE);
        try {
            if (c.isArray()) {
                Object[] a = (Object[]) v;
                if (allWiring(Arrays.asList(a))) { notCaptured.add(path + " (array of wiring)"); out.writeByte(T_SKIP); return; }
                out.writeByte(T_OARRAY); out.writeUTF(c.getComponentType().getName()); out.writeInt(a.length);
                for (int i = 0; i < a.length; i++) writeValue(a[i], out, path + "[" + i + "]", visiting);
                return;
            }
            if (v instanceof Collection) {
                Collection<?> col = (Collection<?>) v;
                if (!col.isEmpty() && allWiring(col)) { notCaptured.add(path + " (list of " + col.iterator().next().getClass().getSimpleName() + ", set-up wiring)"); out.writeByte(T_SKIP); return; }
                out.writeByte(v instanceof Set ? T_SET : T_LIST); out.writeUTF(c.getName()); out.writeInt(col.size());
                int i = 0;
                for (Object x : col) writeValue(x, out, path + "[" + i++ + "]", visiting);
                return;
            }
            if (v instanceof Map) {
                Map<?, ?> m = (Map<?, ?>) v;
                out.writeByte(T_MAP); out.writeUTF(c.getName()); out.writeInt(m.size());
                for (Map.Entry<?, ?> e : m.entrySet()) { writeValue(e.getKey(), out, path + ".key", visiting); writeValue(e.getValue(), out, path + "[" + e.getKey() + "]", visiting); }
                return;
            }
            if (dataClass(c)) {
                out.writeByte(T_OBJ); out.writeUTF(c.getName());
                List<Field> fs = fieldsOf(c);
                out.writeInt(fs.size());
                for (Field f : fs) {
                    out.writeUTF(f.getDeclaringClass().getSimpleName() + "." + f.getName());
                    Object fv = get(f, v);
                    if (fv != null && isLambda(fv) && !Modifier.isFinal(f.getModifiers()) || fv != null && isLambda(fv) && inCollection(path))
                        throw new Deferred(path + "." + f.getName() + " holds a lambda (pending event?)");
                    writeValue(fv, out, path + "." + f.getName(), visiting);
                }
                return;
            }
            notCaptured.add(path + " (" + c.getName() + ")");
            out.writeByte(T_SKIP);
        } finally {
            visiting.remove(v);
        }
    }
    static boolean inCollection(String path) { return path.endsWith("]"); }
    static boolean allWiring(Collection<?> col) {
        if (col.isEmpty()) return false;
        for (Object x : col) if (x == null || !wiringType(x)) return false;
        return true;
    }
    static void writeLongUTF(DataOutputStream out, String s) throws IOException { byte[] b = s.getBytes("UTF-8"); out.writeInt(b.length); out.write(b); }
    static String readLongUTF(DataInput in) throws IOException { byte[] b = new byte[in.readInt()]; in.readFully(b); return new String(b, "UTF-8"); }

    static void readFields(Object o, DataInput in, String path) throws Exception {
        Map<String, Field> byName = new HashMap<>();
        for (Field f : fieldsOf(o.getClass())) byName.put(f.getDeclaringClass().getSimpleName() + "." + f.getName(), f);
        int n = in.readInt();
        for (int i = 0; i < n; i++) {
            String name = in.readUTF();
            Field f = byName.get(name);
            Object cur = f == null ? null : get(f, o);
            Holder h = readValue(in, cur, f == null ? null : f.getType());
            if (f == null) { System.out.println("STATE: " + path + "." + name + " is no longer a field: skipped"); continue; }
            if (h.skip || configField(f)) continue;
            if (h.inPlace) continue;
            if (Modifier.isFinal(f.getModifiers())) {
                if (h.value != cur) System.out.println("STATE: " + path + "." + name + " is final and could not be restored in place");
                continue;
            }
            setField(f, o, h.value);
        }
    }
    static void setField(Field f, Object o, Object v) throws IllegalAccessException {
        Class<?> t = f.getType();
        if (t.isPrimitive() && v == null) return;
        if (t == int.class && v instanceof Number) f.setInt(o, ((Number) v).intValue());
        else if (t == long.class && v instanceof Number) f.setLong(o, ((Number) v).longValue());
        else f.set(o, v);
    }

    /** Result of reading a value: a new value, or "already restored into the existing object", or "skip". */
    static class Holder { Object value; boolean inPlace, skip; }
    static Holder val(Object v) { Holder h = new Holder(); h.value = v; return h; }

    @SuppressWarnings({"unchecked", "rawtypes"})
    static Holder readValue(DataInput in, Object cur, Class<?> declared) throws Exception {
        int tag = in.readByte();
        switch (tag) {
            case T_NULL: return val(null);
            case T_SKIP: { Holder h = new Holder(); h.skip = true; return h; }
            case T_REF: {
                String n = in.readUTF();
                Object r = roots.get(n);
                if (r == null) { System.out.println("STATE: reference to '" + n + "' not in this run: left as set up"); Holder h = new Holder(); h.skip = true; return h; }
                return val(r);
            }
            case T_BOOL: return val(in.readBoolean());
            case T_BYTE: return val(in.readByte());
            case T_SHORT: return val(in.readShort());
            case T_CHAR: return val(in.readChar());
            case T_INT: return val(in.readInt());
            case T_LONG: return val(in.readLong());
            case T_FLOAT: return val(in.readFloat());
            case T_DOUBLE: return val(in.readDouble());
            case T_STRING: return val(readLongUTF(in));
            case T_ENUM: { Class e = Class.forName(in.readUTF()); return val(Enum.valueOf(e, in.readUTF())); }
            case T_SB: {
                String s = readLongUTF(in);
                if (cur instanceof StringBuilder) { ((StringBuilder) cur).setLength(0); ((StringBuilder) cur).append(s); Holder h = new Holder(); h.inPlace = true; return h; }
                return val(new StringBuilder(s));
            }
            case T_PARRAY: {
                Class<?> ac = Class.forName(in.readUTF());
                int n = in.readInt();
                Object a = (cur != null && cur.getClass() == ac && Array.getLength(cur) == n) ? cur : Array.newInstance(ac.getComponentType(), n);
                if (a instanceof byte[]) in.readFully((byte[]) a);
                else if (a instanceof int[]) { int[] x = (int[]) a; for (int i = 0; i < n; i++) x[i] = in.readInt(); }
                else if (a instanceof long[]) { long[] x = (long[]) a; for (int i = 0; i < n; i++) x[i] = in.readLong(); }
                else if (a instanceof boolean[]) { boolean[] x = (boolean[]) a; for (int i = 0; i < n; i++) x[i] = in.readBoolean(); }
                else if (a instanceof short[]) { short[] x = (short[]) a; for (int i = 0; i < n; i++) x[i] = in.readShort(); }
                else if (a instanceof char[]) { char[] x = (char[]) a; for (int i = 0; i < n; i++) x[i] = in.readChar(); }
                else if (a instanceof float[]) { float[] x = (float[]) a; for (int i = 0; i < n; i++) x[i] = in.readFloat(); }
                else { double[] x = (double[]) a; for (int i = 0; i < n; i++) x[i] = in.readDouble(); }
                if (a == cur) { Holder h = new Holder(); h.inPlace = true; return h; }
                return val(a);
            }
            case T_OARRAY: {
                Class<?> comp = Class.forName(in.readUTF());
                int n = in.readInt();
                Object[] a = (cur instanceof Object[] && cur.getClass().getComponentType() == comp && ((Object[]) cur).length == n) ? (Object[]) cur : (Object[]) Array.newInstance(comp, n);
                for (int i = 0; i < n; i++) {
                    Holder h = readValue(in, a == cur ? a[i] : null, comp);
                    if (!h.inPlace && !h.skip) a[i] = h.value;
                }
                if (a == cur) { Holder h = new Holder(); h.inPlace = true; return h; }
                return val(a);
            }
            case T_LIST: case T_SET: {
                Class<?> cc = Class.forName(in.readUTF());
                int n = in.readInt();
                Object[] old = cur instanceof Collection && cur.getClass() == cc ? ((Collection) cur).toArray() : new Object[0];
                List<Object> items = new ArrayList<>();
                for (int i = 0; i < n; i++) {   // elements restored in place by position where possible
                    Object oc = i < old.length ? old[i] : null;
                    Holder h = readValue(in, oc, null);
                    items.add(h.inPlace || h.skip ? oc : h.value);
                }
                Collection col;
                if (cur instanceof Collection && cur.getClass() == cc) { col = (Collection) cur; col.clear(); col.addAll(items); Holder h = new Holder(); h.inPlace = true; return h; }
                col = (Collection) newInstance(cc);
                col.addAll(items);
                return val(col);
            }
            case T_MAP: {
                Class<?> cc = Class.forName(in.readUTF());
                int n = in.readInt();
                boolean inPlace = cur instanceof Map && cur.getClass() == cc;
                List<Object[]> items = new ArrayList<>();
                for (int i = 0; i < n; i++) {   // values restored in place by key where possible
                    Object k = readValue(in, null, null).value;
                    Object oc = inPlace ? ((Map) cur).get(k) : null;
                    Holder h = readValue(in, oc, null);
                    items.add(new Object[]{k, h.inPlace || h.skip ? oc : h.value});
                }
                Map m;
                m = inPlace ? (Map) cur : (Map) newInstance(cc);
                m.clear();
                for (Object[] kv : items) m.put(kv[0], kv[1]);
                if (inPlace) { Holder h = new Holder(); h.inPlace = true; return h; }
                return val(m);
            }
            case T_OBJ: {
                Class<?> cc = Class.forName(in.readUTF());
                boolean inPlace = cur != null && cur.getClass() == cc;
                Object o = inPlace ? cur : allocate(cc);
                Map<String, Field> byName = new HashMap<>();
                for (Field f : fieldsOf(cc)) byName.put(f.getDeclaringClass().getSimpleName() + "." + f.getName(), f);
                int n = in.readInt();
                for (int i = 0; i < n; i++) {
                    String name = in.readUTF();
                    Field f = byName.get(name);
                    Object fc = f == null ? null : get(f, o);
                    Holder h = readValue(in, fc, f == null ? null : f.getType());
                    if (f == null || h.skip || h.inPlace) continue;
                    if (inPlace && configField(f)) continue;
                    if (Modifier.isFinal(f.getModifiers()) && inPlace) continue;
                    setField(f, o, h.value);
                }
                if (inPlace) { Holder h = new Holder(); h.inPlace = true; return h; }
                return val(o);
            }
        }
        throw new IOException("bad tag " + tag);
    }

    static Object newInstance(Class<?> c) throws Exception {
        try { Constructor<?> k = c.getDeclaredConstructor(); k.setAccessible(true); return k.newInstance(); }
        catch (NoSuchMethodException e) { return allocate(c); }
    }
    static sun.misc.Unsafe unsafe;
    static Object allocate(Class<?> c) throws Exception {
        if (unsafe == null) { Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe"); f.setAccessible(true); unsafe = (sun.misc.Unsafe) f.get(null); }
        return unsafe.allocateInstance(c);
    }
}
