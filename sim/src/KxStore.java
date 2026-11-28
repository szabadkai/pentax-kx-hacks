import com.nikonhacker.emu.memory.DebuggableMemory;

/**
 * Development harness, last stage (-DdevStore=true, needs -DsdImage and a snapshot booted WITH that card, e.g.
 * one saved by a run with -DsdImage): thumbnail + Exif file assembly + write to the SD card through the
 * FIRMWARE's own file system (FAT library 0x1054E000.., KxSd underneath).
 *
 *  1. thumbnail: the harness box-scales the main YCbCr planes to 160x120 (letterboxed, like the PEF's IFD1
 *     thumbnail) [M], then calls the firmware's unit-1 JPEG encode driver 0x103EF058 (same parameter block as
 *     0x103ED9DC); KxJpeg encodes it on codec 0x40150000.
 *  2. file: SOI + APP1 Exif (TIFF MM, IFD0 Make/Model/DateTime/Orientation, Exif IFD with ExifVersion,
 *     IFD1 = the unit-1 thumbnail) + the unit-0 stream minus its SOI. ASSEMBLED BY THE HARNESS [M]: the
 *     firmware's Exif composer (0x10434000..0x10446000) is not run; the strings come from the ROM (Make
 *     0x105D54DC, Model at 0x10000098, ExifVersion "0221" from the template 0x105EE3F0).
 *  3. write: FS object = *(StoreImage service 0xC060CAF0 + 0x328) (vtable 0x1064E34C), the object the firmware's
 *     own debug writers use (0x103B4CEC: open slot +0x28, write +0x40, close +0x30):
 *       0x10551E5A mkdir(fs, "C:\DCIM") / (fs, "C:\DCIM\100PENTX")   (driver slot +0x50; [G] mkdir: the DCF code
 *                   0x10422D5C calls it on a folder path and accepts error 8 = exists)
 *       0x10551AF2 open(fs, "C:\DCIM\100PENTX\IMGP0001.JPG", 0, &handle)  (mode 0 = create/write, as the debug writer)
 *       0x10551CA4 write(fs, handle, buf, len)
 *       0x10551BAA close(fs, handle)
 * Options: -DdevStore=true, -DdevFile=C:\DCIM\100PENTX\IMGP0001.JPG, -DdevThumb=false (no thumbnail / IFD1).
 */
public class KxStore {
    static final boolean on = Boolean.getBoolean("devStore");
    static final int STORE_SVC = 0xC060CAF0, FS_VT = 0x1064E34C;
    static final int TY = 0xC9900000, TCB = 0xC9906000, TCR = 0xC9909000, TJ = 0xC9A00000, FILE = 0xC8000000;
    static final int STR = 0xCE004000, HND = 0xCE004400, TP = 0xCE004800, TDRV = 0xCE001400;
    static final int TW = 160, TH = 120;
    static DebuggableMemory mem;
    static int step, fs, mainAddr, mainLen, thumbLen, fileLen;
    static String path;
    static boolean thumb = !"false".equals(System.getProperty("devThumb"));

    static int r32(int a) { return mem.load32(a, null); }
    static int r8(int a) { return mem.loadUnsigned8(a, null); }
    static void w8(int a, int v) { mem.store8(a, v, null); }
    static void w16(int a, int v) { mem.store16(a, v, null); }
    static void w32(int a, int v) { mem.store32(a, v, null); }
    static int phys(int a) { return a & 0x0FFFFFFF; }
    static int str(int a, String s) { for (int i = 0; i < s.length(); i++) w8(a + i, s.charAt(i)); w8(a + s.length(), 0); return a; }

    static boolean next(DebuggableMemory m) throws Exception {
        mem = m;
        switch (step++) {
            case 0: {
                KxJpeg j = KxJpeg.last;
                mainLen = j.bytes; mainAddr = 0xC0000000 | phys(r32(j.base + 0xF28));
                fs = 0xC0000000 | phys(r32(STORE_SVC + 0x328));
                if (r32(fs) != FS_VT) throw new IllegalStateException(String.format("FS object %08X has vptr %08X, not %08X", fs, r32(fs), FS_VT));
                if (!thumb) { step = 2; return next(m); }
                scaleThumb();
                for (int i = 0; i < 0x100; i += 4) { w32(TDRV + i, 0); w32(TP + i, 0); }
                w32(TDRV + 0x0C, KxDevelop.OBJ + 0x2B00);   // HAL object pointer (fake, zero; the setters use fixed addresses)
                w32(TP + 0x00, phys(TY)); w32(TP + 0x04, phys(TCB)); w32(TP + 0x08, phys(TCR)); w32(TP + 0x0C, phys(TJ));
                w16(TP + 0x10, TW); w16(TP + 0x12, TW); w16(TP + 0x14, TH); w16(TP + 0x16, 0);
                w32(TP + 0x18, 0x10000); w32(TP + 0x20, Integer.getInteger("devThumbQuality", 9000)); w32(TP + 0x28, 1);
                KxDevelop.call(0x103EF058, TDRV, KxDevelop.OBJ + 0x400, TP, 0);
                return true;
            }
            case 1: {   // unit-1 encode finished (KxDevelop waits for KxJpeg.pending)
                KxJpeg j = KxJpeg.last;
                thumbLen = j.unit == 1 ? j.bytes : 0;
                System.out.printf("STORE: thumbnail %dx%d: %d bytes from codec unit %d%n", TW, TH, thumbLen, j.unit);
                step = 2;
                return next(m);
            }
            case 2: {
                assemble();
                str(STR, "C:\\DCIM");
                KxDevelop.call(0x10551E5A, fs, STR, 0, 0);
                return true;
            }
            case 3:
                System.out.printf("STORE: mkdir C:\\DCIM -> %d%n", KxDevelop.lastRet);
                str(STR, "C:\\DCIM\\100PENTX");
                KxDevelop.call(0x10551E5A, fs, STR, 0, 0);
                return true;
            case 4:
                System.out.printf("STORE: mkdir C:\\DCIM\\100PENTX -> %d%n", KxDevelop.lastRet);
                path = System.getProperty("devFile", "C:\\DCIM\\100PENTX\\IMGP0001.JPG");
                str(STR, path); w32(HND, 0);
                KxDevelop.call(0x10551AF2, fs, STR, 0, HND);
                return true;
            case 5:
                System.out.printf("STORE: open %s -> %d, handle %08X%n", path, KxDevelop.lastRet, r32(HND));
                if (r32(HND) == 0) { System.out.println("STORE: open failed, nothing written"); return false; }
                KxDevelop.call(0x10551CA4, fs, r32(HND), FILE, fileLen);
                return true;
            case 6:
                System.out.printf("STORE: write %d bytes -> %d%n", fileLen, KxDevelop.lastRet);
                KxDevelop.call(0x10551BAA, fs, r32(HND), 0, 0);
                return true;
            case 7:
                System.out.printf("STORE: close -> %d; %s written by the firmware's file system (check the card with tools/fat32.py)%n", KxDevelop.lastRet, path);
                return false;
            default:
                return false;
        }
    }

    /** Box-scale the main 4:2:2 planes (KxDevelop's YB/CBB/CRB) to a letterboxed 160x120 4:2:2 thumbnail. [M] */
    static void scaleThumb() {
        int W = KxDevelop.outW, H = KxDevelop.outH, th = TW * H / W & ~1, y0 = (TH - th) / 2;
        for (int y = 0; y < TH; y++) for (int x = 0; x < TW; x++) {
            int yy = y - y0;
            if (yy < 0 || yy >= th) { w8(TY + y * TW + x, 0); if ((x & 1) == 0) { w8(TCB + y * TW / 2 + x / 2, 128); w8(TCR + y * TW / 2 + x / 2, 128); } continue; }
            int sx0 = x * W / TW, sx1 = (x + 1) * W / TW, sy0 = yy * H / th, sy1 = (yy + 1) * H / th;
            long s = 0, n = 0, cb = 0, cr = 0;
            for (int sy = sy0; sy < sy1; sy += 2) for (int sx = sx0; sx < sx1; sx += 2) {
                s += r8(KxDevelop.YB + sy * W + sx);
                cb += r8(KxDevelop.CBB + sy * (W / 2) + sx / 2); cr += r8(KxDevelop.CRB + sy * (W / 2) + sx / 2); n++;
            }
            w8(TY + y * TW + x, (int) (s / n));
            if ((x & 1) == 0) { w8(TCB + y * TW / 2 + x / 2, (int) (cb / n)); w8(TCR + y * TW / 2 + x / 2, (int) (cr / n)); }
        }
    }

    // ---- Exif assembly (harness, [M]) ----
    static java.io.ByteArrayOutputStream tiff;
    static String rom(int a, int max) { StringBuilder b = new StringBuilder(); for (int i = 0; i < max; i++) { int c = r8(a + i); if (c == 0) break; b.append((char) c); } return b.toString(); }
    static void assemble() throws Exception {
        String make = rom(0x105D54DC, 32), model = rom(0x10000098, 32), ver = rom(0x105EE3F0 + 8, 4);
        java.time.LocalDateTime t = java.time.LocalDateTime.parse(System.getProperty("rtcTime", "2026-11-05T12:00:00"));
        String dt = String.format("%04d:%02d:%02d %02d:%02d:%02d", t.getYear(), t.getMonthValue(), t.getDayOfMonth(), t.getHour(), t.getMinute(), t.getSecond());
        byte[] th = new byte[thumbLen];
        for (int i = 0; i < thumbLen; i++) th[i] = (byte) r8(TJ + i);
        Tiff x = new Tiff();
        // layout: header(8) IFD0 ExifIFD IFD1 data
        int nI0 = 6, nEx = 4, nI1 = thumbLen > 0 ? 3 : 0;
        int i0 = 8, ex = i0 + 2 + 12 * nI0 + 4, i1 = ex + 2 + 12 * nEx + 4, data = i1 + (nI1 > 0 ? 2 + 12 * nI1 + 4 : 0);
        java.io.ByteArrayOutputStream d = new java.io.ByteArrayOutputStream();
        int oMake = data + d.size(); d.write((make + "\0").getBytes("ISO-8859-1"));
        int oModel = data + d.size(); d.write((model + "\0").getBytes("ISO-8859-1"));
        int oDt = data + d.size(); d.write((dt + "\0").getBytes("ISO-8859-1"));
        if ((d.size() & 1) == 1) d.write(0);
        int oDt2 = data + d.size(); d.write((dt + "\0").getBytes("ISO-8859-1"));
        if ((d.size() & 1) == 1) d.write(0);
        int oTh = data + d.size(); d.write(th);
        x.b.write(new byte[]{'M', 'M', 0, 42}); x.u32(i0);
        x.u16(nI0);
        x.ent(0x010F, 2, make.length() + 1, oMake); x.ent(0x0110, 2, model.length() + 1, oModel);
        x.ent(0x0112, 3, 1, 1 << 16); x.ent(0x0132, 2, 20, oDt); x.ent(0x0213, 3, 1, 2 << 16); x.ent(0x8769, 4, 1, ex);
        x.u32(nI1 > 0 ? i1 : 0);
        x.u16(nEx);
        x.ent(0x9000, 7, 4, ver.charAt(0) << 24 | ver.charAt(1) << 16 | ver.charAt(2) << 8 | ver.charAt(3));
        x.ent(0x9003, 2, 20, oDt2); x.ent(0xA002, 4, 1, KxDevelop.outW); x.ent(0xA003, 4, 1, KxDevelop.outH);
        x.u32(0);
        if (nI1 > 0) { x.u16(nI1); x.ent(0x0103, 3, 1, 6 << 16); x.ent(0x0201, 4, 1, oTh); x.ent(0x0202, 4, 1, thumbLen); x.u32(0); }
        x.b.write(d.toByteArray());
        byte[] tf = x.b.toByteArray();
        int app1 = 2 + 6 + tf.length;
        if (app1 > 0xFFFF) throw new IllegalStateException("APP1 too big");
        int a = FILE;
        w8(a++, 0xFF); w8(a++, 0xD8); w8(a++, 0xFF); w8(a++, 0xE1); w8(a++, app1 >> 8); w8(a++, app1);
        for (char c : "Exif\0\0".toCharArray()) w8(a++, c);
        for (byte b : tf) w8(a++, b & 0xFF);
        int skip = (r8(mainAddr) == 0xFF && r8(mainAddr + 1) == 0xD8) ? 2 : 0;   // KxJpeg's stream starts with its own SOI
        if (skip == 0) System.out.println("STORE: codec output has no SOI (scan-only mode): the file needs the JPEG headers too, not built here");
        for (int i = skip; i < mainLen; i++) w8(a++, r8(mainAddr + i));
        fileLen = a - FILE;
        byte[] f = new byte[fileLen];
        for (int i = 0; i < fileLen; i++) f[i] = (byte) r8(FILE + i);
        java.nio.file.Files.write(new java.io.File(KxBoot.OUT, "store_IMGP0001.JPG").toPath(), f);
        System.out.printf("STORE: file assembled at %08X: %d bytes (APP1 %d bytes: Make \"%s\", Model \"%s\", %s, thumbnail %d bytes) + main stream %d bytes%n",
                FILE, fileLen, app1 + 2, make, model, dt, thumbLen, mainLen);
    }
    static class Tiff {
        final java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        void u16(int v) { b.write(v >> 8); b.write(v); }
        void u32(int v) { u16(v >>> 16); u16(v & 0xFFFF); }
        void ent(int tag, int type, int n, int val) { u16(tag); u16(type); u32(n); u32(val); }
    }
}
