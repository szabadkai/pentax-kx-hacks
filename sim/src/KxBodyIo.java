import com.nikonhacker.emu.memory.DebuggableMemory;
import com.nikonhacker.emu.memory.listener.MemoryActivityListener;

import java.io.*;
import java.util.*;

/**
 * Body-CPU on-chip peripherals (I/O page 0x000-0xFFF, MB91460-style FR MCU) plus the board around it
 * (switches, companion chip on port 17, battery A/D, DSP link pins). Registers not modelled behave as RAM.
 * Addresses come from the firmware's own descriptor tables (notes/kx-bodycpu.md section 2).
 */
public class KxBodyIo implements MemoryActivityListener {
    final KxBodyCpuEmu b;
    final DebuggableMemory mem;
    final byte[] page;
    KxBodyIo(KxBodyCpuEmu b) {
        this.b = b; this.mem = b.mem;
        mem.map(0, 0x10000, true, true, true);
        page = mem.getPageForAddress(0);
        Arrays.fill(pin, 0xFF);
        Arrays.fill(extLevel, 1);          // external interrupt inputs idle high (pull-ups)
        initBoard();
        extLevel[9] = pin[3] >> 1 & 1; extLevel[11] = pin[3] >> 3 & 1;
    }
    static PrintStream log() { return KxBodyCpuEmu.log; }
    final boolean ioLog = Boolean.getBoolean("bodyIoLog");
    /** -DbodyIoFrom/-DbodyIoTo (body instruction counts): log every I/O access in that window (no instruction trace). */
    final long ioFrom = Long.getLong("bodyIoFrom", Long.MAX_VALUE), ioTo = Long.getLong("bodyIoTo", Long.MAX_VALUE);

    /** Link to the DSP side (KxBodyLink), or null when the body runs alone. */
    interface Link {
        /** ch11 CSIO master clocked one byte out; returns the byte the DSP shifted back. */
        int exchange(int tx);
        /** P04.1 (CPU ACK/strobe to the DSP) changed. */
        void ack(boolean high);
        /** P00.5 (DSP reset, [L]) changed. */
        default void dspReset(boolean released) {}
        /** An output on this port changed (bits = new output levels). */
        default void pin(int port, int bits) {}
    }
    Link link;

    // =========================================================================================
    // statistics
    final long[] regR = new long[0x1000], regW = new long[0x1000];
    final int[] regFirstPc = new int[0x1000], regLast = new int[0x1000];
    int pollPc = -1, pollAddr = -1; long pollCount;
    final Set<Long> pollReported = new HashSet<>();
    final void note(int a, boolean w, int v) {
        int i = a & 0xFFF;
        if (regR[i] == 0 && regW[i] == 0) regFirstPc[i] = b.cpu.pc;
        if (w) regW[i]++; else regR[i]++;
        regLast[i] = v;
        if (ioLog || b.tracing || b.steps >= ioFrom && b.steps < ioTo) log().printf("BODYIO %d pc=%05X %s %03X = %02X%n", b.steps, b.cpu.pc, w ? "W" : "R", a, v);
        if (!w) {
            if (b.cpu.pc == pollPc && a == pollAddr) {
                if (++pollCount == 20000) {
                    long key = (long) pollPc << 16 | a;
                    if (pollReported.add(key) && pollReported.size() < 50) log().printf("BODY poll pc=%05X reads %03X = %02X (step %d)%n", pollPc, a, v, b.steps);
                }
            } else { pollPc = b.cpu.pc; pollAddr = a; pollCount = 0; }
        }
    }
    final int raw8(int a) { return page[a & 0xFFF] & 0xFF; }
    final int raw16(int a) { return (page[a & 0xFFF] & 0xFF) << 8 | page[(a + 1) & 0xFFF] & 0xFF; }
    final void setRaw8(int a, int v) { page[a & 0xFFF] = (byte) v; }

    // =========================================================================================
    // I/O ports: PDRn 0x000+n, DDRn 0x400+n, PFRn 0x4A0+n, pull-up(?) 0x420+n. n = 0..0x14
    static final int NPORT = 0x15;
    /** External level on each port pin (what an input reads). Pull-ups: 1 when nothing drives it. */
    final int[] pin = new int[NPORT];
    int portRead(int n) {
        int ddr = raw8(0x400 + n), latch = raw8(n);
        int in = pin[n];
        if (n == 0x11) in = subIcPins();
        // Undriven pins read their pull-up (0x420+n). P0C.7: start-up check 0xBDF02 reads it with the pull-up off
        // (expects 0) and on (expects 1); a pin held low gives error 0x0E and the body shuts down again.
        if (n == 0x0C) in = aeModel ? (in & ~0x80) | (aeReady ? 0x80 : 0) : (in & ~0x80) | (raw8(0x42C) & 0x80);
        return (latch & ddr) | (in & ~ddr & 0xFF);
    }
    /** Output level of pin n.bit as driven (1 if not an output: pulled up). */
    boolean out(int n, int bit) {
        int m = 1 << bit;
        return (raw8(0x400 + n) & m) == 0 || (raw8(n) & m) != 0;
    }
    final int[] lastOut = new int[NPORT];
    void portChanged(int n) {
        int now = 0; for (int bit = 0; bit < 8; bit++) if (out(n, bit)) now |= 1 << bit;
        int ch = now ^ lastOut[n];
        lastOut[n] = now;
        if (ch == 0) return;
        if (n == 0x04 && (ch & 0x02) != 0 && link != null) link.ack((now & 0x02) != 0);
        if (n == 0x00 && (ch & 0x20) != 0) {
            log().printf("BODY step=%d P00.5 (DSP reset) = %d%n", b.steps, now >> 5 & 1);
            if (link != null) link.dspReset((now & 0x20) != 0);
            dspResetReleased = (now & 0x20) != 0;
        }
        if (n == 0x11) subIcEdge(now, ch);
        if (n == 0x02 && (ch & 0x08) != 0) aeChipSelect((now & 0x08) != 0);
        if (link != null) link.pin(n, now);
        if (powerLog && (n == 0x0E || n == 0x0F || n == 0x05 || n == 0x00))
            log().printf("BODY step=%d P%02X = %02X (changed %02X)%n", b.steps, n, now, ch);
    }
    boolean dspResetReleased;
    final boolean powerLog = Boolean.getBoolean("bodyPinLog");

    // ---- board inputs ----------------------------------------------------------------------
    /** Companion-chip registers 0..4 as read over the port-17 bus (active low keys). */
    final int[] subIc = new int[32];
    /** -DbodyAfMf=0|1: force sub-IC reg1 bit 5 (AF/MF lever; 1 = the default "AF" reading) whatever KxInput sends. */
    final int afMfForce = Integer.getInteger("bodyAfMf", -1);
    final boolean flashUp = Boolean.getBoolean("bodyFlashUp");
    void initBoard() {
        pin[0x08] = Integer.parseInt(System.getProperty("bodyP08", "FB"), 16);   // P08: SW-S, SW-R released; P08.2 = 0: main switch ON (low = on, confirmed: power-up needs it); card cover closed; AF/AE-L released
        pin[0x06] = 0xFF; pin[0x07] = 0xFF; pin[0x0A] = 0xFF;
        // P0C.3 low: start-up (0xCC462 via 0x82B88) only proceeds to the main loop when it reads 0 with the pull-up on.
        // Meaning [G] (battery/card door or grip detect); P0C.1-3 also go into CpuSwitch byte 7 bits 7:5.
        pin[0x0C] = Integer.parseInt(System.getProperty("bodyP0C", "F7"), 16);
        pin[0x03] &= ~0x02;               // P03.1 = DSP REQ, idle low
        subIc[0] = 0xFF;                  // 4-way released, Av released
        subIc[1] = 0x33;                  // MENU released (bit 0), dial P (0x12), AF/MF lever (bit 5) = AF
        if (afMfForce >= 0) subIc[1] = (subIc[1] & ~0x20) | afMfForce << 5;
        subIc[2] = flashUp ? 0xDF : 0xDD; // pop-up / erase / DISPOP released; bit 5 = 0: aperture ring at A
                                          // bit 1 = 0 (agent "body"): [C] the half-press metering (0xA1A08) and the release path
                                          // (0x82052 -> 0xB8FF8) only run with reg2.1 = 0; [L] reg2.1 is the flash pop-up switch
                                          // ("FLPOP", CpuSwitch b5.1), 0 = flash down. -DbodyFlashUp=true: old value (1).
        subIc[3] = 0xFF;                  // LV released
        subIc[4] = 0xFF;
        forceSubIc();
    }
    /** -DbodySubForce=REG:MASK:VAL[,..] (hex): hold companion-chip register bits whatever KxInput sends (debug/board options). */
    void forceSubIc() {
        String f = System.getProperty("bodySubForce");
        if (f == null || f.isEmpty()) return;
        for (String x : f.split(",")) { String[] t = x.split(":"); int r = Integer.parseInt(t[0], 16), m = Integer.parseInt(t[1], 16), v = Integer.parseInt(t[2], 16); subIc[r] = (subIc[r] & ~m) | (v & m); }
    }

    /** External pin level change (from the board / DSP); raises the external interrupt wired to it. */
    void setInput(int port, int bit, boolean high) {
        int m = 1 << bit, old = pin[port];
        pin[port] = high ? old | m : old & ~m;
        if (old == pin[port]) return;
        int ch = port == 3 && bit == 1 ? 9 : port == 3 && bit == 3 ? 11 : -1;     // P03.1 = INT9 [C], P03.3 = INT11 [C]
        if (ch >= 0) setExt(ch, high ? 1 : 0);
    }

    /**
     * Switch state from a CpuSwitch (41) frame as KxInput builds it (10 data bytes, active low), mapped back to
     * the body inputs it is built from (inverse of builder 0xA87D4, notes/kx-bodycpu.md 41 table).
     * The main switch (P08.2) stays ON: the scripted frames carry 1 there, the real body reads 0 = on.
     */
    void applySwitches(int[] sw) {
        int p08 = (sw[0] & 0x7B) | (pin[0x08] & 0x84);                 // SW-S, SW-R, card, P08.4, AF/AE-L, P08.6; keep main switch, bit 7
        int p06 = (pin[0x06] & 0x7F) | (sw[0] & 0x80);
        int r0 = 0xB0 | (sw[2] >> 3 & 1) | (sw[2] >> 1 & 2) | (sw[2] << 2 & 4) | (sw[2] << 2 & 8) | (sw[2] >> 1 & 0x40);
        int p07 = (pin[0x07] & ~3) | (sw[2] >> 4 & 3);                   // INFO = P07.0, DISP/Play = P07.1
        int r1 = (subIc[1] & ~0x3F) | (sw[3] & 0x1F) | (afMfForce >= 0 ? afMfForce : sw[4] & 1) << 5;
        int r2 = (subIc[2] & ~0x29) | (sw[5] >> 2 & 1) | (sw[5] >> 3 & 1) << 3 | (sw[7] & 1) << 5;   // bit 1 (flash up) is board state
        int r3 = (subIc[3] & ~0x40) | (sw[6] & 0x40);
        int p0a = (pin[0x0A] & ~0x20) | (sw[5] & 0x20);
        StringBuilder ch = new StringBuilder();
        if (p08 != pin[0x08]) ch.append(String.format(" P08 %02X>%02X", pin[0x08], p08));
        if (p06 != pin[0x06]) ch.append(String.format(" P06 %02X>%02X", pin[0x06], p06));
        if (p07 != pin[0x07]) ch.append(String.format(" P07 %02X>%02X", pin[0x07], p07));
        if (p0a != pin[0x0A]) ch.append(String.format(" P0A %02X>%02X", pin[0x0A], p0a));
        if (r0 != subIc[0]) ch.append(String.format(" sub0 %02X>%02X", subIc[0], r0));
        if (r1 != subIc[1]) ch.append(String.format(" sub1 %02X>%02X", subIc[1], r1));
        if (r2 != subIc[2]) ch.append(String.format(" sub2 %02X>%02X", subIc[2], r2));
        if (r3 != subIc[3]) ch.append(String.format(" sub3 %02X>%02X", subIc[3], r3));
        if (sw[9] != 0) ch.append(" (e-dial clicks not modelled)");
        // A 41 that changes nothing on the body is a DSP-side GPIO key (pad/OK, port 0x5A0/0x5A3). The real body sends
        // 41 only on its own switch changes, so the DSP would never sample the pad. Toggle P08.6 (41 b0.6, which the
        // DSP replaces with its own OK bit) so the body rescans and sends a 41 frame. -DbodyGpio41=false: old behaviour.
        if (ch.length() == 0 && !"false".equals(System.getProperty("bodyGpio41"))) {
            p08 ^= 0x40;
            ch.append(String.format(" P08 %02X>%02X (P08.6 toggled: DSP GPIO key change)", pin[0x08], p08));
        }
        pin[0x08] = p08; pin[0x06] = p06; pin[0x07] = p07; pin[0x0A] = p0a;
        subIc[0] = r0; subIc[1] = r1; subIc[2] = r2; subIc[3] = r3;
        forceSubIc();
        log().printf("BODY step=%d switches:%s%n", b.steps, ch.length() == 0 ? " (no change)" : ch);
        if (ch.length() > 0 && !"false".equals(System.getProperty("bodyKeyIrq"))) captureEvent(4);
    }

    // ---- companion chip on port 17 --------------------------------------------------------
    // Address: PDR17[4:0] = reg (bits 0/1 swapped on the board), strobe P17.5 low->high.
    // Read: DDR17[3:0] = input, P17.6 low; P17.4 = 0 low nibble, 1 high nibble; P17.6 high ends it.
    // Write: data nibble (+ bit 4 flag) on PDR17[4:0], strobe P17.6 low->high with DDR17[3:0] = output.
    int subAddr, subWriteNib, subWriteHi; final int[] subWritten = new int[32];
    static int swap01(int v) { return (v & ~3) | (v >> 1 & 1) | (v << 1 & 2); }
    int subIcPins() {
        int latch = raw8(0x11);
        boolean rd = (raw8(0x411) & 0x0F) != 0x0F && !out(0x11, 6);
        if (!rd) return 0xFF;
        int nib;
        if (subAddr >= 0x10) nib = subIc[subAddr & 0xF] >> 4 & 0xF;      // 0x89B54: address 0x1n = high nibble of reg n (e.g. 0x13 = LV)
        else { int v = subIc[subAddr]; nib = out(0x11, 4) ? v >> 4 & 0xF : v & 0xF; }
        return 0xF0 | swap01(nib);
    }
    void subIcEdge(int now, int ch) {
        int data = swap01(raw8(0x11) & 0x1F);
        if ((ch & 0x20) != 0 && (now & 0x20) != 0) { subAddr = data & 0x1F; subWriteHi = 0; }   // ALE rising
        if ((ch & 0x40) != 0 && (now & 0x40) != 0 && (raw8(0x411) & 0x0F) == 0x0F) {            // write strobe
            int nib = data & 0xF;
            if ((data & 0x10) == 0) subWriteNib = nib;
            else {
                int v = nib << 4 | subWriteNib;
                if (subWritten[subAddr] != v || subLog) log().printf("BODY step=%d sub-IC write reg %02X = %02X%n", b.steps, subAddr, v);
                subWritten[subAddr] = v;
            }
        }
    }
    final boolean subLog = Boolean.getBoolean("bodySubLog");

    // =========================================================================================
    // External interrupts: INT0-7 at 0x40, INT8-15 0x110, INT16-23 0x114, INT24-31 0x118 {EIRR, ENIR, ELVR(16)}
    // Vector 16 + bank (notes: vectors 16..19 are the four groups).
    static final int[] EXT_BASE = {0x40, 0x110, 0x114, 0x118};
    final int[] eirr = new int[4];
    final int[] extLevel = new int[32];
    int elvr(int ch) { int bank = ch >> 3, k = ch & 7; return raw16(EXT_BASE[bank] + 2) >> (2 * k) & 3; }
    void setExt(int ch, int level) {
        int old = extLevel[ch]; extLevel[ch] = level;
        int bank = ch >> 3, m = 1 << (ch & 7);
        int mode = elvr(ch);
        boolean fire = mode == 0 ? level == 0 : mode == 1 ? level != 0 : mode == 2 ? old == 0 && level != 0 : old != 0 && level == 0;
        if (fire) eirr[bank] |= m;
        updateExt(bank);
    }
    void updateExt(int bank) {
        // level modes keep the flag while the level is active
        for (int k = 0; k < 8; k++) {
            int ch = bank * 8 + k, mode = elvr(ch);
            if (mode == 0 && extLevel[ch] == 0 || mode == 1 && extLevel[ch] != 0) eirr[bank] |= 1 << k;
        }
        if ((eirr[bank] & raw8(EXT_BASE[bank] + 1)) != 0) b.ic.request(16 + bank); else b.ic.removeRequest(16 + bank);
    }
    int extBank(int a) { for (int k = 0; k < 4; k++) if (a == EXT_BASE[k]) return k; return -1; }

    // =========================================================================================
    // Multi-function serial: 12 channels {SCR +0, SMR +1, SSR +2, ESCR +3, RDR/TDR +4 (16), BGR +6}
    static final int[] SIO_BASE = {0x60, 0x68, 0x74, 0x80, 0x8C, 0x98, 0xA4, 0xB0, 0xD0, 0xE0, 0xF0, 0x100};
    @SuppressWarnings("unchecked")
    final ArrayDeque<Integer>[] sioRxq = new ArrayDeque[12];
    { for (int k = 0; k < 12; k++) sioRxq[k] = new ArrayDeque<>(); }
    int sioLast[] = new int[12];
    boolean rdrf(int ch) { return !sioRxq[ch].isEmpty(); }
    int sioRead(int ch) { Integer v = sioRxq[ch].poll(); if (v != null) sioLast[ch] = v; return sioLast[ch]; }
    final long[] sioCount = new long[12];
    final StringBuilder[] sioLine = new StringBuilder[12];
    int sioCh(int a) {
        for (int k = 0; k < 12; k++) { int d = a - SIO_BASE[k]; if (d >= 0 && d < (k >= 8 ? 0x10 : 8)) return k; }
        return -1;
    }
    void sioTx(int ch, int v) {
        sioCount[ch]++;
        int base = SIO_BASE[ch], md = raw8(base + 1) >> 5 & 7;
        int rx;
        if (ch == 4 && !out(2, 3) && aeCmd.size() < 8) aeCmd.add(v);
        if (ch == 11 && link != null) rx = link.exchange(v);
        else rx = sioReply(ch, v);
        if ((md == 2 || ch == 11) && (raw8(base) & 0x02) != 0 && sioRxq[ch].size() < 16) sioRxq[ch].add(rx & 0xFF);   // CSIO with RXE: one byte in per byte out
        if (sioLog && ch != 11) {
            if (sioLine[ch] == null) sioLine[ch] = new StringBuilder();
            sioLine[ch].append(String.format(" %02X", v));
            if (sioLine[ch].length() > 90) flushSio(ch);
        }
    }
    final boolean sioLog = !"false".equals(System.getProperty("bodySioLog"));
    void flushSio(int ch) {
        if (sioLine[ch] != null && sioLine[ch].length() > 0) { log().printf("BODY SIO%d tx:%s%n", ch, sioLine[ch]); sioLine[ch].setLength(0); }
    }
    /** Reply byte of the device on channel ch (no device models yet: lines idle high). */
    int sioReply(int ch, int v) {
        // AE sensor status read (first byte FF, then 3 more): [C] 0xB9AC6 stores the bytes at 0x34F00..03, and bit 0 of
        // 0x34F03 marks the sensor invalid (0xBE16A then never lets the release proceed). [G] status bytes = 00.
        if (ch == 4 && aeModel && !aeCmd.isEmpty() && aeCmd.get(0) == 0xFF) return Integer.getInteger("bodyAeStatus", 0);
        return 0xFF;
    }

    // =========================================================================================
    // A/D converters, unit 0 at 0x120, unit 1 at 0x190 (FM-style 12-bit ADC block, 10-bit results):
    //   +0 flags (bit 7 = scan conversion done, W0C), +4 bit 0 = scan start, +6 (16) = FIFO data
    //   (result << 6 | channel), +8 (32) = scan channel select. 0x1AC (32) = analogue input enable.
    static final int[] AD_BASE = {0x120, 0x190};
    final ArrayDeque<Integer>[] adFifo = new ArrayDeque[]{new ArrayDeque<Integer>(), new ArrayDeque<Integer>()};
    final int[] adValue = new int[64];   // unit*32 + channel -> 10-bit reading
    long adConversions;
    final boolean adLog = Boolean.getBoolean("bodyAdLog");
    final long[] adCount = new long[64];
    {
        Arrays.fill(adValue, Integer.decode(System.getProperty("bodyAdDefault", "0x200")));
        adValue[0x13] = Integer.getInteger("bodyBattAd", 0x300);   // battery (unit 0 ch 0x13), [G] scale
        String al = System.getProperty("bodyAd");                   // -DbodyAd=UCH:VAL,.. (hex unit*32+channel : hex 10-bit value)
        if (al != null) for (String x : al.split(",")) { String[] t = x.split(":"); adValue[Integer.parseInt(t[0], 16)] = Integer.parseInt(t[1], 16); }
    }
    int adUnit(int a) { for (int k = 0; k < 2; k++) if (a >= AD_BASE[k] && a < AD_BASE[k] + 0x1C) return k; return -1; }
    void adStart(int u) {
        int base = AD_BASE[u];
        int sel = mem.load32(base + 8, null);
        for (int ch = 0; ch < 32; ch++) if ((sel >>> ch & 1) != 0) { adFifo[u].add(adValue[u * 32 + ch] << 6 | ch); if (adLog && adCount[u * 32 + ch]++ < 3) log().printf("BODY step=%d A/D scan unit %d ch %02X pc=%05X%n", b.steps, u, ch, b.cpu.pc); }
        adConversions++;
        setRaw8(base, raw8(base) | 0x80);
    }

    // =========================================================================================
    // Reload timers 0-2: TMRLR +0, TMR +2, TMCSR +6 (16-bit) at 0x48 / 0x50 / 0x58.
    // TMCSR: CSL 11:10 (prescaler 2/8/32 cycles), RELD 4, INTE 3, UF 2, CNTE 1, TRG 0.
    static final int[] RT_BASE = {0x48, 0x50, 0x58};
    final int[] rtCount = new int[3], rtCsr = new int[3];
    final long[] rtFrac = new long[3];
    int rtUnit(int a) { for (int k = 0; k < 3; k++) if (a >= RT_BASE[k] && a < RT_BASE[k] + 8) return k; return -1; }
    void rtWriteCsr(int k, int v) {
        int old = rtCsr[k];
        int uf = (v & 4) == 0 ? 0 : old & 4;          // UF: write 0 clears, 1 keeps
        rtCsr[k] = (v & ~0x05) | uf;
        if ((v & 1) != 0 && (v & 2) != 0) { rtCount[k] = raw16(RT_BASE[k]); rtFrac[k] = 0; }
    }
    void rtTick(long dc) {
        for (int k = 0; k < 3; k++) {
            if ((rtCsr[k] & 2) == 0) continue;
            int presc = 2 << (2 * (rtCsr[k] >> 10 & 3));
            rtFrac[k] += dc;
            long n = rtFrac[k] / presc; rtFrac[k] %= presc;
            while (n > 0) {
                if (n <= rtCount[k]) { rtCount[k] -= n; break; }
                n -= rtCount[k] + 1;
                rtCsr[k] |= 4;
                if ((rtCsr[k] & 0x10) != 0) rtCount[k] = raw16(RT_BASE[k]); else { rtCsr[k] &= ~2; rtCount[k] = 0xFFFF; break; }
            }
        }
    }

    // =========================================================================================
    // Base timers 0-15 (FM-style "base timer", used in reload mode): ch0-3 at 0x140 + 0x10k, ch4-15 at 0xF40 + 0x10(k-4).
    //   +2 TMCR (16): CKS 14:12, FMD 6:4, MDSE 2 (one-shot), CTEN 1, STRG 0;  +4 TMCR2 bit 0 = CKS3;
    //   +5 STC: UDIE 4, UDIR 0 (underflow, W0C);  +8 reload (16);  counter readable at +0 / +0xA (16) [G].
    // Interrupts: ch7 -> vector 51, ch11 -> vector 53 (the only base-timer vectors with handlers).
    static int btBase(int k) { return k < 4 ? 0x140 + 0x10 * k : 0xF40 + 0x10 * (k - 4); }
    final int[] btCount = new int[16], btStc = new int[16];
    final boolean[] btRun = new boolean[16];
    final long[] btFrac = new long[16];
    static final int[] BT_PRESC = {1, 4, 16, 128, 256, 1, 1, 1, 512, 1024, 2048, 1, 1, 1, 1, 1};
    int btUnit(int a) {
        if (a >= 0x140 && a < 0x180) return (a - 0x140) >> 4;
        if (a >= 0xF40 && a < 0x1000) return 4 + ((a - 0xF40) >> 4);
        return -1;
    }
    int btTmcr(int k) { return raw16(btBase(k) + 2); }
    void btControl(int k) {
        int t = btTmcr(k);
        if ((t & 2) == 0) { btRun[k] = false; return; }
        if ((t & 1) != 0) { btCount[k] = raw16(btBase(k) + 8); btFrac[k] = 0; btRun[k] = true; }
    }
    void btTick(long dc) {
        for (int k = 0; k < 16; k++) {
            if (!btRun[k]) continue;
            int t = btTmcr(k);
            int cks = (t >> 12 & 7) | (raw8(btBase(k) + 4) & 1) << 3;
            // CKS 5-7 = external clock (TIN). [C] ch15 runs with CKS 6 while the AE sensor is read in the release
            // (0xBCF5E routes P0C.7/P0E.5 to it; 0xBF290 waits for 200 more counts after the reload).
            // [G] the AE sensor gives one edge every -DbodyExtClk body cycles; an externally clocked channel keeps
            // counting through underflow (else 0xBF290 never finishes).
            boolean ext = cks >= 5 && cks <= 7;
            int presc = ext ? extClk : BT_PRESC[cks];
            btFrac[k] += dc;
            long n = btFrac[k] / presc; btFrac[k] %= presc;
            while (n > 0) {
                if (n <= btCount[k]) { btCount[k] -= n; break; }
                n -= btCount[k] + 1;
                btStc[k] |= 1;
                if ((btStc[k] & 0x10) != 0) { int v = k == 7 ? 51 : k == 11 ? 53 : -1; if (v > 0) b.ic.request(v); }
                if ((t & 4) != 0 && !ext) { btRun[k] = false; btCount[k] = 0; break; }
                btCount[k] = raw16(btBase(k) + 8);
                if (btCount[k] == 0) break;
            }
        }
    }
    final int extClk = Integer.getInteger("bodyExtClk", 100);
    void btStcWrite(int k, int v) {
        btStc[k] = (v & 0xF0) | (btStc[k] & v & 0x07);
        if ((btStc[k] & btStc[k] << 4 & 0x10) == 0) { if (k == 7) b.ic.removeRequest(51); if (k == 11) b.ic.removeRequest(53); }
    }

    // =========================================================================================
    // Input capture ch4/ch5 (ICS45 at 0x258, 16-bit; data ch4 0x248, ch5 0x24C, 32-bit, from the 0x264 counter).
    // ch4 flag = 0x258 bit 6 (W0C). The idle loop 0xC058E/0xBB55E leaves when it is set (0xBC8FC), and the main
    // loop then scans the keys. [G] the companion chip's change/IRQ output drives capture ch4: applySwitches()
    // fires it whenever a switch changes (otherwise the body never looks at the keys again after start-up).
    int icFlags;                                       // bit 6 = ch4, bit 7 = ch5
    void captureEvent(int ch) {
        int bit = ch == 4 ? 0x40 : 0x80;
        icFlags |= bit;
        int v = (int) (b.cycles >>> 2), a = ch == 4 ? 0x248 : 0x24C;
        setRaw8(a, v >>> 24); setRaw8(a + 1, v >>> 16); setRaw8(a + 2, v >>> 8); setRaw8(a + 3, v);
    }

    // =========================================================================================
    // DICR (0x44) bit 0: delayed interrupt, vector 63
    // =========================================================================================

    // ---- register read/write dispatch ------------------------------------------------------
    Integer read(int a, int width, int stored) {
        if (a < NPORT) {
            if (width == 8) return portRead(a);
            if (width == 16) return portRead(a) << 8 | (a + 1 < NPORT ? portRead(a + 1) : raw8(a + 1));
            return null;
        }
        if (width == 8) switch (a) {
            case 0x511: return (raw8(0x510) & 0xE0) | (raw8(0x510) & 3);       // CMONR: ready = CSELR enables, mode = CSELR mode
        }
        int eb = extBank(a);
        if (eb >= 0 && width == 8) return eirr[eb];
        // 32-bit free-running counter at 0x264 (descriptor 0xE0CA8: 0x25C/0x260/0x264/0x268), read by the
        // mechanical sequencer 0xC4262 to measure elapsed time. Rate [G]: one count per 4 body cycles.
        if (a == 0x264 && width == 32) return (int) (b.cycles >>> 2);
        if (a == 0x258 && width == 16) return raw16(a) & ~0xC0 | icFlags;
        if (a == 0x259 && width == 8) return raw8(a) & ~0xC0 | icFlags;
        if (a == 0x264 && width == 16) return (int) (b.cycles >>> 18) & 0xFFFF;
        if (a == 0x266 && width == 16) return (int) (b.cycles >>> 2) & 0xFFFF;
        int bu = btUnit(a);
        if (bu >= 0) {
            int off = a - btBase(bu);
            if (off == 5 && width == 8) return btStc[bu];
            if (off == 4 && width == 16) return raw8(a) << 8 | btStc[bu];
            if ((off == 0 || off == 0xA) && width == 16) return btCount[bu] & 0xFFFF;
        }
        int ru = rtUnit(a);
        if (ru >= 0) {
            int off = a - RT_BASE[ru];
            if (off == 2 && width == 16) return rtCount[ru] & 0xFFFF;
            if (off == 6 && width == 16) return rtCsr[ru] & 0xFFFE;
            if (off == 6 && width == 8) return rtCsr[ru] >> 8 & 0xFF;
            if (off == 7 && width == 8) return rtCsr[ru] & 0xFE;
        }
        int au = adUnit(a);
        if (au >= 0 && a == AD_BASE[au] + 6 && width == 16) { Integer v = adFifo[au].poll(); return v == null ? 0 : v; }
        if (a >= 0x60 && a < 0x110) {
            int ch = sioCh(a);
            if (ch >= 0) {
                int off = a - SIO_BASE[ch];
                if (off == 2 && width == 8) return (rdrf(ch) ? 0x04 : 0) | 0x03;          // SSR: RDRF, TDRE, TBI
                if (off == 2 && width == 16) return ((rdrf(ch) ? 0x04 : 0) | 0x03) << 8 | raw8(a + 1);
                if (off == 4 && width == 16) return sioRead(ch);
                if (off == 5 && width == 8) return sioRead(ch);
            }
        }
        return null;
    }

    void write(int a, int v, int width) {
        if (a < NPORT || a >= 0x400 && a < 0x400 + NPORT) {
            if (width == 8) { setRaw8(a, v); portChanged(a & 0xFF); }
            else if (width == 16) { setRaw8(a, v >> 8); setRaw8(a + 1, v); portChanged(a & 0xFF); if ((a & 0xFF) + 1 < NPORT) portChanged((a & 0xFF) + 1); }
            return;
        }
        int eb = extBank(a);
        if (eb >= 0 && width == 8) { eirr[eb] &= v; updateExt(eb); return; }
        if (eb < 0 && width == 8) for (int k = 0; k < 4; k++) if (a == EXT_BASE[k] + 1) { setRaw8(a, v); updateExt(k); return; }
        if (a == 0x258 && width == 16) { icFlags &= v & 0xC0; return; }
        if (a == 0x259 && width == 8) { icFlags &= v & 0xC0; return; }
        int bu = btUnit(a);
        if (bu >= 0) {
            int off = a - btBase(bu);
            if (off == 5 && width == 8) { btStcWrite(bu, v); return; }
            if (off == 4 && width == 16) { setRaw8(a, v >> 8); btStcWrite(bu, v & 0xFF); return; }
            if (off == 2 && width == 16) { setRaw8(a, v >> 8); setRaw8(a + 1, v); btControl(bu); return; }
            if ((off == 2 || off == 3) && width == 8) { setRaw8(a, v); btControl(bu); return; }
        }
        int ru = rtUnit(a);
        if (ru >= 0) {
            int off = a - RT_BASE[ru];
            if (off == 6 && width == 16) { rtWriteCsr(ru, v); return; }
            if (off == 6 && width == 8) { rtWriteCsr(ru, v << 8 | rtCsr[ru] & 0xFF); return; }
            if (off == 7 && width == 8) { rtWriteCsr(ru, rtCsr[ru] & 0xFF00 | v); return; }
        }
        int au = adUnit(a);
        if (au >= 0 && a == AD_BASE[au] + 4 && width == 8) { setRaw8(a, v & ~1); if ((v & 1) != 0) adStart(au); return; }
        if (au >= 0 && a == AD_BASE[au] && width == 8) { setRaw8(a, v); return; }
        // [C] 0xBD0C2/0xBD0B6/0xBD0F0 (release-time A/D reads, 0xBA4E8): priority conversion. Channel = +0x18 bits 5:0,
        // start = +0xC bit 4, done = +0 bit 6, result = +0xE (16-bit, value << 6).
        if (au >= 0 && a == AD_BASE[au] + 0xC && width == 8) {
            setRaw8(a, v & ~0x10);
            if ((v & 0x10) != 0) {
                int ch = raw8(AD_BASE[au] + 0x18) & 0x1F, r = adValue[au * 32 + ch] << 6 | ch;
                if (adLog && adCount[au * 32 + ch]++ < 3) log().printf("BODY step=%d A/D prio unit %d ch %02X pc=%05X%n", b.steps, au, ch, b.cpu.pc);
                setRaw8(AD_BASE[au] + 0xE, r >> 8); setRaw8(AD_BASE[au] + 0xF, r);
                setRaw8(AD_BASE[au], raw8(AD_BASE[au]) | 0x40);
                adConversions++;
            }
            return;
        }
        if (a == 0x44 && width == 8) { if ((v & 1) != 0) b.ic.request(0x3F); else b.ic.removeRequest(0x3F); return; }
        if (a >= 0x60 && a < 0x110) {
            int ch = sioCh(a);
            if (ch >= 0) {
                int off = a - SIO_BASE[ch];
                if (off == 4 && width == 16) sioTx(ch, v & 0xFF);
                else if (off == 5 && width == 8) sioTx(ch, v & 0xFF);
            }
        }
    }

    // ---- time ------------------------------------------------------------------------------
    long lastCycles;
    void tick(long steps) {
        long dc = b.cycles - lastCycles; lastCycles = b.cycles;
        rtTick(dc);
        btTick(dc);
        tickMore(dc);
    }
    void tickMore(long dc) {
        if (aeDoneAt > 0 && b.cycles >= aeDoneAt) { aeDoneAt = 0; aeReady = false; if (aeLog) log().printf("BODY step=%d AE sensor: integration done (P0C.7 low)%n", b.steps); }
        if (mechModel) mechTick(dc);
    }

    // ---- mirror / shutter-charge motor and its cam switches (agent "body") ---------------------------
    // [C] H-bridge: P03.0 = IN1 (PFR set: base-timer 12 PWM), P03.2 = IN2 (PFR: timer 13); fwd 0xB532C / PWM 0xD57B4,
    //     rev 0xB5344, brake 0xB535C (both high), off 0xB52A4 (both low GPIO).
    // [C] The mirror-up state machine 0xD554E counts edges of P0C.1 (0xD5752): 1 edge -> brake, restart, 3 -> stop.
    //     The charge state machine 0xB484C counts edges of P0C.3 (0xB4AB2) the same way (one more when P0C.3 starts low).
    //     P0C.3 = 0 is the rest ("charged") position: start-up (0x82B88) and the release (0xB3428) require it.
    // [G] One cam turn = 7 units; the motor advances one unit per -DbodyMotorUnit body cycles while driven forward:
    //     P0C.1 = 1 on [0,1) [2,3) [5.5,7);  P0C.3 = 0 on [0,0.5) [4,5) [6,7).  Rest at ~6.x; mirror up at ~3.x.
    final boolean mechModel = !"false".equals(System.getProperty("bodyMech"));
    final long motorUnit = Long.getLong("bodyMotorUnit", 300000);
    double cam = 6.2;            // cam angle in units (0..7)
    int motorDir;                // +1 fwd, -1 rev, 0 stopped
    long mechEdges;
    boolean drivenHigh(int bit) { return (raw8(0x4A3) >> bit & 1) != 0 || out(3, bit) && (raw8(0x403) >> bit & 1) != 0; }
    void mechTick(long dc) {
        boolean a = drivenHigh(0), c = drivenHigh(2);
        int dir = a && !c ? 1 : c && !a ? -1 : 0;
        if (dir < 0) dir = 0;     // [G] reverse drive is only used as a short brake pulse: no backward travel
        if (dir != motorDir) { if (mechLog) log().printf("BODY step=%d motor %s at cam %.2f%n", b.steps, dir > 0 ? "fwd" : dir < 0 ? "rev" : "stop", cam); motorDir = dir; }
        if (dir == 0) return;
        int c1 = camP0C1(), c3 = camP0C3();
        cam += dir * (double) dc / motorUnit;
        cam = ((cam % 7) + 7) % 7;
        if (camP0C1() != c1 || camP0C3() != c3) { mechEdges++; if (mechLog) log().printf("BODY step=%d cam %.2f: P0C.1=%d P0C.3=%d%n", b.steps, cam, camP0C1(), camP0C3()); }
        pin[0x0C] = (pin[0x0C] & ~0x0A) | camP0C1() << 1 | camP0C3() << 3;
    }
    int camP0C1() { double t = cam; return t < 1 || t >= 2 && t < 3 || t >= 5.5 ? 1 : 0; }
    int camP0C3() { double t = cam; return t < 0.5 || t >= 4 && t < 5 || t >= 6 ? 0 : 1; }
    final boolean mechLog = Boolean.getBoolean("bodyMechLog");

    // ---- AE (metering) sensor on SIO4, chip select P02.3 (low = selected) -------------------------
    // [C] 0xBDF02 (sensor check) needs P0C.7 = 1 after a plain command, else it sets error bit 0x34F03.0 and the
    // release state machine 0xBE0E8 never leaves its re-init state (0xBE16A returns 0xE for ever).
    // [C] 0xBF344 and the release loop 0xBE302: after an integration command (type 5) they wait while P0C.7 = 1;
    // 0xBCF5E routes P0C.7 to base timer 15, which measures the pulse (timeout = timer 15).
    // Model [G]: P0C.7 is the sensor's "integrating" output, driven high; a type-5 command starts an integration
    // that ends (P0C.7 low) -DbodyAeInt body cycles later (default 20000, about 0.5 ms: a bright scene);
    // a type-7 command (reset) sets it high again; status/config commands leave it. -DbodyAe=false = old pull-up model.
    final boolean aeModel = !"false".equals(System.getProperty("bodyAe"));
    final boolean aeLog = Boolean.getBoolean("bodyAeLog");
    final long aeInt = Long.getLong("bodyAeInt", 20000);
    boolean aeReady = true; long aeDoneAt;
    final List<Integer> aeCmd = new ArrayList<>();
    void aeChipSelect(boolean high) {
        if (!high) { aeCmd.clear(); return; }
        if (aeCmd.isEmpty()) return;
        int c0 = aeCmd.get(0), type = ~c0 & 7;           // [C] 0xB99B6: command type = NOT(first byte) & 7
        if (type == 5) { aeReady = true; aeDoneAt = b.cycles + aeInt; }   // F2/FA/E2..: start an integration
        else if (type == 7) { aeReady = true; aeDoneAt = 0; }             // F8/B8/88: reset [G]
        if (aeLog) log().printf("BODY step=%d AE sensor command%s%n", b.steps, aeCmd.stream().map(x -> String.format(" %02X", x)).reduce("", String::concat));
        aeCmd.clear();
    }

    String stateCode() {
        int m = mem.loadUnsigned8(0x34020, null);
        int[] order = {0, 2, 3, 4, 5, 6, 7}; int[] code = {0, 1, 2, 3, 4, 5, 6};
        for (int i = 0; i < order.length; i++) if ((m >> order[i] & 1) != 0) return String.valueOf(code[i]);
        return "-";
    }

    void report() {
        for (int ch = 0; ch < 12; ch++) flushSio(ch);
        System.out.println("== body I/O registers ==");
        for (int i = 0; i < 0x1000; i++) if (regR[i] + regW[i] > 0)
            System.out.printf("%03X R=%-8d W=%-8d last=%02X first pc=%05X%n", i, regR[i], regW[i], regLast[i], regFirstPc[i]);
        System.out.println("serial bytes per channel: " + Arrays.toString(sioCount));
    }

    // ---- save-state --------------------------------------------------------------------------
    void save(DataOutput o) throws IOException {
        for (int v : pin) o.writeInt(v);
        for (int v : lastOut) o.writeInt(v);
        for (int v : subIc) o.writeInt(v);
        for (int v : subWritten) o.writeInt(v);
        o.writeInt(subAddr); o.writeInt(subWriteNib); o.writeInt(subWriteHi);
        for (int v : eirr) o.writeInt(v);
        for (int v : extLevel) o.writeInt(v);
        for (int k = 0; k < 12; k++) { o.writeInt(sioLast[k]); o.writeInt(sioRxq[k].size()); for (int v : sioRxq[k]) o.writeInt(v); o.writeLong(sioCount[k]); }
        o.writeBoolean(dspResetReleased);
        for (int k = 0; k < 3; k++) { o.writeInt(rtCount[k]); o.writeInt(rtCsr[k]); o.writeLong(rtFrac[k]); }
        o.writeLong(lastCycles);
        o.writeInt(icFlags);
        for (int k = 0; k < 16; k++) { o.writeInt(btCount[k]); o.writeInt(btStc[k]); o.writeBoolean(btRun[k]); o.writeLong(btFrac[k]); }
        for (int u = 0; u < 2; u++) { o.writeInt(adFifo[u].size()); for (int v : adFifo[u]) o.writeInt(v); }
        for (int v : adValue) o.writeInt(v);
        saveMore(o);
    }
    void load(DataInput in) throws IOException {
        for (int i = 0; i < pin.length; i++) pin[i] = in.readInt();
        for (int i = 0; i < lastOut.length; i++) lastOut[i] = in.readInt();
        for (int i = 0; i < subIc.length; i++) subIc[i] = in.readInt();
        for (int i = 0; i < subWritten.length; i++) subWritten[i] = in.readInt();
        subAddr = in.readInt(); subWriteNib = in.readInt(); subWriteHi = in.readInt();
        for (int i = 0; i < 4; i++) eirr[i] = in.readInt();
        for (int i = 0; i < 32; i++) extLevel[i] = in.readInt();
        for (int k = 0; k < 12; k++) { sioLast[k] = in.readInt(); sioRxq[k].clear(); int n = in.readInt(); for (int i = 0; i < n; i++) sioRxq[k].add(in.readInt()); sioCount[k] = in.readLong(); }
        dspResetReleased = in.readBoolean();
        for (int k = 0; k < 3; k++) { rtCount[k] = in.readInt(); rtCsr[k] = in.readInt(); rtFrac[k] = in.readLong(); }
        lastCycles = in.readLong();
        icFlags = in.readInt();
        for (int k = 0; k < 16; k++) { btCount[k] = in.readInt(); btStc[k] = in.readInt(); btRun[k] = in.readBoolean(); btFrac[k] = in.readLong(); }
        for (int u = 0; u < 2; u++) { adFifo[u].clear(); int n = in.readInt(); for (int i = 0; i < n; i++) adFifo[u].add(in.readInt()); }
        for (int i = 0; i < adValue.length; i++) adValue[i] = in.readInt();
        loadMore(in);
    }
    void saveMore(DataOutput o) throws IOException { o.writeBoolean(aeReady); o.writeLong(aeDoneAt); saveRel(o); }
    void loadMore(DataInput in) throws IOException { aeReady = in.readBoolean(); aeDoneAt = in.readLong(); loadRel(in); }
    void saveRel(DataOutput o) throws IOException { o.writeDouble(cam); o.writeInt(motorDir); }
    void loadRel(DataInput in) throws IOException {
        try { cam = in.readDouble(); motorDir = in.readInt(); } catch (EOFException e) { cam = 6.2; motorDir = 0; }   // older snapshots
    }

    // ---- MemoryActivityListener -------------------------------------------------------------
    public boolean matches(int a) { return (a & 0xFFFFF000) == 0; }
    public boolean isReadOnly() { return false; }
    public Byte onLoadData8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {
        Integer r = read(a, 8, v & 0xFF); note(a, false, r == null ? v & 0xFF : r & 0xFF); return r == null ? null : (byte) (int) r;
    }
    public Integer onLoadData16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
        Integer r = read(a, 16, v & 0xFFFF); note(a, false, r == null ? v & 0xFFFF : r); return r;
    }
    public Integer onLoadData32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {
        Integer r = read(a, 32, v); note(a, false, r == null ? v : r); return r;
    }
    public void onLoadInstruction8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) {}
    public void onLoadInstruction16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
    public void onLoadInstruction32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) {}
    public void onStore8(byte[] p, int a, byte v, DebuggableMemory.AccessSource s) { note(a, true, v & 0xFF); write(a, v & 0xFF, 8); }
    public void onStore16(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { note(a, true, v & 0xFFFF); write(a, v & 0xFFFF, 16); }
    public void onStore32(byte[] p, int a, int v, DebuggableMemory.AccessSource s) { note(a, true, v); write(a, v, 32); }
}
