/* kx_tone.c: audio output test for the K-x, built as an APP/DOOM.BIN (the launcher's card app; Av held + MENU).
 *
 * Plays a 1 kHz sine through the firmware's own audio driver (notes/kx-audio.md): registry id 0xE6, PowerOn, SetFormat,
 * SetVolume, PlayOnce on channel A of the audio unit at 0x5C009000.  It measures how long one buffer takes to play,
 * which gives the real sample rate and sample size, and shows the unit's registers.  It changes no settings and
 * writes nothing to flash or the card.
 *
 * Keys: OK = play 1 s, UP/DOWN = byte order, LEFT/RIGHT = volume 0..5, INFO = mono/stereo, ERASE = address view
 * (as allocated / 0x8 / 0x0), GREEN = 3 s back-to-back buffers (gap test), MENU = quit.
 * PLAY = Doom sound test: eight sounds from C:\APP\DOOM1.WAD one by one, then 3 s of overlapping ones, through
 * kx_audio.c (Doom's own output code: mixing, 11 kHz -> 32 kHz, buffers chained from the end-of-buffer interrupt).
 * AV = pump every 60 ms instead of 10 (a slow Doom frame rate).
 *
 * The entry is named kxdoom_main because the loader and mkdoombin.py expect that symbol.
 */
#include "kxapp.h"
#include "app_font.h"
#include "kx_audio.h"

typedef unsigned char u8;
typedef unsigned short u16;
typedef unsigned long u32;

#define AU_BASE     0x5C009000UL
#define R16(o)      (*(volatile u16 *)(AU_BASE + (o)))
#define R32(o)      (*(volatile u32 *)(AU_BASE + (o)))

/* firmware audio driver (fw 1.03), FR calling convention: this in r4, arguments in r5..r7 */
typedef void *(*fn_v)(void);
typedef void *(*fn_pl)(void *, long);
typedef int (*fn_p)(void *);
typedef int (*fn_pi)(void *, long);
typedef int (*fn_pii)(void *, long, long);
#define dev_registry    ((fn_v)0x101AD7B0)      /* the device registry; the driver registers itself as 0xE6 */
#define dev_find        ((fn_pl)0x101AD81C)     /* (registry, id): how AudioService finds it (0x104F1FE6) */
#define DRV_ID          0xE6
#define DRV_VTBL        0x10615B14UL            /* expected at drv+4: refuse to call anything otherwise */
#define drv_power_on    ((fn_pi)0x104D709E)     /* (drv, 0): once, flag drv+0x18 */
#define drv_format      ((fn_pii)0x104D721C)    /* (drv, 1, stereo) */
#define drv_volume      ((fn_pi)0x104D769E)     /* (drv, 0..5) */
#define drv_play        ((fn_pii)0x104D7308)    /* (drv, addr, bytes): channel A, once */
#define drv_stop        ((fn_p)0x104D736E)      /* channel A */
#define DRV_CLIENT      0x2C                    /* event target for 0x30D1001 (AudioService) */

#define RATE        32000
#define TONE_BYTES  64000UL     /* 1 s of 16-bit mono at 32 kHz */
#define GAP_BYTES   8000UL      /* 0.125 s */

#define C_BG    0
#define C_TXT   1
#define C_HI    2
#define C_DIM   3
#define C_BAD   4

static const u8 pal[5][3] = {{0, 0, 0}, {230, 230, 230}, {255, 220, 0}, {120, 120, 130}, {255, 70, 50}};

/* one period of a 1 kHz sine at 32 kHz, amplitude 8000 */
static const short sine32[32] = {
    0, 1561, 3061, 4445, 5657, 6652, 7391, 7846, 8000, 7846, 7391, 6652, 5657, 4445, 3061, 1561,
    0, -1561, -3061, -4445, -5657, -6652, -7391, -7846, -8000, -7846, -7391, -6652, -5657, -4445, -3061, -1561
};

static const char *const view_name[3] = {"AS ALLOCATED", "0x8 VIEW", "0x0 PHYSICAL"};

static void fill(u8 *fb, int x, int y, int w, int h, int c)
{
    int i, j;
    for (j = 0; j < h; j++)
        for (i = 0; i < w; i++)
            fb[(y + j) * KX_FB_W + x + i] = (u8)c;
}

static void text(u8 *fb, int x, int y, const char *s, int c)
{
    int ch, r, k;
    const u8 *g;
    for (; *s && x <= KX_FB_W - 6; s++, x += 6) {
        ch = (u8)*s;
        if (ch >= 'a' && ch <= 'z')
            ch -= 32;
        if (ch < 0x20 || ch > 0x5F)
            ch = '?';
        g = app_font[ch - 0x20];
        for (r = 0; r < 7; r++)
            for (k = 0; k < 5; k++)
                if (g[r] & (0x10 >> k))
                    fb[(y + r) * KX_FB_W + x + k] = (u8)c;
    }
}

/* 16-bit samples of the sine, n bytes, big- or little-endian */
static void make_tone(u8 *p, u32 n, int le)
{
    u32 i;
    int v;
    for (i = 0; i + 1 < n; i += 2) {
        v = sine32[(i >> 1) & 31];
        p[i + (le ? 1 : 0)] = (u8)((u32)v >> 8);
        p[i + (le ? 0 : 1)] = (u8)v;
    }
}

static u32 hw_addr(u8 *p, int view)
{
    u32 a = (u32)p;
    if (view == 1)
        a = (a & 0x0FFFFFFFUL) | 0x80000000UL;
    else if (view == 2)
        a &= 0x0FFFFFFFUL;
    return a;
}

typedef struct State {
    int le, vol, stereo, view, slow;
    char res[3][56];        /* last result lines */
    int bad;
} State;

static void regs_line(const KxApi *api, char *out)
{
    api->sprintf(out, "00=%04X 02=%04X 04=%04X 06=%04X C0=%04X C8=%04X",
                 (unsigned)R16(0x00), (unsigned)R16(0x02), (unsigned)R16(0x04), (unsigned)R16(0x06),
                 (unsigned)R16(0xC0), (unsigned)R16(0xC8));
}

static void draw(const KxApi *api, State *st, void *drv)
{
    u8 *fb = api->fb;
    char l[64];
    int y = 4;
    fill(fb, 0, 0, KX_FB_W, KX_FB_H, C_BG);
    text(fb, 4, y, "K-X AUDIO TEST (1 KHZ SINE, 32 KHZ 16-BIT)", C_HI); y += 14;
    api->sprintf(l, "BYTES: %s   VOL: %d   %s", st->le ? "LITTLE-END" : "BIG-END", st->vol,
                 st->stereo ? "STEREO" : "MONO");
    text(fb, 4, y, l, C_TXT); y += 10;
    api->sprintf(l, "BUFFER ADDRESS: %s", view_name[st->view]);
    text(fb, 4, y, l, C_TXT); y += 10;
    api->sprintf(l, "DRIVER %08lX  CLIENT %08lX", (u32)drv, *(u32 *)((u8 *)drv + DRV_CLIENT));
    text(fb, 4, y, l, C_DIM); y += 14;
    text(fb, 4, y, st->res[0], st->bad ? C_BAD : C_HI); y += 10;
    text(fb, 4, y, st->res[1], C_TXT); y += 10;
    text(fb, 4, y, st->res[2], C_TXT); y += 14;
    text(fb, 4, y, "REGS NOW:", C_DIM); y += 10;
    regs_line(api, l);
    text(fb, 4, y, l, C_DIM); y += 10;
    api->sprintf(l, "0C=%08lX 10=%08lX 1C=%04X", R32(0x0C), R32(0x10), (unsigned)R16(0x1C));
    text(fb, 4, y, l, C_DIM); y += 18;
    text(fb, 4, y, "OK PLAY 1 S   UP/DOWN BYTE ORDER   L/R VOLUME", C_TXT); y += 10;
    text(fb, 4, y, "INFO MONO/STEREO   ERASE ADDRESS VIEW", C_TXT); y += 10;
    text(fb, 4, y, "GREEN 3 S BACK-TO-BACK   MENU QUIT", C_TXT); y += 10;
    api->sprintf(l, "PLAY DOOM SOUNDS   AV PUMP: %s", st->slow ? "60 MS (SLOW)" : "10 MS");
    text(fb, 4, y, l, C_HI);
    api->present();
}

/* play n bytes at p and wait for the end; returns ms, or -1 = no end seen within limit_ms (then stopped) */
static long play_wait(const KxApi *api, void *drv, u8 *p, u32 n, int view, long limit_ms, char *regs)
{
    u32 t0, t;
    drv_play(drv, (long)hw_addr(p, view), (long)n);
    t0 = api->ticks_ms();
    if (regs)
        regs_line(api, regs);       /* registers while running */
    for (;;) {
        t = api->ticks_ms() - t0;
        if (!(R16(0x00) & 0x08))    /* the interrupt handler clears +0x00 bit 3 at the end */
            return (long)t;
        if ((long)t > limit_ms) {
            drv_stop(drv);
            return -1;
        }
        api->sleep_ms(1);
    }
}

static void test_once(const KxApi *api, State *st, void *drv, u8 *buf)
{
    long ms;
    u32 expect = TONE_BYTES * 1000UL / (RATE * 2UL * (st->stereo ? 2UL : 1UL));
    make_tone(buf, TONE_BYTES, st->le);
    drv_format(drv, 1, st->stereo);
    drv_volume(drv, st->vol);
    ms = play_wait(api, drv, buf, TONE_BYTES, st->view, 4000, st->res[2]);
    st->bad = ms < 0;
    if (ms < 0)
        api->sprintf(st->res[0], "NO END AFTER 4 S (STOPPED)");
    else
        api->sprintf(st->res[0], "64000 B PLAYED IN %ld MS (EXPECT %lu)", ms, expect);
    if (ms > 0)
        api->sprintf(st->res[1], "= %lu BYTES/S", (u32)(TONE_BYTES * 1000UL / (u32)ms));
    else
        st->res[1][0] = 0;
    api->log(st->res[0]);
    api->log(st->res[2]);
}

static void test_gaps(const KxApi *api, State *st, void *drv, u8 *buf)
{
    u32 t0, total;
    long ms, worst = 0;
    int i, fails = 0;
    make_tone(buf, GAP_BYTES * 2, st->le);
    drv_format(drv, 1, st->stereo);
    drv_volume(drv, st->vol);
    t0 = api->ticks_ms();
    for (i = 0; i < 24; i++) {
        ms = play_wait(api, drv, buf + (i & 1) * GAP_BYTES, GAP_BYTES, st->view, 1000, 0);
        if (ms < 0) {
            fails++;
            break;
        }
        if (ms > worst)
            worst = ms;
    }
    total = api->ticks_ms() - t0;
    st->bad = fails != 0;
    api->sprintf(st->res[0], "24 X 8000 B: %lu MS TOTAL (EXPECT 3000)%s", total, fails ? " NO END!" : "");
    api->sprintf(st->res[1], "LONGEST BUFFER %ld MS (EXPECT 125)", worst);
    st->res[2][0] = 0;
    api->log(st->res[0]);
}

/* ------------------------------------------------------------------ Doom sounds through kx_audio.c */
#define NSFX 8
static const char *const sfx_names[NSFX] = {"DSPISTOL", "DSSHOTGN", "DSDOROPN", "DSITEMUP", "DSSGTSIT", "DSPLPAIN",
                                            "DSBAREXP", "DSPODTH1"};

static u32 le32(const u8 *p)
{
    return (u32)p[0] | (u32)p[1] << 8 | (u32)p[2] << 16 | (u32)p[3] << 24;
}

/* WAD lump name (8 bytes, zero-padded) == n */
static int name_eq(const u8 *d, const char *n)
{
    int k;
    for (k = 0; k < 8; k++) {
        if ((u8)n[k] != d[k])
            return 0;
        if (n[k] == 0)
            return 1;
    }
    return 1;
}

/* pump for ms; 0 = the app must quit */
static int pump_for(const KxApi *api, u32 ms, int interval)
{
    u32 t0 = api->ticks_ms();
    do {
        ka_pump();
        if (api->should_quit())
            return 0;
        api->sleep_ms(interval);
    } while (api->ticks_ms() - t0 < ms);
    return 1;
}

static int any_playing(void)
{
    int c;
    for (c = 0; c < KA_CHANNELS; c++)
        if (ka_playing(c))
            return 1;
    return 0;
}

/* loads the sounds into one block (returned, or 0 with res[0] set) */
static u8 *load_sfx(const KxApi *api, State *st, ka_sound_t *snd)
{
    long h;
    u8 hdr[12], *dir = 0, *blk = 0, *d;
    u32 n, ofs, i, k, pos[NSFX], size[NSFX], total = 0;
    int j;
    h = api->fopen("C:\\APP\\DOOM1.WAD");
    if (h == 0) {
        api->sprintf(st->res[0], "NO C:\\APP\\DOOM1.WAD");
        return 0;
    }
    if (api->fread(h, hdr, 12) != 12)
        goto bad;
    n = le32(hdr + 4);
    ofs = le32(hdr + 8);
    dir = (u8 *)api->alloc(n * 16);
    if (dir == 0 || api->fseek(h, (long)ofs, 0) < 0 || api->fread(h, dir, n * 16) != (long)(n * 16))
        goto bad;
    for (j = 0; j < NSFX; j++) {
        size[j] = 0;
        for (i = 0; i < n; i++) {
            if (name_eq(dir + i * 16 + 8, sfx_names[j])) {
                pos[j] = le32(dir + i * 16);
                size[j] = le32(dir + i * 16 + 4);
                break;
            }
        }
        total += (size[j] + 3) & ~3UL;
    }
    api->free(dir);
    dir = 0;
    blk = (u8 *)api->alloc(total + 4);
    if (blk == 0)
        goto bad;
    for (j = 0, ofs = 0; j < NSFX; j++) {
        snd[j].len = 0;
        snd[j].data = 0;
        snd[j].step = 0;
        if (size[j] < 8 + 48 || api->fseek(h, (long)pos[j], 0) < 0
            || api->fread(h, blk + ofs, size[j]) != (long)size[j])
            continue;
        d = blk + ofs;
        k = le32(d + 4);
        if (d[0] == 3 && d[1] == 0 && k <= size[j] - 8 && k > 48) {
            snd[j].data = d + 8 + 16;
            snd[j].len = k - 32;
            snd[j].step = (((u32)d[3] << 8 | d[2]) << 16) / KA_RATE;
        }
        ofs += (size[j] + 3) & ~3UL;
    }
    api->fclose(h);
    return blk;
bad:
    if (dir)
        api->free(dir);
    api->fclose(h);
    api->sprintf(st->res[0], "COULD NOT READ DOOM1.WAD");
    return 0;
}

static void test_sfx(const KxApi *api, State *st, void *drv)
{
    ka_sound_t snd[NSFX];
    ka_stats_t ks;
    u8 *blk;
    u32 t0, t;
    int j, iv = st->slow ? 60 : 10, ok = 1, next_pistol = 0;
    st->bad = 0;
    st->res[1][0] = st->res[2][0] = 0;
    blk = load_sfx(api, st, snd);
    if (blk == 0) {
        st->bad = 1;
        return;
    }
    if (!ka_init(api, st->vol ? st->vol : 1)) {
        api->sprintf(st->res[0], "KX_AUDIO INIT FAILED");
        st->bad = 1;
        api->free(blk);
        return;
    }
    for (j = 0; j < NSFX && ok; j++) {          /* one by one */
        api->sprintf(st->res[0], "SFX %d/%d: %s (%s PUMP)", j + 1, NSFX, sfx_names[j], st->slow ? "60 MS" : "10 MS");
        draw(api, st, drv);
        if (snd[j].len == 0)
            continue;
        ka_play(0, &snd[j], 100);
        t0 = api->ticks_ms();
        while (ok && ka_playing(0) && api->ticks_ms() - t0 < 4000)  /* a stuck ring never finishes a sound */
            ok = pump_for(api, iv, iv);
        ok = ok && pump_for(api, 300, iv);
    }
    if (ok) {                                    /* overlapping: 3 s */
        api->sprintf(st->res[0], "MIX: PISTOL, BARREL, DOOR, SHOTGUN, IMP...");
        draw(api, st, drv);
        t0 = api->ticks_ms();
        ka_play(1, &snd[6], 110);
        while (ok && (t = api->ticks_ms() - t0) < 3000) {
            if ((int)t >= next_pistol) {
                ka_play(0, &snd[0], 90);
                next_pistol += 180;
            }
            if (t >= 500 && t < 500 + 60 && !ka_playing(2))
                ka_play(2, &snd[2], 100);
            if (t >= 1000 && t < 1000 + 60 && !ka_playing(3))
                ka_play(3, &snd[1], 120);
            if (t >= 1500 && t < 1500 + 60 && !ka_playing(4))
                ka_play(4, &snd[4], 100);
            if (t >= 2000 && t < 2000 + 60 && !ka_playing(5))
                ka_play(5, &snd[7], 100);
            ok = pump_for(api, iv, iv);
        }
        t0 = api->ticks_ms();
        while (ok && any_playing() && api->ticks_ms() - t0 < 4000)
            ok = pump_for(api, iv, iv);
        ok = ok && pump_for(api, 200, iv);
    }
    ka_stats(&ks);
    ka_done();
    api->free(blk);
    st->bad = ks.underruns != 0 || ks.polling || ks.callbacks == 0;
    api->sprintf(st->res[0], "SFX DONE: %lu BUFFERS, %lu CALLBACKS", ks.buffers, ks.callbacks);
    api->sprintf(st->res[1], "UNDERRUNS %lu   %s   PUMP %d MS", ks.underruns,
                 ks.polling ? "POLLING (NO CALLBACK)" : ks.callbacks ? "CALLBACK CHAINING" : "STUCK: NO END SEEN", iv);
    api->log(st->res[0]);
    api->log(st->res[1]);
}

int kxdoom_main(const KxApi *api)
{
    State st;
    KxEvent e;
    void *drv;
    u32 client;
    u8 *mem, *buf;
    int dirty = 1, quit = 0;

    api->set_palette(&pal[0][0], 0, 5);
    st.le = 0; st.vol = 3; st.stereo = 0; st.view = 0; st.slow = 0; st.bad = 0;
    st.res[0][0] = st.res[1][0] = st.res[2][0] = 0;

    mem = (u8 *)api->alloc(TONE_BYTES + 64);
    if (mem == 0)
        return 0;
    buf = (u8 *)(((u32)mem + 31) & ~31UL);

    drv = dev_find(dev_registry(), DRV_ID);
    if (drv == 0 || *(u32 *)((u8 *)drv + 4) != DRV_VTBL) {
        char l[64];
        api->sprintf(l, "TONE: no audio driver (id E6 -> %08lX)", (u32)drv);
        api->log(l);
        fill(api->fb, 0, 0, KX_FB_W, KX_FB_H, C_BG);
        text(api->fb, 4, 4, l + 6, C_BAD);
        text(api->fb, 4, 20, "ANY KEY: BACK TO THE CAMERA", C_TXT);
        api->present();
        while (!api->should_quit() && !(api->poll_event(&e) && e.type == KX_EV_PRESS))
            api->sleep_ms(20);
        api->free(mem);
        return 0;
    }
    client = *(u32 *)((u8 *)drv + DRV_CLIENT);
    *(u32 *)((u8 *)drv + DRV_CLIENT) = 0;   /* no end-of-buffer messages to AudioService while we play */
    drv_power_on(drv, 0);
    api->sprintf(st.res[0], "READY. PRESS OK.");
    api->log("TONE: start");

    while (!quit && !api->should_quit()) {
        if (dirty) {
            draw(api, &st, drv);
            dirty = 0;
        }
        while (api->poll_event(&e)) {
            if (e.type != KX_EV_PRESS)
                continue;
            dirty = 1;
            switch (e.key) {
            case KX_K_OK:    test_once(api, &st, drv, buf); break;
            case KX_K_GREEN: test_gaps(api, &st, drv, buf); break;
            case KX_K_PLAY:  test_sfx(api, &st, drv); break;
            case KX_K_AV:    st.slow = !st.slow; break;
            case KX_K_UP:
            case KX_K_DOWN:  st.le = !st.le; break;
            case KX_K_LEFT:  if (st.vol > 0) st.vol--; break;
            case KX_K_RIGHT: if (st.vol < 5) st.vol++; break;
            case KX_K_INFO:  st.stereo = !st.stereo; break;
            case KX_K_ERASE: st.view = (st.view + 1) % 3; break;
            case KX_K_MENU:
            case KX_K_POWER: quit = 1; break;
            default:         dirty = 0; break;
            }
        }
        api->sleep_ms(20);
    }

    if (R16(0x00) & 0x08)
        drv_stop(drv);
    *(u32 *)((u8 *)drv + DRV_CLIENT) = client;
    api->free(mem);
    api->log("TONE: exit");
    return 0;
}
