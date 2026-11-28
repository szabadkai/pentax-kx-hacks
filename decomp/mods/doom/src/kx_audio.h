/* kx_audio.h: sound output on the K-x speaker (kx_audio.c), shared by Doom (kx_sound.c) and mods/tone. */
#ifndef KX_AUDIO_H
#define KX_AUDIO_H
#include "kxapp.h"

#define KA_RATE     32000
#define KA_CHANNELS 16

/* a sound: 8-bit unsigned samples at any rate */
typedef struct {
    const unsigned char *data;
    unsigned long len;          /* samples */
    unsigned long step;         /* source samples per output sample, 16.16: (rate << 16) / KA_RATE */
} ka_sound_t;

typedef struct {
    unsigned long buffers;      /* buffers mixed */
    unsigned long callbacks;    /* end-of-buffer callbacks seen */
    unsigned long underruns;    /* the ring ran dry (silence until the next pump) */
    int polling;                /* 1 = no callback seen, chaining by polling */
} ka_stats_t;

int ka_init(const KxApi *api, int hw_volume);   /* 1 = ok; logs the reason otherwise */
void ka_done(void);                             /* stop, give the client back, free the buffers */
void ka_pump(void);                             /* mix ahead; call often (every frame) */
void ka_play(int ch, const ka_sound_t *s, int vol);   /* vol 0..127; s = 0 stops the channel */
void ka_set_volume(int ch, int vol);
int ka_playing(int ch);
void ka_stats(ka_stats_t *st);
void ka_stream(void (*fill)(int *mix, int n));  /* adds n samples to every buffer mixed (mods/nes); 0 = none */
#endif
