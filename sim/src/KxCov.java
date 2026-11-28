import java.io.*;
import java.util.*;

/**
 * Function coverage + dynamic call edges.
 *   -DfnCov=OUT.tsv -DfnList=functions.txt [-DcovFrom=STEP]
 * On every entry to a known function start (ROM 0x10000000-0x109FFFFF) it counts the hit, keeps the
 * first step, and records the edge caller-function -> callee using RP (return address) at entry.
 * Writes at JVM exit:
 *   OUT.tsv        addr  hits  first_step
 *   OUT.edges.tsv  caller_fn  callee  count   (caller_fn = function containing RP-2, or "?" if RP not in ROM code)
 */
public class KxCov {
    static final String out = System.getProperty("fnCov");
    static final boolean ON = out != null;
    static final long from = Long.getLong("covFrom", 0);
    static final int BASE = 0x10000000, SPAN = 0xA00000;
    static final BitSet isStart = new BitSet(SPAN >>> 1);
    static int[] starts = new int[0];
    static final long[] hits = new long[SPAN >>> 1];
    static final long[] first = new long[SPAN >>> 1];
    /** cov-shoot: scenario verb "cov-mark" starts a second window; written to OUT.shot.tsv (addr hits first_step). */
    static volatile long markStep = Long.MAX_VALUE;
    static final long[] hits2 = new long[SPAN >>> 1];
    static final long[] first2 = new long[SPAN >>> 1];
    static void mark() { if (ON && markStep == Long.MAX_VALUE) { markStep = KxBoot.step; System.out.println("KxCov: mark at step " + markStep); } }
    static final HashMap<Long, long[]> edges = new HashMap<>();

    static {
        if (ON) {
            String fl = System.getProperty("fnList");
            if (fl == null) throw new RuntimeException("-DfnCov needs -DfnList=functions.txt");
            ArrayList<Integer> l = new ArrayList<>();
            try {
                for (String s : java.nio.file.Files.readAllLines(new File(fl).toPath())) {
                    String[] t = s.trim().split("\\s+");
                    if (t.length > 0 && t[0].startsWith("0x")) {
                        int a = (int) Long.parseLong(t[0].substring(2), 16);
                        if (a - BASE >= 0 && a - BASE < SPAN) { isStart.set((a - BASE) >>> 1); l.add(a); }
                    }
                }
            } catch (IOException e) { throw new RuntimeException(e); }
            starts = l.stream().mapToInt(Integer::intValue).sorted().toArray();
            Runtime.getRuntime().addShutdownHook(new Thread(KxCov::write));
        }
    }

    /** Called from KxBoot.Watcher for every instruction when ON. */
    static void hit(int pc, int rp, long step) {
        int o = pc - BASE;
        if (o < 0 || o >= SPAN || step < from || !isStart.get(o >>> 1)) return;
        int i = o >>> 1;
        if (hits[i]++ == 0) first[i] = step;
        if (step >= markStep && hits2[i]++ == 0) first2[i] = step;
        int caller = fnOf(rp - 2);
        long key = ((long) caller << 32) | (pc & 0xFFFFFFFFL);
        long[] c = edges.get(key);
        if (c == null) edges.put(key, new long[]{1}); else c[0]++;
    }

    static int fnOf(int a) {
        if (a - BASE < 0 || a - BASE >= SPAN) return 0;
        int k = Arrays.binarySearch(starts, a);
        if (k < 0) k = -k - 2;
        return k < 0 ? 0 : starts[k];
    }

    static synchronized void write() {
        try (PrintWriter w = new PrintWriter(new FileWriter(out))) {
            w.println("addr\thits\tfirst_step");
            for (int i = 0; i < hits.length; i++)
                if (hits[i] > 0) w.printf("0x%08X\t%d\t%d%n", BASE + 2 * i, hits[i], first[i]);
        } catch (IOException e) { e.printStackTrace(); }
        if (markStep != Long.MAX_VALUE) {
            String so = out.endsWith(".tsv") ? out.substring(0, out.length() - 4) + ".shot.tsv" : out + ".shot";
            try (PrintWriter w = new PrintWriter(new FileWriter(so))) {
                w.println("addr\thits\tfirst_step\t# from step " + markStep);
                for (int i = 0; i < hits2.length; i++)
                    if (hits2[i] > 0) w.printf("0x%08X\t%d\t%d%n", BASE + 2 * i, hits2[i], first2[i]);
            } catch (IOException e) { e.printStackTrace(); }
        }
        String eo = out.endsWith(".tsv") ? out.substring(0, out.length() - 4) + ".edges.tsv" : out + ".edges";
        try (PrintWriter w = new PrintWriter(new FileWriter(eo))) {
            w.println("caller_fn\tcallee\tcount");
            for (Map.Entry<Long, long[]> e : edges.entrySet()) {
                int c = (int) (e.getKey() >>> 32), d = (int) (long) e.getKey();
                w.printf("%s\t0x%08X\t%d%n", c == 0 ? "?" : String.format("0x%08X", c), d, e.getValue()[0]);
            }
        } catch (IOException e) { e.printStackTrace(); }
        System.out.println("KxCov: wrote " + out + " and " + eo);
    }
}
