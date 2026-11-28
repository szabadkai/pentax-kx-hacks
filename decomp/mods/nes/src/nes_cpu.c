/* nes_cpu.c: the 6502 side of the runtime: dispatch between recompiled functions and the interpreter, the
 * interpreter itself (fallback for anything the recompiler could not place, and the reference for lockstep runs),
 * NMI entry and the stack rules shared with the generated code (see tools/recomp.py).
 */
#include "nes.h"
#include "nes_optab.h"

Cpu cpu;
u8 RAM[0x800];
u8 PRG[0x8000];
int rc_force_interp;
static int in_nmi;
static char msg[80];

static void hex4(char *p, unsigned v)
{
    int k;
    for (k = 3; k >= 0; k--) {
        p[k] = "0123456789ABCDEF"[v & 15];
        v >>= 4;
    }
}

void rc_fault(unsigned pc, const char *why)
{
    char *p = msg;
    const char *q = "6502 fault at ";
    while (*q) *p++ = *q++;
    hex4(p, pc);
    p += 4;
    *p++ = ':';
    *p++ = ' ';
    while (*why && p < msg + sizeof msg - 1) *p++ = *why++;
    *p = 0;
    plat_log(msg);
}

RcFn rc_lookup(unsigned addr)
{
    int lo = 0, hi = rc_count - 1;
    if (rc_force_interp)
        return 0;
    while (lo <= hi) {
        int mid = (lo + hi) >> 1;
        unsigned a = rc_table[mid].addr;
        if (a == addr)
            return rc_table[mid].fn;
        if (a < addr)
            lo = mid + 1;
        else
            hi = mid - 1;
    }
    return 0;
}

/* logged once each: targets the recompiler did not know (add them to the hints file) */
static u16 unknown_seen[64];
static int n_unknown;

static void note_unknown(unsigned addr)
{
    int k;
    for (k = 0; k < n_unknown; k++)
        if (unknown_seen[k] == addr)
            return;
    if (n_unknown < 64)
        unknown_seen[n_unknown++] = (u16)addr;
    rc_fault(addr, "interpreted (not a recompiled entry)");
}

void rc_call(unsigned addr)
{
    RcFn fn = rc_lookup(addr);
    if (fn) {
        fn();
        return;
    }
    if (!rc_force_interp)
        note_unknown(addr);
    interp_run(addr, cpu.s);
}

void rc_bail(unsigned pc, unsigned s_entry)
{
    if (!rc_force_interp)
        note_unknown(pc);
    interp_run(pc, s_entry);
}

/* RTS with the stack not where the function found it */
void rc_rts_dynamic(unsigned s_entry)
{
    if (cpu.s < s_entry) {          /* pushed an address: RTS dispatch */
        unsigned lo = PULL();
        unsigned hi = PULL();
        rc_call(((hi << 8 | lo) + 1) & 0xFFFF);
    } else {                        /* the function already dropped its own return address: return further up */
        cpu.s = (cpu.s + 2) & 0xFF;
    }
}

static void pull_p(void)
{
    unsigned m = PULL();
    cpu.c = m & 1;
    cpu.z = (~m >> 1) & 1;
    cpu.n = m;
    cpu.v = (m >> 6) & 1;
    cpu.i = (m >> 2) & 1;
    cpu.d = (m >> 3) & 1;
}

void rc_rti_dynamic(unsigned s_entry)
{
    unsigned lo, hi;
    pull_p();
    lo = PULL();
    hi = PULL();
    if (cpu.s < s_entry + 3)        /* something was pushed before the RTI: it jumps there */
        rc_call(hi << 8 | lo);
}

static unsigned pack_p(unsigned b)
{
    return (cpu.n & 0x80) | (cpu.v << 6) | 0x20 | b | (cpu.d << 3) | (cpu.i << 2) | ((cpu.z == 0) << 1) | cpu.c;
}

void rc_nmi(void)
{
    unsigned sj = cpu.s;
    if (in_nmi)
        return;
    in_nmi = 1;
    PUSH(0);
    PUSH(0);
    PUSH(pack_p(0));
    cpu.i = 1;
    rc_call(rc_vec_nmi);
    if (cpu.s != sj) {
        rc_fault(rc_vec_nmi, "NMI left the stack moved");
        cpu.s = sj;
    }
    in_nmi = 0;
}

void rc_idle(void)
{
    nes_frame();
}

/* ---- interpreter ---- */

static unsigned rd(unsigned a, unsigned pc)
{
    if (a < 0x2000)
        return RAM[a & 0x7FF];
    if (a >= 0x8000)
        return PRG[a & 0x7FFF];
    return bus_read(a, pc);
}

/* the recompiler's polling-loop test (find_idle_loops), on the fly: a short backward loop that only reads RAM */
static int idle_loop(unsigned target, unsigned pc)
{
    unsigned a = target;
    int n = 0;
    if (target > pc)
        return 0;
    while (a != pc) {
        unsigned op = rd(a, 0), nm = op_name[op], md = op_mode[op];
        if (++n > 4)
            return 0;
        if (nm != O_LDA && nm != O_LDX && nm != O_LDY && nm != O_CMP && nm != O_CPX && nm != O_CPY && nm != O_BIT
            && nm != O_AND)
            return 0;
        if (md == M_ABS) {
            if ((rd(a + 1, 0) | rd(a + 2, 0) << 8) >= 0x800)
                return 0;
        } else if (md != M_ZP && md != M_ZPX && md != M_IMM)
            return 0;
        a = (a + op_size[md]) & 0xFFFF;
        if (a > pc)
            return 0;
    }
    return n >= 1;
}

/* after a recompiled function returned to the interpreter: where to go on */
static int after_native(unsigned sj, unsigned next, unsigned s_top, unsigned *pc)
{
    if (cpu.s == sj) {
        *pc = next;
        return 1;
    }
    if (cpu.s > s_top)
        return 0;
    /* a frame of this interpreter run was consumed: continue at the address that RTS popped */
    *pc = ((RAM[0x100 + cpu.s] << 8 | RAM[0x100 + ((cpu.s - 1) & 0xFF)]) + 1) & 0xFFFF;
    return 1;
}

#define SETNZ(r)    (cpu.z = cpu.n = (r))

void interp_run(unsigned pc, unsigned s_top)
{
    for (;;) {
        unsigned op = rd(pc, 0), nm = op_name[op], md = op_mode[op];
#ifdef RC_TRACE
        rc_trace(pc, cpu.a, cpu.x, cpu.y);
#endif
        unsigned ea = 0, m, t, b1 = 0, next = (pc + op_size[md]) & 0xFFFF;
        if (op_size[md] >= 2)
            b1 = rd((pc + 1) & 0xFFFF, 0);
        switch (md) {
        case M_IMM: ea = (pc + 1) & 0xFFFF; break;
        case M_ZP: ea = b1; break;
        case M_ZPX: ea = (b1 + cpu.x) & 0xFF; break;
        case M_ZPY: ea = (b1 + cpu.y) & 0xFF; break;
        case M_ABS: case M_IND: ea = b1 | rd((pc + 2) & 0xFFFF, 0) << 8; break;
        case M_ABSX: ea = ((b1 | rd((pc + 2) & 0xFFFF, 0) << 8) + cpu.x) & 0xFFFF; break;
        case M_ABSY: ea = ((b1 | rd((pc + 2) & 0xFFFF, 0) << 8) + cpu.y) & 0xFFFF; break;
        case M_INDX: t = (b1 + cpu.x) & 0xFF; ea = RAM[t] | RAM[(t + 1) & 0xFF] << 8; break;
        case M_INDY: ea = ((RAM[b1] | RAM[(b1 + 1) & 0xFF] << 8) + cpu.y) & 0xFFFF; break;
        case M_REL: ea = (next + (b1 >= 128 ? b1 - 256 : b1)) & 0xFFFF; break;
        default: break;
        }
#define M()     (md == M_IMM ? b1 : rd(ea, pc))
#define WB(v)   do { unsigned v_ = (v); if (ea < 0x2000) RAM[ea & 0x7FF] = (u8)v_; else bus_write(ea, v_); } while (0)
#define BR(c)   do { if (c) { if (idle_loop(ea, pc)) rc_idle(); next = ea; } } while (0)
        switch (nm) {
        case O_LDA: cpu.a = M(); SETNZ(cpu.a); break;
        case O_LDX: cpu.x = M(); SETNZ(cpu.x); break;
        case O_LDY: cpu.y = M(); SETNZ(cpu.y); break;
        case O_STA: WB(cpu.a); break;
        case O_STX: WB(cpu.x); break;
        case O_STY: WB(cpu.y); break;
        case O_AND: cpu.a &= M(); SETNZ(cpu.a); break;
        case O_ORA: cpu.a |= M(); SETNZ(cpu.a); break;
        case O_EOR: cpu.a ^= M(); SETNZ(cpu.a); break;
        case O_ADC: case O_SBC:
            m = M();
            if (nm == O_SBC)
                m ^= 0xFF;
            t = cpu.a + m + cpu.c;
            cpu.v = (~(cpu.a ^ m) & (cpu.a ^ t) & 0x80) >> 7;
            cpu.c = t >> 8;
            cpu.a = t & 0xFF;
            SETNZ(cpu.a);
            break;
        case O_CMP: case O_CPX: case O_CPY:
            t = nm == O_CMP ? cpu.a : nm == O_CPX ? cpu.x : cpu.y;
            m = M();
            cpu.c = t >= m;
            SETNZ((t - m) & 0xFF);
            break;
        case O_BIT: m = M(); cpu.z = cpu.a & m; cpu.n = m; cpu.v = (m >> 6) & 1; break;
        case O_ASL: case O_LSR: case O_ROL: case O_ROR:
            m = md == M_ACC ? cpu.a : rd(ea, pc);
            switch (nm) {
            case O_ASL: t = m >> 7; m = (m << 1) & 0xFF; break;
            case O_LSR: t = m & 1; m >>= 1; break;
            case O_ROL: t = m >> 7; m = ((m << 1) | cpu.c) & 0xFF; break;
            default: t = m & 1; m = (m >> 1) | (cpu.c << 7); break;
            }
            cpu.c = t;
            if (md == M_ACC)
                cpu.a = m;
            else
                WB(m);
            SETNZ(m);
            break;
        case O_INC: m = (rd(ea, pc) + 1) & 0xFF; WB(m); SETNZ(m); break;
        case O_DEC: m = (rd(ea, pc) - 1) & 0xFF; WB(m); SETNZ(m); break;
        case O_INX: cpu.x = (cpu.x + 1) & 0xFF; SETNZ(cpu.x); break;
        case O_INY: cpu.y = (cpu.y + 1) & 0xFF; SETNZ(cpu.y); break;
        case O_DEX: cpu.x = (cpu.x - 1) & 0xFF; SETNZ(cpu.x); break;
        case O_DEY: cpu.y = (cpu.y - 1) & 0xFF; SETNZ(cpu.y); break;
        case O_TAX: cpu.x = cpu.a; SETNZ(cpu.x); break;
        case O_TAY: cpu.y = cpu.a; SETNZ(cpu.y); break;
        case O_TXA: cpu.a = cpu.x; SETNZ(cpu.a); break;
        case O_TYA: cpu.a = cpu.y; SETNZ(cpu.a); break;
        case O_TSX: cpu.x = cpu.s; SETNZ(cpu.x); break;
        case O_TXS: cpu.s = cpu.x; break;
        case O_PHA: PUSH(cpu.a); break;
        case O_PLA: cpu.a = PULL(); SETNZ(cpu.a); break;
        case O_PHP: PUSH(pack_p(0x10)); break;
        case O_PLP: pull_p(); break;
        case O_CLC: cpu.c = 0; break;
        case O_SEC: cpu.c = 1; break;
        case O_CLV: cpu.v = 0; break;
        case O_CLI: cpu.i = 0; break;
        case O_SEI: cpu.i = 1; break;
        case O_CLD: cpu.d = 0; break;
        case O_SED: cpu.d = 1; break;
        case O_NOP: break;
        case O_BPL: BR(!(cpu.n & 0x80)); break;
        case O_BMI: BR(cpu.n & 0x80); break;
        case O_BVC: BR(!cpu.v); break;
        case O_BVS: BR(cpu.v); break;
        case O_BCC: BR(!cpu.c); break;
        case O_BCS: BR(cpu.c); break;
        case O_BNE: BR(cpu.z); break;
        case O_BEQ: BR(!cpu.z); break;
        case O_JMP:
            if (md == M_IND) {
                next = rd(ea, pc) | rd((ea & 0xFF00) | ((ea + 1) & 0xFF), pc) << 8;
            } else if (ea == pc) {
                rc_idle();
                next = pc;
            } else {
                RcFn fn = rc_lookup(ea);
                if (fn) {
                    unsigned sj = cpu.s;
                    fn();
                    if (!after_native(sj + 0x100, 0, s_top, &next))   /* sj + 0x100: never "returned normally" */
                        return;
                    break;
                }
                next = ea;
            }
            break;
        case O_JSR: {
            RcFn fn;
            unsigned sj = cpu.s, ret = (pc + 2) & 0xFFFF;
            PUSH(ret >> 8);
            PUSH(ret & 0xFF);
            fn = rc_lookup(ea);
            if (fn) {
                fn();
                if (!after_native(sj, next, s_top, &next))
                    return;
            } else {
                next = ea;
            }
            break;
        }
        case O_RTS:
            m = PULL();
            m |= PULL() << 8;
            next = (m + 1) & 0xFFFF;
            if (cpu.s > s_top)
                return;
            break;
        case O_RTI:
            pull_p();
            m = PULL();
            m |= PULL() << 8;
            next = m;
            if (cpu.s > s_top)
                return;
            break;
        case O_BRK:
            t = (pc + 2) & 0xFFFF;
            PUSH(t >> 8);
            PUSH(t & 0xFF);
            PUSH(pack_p(0x10));
            cpu.i = 1;
            next = PRG[0x7FFE] | PRG[0x7FFF] << 8;
            break;
        default:
            rc_fault(pc, "illegal opcode");
            return;
        }
        pc = next;
    }
}
