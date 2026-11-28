import com.nikonhacker.disassembly.CPUState;
import com.nikonhacker.disassembly.OutputOption;
import com.nikonhacker.disassembly.fr.FrCPUState;
import com.nikonhacker.emu.FrEmulator;
import com.nikonhacker.emu.MasterClock;
import com.nikonhacker.emu.Platform;
import com.nikonhacker.emu.memory.DebuggableMemory;
import com.nikonhacker.emu.memory.Memory;
import com.nikonhacker.emu.memory.listener.MemoryActivityListener;
import com.nikonhacker.emu.memory.listener.fr.*;
import com.nikonhacker.emu.peripherials.clock.fr.FrClockGenerator;
import com.nikonhacker.emu.peripherials.imageTransferCircuit.fr.FrImageTransferCircuit;
import com.nikonhacker.emu.peripherials.interruptController.fr.FrInterruptController;
import com.nikonhacker.emu.peripherials.interruptController.fr.FrSharedInterruptCircuit;
import com.nikonhacker.emu.peripherials.ioPort.IoPort;
import com.nikonhacker.emu.peripherials.ioPort.fr.FrIoPort;
import com.nikonhacker.emu.peripherials.jpegCodec.JpegCodec;
import com.nikonhacker.emu.peripherials.jpegCodec.fr.FrJpegCodec;
import com.nikonhacker.emu.peripherials.lcd.fr.FrLcd;
import com.nikonhacker.emu.peripherials.programmableTimer.ProgrammableTimer;
import com.nikonhacker.emu.peripherials.programmableTimer.fr.FrReloadTimer;
import com.nikonhacker.emu.peripherials.programmableTimer.fr.FrReloadTimer32;
import com.nikonhacker.emu.peripherials.resolutionConverter.ResolutionConverter;
import com.nikonhacker.emu.peripherials.resolutionConverter.fr.FrResolutionConverter;
import com.nikonhacker.emu.peripherials.sdController.SdController;
import com.nikonhacker.emu.peripherials.sdController.fr.FrSdController;
import com.nikonhacker.emu.peripherials.serialInterface.SerialDevice;
import com.nikonhacker.emu.peripherials.serialInterface.SerialInterface;
import com.nikonhacker.emu.peripherials.serialInterface.fr.FrSerialInterface;
import com.nikonhacker.emu.trigger.BreakTrigger;
import com.nikonhacker.emu.trigger.condition.BreakCondition;

import java.io.File;
import java.lang.reflect.Field;
import java.util.*;

/**
 * Headless boot trace of the Pentax K-x firmware on the Nikon Hacker FR emulator.
 *
 *   java KxBoot main.bin [maxMillionInstructions]
 *
 * main.bin = decrypted main section (file offset 0 = CPU 0x10000000).
 * The Fujitsu FR built-in peripherals the Nikon emulator models (timers, interrupt controller,
 * serial ports, I/O ports, JPEG, resizer, SD) are wired up as for EXPEED; everything else
 * reads back what was last written. Output: progress, where execution got stuck, and a log
 * of every I/O register outside RAM/ROM that the firmware touched.
 */
public class KxBoot {
    static final int ROM_BASE = 0x10000000;
    static final int RESET_PC = 0x100F03BE;   // vector 255 of the table at 0x10001C00

    static FrCPUState cpu;
    static KxDevices.SerialTxLog sioLog;
    static KxDevices.BodyCpu bodyCpu;
    static KxSensor sensor;   // still-capture write DMA 0x4000C200.. (release agent)
    static KxDevices.LcdVsync vsync;
    static KxDevices.ImageProcDone imgProc;
    static KxDevices.JpegDecDone jpegDec;
    static KxDevices.Aggregator agg;
    static final List<KxDevices.Engine> engines = new ArrayList<>();
    static long step;                       // emulator thread only (was volatile: a barrier per instruction)
    static volatile long stepPub;           // step, published every 0x1000 steps for the main thread
    static volatile String stopReason = null;
    static volatile long stopMs;            // wall time when the emulator thread stopped (for MIPS)

    // ---- I/O logging ------------------------------------------------------------------
    static boolean isIo(int a) {
        long u = a & 0xFFFFFFFFL;
        if (u < 0x10000L) return true;                                  // FR built-in I/O
        if (u >= 0x04000000L && u < 0x10000000L) return true;
        if (u >= 0x40000000L && u < 0x6A010000L) return true;           // Milbeaut peripherals
        if (u >= 0x6A020000L && u < 0xC0000000L) return true;
        if (u >= 0xC8000000L) return true;
        return false;   // ROM 0x1xxxxxxx, SRAM 0x6A01xxxx, SDRAM 0xC0000000-0xC7FFFFFF
    }

    static class Reg { long r, w; int firstPc; long firstStep; int lastVal; int width; }
    static final Map<Integer, Reg> regs = new HashMap<>();   // sorted at the end (sortedRegs)
    static final List<String> firstSeen = new ArrayList<>();
    static final Deque<String> recentIo = new ArrayDeque<>();   // filled at the end from the ring below
    // last 40 accesses as raw values; formatted only when printed (String.format per access was a hot spot)
    static final long[] ioStep = new long[40]; static final int[] ioPc = new int[40], ioAddr = new int[40], ioVal = new int[40], ioKind = new int[40];
    static long ioCount;
    static String ioLine(long st, int pc, boolean write, int width, int addr, int val) {
        return String.format("%10d  pc=%08X  %s%-2d %08X = %08X", st, pc, write ? "W" : "R", width, addr, val);
    }
    static void fillRecentIo() {
        recentIo.clear();
        for (long k = Math.max(0, ioCount - 40); k < ioCount; k++) {
            int i = (int) (k % 40);
            recentIo.addLast(ioLine(ioStep[i], ioPc[i], ioKind[i] >= 0x100, ioKind[i] & 0xFF, ioAddr[i], ioVal[i]));
        }
    }
    static Map<Integer, Reg> sortedRegs() {
        Map<Integer, Reg> m = new TreeMap<>(Comparator.comparingLong(x -> x & 0xFFFFFFFFL));
        m.putAll(regs);
        return m;
    }

    static void note(int addr, boolean write, int val, int width) {
        Reg r = regs.get(addr);
        if (r == null) {
            r = new Reg(); r.firstPc = cpu.pc; r.firstStep = step; r.width = width;
            regs.put(addr, r);
            if (firstSeen.size() < 600) firstSeen.add(ioLine(step, cpu.pc, write, width, addr, val));
        }
        if (write) r.w++; else r.r++;
        r.lastVal = val;
        if (step >= traceFrom && step < traceTo && !(addr >= 0x60 && addr < 0x70) && addr != 0x4E && addr != 0x46F && addr != 0x44)
            System.out.println("IOTRACE " + ioLine(step, cpu.pc, write, width, addr, val));
        int i = (int) (ioCount++ % 40);
        ioStep[i] = step; ioPc[i] = cpu.pc; ioAddr[i] = addr; ioVal[i] = val; ioKind[i] = (write ? 0x100 : 0) | width;
    }

    static class IoLogger implements MemoryActivityListener {
        public boolean matches(int a) { return isIo(a); }
        public boolean isReadOnly() { return true; }
        public Byte onLoadData8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) { note(a, false, v & 0xFF, 8); return null; }
        public Integer onLoadData16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { note(a, false, v & 0xFFFF, 16); return null; }
        public Integer onLoadData32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { note(a, false, v, 32); return null; }
        public void onLoadInstruction8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onStore8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) { note(a, true, v & 0xFF, 8); }
        public void onStore16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { note(a, true, v & 0xFFFF, 16); }
        public void onStore32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { note(a, true, v, 32); }
    }


    /** Wraps the Nikon device models: an unsupported configuration is logged once and the access
     *  falls back to plain memory, instead of stopping the CPU. */
    static final Set<String> deviceWarnings = new LinkedHashSet<>();
    static class Lenient implements MemoryActivityListener {
        final MemoryActivityListener d;
        Lenient(MemoryActivityListener d) { this.d = d; }
        <T> T warn(RuntimeException e, int a) {
            String m = String.format("pc=%08X addr=%08X: %s", cpu.pc, a, String.valueOf(e.getMessage()).replace('\n', ' '));
            synchronized (deviceWarnings) { if (deviceWarnings.size() < 200 && deviceWarnings.add(m)) System.out.println("DEVICE " + m); }
            return null;
        }
        public boolean matches(int a) { return !(a >= 0x60 && a < 0xD0) && (a & 0xFFFF0000) != 0x40060000 && (a & 0xFFEF0000) != 0x40020000 && (a & 0xFFFF0000) != 0x400F0000 && (a & 0xFFFFF000) != 0x40030000 && d.matches(a); }   // serial ports and image processor handled in KxDevices
        public boolean isReadOnly() { return false; }
        public Byte onLoadData8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) { try { return d.onLoadData8(p, a, v, s); } catch (RuntimeException e) { return warn(e, a); } }
        public Integer onLoadData16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { try { return d.onLoadData16(p, a, v, s); } catch (RuntimeException e) { return warn(e, a); } }
        public Integer onLoadData32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { try { return d.onLoadData32(p, a, v, s); } catch (RuntimeException e) { return warn(e, a); } }
        public void onLoadInstruction8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onStore8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) { try { d.onStore8(p, a, v, s); } catch (RuntimeException e) { warn(e, a); } }
        public void onStore16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { try { d.onStore16(p, a, v, s); } catch (RuntimeException e) { warn(e, a); } }
        public void onStore32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { try { d.onStore32(p, a, v, s); } catch (RuntimeException e) { warn(e, a); } }
    }


    /** K-x specific hardware not modelled by the Nikon code: status bits forced on read.
     *  Loaded from kx-stubs.txt lines "ADDR ORMASK [ANDMASK]  # note". */
    static final Map<Integer, int[]> stubs = new HashMap<>();
    /** -Dkeys=STEP:ADDR:OR[:AND],... : timed stub changes (e.g. press a GPIO key: 450000000:5A0:1E). */
    static final List<long[]> keyEvents = new ArrayList<>();
    static {
        String k = System.getProperty("keys");
        if (k != null) for (String e : k.split(",")) {
            String[] t = e.split(":");
            keyEvents.add(new long[]{Long.parseLong(t[0]), Long.parseLong(t[1], 16), Long.parseLong(t[2], 16), t.length > 3 ? Long.parseLong(t[3], 16) : 0xFFFFFFFFL});
        }
        keyEvents.sort((x, y) -> Long.compare(x[0], y[0]));
    }
    static int keyNext = 0;
    static void applyKeys() {
        while (keyNext < keyEvents.size() && keyEvents.get(keyNext)[0] <= step) {
            long[] e = keyEvents.get(keyNext++);
            stubs.put((int) e[1], new int[]{(int) e[2], (int) e[3]});
            System.out.printf("KEYS step=%d %08X = OR %X AND %X%n", step, e[1], e[2], e[3]);
        }
    }
    static void loadStubs(File f) throws java.io.IOException {
        if (!f.exists()) return;
        for (String line : java.nio.file.Files.readAllLines(f.toPath())) {
            String l = line.replaceAll("#.*", "").trim();
            if (l.isEmpty()) continue;
            String[] t = l.split("\\s+");
            int a = (int) Long.parseLong(t[0].replace("0x", ""), 16);
            int or = (int) Long.parseLong(t[1].replace("0x", ""), 16);
            int and = t.length > 2 ? (int) Long.parseLong(t[2].replace("0x", ""), 16) : 0xFFFFFFFF;
            stubs.put(a, new int[]{or, and});
        }
        System.out.println("stubs loaded: " + stubs.size());
    }
    static class Stubs implements MemoryActivityListener {
        public boolean matches(int a) { return stubs.containsKey(a); }
        public boolean isReadOnly() { return false; }
        int fix(int a, int v) { int[] m = stubs.get(a); return (v & m[1]) | m[0]; }
        public Byte onLoadData8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) { return (byte) fix(a, v & 0xFF); }
        public Integer onLoadData16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { return fix(a, v) & 0xFFFF; }
        public Integer onLoadData32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { return fix(a, v); }
        public void onLoadInstruction8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onStore8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {}
        public void onStore16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onStore32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
    }

    // ---- per-instruction watcher: stall detection + PC profile ------------------------
    static final int WINDOW = 1 << 22;
    static final Map<Integer, Integer> hist = new HashMap<>();
    static final Map<Integer, Long> funcEntries = new LinkedHashMap<>();
    static int stuckWindows = 0, lastHot = 0;
    static long maxSteps;
    static final int probeMax = Integer.getInteger("probeMax", 20);
    static final int probeStack = Integer.getInteger("probeStack", 0);
    static final String OUT = System.getProperty("outDir", "out");   // -DoutDir=DIR: where PNG dumps go
    static final long probeFrom = Long.getLong("probeFrom", 0);   // -DprobeFrom=STEP: only count probe hits from this step on
    static DebuggableMemory memRef;
    static final Map<Integer, Integer> probes = new HashMap<>();   // -Dprobe=PC[,PC]: print registers when PC executes
    static {
        String p = System.getProperty("probe");
        if (p != null) for (String x : p.split(",")) probes.put((int) Long.parseLong(x, 16), 0);
    }
    static long traceFrom = Long.getLong("traceFrom", -1), traceTo = Long.getLong("traceTo", -1);
    /** -DfnFrom=A -DfnTo=B -DfnList=functions.txt [-DfnMax=N]: log every entry to a known function start in that step window (release agent). */
    static final long fnFrom = Long.getLong("fnFrom", -1), fnTo = Long.getLong("fnTo", -1), fnMax = Long.getLong("fnMax", 200000);
    static long fnLines;
    static final Set<Integer> fnStarts = new HashSet<>();
    static {
        String fl = System.getProperty("fnList");
        if (fl != null) try { for (String l : java.nio.file.Files.readAllLines(new File(fl).toPath())) { String[] t = l.trim().split("\\s+"); if (t.length > 0 && t[0].startsWith("0x")) fnStarts.add((int) Long.parseLong(t[0].substring(2), 16)); } } catch (Exception e) { throw new RuntimeException(e); }
    }
    static final boolean fnOn = !fnStarts.isEmpty();

    // PC profile per 64-byte block, exact: an int[] for the ROM, a map elsewhere. hist (the HashMap the
    // progress line used to merge() into every instruction) is rebuilt once per window, inserting the
    // blocks in first-seen order, so its iteration order and the max/tie choice are the same as before.
    static final int[] histRom = new int[0xA00000 >>> 6];
    static final Map<Integer, Integer> histOther = new HashMap<>();
    static int[] histOrder = new int[4096];
    static int histN;
    /** -DprobeMem=PC:REG:OFF:LEN[;...] (xpanmod): when PC executes, also dump LEN bytes at register REG + OFF (hex). Adds PC to the probes. */
    static final Map<Integer, List<int[]>> probeMem = new HashMap<>();
    static {
        String p = System.getProperty("probeMem");
        if (p != null) for (String x : p.split(";")) { String[] t = x.split(":"); int pc = (int) Long.parseLong(t[0], 16);
            probes.put(pc, 0); probeMem.computeIfAbsent(pc, k -> new ArrayList<>()).add(new int[]{Integer.parseInt(t[1]), (int) Long.parseLong(t[2], 16), Integer.parseInt(t[3])}); }
    }
    static final boolean probesOn = !probes.isEmpty();
    static void histFirst(int b) {
        if (histN == histOrder.length) histOrder = Arrays.copyOf(histOrder, histN * 2);
        histOrder[histN++] = b;
    }
    static void histBuild() {
        hist.clear();
        for (int k = 0; k < histN; k++) {
            int b = histOrder[k], i = (b - ROM_BASE) >>> 6;
            hist.put(b, i < histRom.length ? histRom[i] : histOther.get(b));
        }
    }
    static void histReset() {
        for (int k = 0; k < histN; k++) { int i = (histOrder[k] - ROM_BASE) >>> 6; if (i < histRom.length) histRom[i] = 0; }
        histOther.clear(); hist.clear(); histN = 0;
    }
    /** Device ticks, every 0x1000 steps. A new device that needs time either goes here or into engines. */
    static void tickDevices() {
        KxInput.tick(); applyKeys(); KxFwUpdate.tick(); bodyCpu.tick(); if (sensor != null) sensor.tick(); KxRelease.tick(); vsync.tick(); imgProc.tick(); jpegDec.tick(); KxDevelop.tick(); for (KxDevices.Engine e : engines) e.tick(); KxNrDist.tick();
    }

    static class Watcher implements BreakCondition {
        public BreakTrigger getBreakTrigger() { return null; }
        public boolean matches(CPUState s, Memory m) {
            step++;
            if (KxBodyCpuEmu.ON) KxBodyCpuEmu.inst.dspStep();   // -DbodyCpu=emulated: body CPU in lock-step
            KxDevelop.step();   // development-path test harness (no-op unless -DdevTest)
            int pc = cpu.pc;
            int hb = pc & ~0x3F, hi = (hb - ROM_BASE) >>> 6;
            if (hi < histRom.length) { if (histRom[hi]++ == 0) histFirst(hb); }
            else if (histOther.merge(hb, 1, Integer::sum) == 1) histFirst(hb);
            if ((step & 0xFFF) == 0) {
                tickDevices();
                stepPub = step;
            }
            if (step == KxState.saveAt) KxState.requestSave();   // -DsaveAt: snapshot after this instruction's clock step
            if (fnOn && step >= fnFrom && step < fnTo && fnStarts.contains(pc) && fnLines++ < fnMax)
                System.out.printf("FN %d %08X rp=%08X r4=%08X r5=%08X%n", step, pc, cpu.getReg(FrCPUState.RP), cpu.getReg(4), cpu.getReg(5));
            if ((pc & 0xFFFFFFC3) == 0xC0000840) KxFlash.pcHook(pc);   // flash erase/program outside page 0x1000 (debugmode)
            if (probesOn && step >= probeFrom && probes.containsKey(pc)) {
                int n = probes.merge(pc, 1, Integer::sum);
                if (n <= probeMax && probeStack > 0) {
                    StringBuilder bt = new StringBuilder();
                    int sp = cpu.getReg(15);
                    for (int k = 0, found = 0; k < 256 && found < probeStack; k++) {
                        int w = memRef.load32(sp + 4 * k, null);
                        if (w >= 0x100F0000 && w < 0x10580000 && (w & 1) == 0) { bt.append(String.format(" %08X", w)); found++; }
                    }
                    System.out.printf("STACK %08X #%d:%s%n", pc, n, bt);
                }
                if (n <= probeMax) System.out.printf("PROBE %08X #%d step=%d r0=%08X r4=%08X r5=%08X r6=%08X r7=%08X r12=%08X r13=%08X rp=%08X r15=%08X%n",
                        pc, n, step, cpu.getReg(0), cpu.getReg(4), cpu.getReg(5), cpu.getReg(6), cpu.getReg(7), cpu.getReg(12), cpu.getReg(13), cpu.getReg(FrCPUState.RP), cpu.getReg(15));
                if (n <= probeMax && probeMem.containsKey(pc)) for (int[] pm : probeMem.get(pc)) {
                    int a = cpu.getReg(pm[0]) + pm[1]; StringBuilder hx = new StringBuilder();
                    for (int k = 0; k < pm[2]; k++) hx.append(String.format("%02X", memRef.loadUnsigned8(a + k, null)));
                    System.out.printf("PROBEMEM %08X #%d r%d+%X=%08X: %s%n", pc, n, pm[0], pm[1], a, hx);
                }
            }
            if ((step & (WINDOW - 1)) == 0) {
                histBuild();
                Map.Entry<Integer, Integer> top = Collections.max(hist.entrySet(), Map.Entry.comparingByValue());
                int share = (int) (top.getValue() * 100L / WINDOW);
                System.out.printf("%6dM  pc=%08X  hot=%08X (%d%%)  ILM=%d  io-regs=%d  buckets=%d%n",
                        step >> 20, pc, top.getKey(), share, cpu.getILM(), regs.size(), hist.size());
                if (share > 85 && top.getKey() == lastHot) stuckWindows++; else stuckWindows = 0;
                lastHot = top.getKey();
                histReset();
                if (stuckWindows >= 3 && !KxInput.keepRunning()) stopReason = String.format("stuck in loop around %08X", lastHot);
            }
            if (step >= maxSteps) stopReason = "instruction limit";
            if (stopReason == null) return false;
            stopMs = System.currentTimeMillis();
            return true;   // stop the emulator thread at exactly this instruction
        }
    }


    /** Write display layers to PNG files (sim/out/). Buffer addresses are physical; try CPU aliases. */
    static void dumpDisplay(DebuggableMemory mem) throws java.io.IOException {
        new File(OUT).mkdirs();
        int[][] layers = {{0x10, 0x18, 0x1C, 0x20}, {0xC0, 0xC8, 0, 0}};
        for (int[] L : layers) {
            int base = 0x40040000 + L[0];
            int w = mem.loadUnsigned16(base + 4, null), h = mem.loadUnsigned16(base + 6, null);
            int stride = mem.loadUnsigned16(base + (L[0] == 0x10 ? 0x14 : 0x0C), null);
            int a0 = mem.load32(0x40040000 + L[1], null);
            System.out.printf("layer %02X: %dx%d stride=%d buf=%08X%n", L[0], w, h, stride, a0);
            if (w == 0 || h == 0 || w > 2048 || h > 2048) continue;
            for (int alias : new int[]{0xC0000000, 0x80000000, 0}) {
                int a = (a0 & 0x0FFFFFFF) | alias;
                int nz = 0;
                for (int k = 0; k < w * h; k += 97) if (mem.loadUnsigned8(a + k, null) != 0) nz++;
                System.out.printf("   alias %08X: %d/%d sampled bytes nonzero%n", a, nz, w * h / 97);
                if (nz == 0) continue;
                java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB);
                if (L[0] == 0x10) {               // YCbCr: Y plane + Cb + Cr planes (4:2:2, half width)
                    int cb = (mem.load32(0x40040000 + L[2], null) & 0x0FFFFFFF) | alias;
                    int cr = (mem.load32(0x40040000 + L[3], null) & 0x0FFFFFFF) | alias;
                    int ys = mem.loadUnsigned16(0x40040024, null), cs = mem.loadUnsigned16(0x40040026, null);
                    for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
                        int Y = mem.loadUnsigned8(a + y * ys + x, null);
                        int U = mem.loadUnsigned8(cb + y * cs + x / 2, null) - 128, V = mem.loadUnsigned8(cr + y * cs + x / 2, null) - 128;
                        int r = clamp(Y + 1.402 * V), g = clamp(Y - 0.344 * U - 0.714 * V), b = clamp(Y + 1.772 * U);
                        img.setRGB(x, y, r << 16 | g << 8 | b);
                    }
                } else {                          // 16-bit OSD: try ARGB4444
                    for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
                        int p = mem.loadUnsigned16(a + y * stride + 2 * x, null);
                        int r = (p >> 8 & 0xF) * 17, g = (p >> 4 & 0xF) * 17, b = (p & 0xF) * 17;
                        img.setRGB(x, y, r << 16 | g << 8 | b);
                    }
                }
                File f = new File(OUT, String.format("layer%02X_%08X.png", L[0], a));
                javax.imageio.ImageIO.write(img, "png", f);
                System.out.println("   wrote " + f);
            }
        }
    }
    /** OSD palette entry (0x40040400 + 4*i): alpha(4) | Y | Cb | Cr, shown over a checkerboard-free black. */
    static int palRgb(DebuggableMemory mem, int i) {
        int e = mem.load32(0x40040400 + 4 * i, null);
        int al = (e >>> 24) & 0xF, Y = (e >>> 16) & 0xFF, U = ((e >>> 8) & 0xFF) - 128, V = (e & 0xFF) - 128;
        int r = clamp(Y + 1.402 * V), g = clamp(Y - 0.344 * U - 0.714 * V), b = clamp(Y + 1.772 * U);
        r = r * al / 15; g = g * al / 15; b = b * al / 15;
        return r << 16 | g << 8 | b;
    }
    static int clamp(double v) { return v < 0 ? 0 : v > 255 ? 255 : (int) v; }


    /** -DfindPattern=hex[,hex]: at the end, search RAM for these byte patterns. */
    static void findPatterns(DebuggableMemory mem) {
        String spec = System.getProperty("findPattern");
        if (spec == null) return;
        int[][] ranges = {{0x80000000, 0x80A00000}, {0xC0000000, 0xC0200000}, {0xCF000000, 0xD0000000}, {0x6A010000, 0x6A018000}};
        for (String hex : spec.split(",")) {
            byte[] pat = new byte[hex.length() / 2];
            for (int i = 0; i < pat.length; i++) pat[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
            int hits = 0;
            for (int[] r : ranges) {
                for (long a = r[0] & 0xFFFFFFFFL; a < (r[1] & 0xFFFFFFFFL) - pat.length && hits < 20; a++) {
                    int k = 0;
                    while (k < pat.length && (byte) mem.loadUnsigned8((int) (a + k), null) == pat[k]) k++;
                    if (k == pat.length) { System.out.printf("FOUND %s at %08X%n", hex, a); hits++; }
                }
            }
            if (hits == 0) System.out.println("FOUND " + hex + ": nowhere");
        }
    }

    /** -Dwatch=ADDR:LEN[,..]: log every data access to these RAM ranges with the PC. */
    static class Watch implements MemoryActivityListener {
        final List<long[]> r = new ArrayList<>();
        Watch(String spec) {
            for (String w : spec.split(",")) { String[] t = w.split(":"); long a = Long.parseLong(t[0], 16); r.add(new long[]{a, a + Long.parseLong(t[1])}); }
        }
        public boolean matches(int a) { long u = a & 0xFFFFFFFFL; for (long[] x : r) if (u >= x[0] && u < x[1]) return true; return false; }
        public boolean isReadOnly() { return true; }
        void log(String k, int a, int v) { if (watchLines++ < 4000) System.out.printf("WATCH %10d pc=%08X %s %08X = %X%n", step, cpu.pc, k, a, v); }
        public Byte onLoadData8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) { log("R8 ", a, v & 0xFF); return null; }
        public Integer onLoadData16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { log("R16", a, v); return null; }
        public Integer onLoadData32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { log("R32", a, v); return null; }
        public void onLoadInstruction8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onStore8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) { log("W8 ", a, v & 0xFF); }
        public void onStore16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { log("W16", a, v); }
        public void onStore32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { log("W32", a, v); }
    }
    static int watchLines;


    /** -DramStatsFrom=STEP: count RAM stores per 64 KB page after that step (summary at the end). */
    static final long ramStatsFrom = Long.getLong("ramStatsFrom", -1);
    static final Map<Integer, long[]> ramPages = new TreeMap<>(Comparator.comparingLong(x -> x & 0xFFFFFFFFL));
    static class RamStats implements MemoryActivityListener {
        public boolean matches(int a) { int t = a >>> 28; return step >= ramStatsFrom && (t == 0x8 || t == 0xC); }
        public boolean isReadOnly() { return true; }
        static final boolean nzOnly = Boolean.getBoolean("ramStatsNz");
        void w(int a, int n) { w(a, n, 1); }
        void w(int a, int n, int v) {
            if (nzOnly && v == 0) return;
            long[] c = ramPages.computeIfAbsent(a & 0xFFFF0000, k -> new long[3]); c[0]++; c[1] += n; if (c[2] == 0) c[2] = cpu.pc;
        }
        public Byte onLoadData8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) { return null; }
        public Integer onLoadData16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { return null; }
        public Integer onLoadData32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { return null; }
        public void onLoadInstruction8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onStore8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) { w(a, 1, v); }
        public void onStore16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { w(a, 2, v); }
        public void onStore32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { w(a, 4, v); }
    }


    /** Dump the kernel task table (0x6A012758, 0x44 bytes per task) with a heuristic backtrace from each task's saved SP. */
    static void dumpTasks(DebuggableMemory mem) {
        int max = mem.loadUnsigned16(0x100FE4BC, null);
        int cur = mem.loadUnsigned16(0x6A0142C8, null);
        System.out.printf("%n== Tasks (max id %d, current %d) ==%n", max, cur);
        for (int id = 1; id <= max; id++) {
            int t = 0x6A012758 + 0x44 * id;
            if ((short) mem.loadUnsigned16(t, null) == -2) continue;
            StringBuilder raw = new StringBuilder();
            for (int k = 0; k < 0x44; k += 4) raw.append(String.format(" %08X", mem.load32(t + k, null)));
            int sp = mem.load32(t + 0x28, null), base = mem.load32(t + 0x10, null), size = mem.load32(t + 0x14, null);
            StringBuilder bt = new StringBuilder();
            for (int a = sp, n = 0; a < base + size && n < 10; a += 4) {
                int w = mem.load32(a, null);
                if (w >= 0x100F0000 && w < 0x10580000 && (w & 1) == 0) { bt.append(String.format(" %08X", w)); n++; }
            }
            System.out.printf("TASK %3d stat=%02X wait=%02X obj=%04X ptn=%08X pri=%2d this=%08X sp=%08X used=%4d bt:%s%n", id,
                    mem.loadUnsigned8(t + 0x1E, null), mem.loadUnsigned8(t + 0x1F, null), mem.loadUnsigned16(t + 0x20, null),
                    mem.load32(t + 0x24, null), mem.loadUnsigned16(t + 0x18, null), mem.load32(t + 0x40, null), sp, base + size - sp, bt);
        }
    }


    /** -DdumpRegion=ADDR:W:H:STRIDE:FMT[,...]  FMT = g8 (grey), argb4444, rgb565, argb1555; written to out/region_ADDR_FMT.png */
    static void dumpRegions(DebuggableMemory mem) throws java.io.IOException {
        String spec = System.getProperty("dumpRegion");
        if (spec == null) return;
        new File(OUT).mkdirs();
        for (String r : spec.split(",")) {
            String[] t = r.split(":");
            int a = (int) Long.parseLong(t[0], 16), w = Integer.parseInt(t[1]), h = Integer.parseInt(t[2]), st = Integer.parseInt(t[3]);
            String fmt = t[4];
            java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB);
            long nz = 0;
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
                int rgb;
                switch (fmt) {
                    case "g8": { int v = mem.loadUnsigned8(a + y * st + x, null); rgb = v << 16 | v << 8 | v; if (v != 0) nz++; break; }
                    case "pal": { int v = mem.loadUnsigned8(a + y * st + x, null); if (v != 0) nz++; rgb = palRgb(mem, v); break; }
                    case "rgb565": { int p = mem.loadUnsigned16(a + y * st + 2 * x, null); rgb = ((p >> 11) & 31) * 255 / 31 << 16 | ((p >> 5) & 63) * 255 / 63 << 8 | (p & 31) * 255 / 31; break; }
                    case "argb1555": { int p = mem.loadUnsigned16(a + y * st + 2 * x, null); rgb = ((p >> 10) & 31) * 255 / 31 << 16 | ((p >> 5) & 31) * 255 / 31 << 8 | (p & 31) * 255 / 31; break; }
                    default: { int p = mem.loadUnsigned16(a + y * st + 2 * x, null); rgb = (p >> 8 & 15) * 17 << 16 | (p >> 4 & 15) * 17 << 8 | (p & 15) * 17; }
                }
                img.setRGB(x, y, rgb);
            }
            File f = new File(OUT, String.format("region_%08X_%dx%d_%s.png", a, w, h, fmt));
            javax.imageio.ImageIO.write(img, "png", f);
            java.util.zip.CRC32 crc = new java.util.zip.CRC32();
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) { int v = img.getRGB(x, y); crc.update(v); crc.update(v >> 8); crc.update(v >> 16); }
            System.out.printf("wrote %s (nonzero pixels: %d, crc %08X)%n", f, nz, crc.getValue());
        }
    }


    /**
     * SDRAM aliasing: 0x8xxxxxxx and 0xCxxxxxxx are the same 256 MB of RAM (uncached / cached views).
     * Share the 64 KB page arrays of both ranges (allocated up front, 256 MB).
     */
    static void aliasSdram(DebuggableMemory mem) throws Exception {
        Class<?> am = Class.forName("com.nikonhacker.emu.memory.AbstractMemory");
        String[] names = {"readableMemory", "writableMemory", "executableMemory"};
        byte[][][] t = new byte[3][][];
        for (int i = 0; i < 3; i++) { java.lang.reflect.Field f = am.getDeclaredField(names[i]); f.setAccessible(true); t[i] = (byte[][]) f.get(mem); }
        for (int p = 0; p < 0x1000; p++) {
            byte[] page = t[0][0xC000 + p] != null ? t[0][0xC000 + p] : (t[0][0x8000 + p] != null ? t[0][0x8000 + p] : new byte[0x10000]);
            for (int i = 0; i < 3; i++) { t[i][0xC000 + p] = page; t[i][0x8000 + p] = page; }
        }
    }

    public static void main(String[] args) throws Exception {
        File fw = new File(System.getProperty("fw", args[0]));   // -Dfw=PATH overrides the positional image
        maxSteps = Math.round((args.length > 1 ? Double.parseDouble(args[1]) : 500) * 1_000_000);   // fractional millions allowed
        if (maxSteps == 0) maxSteps = Long.MAX_VALUE;              // MSTEPS 0 = no instruction limit (GUI sessions)

        MasterClock clock = new MasterClock();
        Platform platform = new Platform(clock);
        cpu = new FrCPUState(RESET_PC);
        platform.setCpuState(cpu);

        DebuggableMemory mem = new DebuggableMemory(false);
        mem.loadFile(fw, ROM_BASE, false);
        System.out.println("firmware: " + fw.getAbsolutePath());
        KxPatch.apply(mem, ROM_BASE);                              // -DpatchFile=FILE: "ADDR HEXBYTES" lines, in memory only
        memRef = mem;
        if (!Boolean.getBoolean("noAlias")) aliasSdram(mem);
        if (!Boolean.getBoolean("noFlash")) KxFlash.install(mem);   // NOR flash command set; -Dflash=FILE keeps the parameter sectors
        platform.setMemory(mem);

        // Fujitsu FR / Milbeaut built-ins, wired as the Nikon emulator does for EXPEED
        FrInterruptController ic = new FrInterruptController(platform);
        FrClockGenerator clockGen = new FrClockGenerator();
        ProgrammableTimer[] timers = new ProgrammableTimer[ExpeedIoListener.NUM_TIMER + ExpeedIoListener.NUM_TIMER32];
        for (int i = 0; i < ExpeedIoListener.NUM_TIMER; i++) timers[i] = new FrReloadTimer(i, platform);
        for (int i = 0; i < ExpeedIoListener.NUM_TIMER32; i++) timers[ExpeedIoListener.NUM_TIMER + i] = new FrReloadTimer32(i, platform);
        IoPort[] ports = FrIoPort.setupPorts(ic, false);
        SerialInterface[] serial = new SerialInterface[ExpeedIoListener.NUM_SERIAL_IF];
        for (int i = 0; i < serial.length; i++) serial[i] = new FrSerialInterface(i, platform, false);
        JpegCodec[] jpeg = new JpegCodec[Expeed40X3IoListener.NUM_JPEG_CODEC];
        for (int i = 0; i < jpeg.length; i++) jpeg[i] = new FrJpegCodec(i, platform);
        ResolutionConverter[] rc = new ResolutionConverter[Expeed4002IoListener.NUM_RESOLUTION_CONVERTER];
        for (int i = 0; i < rc.length; i++) rc[i] = new FrResolutionConverter(i, platform);
        SdController[] sd = new SdController[Expeed6300IoListener.NUM_SD_CONTROLLER];
        for (int i = 0; i < sd.length; i++) sd[i] = new FrSdController(i, platform);

        for (ProgrammableTimer pt : timers) pt.setActive(true);   // GUI 'timers on' switch
        platform.setInterruptController(ic);
        platform.setClockGenerator(clockGen);
        platform.setProgrammableTimers(timers);
        platform.setIoPorts(ports);
        platform.setSerialInterfaces(serial);
        platform.setSerialDevices(new ArrayList<SerialDevice>());
        platform.setSharedInterruptCircuit(new FrSharedInterruptCircuit(ic));
        platform.setJpegCodec(jpeg);
        platform.setResolutionConverter(rc);
        platform.setImageTransferCircuit(new FrImageTransferCircuit(platform));
        platform.setLcd(new FrLcd(platform));
        platform.setSdController(sd);
        clockGen.setPlatform(platform);

        mem.addActivityListener(new Lenient(new ExpeedProxyIoListener(platform, false)));
        loadStubs(new File(System.getProperty("stubs", args.length > 2 ? args[2] : "kx-stubs.txt")));
        mem.addActivityListener(new Stubs());
        KxDevices.cpu = cpu;
        KxDevices.FrI2c i2c = new KxDevices.FrI2c(0x5C005000, "0x5C005000");
        i2c.slaves.add(new KxDevices.RicohRtc());
        mem.addActivityListener(i2c);
        KxDevices.FrSerialStub sio = new KxDevices.FrSerialStub();
        sio.mem = mem;
        mem.addActivityListener(sio);
        if (KxBodyCpuEmu.ON) {                                     // -DbodyCpu=emulated: real body-CPU firmware on a second core
            KxBodyCpuEmu.inst = new KxBodyCpuEmu(KxBodyCpuEmu.firmware());
            bodyCpu = new KxBodyLink(sio, KxBodyCpuEmu.inst);
            KxState.register("bodyCpuEmu", KxBodyCpuEmu.inst);
        } else bodyCpu = new KxDevices.BodyCpu(sio);
        mem.addActivityListener(bodyCpu);
        bodyCpu.ic = ic;
        int vb = Integer.parseInt(System.getProperty("vsyncBits", "8000"), 16);
        vsync = new KxDevices.LcdVsync(mem, ic, vb, Long.getLong("vsyncPeriod", 1_000_000));
        mem.addActivityListener(vsync);
        imgProc = new KxDevices.ImageProcDone(mem, ic, Long.getLong("ipDelay", 50_000));
        mem.addActivityListener(imgProc);
        jpegDec = new KxDevices.JpegDecDone(ic, Long.getLong("jpegDelay", 200_000));
        jpegDec.mem = mem;
        mem.addActivityListener(jpegDec);
        agg = new KxDevices.Aggregator(ic);
        mem.addActivityListener(agg);
        jpegDec.agg = agg;
        agg.line0.add(() -> jpegDec.irq() ? 0x2000 : 0);
        KxDevelop.install(mem, cpu, agg, new Lenient(new Expeed40X3IoListener(platform, false)));   // YCC pipeline 0x4010/0x4012 (KxImageProc) + JPEG encoder (KxJpeg)
        long rzDelay = Long.getLong("rzDelay", 100_000);
        engines.add(new KxDisplay.Resizer(mem, "RESIZE-A 0x40020000", 0x40020000, 0x0800, rzDelay));
        engines.add(new KxDisplay.Resizer(mem, "RESIZE-B 0x400F0000", 0x400F0000, 0x1000, rzDelay));
        KxDisplay.install(mem, OUT);   // -DlcdEvery=N: write lcd_frame_NNNNN.png every N frames
        for (KxDevices.Engine e : engines) { e.agg = agg; agg.line0.add(e::src); mem.addActivityListener(e); }
        KxNrDist.install(mem, agg);   // nrdist: engines 0x400A (high-ISO NR) and 0x4016 (geometry); -DnrEngine=false: off
        bodyCpu.loadMessages(new File(System.getProperty("cpuMsgs", "cpu-msgs.txt")));
        KxSd sd0 = KxSd.install(mem, ic, System.getProperty("sdImage"));   // no -DsdImage = no card
        sioLog = new KxDevices.SerialTxLog();
        mem.addActivityListener(sioLog);
        mem.addActivityListener(new IoLogger());
        if (ramStatsFrom >= 0) mem.addActivityListener(new RamStats());
        if (System.getProperty("watch") != null) mem.addActivityListener(new Watch(System.getProperty("watch")));

        sensor = new KxSensor(mem, ic);                    // -Dpef=FILE, -DsensorChart=true, -DsensorDelay=N
        mem.addActivityListener(sensor);
        mem.addActivityListener(sensor.bank2);
        KxState.register("sensor", sensor);
        KxRelease.install(bodyCpu, sd0);                   // full press -> body side of a release (-Drelease=false: off)
        KxBodyDebug.install(bodyCpu);                      // body side of the debug-menu transfers 80/81/F3/60 (debugmode; -DbodyDebug=false: off)
        KxFwUpdate.install(mem);                           // firmware updater support (power-on strap, flash writes >= sector 8, body phase 1)
        KxState.registerDefaults(platform, mem, i2c, sd0);   // save-state roots (KxState.register(name, obj) for new devices)
        KxFastMem.install(mem);                            // page-indexed listener dispatch (-DfastMem=false: off)

        boolean fastEmu = !"false".equals(System.getProperty("fastEmu"));
        Watcher watcher = new Watcher();
        FrEmulator emu = fastEmu ? new com.nikonhacker.emu.KxFastEmu(platform, watcher) : new FrEmulator(platform);
        emu.setContext(mem, cpu, ic);
        emu.setOutputOptions(EnumSet.noneOf(OutputOption.class));
        emu.clearBreakConditions();
        if (!fastEmu) emu.addBreakCondition(watcher);
        clock.add(emu, -1, true, true);
        KxState.emulator = emu;
        com.nikonhacker.emu.KxClock kclock = new com.nikonhacker.emu.KxClock(clock);
        String loadFile = System.getProperty("loadState");
        if (loadFile != null) { KxState.load(new File(loadFile), kclock); maxSteps += step; }   // MSTEPS counts from the snapshot
        else if (KxBodyCpuEmu.ON) KxBodyCpuEmu.inst.preRun();     // body boots and powers up first; the DSP leaves reset after it

        KxInput.install(mem, bodyCpu, clock);                      // live input API, -Dscenario=FILE, -Dgui=true
        long t0 = System.currentTimeMillis(), step0 = step;
        if ("false".equals(System.getProperty("fastClock"))) clock.start(); else kclock.start();
        long lastStep = -1; int idle = 0;
        while (stopReason == null) {
            Thread.sleep(200);
            long sp = stepPub;
            if (sp == lastStep && !KxGui.paused) { if (++idle >= Integer.getInteger("stopIdle", 10)) stopReason = "CPU stopped (exception or halt, see stderr)"; } else idle = 0;
            lastStep = sp;
        }
        Field running = MasterClock.class.getDeclaredField("running");
        running.setAccessible(true);
        running.set(clock, false);
        Thread.sleep(500);
        for (int i = 0; i < 100 && !kclock.finished && !"false".equals(System.getProperty("fastClock")); i++) Thread.sleep(50);
        long ms = (stopMs > 0 ? stopMs : System.currentTimeMillis()) - t0;
        sioLog.flushAll();
        if (KxState.saveFile != null && com.nikonhacker.emu.KxClock.armed) System.out.println("STATE: snapshot requested at step " + KxState.saveAt + " was never written (run ended first)");
        else if (KxState.saveFile != null && KxState.saveAt > step) System.out.println("STATE: -DsaveAt=" + KxState.saveAt + " was not reached");
        System.out.println("LCD vsync interrupts raised: " + vsync.count);
        System.out.println("image processor jobs: " + imgProc.jobs + ", completion interrupts: " + imgProc.irqs);
        if (!bodyCpu.frameOut.isEmpty()) bodyCpu.endFrame();
        if (bodyCpu.repeats > 0) System.out.printf("CPUCOM   (previous frame repeated %d more times)%n", bodyCpu.repeats);
        System.out.println("serial TX byte counts per port: " + sioLog.counts);
        if (KxBodyCpuEmu.ON) KxBodyCpuEmu.inst.report();

        System.out.printf("%nSTOP after %,d instructions (%.1f s, %.1f MIPS, emulated %s): %s%n",
                step, ms / 1000.0, (step - step0) / 1000.0 / Math.max(ms, 1), clock.getFormatedTotalElapsedTimeMs(), stopReason);
        System.out.println(cpu);
        if (Boolean.getBoolean("clockDebug")) System.out.println(com.nikonhacker.emu.KxClock.describe(clock));
        dumpDisplay(mem);
        dumpRegions(mem);
        KxDisplay.writeComposite(mem, OUT);   // lcd_composite.png from the live display-controller registers
        dumpTasks(mem);
        findPatterns(mem);
        KxTune.endOfRun(mem);                                // -DramDump=FILE[:ADDR:LEN]
        if (ramStatsFrom >= 0) {
            System.out.println("\n== RAM pages written after step " + ramStatsFrom + " (stores, bytes, first pc) ==");
            ramPages.entrySet().stream().sorted((x, y) -> Long.compare(y.getValue()[1], x.getValue()[1])).limit(40)
                .forEach(e -> System.out.printf("RAMPAGE %08X  stores=%d bytes=%d firstpc=%08X%n", e.getKey(), e.getValue()[0], e.getValue()[1], e.getValue()[2]));
        }
        System.out.println("\n== Registered interrupt handlers (table 0xC0009BAC) ==");
        for (int i = 0; i < 64; i++) {
            int obj = mem.load32(0xC0009BAC + 4 * i, null);
            if (obj == 0) continue;
            int vt = mem.load32(obj, null);
            int fn = mem.load32(vt + 0x14, null);
            System.out.printf("  idx %2d (FR int %2d): obj=%08X vtable=%08X handler=%08X%n", i, i + 16, obj, vt, fn);
        }
        String peek = System.getenv("PEEK");
        if (peek != null) for (String spec : peek.split(",")) {
            String[] t = spec.split(":");
            int a = (int) Long.parseLong(t[0], 16), n = t.length > 1 ? Integer.parseInt(t[1]) : 16;
            StringBuilder sb = new StringBuilder(String.format("PEEK %08X:", a));
            for (int k = 0; k < n; k++) sb.append(String.format(" %08X", mem.load32(a + 4 * k, null)));
            System.out.println(sb);
        }
        fillRecentIo();
        Map<Integer, Reg> regs = sortedRegs();
        System.out.println("\n== Last I/O accesses ==");
        recentIo.forEach(System.out::println);
        System.out.println("\n== First I/O accesses in order ==");
        firstSeen.forEach(System.out::println);
        System.out.println("\n== I/O pages touched (64 KB) ==");
        Map<Integer, Integer> perPage = new TreeMap<>(Comparator.comparingLong(x -> x & 0xFFFFFFFFL));
        for (Integer a : regs.keySet()) perPage.merge(a & 0xFFFF0000, 1, Integer::sum);
        perPage.forEach((pg, n) -> System.out.printf("%08X  %d registers%n", pg, n));
        System.out.println("\n== All I/O registers touched (pages with <= 4096 registers) ==");
        for (Map.Entry<Integer, Reg> e : regs.entrySet()) {
            if (perPage.get(e.getKey() & 0xFFFF0000) > 4096) continue;
            Reg r = e.getValue();
            System.out.printf("%08X  w%-2d R=%-9d W=%-9d last=%08X  first pc=%08X @%d%n",
                    e.getKey(), r.width, r.r, r.w, r.lastVal, r.firstPc, r.firstStep);
        }
        System.exit(KxInput.exitCode());                           // scenario: 0 pass, 1 expect failed, 2 incomplete
    }
}
