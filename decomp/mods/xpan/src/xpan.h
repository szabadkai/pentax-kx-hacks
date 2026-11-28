/* xpan mod: shared definitions (simulation-only mod, see ../README.md). */
#ifndef XPAN_H
#define XPAN_H

typedef unsigned char u8;
typedef unsigned short u16;
typedef short s16;
typedef unsigned long u32;
typedef int (*F)();
typedef void (*VF)();

#define CALL(a)  ((F)(a))
#define B(p, o)  (*(u8 *)((char *)(p) + (o)))
#define H(p, o)  (*(u16 *)((char *)(p) + (o)))
#define W(p, o)  (*(u32 *)((char *)(p) + (o)))
#define P(p, o)  (*(void **)((char *)(p) + (o)))

typedef struct GuiRec { u32 id, type; const void *val; u32 flag; u16 w, h; } GuiRec;   /* 0x14 bytes */

/* The new JPEG size: GetImageSize id 41 (stock ids are 0..40) = 4288 x 1584 (65:24) */
#define XPAN_ID      41
#define XPAN_W       4288
#define XPAN_H       1584
#define DEV_H        2848           /* developed height of the stock 12M image */

/* Mod configuration in the const section (address: _g_xpan_cfg in finish.log): one-byte switches, see README. */
typedef struct XpanCfg {
    u8 use_resizer;   /* 0: main image = plane offset into the developed planes (no resizer B at 4288 wide);
                         1: stock path, resizer B crops (needs resizer B to accept 4288 px, unknown on hardware) */
    u8 lv_lines;      /* 1: live-view framing (lines / masks) when XPan is selected */
    u8 crop_preview;  /* 1: cropped screennail and thumbnail */
    u8 lv_mask;       /* live view, outside the band: 0 nothing, 1 half-transparent black, 2 opaque black */
} XpanCfg;
extern const XpanCfg g_xpan_cfg;

/* RecMenu1 (Rec tab 1) GUI ids */
#define M1_ROW       0x0E800047UL   /* "JPEG Recorded Pixels" row label (focus item) */
#define M1_LIST      0x0E800009UL   /* drop-down container (items 0x4B..0x4E = 12M/10M/6M/2M) */
#define M1_IT_12M    0x0E80004BUL
#define M1_IT_2M     0x0E80004EUL
#define M1_BOX       0x0E800056UL   /* drop-down frame (type 7) */
#define XP_ITEM      0x7A500001UL   /* our 5th item */
#define XP_HL        0x7A500002UL   /* its highlight bar */

#endif
