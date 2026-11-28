#!/usr/bin/env python3
"""Minimal FAT32 tool for the simulator SD image (MBR, partition 1). ls / put / get."""
import struct,sys,os
class Fat:
    def __init__(s,path):
        s.f=open(path,'r+b'); mbr=s.rd(0,512)
        s.p0=struct.unpack('<I',mbr[0x1C6:0x1CA])[0]*512
        b=s.rd(s.p0,512)
        s.bps,s.spc,s.rsv,s.nf=struct.unpack('<HBHB',b[11:17]); s.fsz=struct.unpack('<I',b[36:40])[0]; s.root=struct.unpack('<I',b[44:48])[0]
        s.tot=struct.unpack('<I',b[32:36])[0]
        s.fat0=s.p0+s.rsv*s.bps; s.data=s.fat0+s.nf*s.fsz*s.bps; s.cs=s.spc*s.bps
        s.ncl=(s.tot-s.rsv-s.nf*s.fsz)//s.spc+2
    def rd(s,o,n): s.f.seek(o); return s.f.read(n)
    def wr(s,o,d): s.f.seek(o); s.f.write(d)
    def fat(s,c): return struct.unpack('<I',s.rd(s.fat0+4*c,4))[0]&0x0FFFFFFF
    def setfat(s,c,v):
        for i in range(s.nf): s.wr(s.fat0+i*s.fsz*s.bps+4*c,struct.pack('<I',v))
    def chain(s,c):
        r=[]
        while 2<=c<0x0FFFFFF8: r.append(c); c=s.fat(c)
        return r
    def co(s,c): return s.data+(c-2)*s.cs
    def entries(s,c):
        for cl in s.chain(c):
            blk=s.rd(s.co(cl),s.cs)
            for i in range(0,s.cs,32):
                e=blk[i:i+32]
                if e[0]==0: return
                yield s.co(cl)+i,e
    def find(s,c,name):
        for o,e in s.entries(c):
            if e[0]==0xE5 or e[11]==0x0F: continue
            if e[:11]==name: return o,e
        return None
    def alloc(s,n):
        got=[]; c=3
        fatb=s.rd(s.fat0,s.fsz*s.bps)
        while len(got)<n and c<s.ncl:
            if struct.unpack_from('<I',fatb,4*c)[0]&0x0FFFFFFF==0: got.append(c)
            c+=1
        for a,b in zip(got,got[1:]+[0x0FFFFFFF]): s.setfat(a,b)
        return got
    def addent(s,dirc,ent):
        for o,e in s.entries(dirc):
            if e[0]==0xE5: s.wr(o,ent); return
        # find first zero slot
        for cl in s.chain(dirc):
            blk=s.rd(s.co(cl),s.cs)
            for i in range(0,s.cs,32):
                if blk[i]==0: s.wr(s.co(cl)+i,ent); return
        last=s.chain(dirc)[-1]; n=s.alloc(1)[0]; s.setfat(last,n); s.wr(s.co(n),b'\0'*s.cs); s.wr(s.co(n),ent)
    @staticmethod
    def n83(n):
        b,_,x=n.upper().partition('.'); return (b.ljust(8)+x.ljust(3)).encode()
    def mkent(s,name,attr,cl,size):
        t=(12<<11)|(0<<5); d=((2026-1980)<<9)|(11<<5)|5
        return struct.pack('<11sBBBHHHHHHHI',s.n83(name),attr,0,0,t,d,d,cl>>16,t,d,cl&0xFFFF,size)
    def walk(s,path,create=False):
        c=s.root
        for part in [p for p in path.split('/') if p]:
            r=s.find(c,s.n83(part))
            if r is None:
                if not create: return None
                n=s.alloc(1)[0]; s.wr(s.co(n),b'\0'*s.cs)
                s.wr(s.co(n),s.mkent('.',0x10,n,0)[:0]+b'.          '+s.mkent('x',0x10,n,0)[11:])
                s.wr(s.co(n)+32,b'..         '+s.mkent('x',0x10,0 if c==s.root else c,0)[11:])
                s.addent(c,s.mkent(part,0x10,n,0)); c=n
            else:
                e=r[1]; c=struct.unpack('<H',e[20:22])[0]<<16|struct.unpack('<H',e[26:28])[0]
        return c
    def put(s,local,path):
        d,_,name=path.rpartition('/'); dc=s.walk(d,True)
        data=open(local,'rb').read(); n=max(1,-(-len(data)//s.cs)); cl=s.alloc(n)
        for i,c in enumerate(cl): s.wr(s.co(c),data[i*s.cs:(i+1)*s.cs])
        s.addent(dc,s.mkent(name,0x20,cl[0],len(data)))
    def ls(s,path='/',ind=''):
        c=s.walk(path)
        for o,e in s.entries(c):
            if e[0]==0xE5 or e[11]==0x0F or e[0]==ord('.'): continue
            nm=e[:8].decode().strip()+('.'+e[8:11].decode().strip() if e[8:11].strip() else '')
            size=struct.unpack('<I',e[28:32])[0]; isd=e[11]&0x10
            print('%s%s%s %d'%(ind,nm,'/' if isd else '',size))
            if isd: s.ls(path.rstrip('/')+'/'+nm,ind+'  ')
    def get(s,path,local):
        d,_,name=path.rpartition('/'); dc=s.walk(d); o,e=s.find(dc,s.n83(name))
        c=struct.unpack('<H',e[20:22])[0]<<16|struct.unpack('<H',e[26:28])[0]; size=struct.unpack('<I',e[28:32])[0]
        out=b''.join(s.rd(s.co(x),s.cs) for x in s.chain(c))[:size]; open(local,'wb').write(out)
if __name__=='__main__':
    fs=Fat(sys.argv[1]); cmd=sys.argv[2]
    if cmd=='ls': fs.ls(sys.argv[3] if len(sys.argv)>3 else '/')
    elif cmd=='put': fs.put(sys.argv[3],sys.argv[4])
    elif cmd=='get': fs.get(sys.argv[3],sys.argv[4])
