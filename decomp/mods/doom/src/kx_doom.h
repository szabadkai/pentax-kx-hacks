/* kx_doom.h: shared by the K-x front end files (SIMULATION ONLY). */
#ifndef KX_DOOM_H
#define KX_DOOM_H
#include <setjmp.h>
#include "kxapp.h"

#define KX_WAD_PATH "C:\\APP\\DOOM1.WAD"
#define KX_ARG_PATH "C:\\APP\\DOOMARGS.TXT"
#define KX_BENCH_PATH "C:\\APP\\BENCH.TXT"
#define KX_UNCACHED_PATH "C:\\APP\\UNCACHED.TXT"

extern const KxApi *kx_api;
extern jmp_buf kx_exit_jmp;     /* exit() / I_Quit / I_Error / power switch: longjmp here, back to the launcher */
extern int kx_exit_code;

int kx_heap_init(void);
void kx_heap_done(void);
void kx_files_done(void);
void kx_check_quit(void);        /* power switch moved: leave now */
void kx_message(const char *title, const char *msg, int wait);   /* text screen on the OSD layer */
void kx_progress(const char *what, unsigned long done, unsigned long total);
int kxv_present(const unsigned char *src, const unsigned long *pal, int palette_changed);   /* kx_video.c */
void kxv_text(const char *s);
void kxv_reset(void);
void kxv_done(void);
void kxv_stats(char *s);
int kxdoom_main(const KxApi *api);                       /* kx_cache.c: stage 1, the DOOM.BIN entry */
int kxdoom_core(const KxApi *api);                       /* doomgeneric_kx.c */
extern unsigned long kx_cached;                          /* kx_cache.c */
void *kx_to8(void *p);
void *kx_toC(void *p);
void kx_dcache_evict(void);
void kx_shutter_block(void);                              /* kx_shutter.c */
void kx_shutter_keep(void);
void kx_shutter_unblock(void);
void kx_bench(void);                                     /* kx_bench.c */
void kx_sound_pump(void);                                /* kx_sound.c */
void kx_sound_done(void);
void kx_screen(const char *title);
void kx_line(int x, int y, const char *s);
void kx_show(void);
void kx_wait_key(void);
#endif
