import com.nikonhacker.disassembly.fr.FrCPUState;
import com.nikonhacker.emu.memory.DebuggableMemory;
import com.nikonhacker.emu.memory.listener.MemoryActivityListener;

import java.io.PrintStream;
import java.time.LocalDateTime;
import java.util.*;

/** K-x specific device models for the boot harness. */
public class KxDevices {

    static FrCPUState cpu;
    static PrintStream log = System.out;

    /** Base class: a device occupying [base, base+size). Only loads/stores we care about are overridden. */
    static abstract class Device implements MemoryActivityListener {
        final int base, size;
        Device(int base, int size) { this.base = base; this.size = size; }
        public boolean matches(int a) { return (a - base & 0xFFFFFFFFL) < size; }
        public boolean isReadOnly() { return false; }
        Integer read(int off, int width) { return null; }
        void write(int off, int value, int width) {}
        public Byte onLoadData8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) { Integer r = read(a - base, 8); return r == null ? null : (byte) (int) r; }
        public Integer onLoadData16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { return read(a - base, 16); }
        public Integer onLoadData32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { return read(a - base, 32); }
        public void onLoadInstruction8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onStore8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) { write(a - base, v & 0xFF, 8); }
        public void onStore16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { write(a - base, v & 0xFFFF, 16); }
        public void onStore32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { write(a - base, v, 32); }
    }

    // ------------------------------------------------------------------------------------
    /** I2C slave on the bus. */
    interface I2cSlave {
        int address7();
        void start(boolean read);
        boolean write(int b);   // returns ACK
        int read();
        void stop();
        String name();
    }

    /**
     * Ricoh-style RTC at 7-bit address 0x32 (bytes 0x64 write / 0x65 read).
     * The first byte after a write address is the register pointer in the upper nibble.
     * Registers 0-6: seconds, minutes, hours, weekday, day, month, year (BCD).
     */
    static class RicohRtc implements I2cSlave {
        final int[] reg = new int[16];
        int ptr; boolean expectPtr;
        RicohRtc() {
            String fixed = System.getProperty("rtcTime");   // -DrtcTime=2026-11-05T12:00:00: fixed time, for runs that must repeat exactly
            LocalDateTime t = fixed != null ? LocalDateTime.parse(fixed) : LocalDateTime.now();
            reg[0] = bcd(t.getSecond()); reg[1] = bcd(t.getMinute()); reg[2] = bcd(t.getHour());
            reg[3] = t.getDayOfWeek().getValue() % 7; reg[4] = bcd(t.getDayOfMonth());
            reg[5] = bcd(t.getMonthValue()); reg[6] = bcd(t.getYear() % 100);
            reg[0xE] = 0x20;   // 24-hour mode
            // Control 2 bit 5 = /XST: 1 = oscillator ran, time valid (the Date Adjustment screen writes 0x20 here).
            // Clock-get 0x10375FC4 rejects bit 4 set or bit 5 clear. -DrtcValid=false: factory-fresh clock.
            reg[0xF] = "false".equals(System.getProperty("rtcValid")) ? 0x00 : 0x20;
        }
        static int bcd(int v) { return (v / 10) << 4 | v % 10; }
        public int address7() { return 0x32; }
        public String name() { return "RTC"; }
        public void start(boolean read) { expectPtr = !read; }
        public boolean write(int b) {
            if (expectPtr) { ptr = (b >> 4) & 0xF; expectPtr = false; }
            else { reg[ptr] = b; ptr = (ptr + 1) & 0xF; }
            return true;
        }
        public int read() { int v = reg[ptr]; ptr = (ptr + 1) & 0xF; return v; }
        public void stop() {}
    }

    /**
     * Fujitsu FR I2C master (register layout as MB91xxx "I2C interface"):
     *  +0 IBCR  BER BEIE SCC MSS ACK GCAA INTE INT
     *  +1 IBSR  BB  RSC  AL  LRB TRX AAS  GRAL FBT
     *  +2 ITBA(16) +4 ITMK(16) +6 ISMK +7 ISBA +9 IDAR +A ICCR
     * Transfers complete instantly: INT is set right after each byte.
     */
    static final boolean I2C_PREFETCH = Boolean.getBoolean("i2cPrefetch");
    static class FrI2c extends Device {
        final List<I2cSlave> slaves = new ArrayList<>();
        int ibcr, idar, iccr;
        boolean bb, lrb, trx, al;
        I2cSlave cur; boolean reading;
        StringBuilder txn = new StringBuilder();
        final String label;
        FrI2c(int base, String label) { super(base, 0x10); this.label = label; }

        Integer read(int off, int w) {
            switch (off) {
                case 0: return ibcr;
                case 1: return (bb ? 0x80 : 0) | (al ? 0x20 : 0) | (lrb ? 0x10 : 0) | (trx ? 0x08 : 0);
                case 9: return idar;
                case 0xA: return iccr;
            }
            return null;
        }

        void address(int a) {
            cur = null;
            for (I2cSlave s : slaves) if (s.address7() == (a >> 1)) cur = s;
            reading = (a & 1) != 0;
            trx = !reading;
            lrb = cur == null;
            txn.append(String.format(" S%02X%s", a, lrb ? "(nak)" : ""));
            if (cur != null) cur.start(reading);
            // Master receive: the first data byte is clocked in only when the firmware clears INT after the address
            // byte (INT-cleared branch below). Prefetching it here shifted every read by one register: the RTC's
            // control 2 arrived as the seconds byte, so the clock read as invalid. -Di2cPrefetch=true = old behaviour.
            if (cur != null && reading && I2C_PREFETCH) idar = cur.read();
        }

        void write(int off, int v, int w) {
            if (w == 16 && off == 0) { write(0, v >> 8, 8); write(1, v & 0xFF, 8); return; }
            switch (off) {
                case 9: idar = v & 0xFF; return;
                case 0xA: iccr = v & 0xFF; return;
                case 1: return;
                case 0: break;
                default: return;
            }
            int old = ibcr;
            boolean mssOld = (old & 0x10) != 0, mss = (v & 0x10) != 0, scc = (v & 0x20) != 0;
            ibcr = v & ~0x20;                                // SCC reads back 0
            if (!mssOld && mss) {                            // START
                bb = true; al = false; txn.setLength(0);
                address(idar);
                ibcr |= 0x01;
            } else if (mssOld && !mss) {                     // STOP
                if (cur != null) cur.stop();
                txn.append(" P");
                log.printf("I2C %s pc=%08X:%s%n", label, cpu.pc, txn);
                txn.setLength(0);
                bb = false; trx = false; cur = null;
                ibcr &= ~0x01;
            } else if (mss && scc) {                         // repeated START
                address(idar);
                ibcr |= 0x01;
            } else if (mss && (old & 1) != 0 && (v & 1) == 0) {   // INT cleared: next byte
                if (trx) {
                    lrb = cur == null || !cur.write(idar);
                    txn.append(String.format(" %02X", idar));
                } else {
                    if (I2C_PREFETCH) { txn.append(String.format(" <%02X", idar)); if (cur != null) idar = cur.read(); }
                    else { if (cur != null) idar = cur.read(); txn.append(String.format(" <%02X", idar)); }
                }
                ibcr |= 0x01;
            }
        }
    }

    // ------------------------------------------------------------------------------------
    /** Logs bytes written to the transmit data register of each FR serial port (0x64 + 0x10*n). */
    static class SerialTxLog implements MemoryActivityListener {
        final Map<Integer, StringBuilder> lines = new TreeMap<>();
        final Map<Integer, Integer> counts = new TreeMap<>();
        public boolean matches(int a) { return a >= 0x60 && a < 0xD0 && (a & 0xF) == 4 || a >= 0x60 && a < 0xD0 && (a & 0xF) == 5; }
        public boolean isReadOnly() { return true; }
        void tx(int port, int b) {
            counts.merge(port, 1, Integer::sum);
            if (port == 2) return;                       // CPUCOM: logged as frames by BodyCpu
            StringBuilder sb = lines.computeIfAbsent(port, k -> new StringBuilder());
            if (b == '\n' || sb.length() > 100) { flush(port); if (b == '\n') return; }
            sb.append(b >= 32 && b < 127 ? String.valueOf((char) b) : String.format("\\x%02X", b));
        }
        void flush(int port) {
            StringBuilder sb = lines.get(port);
            if (sb != null && sb.length() > 0) { log.printf("SIO%d pc=%08X: %s%n", port, cpu.pc, sb); sb.setLength(0); }
        }
        void flushAll() { new ArrayList<>(lines.keySet()).forEach(this::flush); }
        int port(int a) { return (a - 0x60) >> 4; }
        public Byte onLoadData8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) { return null; }
        public Integer onLoadData16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { return null; }
        public Integer onLoadData32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { return null; }
        public void onLoadInstruction8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onStore8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) { tx(port(a), v & 0xFF); }
        public void onStore16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { if ((a & 0xF) == 4) tx(port(a), v & 0xFF); }
        public void onStore32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
    }

    // ------------------------------------------------------------------------------------
    /**
     * Minimal FR multi-function serial ports 0..6 at 0x60 + 0x10*n, replacing the Nikon model
     * (which only supports clock-synchronous mode). Register map as in the Nikon emulator:
     *  +0 SCR +1 SMR +2 SSR +3 ESCR +4 RDR/TDR(16) +6 BGR1 +7 BGR0 +8 ISMK +9 ISBA +C FCR1 +D FCR0 +E FBYTE2 +F FBYTE1
     * Transmit is always ready (SSR TDRE|TBI), nothing is ever received.
     */
    static class FrSerialStub extends Device {
        FrSerialStub() { super(0x60, 0x70); }
        Integer read(int off, int w) {
            int r = off & 0xF;
            int port = off >> 4;
            if (w == 8 && r == 2) return 0x03 | (rdrf[port] ? 0x04 : 0);
            if (w == 16 && r == 2) return (0x03 | (rdrf[port] ? 0x04 : 0)) << 8;   // SSR:ESCR
            if (r == 4 || r == 5) { rdrf[port] = false; return rx[port]; }
            if (r == 0xE || r == 0xF) return 0;
            if (r == 0xC || r == 0xD) {                     // FCR1:FCR0, FDRQ (FCR1 bit 2) = TX FIFO wants data
                Integer cur = stored.get(off & ~1);
                int v = (cur == null ? 0 : cur) | 0x0400;
                return w == 16 ? v : (r == 0xC ? v >> 8 : v & 0xFF);
            }
            return null;
        }
        final Map<Integer, Integer> stored = new HashMap<>();
        final int[] rx = new int[7], lastTx = new int[7];
        final boolean[] rdrf = new boolean[7];
        /** Called by a peer (e.g. the fake body CPU) to complete one clocked byte exchange. */
        void receive(int port, int b) { rx[port] = b & 0xFF; rdrf[port] = true; }
        com.nikonhacker.emu.memory.DebuggableMemory mem;
        /** Reply byte for clock-synchronous master transfers on port p (no device model yet). */
        int masterReply(int port, int tx) { return 0x00; }
        void write(int off, int v, int w) {
            int r = off & 0xF;
            if (r == 4 && w == 16) lastTx[off >> 4] = v & 0xFF;
            if (r == 5 && w == 8) lastTx[off >> 4] = v & 0xFF;
            if ((r == 4 && w == 16) || (r == 5 && w == 8)) {
                int port = off >> 4, base = 0x60 + 0x10 * port;
                if (mem != null) {
                    int scr = mem.loadUnsigned8(base, null), smr = mem.loadUnsigned8(base + 1, null);
                    boolean csio = ((smr >> 5) & 7) == 2, master = (scr & 0x40) == 0;
                    if (csio && master) receive(port, masterReply(port, v & 0xFF));   // SPI master: a byte comes back per byte sent
                }
            }
            if (r == 0xC && w == 16) stored.put(off, v);
            if (r == 0xC && w == 8) stored.merge(off, v << 8, (a, b) -> (a & 0xFF) | b);
            if (r == 0xD && w == 8) stored.merge(off & ~1, v, (a, b) -> (a & 0xFF00) | b);
        }
    }

    // ------------------------------------------------------------------------------------
    /**
     * SD host controller (standard SDHCI register map) at 0x67000000.
     * For now: no card inserted. Software-reset bits self-clear, the internal clock reports stable.
     */
    static class Sdhci extends Device {
        final Map<Integer, Integer> regs = new HashMap<>();   // byte-addressed shadow
        boolean cardPresent = false;
        Sdhci(int base) { super(base, 0x100); }
        int b(int off) { return regs.getOrDefault(off, 0); }
        int byteRead(int off) {
            switch (off) {
                case 0x24: return 0;
                case 0x25: return (cardPresent ? 0x07 : 0x02) | 0x08;  // bit16 inserted, bit17 stable, bit18 CD level, bit19 WP=1 (writable)
                case 0x26: return 0xF0;                                // DAT[3:0] high
                case 0x27: return 0x01;                                // CMD line high
                case 0x2D: return b(0x2D) | ((b(0x2D) & 1) << 1);      // clock: internal clock stable when enabled
                case 0x2F: return 0;                                   // software reset done
                case 0x30: case 0x31: case 0x32: case 0x33: return 0;  // no interrupts pending
                case 0x40: return 0xB2; case 0x41: return 0x0F; case 0x42: return 0xE0; case 0x43: return 0x00;  // capabilities (3.3V etc.)
            }
            return b(off);
        }
        Integer read(int off, int w) {
            int n = w / 8, v = 0;
            for (int i = 0; i < n; i++) v = v << 8 | byteRead(off + i);
            return v;
        }
        void write(int off, int v, int w) {
            int n = w / 8;
            for (int i = 0; i < n; i++) regs.put(off + i, (v >>> (8 * (n - 1 - i))) & 0xFF);
        }
    }

    // ------------------------------------------------------------------------------------
    /**
     * Fake body CPU on the CPUCOM link (serial port 2, CSIO slave on the DSP side).
     * GPIO 0x5A7: bit 6 = DSP "byte ready" (out), bit 2 = CPU ACK / request (in, active low, also INT2).
     * 4-phase handshake per byte: DSP loads TDR and raises bit 6 -> we clock the byte (reply into RDR,
     * RDRF=1) and pull ACK low -> DSP reads RDR and drops bit 6 -> we release ACK high.
     * Frame: cmd, size, then max(out,in) data bytes. Replies come from respond().
     */
    static class BodyCpu extends Device {
        final FrSerialStub sio; final int port = 2;
        int pdr = 0x90; boolean ackLow = false; long ackLowSince;
        final List<Integer> frameOut = new ArrayList<>(), frameIn = new ArrayList<>();
        long lastByteStep;
        String lastLine = ""; int repeats;
        com.nikonhacker.emu.peripherials.interruptController.fr.FrInterruptController ic;
        boolean requesting;
        long lastActivity;
        BodyCpu(FrSerialStub sio) { super(0x5A7, 1); this.sio = sio; }
        int frames;
        /** Byte handshake: pin level only. (Real hardware would also latch INT2 edges; the DSP masks INT2 while it drives a frame.) */
        void setAck(boolean low) { ackLow = low; }
        /** Attention request: pin low and an INT2 edge. */
        void setRequest(boolean low) {
            ackLow = low;
            if (ic != null) ic.setExternalInterruptChannelValue(2, low ? 0 : 1);
        }
        /** Called periodically: if we have something to say and the link is idle, request attention. */
        void tick() {
            for (int i = 0; i < timed.size(); i++)
                if (timed.get(i)[0] >= 0 && KxBoot.step >= timed.get(i)[0]) {
                    int[] m = timedMsgs.get(i); timed.get(i)[0] = -1;
                    if (m.length > 0 && m[0] < 0) { action(m); continue; }
                    queue.add(m);
                    log.printf("CPUCOM queued timed message %02X at step %d%n", m[0], KxBoot.step);
                }
            if (!requesting && frames > 0 && !queue.isEmpty() && frameOut.isEmpty() && (pdr & 0x40) == 0 && !ackLow
                    && KxBoot.step - lastActivity > 2_000_000) {
                requesting = true;
                log.printf("CPUCOM body CPU requests attention (INT2) step=%d, %d queued%n", KxBoot.step, queue.size());
                if (ic != null) { ic.setExternalInterruptChannelValue(2, 0); ic.setExternalInterruptChannelValue(2, 1); }  // rising edge (ELVR ch2 = rising)
                requesting = false;
            }
        }
        /** 0x5A7 bits that are body-driven inputs besides ACK: bit -> external interrupt line whose level it shows. */
        static final int[][] PIN_LINES = {{0, 0}};   // 0x5A7.0 = INT0 level (pin object 0x80653BE4: port 0x5A7, mask 0x01)
        Integer read(int off, int w) {
            int v = (pdr & ~0x04) | (ackLow ? 0 : 0x04);
            for (int[] pl : PIN_LINES) v = (v & ~(1 << pl[0])) | (extLevel[pl[1]] << pl[0]);
            return v;
        }
        void write(int off, int v, int w) {
            int old = pdr; pdr = v & 0xFF;
            if (KxFwUpdate.dsp5A7(old, pdr)) return;   // firmware updater link (MENU held at power-on): not CPUCOM
            if (((old ^ pdr) & ~0x40) != 0) checkWhens(old, pdr);
            if (((old ^ pdr) & 0x80) != 0 && KxRelease.inst != null) KxRelease.inst.pin(old, pdr);   // DSP ready line (release sequencer)
            boolean rise = (old & 0x40) == 0 && (pdr & 0x40) != 0, fall = (old & 0x40) != 0 && (pdr & 0x40) == 0;
            if (rise) {
                lastByteStep = KxBoot.step;
                int out = sio.lastTx[port];
                int in = respond(frameOut.size(), out);
                frameOut.add(out); frameIn.add(in);
                sio.receive(port, in);
                if (frameOut.size() >= 2 && frameOut.size() >= 2 + Math.max(frameOut.get(1), frameIn.get(1))) endFrame();
                requesting = false;
                lastActivity = KxBoot.step;
                setAck(true);                      // byte taken: ACK low
            } else if (fall) {
                lastActivity = KxBoot.step;
                setAck(false);                     // DSP done with the byte: release ACK
            }
        }
        /** Messages the body CPU will send, piggybacked on DSP transactions (cmd, data...). */
        final Deque<int[]> queue = new ArrayDeque<>();
        int[] cur;
        /** Auto-replies: DSP command -> message the CPU answers with (lines "on CC: CMD DATA..."). */
        final Map<Integer, int[]> autoReply = new HashMap<>();
        final Map<Integer, List<int[]>> after = new HashMap<>();
        final List<long[]> timed = new ArrayList<>();
        final List<int[]> timedMsgs = new ArrayList<>();
        void loadMessages(java.io.File f) throws java.io.IOException {
            if (!f.exists()) return;
            for (String line : java.nio.file.Files.readAllLines(f.toPath())) {
                String l = line.replaceAll("#.*", "").trim();
                if (l.isEmpty()) continue;
                if (l.startsWith("at ")) {             // "at STEP: CMD DATA..." queue once the instruction count reaches STEP
                    String[] t = l.substring(3).split(":");
                    timed.add(new long[]{Long.parseLong(t[0].trim())});
                    timedMsgs.add(parseMsg(t[1]));
                    continue;
                }
                if (l.startsWith("after ")) {          // "after CC [+DELAY]: CMD DATA..." queue when the DSP sends CC (DELAY steps later)
                    String[] t = l.substring(6).split(":");
                    String[] h = t[0].trim().split("\\s*\\+\\s*");
                    int[] m = parseMsg(t[1]);
                    if (h.length > 1) m = withDelay(m, Long.parseLong(h[1].trim()));
                    after.computeIfAbsent(Integer.parseInt(h[0].trim(), 16), k -> new ArrayList<>()).add(m);
                    continue;
                }
                if (l.startsWith("when ")) {           // "when 5A7.B=V [@MINSTEP] [+DELAY]: ACTION" fire once when the DSP drives GPIO 0x5A7 bit B to V
                    String[] t = l.substring(5).split(":");
                    long min = 0;
                    if (t[0].contains("@")) { String[] q = t[0].split("@"); String[] r = q[1].trim().split("\\s+", 2); min = Long.parseLong(r[0]); t[0] = q[0] + (r.length > 1 ? r[1] : ""); }
                    whenMin.add(min);
                    String[] h = t[0].trim().split("\\s*\\+\\s*");
                    String[] c = h[0].replace("5A7.", "").split("=");
                    int[] m = parseMsg(t[1]);
                    long d = h.length > 1 ? Long.parseLong(h[1].trim()) : 0;
                    whens.add(new long[]{Integer.parseInt(c[0].trim()), Integer.parseInt(c[1].trim()), d, 0});
                    whenMsgs.add(m);
                    continue;
                }
                if (l.startsWith("on ")) {
                    String[] t = l.substring(3).split(":");
                    String[] b = t[1].trim().split("\\s+");
                    int[] m = new int[b.length];
                    for (int k = 0; k < b.length; k++) m[k] = Integer.parseInt(b[k], 16);
                    autoReply.put(Integer.parseInt(t[0].trim(), 16), m);
                    continue;
                }
                String[] t = l.split("\\s+");
                int[] m = new int[t.length];
                for (int k = 0; k < t.length; k++) m[k] = Integer.parseInt(t[k], 16);
                queue.add(m);
            }
            log.println("body CPU messages queued: " + queue.size());
        }

        // ---- script extension (release agent): pin/interrupt actions, delays, GPIO triggers ----------------
        /** DSP-side input lines driven by the body: external interrupt channel -> level (INT0 = exposure/X line). */
        final int[] extLevel = new int[8];
        final List<long[]> whens = new ArrayList<>();       // {bit, value, delay, fired}
        final List<int[]> whenMsgs = new ArrayList<>();
        final List<Long> whenMin = new ArrayList<>();
        /** Hook for content-dependent replies: (DSP cmd, DSP data) -> reply message or null. */
        java.util.function.BiFunction<Integer, int[], int[]> dynamicReply;
        static final int ACT_INT = -1, ACT_DELAY = -2, ACT_LOG = -3;
        /** "int N V" (set external interrupt line N to level V), "pulse N" (0 -> 1 -> 0), else hex CMD DATA. */
        static int[] parseMsg(String txt) {
            String[] b = txt.trim().split("\\s+");
            if (b[0].equals("int")) return new int[]{ACT_INT, Integer.parseInt(b[1]), Integer.parseInt(b[2])};
            if (b[0].equals("pulse")) return new int[]{ACT_INT, Integer.parseInt(b[1]), 2};
            int[] m = new int[b.length];
            for (int k = 0; k < b.length; k++) m[k] = Integer.parseInt(b[k], 16);
            return m;
        }
        /** Wraps a message so that it is acted on DELAY steps after its trigger. */
        static int[] withDelay(int[] m, long d) {
            int[] r = new int[m.length + 2]; r[0] = ACT_DELAY; r[1] = (int) d; System.arraycopy(m, 0, r, 2, m.length); return r;
        }
        final List<long[]> pendingAt = new ArrayList<>(); final List<int[]> pendingMsg = new ArrayList<>();
        /** Perform an action message (negative first element) or queue a normal one. */
        void action(int[] m) {
            if (m[0] == ACT_DELAY) {
                timed.add(new long[]{KxBoot.step + (m[1] & 0xFFFFFFFFL)});
                timedMsgs.add(Arrays.copyOfRange(m, 2, m.length));
                return;
            }
            if (m[0] == ACT_INT) {
                int ch = m[1], v = m[2];
                if (v == 2) { setExt(ch, 0); setExt(ch, 1); setExt(ch, 0); }
                else setExt(ch, v);
                return;
            }
            queue.add(m);
            log.printf("CPUCOM queued message %02X at step %d%n", m[0], KxBoot.step);
        }
        void setExt(int ch, int v) {
            extLevel[ch] = v;
            if (ic != null) ic.setExternalInterruptChannelValue(ch, v);
            log.printf("CPUCOM body drives DSP INT%d = %d at step %d%n", ch, v, KxBoot.step);
        }
        /** GPIO 0x5A7 written by the DSP: check "when" triggers. */
        void checkWhens(int old, int now) {
            for (int i = 0; i < whens.size(); i++) {
                long[] w = whens.get(i);
                int bit = (int) w[0];
                if (w[3] != 0 || KxBoot.step < whenMin.get(i) || ((old >> bit) & 1) == w[1] || ((now >> bit) & 1) != w[1]) continue;
                w[3] = 1;
                log.printf("CPUCOM DSP drove 5A7.%d=%d at step %d%n", bit, w[1], KxBoot.step);
                int[] m = whenMsgs.get(i);
                action(w[2] > 0 ? withDelay(m, w[2]) : m);
            }
        }
        /** Reply for byte number i of the current frame, given the byte the DSP sent. */
        /** In-frame reply hook (KxBodyDebug): (byte index, DSP byte) -> reply byte, or -1 to use the script. */
        java.util.function.IntBinaryOperator inFrame;
        int respond(int i, int out) {
            if (inFrame != null) { int v = inFrame.applyAsInt(i, out); if (v >= 0) return v; }
            if (i == 0) {
                cur = queue.peekFirst();
                if (cur == null) cur = autoReply.get(out);
                return cur != null ? cur[0] : out;
            }
            if (i == 1) return cur != null ? cur.length - 1 : 0;
            return cur != null && i - 1 < cur.length ? cur[i - 1] : 0;
        }
        void endFrame() {
            frames++;
            KxCpucomTrace.frame(frameOut, frameIn);   // -DcpucomTrace=FILE (emu-tools)
            List<int[]> trig = after.remove(frameOut.get(0));
            if (trig != null) { for (int[] m : trig) action(m); log.printf("CPUCOM %d actions after DSP cmd %02X%n", trig.size(), frameOut.get(0)); }
            if (dynamicReply != null && !frameOut.isEmpty()) {
                int[] data = new int[Math.max(0, frameOut.size() - 2)];
                for (int k = 0; k < data.length; k++) data[k] = frameOut.get(k + 2);
                int[] r = dynamicReply.apply(frameOut.get(0), data);
                if (r != null) action(r);
            }
            if (cur != null && !frameIn.isEmpty() && frameIn.get(0) == cur[0]) { queue.pollFirst(); cur = null; }
            StringBuilder a = new StringBuilder(), b = new StringBuilder();
            for (int x : frameOut) a.append(String.format(" %02X", x));
            for (int x : frameIn) b.append(String.format(" %02X", x));
            String line = String.format("DSP->CPU:%s | CPU->DSP:%s", a, b);
            if (line.equals(lastLine)) repeats++;
            else {
                if (repeats > 0) log.printf("CPUCOM   (previous frame repeated %d more times)%n", repeats);
                repeats = 0; lastLine = line;
                log.printf("CPUCOM step=%d %s%n", KxBoot.step, line);
            }
            frameOut.clear(); frameIn.clear();
        }
    }

    // ------------------------------------------------------------------------------------
    /**
     * LCD frame (vsync) interrupts. The display controller's status register 0x40040006 is
     * write-1-to-clear; enabled sources are in 0x40040004. The interrupt aggregator line for the
     * LCD is FR int 41 (routing mask 0x554 enables source bits 17/18), whose source word 0x584
     * reports bit 18 while an enabled LCD status bit is pending.
     */
    static class LcdVsync implements MemoryActivityListener {
        final com.nikonhacker.emu.memory.DebuggableMemory mem;
        final com.nikonhacker.emu.peripherials.interruptController.fr.FrInterruptController ic;
        int status; int vbits; long period, next; long count;
        LcdVsync(com.nikonhacker.emu.memory.DebuggableMemory mem, com.nikonhacker.emu.peripherials.interruptController.fr.FrInterruptController ic, int vbits, long period) {
            this.mem = mem; this.ic = ic; this.vbits = vbits; this.period = period; this.next = period;
        }
        int enable() { return mem.loadUnsigned16(0x40040004, null) & 0x8C88; }
        void tick() {
            if (KxBoot.step < next) return;
            next = KxBoot.step + period;
            int en = enable();
            if ((en & vbits) == 0) return;
            status |= vbits & en;
            count++;
            ic.request(41);
        }
        public boolean matches(int a) { return a == 0x40040006 || a == 0x584 || a == 0x586; }
        public boolean isReadOnly() { return false; }
        public Byte onLoadData8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) { return null; }
        public Integer onLoadData16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
            if (a == 0x40040006) return status;
            if (a == 0x584) return (status & enable()) != 0 ? 0x0004 : 0;   // high half of 0x584
            if (a == 0x586) return 0;
            return null;
        }
        public Integer onLoadData32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
            if (a == 0x584) {
                if ((status & enable()) == 0) { ic.removeRequest(41); return 0; }
                return 0x00040000;
            }
            return null;
        }
        public void onLoadInstruction8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onStore8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {}
        public void onStore16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
            if (a == 0x40040006) { status &= ~v; if ((status & enable()) == 0) ic.removeRequest(41); }
        }
        public void onStore32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
    }

    // ------------------------------------------------------------------------------------
    /**
     * Image processor block 0x40060000: completion interrupts only. Status 0x40060012 (W1C), enable
     * 0x40060010 (mask 0x37), FR int 38. Any other register write counts as "job started"; the job
     * "completes" a little later by setting all enabled status bits.
     */
    static class ImageProcDone implements MemoryActivityListener {
        final com.nikonhacker.emu.memory.DebuggableMemory mem;
        final com.nikonhacker.emu.peripherials.interruptController.fr.FrInterruptController ic;
        int status, enable; boolean pending; long due; long jobs, irqs;
        final long delay;
        ImageProcDone(com.nikonhacker.emu.memory.DebuggableMemory mem, com.nikonhacker.emu.peripherials.interruptController.fr.FrInterruptController ic, long delay) {
            this.mem = mem; this.ic = ic; this.delay = delay;
        }
        void tick() {
            if (!pending || KxBoot.step < due) return;
            pending = false;
            int b = enable & 0x37;
            if (b == 0) return;
            status |= b; irqs++;
            ic.request(38);
        }
        public boolean matches(int a) { return (a & 0xFFFFF000) == 0x40060000 || KxRawProc.is(a); }
        public boolean isReadOnly() { return false; }
        public Byte onLoadData8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) { return null; }
        public Integer onLoadData16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
            if (KxRawProc.is(a)) return KxRawProc.load16(mem, a);   // map-dark: raw engine, start bit self-clears
            if (a == 0x40060012) return status;
            if (a == 0x40060010) return enable;
            return null;
        }
        public Integer onLoadData32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
            if (a == 0x40060010) return enable << 16 | status;
            return null;
        }
        public void onLoadInstruction8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        void w(int a, int v) {
            if (KxRawProc.is(a)) {   // map-dark: raw (Bayer) engine 0x40061000, completion = this block's status
                if (KxRawProc.store(mem, a, v) && !pending) { pending = true; due = KxBoot.step + delay; jobs++; }
                return;
            }
            if (a == KxGfx.B) KxGfx.store(mem, v);   // 2D fill/copy engine at +0x100 (pixels; completion stays here)
            if (a == 0x40060012) { status &= ~v; if ((status & enable & 0x37) == 0) ic.removeRequest(38); return; }
            if (a == 0x40060010) { enable = v & 0xFFFF; return; }
            if (!pending) { pending = true; due = KxBoot.step + delay; jobs++; }
        }
        public void onStore8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) { w(a, v & 0xFF); }
        public void onStore16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { w(a, v & 0xFFFF); }
        public void onStore32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
            if (KxRawProc.is(a)) { w(a + 2, v & 0xFFFF); w(a, v >>> 16); return; }   // map-dark
            if (a == 0x40060010) { enable = v >>> 16; status &= ~(v & 0xFFFF); return; }
            w(a, v);
        }
    }

    // ------------------------------------------------------------------------------------
    /**
     * JPEG decoder 0x40090000: completion only (no pixels yet). Start = bit 0x4000 in +0x02;
     * done = status +0x06 bit 15 (W1C), enable +0x04 bit 15. Routed through the interrupt aggregator
     * line 0: FR int 40, source word 0x580 bit 13 (dispatcher 0x103ED296 -> 0x103ECF68).
     */
    static class JpegDecDone implements MemoryActivityListener {
        final com.nikonhacker.emu.peripherials.interruptController.fr.FrInterruptController ic;
        int ctrl, enable, status; boolean pending; long due, jobs; final long delay;
        JpegDecDone(com.nikonhacker.emu.peripherials.interruptController.fr.FrInterruptController ic, long delay) { this.ic = ic; this.delay = delay; }
        com.nikonhacker.emu.memory.DebuggableMemory mem;
        /** n (<= 24) bits MSB-first starting at bit position pos of the stream at address a. */
        long bits(int a, long pos, int n) {
            int bi = (int) (pos >> 3), sh = (int) (pos & 7);
            long w = 0;
            for (int i = 0; i < 4; i++) w = w << 8 | mem.loadUnsigned8(a + bi + i, null);
            return (w << sh >>> (32 - n)) & ((1L << n) - 1) & 0xFFFFFFFFL;
        }
        static int cpuAddr(int phys) { return (phys & 0x0FFFFFFF) | 0xC0000000; }
        /**
         * Best-effort model of the decode itself (font/graphics Huffman, see README): code ranges with
         * left-aligned first codes at +0x1A+2k and code lengths at +0x38+2k (k = 0..15, length 0 = unused),
         * one symbol per range from the table at +0x100+k; MSB-first bitstream at +0x10, output bytes to
         * +0x14, output length +0x0C.
         * Control bit 0x80 = output through the LUT at +0x100 (set by 0x10533824 from request byte +0x22,
         * the same flag that makes 0x103F1B7A write the LUT). The fonts use 0xA9 (LUT 00 7F FF); the menu
         * graphics (pre-rendered text, frames, icons) use 0x29 and store pred itself, i.e. palette indices.
         */
        void decode() {
            int[] first = new int[16], len = new int[16]; int n = 0;
            for (int k = 0; k < 16; k++) {
                int l = mem.loadUnsigned16(0x40090038 + 2 * k, null);
                if (l == 0) break;
                first[k] = mem.loadUnsigned16(0x4009001A + 2 * k, null); len[k] = l; n++;
            }
            int src = cpuAddr(mem.load32(0x40090010, null)), dst = cpuAddr(mem.load32(0x40090014, null));
            int size = mem.load32(0x4009000C, null) & 0xFFFFFF;
            if (n == 0 || size <= 0 || size > 0x400000) { log.printf("JPEG decode: unsupported setup n=%d size=%X%n", n, size); return; }
            // JPEG-DC-style: category k (Huffman), then k magnitude bits e; diff = e if its top bit is 1,
            // else e - (2^k - 1); pred += diff (never reset); output LUT[pred & 0xFF] (LUT = +0x100).
            long bitpos = 0; int out = 0, pred = 0;
            int[] lut = new int[256];
            boolean useLut = (ctrl & 0x80) != 0 || Boolean.getBoolean("jdAlwaysLut");
            for (int i = 0; i < 256; i++) lut[i] = useLut ? mem.loadUnsigned8(0x40090100 + i, null) : i;
            int[] hist = new int[256];
            while (out < size) {
                int v = (int) (bits(src, bitpos, 16));
                int k = 0;
                for (int i = 0; i < n; i++) if (v >= first[i]) k = i;
                bitpos += len[k];
                int diff = 0;
                if (k > 0) {
                    int e = (int) bits(src, bitpos, k); bitpos += k;
                    diff = (e >> (k - 1)) != 0 ? e : e - ((1 << k) - 1);
                }
                pred += diff;
                hist[pred & 0xFF]++;
                mem.store8(dst + out++, lut[pred & 0xFF], null);
            }
            StringBuilder hs = new StringBuilder();
            for (int i = 0; i < 256; i++) if (hist[i] > 0) hs.append(String.format(" %02X:%d", i, hist[i]));
            log.printf("JPEG decode #%d: ctrl=%04X %d symbols, %d bytes of input -> %08X (%d bytes)%s; pred%s%n", jobs, ctrl, n, bitpos / 8, dst, out, useLut ? " via LUT" : " raw", hs);
        }
        void tick() {
            if (!pending || KxBoot.step < due) return;
            pending = false;
            if (mem != null) decode();
            ctrl &= ~0x4000;
            status |= 0x8000;
            if (agg != null) agg.update();
        }
        Aggregator agg;
        public boolean matches(int a) { return a == 0x40090002 || a == 0x40090004 || a == 0x40090006; }
        boolean irq() { return (status & enable & 0x8000) != 0; }
        public boolean isReadOnly() { return false; }
        public Byte onLoadData8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) { return null; }
        public Integer onLoadData16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
            if (a == 0x40090002) return ctrl;
            if (a == 0x40090004) return enable;
            if (a == 0x40090006) return status;
            return null;
        }
        public Integer onLoadData32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { return null; }
        public void onLoadInstruction8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onStore8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {}
        public void onStore16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
            if (a == 0x40090002) {
                boolean start = (v & 0x4000) != 0 && (ctrl & 0x4000) == 0;
                ctrl = v & 0xFFFF;
                if (start) { pending = true; due = KxBoot.step + delay; jobs++; log.printf("JPEG decode #%d started pc=%08X step=%d%n", jobs, cpu.pc, KxBoot.step); }
            } else if (a == 0x40090004) enable = v & 0xFFFF;
            else if (a == 0x40090006) { status &= ~v; if (agg != null) agg.update(); }
            if (a == 0x40090004 && agg != null) agg.update();
        }
        public void onStore32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
    }

    // ------------------------------------------------------------------------------------
    /**
     * Interrupt aggregator for FR ints 40..45: source words 0x580 + 4*line, read by dispatcher
     * 0x103ED296 (bits 8..25). Routing masks at 0x550 + 4*line (0 bit = enabled) are set by the firmware;
     * here each source is assigned to its line statically (line 0 = FR 40: resizers bit 11/12, font
     * decoder bit 13; line 1 = FR 41: LCD bit 18).
     */
    static class Aggregator implements MemoryActivityListener {
        final com.nikonhacker.emu.peripherials.interruptController.fr.FrInterruptController ic;
        final List<java.util.function.IntSupplier> line0 = new ArrayList<>();
        Aggregator(com.nikonhacker.emu.peripherials.interruptController.fr.FrInterruptController ic) { this.ic = ic; }
        int word0() { int w = 0; for (java.util.function.IntSupplier s : line0) w |= s.getAsInt(); return w; }
        void update() { if (word0() != 0) ic.request(40); else ic.removeRequest(40); }
        public boolean matches(int a) { return a == 0x580 || a == 0x582; }
        public boolean isReadOnly() { return false; }
        public Byte onLoadData8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) { return null; }
        public Integer onLoadData16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { int w = word0(); if (w == 0) update(); return a == 0x580 ? w >>> 16 : w & 0xFFFF; }
        public Integer onLoadData32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { int w = word0(); if (w == 0) update(); return a == 0x580 ? w : null; }
        public void onLoadInstruction8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onStore8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {}
        public void onStore16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onStore32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
    }

    /**
     * Generic completion-only engine: start = bit in a control register, done = W1C status bit,
     * interrupt enable bit, source bit in aggregator word 0. Used for the resolution converters.
     */
    static class Engine implements MemoryActivityListener {
        final String name; final int base, ctrlOff, startBit, enOff, stOff, bit, srcBit; final long delay;
        int ctrl, enable, status; boolean pending; long due, jobs; Aggregator agg;
        Engine(String name, int base, int ctrlOff, int startBit, int enOff, int stOff, int bit, int srcBit, long delay) {
            this.name = name; this.base = base; this.ctrlOff = ctrlOff; this.startBit = startBit; this.enOff = enOff;
            this.stOff = stOff; this.bit = bit; this.srcBit = srcBit; this.delay = delay;
        }
        int src() { return (status & enable & bit) != 0 ? srcBit : 0; }
        void tick() {
            if (!pending || KxBoot.step < due) return;
            pending = false; ctrl &= ~startBit; status |= bit;
            if (agg != null) agg.update();
        }
        public boolean matches(int a) { return a == base + ctrlOff || a == base + enOff || a == base + stOff; }
        public boolean isReadOnly() { return false; }
        public Byte onLoadData8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) { return null; }
        public Integer onLoadData16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
            if (a == base + ctrlOff) return ctrl;
            if (a == base + enOff) return enable;
            if (a == base + stOff) return status;
            return null;
        }
        public Integer onLoadData32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { return null; }
        public void onLoadInstruction8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onLoadInstruction32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
        public void onStore8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {}
        public void onStore16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
            if (a == base + ctrlOff) {
                boolean start = (v & startBit) != 0 && (ctrl & startBit) == 0;
                ctrl = v & 0xFFFF;
                if (start) { pending = true; due = KxBoot.step + delay; jobs++; log.printf("%s job #%d started pc=%08X step=%d%n", name, jobs, cpu.pc, KxBoot.step); }
            } else if (a == base + enOff) { enable = v & 0xFFFF; if (agg != null) agg.update(); }
            else if (a == base + stOff) { status &= ~v; if (agg != null) agg.update(); }
        }
        public void onStore32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
    }
}
