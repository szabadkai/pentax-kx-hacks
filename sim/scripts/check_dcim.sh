#!/bin/bash
# check.sh RUN -> prints whether DCIM/.../IMGP*.JPG exists on runs/RUN/card.img
python3 - "$1" <<'PY'
import struct,sys
f=open('runs/%s/card.img'%sys.argv[1],'rb').read()
p=struct.unpack('<I',f[0x1BE+8:0x1BE+12])[0]*512; b=f[p:p+512]
bps=struct.unpack('<H',b[11:13])[0]; spc=b[13]; rsv=struct.unpack('<H',b[14:16])[0]; nf=b[16]
fatsz=struct.unpack('<I',b[36:40])[0]; root=struct.unpack('<I',b[44:48])[0]
data=p+(rsv+nf*fatsz)*bps; cs=spc*bps; fat=p+rsv*bps
def chain(c):
    o=[]
    while 2<=c<0x0FFFFFF8 and len(o)<100000: o.append(c); c=struct.unpack('<I',f[fat+4*c:fat+4*c+4])[0]&0x0FFFFFFF
    return o
def ls(c,path,d=0):
    raw=b''.join(f[data+(x-2)*cs:data+(x-1)*cs] for x in chain(c))
    for i in range(0,len(raw),32):
        e=raw[i:i+32]
        if e[0]==0: break
        if e[0]==0xE5 or e[11]==0x0F: continue
        n=e[:8].decode('latin1').strip()+('.'+e[8:11].decode('latin1').strip() if e[8:11].strip() else '')
        cl=struct.unpack('<H',e[20:22])[0]<<16|struct.unpack('<H',e[26:28])[0]; sz=struct.unpack('<I',e[28:32])[0]
        if n.endswith('.JPG'): print(sys.argv[1], path+n, sz)
        if e[11]&0x10 and n not in ('.','..') and d<3: ls(cl,path+n+'/',d+1)
ls(root,'/')
PY
