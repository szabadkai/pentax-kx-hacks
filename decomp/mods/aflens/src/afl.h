/* aflens mod: shared definitions (simulation-only mod, see ../README.md). */
#ifndef AFL_H
#define AFL_H

typedef unsigned char u8;
typedef unsigned short u16;
typedef short s16;
typedef unsigned long u32;
typedef int (*F)();
typedef void (*VF)();

#define CALL(a)  ((F)(a))
#define B(p, o)  (*(u8 *)((char *)(p) + (o)))
#define W(p, o)  (*(u32 *)((char *)(p) + (o)))
#define P(p, o)  (*(void **)((char *)(p) + (o)))

typedef struct VSlot { s16 adj; s16 zero; VF fn; } VSlot;          /* screen vtable slot */
typedef struct GuiRec { u32 id, type; const void *val; u32 flag; u16 w, h; } GuiRec;   /* 0x14 bytes */

#define AFL_STEP_UM     10
#define AFL_MAX_STEPS   20          /* +-200 um */
#define AFL_SLOT        0x3D        /* App screen slot used while our screen is shown (the AF TEST slot) */

/* UI key codes (kx-map-ui.md section 5) */
#define KEY_SWS    0
#define KEY_SWR    1
#define KEY_OK     5
#define KEY_RIGHT  7
#define KEY_LEFT   8
#define KEY_PLAY   0x0C
#define KEY_MENU   0x0E
#define KEY_GREEN  0x16

/* MenuScreen fields */
#define SCR_HOST   0x60

/* Setup tab 4 page */
#define S4_Y       320              /* 6th row (rows at 80 + 48 n) */
#define S4_G       0x7AF00000UL
#define S4_LABEL   0x7AF00001UL
#define S4_HL      0x7AF00002UL
#define S4_BAR     0x7AF00003UL
#define S4_ARROW   0x7AF00004UL

/* AF screen object = MenuScreen (0x90) + these */
#define SC_STOCK   0x90             /* the stock object of App slot 0x3D, put back on Leave */
#define SC_S4      0x94
#define SC_KEY     0x98             /* lens key: kind << 16 | lens number; 0 = no CPU lens */
#define SC_STEPS   0x9C             /* edited value, 10 um steps */
#define SC_PLENS   0xA0             /* text parts with RAM message rows */
#define SC_PVAL    0xA4
#define SC_ROWL    0xA8             /* 21 language pointers -> SC_BUFL */
#define SC_ROWV    0xFC             /* 21 language pointers -> SC_BUFV */
#define SC_BUFL    0x150            /* 32 bytes, char - 9 encoded */
#define SC_BUFV    0x170            /* 16 bytes */
#define SC_BACK    0x180            /* 1: Setup 4 focuses our row on its next Enter */
#define SC_ROWS4   0x184            /* 21 language pointers -> the Setup-4 row label (finds this object) */
#define SC_SIZE    0x1D8

#define SC_ROOT    0x7AF10000UL
#define SC_BG      0x7AF10001UL
#define SC_LINE    0x7AF10002UL
#define SC_TITLE   0x7AF10003UL
#define SC_LENS    0x7AF10004UL
#define SC_VALG    0x7AF10005UL
#define SC_BAR     0x7AF10006UL
#define SC_NAME    0x7AF10007UL
#define SC_VAL     0x7AF10008UL
#define SC_LEFT    0x7AF10009UL
#define SC_RIGHT   0x7AF1000AUL
#define SC_HELP1   0x7AF1000BUL
#define SC_HELP2   0x7AF1000CUL
#define SC_HELP3   0x7AF1000DUL
#define SC_MENUI   0x7AF1000EUL
#define SC_MENUT   0x7AF1000FUL
#define SC_OKI     0x7AF10010UL
#define SC_OKT     0x7AF10011UL

int afl_steps_for(u32 key);
void afl_store(u32 key, int steps);
u32 afl_lens_key(const u8 *p);
u32 afl_cur_lens_key(void);
void afl_apply(void);
void afl_evt(void *flag, int bits);
void afl_boot(void *sender, int base);
void afl_s4_build(void *t, int arg);
u32 afl_s4_focus(void *t, u32 c);
void afl_s4_fin(void *t, u32 id);
void afl_s4_fout(void *t, u32 id);
void afl_s4_key(void *t, int key, int arg);
void afl_scr_build(void *t, int arg);
u32 afl_scr_focus(void *t, u32 c);
void afl_scr_enter(void *t, void *arg);
int afl_scr_leave(void *t);
void afl_scr_key(void *t, int key, int arg);
extern const VSlot g_afl_s4_vt[];
extern const VSlot g_afl_scr_vt[];

#endif
