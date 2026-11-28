/* kx_nes.c: the K-x front end of the NES runtime (SIMULATION ONLY until the user decides otherwise).
 *
 * Built into DOOM.BIN, the file the launcher loads from the card (mods/doom/loader), together with Doom's cache
 * stage (kx_cache.c: it calls kxdoom_core = this file's entry through the cached view), libc (kx_libc.c) and the
 * shutter guard (kx_shutter.c).  The game: the user's own ROM at C:\APP\GAME.NES; the recompiled code in this build
 * was generated from one ROM (rc_rom_crc), any other ROM runs in the interpreter.
 *
 * Video: the launcher's present_rgb_palette takes the video layer on the first frame (as for Doom); then this file
 * writes the launcher's 3 YCbCr frames itself: 640 x 480 Y (only even rows scanned = 240 panel lines), Cb / Cr
 * 320 x 240.  NES line y = panel line y.  LV switches between 4:3 (256 -> 640 luma, the TV look) and pixel (256 ->
 * 512, square pixels, black side bars).  GREEN: frame-rate readout.  Frame pacing: 60 Hz from the 1 ms tick; when
 * late, up to 2 frames in a row are run without rendering.  Sound: the APU's frames go into a FIFO that Doom's
 * kx_audio.c pulls from (ka_stream) when it mixes a buffer; e-dial = volume.  The readout: frames drawn / game frames per second.
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "kxapp.h"
#include "kx_doom.h"
#include "app_font.h"
#include "nes.h"
#include "kx_audio.h"

#define GAME_PATH   "C:\\APP\\GAME.NES"
#define HW(a)       (*(volatile unsigned short *)(a))
#define WW(a)       (*(volatile u32 *)(a))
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

/* NES palette (2C02, commonly used values), 0x00RRGGBB */
static const u32 nes_rgb[64] = {
    0x545454, 0x001E74, 0x081090, 0x300088, 0x440064, 0x5C0030, 0x540400, 0x3C1800, 0x202A00, 0x083A00, 0x004000,
    0x003C00, 0x00323C, 0x000000, 0x000000, 0x000000, 0x989698, 0x084CC4, 0x3032EC, 0x5C1EE4, 0x8814B0, 0xA01464,
    0x982220, 0x783C00, 0x545A00, 0x287200, 0x087C00, 0x007628, 0x006678, 0x000000, 0x000000, 0x000000, 0xECEEEC,
    0x4C9AEC, 0x787CEC, 0xB062EC, 0xE454EC, 0xEC58B4, 0xEC6A64, 0xD48820, 0xA0AA00, 0x74C400, 0x4CD020, 0x38CC6C,
    0x38B4CC, 0x3C3C3C, 0x000000, 0x000000, 0xECEEEC, 0xA8CCEC, 0xBCBCEC, 0xD4B2EC, 0xECAEEC, 0xECAED4, 0xECB4B0,
    0xE4C490, 0xCCD278, 0xB4DE78, 0xA8E290, 0x98E2B4, 0xA0D6E4, 0xA0A2A0, 0x000000, 0x000000
};

static unsigned long pal256[256];       /* the launcher API type */
static u8 ytab[64], cbtab[64], crtab[64];
static u32 *ylut, *clut;                /* pixel-pair tables (2 x 64 K words), through the cached view */
static u32 *qa, *qb, *qc, *qd;          /* 4:3 luma words from 2 NES colours (4 x 4 K words): aaab, bccc, ddee, egg0 */
static u32 vbase;                       /* physical address of video frame 0; 0 = not attached */
static int video_failed, use_osd, mode43 = 1, show_fps = 1, borders_dirty = 3;
static char ov[16];
static unsigned long t_due3, ov_t0, ov_frames, ov_drawn, n_skipped;   /* t_due3: next frame due, in 1/3 ms */
static int skip_run, menu_down;
static int sound_ok, gain = 4, last_sample;    /* gain 0..8, 4 = as rendered */
static unsigned long ov_vol_until;
static unsigned long menu_t0;
static u8 *rom;

static u32 clamp8(long v)
{
    return v < 0 ? 0 : v > 255 ? 255 : (u32)v;
}

static int tables(void)
{
    int i, j;
    static u32 ylo[64], clo[64];
    for (i = 0; i < 256; i++)
        pal256[i] = nes_rgb[i & 63];
    for (i = 0; i < 64; i++) {
        u32 r = nes_rgb[i] >> 16 & 0xFF, g = nes_rgb[i] >> 8 & 0xFF, b = nes_rgb[i] & 0xFF;
        ytab[i] = (u8)clamp8((long)(77 * r + 150 * g + 29 * b + 128) >> 8);
        cbtab[i] = (u8)clamp8((long)(-43 * (long)r - 85 * (long)g + 128 * (long)b + 32896) >> 8);
        crtab[i] = (u8)clamp8((long)(128 * (long)r - 107 * (long)g - 21 * (long)b + 32896) >> 8);
        ylo[i] = (u32)ytab[i] << 8 | ytab[i];
        clo[i] = (u32)cbtab[i] << 16 | crtab[i];
    }
    ylut = (u32 *)malloc(2 * 65536UL * 4 + 4 * 4096UL * 4);  /* >= 128 KB: its own image-pool block, cached view */
    if (ylut == 0)
        return 0;
    qa = ylut + 2 * 65536UL;
    qb = qa + 4096;
    qc = qb + 4096;
    qd = qc + 4096;
    for (i = 0; i < 64; i++)
        for (j = 0; j < 64; j++) {
            u32 a = ytab[i], b = ytab[j];
            qa[i << 6 | j] = a << 24 | a << 16 | a << 8 | b;
            qb[i << 6 | j] = a << 24 | b << 16 | b << 8 | b;
            qc[i << 6 | j] = a << 24 | a << 16 | b << 8 | b;
            qd[i << 6 | j] = a << 24 | b << 16 | b << 8;
        }
    clut = ylut + 65536UL;
    for (i = 0; i < 256; i++)
        for (j = 0; j < 256; j++) {
            ylut[i << 8 | j] = ylo[i & 63] << 16 | ylo[j & 63];
            clut[i << 8 | j] = clo[i & 63] << 8 | clo[j & 63];
        }
    return 1;
}

static int frame_of(u32 y)
{
    u32 d = y - vbase;
    return (d % VFRAME) == 0 && d / VFRAME < NVBUF ? (int)(d / VFRAME) : -1;
}

static void attach(void)
{
    u32 y = WW(V_Y);
    if (HW(V_YSTRIDE) != 2 * VW || HW(V_CSTRIDE) != VW || WW(V_CB) != y + VW * VH || WW(V_CR) != y + VW * VH + CPLANE
        || (y & 0xFF) != 0) {
        kx_api->log("NES: video layer not as expected, using the launcher's present");
        video_failed = 1;
        return;
    }
    vbase = y - VFRAME;
}

/* 256 x 240 -> 512 luma centred (2 luma, 1 chroma sample per NES pixel) */
static void conv_pixel(const u8 *src, u8 *f)
{
    int p, x;
    for (p = 0; p < 240; p++) {
        const u32 *s = (const u32 *)(src + p * 256);
        u32 *yr = (u32 *)(f + (u32)p * 2 * VW + 64), v, a, b;
        if (p & 1) {
            for (x = 0; x < 64; x++) {
                v = *s++;
                yr[0] = ylut[v >> 16];
                yr[1] = ylut[v & 0xFFFF];
                yr += 2;
            }
        } else {
            u32 *cb = (u32 *)(f + VW * VH + (u32)p * (VW / 2) + 32), *cr = (u32 *)((u8 *)cb + CPLANE);
            for (x = 0; x < 64; x++) {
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

/* 256 x 240 -> 640 luma (4 NES pixels -> 10 luma, 5 chroma: a a a b b c c c d d / a a b c d), built as whole words
 * (the video frames are uncached: 5 word stores per 8 pixels instead of 20 byte stores).  ST4 stores the 4 bytes in
 * memory order (big-endian word on the FR; KX_LE_TEST: byte by byte, for the host test). */
#ifdef KX_LE_TEST
#define ST4(p, w)   do { u32 w_ = (w); u8 *p_ = (u8 *)(p); p_[0] = (u8)(w_ >> 24); p_[1] = (u8)(w_ >> 16); \
                         p_[2] = (u8)(w_ >> 8); p_[3] = (u8)w_; } while (0)
#else
#define ST4(p, w)   (*(u32 *)(p) = (w))
#endif
#define B4(a, b, c, d)  ((u32)(a) << 24 | (u32)(b) << 16 | (u32)(c) << 8 | (u32)(d))

static void conv_43(const u8 *src, u8 *f)
{
    int p, x;
    for (p = 0; p < 240; p++) {
        const u8 *s = src + p * 256;    /* NES colours, always 0..63 (palette writes are masked) */
        u32 *y = (u32 *)(f + (u32)p * 2 * VW);
        for (x = 0; x < 32; x++, s += 8, y += 5) {
            unsigned s1 = s[1], s4 = s[4], s6 = s[6];
            ST4(y, qa[s[0] << 6 | s1]);
            ST4(y + 1, qb[s1 << 6 | s[2]]);
            ST4(y + 2, qc[s[3] << 6 | s4]);
            ST4(y + 3, qd[s4 << 6 | s[5]] | ytab[s6]);
            ST4(y + 4, qc[s6 << 6 | s[7]]);
        }
        if (!(p & 1)) {
            u32 *cb = (u32 *)(f + VW * VH + (u32)p * (VW / 2)), *cr = (u32 *)((u8 *)cb + CPLANE);
            s = src + p * 256;
            for (x = 0; x < 16; x++, s += 16, cb += 5, cr += 5) {
                ST4(cb, B4(cbtab[s[0]], cbtab[s[0]], cbtab[s[1]], cbtab[s[2]]));
                ST4(cb + 1, B4(cbtab[s[3]], cbtab[s[4]], cbtab[s[4]], cbtab[s[5]]));
                ST4(cb + 2, B4(cbtab[s[6]], cbtab[s[7]], cbtab[s[8]], cbtab[s[8]]));
                ST4(cb + 3, B4(cbtab[s[9]], cbtab[s[10]], cbtab[s[11]], cbtab[s[12]]));
                ST4(cb + 4, B4(cbtab[s[12]], cbtab[s[13]], cbtab[s[14]], cbtab[s[15]]));
                ST4(cr, B4(crtab[s[0]], crtab[s[0]], crtab[s[1]], crtab[s[2]]));
                ST4(cr + 1, B4(crtab[s[3]], crtab[s[4]], crtab[s[4]], crtab[s[5]]));
                ST4(cr + 2, B4(crtab[s[6]], crtab[s[7]], crtab[s[8]], crtab[s[8]]));
                ST4(cr + 3, B4(crtab[s[9]], crtab[s[10]], crtab[s[11]], crtab[s[12]]));
                ST4(cr + 4, B4(crtab[s[12]], crtab[s[13]], crtab[s[14]], crtab[s[15]]));
            }
        }
    }
}

static void borders(u8 *f)
{
    int p;
    for (p = 0; p < 240; p++) {
        memset(f + (u32)p * 2 * VW, 0, 64);
        memset(f + (u32)p * 2 * VW + 576, 0, 64);
        if (!(p & 1)) {
            u8 *c = f + VW * VH + (u32)p * (VW / 2);
            memset(c, 128, 32);
            memset(c + 288, 128, 32);
            memset(c + CPLANE, 128, 32);
            memset(c + CPLANE + 288, 128, 32);
        }
    }
}

/* frame-rate text, top right, font pixels 2 x 2 */
static void overlay(u8 *f)
{
    int n = (int)strlen(ov), w = n * 12 + 4, x0 = 320 - w - 4, p, i, r, k;
    if (n == 0)
        return;
    for (p = 4; p < 22; p++) {
        memset(f + (u32)p * 2 * VW + 2 * x0, 16, 2 * w);
        if (!(p & 1)) {
            u8 *c = f + VW * VH + (u32)p * (VW / 2) + x0;
            memset(c, 128, w);
            memset(c + CPLANE, 128, w);
        }
    }
    for (i = 0; i < n; i++) {
        int ch = (unsigned char)ov[i];
        const unsigned char *g;
        if (ch < 0x20 || ch > 0x5F)
            ch = '?';
        g = app_font[ch - 0x20];
        for (r = 0; r < 7; r++)
            for (k = 0; k < 5; k++)
                if (g[r] & (0x10 >> k)) {
                    u8 *y = f + (u32)(6 + 2 * r) * 2 * VW + 2 * (x0 + 2 + 12 * i + 2 * k);
                    y[0] = y[1] = y[2] = y[3] = 235;
                    y += 2 * VW;
                    y[0] = y[1] = y[2] = y[3] = 235;
                }
    }
}

static void present(const u8 *fb)
{
    int d, nb;
    u32 phys;
    u8 *f;
    if (use_osd) {
        int y;
        for (y = 0; y < 240; y++)
            memcpy(kx_api->fb + y * KX_FB_W + 32, fb + y * 256, 256);
        kx_api->present();
        return;
    }
    if (vbase == 0 || ylut == 0) {
        if (!kx_api->present_rgb_palette(fb, pal256, 256, 240)) {
            static const unsigned char black[3] = {0, 0, 0};
            unsigned char rgb[64 * 3];
            int i;
            for (i = 0; i < 64; i++) {
                rgb[3 * i] = (unsigned char)(nes_rgb[i] >> 16);
                rgb[3 * i + 1] = (unsigned char)(nes_rgb[i] >> 8);
                rgb[3 * i + 2] = (unsigned char)nes_rgb[i];
            }
            kx_api->set_palette(rgb, 0, 64);
            kx_api->set_palette(black, 64, 1);
            memset(kx_api->fb, 64, KX_FB_W * KX_FB_H);
            use_osd = 1;
            kx_api->log("NES: video layer not available, OSD colours");
            return;
        }
        if (vbase == 0 && !video_failed)
            attach();
        return;
    }
    d = frame_of(WW(V_Y));
    if (d < 0) {                        /* the camera moved the layer: the launcher handles this frame */
        kx_api->present_rgb_palette(fb, pal256, 256, 240);
        return;
    }
    nb = d == NVBUF - 1 ? 0 : d + 1;
    phys = vbase + (u32)nb * VFRAME;
    f = (u8 *)(phys | 0xC0000000UL);
    if (mode43) {
        conv_43(fb, f);
    } else {
        if (borders_dirty) {
            borders(f);
            borders_dirty--;
        }
        conv_pixel(fb, f);
    }
    overlay(f);
    if (WW(V_MUTE) & 0x80000000UL)
        WW(V_MUTE) &= 0x7FFFFFFFUL;
    HW(V_MODE) = HW(V_MODE);            /* the firmware's flip order: mode, Y, Cb, Cr */
    WW(V_Y) = phys;
    WW(V_CB) = phys + VW * VH;
    WW(V_CR) = phys + VW * VH + CPLANE;
}

/* ---- input ---- */
#define BIT(k)  (1UL << (k))

static unsigned pad_from_keys(unsigned long h)
{
    unsigned p = 0;
    if (h & (BIT(KX_K_OK) | BIT(KX_K_HALF) | BIT(KX_K_FULL)))
        p |= 0x01;                      /* A */
    if (h & (BIT(KX_K_AF) | BIT(KX_K_AV)))
        p |= 0x02;                      /* B */
    if (h & BIT(KX_K_PLAY))
        p |= 0x04;                      /* Select */
    if (h & BIT(KX_K_INFO))
        p |= 0x08;                      /* Start */
    if (h & BIT(KX_K_UP))
        p |= 0x10;
    if (h & BIT(KX_K_DOWN))
        p |= 0x20;
    if (h & BIT(KX_K_LEFT))
        p |= 0x40;
    if (h & BIT(KX_K_RIGHT))
        p |= 0x80;
    if ((p & 0x30) == 0x30)             /* the pad cannot press both; a 4-way rocker should not either */
        p &= ~0x30u;
    if ((p & 0xC0) == 0xC0)
        p &= ~0xC0u;
    return p;
}

void kx_check_quit(void)
{
    if (kx_api->should_quit())
        exit(0);
}

static void events(void)
{
    KxEvent e;
    kx_check_quit();
    while (kx_api->poll_event(&e)) {
        int pr = e.type == KX_EV_PRESS;
        switch (e.key) {
        case KX_K_POWER:
            exit(0);
        case KX_K_MENU:
            if (pr) {
                menu_down = 1;
                menu_t0 = kx_api->ticks_ms();
            } else {
                menu_down = 0;
            }
            break;
        case KX_K_LV:
            if (pr) {
                mode43 = !mode43;
                borders_dirty = NVBUF;
            }
            break;
        case KX_K_DIAL_L:
        case KX_K_DIAL_R:
            gain += e.key == KX_K_DIAL_R ? 1 : -1;
            gain = gain < 0 ? 0 : gain > 8 ? 8 : gain;
            sprintf(ov, "VOL %d", gain);
            ov_vol_until = kx_api->ticks_ms() + 1500;
            break;
        case KX_K_GREEN:
            if (pr) {
                show_fps = !show_fps;
                if (!show_fps)
                    ov[0] = 0;
            }
            break;
        default:
            break;
        }
    }
    kx_shutter_keep();
    if (menu_down && kx_api->ticks_ms() - menu_t0 >= 1000) {
        kx_api->log("NES: MENU held, quit");
        exit(0);
    }
    nes_pad = pad_from_keys(kx_api->keys_held());
}

/* ---- sound ---- */
#define FIFO    4096                    /* samples, a power of 2 */
static short fifo[FIFO];
static unsigned f_head, f_tail;         /* [tail, head) queued */

void plat_audio(const short *s, int n)
{
    int k;
    for (k = 0; k < n; k++) {
        if (f_head - f_tail >= FIFO)    /* the speaker is behind: drop the oldest */
            f_tail++;
        fifo[f_head++ & (FIFO - 1)] = s[k];
    }
}

static void fill(int *mix, int n)
{
    int k;
    for (k = 0; k < n; k++) {
        if (f_tail != f_head)
            last_sample = fifo[f_tail++ & (FIFO - 1)] * gain / 4;
        mix[k] += last_sample;          /* ran dry: hold the level (no click) */
    }
}

/* ---- platform hooks ---- */

void plat_frame(const u8 *fb)
{
    unsigned long now;
    if (!nes_skip_render) {
        present(fb);
        ov_drawn++;
    }
    events();
    now = kx_api->ticks_ms();
    t_due3 += 50;                       /* 16.67 ms */
    if (now * 3 + 300 < t_due3 || now * 3 > t_due3 + 300) /* far off (start, a stall): resynchronise */
        t_due3 = now * 3;
    if (now * 3 + 3 < t_due3) {
        kx_api->sleep_ms((t_due3 - now * 3) / 3);
        skip_run = 0;
        nes_skip_render = 0;
    } else if (now * 3 > t_due3 + 25 && skip_run < 2) {     /* more than half a frame late: skip the next render */
        skip_run++;
        n_skipped++;
        nes_skip_render = 1;
    } else {
        skip_run = 0;
        nes_skip_render = 0;
    }
    if (sound_ok)
        ka_pump();
    ov_frames++;
    if (now - ov_t0 >= 1000 && now >= ov_vol_until) {
        if (!show_fps)
            ov[0] = 0;
        if (show_fps)
            sprintf(ov, "%lu/%lu FPS", (ov_drawn * 1000 + 500) / (now - ov_t0), (ov_frames * 1000 + 500) / (now - ov_t0));
        ov_t0 = now;
        ov_frames = ov_drawn = 0;
    }
}

void plat_log(const char *s)
{
    char line[96];
    sprintf(line, "NES: %.88s", s);
    kx_api->log(line);
}


/* ---- text screens (OSD layer, 5x7 font) ---- */
static void text(int x, int y, const char *s, int c, int n)
{
    int ch, r, k;
    const unsigned char *g;
    for (; *s && n > 0; s++, n--, x += 6) {
        ch = (unsigned char)*s;
        if (ch >= 'a' && ch <= 'z')
            ch -= 32;
        if (ch < 0x20 || ch > 0x5F)
            ch = '?';
        g = app_font[ch - 0x20];
        for (r = 0; r < 7; r++)
            for (k = 0; k < 5; k++)
                if (g[r] & (0x10 >> k))
                    kx_api->fb[(y + r) * KX_FB_W + x + k] = (unsigned char)c;
    }
}

void kx_message(const char *title, const char *msg, int wait)
{
    static const unsigned char rgb[4 * 3] = {0, 0, 0, 255, 255, 255, 220, 40, 30, 120, 120, 120};
    int y = 24, n, brk, j;
    const char *p = msg;
    KxEvent e;
    kx_api->video_off();
    vbase = 0;
    kx_api->set_palette(rgb, 0, 4);
    memset(kx_api->fb, 0, KX_FB_W * KX_FB_H);
    for (j = 0; j < 14; j++)
        memset(kx_api->fb + j * KX_FB_W, 2, KX_FB_W);
    text(4, 4, title, 1, 52);
    kx_api->log(msg);
    while (*p && y < KX_FB_H - 30) {
        while (*p == ' ')
            p++;
        for (n = 0, brk = -1; p[n] && p[n] != '\n' && n < 52; n++)
            if (p[n] == ' ')
                brk = n;
        if (p[n] && p[n] != '\n' && brk > 0)
            n = brk;
        text(4, y, p, 1, n);
        p += n;
        if (*p == '\n')
            p++;
        y += 10;
    }
    if (wait)
        text(4, KX_FB_H - 12, "PRESS ANY KEY TO RETURN TO THE CAMERA", 3, 52);
    kx_api->present();
    if (!wait)
        return;
    while (kx_api->poll_event(&e))
        ;
    for (;;) {
        if (kx_api->should_quit())
            return;
        if (kx_api->poll_event(&e) && e.type == KX_EV_PRESS && e.key != KX_K_AV)
            return;
        kx_api->sleep_ms(20);
    }
}

/* ---- entry ---- */
static void cleanup(void)
{
    if (sound_ok)
        ka_done();                      /* stop the audio unit before its buffers are freed */
    kx_shutter_unblock();
    kx_dcache_evict();                  /* before anything is given back (kx_cache.c) */
    kx_api->video_off();
    kx_files_done();
    kx_heap_done();
}

int kxdoom_core(const KxApi *api)
{
    FILE *f;
    long n;
    int r;
    char msg[120];
    kx_api = api;
    if (api->version < 2 || api->size < sizeof(KxApi)) {
        api->log("NES: app API too old (needs version 2)");
        return 1;
    }
    if (setjmp(kx_exit_jmp) != 0) {
        if (sound_ok) {
            ka_stats_t st;
            ka_stats(&st);
            sprintf(msg, "NES: audio %lu buffers, %lu callbacks, %lu underruns%s", st.buffers, st.callbacks,
                    st.underruns, st.polling ? ", polling" : "");
            kx_api->log(msg);
        }
        cleanup();
        sprintf(msg, "NES: exit, %lu frames, %lu renders skipped", nes_frames, n_skipped);
        kx_api->log(msg);
        return kx_exit_code;
    }
    sprintf(msg, "NES: start, kxdoom_main at 0x%lx", (unsigned long)kxdoom_main);   /* for the sim profiler */
    kx_api->log(msg);
    kx_shutter_block();
    if (!kx_heap_init() || !tables()) {
        kx_message("NES", "OUT OF MEMORY.", 1);
        exit(1);
    }
    f = fopen(GAME_PATH, "rb");
    if (f == 0) {
        kx_message("NES", "NO GAME: COPY YOUR OWN NES ROM (NROM, .NES FILE) TO THE CARD AS APP\\GAME.NES.", 1);
        exit(1);
    }
    fseek(f, 0, SEEK_END);
    n = ftell(f);
    fseek(f, 0, SEEK_SET);
    rom = (u8 *)malloc(n > 0 ? (size_t)n : 1);
    if (rom == 0 || n < 16 || fread(rom, 1, (size_t)n, f) != (size_t)n) {
        fclose(f);
        kx_message("NES", "COULD NOT READ APP\\GAME.NES.", 1);
        exit(1);
    }
    fclose(f);
    r = nes_load(rom, (u32)n);
    if (r) {
        sprintf(msg, "APP\\GAME.NES: %s.", r == 2 ? "MAPPER NOT SUPPORTED (ONLY NROM)" : "NOT A VALID .NES FILE");
        kx_message("NES", msg, 1);
        exit(1);
    }
    sound_ok = ka_init(kx_api, 3);      /* driver level 3, as Doom */
    if (sound_ok)
        ka_stream(fill);
    sprintf(msg, "NES: %ld byte ROM, %s", n, rc_force_interp ? "interpreter (not the recompiled ROM)" : "recompiled");
    kx_api->log(msg);
    ov_t0 = kx_api->ticks_ms();
    t_due3 = ov_t0 * 3;
    nes_reset();                        /* returns only through exit() */
    exit(0);
    return 0;
}
