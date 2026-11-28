/* @fw code  0x1070E000 */
/* @fw const 0x1070F000 */
/* app_doomldr: loads C:\APP\DOOM.BIN from the SD card into image-pool RAM and runs it.  SIMULATION ONLY -- never flash.
 *
 * Linked into the launcher's own flash sector (0x10700000) next to the hello app, so a new Doom build is just a new
 * file on the card.  The launcher calls app_main(); with no C:\APP\DOOM.BIN on the card the hello app runs as before
 * (its app_main is renamed hello_main by the build).
 *
 * DOOM.BIN (decomp/mods/doom/tools/mkdoombin.py): 64-byte header | image (code, const, initialised data, linked at
 * header[8]) | relocations (16-bit halfword deltas, 0 = escape + 32-bit offset).  Checked: magic, format, API
 * version, sizes against the file size, 32-bit word sum.  The image + bss is one image-pool block (freed after the app
 * returns, and by the launcher at exit in any case).  No writable static data here (the launcher build has no RAM).
 */
#include "kxapp.h"

typedef unsigned char u8;
typedef unsigned short u16;
typedef unsigned long u32;
typedef int (*AppEntry)(const KxApi *api);

extern int hello_main(const KxApi *api);

#define DOOM_PATH  "C:\\APP\\DOOM.BIN"
#define MAGIC      0x4B58444DUL         /* 'KXDM' */
#define CHUNK      0x10000UL

/* a red screen for 3 s: the loader has no font; the reason is on the UART */
static int fail(const KxApi *api, long h, const char *why)
{
    static const u8 red[3] = {200, 0, 0};
    u32 i;
    api->log(why);
    if (h != 0)
        api->fclose(h);
    api->set_palette(red, 1, 1);
    for (i = 0; i < KX_FB_W * KX_FB_H; i++)
        api->fb[i] = 1;
    api->present();
    api->sleep_ms(3000);
    return 1;
}

static int read_all(const KxApi *api, long h, u8 *p, u32 n)
{
    u32 k;
    for (; n > 0; n -= k, p += k) {
        k = n > CHUNK ? CHUNK : n;
        if (api->should_quit() || api->fread(h, p, k) != (long)k)
            return 0;
    }
    return 1;
}

int app_main(const KxApi *api)
{
    u32 hd[16], i, sum, delta, off, nrel, *w;
    u16 *r, *rend;
    u8 *mem, *base, *rel;
    long h, size;
    int ret;
    h = api->fopen(DOOM_PATH);
    if (h == 0)
        return hello_main(api);
    size = api->fsize(h);
    if (api->fread(h, hd, 64) != 64 || hd[0] != MAGIC || hd[1] != 1 || hd[2] > api->version
        || hd[3] & 3 || hd[4] < hd[3] || hd[5] >= hd[3] || size != (long)(64 + hd[3] + hd[7]) || hd[4] > 0x2000000UL)
        return fail(api, h, "LDR: C:\\APP\\DOOM.BIN: bad header");
    mem = (u8 *)api->alloc(hd[4] + hd[7] + 16);
    if (mem == 0)
        return fail(api, h, "LDR: out of memory");
    base = (u8 *)(((u32)mem + 7) & ~7UL);
    rel = base + ((hd[4] + 3) & ~3UL);
    w = (u32 *)(rel + (hd[7] & ~3UL));
    *w = 0;                                         /* zero padding of the last checksum word */
    if (!read_all(api, h, base, hd[3]) || !read_all(api, h, rel, hd[7])) {
        api->free(mem);
        return fail(api, h, "LDR: read error");
    }
    api->fclose(h);
    sum = 0;
    for (w = (u32 *)base, i = hd[3] / 4; i > 0; i--)
        sum += *w++;
    for (w = (u32 *)rel, i = (hd[7] + 3) / 4; i > 0; i--)
        sum += *w++;
    if (sum != hd[9]) {
        api->free(mem);
        return fail(api, 0, "LDR: C:\\APP\\DOOM.BIN: checksum error");
    }
    delta = (u32)base - hd[8];                      /* relocate */
    r = (u16 *)rel;
    rend = (u16 *)(rel + hd[7]);
    for (off = 0, nrel = 0; r < rend; nrel++) {
        if (*r != 0)
            off += *r++;
        else {
            off = (u32)r[1] << 16 | r[2];
            r += 3;
        }
        {
            u16 *p = (u16 *)(base + 2 * off);
            u32 v = ((u32)p[0] << 16 | p[1]) + delta;
            p[0] = (u16)(v >> 16);
            p[1] = (u16)v;
        }
    }
    if (nrel != hd[6]) {
        api->free(mem);
        return fail(api, 0, "LDR: relocation table damaged");
    }
    api->memset(base + hd[3], 0, hd[4] - hd[3]);    /* bss */
    api->log("LDR: C:\\APP\\DOOM.BIN loaded");
    ret = ((AppEntry)(base + hd[5]))(api);
    api->free(mem);
    return ret;
}

/* keeps the CONST section a multiple of 4 bytes (build.sh adjusts the size) */
const unsigned char app_kpad_doomldr[5] = {0};

#pragma asm
;	.DATA.H	0x9FA0	; PAD (build.sh toggles this NOP to keep the code section a multiple of 4)
#pragma endasm
