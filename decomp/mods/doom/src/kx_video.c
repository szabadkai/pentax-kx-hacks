/* kx_video.c: Doom's frame -> the LCD video layer, faster than the launcher's present_rgb_palette (SIMULATION + camera).
 *
 * The launcher's present_rgb_palette (API v2) takes the video layer on the first call: 3 YCbCr frames of VFRAME bytes,
 * one block, Y 640 x 480 (stride 1280: only even rows are scanned), Cb / Cr 320 x 240 after it.  From then on this
 * file writes those frames itself and flips the layer registers the way the launcher does.  The conversion uses
 * pixel-PAIR tables (65536 words each: two source pixels -> Y0 Y0 Y1 Y1, and -> Cb0 Cb1 Cr0 Cr1), one pair of tables
 * per palette seen (Doom has 14: damage / bonus flashes), built on first use.  ~10 instructions per 4 pixels on luma
 * rows, ~20 on chroma rows, against the launcher's 32 / ~45.
 *
 * Anything unexpected (layer registers not as the launcher left them, the camera took the layer, out of memory)
 * -> the launcher's own present_rgb_palette for that frame.  The launcher still owns the layer: video_off() and the
 * exit restore it; poll_event() keeps the camera's screen timers stopped.
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "kxapp.h"
#include "kx_doom.h"
#include "app_font.h"

typedef unsigned long u32;
typedef unsigned short u16;
typedef unsigned char u8;

#define H(a)        (*(volatile u16 *)(a))
#define W(a)        (*(volatile u32 *)(a))
#define DC          0x40040000UL
#define V_MODE      (DC + 0x12)
#define V_Y         (DC + 0x18)
#define V_CB        (DC + 0x1C)
#define V_CR        (DC + 0x20)
#define V_YSTRIDE   (DC + 0x24)
#define V_CSTRIDE   (DC + 0x26)
#define V_MUTE      (DC + 0x28)
#define VW          640
#define VH          480
#define CPLANE      ((VW / 2) * (VH / 2))
#define VFRAME      (VW * VH + 2 * CPLANE)
#define NVBUF       3
#define NPAL        16

typedef struct {
    u32 pal[256];
    u32 *ylut, *clut;
} PalLut;

static PalLut pals[NPAL];
static int npal, nslots;        /* tables built / room for (one image-pool block: the launcher has 16 slots per app) */
static u32 *lutmem;
static PalLut *cur;
static u32 base;                /* physical address of frame 0; 0 = not attached */
static int attach_failed;
static unsigned long n_fast, n_nolut, n_moved, n_api;   /* frames by path (logged with the fps line) */
static char ov[16];             /* overlay text (top right), "" = none */

/* full-range BT.601, as the launcher's ycc() */
static u32 clamp8(long v)
{
    return v < 0 ? 0 : v > 255 ? 255 : (u32)v;
}

PalLut *kxv_lut_for(const u32 *pal)
{
    int i, j;
    PalLut *p;
    static u32 ylo[256], clo[256];
    u32 *yl, *cl, yh, ch, r, g, b, y, cb, cr;
    for (i = 0; i < npal; i++)
        if (memcmp(pals[i].pal, pal, sizeof(pals[i].pal)) == 0)
            return &pals[i];
    if (lutmem == 0) {                  /* Doom has 14 palettes; with less memory, fewer (the rest: launcher) */
        for (nslots = NPAL; nslots > 0 && (lutmem = (u32 *)kx_api->alloc(nslots * 2 * 65536UL * 4)) == 0; nslots /= 2)
            ;
        if (lutmem == 0)
            return 0;
    }
    if (npal == nslots)
        return 0;
    p = &pals[npal];
    p->ylut = (u32 *)kx_to8(lutmem) + (u32)npal * 2 * 65536UL;
    p->clut = p->ylut + 65536UL;
    memcpy(p->pal, pal, sizeof(p->pal));
    for (i = 0; i < 256; i++) {
        r = pal[i] >> 16 & 0xFF;
        g = pal[i] >> 8 & 0xFF;
        b = pal[i] & 0xFF;
        y = clamp8((long)(77 * r + 150 * g + 29 * b + 128) >> 8);
        cb = clamp8((long)(-43 * (long)r - 85 * (long)g + 128 * (long)b + 32896) >> 8);
        cr = clamp8((long)(128 * (long)r - 107 * (long)g - 21 * (long)b + 32896) >> 8);
        ylo[i] = y << 8 | y;
        clo[i] = cb << 16 | cr;
    }
    yl = p->ylut;
    cl = p->clut;
    for (i = 0; i < 256; i++) {
        yh = ylo[i] << 16;
        ch = clo[i] << 8;
        for (j = 0; j < 256; j++) {
            *yl++ = yh | ylo[j];
            *cl++ = ch | clo[j];
        }
    }
    npal++;
    return p;
}

/* frame index of a physical Y address, -1 = not one of ours */
static int frame_of(u32 y)
{
    u32 d = y - base;
    return (d % VFRAME) == 0 && d / VFRAME < NVBUF ? (int)(d / VFRAME) : -1;
}

/* after a launcher present: are the registers what the launcher sets up?  Then frame k is at Y - k * VFRAME for the
 * k the launcher just used (its first present shows frame 1; afterwards we only need base, which never moves). */
static void attach(void)
{
    u32 y = W(V_Y);
    if (H(V_YSTRIDE) != 2 * VW || H(V_CSTRIDE) != VW || W(V_CB) != y + VW * VH || W(V_CR) != y + VW * VH + CPLANE
        || (y & 0xFF) != 0) {
        kx_api->log("DOOM: video layer not as expected, using the launcher's present");
        base = 0;
        attach_failed = 1;
        return;
    }
    base = y - VFRAME;                  /* the launcher's first present_rgb_palette shows its frame 1 */
}

void kxv_convert(const u8 *src, u8 *f, const u32 *ylut, const u32 *clut)
{
    int p, x;
    u32 sy, prev = 0xFFFFFFFFUL, v, a, b;
    const u32 *s;
    u32 *yr, *cb, *cr;
    for (p = 0; p < VH / 2; p++) {
        sy = (u32)p * 200 / (VH / 2);
        yr = (u32 *)(f + (u32)p * 2 * VW);
        if (sy == prev) {               /* odd panel line repeating the source row above: copy its Y row */
            const u32 *up = yr - VW / 2;
            for (x = 0; x < VW / 4; x++)
                yr[x] = up[x];
            continue;
        }
        prev = sy;
        s = (const u32 *)(src + sy * 320);
        if (p & 1) {
            for (x = 0; x < 320 / 4; x++) {
                v = *s++;
                yr[0] = ylut[v >> 16];
                yr[1] = ylut[v & 0xFFFF];
                yr += 2;
            }
        } else {
            cb = (u32 *)(f + VW * VH + (u32)p * (VW / 2));
            cr = (u32 *)((u8 *)cb + CPLANE);
            for (x = 0; x < 320 / 4; x++) {
                v = *s++;
                yr[0] = ylut[v >> 16];
                yr[1] = ylut[v & 0xFFFF];
                yr += 2;
                a = clut[v >> 16];
                b = clut[v & 0xFFFF];
                *cb++ = (a & 0xFFFF0000UL) | b >> 16;
                *cr++ = a << 16 | (b & 0xFFFF);
            }
        }
    }
}

/* overlay text in the frame itself (Doom does not redraw every pixel every frame outside the level): font pixels 2 x 2
 * source pixels, white on a black box, top right */
void kxv_overlay(u8 *f)
{
    int n = (int)strlen(ov), w = n * 12 + 4, h = 18, x0 = 320 - w - 4, l0 = 4, p, i, r, k, ch;
    u8 *yr, *c;
    const unsigned char *g;
    if (n == 0)
        return;
    for (p = l0; p < l0 + h; p++) {
        memset(f + (u32)p * 2 * VW + 2 * x0, 16, 2 * w);
        if (!(p & 1)) {
            c = f + VW * VH + (u32)p * (VW / 2) + x0;
            memset(c, 128, w);
            memset(c + CPLANE, 128, w);
        }
    }
    for (i = 0; i < n; i++) {
        ch = (unsigned char)ov[i];
        if (ch < 0x20 || ch > 0x5F)
            ch = '?';
        g = app_font[ch - 0x20];
        for (r = 0; r < 7; r++)
            for (k = 0; k < 5; k++)
                if (g[r] & (0x10 >> k)) {
                    yr = f + (u32)(l0 + 2 + 2 * r) * 2 * VW + 2 * (x0 + 2 + 12 * i + 2 * k);
                    yr[0] = yr[1] = yr[2] = yr[3] = 235;
                    yr += 2 * VW;
                    yr[0] = yr[1] = yr[2] = yr[3] = 235;
                }
    }
}

void kxv_text(const char *s)
{
    strncpy(ov, s ? s : "", sizeof(ov) - 1);
}

/* Doom's 320 x 200 frame through pal (0x00RRGGBB); palette_changed: pal differs from the last call.
 * 1 = shown, 0 = no video layer (the caller falls back to the OSD). */
int kxv_present(const u8 *src, const u32 *pal, int palette_changed)
{
    int d, n;
    u32 y, phys;
    if (base == 0 || ((u32)src & 3) != 0) {
        n_api++;
        if (!kx_api->present_rgb_palette(src, pal, 320, 200))
            return 0;
        if (base == 0 && !attach_failed && ((u32)src & 3) == 0)
            attach();
        return 1;
    }
    if (palette_changed || cur == 0)
        cur = kxv_lut_for(pal);
    y = W(V_Y);
    d = frame_of(y);
    if (cur == 0 || d < 0) {            /* no table, or the camera moved the layer: the launcher handles this frame */
        if (cur == 0)
            n_nolut++;
        else
            n_moved++;
        return kx_api->present_rgb_palette(src, pal, 320, 200);
    }
    n_fast++;
    n = d == NVBUF - 1 ? 0 : d + 1;
    phys = base + (u32)n * VFRAME;
    kxv_convert(src, (u8 *)(phys | 0xC0000000UL), cur->ylut, cur->clut);
    kxv_overlay((u8 *)(phys | 0xC0000000UL));
    if (W(V_MUTE) & 0x80000000UL)
        W(V_MUTE) &= 0x7FFFFFFFUL;
    H(V_MODE) = H(V_MODE);              /* the firmware's flip order: mode, Y, Cb, Cr */
    W(V_Y) = phys;
    W(V_CB) = phys + VW * VH;
    W(V_CR) = phys + VW * VH + CPLANE;
    return 1;
}

/* "fast N nolut N moved N api N pal N" */
void kxv_stats(char *s)
{
    sprintf(s, "fast %lu nolut %lu moved %lu api %lu pal %d/%d", n_fast, n_nolut, n_moved, n_api, npal, nslots);
}

/* the layer was given back (video_off): attach again on the next present */
void kxv_reset(void)
{
    base = 0;
}

void kxv_done(void)
{
    if (lutmem)
        kx_api->free(lutmem);
    lutmem = 0;
    npal = nslots = 0;
    attach_failed = 0;
    cur = 0;
    base = 0;
}
