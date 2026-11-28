/* kx_audio.c: sound output on the K-x speaker, shared by Doom (kx_sound.c) and mods/tone.
 *
 * The output path is the firmware's own audio driver, as tested on the camera with mods/tone (notes/kx-audio.md):
 * 32 kHz, 16-bit big-endian mono on channel A of the audio unit at 0x5C009000.  Sounds (8-bit unsigned, any rate)
 * are resampled nearest-neighbour and mixed into a ring of NBUF buffers of BSAMP samples (32 ms each).  ka_pump()
 * keeps QAHEAD buffers queued ahead.
 *
 * Chaining: the driver's end-of-buffer interrupt handler (0x104D7140) stops channel A and calls the client object at
 * drv+0x2C.  We put our own client there (AudioService's is saved and put back by ka_done).  Its callback starts the
 * next ready buffer at once, with the same register writes as the driver's 0x104D79D4.  If the callback never fires,
 * ka_pump() notices (the channel stopped while we still think it plays, on two pumps in a row) and goes back to
 * polling, with small gaps between buffers.
 *
 * The buffers are written through the uncached 0xC... view, because the unit reads SDRAM directly.
 */
#include "kx_audio.h"

typedef unsigned char u8;
typedef unsigned short u16;
typedef unsigned long u32;

#define AU_BASE     0x5C009000UL
#define R16(o)      (*(volatile u16 *)(AU_BASE + (o)))
#define R32(o)      (*(volatile u32 *)(AU_BASE + (o)))

/* firmware audio driver (fw 1.03) */
typedef void *(*fn_v)(void);
typedef void *(*fn_pl)(void *, long);
typedef int (*fn_p)(void *);
typedef int (*fn_pi)(void *, long);
typedef int (*fn_pii)(void *, long, long);
#define dev_registry    ((fn_v)0x101AD7B0)
#define dev_find        ((fn_pl)0x101AD81C)     /* (registry, 0xE6) = the audio driver */
#define drv_power_on    ((fn_pi)0x104D709E)
#define drv_format      ((fn_pii)0x104D721C)    /* (drv, 1, stereo) */
#define drv_volume      ((fn_pi)0x104D769E)     /* (drv, 0..5) */
#define drv_play        ((fn_pii)0x104D7308)    /* (drv, addr, bytes): channel A, once */
#define drv_stop        ((fn_p)0x104D736E)
#define DRV_ID          0xE6
#define DRV_VTBL        0x10615B14UL
#define DRV_CLIENT      0x2C

#define BSAMP       1024
#define NBUF        8
#define QAHEAD      4

typedef struct {
    const ka_sound_t *s;        /* 0 = free */
    u32 pos;                    /* 16.16 */
    int vol;
} chan_t;

typedef struct { const u32 *vt; } client_t;     /* the driver calls vt +0x10: (this-adjust, function) */

static const KxApi *api;
static void *drv;
static u32 saved_client;
static int ok, stuck, last_tail;
static short *bufs;                     /* NBUF * BSAMP, uncached view */
static void *bufmem;
static volatile int head, tail;         /* [tail, head) mixed; tail is playing while 'playing' */
static volatile int playing;
static chan_t chans[KA_CHANNELS];
static int mix[BSAMP];
static u32 client_vt[8];
static client_t client;
static ka_stats_t stats;
static void (*stream)(int *mix, int n);

static void ka_log(const char *a, u32 v)
{
    char s[80];
    api->sprintf(s, a, v);
    api->log(s);
}

/* start channel A on buffer b without the driver's lock (mode, C000, b5 and the clock stay from drv_play) */
static void hw_start(int b)
{
    u32 a = (u32)(bufs + b * BSAMP);
    R16(0x1C) = (u16)(BSAMP * 2 / 4);
    R16(0x02) = (u16)(R16(0x02) | 0x1000);
    R16(0x00) = (u16)(R16(0x00) & ~0x0800);
    R32(0x0C) = a;
    R32(0x10) = a;
    R16(0x06) = 0x22;
    R16(0x00) = (u16)(R16(0x00) | 0x0008);
}

/* called by the driver's interrupt handler (0x104D7140 -> 0x104D7AA6) after it stopped channel A */
static void on_event(void *self, long ev, long arg)
{
    int t;
    if (R16(0x00) & 0x0008)             /* not an end of buffer (the event 0x2A path): the channel still runs */
        return;
    stats.callbacks++;
    t = (tail + 1) % NBUF;
    tail = t;
    if (t != head)
        hw_start(t);
    else {
        playing = 0;
        stats.underruns++;
    }
}

static void mix_one(short *out)
{
    int i, c, s;
    chan_t *ch;
    const ka_sound_t *sn;
    u32 pos, step, end;
    for (i = 0; i < BSAMP; i++)
        mix[i] = 0;
    if (stream)
        stream(mix, BSAMP);
    for (c = 0; c < KA_CHANNELS; c++) {
        ch = &chans[c];
        sn = ch->s;
        if (sn == 0)
            continue;
        pos = ch->pos;
        step = sn->step;
        end = sn->len << 16;
        for (i = 0; i < BSAMP && pos < end; i++, pos += step)
            mix[i] += ((int)sn->data[pos >> 16] - 128) * ch->vol;
        ch->pos = pos;
        if (pos >= end)
            ch->s = 0;
    }
    for (i = 0; i < BSAMP; i++) {
        s = mix[i];
        if (s > 32767)
            s = 32767;
        else if (s < -32768)
            s = -32768;
        out[i] = (short)s;              /* big-endian: the unit's byte order (camera test) */
    }
    stats.buffers++;
}

void ka_pump(void)
{
    if (!ok)
        return;
    if (playing && !(R16(0x00) & 0x0008)) {     /* channel stopped, no callback (yet) */
        if (stats.polling || (tail == last_tail && ++stuck >= 2)) {
            if (!stats.polling) {
                stats.polling = 1;
                *(u32 *)((u8 *)drv + DRV_CLIENT) = saved_client;
                api->log("AUDIO: no end-of-buffer callback, polling");
            }
            tail = (tail + 1) % NBUF;
            playing = 0;
            stuck = 0;
        }
    } else
        stuck = 0;
    last_tail = tail;
    while ((head - tail + NBUF) % NBUF < QAHEAD) {
        mix_one(bufs + head * BSAMP);
        head = (head + 1) % NBUF;
    }
    if (!playing && head != tail) {
        playing = 1;
        drv_play(drv, (long)(bufs + tail * BSAMP), BSAMP * 2);
    }
}

void ka_play(int ch, const ka_sound_t *s, int vol)
{
    if (ch < 0 || ch >= KA_CHANNELS)
        return;
    chans[ch].s = 0;
    chans[ch].pos = 0;
    chans[ch].vol = vol;
    chans[ch].s = s;
}

void ka_set_volume(int ch, int vol)
{
    if (ch >= 0 && ch < KA_CHANNELS)
        chans[ch].vol = vol;
}

int ka_playing(int ch)
{
    return ch >= 0 && ch < KA_CHANNELS && chans[ch].s != 0;
}

void ka_stats(ka_stats_t *st)
{
    *st = stats;
}

void ka_stream(void (*fill)(int *mix, int n))
{
    stream = fill;
}

void ka_done(void)
{
    if (!ok)
        return;
    ok = 0;
    if (R16(0x00) & 0x0008)
        drv_stop(drv);
    playing = 0;
    *(u32 *)((u8 *)drv + DRV_CLIENT) = saved_client;
    api->free(bufmem);
    bufmem = 0;
}

int ka_init(const KxApi *a, int hw_volume)
{
    int i;
    u32 p;
    api = a;
    for (i = 0; i < KA_CHANNELS; i++)
        chans[i].s = 0;
    drv = dev_find(dev_registry(), DRV_ID);
    if (drv == 0 || *(u32 *)((u8 *)drv + 4) != DRV_VTBL) {
        ka_log("AUDIO: no audio driver (id E6 -> %08lX)", (u32)drv);
        return 0;
    }
    bufmem = api->alloc(NBUF * BSAMP * 2 + 32);
    if (bufmem == 0) {
        api->log("AUDIO: no memory");
        return 0;
    }
    p = ((u32)bufmem + 31) & ~31UL;
    if ((p & 0xF0000000UL) == 0x80000000UL)
        p |= 0x40000000UL;              /* the uncached 0xC view */
    bufs = (short *)p;
    api->memset(bufs, 0, NBUF * BSAMP * 2);
    head = tail = 0;
    playing = 0;
    stuck = 0;
    last_tail = -1;
    stats.buffers = stats.callbacks = stats.underruns = 0;
    stats.polling = 0;
    drv_power_on(drv, 0);
    drv_format(drv, 1, 0);
    drv_volume(drv, hw_volume);
    client_vt[4] = 0;                   /* +0x10: this-adjust 0 */
    client_vt[5] = (u32)on_event;       /* +0x14: the function */
    client.vt = client_vt;
    saved_client = *(u32 *)((u8 *)drv + DRV_CLIENT);
    *(u32 *)((u8 *)drv + DRV_CLIENT) = (u32)&client;
    ok = 1;
    ka_log("AUDIO: 32 kHz mono, driver %08lX", (u32)drv);
    return 1;
}
