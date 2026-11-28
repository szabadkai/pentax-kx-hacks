/* kxapp.h: the K-x app API (launcher <-> app).  SIMULATION-ONLY mod, see ../README.md.
 *
 * An app is one function  int app_main(const KxApi *api)  run in its own OS task.  It owns the rear LCD and all
 * buttons until it returns; returning = clean exit to the normal camera UI.  Everything the app needs from the
 * camera goes through this table, so an app (e.g. a doomgeneric port) never calls a firmware address itself and an
 * app built against version 1 keeps working when the launcher moves.
 *
 * Doom mapping (doomgeneric): I_FinishUpdate / I_SetPalette -> api->present_rgb_palette(screen, palette, 320, 200)
 * (version 2, full colour on the video layer; falls back to fb + set_palette + present, the camera's ~206 colours),
 * DG_GetTicksMs -> api->ticks_ms, DG_SleepMs -> api->sleep_ms, DG_GetKey -> api->poll_event,
 * W_* file reads -> api->fopen/fread/fseek/fsize/fclose, Z_Init -> api->alloc.
 */
#ifndef KXAPP_H
#define KXAPP_H

#define KXAPI_VERSION   2       /* 2: video layer, transparent OSD index, palette test (fields at the end) */

/* screen: 320 x 240, 8-bit palette indices = the panel's own colour resolution (960 x 240 dots = 320 x 240 RGB) */
#define KX_FB_W         320
#define KX_FB_H         240

/* key codes (KxEvent.key, bit n of keys_held()) */
#define KX_K_UP         1       /* 4-way pad and OK: DSP GPIO 0x5A0, polled by the API (no body-CPU frame needed) */
#define KX_K_DOWN       2
#define KX_K_LEFT       3
#define KX_K_RIGHT      4
#define KX_K_OK         5
#define KX_K_MENU       6       /* the rest: body CPU 41 CpuSwitch frame, through the key manager */
#define KX_K_INFO       7
#define KX_K_PLAY       8
#define KX_K_AV         9       /* Av / exposure compensation */
#define KX_K_ERASE      10      /* flash pop-up / delete */
#define KX_K_GREEN      11
#define KX_K_LV         12
#define KX_K_AF         13      /* AF / AE-L */
#define KX_K_HALF       14      /* shutter half press (SW-S) */
#define KX_K_FULL       15      /* shutter full press (SW-R) */
#define KX_K_DIAL_L     16      /* rear e-dial click (press event only) */
#define KX_K_DIAL_R     17
#define KX_K_POWER      18      /* main switch moved: the app must return at once */
#define KX_K_COUNT      19

#define KX_EV_PRESS     1
#define KX_EV_RELEASE   2

typedef struct KxEvent {
    unsigned char type;         /* KX_EV_PRESS / KX_EV_RELEASE */
    unsigned char key;          /* KX_K_* */
    unsigned short pad;
} KxEvent;

typedef struct KxApi {
    unsigned long version;      /* KXAPI_VERSION */
    unsigned long size;         /* sizeof(KxApi) */

    /* screen */
    unsigned char *fb;          /* KX_FB_W x KX_FB_H palette indices, row stride KX_FB_W */
    void (*present)(void);                                          /* fb -> LCD (double-buffered) */
    void (*set_palette)(const unsigned char *rgb, int first, int n); /* n RGB triplets from index first; each is shown
                                   as the nearest of the camera's ~200 opaque UI colours (the LCD palette itself cannot be
                                   changed while the screen is on) */

    /* input */
    int (*poll_event)(KxEvent *ev);         /* 1 = an event was taken, 0 = queue empty */
    unsigned long (*keys_held)(void);       /* bit KX_K_x set = held */

    /* time */
    unsigned long (*ticks_ms)(void);        /* OS system time, 1 tick = 1 ms */
    void (*sleep_ms)(unsigned long ms);     /* dly_tsk: lets the camera's tasks run */

    /* memory (image pool, freed by the launcher at exit if the app forgets) */
    void *(*alloc)(unsigned long size);
    void (*free)(void *p);

    /* files on the SD card, read only; paths like "C:\\APP\\HELLO.TXT" (8.3 names) */
    long (*fopen)(const char *path);        /* handle, 0 = not found / no card */
    long (*fread)(long h, void *buf, unsigned long n);  /* bytes read, < 0 = error */
    long (*fseek)(long h, long off, int whence);        /* whence 0 = SET, 1 = CUR, 2 = END */
    long (*fsize)(long h);
    void (*fclose)(long h);

    /* misc */
    int (*should_quit)(void);               /* 1 after KX_K_POWER: return from app_main now */
    void (*log)(const char *s);             /* one line to the debug UART (slow: ~90 us per character) */
    /* firmware libc (Softune runtime in the image) for ports that need it */
    void *(*memcpy)(void *d, const void *s, unsigned long n);
    void *(*memset)(void *d, int c, unsigned long n);
    int (*sprintf)(char *buf, const char *fmt, ...);

    /* ---- version 2 (check api->version >= 2) ---- */
    /* Full-colour frames on the LCD's video layer (YCbCr, under the OSD).  src8: w x h palette indices, row stride w,
       4-byte aligned; pal: 256 x 0x00RRGGBB, any colour, may change every frame (Doom's flashes).  320 x 200 fills
       the screen (2x wide, stretched to 4:3); other sizes up to 640 x 480 are scaled nearest-neighbour (slower).  The
       first call takes the video layer and makes the OSD transparent; draw an overlay with fb + present(), using the
       index given to set_transparent() where the video should show.  Returns 1 = shown, 0 = the video layer is not
       available (keep using fb + present()). */
    int (*present_rgb_palette)(const unsigned char *src8, const unsigned long *pal, int w, int h);
    void (*video_off)(void);                /* give the video layer back (also done at exit); the OSD is opaque again */
    void (*set_transparent)(int index);     /* fb index that present() shows as see-through (-1: none) */
    /* Camera test, hypothesis B (kx-app-launcher.md 2a): write rgb into the camera's unused palette slot 0x01 with the
       OSD layer switched off for the write, and show app colour index through that slot.  On the camera: does that
       colour appear (write accepted) or black (ignored)?  The launcher puts slot 0x01 back at exit.  1 = reads back. */
    int (*palette_test)(int index, unsigned long rgb);
} KxApi;

#endif
