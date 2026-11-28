/* kx_bench.c: memory-system benchmark on the camera (runs before Doom when C:\APP\BENCH.TXT exists).
 *
 * Question: why is Doom ~6x slower on the camera than in the simulator?  Everything Doom has (code, zone, WAD) is in
 * SDRAM at 0xC.......; SDRAM is also visible at 0x8....... (the same bytes; which view is cached is not known).
 * The loops in kx_bench_loops.asm are copied into a fresh SDRAM block and into internal SRAM (MemoryManager pool 5
 * or 4) and run from: the 0xC view, SRAM, and the 0x8 view (last: the only one never tried).  Columns: instruction
 * rate (M/s, 32-instruction NOP loop), then MB/s reading / writing a 64 KB SDRAM buffer through each view and
 * reading 4 KB of SRAM.  Each row is drawn as soon as it is done, so a hang shows where.
 */
#include <stdio.h>
#include <string.h>
#include "kxapp.h"
#include "kx_doom.h"

typedef unsigned long u32;
typedef unsigned long (*FwFn)();
typedef unsigned long (*BFn)(unsigned long, unsigned long, unsigned long);

#define FW_MM           0x101AEB26UL    /* MemoryManager::Instance(0) */
#define FW_MM_ALLOC     0x101AEB58UL    /* (mm, size, pool) */
#define FW_MM_FREE      0x101AEBA0UL    /* (mm, p) */
#define UNCACHE_BIT     0x40000000UL    /* 0xC....... <-> 0x8....... */

extern void kxb_code(void), kxb_nops(void), kxb_read(void), kxb_write(void), kxb_code_end(void);

#define NROW 3
#define NCOL 6
static const char *rown[NROW] = {"CODE 0XC", "CODE SRAM", "CODE 0X8"};
static long res[NROW][NCOL];            /* value x10, -1 = not run, -2 = n/a */

static void fmt(char *s, long v)
{
    if (v == -1)
        strcpy(s, "   ..");
    else if (v < 0)
        strcpy(s, "    -");
    else
        sprintf(s, "%3ld.%ld", v / 10, v % 10);
}

static void show(const char *status)
{
    char line[64], a[NCOL][8];
    int r, c;
    kx_screen("MEMORY BENCHMARK");
    sprintf(line, "%-10s %5s  %5s  %5s  %5s  %5s  %5s", "", "NOP", "RD C", "RD 8", "RD S", "WR C", "WR 8");
    kx_line(4, 24, line);
    sprintf(line, "%-10s %5s  %5s  %5s  %5s  %5s  %5s", "", "MIPS", "MB/S", "MB/S", "MB/S", "MB/S", "MB/S");
    kx_line(4, 34, line);
    for (r = 0; r < NROW; r++) {
        for (c = 0; c < NCOL; c++)
            fmt(a[c], res[r][c]);
        sprintf(line, "%-10s %s  %s  %s  %s  %s  %s", rown[r], a[0], a[1], a[2], a[3], a[4], a[5]);
        kx_line(4, 50 + 12 * r, line);
    }
    kx_line(4, 100, "C = SDRAM AT 0XC..  8 = SAME SDRAM AT 0X8..  S=SRAM");
    kx_line(4, 120, status);
    kx_show();
}

/* amount (instructions or bytes) since t0, in millions per second x10 */
static long rate(u32 t0, u32 amount)
{
    u32 ms = kx_api->ticks_ms() - t0;
    if (ms == 0)
        ms = 1;
    return (long)(amount * 10 / ms / 1000);
}

static void row(int r, char *code, u32 *d, u32 *s)
{
    BFn nops = (BFn)(code + ((char *)kxb_nops - (char *)kxb_code));
    BFn rd = (BFn)(code + ((char *)kxb_read - (char *)kxb_code));
    BFn wr = (BFn)(code + ((char *)kxb_write - (char *)kxb_code));
    u32 t0, *d8 = (u32 *)((u32)d & ~UNCACHE_BIT);
    show("RUNNING...");
    t0 = kx_api->ticks_ms();
    nops(200000UL, 0, 0);                        /* 6.4 M instructions */
    res[r][0] = rate(t0, 6400000UL);
    t0 = kx_api->ticks_ms();
    rd((u32)d, 16384, 32);                       /* 2 MB */
    res[r][1] = rate(t0, 2097152UL);
    t0 = kx_api->ticks_ms();
    rd((u32)d8, 16384, 32);
    res[r][2] = rate(t0, 2097152UL);
    if (s != 0) {
        t0 = kx_api->ticks_ms();
        rd((u32)s, 1024, 512);                   /* 4 KB x 512 = 2 MB */
        res[r][3] = rate(t0, 2097152UL);
    } else
        res[r][3] = -2;
    t0 = kx_api->ticks_ms();
    wr((u32)d, 16384, 32);
    res[r][4] = rate(t0, 2097152UL);
    t0 = kx_api->ticks_ms();
    wr((u32)d8, 16384, 32);
    res[r][5] = rate(t0, 2097152UL);
}

void kx_bench(void)
{
    u32 len = (u32)((char *)kxb_code_end - (char *)kxb_code), mm = 0, sram = 0, r, c;
    char *code = 0, *scode = 0;
    u32 *data = 0, *sdata = 0;
    char st[64];
    for (r = 0; r < NROW; r++)
        for (c = 0; c < NCOL; c++)
            res[r][c] = -1;
    code = (char *)kx_api->alloc(4096);
    data = (u32 *)kx_api->alloc(1024UL * 1024);  /* first 64 KB tested; all 1 MB read at the end (see below) */
    if (code == 0 || data == 0 || ((u32)code >> 28) != 0xC || ((u32)data >> 28) != 0xC) {
        show("NO SDRAM BLOCK AT 0XC.. (OR OUT OF MEMORY): NOT RUN");
        goto done;
    }
    memcpy(code, (void *)kxb_code, len);          /* written through the 0xC view; never executed before */
    mm = ((FwFn)FW_MM)(0);
    sram = ((FwFn)FW_MM_ALLOC)(mm, 4096UL + 512, 5UL);
    if (sram == 0)
        sram = ((FwFn)FW_MM_ALLOC)(mm, 4096UL + 512, 4UL);
    if (sram != 0) {
        sdata = (u32 *)sram;
        scode = (char *)(sram + 4096);
        memcpy(scode, (void *)kxb_code, len);
    }
    row(0, code, data, sdata);
    if (scode != 0)
        row(1, scode, data, sdata);
    else
        for (c = 0; c < NCOL; c++)
            res[1][c] = -2;
    row(2, (char *)((u32)code & ~UNCACHE_BIT), data, sdata);
    /* if the 0x8 view is a write-back cache, push its dirty lines out while the block is still ours */
    ((BFn)(void *)kxb_read)((u32)data & ~UNCACHE_BIT, 262144UL, 1);
    sprintf(st, "SRAM AT %08lX.  ANY KEY: START DOOM", sram);
    show(st);
done:
    if (sram != 0)
        ((FwFn)FW_MM_FREE)(mm, sram);
    if (code)
        kx_api->free(code);
    if (data)
        kx_api->free(data);
    kx_wait_key();
}
