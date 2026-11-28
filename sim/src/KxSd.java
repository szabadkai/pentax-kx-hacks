import com.nikonhacker.emu.memory.DebuggableMemory;
import com.nikonhacker.emu.memory.listener.MemoryActivityListener;
import com.nikonhacker.emu.peripherials.interruptController.fr.FrInterruptController;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;

/**
 * SD host controller (SDHCI layout) at 0x67000000 plus an SD memory card backed by a raw image.
 *
 * Register access as the K-x driver does it (accessors at 0x1038D9C0..0x1038E3xx):
 *   32-bit: 0x00 SDMA addr, 0x08 arg, 0x10..0x1C resp, 0x20 data port, 0x24 present state
 *   16-bit: 0x04 blksize, 0x06 blkcnt, 0x0C xfer mode, 0x0E command, 0x2C clock,
 *           0x30/0x32 int status (W1C), 0x34/0x36 status enable, 0x38/0x3A signal enable,
 *           0x3C ACMD12 err, 0x40/0x42 capabilities (0x40 = cap[15:0], 0x42 = cap[31:16]), 0xFE version
 *   8-bit:  0x28 host ctl, 0x29 power, 0x2A gap, 0x2B wakeup, 0x2E timeout, 0x2F software reset
 * Interrupt: FR int 47 (handler table index 31, handler 0x1038A402); the driver mostly polls 0x30 instead.
 * Data path: xfer-mode bit 0 ("DMA") means the system DMAC (channel block at 0xD00 + 0x20*n, the driver uses
 * 0xD60) moves the data port 0x20 to/from RAM; SDMA address 0x00 is never written. Without bit 0 the CPU reads
 * the data port itself (ACMD51, CMD6, ACMD13). Both are modelled here, plus card insertion status (bit 6).
 *
 * Properties: sdImage=path (no image -> no card), sdSdsc=true (byte-addressed SDSC card, default SDHC),
 *             sdWp=true (write protected), sdLog=N (max log lines, default 3000), sdDelay=steps (completion
 *             latency, default 1, i.e. next tick), sdPioLE=true (data port little-endian packing).
 */
public class KxSd {
    static final int BASE = 0x67000000, IRQ = 47;

    final DebuggableMemory mem;
    final FrInterruptController ic;
    RandomAccessFile img;
    long imgSize;
    boolean present;
    final boolean sdhc, wp, pioLE;
    final long delay;
    int logLeft;

    // host registers
    int sdmaAddr, blkSize, blkCnt, arg, xferMode, cmdReg;
    final int[] resp = new int[4];
    int hostCtl, power, gap, wakeup, timeout, clock, acmd12err;
    int normSt, errSt, normEn, errEn, normSig, errSig;
    int admaAddr;
    boolean irqUp;

    // card
    enum St { IDLE, READY, IDENT, STBY, TRAN, DATA, RCV }
    St state = St.IDLE;
    boolean appCmd;
    final int rca = 0x0001;
    int busWidth4;
    long reads, writes, sectorsRead, sectorsWritten;

    // data transfer (PIO)
    byte[] buf;            // current block buffer
    int bufPos;
    int blocksLeft;
    boolean readXfer, writeXfer;
    long curSector;        // block index into image for multi transfers
    byte[] fixedData;      // non-memory data (SCR, switch status, SD status)
    boolean cmdInhibit, datInhibit;

    // deferred events, run from tick()
    static class Ev { long due; Runnable r; Ev(long d, Runnable r) { due = d; this.r = r; } }
    final List<Ev> events = new ArrayList<>();

    KxSd(DebuggableMemory mem, FrInterruptController ic, String path) {
        this.mem = mem; this.ic = ic;
        sdhc = !Boolean.getBoolean("sdSdsc");
        wp = Boolean.getBoolean("sdWp");
        pioLE = Boolean.getBoolean("sdPioLE");
        delay = Long.getLong("sdDelay", 1);
        logLeft = Integer.getInteger("sdLog", 3000);
        boolean ok = false;
        if (path != null && !path.isEmpty()) {
            try {
                img = new RandomAccessFile(path, wp ? "r" : "rw");
                imgSize = img.length();
                ok = true;
                System.out.printf("SD card image %s, %d MB, %s%s%n", path, imgSize >> 20, sdhc ? "SDHC" : "SDSC", wp ? ", write-protected" : "");
            } catch (IOException e) {
                System.out.println("SD card image " + path + ": " + e.getMessage() + " -> no card");
            }
        } else System.out.println("SD: no sdImage given -> no card");
        present = ok;
    }

    /** Installs the controller at 0x67000000 and hooks its timing into the KxBoot run loop. */
    static final boolean STRICT_HCS = Boolean.getBoolean("sdStrictHcs");   // -DsdStrictHcs=true
    static KxSd last;   // the installed controller (scenario card-eject / card-insert)
    /** Scenario: pull the card out (false) or put it back (true); the image stays open. */
    void setPresent(boolean p) { if (p && img == null) return; present = p; System.out.printf("SD card %s at step %d%n", p ? "inserted" : "removed", KxBoot.step); }

    static KxSd install(DebuggableMemory mem, FrInterruptController ic, String imagePath) {
        KxSd sd = new KxSd(mem, ic, imagePath);
        last = sd;
        mem.addActivityListener(sd.listener());
        mem.addActivityListener(sd.dmacListener());
        // KxBoot ticks every engine every 4096 steps; a dummy engine drives our deferred events.
        KxBoot.engines.add(new KxDevices.Engine("sd", 0, 0, 0, 0, 0, 0, 0, 0) {
            @Override void tick() { sd.tick(); }
            @Override public boolean matches(int a) { return false; }
        });
        return sd;
    }

    void log(String fmt, Object... a) {
        if (logLeft <= 0) return;
        if (--logLeft == 0) { System.out.println("SD (log limit reached)"); return; }
        System.out.printf("SD [%d pc=%08X] %s%n", KxBoot.step, KxBoot.cpu != null ? KxBoot.cpu.pc : 0, String.format(fmt, a));
    }

    // ---------------------------------------------------------------- timing / interrupts
    void later(Runnable r) { events.add(new Ev(KxBoot.step + delay, r)); }

    void tick() {
        // The SD driver's power-up and polling waits busy-loop on a reload timer in the shared delay helper at
        // 0x1051EE00 for tens of millions of instructions; that is legitimate, so keep KxBoot's stall detector quiet.
        if (present && KxBoot.lastHot == 0x1051EE00) KxBoot.stuckWindows = 0;
        if (events.isEmpty()) return;
        List<Ev> due = new ArrayList<>();
        for (int i = 0; i < events.size(); ) {
            if (events.get(i).due <= KxBoot.step) due.add(events.remove(i)); else i++;
        }
        for (Ev e : due) e.r.run();
    }

    void setNorm(int bits) { normSt |= bits & (normEn | 0x8000); updateIrq(); }
    void setErr(int bits) { errSt |= bits & errEn; updateIrq(); }

    int normStatus() { return (normSt & 0x7FFF) | (errSt != 0 ? 0x8000 : 0); }

    void updateIrq() {
        boolean up = (normStatus() & normSig) != 0 || (errSt & errSig) != 0;
        if (up && !irqUp) ic.request(IRQ);
        if (!up && irqUp) ic.removeRequest(IRQ);
        if (up) ic.request(IRQ);   // keep it queued while asserted (level)
        irqUp = up;
    }

    void softReset(int bits) {
        if ((bits & 1) != 0) {   // reset all
            sdmaAddr = blkSize = blkCnt = arg = xferMode = cmdReg = 0;
            resp[0] = resp[1] = resp[2] = resp[3] = 0;
            hostCtl = power = gap = wakeup = timeout = clock = 0;
            normSt = errSt = normEn = errEn = normSig = errSig = 0;
            acmd12err = 0;
            events.clear();
            cmdInhibit = datInhibit = false; readXfer = writeXfer = false;
            log("software reset ALL");
        }
        if ((bits & 2) != 0) { cmdInhibit = false; }
        if ((bits & 4) != 0) { datInhibit = false; readXfer = writeXfer = false; buf = null; }
        updateIrq();
    }

    // ---------------------------------------------------------------- register file
    int presentState() {
        int v = 0;
        if (cmdInhibit) v |= 1;
        if (datInhibit) v |= 2;
        if (writeXfer) v |= 1 << 8;
        if (readXfer) v |= 1 << 9;
        if (writeXfer && buf != null && bufPos < buf.length) v |= 1 << 10;
        if (readXfer && buf != null && bufPos < buf.length) v |= 1 << 11;
        if (present) v |= 1 << 16;
        v |= 1 << 17;                     // card state stable
        if (present) v |= 1 << 18;        // card detect pin level
        if (!wp) v |= 1 << 19;            // write enabled
        v |= 0xF << 20;                   // DAT[3:0] high
        v |= 1 << 24;                     // CMD high
        return v;
    }

    static final int CAP = 0x0160_B20F;   // cap[31:16]: 3.3V, SDMA, high speed (no ADMA2); cap[15:0]: 50 MHz base, timeout 15

    Integer reg(int off, int w) {
        switch (off) {
            case 0x00: return sdmaAddr;
            case 0x04: return w == 32 ? (blkSize << 16 | blkCnt) : blkSize;
            case 0x06: return blkCnt;
            case 0x08: return arg;
            case 0x0C: return w == 32 ? (xferMode << 16 | cmdReg) : xferMode;
            case 0x0E: return cmdReg;
            case 0x10: return resp[0];
            case 0x14: return resp[1];
            case 0x18: return resp[2];
            case 0x1C: return resp[3];
            case 0x20: return dataRead(w);
            case 0x24: return w == 32 ? presentState() : w == 16 ? presentState() & 0xFFFF : presentState() & 0xFF;
            case 0x25: return presentState() >>> 8 & 0xFF;
            case 0x26: return w == 16 ? presentState() >>> 16 : presentState() >>> 16 & 0xFF;
            case 0x27: return presentState() >>> 24;
            case 0x28: return w == 8 ? hostCtl : (hostCtl << 8 | power);
            case 0x29: return power;
            case 0x2A: return w == 8 ? gap : (gap << 8 | wakeup);
            case 0x2B: return wakeup;
            case 0x2C: { int c = clockVal(); return w == 8 ? c >>> 8 : w == 32 ? (c << 16 | timeout << 8) : c; }
            case 0x2D: return clockVal() & 0xFF;
            case 0x2E: return w == 8 ? timeout : timeout << 8;
            case 0x2F: return 0;
            case 0x30: return w == 32 ? (normStatus() << 16 | errSt) : normStatus();
            case 0x32: return errSt;
            case 0x34: return w == 32 ? (normEn << 16 | errEn) : normEn;
            case 0x36: return errEn;
            case 0x38: return w == 32 ? (normSig << 16 | errSig) : normSig;
            case 0x3A: return errSig;
            case 0x3C: return acmd12err;
            case 0x40: return w == 32 ? CAP : CAP & 0xFFFF;
            case 0x42: return CAP >>> 16;
            case 0x48: case 0x4A: return w == 32 ? 0x00000040 : off == 0x48 ? 0x0040 : 0;   // max current 3.3V
            case 0x58: return admaAddr;
            case 0xFC: return w == 32 ? 0x00000001 : 0;
            case 0xFE: return 0x0001;   // SDHCI spec 2.0
        }
        return 0;
    }

    int clockVal() { int c = clock; if ((c & 1) != 0) c |= 2; return c; }

    void regWrite(int off, int v, int w) {
        switch (off) {
            case 0x00: sdmaAddr = v; if (w == 32 && pausedDma != null) { Runnable r = pausedDma; pausedDma = null; r.run(); } break;
            case 0x04: if (w == 32) { blkSize = v >>> 16; blkCnt = v & 0xFFFF; } else blkSize = v & 0xFFFF; break;
            case 0x06: blkCnt = v & 0xFFFF; break;
            case 0x08: arg = v; break;
            case 0x0C: if (w == 32) { xferMode = v >>> 16; command(v & 0xFFFF); } else xferMode = v & 0xFFFF; break;
            case 0x0E: if (w == 8) command(v << 8 | (cmdReg & 0xFF)); else command(v & 0xFFFF); break;
            case 0x0F: command((cmdReg & 0xFF00) | (v & 0xFF)); break;   // unlikely
            case 0x20: dataWrite(v, w); break;
            case 0x28: if (w == 8) hostCtl = v; else { hostCtl = v >>> 8 & 0xFF; power = v & 0xFF; } break;
            case 0x29: power = v; break;
            case 0x2A: if (w == 8) gap = v; else { gap = v >>> 8 & 0xFF; wakeup = v & 0xFF; } break;
            case 0x2B: wakeup = v; break;
            case 0x2C:
                if (w == 8) clock = (v << 8) | (clock & 0xFF);
                else if (w == 32) { clock = v >>> 16; timeout = v >>> 8 & 0xFF; softReset(v & 0xFF); }
                else clock = v & 0xFFFF;
                break;
            case 0x2D: clock = (clock & 0xFF00) | (v & 0xFF); break;
            case 0x2E: if (w == 8) timeout = v; else { timeout = v >>> 8 & 0xFF; softReset(v & 0xFF); } break;
            case 0x2F: softReset(v); break;
            case 0x30:
                if (w == 32) { normSt &= ~(v >>> 16); errSt &= ~(v & 0xFFFF); }
                else normSt &= ~v;
                updateIrq(); break;
            case 0x32: errSt &= ~v; updateIrq(); break;
            case 0x34: {
                int old = normEn;
                if (w == 32) { normEn = v >>> 16; errEn = v & 0xFFFF; } else normEn = v & 0xFFFF;
                normSt &= normEn | 0x8000; errSt &= errEn;
                if ((old & 0x40) == 0 && (normEn & 0x40) != 0 && present) later(() -> { log("card insertion status"); setNorm(0x40); });
                updateIrq(); break;
            }
            case 0x36: errEn = v & 0xFFFF; errSt &= errEn; updateIrq(); break;
            case 0x38: if (w == 32) { normSig = v >>> 16; errSig = v & 0xFFFF; } else normSig = v & 0xFFFF; updateIrq(); break;
            case 0x3A: errSig = v & 0xFFFF; updateIrq(); break;
            case 0x3C: acmd12err = v; break;
            case 0x58: admaAddr = v; break;
        }
    }

    MemoryActivityListener listener() {
        return new KxDevices.Device(BASE, 0x100) {
            @Override Integer read(int off, int w) { return reg(off, w); }
            @Override void write(int off, int v, int w) { regWrite(off, v, w); }
        };
    }

    // ---------------------------------------------------------------- card model
    static void setBits(int[] r, int hi, int lo, long val) {   // r[0] = bits 31:0 ... r[3] = bits 127:96
        for (int b = lo; b <= hi; b++) {
            int bit = (int) (val >>> (b - lo) & 1);
            r[b >> 5] = (r[b >> 5] & ~(1 << (b & 31))) | bit << (b & 31);
        }
    }

    int[] cid() {
        int[] r = new int[4];
        setBits(r, 127, 120, 0x03);              // MID
        setBits(r, 119, 104, 'K' << 8 | 'X');    // OID
        long pnm = 0; for (char c : "KXSIM".toCharArray()) pnm = pnm << 8 | c;
        setBits(r, 103, 64, pnm);                // PNM
        setBits(r, 63, 56, 0x10);                // PRV
        setBits(r, 55, 24, 0x12345678L);         // PSN
        setBits(r, 19, 8, (26 << 4) | 11);       // MDT 2026-11
        setBits(r, 0, 0, 1);
        return r;
    }

    int[] csd() {
        int[] r = new int[4];
        if (sdhc) {
            setBits(r, 127, 126, 1);
            setBits(r, 119, 112, 0x0E);          // TAAC
            setBits(r, 103, 96, 0x32);           // TRAN_SPEED 25 MHz
            setBits(r, 95, 84, 0x5B5);           // CCC
            setBits(r, 83, 80, 9);               // READ_BL_LEN
            setBits(r, 69, 48, imgSize / (512 * 1024) - 1);   // C_SIZE
            setBits(r, 46, 46, 1);               // ERASE_BLK_EN
            setBits(r, 45, 39, 0x7F);            // SECTOR_SIZE
            setBits(r, 28, 26, 2);               // R2W_FACTOR
            setBits(r, 25, 22, 9);               // WRITE_BL_LEN
            setBits(r, 14, 14, 1);               // COPY
        } else {
            // capacity = (C_SIZE+1) * 2^(C_SIZE_MULT+2) * 512
            long blocks = imgSize / 512; int mult = 7;
            while (mult > 0 && blocks / (1L << (mult + 2)) > 4096) mult++;
            if (mult > 7) mult = 7;
            long csize = blocks / (1L << (mult + 2)) - 1;
            if (csize > 4095) csize = 4095;
            setBits(r, 127, 126, 0);
            setBits(r, 119, 112, 0x26);
            setBits(r, 111, 104, 0);
            setBits(r, 103, 96, 0x32);
            setBits(r, 95, 84, 0x5F5);
            setBits(r, 83, 80, 9);
            setBits(r, 73, 62, csize);
            setBits(r, 61, 59, 6); setBits(r, 58, 56, 6); setBits(r, 55, 53, 6); setBits(r, 52, 50, 6);
            setBits(r, 49, 47, mult);
            setBits(r, 46, 46, 1);
            setBits(r, 45, 39, 0x7F);
            setBits(r, 28, 26, 4);
            setBits(r, 25, 22, 9);
            setBits(r, 14, 14, 1);
        }
        setBits(r, 0, 0, 1);
        return r;
    }

    int cardStatus() {
        int st;
        switch (state) {
            case IDLE: st = 0; break; case READY: st = 1; break; case IDENT: st = 2; break; case STBY: st = 3; break;
            case TRAN: st = 4; break; case DATA: st = 5; break; default: st = 6;
        }
        return st << 9 | 0x100 | (appCmd ? 0x20 : 0);
    }

    /** Response types: 0 none, 1 R1/R1b/R3/R6/R7 (48-bit), 2 R2 (136-bit). null = no response (timeout). */
    void command(int c) {
        cmdReg = c;
        int idx = c >>> 8 & 0x3F, rtype = c & 3;
        boolean data = (c & 0x20) != 0;
        boolean app = appCmd; appCmd = false;
        String name = (app ? "ACMD" : "CMD") + idx;
        if (!present) {
            log("%s arg=%08X -> no card (timeout)", name, arg);
            cmdInhibit = true;
            later(() -> { cmdInhibit = false; setErr(1); setNorm(0); });
            return;
        }
        int r = 0; int[] r2 = null; boolean ok = true;
        Runnable dataPhase = null;
        switch (app ? 0x100 | idx : idx) {
            case 0: state = St.IDLE; break;
            case 2: r2 = cid(); state = St.IDENT; break;
            case 3: state = St.STBY; r = rca << 16 | 0x0500; break;   // R6
            case 7: if ((arg >>> 16) == rca) { r = cardStatus(); state = St.TRAN; } else { r = cardStatus(); state = St.STBY; } break;
            case 8: r = arg & 0xFFF; break;                            // R7
            case 9: r2 = csd(); break;
            case 10: r2 = cid(); break;
            case 12: r = cardStatus(); state = St.TRAN; stopData(); break;
            case 13: r = cardStatus(); break;
            case 15: state = St.IDLE; break;
            case 16: r = cardStatus(); break;
            case 23: r = cardStatus(); break;
            case 55: appCmd = true; r = cardStatus() | 0x20; break;
            case 6: {   // CMD6 SWITCH_FUNC: 64-byte status
                r = cardStatus();
                byte[] d = new byte[64];
                d[0] = 0; d[1] = 1;                    // max current 1 mA... (bits 511:496)
                d[2] = (byte) 0x80; d[3] = 0x01;       // group 6 support ..
                d[12] = (byte) 0x80; d[13] = 0x03;     // group 1 support: default + high speed
                d[16] = (byte) ((arg & 0xF) == 0xF ? 0 : arg & 0xF);   // group 1 result
                d[17] = 0; // version
                fixedData = d; break;
            }
            case 0x106: busWidth4 = arg & 3; r = cardStatus(); break;   // ACMD6
            case 0x10D: { r = cardStatus(); fixedData = new byte[64]; fixedData[0] = (byte) (busWidth4 == 2 ? 0x80 : 0); fixedData[8] = 2; break; }  // ACMD13 SD status
            case 0x116: { r = cardStatus(); long n = sectorsWritten; fixedData = new byte[]{(byte) (n >>> 24), (byte) (n >>> 16), (byte) (n >>> 8), (byte) n}; break; }   // ACMD22
            case 0x117: r = cardStatus(); break;   // ACMD23
            case 0x129:   // ACMD41 -> R3 OCR
                if (sdhc && STRICT_HCS && (arg & 0x40000000) == 0) { r = 0x00FF8000; break; }   // spec: an SDHC card never leaves busy for a host without HCS
                r = sdhc ? 0xC0FF8000 : 0x80FF8000; if (state == St.IDLE) state = St.READY; break;
            case 0x12A: r = cardStatus(); break;   // ACMD42
            case 0x133: {   // ACMD51 SCR
                r = cardStatus();
                fixedData = new byte[]{0x02, 0x35, (byte) 0x80, 0x00, 0, 0, 0, 0};   // SCR v1.0, SD spec 2.0, DAT bus 1+4, security 3
                break;
            }
            case 17: case 18: case 24: case 25: r = cardStatus(); break;
            default: ok = false;
        }
        if (!ok) {
            log("%s arg=%08X -> unsupported (timeout)", name, arg);
            cmdInhibit = true;
            later(() -> { cmdInhibit = false; setErr(1); });
            return;
        }
        if (r2 != null) {   // R2: RESP holds response bits 127:8 in 119:0
            resp[0] = r2[0] >>> 8 | r2[1] << 24;
            resp[1] = r2[1] >>> 8 | r2[2] << 24;
            resp[2] = r2[2] >>> 8 | r2[3] << 24;
            resp[3] = r2[3] >>> 8;
        } else if (rtype != 0) {
            resp[0] = r;
        }
        if (idx != 13 || logLeft > 2000) log("%s arg=%08X flags=%02X xfer=%04X blk=%dx%d dma=%08X -> %08X%s", name, arg, c & 0xFF, xferMode, blkCnt, blkSize & 0xFFF, sdmaAddr,
                r2 != null ? resp[3] : resp[0], r2 != null ? " (R2)" : "");
        cmdInhibit = true;
        if (data) datInhibit = true;
        final int fidx = idx; final boolean fapp = app;
        later(() -> {
            cmdInhibit = false;
            setNorm(1);
            if (data) startData(fidx, fapp);
        });
    }

    // ---------------------------------------------------------------- data
    boolean dma() { return (xferMode & 1) != 0; }
    int blockLen() { int b = blkSize & 0xFFF; return b == 0 ? 512 : b; }
    int nBlocks() {
        if ((xferMode & 0x20) == 0) return 1;
        if ((xferMode & 2) != 0) return blkCnt;
        return blkCnt != 0 ? blkCnt : 1;
    }
    static int dmaAddr(int phys) {
        // SDRAM (physical 0x0xxxxxxx and its 0x8/0xC aliases) -> the cached alias; anything else (e.g. the internal
        // RAM at 0x6A000000 that playback's PIO + DMAC reads use, dst 0x6A02F700) is addressed as is (agent "shoot").
        int top = phys >>> 28;
        return top == 0 || top == 8 || top == 0xC ? (phys & 0x0FFFFFFF) | 0xC0000000 : phys;
    }

    Runnable pausedDma;

    // ---------------------------------------------------------------- system DMAC channels (0xD40 + 0x20*n)
    // Layout from the driver at 0x1038F0xx..0x1038F3xx: +0 cfg16 (0x813 = IO->mem, 0x823 = mem->IO), +2 status16
    // (bit 8 done, bit 11/12 error, bit 15 busy), +4 ctrl16 (bit 15 start), +8 src32, +C dst32, +18 byte count32.
    static final int DMAC = 0xD00, NCH = 8;
    static class Ch { int cfg, st, ctrl, src, dst, len, done; boolean ours, active; }
    final Ch[] ch = new Ch[NCH];
    { for (int i = 0; i < NCH; i++) ch[i] = new Ch(); }
    static final int PORT = BASE + 0x20;

    MemoryActivityListener dmacListener() {
        return new KxDevices.Device(DMAC, NCH * 0x20) {
            @Override Integer read(int off, int w) {
                Ch c = ch[off >> 5]; if (!c.ours) return null;
                switch (off & 0x1F) {
                    case 0x00: return w == 32 ? (c.cfg << 16 | c.st) : c.cfg;
                    case 0x02: return c.st;
                    case 0x04: return c.ctrl;
                }
                return null;
            }
            @Override void write(int off, int v, int w) {
                Ch c = ch[off >> 5];
                switch (off & 0x1F) {
                    case 0x00: if (w == 32) { c.cfg = v >>> 16; c.st = v & 0xFFFF; } else c.cfg = v & 0xFFFF; break;
                    case 0x02: c.st = v & 0xFFFF; break;
                    case 0x04: {
                        int old = c.ctrl; c.ctrl = v & 0xFFFF;
                        if ((old & 0x8000) == 0 && (c.ctrl & 0x8000) != 0) {
                            c.ours = c.src == PORT || c.dst == PORT;
                            if (c.ours) { c.active = true; c.done = 0; c.st = 0x8000; log("DMAC ch%d start cfg=%04X ctrl=%04X %08X -> %08X len=%d", off >> 5, c.cfg, c.ctrl, c.src, c.dst, c.len); later(KxSd.this::serviceDma); }
                        }
                        if ((c.ctrl & 0x8000) == 0) c.active = false;
                        break;
                    }
                    case 0x08: c.src = v; break;
                    case 0x0C: c.dst = v; break;
                    case 0x18: c.len = v; break;
                }
            }
        };
    }

    /** Move whatever block the card buffer holds through an active DMAC channel. */
    void serviceDma() {
        if (buf == null || bufPos >= buf.length) return;
        for (int i = 0; i < NCH; i++) {
            Ch c = ch[i];
            if (!c.active) continue;
            if (readXfer && c.src == PORT) {
                int base = dmaAddr(c.dst) + c.done;
                int n = Math.min(buf.length - bufPos, c.len - c.done);
                for (int k = 0; k < n; k++) mem.store8(base + k, buf[bufPos + k], null);
                c.done += n;
                dataRead(0, n);
            } else if (writeXfer && c.dst == PORT) {
                int base = dmaAddr(c.src) + c.done;
                int n = Math.min(buf.length - bufPos, c.len - c.done);
                byte[] tmp = new byte[n];
                for (int k = 0; k < n; k++) tmp[k] = (byte) mem.loadUnsigned8(base + k, null);
                c.done += n;
                dataWrite(tmp, n);
            } else continue;
            if (c.done >= c.len) { c.active = false; c.ctrl &= ~0x8000; c.st = 0x0100; log("DMAC ch%d done (%d bytes)", i, c.done); }
            return;
        }
    }

    void startData(int idx, boolean app) {
        boolean memCmd = !app && (idx == 17 || idx == 18 || idx == 24 || idx == 25);
        boolean isWrite = memCmd && (idx == 24 || idx == 25);
        int bl = blockLen(), n = memCmd ? nBlocks() : 1;
        if (memCmd) {
            long a = arg & 0xFFFFFFFFL;
            curSector = sdhc ? a : a / 512;
            if (isWrite) { writes++; } else { reads++; }
            log("%s sector %d x%d (%s, blk %d)", isWrite ? "WRITE" : "READ", curSector, n, dma() ? "via DMAC" : "PIO", bl);
        }
        byte[] fixed = memCmd ? null : fixedData;
        if (!memCmd && fixed == null) fixed = new byte[bl];
        // PIO
        blocksLeft = n;
        readXfer = !isWrite; writeXfer = isWrite;
        if (memCmd) fixedData = null; else fixedData = fixed;
        nextPioBlock();
    }

    void nextPioBlock() {
        int bl = blockLen();
        if (blocksLeft <= 0) {
            readXfer = writeXfer = false; buf = null; state = St.TRAN;
            later(() -> { datInhibit = false; if ((xferMode & 4) != 0) resp[3] = cardStatus(); setNorm(2); });
            return;
        }
        if (readXfer) {
            byte[] src = fixedData != null ? fixedData : readSector(curSector, bl);
            buf = new byte[bl];
            System.arraycopy(src, 0, buf, 0, Math.min(bl, src.length));
        } else buf = new byte[bl];
        bufPos = 0;
        if (dma()) { later(this::serviceDma); return; }   // external DMAC moves the block, no buffer-ready status
        final boolean rd = readXfer;
        later(() -> setNorm(rd ? 0x20 : 0x10));
    }

    int dataRead(int w) {
        if (!readXfer || buf == null) return 0;
        int n = w / 8, v = 0;
        for (int i = 0; i < n; i++) {
            int b = bufPos < buf.length ? buf[bufPos++] & 0xFF : 0;
            v = pioLE ? v | b << (8 * i) : v << 8 | b;
        }
        blockDrained();
        return v;
    }

    void dataRead(int dummy, int nbytes) { bufPos += nbytes; blockDrained(); }

    void dataWrite(byte[] b, int n) {
        System.arraycopy(b, 0, buf, bufPos, n); bufPos += n;
        blockFilled();
    }

    void blockDrained() {
        if (bufPos >= buf.length) {
            blocksLeft--; curSector++;
            if ((xferMode & 2) != 0 && blkCnt > 0) blkCnt--;
            buf = null;
            nextPioBlock();
        }
    }

    void dataWrite(int v, int w) {
        if (!writeXfer || buf == null) return;
        int n = w / 8;
        for (int i = 0; i < n; i++) {
            int b = pioLE ? v >>> (8 * i) & 0xFF : v >>> (8 * (n - 1 - i)) & 0xFF;
            if (bufPos < buf.length) buf[bufPos++] = (byte) b;
        }
        blockFilled();
    }

    void blockFilled() {
        if (bufPos >= buf.length) {
            writeSector(curSector, buf);
            blocksLeft--; curSector++;
            if ((xferMode & 2) != 0 && blkCnt > 0) blkCnt--;
            buf = null;
            nextPioBlock();
        }
    }

    void stopData() {
        if (readXfer || writeXfer) { readXfer = writeXfer = false; buf = null; later(() -> { datInhibit = false; setNorm(2); }); }
    }

    byte[] readSector(long sector, int len) {
        byte[] b = new byte[len];
        try {
            long off = sector * 512;
            if (off + len <= imgSize) { img.seek(off); img.readFully(b); }
        } catch (IOException e) { log("read error %s", e); }
        sectorsRead++;
        return b;
    }

    void writeSector(long sector, byte[] b) {
        sectorsWritten++;
        if (wp) return;
        try {
            long off = sector * 512;
            if (off + b.length <= imgSize) { img.seek(off); img.write(b); }
        } catch (IOException e) { log("write error %s", e); }
    }
}
