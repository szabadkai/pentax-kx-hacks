import com.nikonhacker.emu.memory.DebuggableMemory;

import java.io.File;
import java.util.*;

/**
 * -DpatchFile=FILE: byte patches applied to the loaded firmware image in memory before the CPU starts.
 * Nothing else is changed (no checksum fix-up, the file on disk is untouched).
 *
 * <pre>
 *   # ADDR  NEW-BYTES            [was OLD-BYTES]
 *   1049F2FA 9F8C                 # CPU address (0x10000000 = file offset 0)
 *   0049F2FA E0 0A was E8 0F       # below 0x10000000 = file offset; "was" checks the old bytes first
 * </pre>
 * Bytes are hex, spaces optional. A failed "was" check aborts the run. Several -DpatchFile files can be
 * given separated by commas.
 */
public class KxPatch {
    static class Patch {
        final int line, addr; final byte[] bytes, was;
        Patch(int line, int addr, byte[] bytes, byte[] was) { this.line = line; this.addr = addr; this.bytes = bytes; this.was = was; }
    }

    static List<Patch> parse(List<String> lines, int romBase) {
        List<Patch> out = new ArrayList<>();
        for (int n = 0; n < lines.size(); n++) {
            String l = lines.get(n).replaceAll("[#;].*", "").trim();
            if (l.isEmpty()) continue;
            try {
                String[] t = l.split("\\s+", 2);
                if (t.length < 2) throw new IllegalArgumentException("no bytes");
                long a = Long.parseLong(t[0].replace("0x", "").replace(":", ""), 16);
                if (a < (romBase & 0xFFFFFFFFL)) a += romBase & 0xFFFFFFFFL;
                String[] nw = t[1].split("(?i)\\bwas\\b");
                out.add(new Patch(n + 1, (int) a, hex(nw[0]), nw.length > 1 ? hex(nw[1]) : null));
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("patch line " + (n + 1) + ": " + e.getMessage() + "  [" + l + "]");
            }
        }
        return out;
    }

    static byte[] hex(String s) {
        String h = s.replaceAll("\\s+", "").replace("0x", "");
        if (h.isEmpty() || h.length() % 2 != 0 || !h.matches("[0-9A-Fa-f]+")) throw new IllegalArgumentException("bad hex '" + s.trim() + "'");
        byte[] b = new byte[h.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(h.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    /** Hook from KxBoot.main right after the image is loaded. Returns the number of bytes changed. */
    static int apply(DebuggableMemory mem, int romBase) throws java.io.IOException {
        String spec = System.getProperty("patchFile");
        if (spec == null) return 0;
        int changed = 0;
        for (String fn : spec.split(",")) {
            File f = new File(fn.trim());
            List<Patch> ps = parse(java.nio.file.Files.readAllLines(f.toPath()), romBase);
            for (Patch p : ps) {
                StringBuilder old = new StringBuilder(), nw = new StringBuilder();
                for (int i = 0; i < p.bytes.length; i++) old.append(String.format("%02X", mem.loadUnsigned8(p.addr + i, null)));
                if (p.was != null) {
                    if (p.was.length != p.bytes.length) throw new IllegalStateException(f + " line " + p.line + ": 'was' has a different length");
                    for (int i = 0; i < p.was.length; i++)
                        if (mem.loadUnsigned8(p.addr + i, null) != (p.was[i] & 0xFF))
                            throw new IllegalStateException(String.format("%s line %d: bytes at %08X are %s, patch expects them to be %s", f, p.line, p.addr, old, KxInput.hex(toInts(p.was), 0).replace(" ", "")));
                }
                for (int i = 0; i < p.bytes.length; i++) {
                    if (mem.loadUnsigned8(p.addr + i, null) != (p.bytes[i] & 0xFF)) changed++;
                    mem.store8(p.addr + i, p.bytes[i] & 0xFF, null);
                    nw.append(String.format("%02X", p.bytes[i] & 0xFF));
                }
                System.out.printf("PATCH %08X: %s -> %s  (%s line %d)%n", p.addr, old, nw, f.getName(), p.line);
            }
        }
        System.out.printf("PATCH %d bytes changed in memory (image file untouched, no checksum fix-up)%n", changed);
        return changed;
    }

    static int[] toInts(byte[] b) { int[] r = new int[b.length]; for (int i = 0; i < b.length; i++) r[i] = b[i] & 0xFF; return r; }
}
