import com.nikonhacker.emu.memory.DebuggableMemory;
import com.nikonhacker.emu.memory.listener.MemoryActivityListener;

import java.io.*;
import java.nio.file.Files;
import java.util.*;

/**
 * Firmware-update support: what the K-x needs so that Pentax's own updater (MENU held at power-on, card with
 * FWDC206B.BIN) runs end to end in the simulator with the scripted body CPU. Notes: notes/kx-fwupdate.md.
 *
 * 1. Power-on strap [C body code, L wiring]. The body CPU's DSP power-up (body 0x8D4BE) reads sub-IC reg1 bit 0
 *    (MENU, active low) just before it releases DSP reset; with MENU held it makes P05.4 an output and drives it
 *    high (body 0x8D4F4 -> 0x8B744(1) DDR05.4, 0x8B722(1) PDR05.4). The DSP samples its pins at 0x1039CAC0
 *    (about step 3.7M), long before the CPUCOM driver starts:
 *       0x1039D838: GPIO 0x5A3 bit 6 low  -> service path (KB492*.BIN debug/adjust files)            [C]
 *       0x1039D84C: GPIO 0x5A8 bit 0 high (= body P05.4)                                               [C read, L net]
 *       0x1039D860: GPIO 0x5A7 bit 2 low  (= body P04.1, the CPUCOM ACK line; body link pins not set yet)[C read, L level]
 *    5A8.0 high and 5A7.2 low -> customer path: FWDC206D/C/B.BIN handlers 0x1039D1AA/31A/4C0.
 *    Everything here is opt-in: -Dfwu=true (also switches KxFlash to -DflashAll). The strap then follows the
 *    scenario's "hold-at-boot MENU" (or -DfwuStrap=true/false).
 *    NOTE: the default kx-stubs.txt line "5A3 A0" holds 0x5A3 bit 6 low = the SERVICE strap; the customer
 *    updater needs a stub file with "5A3 E0".
 *
 * 2. Update link = body side of phase 1/2 [C DSP code 0x1037BA76/BC0A/BD04, 0x1039DB86/DC64/DCCA; body RAM code
 *    0xFC3E8/0xFC538]. Same serial port and ACK line as CPUCOM, but the DSP's per-byte "ready" is GPIO 0x5A8.0
 *    (body P05.4) instead of 0x5A7.6, plus a block handshake: DSP 0x5A7.4 (body P03.3) "block start", body
 *    P04.3 -> DSP 0x5A7.0 (INT0 level) "ready". Until the first byte, ACK (0x5A7.2) shows the battery state
 *    (low = OK, checked by 0x1039D9F6 right after the handshake; -DfwuBatteryLow=true reports low) [L]. The byte
 *    "ready" line is 0x5A7.6 for message frames and 0x5A8.0 for the bulk frames (the link switches pin sets in
 *    0x1037B64C/0x1037B6F4) [C pin log]. Bytes: DSP loads TDR and raises 5A8.0 -> body clocks the byte
 *    and pulls ACK (5A7.2) low -> DSP drops 5A8.0 -> body releases ACK. Frames:
 *       message   (0x1037BA76): cmd, size, max(out,in) data - as CPUCOM. DSP cmd 00 asks for a body message:
 *                 4E version (0x1039DA5E, before the prompt) or 41 switches (0x1039DAF2, the YES/NO prompt).
 *       write     (0x1037BC0A): F0 + 0x2000 bytes, between block start (5A7.4 up, wait 5A7.0 up) and block end
 *                 (5A7.4 down, wait 5A7.0 down = body has programmed it). 64 blocks = the 512 KB body image.
 *       read      (0x1037BD04): DSP sends 00, body answers F0, then 0x80000 bytes of its flash (verify).
 *    The body flash is modelled as a 512 KB image (start: -DbodyFw / ~/pentax-kx-hacks/fw/kx103_bodycpu.bin; -DfwuBodyOut=FILE
 *    writes it at exit). The body keeps its adjustment area 0xF8000-0xFBFFF [L: the DSP's verify 0x1039D9B0 skips
 *    exactly that window and the body receiver merges it from RAM 0x35000/0x38000].
 *
 * 3. Phase 2 (DSP flash) needs no body: KxFlash handles all sectors when -DflashAll=true (see KxFlash).
 *
 * Options: -DfwuLog=true (byte log), -DfwuBlockDelay=STEPS (body programming time per 8 KB block, default 2M),
 *          -DfwuPowerCut=STEP (stop the run at this step: power cut; dumps the flash first, see KxFlash.dumpAll).
 */
public class KxFwUpdate implements MemoryActivityListener, KxFastMem.Paged, KxState.Saveable {
    static KxFwUpdate inst;
    static boolean strap;          // MENU held at power-on
    static boolean decided;        // strap decided (first tick)
    static boolean link;           // update link active (body in update mode)
    static final boolean LOG = Boolean.getBoolean("fwuLog");
    static final long BLOCK_DELAY = Long.getLong("fwuBlockDelay", 2_000_000);
    static final long POWER_CUT = Long.getLong("fwuPowerCut", -1);
    static final boolean BATTERY_LOW = Boolean.getBoolean("fwuBatteryLow");   // body reports a low battery (test the BATTERY LOW path)

    int dsp5a8;                    // last value the DSP stored to 0x5A8
    // byte/frame state
    int frameType;                 // 0 idle, 1 message, 2 write, 3 read
    int idx;                       // byte index within the frame
    int msgOutSize, msgInSize; int[] msg;
    final byte[] blockBuf = new byte[0x2000];
    int blockFill, blocksDone, readPos;
    boolean versionSent, readbackPending;
    long lastByte;
    // body flash
    final byte[] bodyFlash = new byte[0x80000];
    final int keepFrom = 0x78000, keepTo = 0x7C000;   // body adjustment area (flash 0xF8000-0xFBFFF)
    final Set<Integer> blocksWritten = new TreeSet<>();
    long bytesIn, bytesOut;
    int[] last41;
    String bodyFwPath;

    /** -Dfwu=true: the whole model (strap, update link, and KxFlash's all-sector flash). Off = baseline behaviour. */
    static final boolean ON = Boolean.getBoolean("fwu");

    static void install(DebuggableMemory mem) throws IOException {
        if (!ON) return;
        inst = new KxFwUpdate();
        inst.bodyFwPath = System.getProperty("bodyFw", System.getProperty("user.home") + "/xpan/fw/kx103_bodycpu.bin");
        File f = new File(inst.bodyFwPath);
        if (f.exists()) { byte[] b = Files.readAllBytes(f.toPath()); System.arraycopy(b, 0, inst.bodyFlash, 0, Math.min(b.length, 0x80000)); }
        mem.addActivityListener(inst);
        KxState.register("fwupdate", inst);
        String out = System.getProperty("fwuBodyOut");
        if (out != null) Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { Files.write(new File(out).toPath(), inst.bodyFlash); System.out.printf("FWUPDATE body flash written to %s (%d blocks programmed: %s)%n", out, inst.blocksWritten.size(), inst.blocksWritten); }
            catch (IOException e) { System.out.println("FWUPDATE body flash save failed: " + e); }
        }));
    }

    /** From KxBoot.tickDevices (every 4096 DSP instructions). */
    static void tick() {
        if (inst == null) return;
        if (!decided) {
            decided = true;
            String p = System.getProperty("fwuStrap");
            strap = p != null ? Boolean.parseBoolean(p) : KxInput.held.contains(KxInput.Button.MENU);
            if (strap) {
                KxBoot.bodyCpu.ackLow = !BATTERY_LOW;          // 0x5A7.2 reads 0 (strap; then battery OK)
                System.out.printf("FWUPDATE strap: MENU held at power-on -> GPIO 0x5A8.0 = 1, 0x5A7.2 = 0 (step %d)%n", KxBoot.step);
            }
        }
        if (strap && !link && KxBoot.bodyCpu.frames > 0) {      // normal CPUCOM traffic: the body left update-wait
            strap = false;
            KxBoot.bodyCpu.ackLow = false;
            System.out.printf("FWUPDATE strap released at step %d (normal CPUCOM started)%n", KxBoot.step);
        }
        if (inst != null && link) inst.pending();
        if (POWER_CUT >= 0 && KxBoot.step >= POWER_CUT) powerCut();
    }

    static void powerCut() {
        System.out.printf("FWUPDATE POWER CUT at step %d pc=%08X%n", KxBoot.step, KxDevices.cpu.pc);
        if (KxFlash.inst != null) KxFlash.inst.dumpAll("power cut");
        System.out.flush();
        Runtime.getRuntime().halt(3);        // no shutdown hooks: nothing else gets written, as with a real power cut
    }

    // ---- delayed body pin changes ---------------------------------------------------------------
    long readyAt = -1; int readyLevel;
    void pending() {
        if (readyAt >= 0 && KxBoot.step >= readyAt) {
            readyAt = -1;
            KxBoot.bodyCpu.setExt(0, readyLevel);
        }
    }
    void ready(int level, long delay) { readyLevel = level; readyAt = KxBoot.step + delay; }

    // ---- DSP GPIO 0x5A7 (hook from KxDevices.BodyCpu.write) -------------------------------------
    /** Returns true when the update link owns the write (the normal CPUCOM model must not react). */
    static boolean dsp5A7(int old, int now) {
        if (inst == null || !strap) return false;
        return inst.on5A7(old, now);
    }
    boolean on5A7(int old, int now) {
        if (LOG && ((old ^ now) & 0xFF) != 0) System.out.printf("FWUPDATE step=%d pc=%08X DSP 0x5A7 %02X -> %02X%n", KxBoot.step, KxDevices.cpu.pc, old, now);
        boolean b4 = (now & 0x10) != 0, was4 = (old & 0x10) != 0;
        if (!link) {
            if (b4 && !was4 && (dsp5a8 & 1) != 0 && KxBoot.bodyCpu.frames == 0) {
                link = true;
                System.out.printf("FWUPDATE step=%d body enters update mode (DSP 0x5A8.0 and 0x5A7.4 high); body flash %s%n", KxBoot.step, bodyFwPath);
                ready(1, 100_000);
            }
            return link;
        }
        boolean b6 = (now & 0x40) != 0, was6 = (old & 0x40) != 0;
        if (b6 != was6) reqEdge(b6, "5A7.6");   // message frames use the CPUCOM REQ line (link pin set 0, 0x1037B64C)
        if (b4 && !was4) {                       // block start
            ready(1, 50_000);
        } else if (!b4 && was4) {                // block end: program what arrived
            long d = 50_000;
            if (frameType == 2) { d = programBlock(); frameType = 0; }
            ready(0, d);
        }
        return true;
    }

    // ---- DSP GPIO 0x5A8 ------------------------------------------------------------------------
    public boolean coversPage(int page) { return page == 0; }
    public boolean matches(int a) { return a == 0x5A8; }
    public boolean isReadOnly() { return false; }
    public Byte onLoadData8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {
        if (strap && !link) return (byte) (v | 1);       // body P05.4 driven high (strap)
        return null;
    }
    public Integer onLoadData16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { return strap && !link ? v | 0x100 : null; }
    public Integer onLoadData32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { return null; }
    public void onLoadInstruction8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {}
    public void onLoadInstruction16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
    public void onLoadInstruction32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
    public void onStore8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) { store5A8(v & 0xFF); }
    public void onStore16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { store5A8(v >> 8 & 0xFF); }
    public void onStore32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { store5A8(v >>> 24); }

    void store5A8(int v) {
        int old = dsp5a8; dsp5a8 = v;
        if (!strap) return;
        boolean rise = (old & 1) == 0 && (v & 1) != 0, fall = (old & 1) != 0 && (v & 1) == 0;
        if (LOG && (rise || fall) && (!link || frameType != 2 && frameType != 3 || idx < 4))
            System.out.printf("FWUPDATE step=%d pc=%08X DSP 0x5A8.0 %s%n", KxBoot.step, KxDevices.cpu.pc, rise ? "up" : "down");
        if (!link) return;
        if (rise || fall) reqEdge(rise, "5A8.0");
    }

    /** DSP byte-ready line edge (0x5A7.6 or 0x5A8.0, whichever pin set the link uses). */
    void reqEdge(boolean rise, String pin) {
        KxDevices.FrSerialStub sio = KxBoot.bodyCpu.sio;
        int port = KxBoot.bodyCpu.port;
        if (rise) {                               // body clocks one byte (CSIO master), then ACK low
            int out = sio.lastTx[port];
            int in = exchange(out);
            sio.receive(port, in);
            KxBoot.bodyCpu.ackLow = true;
            if (LOG && (frameType == 1 || idx <= 3)) System.out.printf("FWUPDATE step=%d byte via %s: DSP %02X body %02X (frame %d idx %d)%n", KxBoot.step, pin, out, in, frameType, idx);
        } else {
            KxBoot.bodyCpu.ackLow = false;
        }
    }

    // ---- frame layer ---------------------------------------------------------------------------
    int exchange(int out) {
        long now = KxBoot.step;
        if (frameType != 0 && now - lastByte > 20_000_000L) {     // stale partial frame
            System.out.printf("FWUPDATE step=%d partial frame type %d dropped after %d bytes%n", now, frameType, idx);
            frameType = 0;
        }
        lastByte = now;
        bytesIn++;
        if (frameType == 0) {                     // first byte of a frame
            idx = 0;
            if (out == 0xF0) {
                frameType = 2; blockFill = 0;
                if (readbackPending || blocksDone >= 64) { blocksDone = 0; readbackPending = false; }
                idx = 1;
                if (blocksDone == 0) System.out.printf("FWUPDATE step=%d phase 1: body flash write starts (8 KB blocks)%n", now);
                return 0xF0;
            }
            if (out == 0x00 && readbackPending) {
                frameType = 3; readPos = 0; idx = 1;
                System.out.printf("FWUPDATE step=%d phase 1: body flash read-back (verify) starts%n", now);
                return 0xF0;
            }
            frameType = 1;
            msg = nextMessage();
            idx = 1;
            if (LOG || msg[0] == 0x4E) System.out.printf("FWUPDATE step=%d message: DSP cmd %02X, body answers %s%n", now, out, hex(msg));
            return msg[0];
        }
        switch (frameType) {
            case 1: {
                int i = idx++;
                if (i == 1) { msgOutSize = out; msgInSize = msg.length - 1; int r = msgInSize; checkEnd(); return r; }
                int r = i - 1 < msg.length ? msg[i - 1] : 0;
                checkEnd();
                return r;
            }
            case 2: {
                if (blockFill < blockBuf.length) blockBuf[blockFill++] = (byte) out;
                idx++;
                return 0;
            }
            case 3: {
                int r = readPos < bodyFlash.length ? bodyFlash[readPos] & 0xFF : 0;
                readPos++; idx++;
                if (readPos >= 0x80000) {
                    frameType = 0; readbackPending = false;
                    System.out.printf("FWUPDATE step=%d phase 1: read-back done (%d bytes)%n", now, readPos);
                }
                return r;
            }
        }
        return 0;
    }
    void checkEnd() { if (idx >= 2 + Math.max(msgOutSize, msgInSize)) frameType = 0; }

    int[] nextMessage() {
        int[] m;
        while ((m = KxBoot.bodyCpu.queue.poll()) != null) if (m.length == 11 && m[0] == 0x41) last41 = m;   // KxInput's switch frames
        if (!versionSent) {
            versionSent = true;
            int[] v = new int[8]; v[0] = 0x4E;
            for (int i = 0; i < 7; i++) v[1 + i] = bodyFlash[0x7FBF8 + i] & 0xFF;   // body version at flash 0xFFBF8 (the 4E payload)
            return v;
        }
        if (last41 == null) last41 = new int[]{0x41, 0xFF, 0x10, 0xFF, 0x12, 0x01, 0x2E, 0x40, 0xE6, 0x00, 0x00};
        int[] r = last41.clone();
        // The update prompt (0x1039D77C) reads its keys from the body's 41 frame (tables 0x105DB23C..), not from the
        // DSP GPIO pad: b0.2 = main switch (P08.2, 1 = OFF -> abort; the real body sends FB/FA when on, the scripted
        // cpu-msgs FF), b0.6 = OK, b2.3 = UP (YES), b2.2 = DOWN (NO), b2.1/b2.0 = LEFT/RIGHT. Active low.
        r[1] &= ~0x04;
        Set<KxInput.Button> h = KxInput.held;
        if (h.contains(KxInput.Button.OK)) r[1] &= ~0x40;
        if (h.contains(KxInput.Button.UP)) r[3] &= ~0x08;
        if (h.contains(KxInput.Button.DOWN)) r[3] &= ~0x04;
        if (h.contains(KxInput.Button.LEFT)) r[3] &= ~0x02;
        if (h.contains(KxInput.Button.RIGHT)) r[3] &= ~0x01;
        return r;
    }

    /** Block end: program the 8 KB block (body erases/programs; the adjustment window is kept). Returns busy time. */
    long programBlock() {
        int b = blocksDone;
        if (b >= 64) { System.out.printf("FWUPDATE step=%d extra block ignored%n", KxBoot.step); return 50_000; }
        int base = b * 0x2000, kept = 0;
        for (int i = 0; i < 0x2000; i++) {
            int a = base + i;
            if (a >= keepFrom && a < keepTo) { kept++; continue; }
            bodyFlash[a] = i < blockFill ? blockBuf[i] : (byte) 0xFF;
        }
        blocksWritten.add(b);
        blocksDone++;
        if (LOG || b == 0 || b == 63 || kept > 0)
            System.out.printf("FWUPDATE step=%d body block %d (0x%05X-0x%05X) programmed, %d bytes received%s%n", KxBoot.step, b,
                    0x80000 + base, 0x80000 + base + 0x1FFF, blockFill, kept > 0 ? ", adjustment area kept" : "");
        if (blocksDone == 64) {
            readbackPending = true;
            System.out.printf("FWUPDATE step=%d phase 1: all 64 blocks programmed%n", KxBoot.step);
        }
        return BLOCK_DELAY;
    }

    static String hex(int[] m) { StringBuilder s = new StringBuilder(); for (int x : m) s.append(String.format("%02X ", x)); return s.toString().trim(); }

    // ---- save-state ----------------------------------------------------------------------------
    public void save(DataOutput o) throws IOException {
        o.writeBoolean(strap); o.writeBoolean(decided); o.writeBoolean(link); o.writeInt(dsp5a8);
        o.writeInt(frameType); o.writeInt(idx); o.writeInt(blockFill); o.writeInt(blocksDone); o.writeInt(readPos);
        o.writeBoolean(versionSent); o.writeBoolean(readbackPending); o.write(bodyFlash); o.write(blockBuf);
    }
    public void load(DataInput i) throws IOException {
        strap = i.readBoolean(); decided = i.readBoolean(); link = i.readBoolean(); dsp5a8 = i.readInt();
        frameType = i.readInt(); idx = i.readInt(); blockFill = i.readInt(); blocksDone = i.readInt(); readPos = i.readInt();
        versionSent = i.readBoolean(); readbackPending = i.readBoolean(); i.readFully(bodyFlash); i.readFully(blockBuf);
    }
}
