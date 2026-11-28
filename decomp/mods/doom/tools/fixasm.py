#!/usr/bin/env python3
"""fixasm.py IN.s OUT.asm: Softune -O4 output -> what fasm911s accepts.
CALL32:D #imm,Rn (a hoisted constant call target) is rejected by the assembler ("Addressing mode not permitted"):
it becomes LDI:32 #imm,Rn + CALL:D @Rn (same registers, the delay slot instruction follows as before).
Likewise CALL32 #imm,Rn without :D."""
import re, sys
out = []
for l in open(sys.argv[1], errors='replace'):
    m = re.match(r'(\s*)CALL32(:D)?\s+#?([^,\s]+)\s*,\s*(R\d+)\s*$', l, re.I)
    if m:
        ind, d, tgt, r = m.groups()
        out.append('%sLDI:32\t#%s,%s\n' % (ind or '\t', tgt, r))
        out.append('%sCALL%s\t@%s\n' % (ind or '\t', d or '', r))
        continue
    out.append(l)
open(sys.argv[2], 'w').write(''.join(out))
