import java.awt.image.Raster;
import java.io.*;
import java.util.*;

/**
 * Read-only view of the simulated SD card (the -DsdImage FAT32 file) for scenarios and the release sequencer
 * (agent "shoot", 2026-11-06): list DCIM, read a file, and measure a JPEG's colour.
 *
 * The image is opened separately, read-only; KxSd writes go through its own RandomAccessFile on the same file,
 * so every read here sees what the firmware has written so far. Supports MBR partition 1 (or a bare volume),
 * FAT32, 8.3 names (long-name entries are skipped). Paths are case-insensitive, e.g. /DCIM/100_0101/IMGP0001.JPG.
 *
 * Also a command-line tool:  java KxCard card.img ls | get PATH OUT | chroma PATH
 */
public class KxCard implements Closeable {
    /** A directory entry. */
    public static class Entry {
        public final String name, path; public final boolean dir; public final int cluster; public final long size;
        Entry(String name, String path, boolean dir, int cluster, long size) { this.name = name; this.path = path; this.dir = dir; this.cluster = cluster; this.size = size; }
        public String toString() { return path + (dir ? "/" : " " + size); }
    }

    final RandomAccessFile f;
    long p0, fat0, data; int bps, spc, cs, root;

    public KxCard(String path) throws IOException {
        f = new RandomAccessFile(path, "r");
        byte[] mbr = rd(0, 512);
        boolean bare = (mbr[0] & 0xFF) == 0xEB || (mbr[0] & 0xFF) == 0xE9;   // a boot sector, not an MBR
        p0 = bare ? 0 : u32(mbr, 0x1C6) * 512L;
        byte[] b = rd(p0, 512);
        bps = u16(b, 11); spc = b[13] & 0xFF; int rsv = u16(b, 14), nf = b[16] & 0xFF;
        long fsz = u32(b, 36); root = (int) u32(b, 44);
        if (bps == 0 || spc == 0 || fsz == 0) throw new IOException("not a FAT32 volume: " + path);
        fat0 = p0 + (long) rsv * bps; data = fat0 + nf * fsz * bps; cs = spc * bps;
    }

    /** Opens the card of this run (-DsdImage), or null if there is none. */
    static KxCard open() {
        String p = System.getProperty("sdImage");
        if (p == null || p.isEmpty() || !new File(p).exists()) return null;
        try { return new KxCard(p); } catch (IOException e) { return null; }
    }

    public void close() throws IOException { f.close(); }

    byte[] rd(long off, int n) throws IOException { byte[] b = new byte[n]; f.seek(off); f.readFully(b); return b; }
    static int u16(byte[] b, int o) { return (b[o] & 0xFF) | (b[o + 1] & 0xFF) << 8; }
    static long u32(byte[] b, int o) { return (u16(b, o) | (long) u16(b, o + 2) << 16) & 0xFFFFFFFFL; }
    int next(int c) throws IOException { return (int) (u32(rd(fat0 + 4L * c, 4), 0) & 0x0FFFFFFF); }
    long co(int c) { return data + (long) (c - 2) * cs; }

    List<Integer> chain(int c) throws IOException {
        List<Integer> r = new ArrayList<>();
        while (c >= 2 && c < 0x0FFFFFF8 && r.size() < 1 << 20) { r.add(c); c = next(c); }
        return r;
    }

    /** Entries of a directory (cluster), without '.', '..', deleted and long-name entries. */
    public List<Entry> list(int dirCluster, String dirPath) throws IOException {
        List<Entry> out = new ArrayList<>();
        for (int cl : chain(dirCluster)) {
            byte[] blk = rd(co(cl), cs);
            for (int i = 0; i < cs; i += 32) {
                int c0 = blk[i] & 0xFF, attr = blk[i + 11] & 0xFF;
                if (c0 == 0) return out;
                if (c0 == 0xE5 || attr == 0x0F || c0 == '.' || (attr & 0x08) != 0) continue;
                String base = new String(blk, i, 8, "ISO-8859-1").trim(), ext = new String(blk, i + 8, 3, "ISO-8859-1").trim();
                String nm = ext.isEmpty() ? base : base + "." + ext;
                int clu = u16(blk, i + 20) << 16 | u16(blk, i + 26);
                out.add(new Entry(nm, dirPath + "/" + nm, (attr & 0x10) != 0, clu, u32(blk, i + 28)));
            }
        }
        return out;
    }

    /** The entry at PATH, or null. */
    public Entry find(String path) throws IOException {
        int c = root; String at = ""; Entry e = null;
        for (String part : path.split("/")) {
            if (part.isEmpty()) continue;
            if (e != null && !e.dir) return null;
            e = null;
            for (Entry x : list(c, at)) if (x.name.equalsIgnoreCase(part)) { e = x; break; }
            if (e == null) return null;
            c = e.cluster; at = e.path;
        }
        return e;
    }

    /** Image files in the DCIM sub-folders (any extension except folders), sorted by path. */
    public List<Entry> images() throws IOException {
        List<Entry> out = new ArrayList<>();
        Entry dcim = find("/DCIM");
        if (dcim == null || !dcim.dir) return out;
        for (Entry d : list(dcim.cluster, "/DCIM")) if (d.dir) for (Entry x : list(d.cluster, d.path)) if (!x.dir) out.add(x);
        out.sort(Comparator.comparing(x -> x.path));
        return out;
    }

    public byte[] read(Entry e) throws IOException {
        if (e.size > Integer.MAX_VALUE) throw new IOException("too large");
        byte[] out = new byte[(int) e.size];
        int pos = 0;
        for (int c : chain(e.cluster)) {
            if (pos >= out.length) break;
            int n = Math.min(cs, out.length - pos);
            f.seek(co(c)); f.readFully(out, pos, n); pos += n;
        }
        if (pos < out.length) throw new IOException(e.path + ": cluster chain shorter than the size (" + pos + " of " + out.length + ")");
        return out;
    }

    // ---- JPEG colour -------------------------------------------------------------------------------
    /**
     * Colour statistics of a JPEG: {width, height, mean Y, mean |Cb-128|, mean |Cr-128|, mean chroma}, from the
     * decoded YCbCr components (ImageIO readRaster: no colour conversion), sub-sampled 1:8 in both directions.
     * Mean chroma = mean of sqrt((Cb-128)^2 + (Cr-128)^2) over the sampled pixels: about 0 for a grey picture.
     */
    static double[] chroma(byte[] jpeg) throws IOException {
        javax.imageio.ImageReader r = javax.imageio.ImageIO.getImageReadersByFormatName("jpeg").next();
        try (javax.imageio.stream.ImageInputStream in = javax.imageio.ImageIO.createImageInputStream(new ByteArrayInputStream(jpeg))) {
            r.setInput(in);
            javax.imageio.ImageReadParam p = r.getDefaultReadParam();
            p.setSourceSubsampling(8, 8, 0, 0);
            Raster ras = r.readRaster(0, p);
            int w = ras.getWidth(), h = ras.getHeight(), nb = ras.getNumBands();
            double sy = 0, scb = 0, scr = 0, sc = 0; long n = 0;
            int[] px = new int[nb];
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
                ras.getPixel(x, y, px);
                double cb = nb >= 3 ? px[1] - 128 : 0, cr = nb >= 3 ? px[2] - 128 : 0;
                sy += px[0]; scb += Math.abs(cb); scr += Math.abs(cr); sc += Math.sqrt(cb * cb + cr * cr); n++;
            }
            return new double[]{r.getWidth(0), r.getHeight(0), sy / n, scb / n, scr / n, sc / n};
        } finally { r.dispose(); }
    }

    public static void main(String[] a) throws Exception {
        try (KxCard c = new KxCard(a[0])) {
            String cmd = a.length > 1 ? a[1] : "ls";
            if (cmd.equals("ls")) { for (Entry e : c.images()) System.out.println(e); return; }
            Entry e = c.find(a[2]);
            if (e == null) { System.out.println("not found: " + a[2]); System.exit(1); }
            byte[] b = c.read(e);
            if (cmd.equals("get")) { java.nio.file.Files.write(new File(a[3]).toPath(), b); System.out.println(e); }
            else if (cmd.equals("chroma")) { double[] s = chroma(b); System.out.printf("%s %.0fx%.0f meanY %.1f |Cb| %.2f |Cr| %.2f chroma %.2f%n", e, s[0], s[1], s[2], s[3], s[4], s[5]); }
        }
    }
}
