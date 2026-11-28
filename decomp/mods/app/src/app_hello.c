/* @fw code  0x10708000 */
/* @fw const 0x1070C000 */
/* app_hello: the first K-x app.  SIMULATION ONLY.
 * "HELLO K-X", a square moved by the 4-way pad (OK changes its colour, the e-dial its size), tick / FPS / frame
 * counters, the last key event, the first line of C:\APP\HELLO.TXT from the SD card, and a 240-colour strip (shown as
 * the camera's nearest colours).  MENU returns to the camera.
 * API version 2: INFO = video-layer demo (a 320 x 200 plasma in full colour with a cycling pink / magenta palette, OK =
 * a red "damage" flash, FPS overlay on the OSD; INFO again = back); PLAY = palette camera test (hypothesis B: the left
 * box is magenta if the camera accepts a palette write made with the OSD layer off, black if not; the right box is the
 * nearest camera colour for comparison).
 * It uses only the KxApi table (kxapp.h): no firmware address appears here.  No static data may be written
 * (the mod build has no RAM sections), so all state lives on the app task's stack.
 */
#include "kxapp.h"
#include "app_font.h"

typedef unsigned char u8;
typedef unsigned long u32;

#define C_BLACK  0
#define C_BG     1
#define C_WHITE  2
#define C_GREY   3
#define C_SQ0    4              /* 4..9: square colours */
#define C_TITLE  10
#define C_TEST   12             /* palette test: the camera's slot 01, rewritten */
#define C_REF    13             /* palette test: magenta through the camera's own palette */
#define C_CLEAR  15             /* see-through to the video layer */
#define C_RAMP   16             /* 16..255: colour strip */
#define PW       320            /* plasma */
#define PH       200

static const u8 base_pal[11][3] = {
    {0, 0, 0}, {16, 24, 72}, {255, 255, 255}, {150, 150, 160}, {255, 220, 0}, {255, 64, 48},
    {64, 220, 64}, {64, 200, 255}, {255, 80, 220}, {255, 150, 32}, {255, 180, 60}
};

static const char *const key_names[KX_K_COUNT] = {
    "?", "UP", "DOWN", "LEFT", "RIGHT", "OK", "MENU", "INFO", "PLAY", "AV", "ERASE", "GREEN", "LV", "AF",
    "HALF", "FULL", "DIAL-", "DIAL+", "POWER"
};

static void fill(u8 *fb, int x, int y, int w, int h, int c)
{
    int i, j;
    if (x < 0) { w += x; x = 0; }
    if (y < 0) { h += y; y = 0; }
    if (x + w > KX_FB_W) w = KX_FB_W - x;
    if (y + h > KX_FB_H) h = KX_FB_H - y;
    for (j = 0; j < h; j++) {
        u8 *p = fb + (y + j) * KX_FB_W + x;
        for (i = 0; i < w; i++)
            p[i] = (u8)c;
    }
}

/* 5x7 glyphs in a 6x9 cell, scaled by s */
static int text(u8 *fb, int x, int y, const char *str, int c, int s)
{
    int ch, r, k;
    const u8 *g;
    for (; *str; str++, x += 6 * s) {
        ch = (u8)*str;
        if (ch >= 'a' && ch <= 'z')
            ch -= 32;
        if (ch < 0x20 || ch > 0x5F)
            ch = '?';
        g = app_font[ch - 0x20];
        for (r = 0; r < 7; r++)
            for (k = 0; k < 5; k++)
                if (g[r] & (0x10 >> k))
                    fill(fb, x + k * s, y + r * s, s, s, c);
    }
    return x;
}

/* append the decimal value of v to buf at *n */
static void putnum(char *buf, int *n, u32 v)
{
    char t[12];
    int k = 0;
    do {
        t[k++] = (char)('0' + v % 10);
        v /= 10;
    } while (v);
    while (k)
        buf[(*n)++] = t[--k];
    buf[*n] = 0;
}

static void putstr(char *buf, int *n, const char *s)
{
    while (*s)
        buf[(*n)++] = *s++;
    buf[*n] = 0;
}

/* 256-step sine, -127..127 (parabolic) */
static void sine(int *t)
{
    int i, k;
    for (i = 0; i < 256; i++) {
        k = i & 127;
        t[i] = k * (128 - k) * 127 / 4096 * (i < 128 ? 1 : -1);
    }
}

/* plasma palette: black, magenta, pink, white, cyan, blue, back to black (colours the camera's palette lacks) */
static void plasma_pal(u32 *pal)
{
    static const u8 key[7][3] = {{0, 0, 0}, {255, 0, 255}, {255, 105, 180}, {255, 255, 255}, {0, 255, 255},
                                 {0, 0, 160}, {0, 0, 0}};
    int i, s, f, c;
    u32 v;
    for (i = 0; i < 256; i++) {
        s = i * 6 / 256;
        f = i * 6 % 256;
        v = 0;
        for (c = 0; c < 3; c++)
            v = v << 8 | (u32)((key[s][c] * (256 - f) + key[s + 1][c] * f) >> 8);
        pal[i] = v;
    }
}

/* one plasma frame: 4 pixels per word store */
static void plasma(u8 *dst, const int *sn, int t)
{
    int ax[PW], x, y, b;
    u32 *d = (u32 *)dst;
    for (x = 0; x < PW; x++)
        ax[x] = sn[(x * 2 + t) & 255] + sn[(x * 3 - 2 * t) & 255] + 512;
    for (y = 0; y < PH; y++) {
        b = sn[(y * 3 + 3 * t) & 255] + sn[(y * 2 - t) & 255];
        for (x = 0; x < PW; x += 4, d++)
            *d = (u32)((ax[x] + b) >> 2 & 0xFF) << 24 | (u32)((ax[x + 1] + b) >> 2 & 0xFF) << 16
                 | (u32)((ax[x + 2] + b) >> 2 & 0xFF) << 8 | (u32)((ax[x + 3] + b) >> 2 & 0xFF);
    }
}

/* the video-layer demo; returns 1 = MENU / power (leave the app), 0 = back to the OSD screen */
static int video_demo(const KxApi *api, char *msg)
{
    u32 base[256], pal[256], t0, t1, frames = 0, win = 0, fps = 0, tick, flash = 0;
    int sn[256], i, k, t = 0, ret = -1;
    u8 *mem, *src, *fb = api->fb;
    char line[48];
    KxEvent e;
    mem = (u8 *)api->alloc(PW * PH + 4);
    if (mem == 0) {
        k = 0; putstr(msg, &k, "VIDEO: NO MEMORY");
        return 0;
    }
    src = (u8 *)(((u32)mem + 3) & ~3UL);
    sine(sn);
    plasma_pal(base);
    api->set_transparent(C_CLEAR);
    t0 = tick = api->ticks_ms();
    while (ret < 0) {
        while (api->poll_event(&e))
            if (e.type == KX_EV_PRESS) {
                if (e.key == KX_K_MENU || e.key == KX_K_POWER)
                    ret = 1;
                else if (e.key == KX_K_INFO)
                    ret = 0;
                else if (e.key == KX_K_OK)
                    flash = 8;
            }
        if (api->should_quit())
            ret = 1;
        for (i = 0; i < 256; i++) {                 /* cycling palette, plus a red flash that fades (palette change) */
            pal[i] = base[(i + 2 * t) & 255];
            if (flash)
                pal[i] = (pal[i] & 0xFEFEFE) >> 1 | (0x80UL + flash * 15) << 16;
        }
        if (flash)
            flash--;
        plasma(src, sn, t);
        if (!api->present_rgb_palette(src, pal, PW, PH)) {
            k = 0; putstr(msg, &k, "VIDEO LAYER NOT AVAILABLE");
            api->log("HELLO: video layer not available");
            ret = 0;
            break;
        }
        frames++;
        win++;
        t++;
        t1 = api->ticks_ms();
        if (frames == 1 || t1 - tick >= 1000) {     /* overlay (OSD): only when the text changes */
            if (t1 - tick >= 1000) {
                fps = win * 1000 / (t1 - tick);
                win = 0;
                tick = t1;
                k = 0; putstr(line, &k, "HELLO: video fps "); putnum(line, &k, fps);
                api->log(line);
            }
            fill(fb, 0, 0, KX_FB_W, KX_FB_H, C_CLEAR);
            fill(fb, 0, 0, KX_FB_W, 12, C_BLACK);
            k = 0; putstr(line, &k, "VIDEO LAYER  FPS "); putnum(line, &k, fps); putstr(line, &k, "  FRAME ");
            putnum(line, &k, frames);
            text(fb, 4, 2, line, C_WHITE, 1);
            fill(fb, 0, 228, KX_FB_W, 12, C_BLACK);
            text(fb, 4, 230, "OK FLASH  INFO BACK  MENU EXIT", C_WHITE, 1);
            api->present();
        }
        api->sleep_ms(1);
    }
    k = 0; putstr(line, &k, "HELLO: video demo "); putnum(line, &k, frames); putstr(line, &k, " frames, ");
    putnum(line, &k, api->ticks_ms() - t0); putstr(line, &k, " ms");
    api->log(line);
    api->video_off();
    api->free(mem);
    return ret;
}

static void ramp(u8 *pal)
{
    int i, h, f, q;
    for (i = 0; i < 240; i++) {                 /* hue wheel in 6 segments of 40 */
        h = i / 40;
        f = (i % 40) * 255 / 40;
        q = 255 - f;
        pal[3 * i + 0] = (u8)(h == 0 || h == 5 ? 255 : h == 1 ? q : h == 4 ? f : 0);
        pal[3 * i + 1] = (u8)(h == 1 || h == 2 ? 255 : h == 0 ? f : h == 3 ? q : 0);
        pal[3 * i + 2] = (u8)(h == 3 || h == 4 ? 255 : h == 2 ? f : h == 5 ? q : 0);
    }
}

int app_main(const KxApi *api)
{
    u8 *fb = api->fb, pal[240 * 3];
    char line[48], file[40], ev_txt[48];
    KxEvent e;
    long h, n;
    int i, k, sx = 148, sy = 104, size = 24, col = 0, run = 1, ptest = 0;
    static const u8 magenta[3] = {255, 0, 255};
    u32 t0, t1, frames = 0, fps = 0, win_frames = 0, win_start, held;

    if (api->version < 1 || api->fb == 0)
        return 1;
    api->set_palette(&base_pal[0][0], 0, 11);
    ramp(pal);
    api->set_palette(pal, C_RAMP, 240);

    /* file I/O proof: first line of C:\APP\HELLO.TXT */
    k = 0;
    putstr(file, &k, "FILE: ");
    h = api->fopen("C:\\APP\\HELLO.TXT");
    if (h == 0) {
        putstr(file, &k, "NO APP\\HELLO.TXT");
        api->log("HELLO: C:\\APP\\HELLO.TXT not found");
    } else {
        i = 0;                                  /* (k is the index into file[]) */
        putstr(ev_txt, &i, "HELLO: C:\\APP\\HELLO.TXT is ");
        putnum(ev_txt, &i, (u32)api->fsize(h));
        putstr(ev_txt, &i, " bytes");
        api->log(ev_txt);
        n = api->fread(h, line, 30);
        api->fclose(h);
        for (i = 0; i < n && i < 30 && line[i] != '\r' && line[i] != '\n'; i++)
            file[k++] = line[i];
        file[k] = 0;
        api->log("HELLO: read C:\\APP\\HELLO.TXT");
        api->log(file);
    }
    k = 0;
    putstr(ev_txt, &k, "KEY: -");

    t0 = win_start = api->ticks_ms();
    while (run && !api->should_quit()) {
        while (api->poll_event(&e)) {
            k = 0;
            putstr(ev_txt, &k, "KEY: ");
            putstr(ev_txt, &k, e.key < KX_K_COUNT ? key_names[e.key] : "?");
            putstr(ev_txt, &k, e.type == KX_EV_PRESS ? " DOWN" : " UP");
            api->log(ev_txt);
            if (e.type != KX_EV_PRESS)
                continue;
            if (e.key == KX_K_MENU || e.key == KX_K_POWER)
                run = 0;
            else if (e.key == KX_K_OK)
                col = (col + 1) % 6;
            else if (e.key == KX_K_DIAL_R && size < 64)
                size += 4;
            else if (e.key == KX_K_DIAL_L && size > 8)
                size -= 4;
            else if (e.key == KX_K_INFO && api->version >= 2) {
                if (video_demo(api, ev_txt))
                    run = 0;
                api->set_palette(&base_pal[0][0], 0, 11);   /* (C_CLEAR stays see-through; not drawn here) */
            } else if (e.key == KX_K_PLAY && api->version >= 2) {
                if (ptest == 0) {
                    api->set_palette(magenta, C_REF, 1);
                    k = 0;
                    putstr(ev_txt, &k, api->palette_test(C_TEST, 0xFF00FFUL) ? "PALETTE TEST: WRITTEN" : "PALETTE TEST: NO READBACK");
                    api->log(ev_txt);
                }
                ptest = !ptest;
            }
        }
        held = api->keys_held();
        if (held & 1UL << KX_K_LEFT)  sx -= 4;
        if (held & 1UL << KX_K_RIGHT) sx += 4;
        if (held & 1UL << KX_K_UP)    sy -= 4;
        if (held & 1UL << KX_K_DOWN)  sy += 4;
        if (sx < 0) sx = 0;
        if (sy < 40) sy = 40;
        if (sx > KX_FB_W - size) sx = KX_FB_W - size;
        if (sy > 196 - size) sy = 196 - size;

        t1 = api->ticks_ms();
        if (t1 - win_start >= 1000) {
            fps = win_frames * 1000 / (t1 - win_start);
            win_frames = 0;
            win_start = t1;
        }

        fill(fb, 0, 0, KX_FB_W, KX_FB_H, C_BG);
        text(fb, (KX_FB_W - 9 * 18) / 2, 6, "HELLO K-X", C_TITLE, 3);
        fill(fb, sx, sy, size, size, C_SQ0 + col);
        fill(fb, sx + 2, sy + 2, size - 4, 2, C_WHITE);
        k = 0; putstr(line, &k, "TICK "); putnum(line, &k, t1 - t0); putstr(line, &k, " MS");
        text(fb, 8, 40, line, C_WHITE, 1);
        k = 0; putstr(line, &k, "FPS "); putnum(line, &k, fps); putstr(line, &k, "  FRAME "); putnum(line, &k, frames);
        text(fb, 8, 50, line, C_WHITE, 1);
        text(fb, 8, 60, ev_txt, C_WHITE, 1);
        text(fb, 8, 182, file, C_GREY, 1);
        if (api->version >= 2)
            text(fb, 8, 70, "INFO VIDEO DEMO  PLAY PALETTE TEST", C_GREY, 1);
        if (ptest) {                                /* left: slot 01 rewritten (magenta = accepted), right: reference */
            fill(fb, 200, 90, 40, 40, C_TEST);
            fill(fb, 250, 90, 40, 40, C_REF);
            text(fb, 200, 134, "TEST  REF", C_WHITE, 1);
        }
        for (i = 0; i < 240; i++)
            fill(fb, 40 + i, 200, 1, 16, C_RAMP + i);
        text(fb, 8, 224, "4-WAY MOVE  OK COLOUR  DIAL SIZE  MENU EXIT", C_GREY, 1);
        api->present();
        frames++;
        win_frames++;
        api->sleep_ms(10);
    }
    k = 0; putstr(line, &k, "HELLO: exit after "); putnum(line, &k, frames); putstr(line, &k, " frames, ");
    putnum(line, &k, api->ticks_ms() - t0); putstr(line, &k, " ms");
    api->log(line);
    return 0;
}

/* keeps the CONST section a multiple of 4 bytes (build.sh adjusts the size) */
const unsigned char app_kpad_hello[7] = {0};

#pragma asm
	.DATA.H	0x9FA0	; PAD (build.sh toggles this NOP to keep the code section a multiple of 4)
#pragma endasm
