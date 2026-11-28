import java.io.IOException;

/**
 * Lossless JPEG (ITU T.81 process 14, "LJ92", SOF3) decoder for DNG raw tiles/strips (dng agent, 2026-11-06).
 *
 * Handles: 1..4 components (interleaved, one sample per component per "pixel"), any precision 2..16,
 * predictors 1..7, point transform, several DHT tables, DRI restart intervals (RSTn markers), byte stuffing.
 * The decoded samples are emitted in raster order (frame rows of X*N samples); the caller places them into
 * its tile, so frames shaped X*N = tile width (the usual DNG layout, the K-x DNG is 2176 x 2 comps = 4352)
 * and other shapes (e.g. half height, double width) both work as long as X*N*Y = tile samples.
 * Not handled: hierarchical/arithmetic coding, non-interleaved scans (one SOS per component), sampling factors != 1.
 */
public class KxLj92 {
    public int precision, width, height, comps;   // frame: X (per component), Y, N
    public int predictor, pointTransform, restart;
    final byte[] f; int pos; final int end;
    // Huffman tables 0..3: lookup by 16-bit peek -> (length << 16 | ssss), plus a slow path for long codes
    final int[][] maxcode = new int[4][], valptr = new int[4][], mincode = new int[4][];
    final int[][] vals = new int[4][];
    final short[][] fast = new short[4][];         // 9-bit lookup: len << 8 | ssss, 0 = slow path
    final int[] compTable = new int[4];

    public KxLj92(byte[] file, int off, int len) { f = file; pos = off; end = Math.min(file.length, off + len); }

    int u8() { return f[pos++] & 0xFF; }
    int u16() { int v = (f[pos] & 0xFF) << 8 | (f[pos + 1] & 0xFF); pos += 2; return v; }

    /** Decodes the whole frame; out.put(i, sample) gets the i-th sample in raster order. Returns the sample count. */
    public long decode(Sink out) throws IOException {
        if (u16() != 0xFFD8) throw new IOException("LJ92: no SOI");
        boolean sof = false;
        while (pos < end) {
            int m = u16();
            if ((m & 0xFF00) != 0xFF00) throw new IOException(String.format("LJ92: marker expected at %d, got %04X", pos - 2, m));
            if (m == 0xFFD9) break;
            int len = u16(), next = pos + len - 2;
            switch (m) {
                case 0xFFC3:
                    precision = u8(); height = u16(); width = u16(); comps = u8();
                    if (comps < 1 || comps > 4) throw new IOException("LJ92: " + comps + " components");
                    for (int c = 0; c < comps; c++) { u8(); int hv = u8(); u8(); if (hv != 0x11) throw new IOException("LJ92: sampling " + Integer.toHexString(hv)); }
                    sof = true; break;
                case 0xFFC0: case 0xFFC1: case 0xFFC2: case 0xFFC5: case 0xFFC6: case 0xFFC7:
                case 0xFFC9: case 0xFFCA: case 0xFFCB: case 0xFFCD: case 0xFFCE: case 0xFFCF:
                    throw new IOException(String.format("LJ92: unsupported frame type %04X", m));
                case 0xFFC4:
                    while (pos < next) {
                        int tc = u8(), th = tc & 3;
                        int[] counts = new int[17]; int total = 0;
                        for (int i = 1; i <= 16; i++) { counts[i] = u8(); total += counts[i]; }
                        int[] v = new int[total];
                        for (int i = 0; i < total; i++) v[i] = u8();
                        buildTable(th, counts, v);
                    }
                    break;
                case 0xFFDD: restart = u16(); break;
                case 0xFFDA: {
                    if (!sof) throw new IOException("LJ92: SOS before SOF3");
                    int ns = u8();
                    if (ns != comps) throw new IOException("LJ92: non-interleaved scan (" + ns + " of " + comps + " components)");
                    for (int c = 0; c < ns; c++) { u8(); compTable[c] = u8() >> 4; }
                    predictor = u8(); u8(); pointTransform = u8() & 15;
                    pos = next;
                    return scan(out);
                }
                default: break;   // APPn, COM, DQT etc.: skip
            }
            pos = next;
        }
        throw new IOException("LJ92: no scan");
    }

    public interface Sink { void put(long i, int v); }

    void buildTable(int t, int[] counts, int[] v) {
        maxcode[t] = new int[18]; valptr[t] = new int[17]; mincode[t] = new int[17]; vals[t] = v;
        short[] fl = new short[512];
        int code = 0, k = 0;
        for (int l = 1; l <= 16; l++) {
            valptr[t][l] = k; mincode[t][l] = code;
            for (int i = 0; i < counts[l]; i++, k++, code++)
                if (l <= 9) {
                    int sh = 9 - l;
                    for (int j = code << sh; j < (code + 1) << sh; j++) fl[j] = (short) (l << 8 | v[k]);
                }
            maxcode[t][l] = counts[l] > 0 ? code - 1 : -1;
            code <<= 1;
        }
        maxcode[t][17] = Integer.MAX_VALUE;
        fast[t] = fl;
    }

    // ---- bit reader with byte stuffing; stops at a marker (returns zeros past it) ----
    long buf; int nbits; boolean marker;
    void fill() {
        while (nbits <= 56) {
            int c = 0;
            if (!marker && pos < end) {
                c = f[pos] & 0xFF;
                if (c == 0xFF) {
                    int n = pos + 1 < end ? f[pos + 1] & 0xFF : 0xD9;
                    if (n == 0x00) pos += 2;
                    else { marker = true; c = 0; }
                } else pos++;
            }
            buf = buf << 8 | c; nbits += 8;
        }
    }
    int peek(int n) { if (nbits < n) fill(); return (int) (buf >>> (nbits - n)) & ((1 << n) - 1); }
    void skip(int n) { nbits -= n; }
    int getBits(int n) { if (n == 0) return 0; int v = peek(n); nbits -= n; return v; }

    int huff(int t) {
        int p = peek(16);
        int e = fast[t][p >>> 7];
        if (e != 0) { skip(e >> 8); return e & 0xFF; }
        int[] mx = maxcode[t];
        for (int l = 10; l <= 16; l++) {
            int code = p >>> (16 - l);
            if (code <= mx[l]) { skip(l); return vals[t][valptr[t][l] + code - mincode[t][l]]; }
        }
        skip(16); return 0;                              // corrupt data: no code matches
    }
    int diff(int t) {
        int s = huff(t);
        if (s == 0) return 0;
        if (s == 16) return -32768;                     // T.81 H.1.2.2: no extra bits
        int v = getBits(s);
        if ((v & (1 << (s - 1))) == 0) v -= (1 << s) - 1;
        return v;
    }

    /** Resynchronises at an RSTn marker: drops the remaining bits of the current byte and the marker itself. */
    void restartMarker() {
        nbits = 0; buf = 0; marker = false;
        while (pos + 1 < end && !((f[pos] & 0xFF) == 0xFF && (f[pos + 1] & 0xF8) == 0xD0)) pos++;
        if (pos + 1 < end) pos += 2;
    }

    long scan(Sink out) throws IOException {
        int n = comps, w = width, pt = pointTransform, psv = predictor;
        if (psv < 1 || psv > 7) throw new IOException("LJ92: predictor " + psv);
        for (int c = 0; c < n; c++) if (fast[compTable[c]] == null) throw new IOException("LJ92: missing DHT " + compTable[c]);
        int mask = (1 << precision) - 1;
        int[] prev = new int[w * n], cur = new int[w * n];
        long idx = 0;
        int mcus = 0;
        boolean first = true;                            // first line after start/restart: predictor 1, seed 2^(P-Pt-1)
        int x0 = 0;                                      // column where the current restart interval began
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < w; x++) {
                if (restart > 0 && mcus == restart) { restartMarker(); mcus = 0; first = true; x0 = x; }
                // T.81 H.1.2.1: after a restart the line restarts like the first line of the scan
                boolean lineStart = first && x == x0;
                for (int c = 0; c < n; c++) {
                    int d = diff(compTable[c]), p;
                    int i = x * n + c;
                    if (lineStart) p = 1 << (precision - pt - 1);
                    else if (first) p = cur[i - n];
                    else if (x == 0) p = prev[i];
                    else {
                        int ra = cur[i - n], rb = prev[i], rc = prev[i - n];
                        switch (psv) {
                            case 1: p = ra; break;
                            case 2: p = rb; break;
                            case 3: p = rc; break;
                            case 4: p = ra + rb - rc; break;
                            case 5: p = ra + ((rb - rc) >> 1); break;
                            case 6: p = rb + ((ra - rc) >> 1); break;
                            default: p = (ra + rb) >> 1; break;
                        }
                    }
                    int v = (p + d) & mask;
                    cur[i] = v;
                    out.put(idx++, v << pt);
                }
                mcus++;
            }
            // a restart interval may end mid-line; "first" only covers the line where it began
            first = false; x0 = 0;
            int[] t = prev; prev = cur; cur = t;
        }
        return idx;
    }
}
