/* nes_ppu.c: the PPU, rendered once per frame (not per dot).
 *
 * The recompiled code does not count cycles, so mid-frame timing is modelled by events.  A frame has three phases:
 * VBL (vblank: the NMI's VRAM updates), TOP (rendering, before sprite 0 hits) and HIT (after the hit).  A $2002 poll
 * (the same instruction reading $2002 twice in a row, with no PPU write between) means the game waits for something
 * the frame has not reached yet: the phase moves on.  Past HIT the frame ends (nes_frame).  Scroll registers written
 * in HIT take effect on the line after sprite 0's hit, which the renderer finds from the actual pixels.
 */
#include "nes.h"

static u32 fb32[NES_W * NES_H / 4];
u8 *const nes_fb = (u8 *)fb32;

static u8 ciram[0x800], pal[32], oam[256];
static u8 *nt[4];
static u8 chr[0x2000];
static int chr_ram, vmirror;
static u32 chrdec32[512 * 16];          /* tile * 64 + row * 8 + column: 2-bit pixel (bytes; words for the bg) */
#define chrdec ((u8 *)chrdec32)

static unsigned ctrl, mask, oamaddr, t, v, fx, w, rbuf;
static unsigned vbl, s0_last;
enum { PH_VBL, PH_TOP, PH_HIT };
static int phase;
static unsigned last_pc;
static unsigned top_t, top_x, top_ctrl;
static int bot_full;
static unsigned bot_v;

static void decode_row(unsigned tile, unsigned row)
{
    unsigned lo = chr[tile * 16 + row], hi = chr[tile * 16 + row + 8], k;
    u8 *d = chrdec + tile * 64 + row * 8;
    for (k = 0; k < 8; k++)
        d[k] = (u8)(((lo >> (7 - k)) & 1) | (((hi >> (7 - k)) & 1) << 1));
}

void ppu_load_chr(const u8 *src, unsigned size)
{
    unsigned k;
    chr_ram = size == 0;
    for (k = 0; k < 0x2000; k++)
        chr[k] = src ? src[k] : 0;
    for (k = 0; k < 512 * 8; k++)
        decode_row(k >> 3, k & 7);
}

void ppu_set_mirroring(int vertical)
{
    vmirror = vertical;
    nt[0] = ciram;
    nt[1] = vertical ? ciram + 0x400 : ciram;
    nt[2] = vertical ? ciram : ciram + 0x400;
    nt[3] = ciram + 0x400;
}

void ppu_reset(void)
{
    unsigned k;
    for (k = 0; k < sizeof ciram; k++)
        ciram[k] = 0;
    for (k = 0; k < 32; k++)
        pal[k] = 0x0F;
    for (k = 0; k < 256; k++)
        oam[k] = 0xFF;
    ctrl = mask = oamaddr = t = v = fx = w = rbuf = 0;
    vbl = 1;
    s0_last = 0;
    phase = PH_VBL;
    last_pc = 0;
    ppu_set_mirroring(vmirror);
}

int ppu_nmi_enabled(void)
{
    return (ctrl & 0x80) != 0;
}

void ppu_new_frame(void)
{
    phase = PH_VBL;
    vbl = 1;
    last_pc = 0;
    bot_full = 0;
}

static void advance(void)
{
    if (phase == PH_VBL) {
        top_t = t;
        top_x = fx;
        top_ctrl = ctrl;
        phase = PH_TOP;
    } else if (phase == PH_TOP) {
        phase = PH_HIT;
    } else {
        nes_frame();            /* -> ppu_new_frame(): VBL, vblank flag set */
    }
}

static unsigned vram_read(unsigned a)
{
    a &= 0x3FFF;
    if (a < 0x2000)
        return chr[a];
    if (a < 0x3F00)
        return nt[(a >> 10) & 3][a & 0x3FF];
    a &= 0x1F;
    if ((a & 0x13) == 0x10)
        a &= 0x0F;
    return pal[a];
}

static void vram_write(unsigned a, unsigned val)
{
    a &= 0x3FFF;
    if (a < 0x2000) {
        if (chr_ram) {
            chr[a] = (u8)val;
            decode_row(a >> 4, a & 7);
        }
    } else if (a < 0x3F00) {
        nt[(a >> 10) & 3][a & 0x3FF] = (u8)val;
    } else {
        a &= 0x1F;
        if ((a & 0x13) == 0x10)
            a &= 0x0F;
        pal[a] = (u8)(val & 0x3F);
    }
}

unsigned ppu_read(unsigned reg, unsigned pc)
{
    unsigned r;
    switch (reg) {
    case 2:
        if (pc && pc == last_pc)
            advance();
        last_pc = pc;
        r = (vbl << 7) | ((phase == PH_HIT || (phase == PH_VBL && s0_last)) ? 0x40 : 0);
        vbl = 0;
        w = 0;
        return r;
    case 4:
        return oam[oamaddr];
    case 7: {
        unsigned a = v & 0x3FFF;
        if (a >= 0x3F00) {
            r = vram_read(a);
            rbuf = vram_read(a - 0x1000);
        } else {
            r = rbuf;
            rbuf = vram_read(a);
        }
        v = (v + ((ctrl & 4) ? 32 : 1)) & 0x7FFF;
        return r;
    }
    default:
        return 0;
    }
}

void ppu_write(unsigned reg, unsigned val)
{
    last_pc = 0;
    switch (reg) {
    case 0:
        ctrl = val;
        t = (t & ~0x0C00u) | ((val & 3) << 10);
        break;
    case 1:
        mask = val;
        break;
    case 3:
        oamaddr = val;
        break;
    case 4:
        oam[oamaddr] = (u8)val;
        oamaddr = (oamaddr + 1) & 0xFF;
        break;
    case 5:
        if (!w) {
            t = (t & ~0x1Fu) | (val >> 3);
            fx = val & 7;
        } else {
            t = (t & ~0x73E0u) | ((val & 7) << 12) | ((val & 0xF8) << 2);
        }
        w ^= 1;
        break;
    case 6:
        if (!w) {
            t = (t & 0x00FF) | ((val & 0x3F) << 8);
        } else {
            t = (t & 0x7F00) | val;
            v = t;
            if (phase == PH_HIT) {
                bot_full = 1;
                bot_v = v;
            }
        }
        w ^= 1;
        break;
    case 7:
        vram_write(v, val);
        v = (v + ((ctrl & 4) ? 32 : 1)) & 0x7FFF;
        break;
    }
}

void ppu_oam_dma(const u8 *page)
{
    unsigned k;
    for (k = 0; k < 256; k++)
        oam[(oamaddr + k) & 0xFF] = page[k];
}

/* ---- renderer ---- */

static u32 lb32[(256 + 16) / 4];        /* background line, 2-bit pixel | palette << 2, from fine-x 0 */
#define lb ((u8 *)lb32)
static u8 sl[256];                      /* sprite line: 0 = none, else 0x10 | pal << 2 | pixel, bit 7 = behind bg */
static u8 pal2[32];                     /* pal2[i] = colour of line value i (transparent -> backdrop) */
static u8 sp_n[NES_H], sp_list[NES_H][8];       /* sprites on each line, first 8 in OAM order */

/* 4 pixels per word: a pixel's palette bits are or-ed in where its 2-bit value is not 0 */
#define BGW(w)  ((w) | (pw & ((((w) | ((w) >> 1)) & 0x01010101UL) * 0xFF)))

static void bg_line(unsigned vv, unsigned c)
{
    unsigned fy = (vv >> 12) & 7, k;
    const u32 *base = chrdec32 + ((c & 0x10) ? 256 * 16 : 0) + fy * 2;
    u32 *o = lb32;
    for (k = 0; k < 33; k++) {
        const u8 *tbl = nt[(vv >> 10) & 3];
        unsigned tile = tbl[vv & 0x3FF];
        unsigned at = tbl[0x3C0 | ((vv >> 4) & 0x38) | ((vv >> 2) & 7)];
        u32 pw = (u32)(((at >> (((vv >> 4) & 4) | (vv & 2))) & 3) << 2) * 0x01010101UL;
        const u32 *p = base + tile * 16;
        u32 w0 = p[0], w1 = p[1];
        o[0] = BGW(w0);
        o[1] = BGW(w1);
        o += 2;
        if ((vv & 0x1F) == 31)
            vv = (vv & ~0x1Fu) ^ 0x400;
        else
            vv++;
    }
}

static void sprite_buckets(void)
{
    unsigned h = (ctrl & 0x20) ? 16 : 8, i, y;
    for (y = 0; y < NES_H; y++)
        sp_n[y] = 0;
    for (i = 0; i < 64; i++) {
        unsigned top = oam[i * 4] + 1u, end = top + h;
        if (end > NES_H)
            end = NES_H;
        for (y = top; y < end; y++)
            if (sp_n[y] < 8)
                sp_list[y][sp_n[y]++] = (u8)i;
    }
}

/* sprites on line y -> sl; returns 1 if sprite 0 hit on this line */
static int sprite_line(unsigned y, unsigned bgx, int check_s0)
{
    unsigned h = (ctrl & 0x20) ? 16 : 8, n = sp_n[y], q, j;
    int hit = 0;
    for (j = 0; j < 256; j++)
        sl[j] = 0;
    for (q = 0; q < n; q++) {
        unsigned i = sp_list[y][q];
        const u8 *s = oam + i * 4;
        unsigned row = y - (s[0] + 1u), tile = s[1], at = s[2], x = s[3], tb;
        const u8 *p;
        if (at & 0x80)
            row = h - 1 - row;
        if (h == 16) {
            tb = (tile & 1) ? 256 : 0;
            tile &= 0xFE;
            if (row >= 8) {
                tile++;
                row -= 8;
            }
        } else {
            tb = (ctrl & 8) ? 256 : 0;
        }
        p = chrdec + (tb + tile) * 64 + row * 8;
        for (j = 0; j < 8; j++) {
            unsigned px = x + j, c = p[(at & 0x40) ? 7 - j : j];
            if (px > 255)
                break;
            if (!c || (px < 8 && !(mask & 4)))
                continue;
            if (i == 0 && check_s0 && px != 255 && (mask & 8) && (lb[px + bgx] & 3) && (px >= 8 || (mask & 2)))
                hit = 1;
            if (!sl[px])
                sl[px] = (u8)(0x10 | ((at & 3) << 2) | c | ((at & 0x20) ? 0x80 : 0));
        }
    }
    return hit;
}

void ppu_render(void)
{
    unsigned vv, x, c, y, k;
    int split = phase == PH_HIT, hit_line = -1, s0 = 0;
    u8 *out = nes_fb;
    if (!(mask & 0x18)) {
        for (k = 0; k < NES_W * NES_H; k++)
            nes_fb[k] = pal[0];
        s0_last = 0;
        return;
    }
    for (k = 0; k < 32; k++)
        pal2[k] = pal[(k & 3) ? k : 0];
    if (mask & 0x10)
        sprite_buckets();
    if (phase >= PH_TOP) {
        vv = top_t;
        x = top_x;
        c = top_ctrl;
    } else {
        vv = t;
        x = fx;
        c = ctrl;
    }
    for (y = 0; y < NES_H; y++) {
        const u8 *b;
        if (split && hit_line >= 0 && (int)y == hit_line + 1) {
            if (bot_full)
                vv = bot_v;
            else
                vv = (vv & ~0x041Fu) | (t & 0x041F);
            x = fx;
            c = ctrl;
        }
        if (mask & 8) {
            bg_line(vv, c);
            if (!(mask & 2))
                for (k = 0; k < 8; k++)
                    lb[x + k] = 0;
        } else {
            for (k = 0; k < (256 + 16) / 4; k++)
                lb32[k] = 0;
        }
        b = lb + x;
        if ((mask & 0x10) && sp_n[y]) {
            if (sprite_line(y, x, hit_line < 0) && hit_line < 0) {
                hit_line = (int)y;
                s0 = 1;
            }
            for (k = 0; k < 256; k++) {
                unsigned s = sl[k], bp = b[k];
                out[k] = (s && (!(s & 0x80) || !(bp & 3))) ? pal[s & 0x1F] : pal2[bp];
            }
        } else {
            for (k = 0; k < 256; k += 4) {
                out[k] = pal2[b[k]];
                out[k + 1] = pal2[b[k + 1]];
                out[k + 2] = pal2[b[k + 2]];
                out[k + 3] = pal2[b[k + 3]];
            }
        }
        out += 256;
        /* next line: fine y / coarse y */
        if ((vv & 0x7000) != 0x7000) {
            vv += 0x1000;
        } else {
            unsigned cy = (vv & 0x3E0) >> 5;
            vv &= ~0x7000u;
            if (cy == 29) {
                cy = 0;
                vv ^= 0x800;
            } else if (cy == 31) {
                cy = 0;
            } else {
                cy++;
            }
            vv = (vv & ~0x3E0u) | (cy << 5);
        }
    }
    s0_last = (unsigned)s0;
}
