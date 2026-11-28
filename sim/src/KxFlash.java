import com.nikonhacker.emu.memory.DebuggableMemory;
import com.nikonhacker.emu.memory.listener.MemoryActivityListener;

import java.io.*;
import java.nio.file.Files;
import java.util.*;

/**
 * The K-x main NOR flash (CS0, 0x10000000, 16-bit, AMD/Spansion command set), with a file-backed
 * parameter area so that user settings and adjustment data survive between runs.
 *
 * Firmware side (fw 1.03, read from the code):
 *  - Sector table: start addresses at 0x105D8848, sizes in 16-bit words at 0x105D8A68, 0x87 sectors.
 *    Sectors 0-7 are 8 KB (0x10000000-0x1000FFFF), the rest 64 KB.
 *  - Sector API: read 0x1036E37E(obj, sector, buf, words), write 0x1036E3F0 (compare, then erase + program
 *    through RAM-resident routines at 0xC0000784.. copied from ROM 0x100F24E8 by 0x100F2488).
 *  - RAM routines: unlock AA@0xAAA / 55@0x554; erase 80,AA,55,30@sector (0xC00007AA, polls for 0xFFFF);
 *    program A0 then the word (0xC0000842); DQ7 data polling with DQ5 time-out (0xC000085E); reset F0;
 *    autoselect 90 (manufacturer @+0, device @+2, +0x1C, +0x1E: 0xC00008AA/0xC00008CA); CFI 98@0xAA.
 *  - Parameter sectors read at boot (0x10376B84 -> 0x10377316):
 *      sector 1 0x10002000: 0x90 bytes, A55A5AA5 at +0 and +0x8C (adjustment-type block, 0x104DFC40)
 *      sector 2 0x10004000: user settings, 0x121C bytes, A55A5AA5 at +0 and +0x1218 (0x103745A6),
 *                           copied to RAM 0xC0055524 by 0x10375B72
 *      sector 3 0x10006000: 0x20-byte records, each module checks its first word (FFFFFFFF = unwritten)
 *  - Sector 2 words +0x08..+0x1C are flags, A55A5AA5 = set, FFFFFFFF = clear. +0x08 = clock set
 *    (0x10378AA8/0x10374626). The update image ships them clear: first boot, Initial Setting on MENU.
 *    An erased sector 2 (-DflashErase=2) behaves the same.
 *  - Writes happen at power-off: body CPU cmd 0x70 (data 00) -> DSP event 0xB0001 -> sysctl 0xD0001 ->
 *    power-off request 0x1049F5D0 -> 0x1036E4FC for sector 2 (from RAM 0xC00542FC, 0x90E words) and
 *    sector 1 (0xC006358C, 0x48 words). The DSP brackets each sector with "02 02 20 00" / "02 02 00 00"
 *    (link busy) and replies "70 05 ...". A Battery frame 45 with level 1 ("Battery depleted") takes
 *    the same path via event 0x1020002. Unchanged sectors are compared and not rewritten.
 *
 * Simulator side:
 *  - CPU stores to 0x10000000-0x109FFFFF go to a sink page (writableMemory is re-pointed), so command
 *    cycles never corrupt the image. This listener (page 0x1000 only, KxFastMem.Paged) decodes them and
 *    erases / programs the real (readable) pages directly. Operations complete instantly, so status
 *    polling succeeds at once. Commands aimed at sectors >= 8 (firmware update) are dropped silently unless -DflashAll=true.
 *  - Snapshots: the sector contents travel with the memory pages; save()/load() carry the command state.
 *  - Autoselect IDs (0001/227E/2210/2200) are a guess; the firmware's ID check was not seen at boot.
 *  - -Dflash=FILE      64 KB image of 0x10000000-0x1000FFFF. Loaded at start if it exists (only the
 *                      persisted sectors are overlaid), and written back at exit if anything was programmed.
 *  - -DflashOut=FILE   write to this file instead (keeps the input file unchanged).
 *  - -DflashSectors=1,2,3,7   sectors taken from / saved to the file (default 1,2,3,7; sector 0 and 4-6
 *                      hold firmware code/data and always come from the firmware image).
 *  - -DflashErase=2,3  erase these sectors at start (blank parameter area = factory-fresh flash).
 *  - -DflashAll=true   (firmware updater, KxFwUpdate) decode commands on every flash page, both chips: chip 1
 *                      0x10000000-0x107FFFFF with the firmware's sector table (0x87 sectors), chip 2 0x10800000-
 *                      0x109FFFFF bottom-boot 16/8/8/32 KB + 31 x 64 KB (sectors 0x87.., from the updater's walk).
 *                      CFI boot flag (0x9E) = 2 (bottom boot; -DflashBootFlag): the updater picks its layout by it. Sector erase (also several 0x30
 *                      in one erase window), chip erase (0x10) and word program act on the real pages. Each chip
 *                      keeps its own command state. Without this option, only page 0x1000 is decoded (as before).
 *  - -DflashImage=FILE write the whole 10 MB flash (0x10000000-0x109FFFFF) to FILE at exit, and on a power cut
 *                      (KxFwUpdate -DfwuPowerCut). Boot from it with -Dfw=FILE.
 */
public class KxFlash implements MemoryActivityListener, KxFastMem.Paged, KxState.Saveable {
    static final int BASE = 0x10000000, END = 0x10A00000;
    static final int NV_SIZE = 0x10000;                  // sectors 0-7, 8 KB each
    static KxFlash inst;
    static final boolean ALL = Boolean.getBoolean("flashAll") || Boolean.getBoolean("fwu");
    // CFI 0x4F (byte 0x9E) boot-sector flag: 2 = bottom boot, matching the firmware's own sector table (8 x 8 KB at
    // 0x10000000). The updater (0xC0001B4C) takes its top/uniform layout for 1, 4, 5. Was 4 [guess] before.
    static final int BOOT_FLAG = Integer.getInteger("flashBootFlag", 2);
    static final int CHIP2 = 0x10800000, NSEC = 0x87 + 35;

    final DebuggableMemory mem;
    final byte[][] pages = new byte[(END - BASE) >>> 16][];   // the real (readable) 64 KB pages
    final Set<Integer> persist = new TreeSet<>();
    File in, out;
    boolean dirty;
    int state;                                           // 0 read, 1/2 unlock, 3..5 erase unlock, 6 program, 7 autoselect, 8 cfi, 9 erase window
    int hookedStore = -1;                                // address of the STH that pcHook already completed (aflens fix)
    boolean autoselect, cfi;
    final int[] st2 = new int[2]; final boolean[] as2 = new boolean[2], cfi2 = new boolean[2];   // per-chip state (flashAll)
    int chip = 0;
    long erases, programs;
    final Map<Integer, int[]> stats = new TreeMap<>();   // sector -> {erases, programs}
    final int[] secStart = new int[NSEC], secSize = new int[NSEC];
    static final boolean LOG = !"false".equals(System.getProperty("flashLog"));
    /** -DflashHi=false: drop erase/program aimed outside the parameter page again (the r9 behaviour). */
    static final boolean HI = !"false".equals(System.getProperty("flashHi"));
    final Map<Integer, Integer> hiErase = new TreeMap<>(), hiProg = new TreeMap<>();   // sector -> count

    /**
     * Writes outside page 0x1000 (agent "debugmode"). The unlock cycles always land on 0x10000AAA/0x10000554,
     * but the erase confirm (30@sector) and the program data word go to the target address, which is on a
     * page this listener does not cover (covering the code pages would slow every fetch). The firmware's
     * RAM routines issue both with one STH: 0xC0000840 "sth r0,@r4" (erase confirm, copied from 0x100F25A4)
     * and 0xC000085C "sth r5,@r4" (program word, from 0x100F25C0). KxBoot calls this before the instruction
     * at those PCs runs; it completes the operation if the command state is waiting for it.
     */
    static void pcHook(int pc) {
        KxFlash f = inst;
        if (f == null || !HI) return;
        int a = KxDevices.cpu.getReg(4);
        if ((a >>> 16) == (BASE >>> 16) || a - BASE < 0 || a >= END) return;   // page 0x1000: the listener sees it
        if (pc == 0xC0000840 && f.state == 5 && (KxDevices.cpu.getReg(0) & 0xFF) == 0x30) {
            int s = f.sectorOf(a);
            if (s < 0) return;
            f.state = 0; f.erase(s); f.hookedStore = a;
            if (f.hiErase.merge(s, 1, Integer::sum) == 1 || LOG)
                System.out.printf("FLASH erase sector %d (%08X, %d KB, outside the parameter page) at step %d%n", s, f.secStart[s], f.secSize[s] >> 10, KxBoot.step);
        } else if (pc == 0xC000085C && f.state == 6) {
            f.state = 0; f.hookedStore = a;   // the STH itself must not be decoded again as a command cycle
            f.program(a, KxDevices.cpu.getReg(5) & 0xFFFF);
            f.hiProg.merge(f.sectorOf(a & ~1), 1, Integer::sum);
        }
    }

    KxFlash(DebuggableMemory mem) { this.mem = mem; }

    static void install(DebuggableMemory mem) throws Exception {
        KxFlash f = new KxFlash(mem);
        inst = f;
        for (int i = 0; i < 0x87; i++) {                 // the firmware's own sector table
            f.secStart[i] = mem.load32(0x105D8848 + 4 * i, null);
            f.secSize[i] = mem.load32(0x105D8A68 + 4 * i, null) * 2;
        }
        // chip 2: bottom-boot 16/8/8/32 KB then 31 x 64 KB, the sector walk of the updater's phase 2 (0xC0002056) [C sim]
        int[] c2 = {0x4000, 0x2000, 0x2000, 0x8000};
        for (int i = 0x87, a = CHIP2; i < NSEC; i++) { int sz = i - 0x87 < 4 ? c2[i - 0x87] : 0x10000; f.secStart[i] = a; f.secSize[i] = sz; a += sz; }
        if (ALL) System.out.println("FLASH flashAll: commands decoded on all pages of both chips (firmware update)");
        Class<?> am = Class.forName("com.nikonhacker.emu.memory.AbstractMemory");
        java.lang.reflect.Field rf = am.getDeclaredField("readableMemory"), wf = am.getDeclaredField("writableMemory");
        rf.setAccessible(true); wf.setAccessible(true);
        byte[][] r = (byte[][]) rf.get(mem), w = (byte[][]) wf.get(mem);
        byte[] sink = new byte[0x10000];
        for (int p = 0; p < f.pages.length; p++) {
            int pte = (BASE >>> 16) + p;
            if (r[pte] == null) { r[pte] = new byte[0x10000]; Arrays.fill(r[pte], (byte) 0xFF); }
            f.pages[p] = r[pte];
            w[pte] = sink;
        }
        for (String s : System.getProperty("flashSectors", "1,2,3,7").split(",")) if (!s.isBlank()) f.persist.add(Integer.parseInt(s.trim()));
        String fn = System.getProperty("flash");
        if (fn != null) {
            f.in = new File(fn);
            f.out = new File(System.getProperty("flashOut", fn));
            if (f.in.exists()) {
                byte[] img = Files.readAllBytes(f.in.toPath());
                for (int s : f.persist) {
                    int off = f.secStart[s] - BASE;
                    if (off + f.secSize[s] <= img.length) System.arraycopy(img, off, f.pages[off >>> 16], off & 0xFFFF, f.secSize[s]);
                }
                System.out.printf("FLASH loaded sectors %s from %s%n", f.persist, f.in);
            } else System.out.printf("FLASH %s does not exist: parameter sectors come from the firmware image%n", f.in);
        } else if (System.getProperty("flashOut") != null) f.out = new File(System.getProperty("flashOut"));
        String er = System.getProperty("flashErase");
        if (er != null) for (String s : er.split(",")) if (!s.isBlank()) { int k = Integer.parseInt(s.trim()); f.erase(k); System.out.printf("FLASH sector %d erased at start%n", k); }
        if (f.out != null) Runtime.getRuntime().addShutdownHook(new Thread(f::save));
        if (System.getProperty("flashImage") != null) Runtime.getRuntime().addShutdownHook(new Thread(() -> f.dumpAll("exit")));
        mem.addActivityListener(f);
        KxState.register("flash", f);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (!f.hiErase.isEmpty() || !f.hiProg.isEmpty())
{
                System.out.printf("FLASH outside the parameter page (never saved to -Dflash): erases per sector %s, programs per sector %s%n", f.hiErase, f.hiProg);
                Set<Integer> ss = new TreeSet<>(f.hiErase.keySet()); ss.addAll(f.hiProg.keySet());
                for (int sec : ss) {             // OUT/flash_sector_N.bin: the sector as the firmware left it
                    byte[] b = new byte[f.secSize[sec]];
                    for (int k = 0; k < b.length; k++) b[k] = f.page(f.secStart[sec] + k)[(f.secStart[sec] + k) & 0xFFFF];
                    File o = new File(KxBoot.OUT, String.format("flash_sector_%d_%08X.bin", sec, f.secStart[sec]));
                    try { Files.write(o.toPath(), b); System.out.println("FLASH wrote " + o); } catch (IOException e) { System.out.println("FLASH " + o + ": " + e); }
                }
            }
        }));
    }

    /** Only the parameter page (sectors 0-7) is decoded; stores to the other ROM pages land in the sink. */
    public boolean coversPage(int page) { return ALL ? page >= (BASE >>> 16) && page < (END >>> 16) : page == (BASE >>> 16); }
    // Snapshot: the sector contents travel with the memory pages; only the command state is ours.
    public void save(java.io.DataOutput o) throws IOException { o.writeInt(state); o.writeBoolean(autoselect); o.writeBoolean(cfi); o.writeBoolean(dirty); }
    public void load(java.io.DataInput i) throws IOException { state = i.readInt(); autoselect = i.readBoolean(); cfi = i.readBoolean(); dirty |= i.readBoolean(); }
    // (flashAll per-chip state is not in the snapshot: snapshots are taken between command sequences)

    int sectorOf(int a) {
        for (int i = 0; i < NSEC; i++) if ((a - secStart[i] & 0xFFFFFFFFL) < secSize[i]) return i;
        return -1;
    }

    byte[] page(int a) { return pages[(a - BASE) >>> 16]; }

    void erase(int s) {
        for (int a = secStart[s]; a < secStart[s] + secSize[s]; a++) page(a)[a & 0xFFFF] = (byte) 0xFF;
        stats.computeIfAbsent(s, k -> new int[2])[0]++;
        erases++;
        dirty = true;
    }

    void program(int a, int v) {
        a &= ~1;
        byte[] p = page(a);
        int o = a & 0xFFFF;
        int old = (p[o] & 0xFF) << 8 | (p[o + 1] & 0xFF);
        int nv = old & v;                                 // NOR: programming only clears bits
        if (nv != v && LOG) System.out.printf("FLASH program %08X: %04X over %04X gives %04X (not erased)%n", a, v, old, nv);
        p[o] = (byte) (nv >> 8); p[o + 1] = (byte) nv;
        int s = sectorOf(a);
        int[] st = stats.computeIfAbsent(s, k -> new int[2]);
        if (st[1]++ == 0 && LOG) System.out.printf("FLASH first program in sector %d (%08X) at step %d pc=%08X%n", s, a, KxBoot.step, KxDevices.cpu.pc);
        if (!persist.contains(s) && st[1] == 1 && !ALL) System.out.printf("FLASH warning: sector %d is not persisted (-DflashSectors)%n", s);
        programs++;
        dirty = true;
    }

    /** flashAll: switch the command state to the chip that address a belongs to. */
    void selectChip(int a) {
        if (!ALL) return;
        int c = (a & 0xFFFFFFFFL) >= CHIP2 ? 1 : 0;
        if (c == chip) return;
        st2[chip] = state; as2[chip] = autoselect; cfi2[chip] = cfi;
        chip = c; state = st2[c]; autoselect = as2[c]; cfi = cfi2[c];
    }

    static final long CMD_LOG = Long.getLong("flashCmdLog", 0);   // debug: log the first N command cycles
    long cmdLogged;
    void command(int a, int v) {
        if (cmdLogged < CMD_LOG) { cmdLogged++; System.out.printf("FLASH cmd %08X <- %02X (state %d chip %d) step %d pc=%08X%n", a, v & 0xFF, state, chip, KxBoot.step, KxDevices.cpu.pc); }
        selectChip(a);
        int off = a - BASE & 0xFFF;                       // the chip decodes A0..A10 for command cycles
        v &= 0xFF;
        if (state == 9) {                                 // sector-erase window: more 0x30 cycles add sectors
            state = 0;
            if (v == 0x30) { int s = sectorOf(a); if (s >= 0) { erase(s); if (LOG) System.out.printf("FLASH erase sector %d (%08X) +window at step %d pc=%08X%n", s, secStart[s], KxBoot.step, KxDevices.cpu.pc); } state = 9; return; }
        }
        if (state == 6) { state = 0; return; }            // handled in onStore16 (full word)
        if (v == 0xF0) { state = 0; autoselect = false; cfi = false; return; }
        switch (state) {
            case 0:
                if (v == 0xAA && off == 0xAAA) state = 1;
                else if (v == 0x98 && (off & 0xFF) == 0xAA) cfi = true;
                return;
            case 1: state = (v == 0x55 && off == 0x554) ? 2 : 0; return;
            case 2:
                state = 0;
                if (off != 0xAAA) return;
                if (v == 0xA0) state = 6;
                else if (v == 0x80) state = 3;
                else if (v == 0x90) autoselect = true;
                return;
            case 3: state = (v == 0xAA && off == 0xAAA) ? 4 : 0; return;
            case 4: state = (v == 0x55 && off == 0x554) ? 5 : 0; return;
            case 5:
                state = 0;
                if (v == 0x30) {
                    int s = sectorOf(a);
                    if (s >= 0) { erase(s); if (LOG) System.out.printf("FLASH erase sector %d (%08X) at step %d pc=%08X%n", s, secStart[s], KxBoot.step, KxDevices.cpu.pc); }
                    if (ALL) state = 9;
                } else if (v == 0x10) {
                    if (!ALL) System.out.println("FLASH chip erase ignored");
                    else {
                        int n = 0;
                        for (int k = 0; k < NSEC; k++) if ((chip == 1) == (secStart[k] >= CHIP2)) { erase(k); n++; }
                        System.out.printf("FLASH chip %d erase (%d sectors) at step %d pc=%08X%n", chip + 1, n, KxBoot.step, KxDevices.cpu.pc);
                    }
                }
                return;
        }
    }

    void save() {
        if (out == null || !dirty) { if (out != null) System.out.println("FLASH nothing programmed; " + out + " not written"); return; }
        try {
            byte[] img;
            if (out.exists() && out.length() == NV_SIZE) img = Files.readAllBytes(out.toPath());
            else { img = new byte[NV_SIZE]; for (int i = 0; i < NV_SIZE; i++) img[i] = page(BASE + i)[i & 0xFFFF]; }
            for (int s : persist) {
                int off = secStart[s] - BASE;
                if (off + secSize[s] <= NV_SIZE) System.arraycopy(pages[0], off, img, off, secSize[s]);
            }
            if (out.getParentFile() != null) out.getParentFile().mkdirs();
            Files.write(out.toPath(), img);
            System.out.printf("FLASH saved sectors %s to %s (erase/program counts per sector: %s)%n", persist, out, statString());

        } catch (IOException e) { System.out.println("FLASH save failed: " + e); }
    }

    /** Write the whole flash (10 MB) to -DflashImage, if given. */
    synchronized void dumpAll(String why) {
        String fn = System.getProperty("flashImage");
        if (fn == null) return;
        try (OutputStream o = new BufferedOutputStream(new FileOutputStream(fn))) {
            for (byte[] pg : pages) o.write(pg);
            System.out.printf("FLASH image (%s) written to %s: %d erases, %d word programs; per sector %s%n", why, fn, erases, programs, statString());
        } catch (IOException e) { System.out.println("FLASH image write failed: " + e); }
    }

    String statString() {
        StringBuilder sb = new StringBuilder();
        stats.forEach((k, v) -> sb.append(String.format("%d:%d/%d ", k, v[0], v[1])));
        return sb.toString().trim();
    }

    long idLogged;
    Integer idRead(int a) {
        int off = a - BASE & 0xFF;
        if (idLogged < CMD_LOG) { idLogged++; System.out.printf("FLASH id/cfi read %08X (autoselect %b cfi %b) pc=%08X%n", a, autoselect, cfi, KxDevices.cpu.pc); }
        if (autoselect) {                                 // Spansion S29GL064N-style IDs [guess: part not confirmed]
            switch (off) {
                case 0x00: return 0x0001;
                case 0x02: return 0x227E;
                case 0x1C: return 0x2210;
                case 0x1E: return 0x2200;
                default: return 0;
            }
        }
        if (cfi) {
            if (off == 0x20) return 0x51; if (off == 0x22) return 0x52; if (off == 0x24) return 0x59;
            if (off == 0x9E) return BOOT_FLAG;             // CFI 0x4F boot-sector flag, read by 0xC0000918 (updater phase 2)
            return 0;
        }
        return null;
    }

    public boolean matches(int a) { return ALL ? (a - BASE & 0xFFFFFFFFL) < (END - BASE) : (a >>> 16) == (BASE >>> 16); }
    public boolean isReadOnly() { return false; }
    public Byte onLoadData8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {
        if (!autoselect && !cfi) return null;
        Integer w = idRead(a & ~1); return w == null ? null : (byte) ((a & 1) == 0 ? w >> 8 : w);
    }
    public Integer onLoadData16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { if (ALL) selectChip(a); return (autoselect || cfi) ? idRead(a) : null; }
    public Integer onLoadData32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
        if (!autoselect && !cfi) return null;
        Integer h = idRead(a), l = idRead(a + 2); return h == null ? null : h << 16 | (l == null ? 0 : l);
    }
    public void onLoadInstruction8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {}
    public void onLoadInstruction16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
    public void onLoadInstruction32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
    public void onStore8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) { if (s != null) command(a, v & 0xFF); }
    public void onStore16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
        // aflens fix: with -DflashAll/-Dfwu this listener also sees the program-data / erase-confirm STH that pcHook
        // has just completed.  Decoding it again as a command cycle turned data such as xx98 at ...AA into CFI mode
        // (DQ7 polling then never ends) or xxAA at ...AAA into a first unlock cycle (the next word is lost).
        if (a == hookedStore) { hookedStore = -1; return; }
        selectChip(a);
        if (state == 6) { state = 0; program(a, v & 0xFFFF); return; }
        command(a, v & 0xFFFF);
    }
    public void onStore32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
        selectChip(a);
        if (state == 6) { state = 0; program(a, v >>> 16); return; }   // not used by the firmware
        command(a, v);
    }
}
