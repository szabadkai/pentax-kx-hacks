/* doomgeneric_kx.c: doomgeneric front end for the Pentax K-x app launcher (API v2).  SIMULATION ONLY.
 *
 * kxdoom_core(api) is Doom's main, called by kx_cache.c's stage 1 (kxdoom_main, the entry of DOOM.BIN) through the
 * cached view of SDRAM.  Screen: Doom's 320 x 200
 * 8-bit frame goes to the LCD's video layer with Doom's palette (PLAYPAL + gamma), through kx_video.c (pixel-pair
 * tables into the launcher's frames; the launcher's present_rgb_palette takes the layer first), so damage / bonus
 * flashes work; if the video layer is not available, the OSD fallback shows the camera's nearest colours.  Keys: see KEYS below and ../README.md.  Time: api->ticks_ms (1 ms system tick), api->sleep_ms (dly_tsk).
 * Sound effects: kx_sound.c (no music).  Exit: MENU held 1 s (or the quit menu, or the power switch) -> longjmp back here -> everything freed.
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "kxapp.h"
#include "kx_doom.h"
#include "app_font.h"

#include "doomgeneric.h"
#include "doomkeys.h"
#include "doomstat.h"
#include "d_player.h"
#include "i_video.h"
#include "m_controls.h"
#include "i_system.h"

extern boolean menuactive;
extern boolean palette_changed;

/* ------------------------------------------------------------------ keys */
#define KEY_NEXTW  0x1d                 /* unused codes: e-dial weapon cycle */
#define KEY_PREVW  0x1c
#define QN 32
static unsigned char q_key[QN], q_pr[QN];
static int q_head, q_tail;
static unsigned char ok_key, menu_down, show_fps = 1;
static unsigned long menu_t0;

/* KX_K_x -> Doom key (0 = not used; OK, the e-dial and MENU are handled in pump()) */
static const unsigned char keymap[KX_K_COUNT] = {
    0,
    KEY_UPARROW,        /* UP */
    KEY_DOWNARROW,      /* DOWN */
    KEY_LEFTARROW,      /* LEFT: turn (strafe with Av held) */
    KEY_RIGHTARROW,     /* RIGHT */
    0,                  /* OK: use in the game, select in menus */
    0,                  /* MENU: hold 1 s = quit to the camera */
    KEY_TAB,            /* INFO: automap */
    KEY_ESCAPE,         /* PLAY: Doom menu / back */
    KEY_RALT,           /* Av: strafe modifier */
    0,                  /* ERASE */
    0,                  /* GREEN: frame rate display on / off */
    KEY_F5,             /* LV: low / high detail (Doom's own toggle) */
    KEY_RSHIFT,         /* AF/AE-L: run */
    KEY_USE,            /* half press: use / open */
    KEY_FIRE,           /* full press: fire */
    0, 0,               /* e-dial: weapon cycle (menu: left / right) */
    0                   /* power switch */
};

static void qpush(int pressed, int key)
{
    int n = (q_head + 1) % QN;
    if (key == 0 || n == q_tail)
        return;
    q_key[q_head] = (unsigned char)key;
    q_pr[q_head] = (unsigned char)pressed;
    q_head = n;
}

void kx_check_quit(void)
{
    if (kx_api->should_quit())
        exit(0);
}

static void pump(void)
{
    KxEvent e;
    int k, pr;
    kx_check_quit();
    while (kx_api->poll_event(&e)) {
        pr = e.type == KX_EV_PRESS;
        switch (e.key) {
        case KX_K_POWER:
            exit(0);
        case KX_K_OK:
            if (pr)
                ok_key = menuactive ? KEY_ENTER : KEY_USE;
            qpush(pr, ok_key);
            break;
        case KX_K_GREEN:
            if (pr)
                show_fps = !show_fps;
            break;
        case KX_K_DIAL_L:
        case KX_K_DIAL_R:
            k = menuactive ? (e.key == KX_K_DIAL_R ? KEY_RIGHTARROW : KEY_LEFTARROW)
                           : (e.key == KX_K_DIAL_R ? KEY_NEXTW : KEY_PREVW);
            qpush(1, k);
            qpush(0, k);
            break;
        case KX_K_MENU:
            if (pr) {
                menu_down = 1;
                menu_t0 = kx_api->ticks_ms();
            } else if (menu_down) {
                menu_down = 0;
                if (gamestate == GS_LEVEL)
                    players[consoleplayer].message = "HOLD MENU TO QUIT";
            }
            break;
        default:
            if (e.key < KX_K_COUNT)
                qpush(pr, keymap[e.key]);
            break;
        }
    }
    kx_shutter_keep();
    if (menu_down && kx_api->ticks_ms() - menu_t0 >= 1000) {
        kx_api->log("DOOM: MENU held, quit");
        I_Quit();
    }
}

int DG_GetKey(int *pressed, unsigned char *key)
{
    pump();
    if (q_tail == q_head)
        return 0;
    *pressed = q_pr[q_tail];
    *key = q_key[q_tail];
    q_tail = (q_tail + 1) % QN;
    return 1;
}

/* ------------------------------------------------------------------ time */
uint32_t DG_GetTicksMs(void)
{
    return kx_api->ticks_ms();
}

void DG_SleepMs(uint32_t ms)
{
    kx_api->sleep_ms(ms);
}

void DG_SetWindowTitle(const char *title)
{
}

/* ------------------------------------------------------------------ screen */
static unsigned long pal32[256];
static int use_osd;                     /* the video layer was not available: OSD with the camera's colours */
static unsigned long fps_t0, fps_frames, frames, ov_t0, ov_frames;

void DG_Init(void)
{
    key_nextweapon = KEY_NEXTW;
    key_prevweapon = KEY_PREVW;
    key_menu_confirm = KEY_ENTER;       /* OK answers "are you sure?" prompts (PLAY = no) */
    fps_t0 = ov_t0 = kx_api->ticks_ms();
}

void DG_DrawFrame(void)
{
    int i;
    unsigned long t;
    if (palette_changed || frames == 0) {
        for (i = 0; i < 256; i++)
            pal32[i] = (unsigned long)colors[i].r << 16 | (unsigned long)colors[i].g << 8 | colors[i].b;
    }
    if (!use_osd && !kxv_present(I_VideoBuffer, pal32, palette_changed || frames == 0)) {
        use_osd = 1;
        kx_api->log("DOOM: video layer not available, OSD colours");
    }
    if (use_osd) {
        if (palette_changed || frames == 0) {
            unsigned char rgb[256 * 3];
            for (i = 0; i < 256; i++) {
                rgb[3 * i] = (unsigned char)colors[i].r;
                rgb[3 * i + 1] = (unsigned char)colors[i].g;
                rgb[3 * i + 2] = (unsigned char)colors[i].b;
            }
            kx_api->set_palette(rgb, 0, 256);
        }
        memcpy(kx_api->fb + (KX_FB_H - SCREENHEIGHT) / 2 * KX_FB_W, I_VideoBuffer, SCREENWIDTH * SCREENHEIGHT);
        kx_api->present();
    }
    palette_changed = false;
    kx_sound_pump();                        /* also during wipes, which don't run the sound update */
    frames++;
    fps_frames++;
    t = kx_api->ticks_ms();
    ov_frames++;
    if (t - ov_t0 >= 1000) {                /* on-screen rate, once a second (GREEN toggles it) */
        char s[16];
        sprintf(s, "%lu.%lu FPS", ov_frames * 10000 / (t - ov_t0) / 10, ov_frames * 10000 / (t - ov_t0) % 10);
        kxv_text(show_fps ? s : "");
        ov_t0 = t;
        ov_frames = 0;
    } else if (!show_fps)
        kxv_text("");
    if (t - fps_t0 >= 5000) {
        char s[128], v[64];
        kxv_stats(v);
        sprintf(s, "DOOM: fps %lu.%lu (%lu frames, tic %d; %s)", fps_frames * 10000 / (t - fps_t0) / 10,
                fps_frames * 10000 / (t - fps_t0) % 10, frames, gametic, v);
        kx_api->log(s);
        fps_t0 = t;
        fps_frames = 0;
    }
}

/* ------------------------------------------------------------------ text screens (OSD layer, 5x7 font) */
static void fill(int x, int y, int w, int h, int c)
{
    int j;
    for (j = 0; j < h; j++)
        memset(kx_api->fb + (y + j) * KX_FB_W + x, c, w);
}

static int text(int x, int y, const char *s, int c, int n)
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
    return x;
}

static void screen_begin(const char *title)
{
    static const unsigned char rgb[4 * 3] = {0, 0, 0, 255, 255, 255, 220, 40, 30, 120, 120, 120};
    kx_api->video_off();
    kxv_reset();
    kx_api->set_palette(rgb, 0, 4);
    memset(kx_api->fb, 0, KX_FB_W * KX_FB_H);
    fill(0, 0, KX_FB_W, 14, 2);
    text(4, 4, title, 1, 52);
}

/* title + message (word-wrapped at 52 columns, '\n' respected); wait = 1: until a key is pressed */
void kx_message(const char *title, const char *msg, int wait)
{
    int y = 24, n, brk;
    const char *p = msg;
    KxEvent e;
    screen_begin(title);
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
    while (kx_api->poll_event(&e))          /* drop what was pressed before */
        ;
    for (;;) {
        if (kx_api->should_quit())
            return;
        if (kx_api->poll_event(&e) && e.type == KX_EV_PRESS && e.key != KX_K_AV)
            return;
        kx_api->sleep_ms(20);
    }
}

/* plain text screen for kx_bench.c: kx_screen(title), kx_line(x, y, s) ..., kx_show(); kx_wait_key() */
void kx_screen(const char *title)
{
    screen_begin(title);
}

void kx_line(int x, int y, const char *s)
{
    text(x, y, s, 1, 52);
}

void kx_show(void)
{
    kx_api->present();
}

void kx_wait_key(void)
{
    KxEvent e;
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

void kx_progress(const char *what, unsigned long done, unsigned long total)
{
    int w = total ? (int)(done / 64 * 300 / (total / 64 + 1)) : 0;
    if (done == 0)
        screen_begin("DOOM");
    text(10, 100, what, 1, 50);
    fill(10, 112, 300, 10, 3);
    fill(10, 112, w, 10, 1);
    kx_api->present();
}

/* I_Error ends here (i_system.c, __KX__): show the message, wait for a key, back to the launcher */
void DG_Fatal(const char *msg)
{
    kx_message("DOOM ERROR", msg, 1);
    exit(-1);
}

/* ------------------------------------------------------------------ entry */
#define MAXARGS 16
static char *argv_[MAXARGS + 1];
static char argbuf[256];

static int read_args(void)
{
    int argc = 0, n = 0;
    char *p;
    FILE *f;
    argv_[argc++] = "doom";
    argv_[argc++] = "-iwad";
    argv_[argc++] = KX_WAD_PATH;
    f = fopen(KX_ARG_PATH, "rb");           /* optional: extra command-line arguments (e.g. -warp 1 1, -timedemo) */
    if (f != 0) {
        n = (int)fread(argbuf, 1, sizeof(argbuf) - 1, f);
        fclose(f);
    }
    argbuf[n < 0 ? 0 : n] = 0;
    for (p = argbuf; *p && argc < MAXARGS;) {
        while (*p == ' ' || *p == '\t' || *p == '\r' || *p == '\n')
            *p++ = 0;
        if (*p == 0)
            break;
        argv_[argc++] = p;
        while (*p && *p != ' ' && *p != '\t' && *p != '\r' && *p != '\n')
            p++;
    }
    argv_[argc] = 0;
    return argc;
}

static void cleanup(void)
{
    kx_sound_done();                        /* stop the audio unit before its buffers are freed */
    kx_shutter_unblock();
    kx_dcache_evict();                      /* before anything is given back (kx_cache.c) */
    kx_api->video_off();
    kxv_done();
    kx_files_done();
    kx_heap_done();
}

int kxdoom_core(const KxApi *api)
{
    FILE *f;
    int argc;
    kx_api = api;
    if (api->version < 2 || api->size < sizeof(KxApi)) {
        api->log("DOOM: app API too old (needs version 2)");
        return 1;
    }
    if (setjmp(kx_exit_jmp) != 0) {
        cleanup();
        kx_api->log(kx_exit_code ? "DOOM: exit (error)" : "DOOM: exit");
        return kx_exit_code;
    }
    printf("DOOM: start, kxdoom_main at %p\n", (void *)kxdoom_main);
    kx_shutter_block();
    if (!kx_heap_init()) {
        kx_message("DOOM", "OUT OF MEMORY: the camera could not give Doom its memory.", 1);
        exit(1);
    }
    f = fopen(KX_BENCH_PATH, "rb");          /* memory benchmark first (kx_bench.c) */
    if (f != 0) {
        fclose(f);
        kx_bench();
    }
    f = fopen(KX_WAD_PATH, "rb");
    if (f == 0) {
        kx_message("DOOM", "DOOM1.WAD NOT FOUND.\n\nCopy the shareware DOOM1.WAD (version 1.9) into the APP folder of the "
                   "SD card: C:\\APP\\DOOM1.WAD", 1);
        exit(1);
    }
    fclose(f);
    argc = read_args();
    doomgeneric_Create(argc, argv_);
    for (;;)
        doomgeneric_Tick();
}
