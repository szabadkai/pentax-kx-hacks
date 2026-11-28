import com.nikonhacker.emu.memory.DebuggableMemory;

/**
 * K-x still-capture statistics (agent "awb", 2026-11-06): the AE/AWB integration block at 0x40000000, its write
 * DMA 0x4000D000 (channel 0), and the optical-black integrator 0x40003000. Computed once per sensor frame from
 * the raw frame KxSensor wrote to SDRAM, so the firmware's own black, AWB (and anything else that reads these
 * tables) work on the scene. See notes/kx-capture-develop.md, section "AWB".
 *
 * What the firmware programs for a still [C, traced]:
 *   0x40000010/12  grid origin x/y in sensor coordinates (0x4C, 0x0A = the sensor-DMA window, i.e. frame (0,0))
 *   0x40000014/16  block height/width in pixels (0x58 = 88, 0x86 = 134)
 *   0x40000018     grid rows << 8 | columns (0x2020 = 32 x 32)
 *   0x4000001A/1C/1E, 0x4000000A  luma weights R, Gr, Gb, B (77, 75, 75, 29; sum 256)
 *   0x40000020..23 / 24..27  per-channel upper / lower limit, 8 bit (x16 = 12 bit): 0xFF / 0x00
 *   0x400000C8..CE / D4..DA  per-channel offset / gain (0x100 = 1.0): 0 / 0x100
 *   0x40000002     run bits (0x1845 during the readout)
 *   0x4000D068     destination of the luma table, 0x4000D06C destination of the colour table (+0x40 bit 12 = run)
 * What the firmware reads [C, 0x103B8A5E, called from the 0x608001 pre-stage 0x103B9BDC]:
 *   Y table      D068 + (row*64 + col)*4        u32: sum over the block's 2x2 quads of (wR R + wGr Gr + wGb Gb + wB B) >> 8;
 *                                               divided by the quad count (w*h/4 = 2948) it gets
 *   colour table D06C + (row*64 + col)*16 + 4c  u32 sums of R, Gr, Gb, B over the counted quads
 *   count table  D06C + 0x10000 + (row*64+col)*4  u32 (low 16 bits used) number of counted quads; 0 = block skipped
 *   The reader subtracts black (from OB) and applies gains itself; the AWB 0x104E16B2 (object 0x80618FBC) then
 *   classifies the 1024 blocks and produces the gains the YCC job programs into 0x40100140...
 * OB [C, 0x103F9DE2 after the frame]: 0x40003018/1C/20/24 = per-channel sums (u32), 0x40003028/2C/30/34 = per-channel
 *   numbers of excluded samples; the firmware computes avg*16 = sum*16 / (N - excluded) with N = (cfg+0x110 *
 *   cfg+0x112)/4 from its own sensor-mode table (cfg 0x806009B4: 14 x 1900, the same values it writes to
 *   0x40003006/0x40003004), and uses round(avg) as the black level of the AWB statistics and of the YCC job.
 *
 * MODELLED [M]: the quad luma rounding, the limit comparison (after offset and gain, value in [lo*16, hi*16+15]),
 * which pixels are "R/Gr/Gb/B" (BGGR frame: Gr = R row, Gb = B row), the OB window (the frame's 12 rightmost
 * columns, which are OB in the K-x PEF; the sums are mean * N with N = 0x40003004 * 0x40003006 / 4) and
 * that nothing else in these blocks is read.
 * Options: -Dstats=false (old behaviour: tables and OB stay 0), -DstatsLog=true (per-block dump).
 */
public class KxStats {
    static final int ST = 0x40000000, D0 = 0x4000D000, OB = 0x40003000;
    static final boolean on = !"false".equals(System.getProperty("stats"));
    /** -DobQuads=N overrides the OB quad count; default 0x40003004 * 0x40003006 / 4 (1900 * 14 / 4 = 6650 for a still). */
    static final int obQuadsOpt = Integer.getInteger("obQuads", 0);
    static int frames;

    static int r16(DebuggableMemory m, int a) { return m.loadUnsigned16(a, null); }
    static int r8(DebuggableMemory m, int a) { return m.loadUnsigned8(a, null); }
    static int ram(int a) { return (a & 0x0FFFFFFF) | 0xC0000000; }

    /** Called by KxSensor after it wrote a frame: px x lines 12-bit packed samples at dst (CPU address), window (wx, wy). */
    static void frame(DebuggableMemory mem, int dst, int px, int lines, int stride, int wx, int wy) {
        if (!on) return;
        frames++;
        long t0 = System.currentTimeMillis();
        int[][] raw = new int[lines][];
        for (int y = 0; y < lines; y++) {
            int[] row = raw[y] = new int[px];
            int a = dst + y * stride;
            for (int x = 0; x + 1 < px; x += 2) {
                int o = x * 3 / 2;
                int b0 = r8(mem, a + o), b1 = r8(mem, a + o + 1), b2 = r8(mem, a + o + 2);
                row[x] = b0 << 4 | b1 >> 4; row[x + 1] = (b1 & 0xF) << 8 | b2;
            }
        }
        ob(mem, raw, px, lines);
        integrate(mem, raw, px, lines, wx, wy);
        KxDevices.log.printf("STATS frame %d done in %d ms%n", frames, System.currentTimeMillis() - t0);
    }

    /** CFA channel index 0 R, 1 Gr, 2 Gb, 3 B for a BGGR frame (B at (0,0)). */
    static int chan(int x, int y) { return (y & 1) == 0 ? ((x & 1) == 0 ? 3 : 2) : ((x & 1) == 0 ? 1 : 0); }

    static void ob(DebuggableMemory mem, int[][] raw, int px, int lines) {
        int obQuads = obQuadsOpt > 0 ? obQuadsOpt : r16(mem, OB + 4) * r16(mem, OB + 6) / 4;
        long[] s = new long[4]; long[] n = new long[4];
        for (int y = 0; y < lines; y++) for (int x = px - 12; x < px; x++) { int c = chan(x, y); s[c] += raw[y][x]; n[c]++; }
        double[] mean = new double[4];
        for (int c = 0; c < 4; c++) {
            mean[c] = n[c] == 0 ? 0 : (double) s[c] / n[c];
            mem.store32(OB + 0x18 + 4 * c, (int) Math.round(mean[c] * obQuads), null);   // sums
            mem.store32(OB + 0x28 + 4 * c, 0, null);                                      // excluded samples
        }
        KxDevices.log.printf("STATS OB (frame cols %d..%d) mean R %.2f Gr %.2f Gb %.2f B %.2f -> 0x40003018.. (N=%d quads)%n",
                px - 12, px - 1, mean[0], mean[1], mean[2], mean[3], obQuads);
    }

    static void integrate(DebuggableMemory mem, int[][] raw, int px, int lines, int wx, int wy) {
        int run = r16(mem, ST + 2), d0 = r16(mem, D0 + 0x40);
        int yDst = mem.load32(D0 + 0x68, null), cDst = mem.load32(D0 + 0x6C, null);
        int gx = r16(mem, ST + 0x10) - wx, gy = r16(mem, ST + 0x12) - wy;
        int bh = r16(mem, ST + 0x14), bw = r16(mem, ST + 0x16), grid = r16(mem, ST + 0x18);
        int rows = grid >> 8 & 0xFF, cols = grid & 0xFF;
        int[] wt = {r16(mem, ST + 0x1A), r16(mem, ST + 0x1C), r16(mem, ST + 0x1E), r16(mem, ST + 0x0A)};
        int[] hi = new int[4], lo = new int[4], off = new int[4], gain = new int[4];
        for (int c = 0; c < 4; c++) {
            hi[c] = r8(mem, ST + 0x20 + c) * 16 + 15; lo[c] = r8(mem, ST + 0x24 + c) * 16;
            off[c] = r16(mem, ST + 0xC8 + 2 * c); gain[c] = r16(mem, ST + 0xD4 + 2 * c);
            if (gain[c] == 0) gain[c] = 0x100;
        }
        KxDevices.log.printf("STATS AE/AWB run=%04X D0ctl=%04X Y->%08X RGGB->%08X grid %dx%d of %dx%d at frame (%d,%d) w=%d/%d/%d/%d lim %d..%d%n",
                run, d0, yDst, cDst, cols, rows, bw, bh, gx, gy, wt[0], wt[1], wt[2], wt[3], lo[0], hi[0]);
        if (yDst == 0 || cDst == 0 || rows == 0 || cols == 0 || bw < 2 || bh < 2) { KxDevices.log.println("STATS: integrator not set up, nothing written"); return; }
        int yb = ram(yDst), cb = ram(cDst);
        double[] tot = new double[4]; long totN = 0;
        boolean dump = Boolean.getBoolean("statsLog");
        int[] q = new int[4];
        for (int r = 0; r < rows; r++) for (int k = 0; k < cols; k++) {
            long ySum = 0, n = 0; long[] cs = new long[4];
            int x0 = gx + k * bw, y0 = gy + r * bh;
            for (int y = y0 & ~1; y + 1 < y0 + bh; y += 2) for (int x = x0 & ~1; x + 1 < x0 + bw; x += 2) {
                if (y < 0 || x < 0 || y + 1 >= lines || x + 1 >= px) continue;
                q[3] = raw[y][x]; q[2] = raw[y][x + 1]; q[1] = raw[y + 1][x]; q[0] = raw[y + 1][x + 1];
                boolean ok = true; int l = 0;
                for (int c = 0; c < 4; c++) {
                    int v = Math.min(4095, Math.max(0, q[c] - off[c]) * gain[c] >> 8);
                    q[c] = v; l += wt[c] * v;
                    if (v < lo[c] || v > hi[c]) ok = false;
                }
                ySum += l >> 8;
                if (ok) { n++; for (int c = 0; c < 4; c++) cs[c] += q[c]; }
            }
            int e = r * 64 + k;
            mem.store32(yb + 4 * e, (int) ySum, null);
            for (int c = 0; c < 4; c++) mem.store32(cb + 16 * e + 4 * c, (int) cs[c], null);
            mem.store32(cb + 0x10000 + 4 * e, (int) n, null);
            for (int c = 0; c < 4; c++) tot[c] += cs[c]; totN += n;
            if (dump) KxDevices.log.printf("STATS blk %2d,%2d Y %d n %d R %d Gr %d Gb %d B %d%n", r, k, ySum, n, cs[0], cs[1], cs[2], cs[3]);
        }
        if (totN > 0) {
            double R = tot[0] / totN, G = (tot[1] + tot[2]) / 2 / totN, B = tot[3] / totN;
            KxDevices.log.printf("STATS frame means R %.1f G %.1f B %.1f (raw, incl. black); grey-world gains R %.3f B %.3f%n", R, G, B, G / R, G / B);
        }
    }
}
