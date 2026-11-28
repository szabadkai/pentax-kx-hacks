/* nes_apu.c: the APU's two pulse channels, triangle and noise, rendered one NES frame at a time at 32 kHz (DMC
 * samples are not played).  Register writes take effect at the next frame's audio (the games write them once per
 * frame, in the NMI).  The frame sequencer is clocked 4 times per frame (4-step mode, 240 Hz).
 *
 * Each sample integrates the channel outputs over its 1/32000 s (box filter, less aliasing than point sampling):
 * timers count in 1/256 CPU cycles.  Mixer: the linear approximation of the 2A03's (pulse 0.00752, triangle 0.00851,
 * noise 0.00494 per step), then a ~40 Hz DC-blocking high-pass as on the console's output.
 */
#include "nes.h"

#define CPS     14318L                  /* CPU cycles per sample * 256 (1789773 / 32000) */
#define FRAC    8

static const u8 len_table[32] = {
    10, 254, 20, 2, 40, 4, 80, 6, 160, 8, 60, 10, 14, 12, 26, 14, 12, 16, 24, 18, 48, 20, 96, 22, 192, 24, 72, 26, 16,
    28, 32, 30
};
static const u8 duty_table[4] = { 0x02, 0x06, 0x1E, 0xF9 };     /* bit k = step k */
static const u16 noise_period[16] = { 4, 8, 16, 32, 64, 96, 128, 160, 202, 254, 380, 508, 762, 1016, 2034, 4068 };

typedef struct {
    unsigned halt, cvol, vol;           /* $4000/$400C: length halt = envelope loop, constant volume, volume/period */
    unsigned start, div, decay;
} Env;

typedef struct {
    Env e;
    unsigned duty, timer, len, seq;
    unsigned sw_en, sw_per, sw_neg, sw_shift, sw_reload, sw_div;
    long acc;
} Pulse;

static Pulse pu[2];
static struct { unsigned control, reload, linear, relflag, timer, len, seq; long acc; } tr;
static struct { Env e; unsigned mode, period, len, lfsr; long acc; } no;
static unsigned enabled;
static unsigned long frac;              /* sample count remainder (32000 / 60) */
static long hp_x, hp_y;

void apu_reset(void)
{
    int k;
    for (k = 0; k < 2; k++) {
        pu[k].len = pu[k].timer = 0;
        pu[k].acc = 0;
    }
    tr.len = tr.linear = tr.timer = 0;
    no.len = 0;
    no.lfsr = 1;
    enabled = 0;
    hp_x = hp_y = 0;
}

static unsigned env_out(const Env *e)
{
    return e->cvol ? e->vol : e->decay;
}

static void env_clock(Env *e)
{
    if (e->start) {
        e->start = 0;
        e->decay = 15;
        e->div = e->vol;
    } else if (e->div == 0) {
        e->div = e->vol;
        if (e->decay)
            e->decay--;
        else if (e->halt)
            e->decay = 15;
    } else {
        e->div--;
    }
}

static unsigned sweep_target(const Pulse *p, int k)
{
    unsigned ch = p->timer >> p->sw_shift;
    if (!p->sw_neg)
        return p->timer + ch;
    return p->timer - ch - (k == 0 ? 1 : 0);
}

static int pulse_muted(const Pulse *p, int k)
{
    return p->len == 0 || p->timer < 8 || (!p->sw_neg && sweep_target(p, k) > 0x7FF);
}

static void quarter(void)
{
    env_clock(&pu[0].e);
    env_clock(&pu[1].e);
    env_clock(&no.e);
    if (tr.relflag)
        tr.linear = tr.reload;
    else if (tr.linear)
        tr.linear--;
    if (!tr.control)
        tr.relflag = 0;
}

static void half(void)
{
    int k;
    for (k = 0; k < 2; k++) {
        Pulse *p = &pu[k];
        if (!p->e.halt && p->len)
            p->len--;
        if (p->sw_div == 0 && p->sw_en && p->sw_shift && !pulse_muted(p, k))
            p->timer = sweep_target(p, k) & 0x7FF;
        if (p->sw_div == 0 || p->sw_reload) {
            p->sw_div = p->sw_per;
            p->sw_reload = 0;
        } else {
            p->sw_div--;
        }
    }
    if (!tr.control && tr.len)
        tr.len--;
    if (!no.e.halt && no.len)
        no.len--;
}

void apu_write(unsigned reg, unsigned v)
{
    Pulse *p = &pu[(reg >> 2) & 1];
    switch (reg) {
    case 0x00: case 0x04:
        p->duty = v >> 6;
        p->e.halt = (v >> 5) & 1;
        p->e.cvol = (v >> 4) & 1;
        p->e.vol = v & 15;
        break;
    case 0x01: case 0x05:
        p->sw_en = v >> 7;
        p->sw_per = (v >> 4) & 7;
        p->sw_neg = (v >> 3) & 1;
        p->sw_shift = v & 7;
        p->sw_reload = 1;
        break;
    case 0x02: case 0x06:
        p->timer = (p->timer & 0x700) | v;
        break;
    case 0x03: case 0x07:
        p->timer = (p->timer & 0xFF) | ((v & 7) << 8);
        if (enabled & (1u << ((reg >> 2) & 1)))
            p->len = len_table[v >> 3];
        p->seq = 0;
        p->e.start = 1;
        break;
    case 0x08:
        tr.control = v >> 7;
        tr.reload = v & 0x7F;
        break;
    case 0x0A:
        tr.timer = (tr.timer & 0x700) | v;
        break;
    case 0x0B:
        tr.timer = (tr.timer & 0xFF) | ((v & 7) << 8);
        if (enabled & 4)
            tr.len = len_table[v >> 3];
        tr.relflag = 1;
        break;
    case 0x0C:
        no.e.halt = (v >> 5) & 1;
        no.e.cvol = (v >> 4) & 1;
        no.e.vol = v & 15;
        break;
    case 0x0E:
        no.mode = v >> 7;
        no.period = noise_period[v & 15];
        break;
    case 0x0F:
        if (enabled & 8)
            no.len = len_table[v >> 3];
        no.e.start = 1;
        break;
    case 0x15:
        enabled = v & 0x1F;
        if (!(v & 1)) pu[0].len = 0;
        if (!(v & 2)) pu[1].len = 0;
        if (!(v & 4)) tr.len = 0;
        if (!(v & 8)) no.len = 0;
        break;
    default:
        break;
    }
}

unsigned apu_status(void)
{
    return (pu[0].len ? 1 : 0) | (pu[1].len ? 2 : 0) | (tr.len ? 4 : 0) | (no.len ? 8 : 0);
}

/* integral of a pulse channel's level over one sample (level * 1/256 cycles) */
static long pulse_sample(Pulse *p, int k)
{
    long rem = CPS, sum = 0, per;
    unsigned lvl;
    if (pulse_muted(p, k))
        return 0;
    lvl = env_out(&p->e);
    per = (long)(p->timer + 1) << (FRAC + 1);
    while (p->acc < rem) {
        if ((duty_table[p->duty] >> p->seq) & 1)
            sum += lvl * p->acc;
        rem -= p->acc;
        p->acc = per;
        p->seq = (p->seq + 7) & 7;      /* the sequencer counts down */
    }
    if ((duty_table[p->duty] >> p->seq) & 1)
        sum += lvl * rem;
    p->acc -= rem;
    return sum;
}

static unsigned tri_level(void)
{
    return tr.seq < 16 ? 15 - tr.seq : tr.seq - 16;
}

static long tri_sample(void)
{
    long rem = CPS, sum = 0, per;
    if (tr.timer < 2 || !tr.len || !tr.linear)     /* halted (or ultrasonic): the level holds */
        return (long)tri_level() * CPS;
    per = (long)(tr.timer + 1) << FRAC;
    while (tr.acc < rem) {
        sum += tri_level() * tr.acc;
        rem -= tr.acc;
        tr.acc = per;
        tr.seq = (tr.seq + 1) & 31;
    }
    sum += tri_level() * rem;
    tr.acc -= rem;
    return sum;
}

static long noise_sample(void)
{
    long rem = CPS, sum = 0, per;
    unsigned lvl;
    if (!no.len || !no.period)
        return 0;
    lvl = env_out(&no.e);
    per = (long)no.period << FRAC;
    while (no.acc < rem) {
        if (!(no.lfsr & 1))
            sum += lvl * no.acc;
        rem -= no.acc;
        no.acc = per;
        no.lfsr = (no.lfsr >> 1) | ((((no.lfsr ^ (no.lfsr >> (no.mode ? 6 : 1))) & 1)) << 14);
    }
    if (!(no.lfsr & 1))
        sum += lvl * rem;
    no.acc -= rem;
    return sum;
}

/* one NES frame of audio (533 or 534 samples) -> out; returns the count */
int apu_frame(short *out)
{
    int n, i, q, done = 0;
    frac += 32000;
    n = (int)(frac / 60);
    frac %= 60;
    for (q = 1; q <= 4; q++) {
        int end = n * q / 4;
        for (i = done; i < end; i++) {
            unsigned long m = 752UL * (unsigned long)(pulse_sample(&pu[0], 0) + pulse_sample(&pu[1], 1))
                              + 851UL * (unsigned long)tri_sample() + 494UL * (unsigned long)noise_sample();
            long x = (long)(((m >> 12) * 3) >> 4);  /* all channels at full: ~28000 */
            long y = x - hp_x + ((hp_y * 254) >> 8);
            hp_x = x;
            hp_y = y;
            out[i] = (short)(y > 32767 ? 32767 : y < -32768 ? -32768 : y);
        }
        done = end;
        quarter();
        if (!(q & 1))
            half();
    }
    return n;
}
