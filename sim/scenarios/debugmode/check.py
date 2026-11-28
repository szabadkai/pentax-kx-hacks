"""Checks the Stage 1 rehearsal outputs (stage1.sh). Exit 1 on any mismatch."""
import os, re, sys
O = sys.argv[1]; H = os.path.expanduser('~')
B = lambda n: open(os.path.join(O, 'backup', n), 'rb').read()
img = open(H + '/xpan/fw/kx103_main.bin', 'rb').read(); body = open(H + '/xpan/fw/kx103_bodycpu.bin', 'rb').read()
f1 = open(O + '/flash1.bin', 'rb').read(); f2 = open(O + '/flash2.bin', 'rb').read()
dsp = B('KB492DSP.BIN'); ok = True
def chk(c, msg):
    global ok; ok &= c; print(('OK   ' if c else 'FAIL ') + msg)
chk(B('KB492CPU.BIN') == body, 'KB492CPU.BIN = body flash 0x80000-0xFFFFF (kx103_bodycpu.bin)')
chk(B('KB492CPU.ADJ') == body[0x78000:0x7C000], 'KB492CPU.ADJ = body 0xF8000-0xFBFFF (model address [G])')
chk(len(dsp) == 0xA00000, 'KB492DSP.BIN = 10 MB, 0x10000000-0x109FFFFF')
diff = [s for s in range(0, 0xA00000, 0x2000) if dsp[s:s + 0x2000] != img[s:s + 0x2000]]
chk(all(s < 0x10000 or 0x30000 <= s < 0x40000 for s in diff), 'KB492DSP.BIN = update image except parameter sectors and 0x10030000 sector; differing 8 KB blocks: '
    + ' '.join('%08X' % (0x10000000 + s) for s in diff))
chk(dsp[0x2000:0x4000] == f1[0x2000:0x4000] and dsp[0x6000:0x8000] == f1[0x6000:0x8000], 'KB492DSP.BIN sectors 1 and 3 = the camera flash at that time (sector 2 is saved again at power-off)')
adj = B('KB492.ADJ')
chk(adj == dsp[0x6000:0x8000] + dsp[0x30000:0xF0000], 'KB492.ADJ = sector 3 (0x10006000, 8 KB) + 0x10030000-0x100EFFFF (12 x 64 KB)')
chk(B('KB492CAM.LOG') == dsp[0x2000:0x4000], 'KB492CAM.LOG = sector 1 (0x10002000, 8 KB)')
chk(f1[0x6060:0x6068] == bytes.fromhex('a55a5aa55aa5a55a'), 'after part 1: debug record 0x10006060 = A55A5AA5 5AA5A55A (EN)')
chk(f2[0x6060:0x6068] == bytes.fromhex('a55a5aa5ffffffff'), 'after part 2: debug record 0x10006060 = A55A5AA5 FFFFFFFF (off)')
for n, want in (('mb1', 7), ('mb2', 2)):
    t = open(f'{O}/{n}/log.txt').read(); m = re.search(r'PROBE 104A374A #1 .* r5=([0-9A-F]+)', t)
    chk(m is not None and int(m.group(1), 16) == want, f'{n}: MENU at power-on asks the version service with request {want}')
sys.exit(0 if ok else 1)
