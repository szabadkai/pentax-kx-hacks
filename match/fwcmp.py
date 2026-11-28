# fwcmp.py: line up an objdump FR listing (fw) with a Softune .asm function, instruction by instruction.
# usage: python3 fwcmp.py fw.dis START_HEX END_HEX ours.asm SYMBOL
import re,sys,difflib
INV={'eq':'ne','ne':'eq','c':'nc','nc':'c','lt':'ge','ge':'lt','le':'gt','gt':'le','ls':'hi','hi':'ls','n':'p','p':'n','v':'nv','nv':'v'}
def H(m): return hex(int(m.group(0)))
def fwseq(path,start,end):
    L=[]
    for l in open(path):
        m=re.match(r'\s*([0-9a-f]+):\s+(.*)',l)
        if m and start<=int(m.group(1),16)<end: L.append(m.group(2).strip().lower())
    o=[];i=0
    while i<len(L):
        s=L[i]; s=s.replace('r15','sp').replace('r14','fp'); s=re.sub(r'(ld|st)m[01]','\\1m',s)
        n1=L[i+1] if i+1<len(L) else ''; n2=L[i+2] if i+2<len(L) else ''
        m=re.match(r'b(\w+) 0x',s)
        if m and n1.startswith('ldi:32') and n2.startswith('jmp'):
            o.append('BR32 '+INV[m.group(1)]+(':d' if n2.startswith('jmp:d') else '')); i+=3; continue
        if s.startswith('ldi:32') and (n1.startswith('call') or 'call' in n1):
            o.append('CALL'); i+=2; continue
        if s.startswith('ldi:32') and n1.startswith('jmp'):
            o.append('BR32 ra'+(':d' if n1.startswith('jmp:d') else '')); i+=2; continue
        m=re.match(r'b(\w+?)(:d)? 0x',s)
        if m: o.append('BR32 '+m.group(1).replace('ra','ra')+('' if not m.group(2) else ':d')); i+=1; continue
        s=re.sub(r'ldi:(8|20|32) ','ldi ',s); s=re.sub(r'0x1[0-9a-f]{7}','SYM',s)
        s=re.sub(r'ldi 0x([0-9a-f]+)',lambda m:'ldi '+hex(int(m.group(1),16)) ,s)
        o.append(s); i+=1
    return o
def sofseq(path,fn):
    o=[];on=False
    for l in open(path):
        if l.startswith(fn+':'): on=True; continue
        if not on: continue
        if re.match(r'^[_A-Za-z]\w*:',l) and not l.startswith('L_'): break
        l=l.split(';')[0].split('//')[0].strip()
        if not l or l.endswith(':') or l.startswith('.'): continue
        p=l.split(None,1); op=p[0].lower(); a=(p[1] if len(p)>1 else '').lower().replace(' ','').replace('\t','')
        a=re.sub(r'#?\b(_\w+|l_\d+)','SYM',a); a=a.replace('#','')
        a=re.sub(r'(?<![\w])-?\d+(?![\w])',lambda m:hex(int(m.group(0))) if int(m.group(0))>=0 else '-'+str(-int(m.group(0))) ,a)
        a=re.sub(r'\((r\d+)-(r\d+)\)',lambda m:'('+','.join('r%d'%k for k in range(int(m.group(1)[1:]),int(m.group(2)[1:])+1))+')',a)
        if op.startswith('call32'): o.append('CALL'); continue
        m=re.match(r'b(\w+?)(32)?(:d)?$',op)
        if m and op not in('btsth','btstl'): o.append('BR32 '+m.group(1)+(':d' if m.group(3) else '')); continue
        op=op.replace('ldi:32','ldi').replace('ldi:20','ldi').replace('ldi:8','ldi')
        a=a.replace(',',',')
        o.append((op+' '+a).strip())
    return o
if __name__=='__main__':
    fwp,start,end,asm,fn=sys.argv[1],int(sys.argv[2],16),int(sys.argv[3],16),sys.argv[4],sys.argv[5]
    f=fwseq(fwp,start,end); s=sofseq(asm,fn)
    sm=difflib.SequenceMatcher(None,f,s,autojunk=False)
    print('fw %d ours %d ratio %.4f'%(len(f),len(s),sm.ratio()))
    for t,a,b,c,d in sm.get_opcodes():
        if t!='equal': print(' ',t,a,f[a:b][:6],'| ours',s[c:d][:6])
