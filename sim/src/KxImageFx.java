import com.nikonhacker.emu.memory.DebuggableMemory;

/**
 * Detail stage of the YCC pipeline (agent "fidelity", 2026-11-06): what the colour processor 0x40100000 does to
 * the YCbCr image beyond matrix/LUT/RGB->YCbCr. KxImageProc computes full-resolution Y, Cb, Cr (4:4:4, 8 bit),
 * calls apply(), then writes the planes (4:2:2 chroma averaging as before).
 *
 * Measured against the camera's own JPEGs with ~/pentax-kx-hacks/agents/fidelity/fidelity.sh (notes: kx-fidelity.md).
 *
 * 1. Rounding (-DipRound, default true): KxImageProc rounds instead of truncating in WB, demosaic and matrix
 *    (r9 floored at every stage: a bias of about -1.5 12-bit units before the steep shadow part of the tone LUT).
 *    [M: the hardware's rounding is unknown; measured effect is small]
 * 2. Edge enhancement (-DipSharp, default true). Firmware evidence [C]: the only registers the Sharpness setting
 *    changes are two u16[1024] tables at 0x40105000 and 0x40105800 (written by 0x103C15DE): both zero at
 *    sharpness 0; otherwise a cored ramp (0 for index < 3) with a clip level (0x5000: 228 at every sharpness;
 *    0x5800: 90 / 141 / 222 at sharpness 4 / 6 / 8), slopes about 0.87 / 1.33 / 1.77. A Cross Processing
 *    recipe's sharpness field programs the same tables. Model [M, fitted]: the edge e = Y - lowpass(Y) of the
 *    8-bit luma (kernel -DipSharpK: 3 = 3x3 binomial, 5 = 5x5 binomial), index = min(1023, |e|*ipSharpIn/16),
 *    Y += sign(e) * table[index] / ipSharpOut, table 0x5000 for e > 0 (bright side) and 0x5800 for e < 0.
 *    Which table is which side, the kernel and both scales are fitted, not read from the hardware.
 *    (isoidx: since KxTune gives the harness the capture's ISO index, the tables are the cored ISO-200 ones, and the
 *    PEF fit moved from ipSharpIn=16 to 40; see notes kx-iso-index.md.)
 * 2b. Edge gain (-DipEdgeGain, default true; agent "edgegain", notes kx-map-edgegain.md). u16[1024] tables
 *    0x40104000 (paired with 0x5000) and 0x40104800 (paired with 0x5800), 64 = x1. 0x103C15DE fills all 2048
 *    entries with one value G = 0x105E340C[idx] (1/8-octave steps, 32..256); stock tones 64, tone param 5 and
 *    Cross Processing (108/140/76) change it. Evidence that G multiplies the 0x5000/0x5800 output [C read]:
 *    the table generator 0x104E8E58 divides the slope/clip parameters (not the breakpoints) of both tables by
 *    G (p*64/G), so with tp5 = 5/6/8 the dumped tables x G/64 equal the stock tables to +-1. Model [M]:
 *    add = table[|e|] * G / 64. The gain table's index is unknown (every known setting writes it flat): 10-bit
 *    luma here [G]. With G = 64 everywhere the output is bit-identical to the model without 2b.
 * 3. Chroma low-pass (-DipChromaR = box radius in px, 0 = off) [M, fitted]: the camera's Cb/Cr carry less
 *    pixel-level noise than the bilinear demosaic leaves even at ISO 200.
 * The high-ISO noise reduction (pre-stage 0x608001, firmware debug flags DISABLEBAYFLT/FORCEBAYFLT) is NOT
 * modelled: the dev harness enters below that stage. -DipNrY / -DipNrC (default 0 = off) are a fitted stand-in
 * for experiments only (box-filter blend), not a hardware model.
 */
public class KxImageFx {
    static final boolean round = !"false".equals(System.getProperty("ipRound"));
    static final boolean sharp = !"false".equals(System.getProperty("ipSharp"));
    static final int sharpK = Integer.getInteger("ipSharpK", 5);
    static final int sharpIn = Integer.getInteger("ipSharpIn", 40);     // index = |e| * sharpIn / 16 (refit by isoidx: 40, with the capture's ISO-200 tables; 16 was fitted on the harness's ISO-index-0 tables)
    static final int sharpOut = Integer.getInteger("ipSharpOut", 1);    // Y += table / sharpOut (fitted: 1)
    static final boolean edgeGain = !"false".equals(System.getProperty("ipEdgeGain"));   // 0x40104000/4800 edge gain (item 2b)
    static final int chromaR = Integer.getInteger("ipChromaR", 1);
    static final int nrY = Integer.getInteger("ipNrY", 0), nrC = Integer.getInteger("ipNrC", 0);

    /** Y, Cb, Cr: w*h, 0..255 (Cb/Cr offset 128). Modifies them in place. */
    static void apply(DebuggableMemory mem, int[] Y, int[] Cb, int[] Cr, int w, int h) {
        StringBuilder log = new StringBuilder("IPU fx:");
        if (nrC > 0) { blend(Cb, w, h, nrC, 256); blend(Cr, w, h, nrC, 256); log.append(" nrC=").append(nrC); }
        if (nrY > 0) { blend(Y, w, h, 1, nrY); log.append(" nrY=").append(nrY); }
        if (chromaR > 0) { box(Cb, w, h, chromaR); box(Cr, w, h, chromaR); log.append(" chroma box r=").append(chromaR); }
        if (sharp) {
            int[] tp = new int[1024], tn = new int[1024]; boolean any = false;
            for (int i = 0; i < 1024; i++) { tp[i] = mem.loadUnsigned16(0x40105000 + 2 * i, null); tn[i] = mem.loadUnsigned16(0x40105800 + 2 * i, null); any |= tp[i] != 0 || tn[i] != 0; }
            // edge gain tables 0x40104000 (bright side) / 0x40104800 (dark side), 64 = x1 (see class comment, item 2b)
            int[] gp = new int[1024], gn = new int[1024]; boolean unity = true;
            for (int i = 0; i < 1024; i++) {
                gp[i] = edgeGain ? mem.loadUnsigned16(0x40104000 + 2 * i, null) : 64;
                gn[i] = edgeGain ? mem.loadUnsigned16(0x40104800 + 2 * i, null) : 64;
                unity &= gp[i] == 64 && gn[i] == 64;
            }
            if (any) {
                int[] lp = Y.clone();
                binomial(lp, w, h, sharpK);
                for (int i = 0; i < Y.length; i++) {
                    int e = Y[i] - lp[i];
                    if (e == 0) continue;
                    int idx = Math.min(1023, Math.abs(e) * sharpIn / 16);
                    int add = (e > 0 ? tp[idx] : tn[idx]);
                    if (!unity) {   // [M] gain multiplies the table output; gain index = 10-bit luma [G]
                        int gi = Math.min(1023, Y[i] << 2);
                        add = (add * (e > 0 ? gp[gi] : gn[gi]) + 32) >> 6;
                    }
                    if (e < 0) add = -add;
                    Y[i] = clamp8(Y[i] + (add * 2 + (add > 0 ? sharpOut : -sharpOut)) / (2 * sharpOut));
                }
                log.append(String.format(" sharpen k%d in %d/16 out 1/%d (tables 5000 max %d, 5800 max %d; gain 4000 %d..%d, 4800 %d..%d /64)",
                        sharpK, sharpIn, sharpOut, max(tp), max(tn), min(gp), max(gp), min(gn), max(gn)));
            } else log.append(" sharpen off (tables 0)");
        }
        System.out.println(log);
    }
    static int max(int[] a) { int m = 0; for (int v : a) m = Math.max(m, v); return m; }
    static int min(int[] a) { int m = Integer.MAX_VALUE; for (int v : a) m = Math.min(m, v); return m; }
    static int clamp8(int v) { return v < 0 ? 0 : v > 255 ? 255 : v; }
    /** separable binomial low-pass: k = 3 ([1 2 1]) or 5 ([1 4 6 4 1]), edges clamped; in place */
    static void binomial(int[] a, int w, int h, int k) {
        int[] c = k == 5 ? new int[]{1, 4, 6, 4, 1} : new int[]{1, 2, 1};
        int r = c.length / 2, sum = k == 5 ? 16 : 4;
        int[] t = new int[a.length];
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            int s = 0; for (int j = -r; j <= r; j++) s += c[j + r] * a[y * w + Math.min(w - 1, Math.max(0, x + j))];
            t[y * w + x] = s; }
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            int s = 0; for (int j = -r; j <= r; j++) s += c[j + r] * t[Math.min(h - 1, Math.max(0, y + j)) * w + x];
            a[y * w + x] = (s + sum * sum / 2) / (sum * sum); }
    }
    /** box blur radius r (in place) */
    static void box(int[] a, int w, int h, int r) {
        int[] t = new int[a.length];
        for (int y = 0; y < h; y++) { int s = 0, n = 0;
            for (int x = -r; x < w + r; x++) {
                if (x + r < w) { s += a[y * w + Math.max(0, x + r)]; n++; }
                if (x - r - 1 >= 0) { s -= a[y * w + x - r - 1]; n--; }
                if (x >= 0 && x < w) t[y * w + x] = (s * 2 + n) / (2 * n); } }
        for (int x = 0; x < w; x++) { int s = 0, n = 0;
            for (int y = -r; y < h + r; y++) {
                if (y + r < h) { s += t[Math.max(0, y + r) * w + x]; n++; }
                if (y - r - 1 >= 0) { s -= t[(y - r - 1) * w + x]; n--; }
                if (y >= 0 && y < h) a[y * w + x] = (s * 2 + n) / (2 * n); } }
    }
    /** a = a + (box_r(a) - a) * k/256 (k = 256: plain box) */
    static void blend(int[] a, int w, int h, int r, int k) {
        int[] b = a.clone(); box(b, w, h, r);
        for (int i = 0; i < a.length; i++) a[i] += ((b[i] - a[i]) * k + 128) >> 8;
    }
}
