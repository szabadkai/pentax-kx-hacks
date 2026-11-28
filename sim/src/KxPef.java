import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * K-x raw loader: Pentax PEF or DNG (TIFF, either byte order for DNG). Used by KxSensor (real captures,
 * -DsensorRaw=FILE) and KxDevelop (-DdevRaw=FILE).
 *
 * PEF: IFD0 carries the raw strip: 4352 x 2868, 12 bit, compression 65535 = Pentax Huffman-DPCM
 * (the scheme dcraw calls pentax_load_raw). The Huffman table comes from makernote tag 0x220:
 *   u16 depth-code (bits = (code + 12) & 15), 12 bytes skipped, bits x u16 left-aligned 12-bit codes,
 *   bits x u8 code lengths. Each code k is the number of difference bits; the difference uses the
 *   JPEG sign convention. Prediction: per row parity and column parity, as in lossless JPEG with a
 *   2x2 Bayer-aware predictor (vertical for columns 0/1, horizontal otherwise).
 * Uncompressed PEFs (compression 1, 16-bit big-endian samples) are read directly.
 * The K-x CFA is BGGR from the top-left of the PEF raw area (dcraw filters 0x16161616) [L, from dcraw].
 *
 * DNG (dng agent, 2026-11-06): IFD0 is the thumbnail; the raw is the IFD (IFD0, its SubIFDs 0x14A, or the
 * IFD chain) with NewSubfileType 0 and Photometric 32803 (CFA). Compression 7 (lossless JPEG, KxLj92) or 1
 * (8/16-bit, or bit-packed MSB first), strips or tiles, LinearizationTable, ActiveArea crop. The CFA pattern
 * (0x828E, 2x2) is normalised to BGGR by dropping a first row and/or column if needed, so callers always see
 * BGGR from (0,0). BlackLevel 0xC61A with BlackLevelRepeatDim 0xC619 -> blackCfa[] (per CFA position);
 * WhiteLevel 0xC61D -> white; DefaultCropOrigin/Size -> cropX/Y/W/H (in the normalised raster);
 * AsShotNeutral 0xC628 -> wb[] in the PEF makernote scale (8192 / neutral), else makernote 0x201 from the
 * Pentax DNGPrivateData. The K-x in-camera DNG (fw 1.03): 4352 x 2868 BGGR, LJ92 2 components x 2176,
 * predictor 1, one strip, black 1/9/9/0 (already near zero, unlike the PEF's 48), white 4094, crop (10,10)
 * 4288 x 2848.
 */
public class KxPef {
    public int width, height, bps, compression;
    public short[] raw;              // width*height, 12-bit samples (DNG: up to 16 bit)
    public int black = 0;            // PEF: makernote 0x200 (first value); DNG: mean of blackCfa
    public final int[] blackCfa = new int[4];   // per CFA position (y & 1) * 2 + (x & 1); PEF: all = black
    public final int[] wb = new int[4];   // makernote 0x201 (R, G, G, B multipliers); DNG: 8192 / AsShotNeutral
    public int white = 4095;
    public boolean dng;
    public int cropX = -1, cropY = -1, cropW, cropH;   // DNG DefaultCrop (normalised raster); -1 = not given
    public String info = "";

    final byte[] f;
    boolean le;                      // little-endian TIFF (DNG only)

    int u8(int o) { return f[o] & 0xFF; }
    int u16(int o) { return le ? (f[o] & 0xFF) | (f[o + 1] & 0xFF) << 8 : (f[o] & 0xFF) << 8 | (f[o + 1] & 0xFF); }
    int u32(int o) { return le ? u16(o) | u16(o + 2) << 16 : u16(o) << 16 | u16(o + 2); }

    public KxPef(String path) throws IOException {
        f = Files.readAllBytes(Paths.get(path));
        if (f[0] == 'I' && f[1] == 'I') le = true;
        else if (f[0] != 'M' || f[1] != 'M') throw new IOException("not a TIFF: " + path);
        int ifd = u32(4);
        if (isDng(ifd)) { loadDng(ifd); return; }
        if (le) throw new IOException("not a big-endian PEF: " + path);
        int w = 0, h = 0, b = 16, comp = 1, strip = 0, stripLen = 0, exif = 0;
        int n = u16(ifd);
        for (int i = 0; i < n; i++) {
            int e = ifd + 2 + 12 * i, tag = u16(e), typ = u16(e + 2);
            int val = typ == 3 ? u16(e + 8) : u32(e + 8);
            switch (tag) {
                case 0x100: w = val; break;
                case 0x101: h = val; break;
                case 0x102: b = val; break;
                case 0x103: comp = val; break;
                case 0x111: strip = val; break;
                case 0x117: stripLen = val; break;
                case 0x8769: exif = val; break;
            }
        }
        width = w; height = h; bps = b; compression = comp;
        int meta = -1;
        if (exif != 0) {
            int ne = u16(exif);
            for (int i = 0; i < ne; i++) {
                int e = exif + 2 + 12 * i;
                if (u16(e) != 0x927C) continue;
                int mn = u32(e + 8);                 // "AOC\0" "MM" count entries; offsets are file-absolute
                meta = makernote(mn + 8, u16(mn + 6), 0);
            }
        }
        java.util.Arrays.fill(blackCfa, black);
        raw = new short[w * h];
        if (comp == 1) {
            for (int i = 0; i < w * h; i++) raw[i] = (short) u16(strip + 2 * i);
        } else if (comp == 65535) {
            if (meta < 0) throw new IOException("PEF: no Huffman table (makernote 0x220)");
            decodePentax(meta, strip);
        } else throw new IOException("PEF: unsupported compression " + comp);
        info = "PEF";
    }

    /** Pentax makernote entries at e0 (n of them); value offsets are relative to rel. Returns the 0x220 offset or -1. */
    int makernote(int e0, int n, int rel) {
        int meta = -1;
        for (int k = 0; k < n; k++) {
            int me = e0 + 12 * k, tag = u16(me), typ = u16(me + 2), c = u32(me + 4);
            int vo = (typ == 3 && c <= 2) || (typ == 7 && c <= 4) ? me + 8 : rel + u32(me + 8);
            if (vo < 0 || vo >= f.length) continue;
            if (tag == 0x220 && typ == 7) meta = vo;
            if (tag == 0x200 && typ == 3) black = u16(vo);
            if (tag == 0x201 && typ == 3 && c == 4) for (int q = 0; q < 4; q++) wb[q] = u16(vo + 2 * q);
        }
        return meta;
    }

    long bitbuf; int vbits, pos;
    int peek(int n) {
        while (vbits < n) { int c = pos < f.length ? f[pos++] & 0xFF : 0; bitbuf = bitbuf << 8 | c; vbits += 8; }
        return (int) (bitbuf >>> (vbits - n)) & ((1 << n) - 1);
    }
    int bits(int n) { if (n == 0) return 0; int v = peek(n); vbits -= n; return v; }

    void decodePentax(int meta, int data) {
        int dep = (u16(meta) + 12) & 15;
        int[] code = new int[dep], len = new int[dep];
        for (int c = 0; c < dep; c++) code[c] = u16(meta + 14 + 2 * c);
        for (int c = 0; c < dep; c++) len[c] = f[meta + 14 + 2 * dep + c] & 0xFF;
        int[] huff = new int[4097];                 // 12-bit peek -> len << 8 | category
        for (int c = 0; c < dep; c++)
            for (int i = code[c]; i <= ((code[c] + (4096 >> len[c]) - 1) & 4095); )
                huff[++i] = len[c] << 8 | c;
        pos = data; vbits = 0; bitbuf = 0;
        int[][] vpred = new int[2][2]; int[] hpred = new int[2];
        int max = (1 << bps) - 1;
        for (int row = 0; row < height; row++)
            for (int col = 0; col < width; col++) {
                int p = peek(12), h = huff[p + 1];
                vbits -= h >> 8;
                int k = h & 0xFF;
                int diff = bits(k);
                if (k > 0 && (diff & (1 << (k - 1))) == 0) diff -= (1 << k) - 1;
                if (col < 2) hpred[col] = vpred[row & 1][col] += diff;
                else hpred[col & 1] += diff;
                int v = hpred[col & 1];
                raw[row * width + col] = (short) (v < 0 ? 0 : v > max ? max : v);
            }
    }

    // ------------------------------------------------------------------------------------------------ DNG
    /** One TIFF directory entry. */
    final class Tag {
        final int tag, type, count, off;            // off = file offset of the value(s)
        Tag(int e) {
            tag = u16(e); type = u16(e + 2); count = u32(e + 4);
            int sz = type == 3 || type == 8 ? 2 : type == 4 || type == 9 || type == 11 || type == 13 ? 4 : type == 5 || type == 10 || type == 12 ? 8 : 1;
            off = (long) sz * count <= 4 ? e + 8 : u32(e + 8);
        }
        double get(int i) {
            switch (type) {
                case 3: return u16(off + 2 * i);
                case 8: return (short) u16(off + 2 * i);
                case 4: case 13: return u32(off + 4 * i) & 0xFFFFFFFFL;
                case 9: return u32(off + 4 * i);
                case 5: { long a = u32(off + 8 * i) & 0xFFFFFFFFL, b = u32(off + 8 * i + 4) & 0xFFFFFFFFL; return b == 0 ? 0 : a / (double) b; }
                case 10: { int a = u32(off + 8 * i), b = u32(off + 8 * i + 4); return b == 0 ? 0 : a / (double) b; }
                case 11: return Float.intBitsToFloat(u32(off + 4 * i));
                case 12: return Double.longBitsToDouble((u32(off + 8 * i) & 0xFFFFFFFFL) << 32 | (u32(off + 8 * i + 4) & 0xFFFFFFFFL));
                default: return u8(off + i);
            }
        }
        int i(int k) { return (int) Math.round(get(k)); }
    }
    java.util.Map<Integer, Tag> dir(int ifd) {
        java.util.Map<Integer, Tag> m = new java.util.HashMap<>();
        int n = u16(ifd);
        for (int i = 0; i < n; i++) { Tag t = new Tag(ifd + 2 + 12 * i); m.put(t.tag, t); }
        return m;
    }
    int next(int ifd) { return u32(ifd + 2 + 12 * u16(ifd)); }

    boolean isDng(int ifd0) {
        java.util.Map<Integer, Tag> d = dir(ifd0);
        return d.containsKey(0xC612) || d.containsKey(0x14A) || le;
    }

    /** All IFDs reachable from IFD0: the chain and SubIFDs (depth-first). */
    void collect(int ifd, java.util.List<Integer> out, int depth) {
        for (int guard = 0; ifd > 0 && ifd + 2 < f.length && guard < 16 && !out.contains(ifd); guard++) {
            out.add(ifd);
            Tag s = dir(ifd).get(0x14A);
            if (s != null && depth < 4) for (int k = 0; k < s.count; k++) collect((int) (long) s.get(k), out, depth + 1);
            ifd = next(ifd);
        }
    }

    void loadDng(int ifd0) throws IOException {
        dng = true;
        java.util.Map<Integer, Tag> d0 = dir(ifd0), r = null;
        java.util.List<Integer> ifds = new java.util.ArrayList<>();
        collect(ifd0, ifds, 0);
        for (int ifd : ifds) {
            java.util.Map<Integer, Tag> d = dir(ifd);
            Tag nst = d.get(0xFE), ph = d.get(0x106);
            if ((nst == null || nst.i(0) == 0) && ph != null && ph.i(0) == 32803) { r = d; break; }
        }
        if (r == null) {
            for (int ifd : ifds) { java.util.Map<Integer, Tag> d = dir(ifd); Tag ph = d.get(0x106); if (ph != null && ph.i(0) == 34892) throw new IOException("DNG: LinearRaw (demosaiced) DNG is not supported"); }
            throw new IOException("DNG: no CFA raw IFD (NewSubfileType 0, Photometric 32803)");
        }
        int w = r.get(0x100).i(0), h = r.get(0x101).i(0);
        bps = r.containsKey(0x102) ? r.get(0x102).i(0) : 1;
        compression = r.containsKey(0x103) ? r.get(0x103).i(0) : 1;
        if (r.containsKey(0x115) && r.get(0x115).i(0) != 1) throw new IOException("DNG: SamplesPerPixel " + r.get(0x115).i(0));
        short[] full = new short[w * h];
        // ---- strips or tiles ----
        Tag offs, lens; int tw, th;
        if (r.containsKey(0x144)) { offs = r.get(0x144); lens = r.get(0x145); tw = r.get(0x142).i(0); th = r.get(0x143).i(0); }
        else { offs = r.get(0x111); lens = r.get(0x117); tw = w; th = r.containsKey(0x116) ? (int) Math.min(h, (long) r.get(0x116).get(0)) : h; }
        if (offs == null) throw new IOException("DNG: no strip/tile offsets");
        int across = (w + tw - 1) / tw;
        int lj = 0;
        for (int t = 0; t < offs.count; t++) {
            final int ox = (t % across) * tw, oy = (t / across) * th, o = (int) (long) offs.get(t);
            int len = lens != null ? (int) (long) lens.get(t) : f.length - o;
            final int fw = tw, fwidth = w, fheight = h;
            if (compression == 7) {
                KxLj92 j = new KxLj92(f, o, len);
                long got = j.decode((i, v) -> {
                    int y = oy + (int) (i / fw), x = ox + (int) (i % fw);
                    if (x < fwidth && y < fheight) full[y * fwidth + x] = (short) v;
                });
                if (t == 0) info = String.format("LJ92 %d-bit %d comp x %d x %d, predictor %d, pt %d, restart %d, %d %s %dx%d",
                        j.precision, j.comps, j.width, j.height, j.predictor, j.pointTransform, j.restart, offs.count, r.containsKey(0x144) ? "tiles" : "strips", tw, th);
                if (got < (long) tw * Math.min(th, h - oy) && got < (long) Math.min(tw, w - ox) * Math.min(th, h - oy)) throw new IOException("DNG: tile " + t + " short (" + got + " samples)");
                lj++;
            } else if (compression == 1) {
                int rows = Math.min(th, h - oy), cols = Math.min(tw, w - ox);
                if (bps == 16 || bps == 8) {
                    int bpp = bps / 8;
                    for (int y = 0; y < rows; y++) for (int x = 0; x < cols; x++) {
                        int a = o + (y * tw + x) * bpp;
                        full[(oy + y) * w + ox + x] = (short) (bpp == 2 ? u16(a) : u8(a));
                    }
                } else {          // bit-packed, MSB first, rows padded to bytes
                    int rowBytes = (tw * bps + 7) / 8;
                    for (int y = 0; y < rows; y++) {
                        long bb = 0; int nb = 0, p = o + y * rowBytes;
                        for (int x = 0; x < cols; x++) {
                            while (nb < bps) { bb = bb << 8 | u8(p++); nb += 8; }
                            full[(oy + y) * w + ox + x] = (short) ((bb >>> (nb - bps)) & ((1 << bps) - 1)); nb -= bps;
                        }
                    }
                }
                info = "uncompressed " + bps + "-bit";
            } else throw new IOException("DNG: unsupported compression " + compression);
        }
        // ---- linearisation ----
        Tag lin = r.get(0xC618);
        if (lin != null) { int[] lt = new int[lin.count]; for (int i = 0; i < lt.length; i++) lt[i] = lin.i(i);
            for (int i = 0; i < full.length; i++) full[i] = (short) lt[Math.min(lt.length - 1, full[i] & 0xFFFF)]; }
        // ---- active area, then CFA phase -> BGGR ----
        int ax = 0, ay = 0, aw = w, ah = h;
        Tag aa = r.get(0xC68D);
        if (aa != null && aa.count >= 4) { ay = aa.i(0); ax = aa.i(1); ah = aa.i(2) - ay; aw = aa.i(3) - ax; }
        int[] pat = {2, 1, 1, 0};                    // BGGR (0 = R, 1 = G, 2 = B)
        Tag pd = r.get(0x828D), pt = r.get(0x828E);
        if (pt != null) {
            if (pd != null && (pd.i(0) != 2 || pd.i(1) != 2)) throw new IOException("DNG: CFA repeat " + pd.i(0) + "x" + pd.i(1) + " (only 2x2)");
            for (int i = 0; i < 4; i++) pat[i] = pt.i(i);
        }
        int dx = -1, dy = -1;
        for (int sy = 0; sy < 2 && dx < 0; sy++) for (int sx = 0; sx < 2; sx++)
            if (pat[sy * 2 + sx] == 2 && pat[(sy ^ 1) * 2 + (sx ^ 1)] == 0 && pat[sy * 2 + (sx ^ 1)] == 1 && pat[(sy ^ 1) * 2 + sx] == 1) { dx = sx; dy = sy; break; }
        if (dx < 0) throw new IOException("DNG: CFA pattern " + java.util.Arrays.toString(pat) + " is not a Bayer RGGB variant");
        width = (aw - dx) & ~1; height = (ah - dy) & ~1;
        raw = new short[width * height];
        for (int y = 0; y < height; y++) System.arraycopy(full, (ay + dy + y) * w + ax + dx, raw, y * width, width);
        // ---- black / white (per CFA position of the normalised raster) ----
        Tag bl = r.get(0xC61A), bd = r.get(0xC619);
        int bry = bd != null ? bd.i(0) : 1, brx = bd != null ? bd.i(1) : 1;
        double sum = 0;
        for (int p = 0; p < 4; p++) {
            int y = (p >> 1) + dy, x = (p & 1) + dx, k = (y % bry) * brx + (x % brx);
            blackCfa[p] = bl == null ? 0 : bl.i(Math.min(bl.count - 1, k));
            sum += blackCfa[p];
        }
        black = (int) Math.round(sum / 4);
        if (r.containsKey(0xC61B) || r.containsKey(0xC61C)) info += ", BlackLevelDeltaH/V IGNORED";
        white = r.containsKey(0xC61D) ? r.get(0xC61D).i(0) : (1 << bps) - 1;
        Tag co = r.get(0xC61F), cs = r.get(0xC620);
        if (co != null && cs != null) { cropX = co.i(0) - dx; cropY = co.i(1) - dy; cropW = cs.i(0); cropH = cs.i(1); }
        // ---- white balance: AsShotNeutral, else the Pentax makernote in DNGPrivateData ----
        Tag pv = d0.get(0xC634);
        if (pv != null && pv.count > 12 && new String(f, pv.off, 8, java.nio.charset.StandardCharsets.ISO_8859_1).equals("PENTAX \0")) {
            boolean sle = le; le = f[pv.off + 8] == 'I';   // "PENTAX \0" "MM" count entries; offsets relative to "PENTAX"
            int bk = black; makernote(pv.off + 12, u16(pv.off + 10), pv.off); black = bk;
            le = sle;
        }
        Tag an = d0.get(0xC628);
        if (an != null && an.count >= 3) {
            int[] c = {0, 1, 1, 2};
            for (int q = 0; q < 4; q++) { double v = an.get(c[q]); if (v > 0) wb[q] = (int) Math.round(8192 / v); }
        }
        info += String.format(", CFA %s shift (%d,%d), active %d,%d %dx%d", "" + "RGB".charAt(pat[0]) + "RGB".charAt(pat[1]) + "RGB".charAt(pat[2]) + "RGB".charAt(pat[3]), dx, dy, ax, ay, aw, ah);
    }

    /** Sample at (x, y), clamped to the raw area. */
    public int at(int x, int y) {
        if (x < 0) x = 0; if (y < 0) y = 0;
        if (x >= width) x = width - 1; if (y >= height) y = height - 1;
        return raw[y * width + x] & 0xFFFF;
    }

    /**
     * Quick check: java KxPef FILE [out.png]: prints the format and, with out.png, writes a half-size demosaiced
     * preview (BGGR, per-position black, WB). For a DNG with an embedded full-size JPEG preview it also writes
     * out_ref.png (that preview, half size) and prints the best-matching offset and correlation of luma.
     */
    public static void main(String[] a) throws Exception {
        long t0 = System.currentTimeMillis();
        KxPef p = new KxPef(a[0]);
        System.out.printf("%s %dx%d %d bit comp=%d black=%d %s white=%d wb=%d/%d/%d/%d crop=%d,%d %dx%d decoded in %d ms%n  %s%n",
                p.dng ? "DNG" : "PEF", p.width, p.height, p.bps, p.compression, p.black, java.util.Arrays.toString(p.blackCfa), p.white,
                p.wb[0], p.wb[1], p.wb[2], p.wb[3], p.cropX, p.cropY, p.cropW, p.cropH, System.currentTimeMillis() - t0, p.info);
        if (a.length < 2) return;
        int W = p.width / 2, H = p.height / 2;
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(W, H, java.awt.image.BufferedImage.TYPE_INT_RGB);
        double[] lum = new double[W * H];
        int[] k = p.blackCfa;
        double scale = Math.max(1, p.white - p.black);
        for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) {
            // BGGR: (0,0)=B (1,0)=G (0,1)=G (1,1)=R
            double B = p.at(2 * x, 2 * y) - k[0], G = (p.at(2 * x + 1, 2 * y) - k[1] + p.at(2 * x, 2 * y + 1) - k[2]) / 2.0, R = p.at(2 * x + 1, 2 * y + 1) - k[3];
            if (p.wb[1] > 0) { R *= p.wb[0] / (double) p.wb[1]; B *= p.wb[3] / (double) p.wb[1]; }
            int r = g(R, scale), gg = g(G, scale), b = g(B, scale);
            img.setRGB(x, y, r << 16 | gg << 8 | b);
            lum[y * W + x] = 0.299 * r + 0.587 * gg + 0.114 * b;
        }
        javax.imageio.ImageIO.write(img, "png", new java.io.File(a[1]));
        System.out.println("wrote " + a[1]);
        if (p.dng) p.comparePreview(a[1].replaceAll("\\.png$", "") + "_ref.png", lum, W, H);
    }
    static int g(double v, double scale) { v = Math.max(0, v) / scale; v = Math.pow(Math.min(1, v), 1 / 2.2) * 255; return (int) v; }

    /** Finds the largest JPEG preview IFD (compression 7, not CFA), decodes it and locates it in the raw. */
    void comparePreview(String out, double[] lum, int W, int H) throws IOException {
        java.util.List<Integer> ifds = new java.util.ArrayList<>();
        collect(u32(4), ifds, 0);
        java.awt.image.BufferedImage best = null;
        for (int ifd : ifds) {
            java.util.Map<Integer, Tag> d = dir(ifd);
            Tag ph = d.get(0x106), c = d.get(0x103), so = d.get(0x111), sl = d.get(0x117);
            if (ph == null || ph.i(0) == 32803 || c == null || (c.i(0) != 7 && c.i(0) != 6) || so == null || sl == null || so.count != 1) continue;
            java.awt.image.BufferedImage im = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(f, so.i(0), sl.i(0)));
            if (im != null && (best == null || im.getWidth() > best.getWidth())) best = im;
        }
        if (best == null) { System.out.println("no decodable JPEG preview in the DNG"); return; }
        int pw = best.getWidth() / 2, ph = best.getHeight() / 2;
        java.awt.image.BufferedImage half = new java.awt.image.BufferedImage(pw, ph, java.awt.image.BufferedImage.TYPE_INT_RGB);
        double[] ref = new double[pw * ph];
        for (int y = 0; y < ph; y++) for (int x = 0; x < pw; x++) {
            int r = 0, g = 0, b = 0;
            for (int q = 0; q < 4; q++) { int v = best.getRGB(2 * x + (q & 1), 2 * y + (q >> 1)); r += v >> 16 & 255; g += v >> 8 & 255; b += v & 255; }
            half.setRGB(x, y, (r / 4) << 16 | (g / 4) << 8 | (b / 4));
            ref[y * pw + x] = (0.299 * r + 0.587 * g + 0.114 * b) / 4;
        }
        javax.imageio.ImageIO.write(half, "png", new java.io.File(out));
        System.out.printf("preview %dx%d -> %s%n", best.getWidth(), best.getHeight(), out);
        // correlation of luma over (dx, dy) offsets of the preview inside the raw (half-size units), and upside down
        double bc = -2; int bx = 0, by = 0; boolean bflip = false;
        for (int flip = 0; flip < 2; flip++)
            for (int oy = 0; oy <= H - ph; oy++) for (int ox = 0; ox <= W - pw; ox++) {
                double sa = 0, sb = 0, saa = 0, sbb = 0, sab = 0; int n = 0;
                for (int y = 0; y < ph; y += 4) for (int x = 0; x < pw; x += 4) {
                    int yy = flip == 1 ? ph - 1 - y : y, xx = flip == 1 ? pw - 1 - x : x;
                    double u = lum[(oy + yy) * W + ox + xx], v = ref[y * pw + x];
                    sa += u; sb += v; saa += u * u; sbb += v * v; sab += u * v; n++;
                }
                double cov = sab / n - sa / n * sb / n, cc = cov / Math.sqrt((saa / n - sa * sa / n / n) * (sbb / n - sb * sb / n / n) + 1e-9);
                if (cc > bc) { bc = cc; bx = ox; by = oy; bflip = flip == 1; }
            }
        System.out.printf("preview match: luma correlation %.4f at raw offset (%d,%d) full-size px%s (DefaultCrop %d,%d)%n",
                bc, 2 * bx, 2 * by, bflip ? ", ROTATED 180" : "", cropX, cropY);
    }
}
