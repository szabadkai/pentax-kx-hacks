/* host_main.c: headless host runner for the NES runtime (Mac/Linux).
 *
 *   nesrun ROM.nes [-n FRAMES] [-interp] [-hash FILE] [-shot N:FILE.ppm]... [-input SCRIPT] [-state FILE] [-q]
 *
 *   -interp      interpreter only (the reference for lockstep checks)
 *   -hash FILE   one line per frame: frame number and CRC of CPU registers + RAM + PPU-visible frame
 *   -shot N:F    write frame N (1-based) as a PPM
 *   -input F     lines "FROM TO BUTTONS" (frames, inclusive; buttons from A B s(elect) S(tart) U D L R)
 *   -state F     at exit: registers + RAM as raw bytes (fuzz tests)
 *   -wav F       the APU output, 32 kHz 16-bit mono
 *   -sdl         (host_sdl.c build only) show the game in a window, keyboard input
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <setjmp.h>
#include "nes.h"

static jmp_buf quit_jmp;
static long max_frames = 600;
static FILE *hashf;
static struct { long n; const char *path; } shots[32];
static int nshots, quiet;
static struct { long from, to; unsigned pad; } inp[256];
static int ninp;

/* NES palette (2C02, commonly used values) */
static const u8 nes_rgb[64][3] = {
    {84,84,84},{0,30,116},{8,16,144},{48,0,136},{68,0,100},{92,0,48},{84,4,0},{60,24,0},{32,42,0},{8,58,0},
    {0,64,0},{0,60,0},{0,50,60},{0,0,0},{0,0,0},{0,0,0},{152,150,152},{8,76,196},{48,50,236},{92,30,228},
    {136,20,176},{160,20,100},{152,34,32},{120,60,0},{84,90,0},{40,114,0},{8,124,0},{0,118,40},{0,102,120},
    {0,0,0},{0,0,0},{0,0,0},{236,238,236},{76,154,236},{120,124,236},{176,98,236},{228,84,236},{236,88,180},
    {236,106,100},{212,136,32},{160,170,0},{116,196,0},{76,208,32},{56,204,108},{56,180,204},{60,60,60},{0,0,0},
    {0,0,0},{236,238,236},{168,204,236},{188,188,236},{212,178,236},{236,174,236},{236,174,212},{236,180,176},
    {228,196,144},{204,210,120},{180,222,120},{168,226,144},{152,226,180},{160,214,228},{160,162,160},{0,0,0},
    {0,0,0}
};

static u32 crc_upd(u32 c, const u8 *p, unsigned long n)
{
    while (n--) {
        int k;
        c ^= *p++;
        for (k = 0; k < 8; k++)
            c = (c >> 1) ^ (0xEDB88320UL & (0UL - (c & 1)));
    }
    return c;
}

#ifdef RC_TRACE
static FILE *tracef;
void rc_trace(unsigned pc, unsigned a, unsigned x, unsigned y)
{
    if (!tracef)
        tracef = fopen(getenv("NES_TRACE") ? getenv("NES_TRACE") : "trace.txt", "w");
    fprintf(tracef, "%04X A%02X X%02X Y%02X S%02X\n", pc, a, x, y, cpu.s);
}
#endif

void plat_log(const char *s)
{
    if (!quiet)
        fprintf(stderr, "[nes] %s\n", s);
}

static FILE *wavf;
static unsigned long wav_samples;

void plat_audio(const short *s, int n)
{
    int k;
    if (!wavf)
        return;
    for (k = 0; k < n; k++) {
        unsigned char b[2];
        b[0] = (unsigned char)(s[k] & 0xFF);
        b[1] = (unsigned char)((s[k] >> 8) & 0xFF);
        fwrite(b, 1, 2, wavf);
    }
    wav_samples += n;
}

static void wav_header(FILE *f, unsigned long n)
{
    unsigned char h[44];
    unsigned long v[] = { 36 + 2 * n, 16, 0x00010001UL, 32000, 64000, 0x00100002UL, 2 * n };
    int k;
    memcpy(h, "RIFF", 4); memcpy(h + 8, "WAVEfmt ", 8); memcpy(h + 36, "data", 4);
    for (k = 0; k < 4; k++) {
        h[4 + k] = (unsigned char)(v[0] >> (8 * k)); h[16 + k] = (unsigned char)(v[1] >> (8 * k));
        h[20 + k] = (unsigned char)(v[2] >> (8 * k)); h[24 + k] = (unsigned char)(v[3] >> (8 * k));
        h[28 + k] = (unsigned char)(v[4] >> (8 * k)); h[32 + k] = (unsigned char)(v[5] >> (8 * k));
        h[40 + k] = (unsigned char)(v[6] >> (8 * k));
    }
    fseek(f, 0, SEEK_SET);
    fwrite(h, 1, 44, f);
}

static void write_ppm(const char *path, const u8 *fb)
{
    FILE *f = fopen(path, "wb");
    int k;
    if (!f)
        return;
    fprintf(f, "P6\n%d %d\n255\n", NES_W, NES_H);
    for (k = 0; k < NES_W * NES_H; k++)
        fwrite(nes_rgb[fb[k] & 63], 1, 3, f);
    fclose(f);
}

void plat_frame(const u8 *fb)
{
    long n = (long)nes_frames + 1;      /* this frame's number */
    int k;
    if (hashf) {
        u8 r[8];
        u32 c;
        r[0] = (u8)cpu.a; r[1] = (u8)cpu.x; r[2] = (u8)cpu.y; r[3] = (u8)cpu.s;
        r[4] = (u8)cpu.c; r[5] = (u8)(cpu.z == 0); r[6] = (u8)(cpu.n >> 7); r[7] = (u8)cpu.v;
        c = crc_upd(0xFFFFFFFFUL, RAM, sizeof RAM);
        fprintf(hashf, "%ld ram %08lx fb %08lx\n", n, (unsigned long)c,
                (unsigned long)crc_upd(0xFFFFFFFFUL, fb, NES_W * NES_H));
        (void)r;
    }
    for (k = 0; k < nshots; k++)
        if (shots[k].n == n)
            write_ppm(shots[k].path, fb);
    nes_pad = 0;
    for (k = 0; k < ninp; k++)
        if (n >= inp[k].from && n <= inp[k].to)
            nes_pad |= inp[k].pad;
    if (n >= max_frames)
        longjmp(quit_jmp, 1);
}

static void load_input(const char *path)
{
    FILE *f = fopen(path, "r");
    char line[128], b[64];
    if (!f) {
        perror(path);
        exit(1);
    }
    while (fgets(line, sizeof line, f) && ninp < 256) {
        long a, z;
        unsigned p = 0;
        const char *q;
        if (line[0] == '#' || sscanf(line, "%ld %ld %63s", &a, &z, b) != 3)
            continue;
        for (q = b; *q; q++)
            p |= *q == 'A' ? 1 : *q == 'B' ? 2 : *q == 's' ? 4 : *q == 'S' ? 8 : *q == 'U' ? 16 : *q == 'D' ? 32
                 : *q == 'L' ? 64 : *q == 'R' ? 128 : 0;
        inp[ninp].from = a;
        inp[ninp].to = z;
        inp[ninp].pad = p;
        ninp++;
    }
    fclose(f);
}

int main(int argc, char **argv)
{
    const char *rom = 0, *state = 0;
    FILE *f;
    u8 *buf;
    long sz;
    int k, r;
    for (k = 1; k < argc; k++) {
        if (!strcmp(argv[k], "-n") && k + 1 < argc)
            max_frames = atol(argv[++k]);
        else if (!strcmp(argv[k], "-interp"))
            rc_force_interp = 1;
        else if (!strcmp(argv[k], "-q"))
            quiet = 1;
        else if (!strcmp(argv[k], "-hash") && k + 1 < argc)
            hashf = fopen(argv[++k], "w");
        else if (!strcmp(argv[k], "-wav") && k + 1 < argc) {
            wavf = fopen(argv[++k], "wb");
            fseek(wavf, 44, SEEK_SET);
        } else if (!strcmp(argv[k], "-state") && k + 1 < argc)
            state = argv[++k];
        else if (!strcmp(argv[k], "-input") && k + 1 < argc)
            load_input(argv[++k]);
        else if (!strcmp(argv[k], "-shot") && k + 1 < argc && nshots < 32) {
            char *c = strchr(argv[++k], ':');
            if (!c)
                return 2;
            *c = 0;
            shots[nshots].n = atol(argv[k]);
            shots[nshots].path = c + 1;
            nshots++;
        } else
            rom = argv[k];
    }
    if (!rom) {
        fprintf(stderr, "usage: nesrun ROM.nes [-n N] [-interp] [-hash F] [-shot N:F.ppm] [-input F] [-state F]\n");
        return 2;
    }
    f = fopen(rom, "rb");
    if (!f) {
        perror(rom);
        return 1;
    }
    fseek(f, 0, SEEK_END);
    sz = ftell(f);
    fseek(f, 0, SEEK_SET);
    buf = malloc(sz);
    if (fread(buf, 1, sz, f) != (size_t)sz)
        return 1;
    fclose(f);
    r = nes_load(buf, (u32)sz);
    if (r) {
        fprintf(stderr, "load failed (%d)\n", r);
        return 1;
    }
    if (!setjmp(quit_jmp))
        nes_reset();
    if (state) {
        FILE *o = fopen(state, "wb");
        u8 regs[8];
        regs[0] = (u8)cpu.a; regs[1] = (u8)cpu.x; regs[2] = (u8)cpu.y; regs[3] = (u8)cpu.s;
        regs[4] = (u8)cpu.c; regs[5] = (u8)(cpu.z == 0); regs[6] = (u8)(cpu.n >> 7); regs[7] = (u8)cpu.v;
        fwrite(regs, 1, 8, o);
        fwrite(RAM, 1, sizeof RAM, o);
        fclose(o);
    }
    if (hashf)
        fclose(hashf);
    if (wavf) {
        wav_header(wavf, wav_samples);
        fclose(wavf);
    }
    if (!quiet)
        fprintf(stderr, "[nes] %lu frames\n", nes_frames);
    return 0;
}
