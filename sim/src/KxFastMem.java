import com.nikonhacker.emu.memory.DebuggableMemory;
import com.nikonhacker.emu.memory.listener.MemoryActivityListener;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.*;

/**
 * Page-indexed dispatch of the memory activity listeners (speed only, same results).
 *
 * DebuggableMemory asks every registered listener matches(addr) on every load, store and instruction
 * fetch. With ~18 listeners that loop is ~40 % of the run time, although almost all accesses are to ROM
 * and RAM where no listener (except the optional RamStats/Watch) ever matches. install() takes the
 * listeners out of the memory (keeping their order), and puts back one dispatcher whose matches() is a
 * single array lookup on the 64 KB page. On a page that has listeners, they are called exactly as
 * DebuggableMemory would call them: same order, matches() per listener, each one sees the value the
 * previous one returned.
 *
 * Each listener's page set must be a superset of the addresses where its matches() can be true. It comes
 * from pagesOf(): known harness classes are classified here; a new device can implement Paged; anything
 * else is consulted on every page (correct, just slower; a note is printed).
 *
 * -DfastMem=false   keep the original listener loop
 * -DfastMemCheck=true   also evaluate every listener's matches() on every access and report any listener
 *                       that matches outside its declared pages (slow; for verifying a new classification)
 */
public class KxFastMem implements MemoryActivityListener {

    /** Optional for new devices: which 64 KB pages (address >>> 16) matches() can be true on. */
    public interface Paged { boolean coversPage(int page); }

    final MemoryActivityListener[] all;
    final MemoryActivityListener[][] byPage = new MemoryActivityListener[0x10000][];
    final boolean check = Boolean.getBoolean("fastMemCheck");
    long checkErrors;

    KxFastMem(List<MemoryActivityListener> ordered) {
        all = ordered.toArray(new MemoryActivityListener[0]);
        int n = all.length;
        BitSet[] cover = new BitSet[n];
        for (int i = 0; i < n; i++) cover[i] = pagesOf(all[i]);
        Map<BitSet, MemoryActivityListener[]> shared = new HashMap<>();
        for (int p = 0; p < 0x10000; p++) {
            BitSet sig = new BitSet(n);
            for (int i = 0; i < n; i++) if (cover[i].get(p)) sig.set(i);
            if (sig.isEmpty()) continue;
            byPage[p] = shared.computeIfAbsent(sig, s -> s.stream().mapToObj(i -> all[i]).toArray(MemoryActivityListener[]::new));
        }
        int used = 0; for (MemoryActivityListener[] a : byPage) if (a != null) used++;
        System.out.printf("fastMem: %d listeners, %d of 65536 pages have any%n", n, used);
    }

    /** Replace the memory's listener list by one page-indexed dispatcher. Call after all devices are added. */
    @SuppressWarnings("unchecked")
    static KxFastMem install(DebuggableMemory mem) throws Exception {
        if ("false".equals(System.getProperty("fastMem"))) return null;
        Field f = DebuggableMemory.class.getDeclaredField("activityListeners");
        f.setAccessible(true);
        List<MemoryActivityListener> list = (List<MemoryActivityListener>) f.get(mem);
        KxFastMem fm = new KxFastMem(new ArrayList<>(list));
        list.clear();
        list.add(fm);
        return fm;
    }

    // ---- classification ------------------------------------------------------------------------
    static boolean overrides(Object o, String name, Class<?> base) {
        try {
            Method m = o.getClass().getMethod(name, int.class);
            return m.getDeclaringClass() != base;
        } catch (NoSuchMethodException e) { return true; }
    }
    static void range(BitSet b, long from, long toExcl) {
        if (toExcl <= from) return;
        b.set((int) (from >>> 16), (int) (((toExcl - 1) >>> 16) + 1));
    }
    static void addr(BitSet b, long a) { b.set((int) ((a & 0xFFFFFFFFL) >>> 16)); }
    static BitSet ioPages() {
        BitSet b = new BitSet(0x10000);
        for (int p = 0; p < 0x10000; p++) if (KxBoot.isIo(p << 16)) b.set(p);
        return b;
    }

    static BitSet pagesOf(MemoryActivityListener l) {
        BitSet b = new BitSet(0x10000);
        if (l instanceof Paged) {
            for (int p = 0; p < 0x10000; p++) if (((Paged) l).coversPage(p)) b.set(p);
            return b;
        }
        if (l instanceof KxBoot.Lenient && !overrides(l, "matches", KxBoot.Lenient.class)) {
            Object d = ((KxBoot.Lenient) l).d;
            if (d instanceof com.nikonhacker.emu.memory.listener.fr.ExpeedProxyIoListener) {
                try {   // the proxy dispatches on address >>> 16 through this map; other pages do nothing
                    Field f = d.getClass().getDeclaredField("listeners");
                    f.setAccessible(true);
                    for (Object k : ((Map<?, ?>) f.get(d)).keySet()) b.set((Integer) k);
                    return b;
                } catch (Exception e) { /* fall through: all pages */ }
            }
        } else if (l instanceof KxBoot.Stubs && !overrides(l, "matches", KxBoot.Stubs.class)) {
            b.or(ioPages());                                       // stubs can be added at run time (-Dkeys)
            for (Integer a : KxBoot.stubs.keySet()) addr(b, a);
            for (long[] e : KxBoot.keyEvents) addr(b, e[1]);
            return b;
        } else if (l instanceof KxBoot.IoLogger && !overrides(l, "matches", KxBoot.IoLogger.class)) {
            return ioPages();
        } else if (l instanceof KxBoot.RamStats && !overrides(l, "matches", KxBoot.RamStats.class)) {
            b.set(0x8000, 0x9000); b.set(0xC000, 0xD000); return b;
        } else if (l instanceof KxBoot.Watch && !overrides(l, "matches", KxBoot.Watch.class)) {
            for (long[] r : ((KxBoot.Watch) l).r) range(b, r[0], r[1]);
            return b;
        } else if (l instanceof KxDevices.Device && !overrides(l, "matches", KxDevices.Device.class)) {
            KxDevices.Device d = (KxDevices.Device) l;
            range(b, d.base & 0xFFFFFFFFL, (d.base & 0xFFFFFFFFL) + (d.size & 0xFFFFFFFFL));
            return b;
        } else if (l instanceof KxDevices.Engine && !overrides(l, "matches", KxDevices.Engine.class)) {
            KxDevices.Engine e = (KxDevices.Engine) l;
            addr(b, e.base + e.ctrlOff); addr(b, e.base + e.enOff); addr(b, e.base + e.stOff);
            return b;
        } else if (l instanceof KxDevices.LcdVsync && !overrides(l, "matches", KxDevices.LcdVsync.class)) {
            addr(b, 0x40040006); addr(b, 0x584); return b;
        } else if (l instanceof KxDevices.ImageProcDone && !overrides(l, "matches", KxDevices.ImageProcDone.class)) {
            addr(b, 0x40060000); return b;
        } else if (l instanceof KxDevices.JpegDecDone && !overrides(l, "matches", KxDevices.JpegDecDone.class)) {
            addr(b, 0x40090000); return b;
        } else if (l instanceof KxDevices.Aggregator && !overrides(l, "matches", KxDevices.Aggregator.class)) {
            addr(b, 0x580); return b;
        } else if (l instanceof KxDevices.SerialTxLog && !overrides(l, "matches", KxDevices.SerialTxLog.class)) {
            addr(b, 0x60); return b;
        } else if (l instanceof KxDisplay.Frames && !overrides(l, "matches", KxDisplay.Frames.class)) {
            addr(b, KxDisplay.LCD + 6); return b;
        }
        System.out.println("fastMem: " + l.getClass().getName() + " is checked on every access (implement KxFastMem.Paged to limit it)");
        b.set(0, 0x10000);
        return b;
    }

    // ---- dispatch (mirrors DebuggableMemory's listener loop) ------------------------------------
    public boolean matches(int a) {
        if (check) verify(a);
        return byPage[a >>> 16] != null;
    }
    void verify(int a) {
        MemoryActivityListener[] ls = byPage[a >>> 16];
        for (MemoryActivityListener l : all) {
            if (l instanceof KxBoot.Lenient) continue;   // its matches() is true everywhere; the pages are where it has an effect
            if (!l.matches(a)) continue;
            boolean listed = false;
            if (ls != null) for (MemoryActivityListener x : ls) if (x == l) listed = true;
            if (!listed && checkErrors++ < 50) System.out.printf("fastMem CHECK: %s matches %08X outside its pages%n", l.getClass().getName(), a);
        }
    }
    public boolean isReadOnly() { return false; }

    public Byte onLoadData8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {
        Byte r = null;
        for (MemoryActivityListener l : byPage[a >>> 16])
            if (l.matches(a)) { Byte b = l.onLoadData8(p, a, v, s); if (b != null) { v = b; r = b; } }
        return r;
    }
    public Integer onLoadData16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
        Integer r = null;
        for (MemoryActivityListener l : byPage[a >>> 16])
            if (l.matches(a)) { Integer i = l.onLoadData16(p, a, v, s); if (i != null) { v = i; r = i; } }
        return r;
    }
    public Integer onLoadData32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
        Integer r = null;
        for (MemoryActivityListener l : byPage[a >>> 16])
            if (l.matches(a)) { Integer i = l.onLoadData32(p, a, v, s); if (i != null) { v = i; r = i; } }
        return r;
    }
    public void onLoadInstruction8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {
        for (MemoryActivityListener l : byPage[a >>> 16]) if (l.matches(a)) l.onLoadInstruction8(p, a, v, s);
    }
    public void onLoadInstruction16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
        for (MemoryActivityListener l : byPage[a >>> 16]) if (l.matches(a)) l.onLoadInstruction16(p, a, v, s);
    }
    public void onLoadInstruction32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
        for (MemoryActivityListener l : byPage[a >>> 16]) if (l.matches(a)) l.onLoadInstruction32(p, a, v, s);
    }
    public void onStore8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {
        for (MemoryActivityListener l : byPage[a >>> 16]) if (l.matches(a)) l.onStore8(p, a, v, s);
    }
    public void onStore16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
        for (MemoryActivityListener l : byPage[a >>> 16]) if (l.matches(a)) l.onStore16(p, a, v, s);
    }
    public void onStore32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
        for (MemoryActivityListener l : byPage[a >>> 16]) if (l.matches(a)) l.onStore32(p, a, v, s);
    }
}
