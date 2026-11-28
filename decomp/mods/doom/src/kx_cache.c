/* kx_cache.c: run Doom through the camera's cached view of SDRAM.
 *
 * The camera benchmark (kx_bench.c, 2026-11-14) showed: SDRAM at 0xC....... (where the launcher loads DOOM.BIN and
 * where every image-pool block lives) is UNCACHED: 48 M instructions/s, 8-23 MB/s reads.  The same SDRAM at
 * 0x8....... is CACHED: 164 M instructions/s, 100 MB/s reads.  Writes cost the same through both.
 *
 * Stage 1 (kxdoom_main, the entry the launcher calls, running uncached at B): copy the image to a new block C,
 * relocate the copy for C's 0x8 view, zero its bss, set kx_cached in it, evict the data cache, and call the copy's
 * kxdoom_core through 0x8.  From then on code, constants and statics are cached, and every block from the launcher
 * is used through 0x8 (kx_to8; given back with kx_toC).
 *
 * Coherency, without any cache-control register (the firmware never touches one):
 * - card reads (fread) still land through 0xC, the way the card driver is known to work; the data cache is evicted
 *   before (dirty lines out, if it is write-back) and after (stale lines out) each read into a cached buffer;
 * - the video layer is written through 0xC (kx_video.c), the launcher's OSD buffer is its own 0xC block;
 * - eviction = reading 512 KB of our own memory through 0x8 (any cache this core can have is far smaller);
 * - before Doom frees anything at exit, and again before stage 1 frees the copy, the cache is evicted, so no line
 *   of ours can be written back into memory the camera has reused;
 * - instruction cache: code is executed through 0x8 only at C.  A different Doom build executed at the same
 *   address since power-on would leave stale instructions there: C starts with a guard (magic + image sum); if a
 *   different build is found, the copy runs through 0xC (slow, correct) and the screen says to power-cycle.
 * C:\APP\UNCACHED.TXT: skip all of this (Doom as before, everything at 0xC).
 */
#include <stdio.h>
#include <string.h>
#include "kxapp.h"
#include "kx_doom.h"

typedef unsigned long u32;
typedef unsigned short u16;
typedef int (*AppEntry)(const KxApi *api);

#define VIEW_BIT    0x40000000UL        /* 0xC....... (uncached) <-> 0x8....... (cached) */
#define POOL0_LO    0xC0900000UL        /* image pool, the only memory the launcher hands out */
#define EVICT_BYTES (512UL * 1024)
#define SELF_MAGIC  0x4B58534CUL        /* 'KXSL' */
#define GUARD_MAGIC 0x4B584332UL        /* 'KXC2' */

/* filled in by tools/mkdoombin.py: magic, offset of kx_self in the image, image bytes, image + bss bytes,
 * relocation bytes, relocation count */
const u32 kx_self[6] = {SELF_MAGIC, 0, 0, 0, 0, 0};

u32 kx_cached;                          /* 1 in the copy running through 0x8 */
static u32 evict_base;                  /* 0x8 address of >= EVICT_BYTES of our own memory */
static volatile u32 sink;

void *kx_to8(void *p)
{
    u32 a = (u32)p;
    return kx_cached && a >= POOL0_LO ? (void *)(a & ~VIEW_BIT) : p;
}

void *kx_toC(void *p)
{
    u32 a = (u32)p;
    return kx_cached && a >= (POOL0_LO & ~VIEW_BIT) && a < 0x90000000UL ? (void *)(a | VIEW_BIT) : p;
}

static void evict_from(u32 base)
{
    const volatile u32 *p = (const volatile u32 *)base, *e = (const volatile u32 *)(base + EVICT_BYTES);
    u32 s = 0;
    for (; p < e; p += 4)               /* one word per 16 bytes */
        s += *p;
    sink = s;
}

void kx_dcache_evict(void)
{
    if (kx_cached && evict_base)
        evict_from(evict_base);
}

static int file_exists(const KxApi *api, const char *path)
{
    long h = api->fopen(path);
    if (h == 0)
        return 0;
    api->fclose(h);
    return 1;
}

static void relocate(u32 B, u32 tot, u32 rbytes, u32 C, u32 delta, u32 *count)
{
    const u16 *r = (const u16 *)(B + ((tot + 3) & ~3UL)), *rend = (const u16 *)((u32)r + rbytes);
    u32 off = 0, n = 0;
    for (; r < rend; n++) {
        if (*r != 0)
            off += *r++;
        else {
            off = (u32)r[1] << 16 | r[2];
            r += 3;
        }
        {
            u16 *p = (u16 *)(C + 2 * off);
            u32 v = ((u32)p[0] << 16 | p[1]) + delta;
            p[0] = (u16)(v >> 16);
            p[1] = (u16)v;
        }
    }
    *count = n;
}

int kxdoom_main(const KxApi *api)
{
    u32 B, img, tot, rbytes, nrel, C, C8, n, sum, i, now, old[4], *g, *w;
    char *blk;
    int ret, safe;
    kx_api = api;                       /* this (uncached) instance's own, for kx_message */
    if (kx_self[0] != SELF_MAGIC || kx_self[2] == 0 || api->version < 2 || file_exists(api, KX_UNCACHED_PATH))
        return kxdoom_core(api);
    B = (u32)kx_self - kx_self[1];
    img = kx_self[2];
    tot = kx_self[3];
    rbytes = kx_self[4];
    nrel = kx_self[5];
    if ((B >> 28) != 0xC || tot < EVICT_BYTES)
        return kxdoom_core(api);
    blk = (char *)api->alloc(tot + 64);
    if (blk == 0 || ((u32)blk >> 28) != 0xC)
        return kxdoom_core(api);
    C = ((u32)blk + 16 + 15) & ~15UL;   /* guard: the 4 words before C (magic, sum, size, launch time) */
    C8 = C & ~VIEW_BIT;
    g = (u32 *)(C - 16);
    for (i = 0; i < 4; i++)             /* what the last run left there (read through 0xC: memory itself) */
        old[i] = g[i];
    memcpy((void *)C, (void *)B, img);  /* written through 0xC: straight to memory */
    relocate(B, tot, rbytes, C, C8 - B, &n);
    if (n != nrel) {
        api->log("DOOM: stage 1: relocation count mismatch, running uncached");
        api->free(blk);
        return kxdoom_core(api);
    }
    for (sum = 0, w = (u32 *)C, i = img / 4; i > 0; i--)
        sum += *w++;
    now = api->ticks_ms();
    /* stale instructions are only possible if this power cycle executed a different copy here (the clock restarts at
     * 0 on every power-on, so a guard from before it carries a later time) */
    safe = old[0] != GUARD_MAGIC || (old[1] == sum && old[2] == img) || old[3] > now;
    if (!safe)
        relocate(B, tot, rbytes, C, VIEW_BIT, &n);  /* run the copy through 0xC instead */
    memset((void *)(C + img), 0, tot - img);
    *(u32 *)(C + ((u32)&kx_cached - B)) = 1;
    *(u32 *)(C + ((u32)&evict_base - B)) = C8;
    if (safe) {
        g[0] = GUARD_MAGIC;
        g[1] = sum;
        g[2] = img;
        g[3] = now;
    }
    evict_from(B & ~VIEW_BIT);          /* no stale data line (of the copy or anything else) left */
    if (!safe) {
        kx_message("DOOM", "A DIFFERENT DOOM.BIN RAN SINCE THE CAMERA WAS TURNED ON.\n\nRUNNING SLOWLY THIS TIME. "
                   "TURN THE CAMERA OFF AND ON FOR FULL SPEED.", 0);
        api->sleep_ms(3000);
    }
    api->log(safe ? "DOOM: stage 1: running through the cached view" : "DOOM: stage 1: guard: running uncached");
    ret = ((AppEntry)((safe ? C8 : C) + ((u32)kxdoom_core - B)))(api);
    evict_from(B & ~VIEW_BIT);          /* dirty lines of the copy out while the block is still ours */
    api->free(blk);
    return ret;
}
