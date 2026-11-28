/* host_sdl.c: play the recompiled game on the Mac (SDL2).  host/play.sh ROM.nes builds and starts it.
 * Keys: arrows, X = A, Z = B, Enter = Start, Right Shift = Select, Tab = interpreter on/off is not possible at run
 * time (start with -interp), Esc = quit.
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <setjmp.h>
#include <SDL.h>
#include "nes.h"

static jmp_buf quit_jmp;
static SDL_Renderer *ren;
static SDL_Texture *tex;
static Uint64 t_next, freq;
static u32 argb[64];
static const u32 nes_rgb[64] = {
    0x545454, 0x001E74, 0x081090, 0x300088, 0x440064, 0x5C0030, 0x540400, 0x3C1800, 0x202A00, 0x083A00, 0x004000,
    0x003C00, 0x00323C, 0x000000, 0x000000, 0x000000, 0x989698, 0x084CC4, 0x3032EC, 0x5C1EE4, 0x8814B0, 0xA01464,
    0x982220, 0x783C00, 0x545A00, 0x287200, 0x087C00, 0x007628, 0x006678, 0x000000, 0x000000, 0x000000, 0xECEEEC,
    0x4C9AEC, 0x787CEC, 0xB062EC, 0xE454EC, 0xEC58B4, 0xEC6A64, 0xD48820, 0xA0AA00, 0x74C400, 0x4CD020, 0x38CC6C,
    0x38B4CC, 0x3C3C3C, 0x000000, 0x000000, 0xECEEEC, 0xA8CCEC, 0xBCBCEC, 0xD4B2EC, 0xECAEEC, 0xECAED4, 0xECB4B0,
    0xE4C490, 0xCCD278, 0xB4DE78, 0xA8E290, 0x98E2B4, 0xA0D6E4, 0xA0A2A0, 0x000000, 0x000000
};

void plat_log(const char *s)
{
    fprintf(stderr, "[nes] %s\n", s);
}

static SDL_AudioDeviceID audio;

void plat_audio(const short *s, int n)
{
    if (audio && SDL_GetQueuedAudioSize(audio) < 32000 / 5 * 2)  /* keep at most ~200 ms queued */
        SDL_QueueAudio(audio, s, (Uint32)n * 2);
}

void plat_frame(const u8 *fb)
{
    static u32 px[NES_W * NES_H];
    SDL_Event e;
    const Uint8 *k;
    unsigned p = 0;
    int i;
    Uint64 now;
    for (i = 0; i < NES_W * NES_H; i++)
        px[i] = argb[fb[i] & 63];
    SDL_UpdateTexture(tex, 0, px, NES_W * 4);
    SDL_RenderClear(ren);
    SDL_RenderCopy(ren, tex, 0, 0);
    SDL_RenderPresent(ren);
    while (SDL_PollEvent(&e))
        if (e.type == SDL_QUIT || (e.type == SDL_KEYDOWN && e.key.keysym.sym == SDLK_ESCAPE))
            longjmp(quit_jmp, 1);
    k = SDL_GetKeyboardState(0);
    if (k[SDL_SCANCODE_X]) p |= 0x01;
    if (k[SDL_SCANCODE_Z]) p |= 0x02;
    if (k[SDL_SCANCODE_RSHIFT]) p |= 0x04;
    if (k[SDL_SCANCODE_RETURN]) p |= 0x08;
    if (k[SDL_SCANCODE_UP]) p |= 0x10;
    if (k[SDL_SCANCODE_DOWN]) p |= 0x20;
    if (k[SDL_SCANCODE_LEFT]) p |= 0x40;
    if (k[SDL_SCANCODE_RIGHT]) p |= 0x80;
    nes_pad = p;
    t_next += freq / 60;
    now = SDL_GetPerformanceCounter();
    if (now < t_next)
        SDL_Delay((Uint32)((t_next - now) * 1000 / freq));
    else if (now > t_next + freq / 10)
        t_next = now;
}

int main(int argc, char **argv)
{
    FILE *f;
    u8 *buf;
    long sz;
    int i;
    SDL_Window *win;
    if (argc < 2) {
        fprintf(stderr, "usage: nesplay ROM.nes [-interp]\n");
        return 2;
    }
    if (argc > 2 && !strcmp(argv[2], "-interp"))
        rc_force_interp = 1;
    f = fopen(argv[1], "rb");
    if (!f) {
        perror(argv[1]);
        return 1;
    }
    fseek(f, 0, SEEK_END);
    sz = ftell(f);
    fseek(f, 0, SEEK_SET);
    buf = malloc(sz);
    if (fread(buf, 1, sz, f) != (size_t)sz || nes_load(buf, (u32)sz)) {
        fprintf(stderr, "cannot load %s\n", argv[1]);
        return 1;
    }
    fclose(f);
    for (i = 0; i < 64; i++)
        argb[i] = 0xFF000000u | nes_rgb[i];
    SDL_Init(SDL_INIT_VIDEO | SDL_INIT_AUDIO);
    {
        SDL_AudioSpec want;
        SDL_zero(want);
        want.freq = 32000;
        want.format = AUDIO_S16SYS;
        want.channels = 1;
        want.samples = 512;
        audio = SDL_OpenAudioDevice(0, 0, &want, 0, 0);
        if (audio)
            SDL_PauseAudioDevice(audio, 0);
    }
    win = SDL_CreateWindow("NES (recompiled)", SDL_WINDOWPOS_CENTERED, SDL_WINDOWPOS_CENTERED, NES_W * 3, NES_H * 3, 0);
    ren = SDL_CreateRenderer(win, -1, SDL_RENDERER_ACCELERATED | SDL_RENDERER_PRESENTVSYNC * 0);
    SDL_RenderSetLogicalSize(ren, NES_W, NES_H);
    tex = SDL_CreateTexture(ren, SDL_PIXELFORMAT_ARGB8888, SDL_TEXTUREACCESS_STREAMING, NES_W, NES_H);
    freq = SDL_GetPerformanceFrequency();
    t_next = SDL_GetPerformanceCounter();
    if (!setjmp(quit_jmp))
        nes_reset();
    SDL_Quit();
    return 0;
}
