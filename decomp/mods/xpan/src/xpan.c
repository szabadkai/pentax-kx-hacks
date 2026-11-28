/* @fw code  0x10680000 */
/* @fw const 0x10682000 */
/* xpan: XPan 65:24 JPEG size for the K-x 1.03 DSP firmware.  SIMULATION ONLY -- not for a camera.
 *
 * Setting 0x4F (JPEG Recorded Pixels) holds the GetImageSize id; stock values 1/2/4/7 = 12M/10M/6M/2M.  This mod
 * adds id 41 = 4288 x 1584 (65:24 centre crop of the 4288 x 2848 developed image):
 *   - GetImageSize: the default case (ids >= 41 and 21) jumps here; id 41 -> 4288 x 1584, else 640 x 480 as stock.
 *   - Capture: a request whose output size is 4288 x 1584 is an XPan request.
 *       * PrepFRes (stage 0B): the IPU's quarter-size copy ("out2", source of the screennail and thumbnail) is cut to
 *         the 65:24 band before the letterbox geometry is computed, so both previews show the crop.
 *       * plane-offset mode (default, g_xpan_cfg.use_resizer = 0): the resize flag is cleared and PrepJpegEncode
 *         (stage 0D) points the main descriptor 632 rows into the developed planes with height 1584, so the JPEG
 *         encoder reads the crop directly (as the stock 3:2 path reads 4288 of 4352 columns).  No resizer B job.
 *       * use_resizer = 1: stock path (resizer B crops), as the 16:9 sizes do.
 *   - Instant review: the band is centred in the review buffer instead of top-aligned.
 *   - Menu: Rec 1 > JPEG Recorded Pixels gets a 5th drop-down item "XPan" (value 41).
 *   - Live view: when setting 0x4F = 41 the grid widgets become framelines at the crop edges and masks outside it.
 * Every hook passes straight through when the size is not XPan, so other captures are unchanged.
 */
#include "xpan.h"
#include "xpan_gen.h"

/* ---------------------------------------------------------------- firmware entry points (fw 1.03) */
#define FW_CS_GET        0x103CF090UL   /* CamSettings::Get(cs, id) */
#define FW_CROP          0x103C8272UL   /* CalcCenterCrop(tmp, src desc, dst desc, &top, &rows) */
#define FW_GUI_FACTORY   0x101B44E0UL
#define FW_GUI_REGISTER  0x101B4518UL   /* (factory, table) */
#define FW_GUI_CREATE    0x101B4574UL   /* (factory, id, x, y) -> part */
#define FW_GUI_ADD       0x101B09A6UL   /* (group, child) */
#define FW_GUI_DECOR     0x101B2464UL   /* (group, part): shown while the group has the focus */
#define FW_GUI_LINK      0x101B249EUL   /* (from, to, dir) 9 = down, 10 = up */
#define FW_GUI_UNLINK    0x101B24FEUL
#define FW_GUI_SHIFT     0x101B0A96UL   /* Canvas::SetShiftInfo(container, part, index, 0xC) */
#define FW_GUI_STATE     0x101B0B76UL   /* (container, on, selected id) */
#define FW_GUI_SETSIZE   0x101B3024UL   /* (part, Size *) */
#define FW_SCR_GETPART   0x101E5444UL   /* MenuScreen::GetPart(screen, id) */
#define FW_M1_BUILD      0x101BCE2EUL   /* Scr0E80_RecMenu1 vtable slots we wrap */
#define FW_M1_FOCUS      0x101BE828UL
#define FW_M1_FIN        0x101BE8DEUL
#define FW_M1_FOUT       0x101BEB2AUL
#define FW_M1_SHOTS      0x101BF130UL   /* (t, value): shots-remaining / guide for the highlighted size */
#define FW_M1_GUIDE      0x101C1162UL   /* (t, in drop-down) */

/* ---------------------------------------------------------------- helpers */
static int vcall(void *o, int vpoff, int slot, int a, int b)
{
    char *vt = (char *)P(o, vpoff);
    return CALL(W(vt, slot + 4))((char *)o + *(s16 *)(vt + slot), a, b);
}

static void *part(void *scr, u32 id)
{
    return (void *)CALL(FW_SCR_GETPART)(scr, id);
}

static void set_h(void *p, unsigned w, unsigned h)
{
    u32 sz[2];
    sz[0] = w;
    sz[1] = h;
    CALL(FW_GUI_SETSIZE)(p, sz);
}

/* setting 0x4F through a screen's CamSettings (MenuScreen +0x50) */
static int size_setting(void *scr)
{
    return CALL(FW_CS_GET)(P(scr, 0x50), 0x4F);
}

/* ---------------------------------------------------------------- GetImageSize (0x103D22FC) */
/* Patched default case at 0x103D24F2: reached for id >= 41 (r5 = id) and for case 21 (r5 = 21 << 2 = 84). */
void xpan_gis_dflt(void *self, unsigned id, u16 *w, u16 *h)
{
    if (id == XPAN_ID) {
        *w = XPAN_W;
        *h = XPAN_H;
    } else {
        *w = 640;
        *h = 480;
    }
}

/* ---------------------------------------------------------------- capture */
/* plane descriptor: +4 Y, +8 Cb, +0xC Cr, +0x10 W, +0x12 H, +0x14 Y stride (chroma 4:2:2, stride / 2) */
#define D_Y   0x04
#define D_CB  0x08
#define D_CR  0x0C
#define D_W   0x10
#define D_H   0x12
#define D_S   0x14
#define RQ_OUTW    0x25C
#define RQ_OUTH    0x25E
#define RQ_RESIZE  0x49
#define RQ_MAIN    0x9D0
#define RQ_OUT2    0x9B4

static int xpan_req(char *rq)
{
    return H(rq, RQ_OUTW) == XPAN_W && H(rq, RQ_OUTH) == XPAN_H;
}

/* Cut a descriptor to the 65:24 band (centre rows), keeping the width.  Does nothing when it is already 65:24. */
static void band(char *d)
{
    unsigned w = H(d, D_W), h = H(d, D_H), s = H(d, D_S);
    unsigned rows = ((w * XPAN_H / XPAN_W) + 1) & ~1U, top;
    if (h <= rows + 4)
        return;
    top = ((h - rows) / 2) & ~1U;
    W(d, D_Y) += top * s;
    W(d, D_CB) += top * (s / 2);
    W(d, D_CR) += top * (s / 2);
    H(d, D_H) = (u16)rows;
}

/* Fill rows [y0, y1) of a 4:2:2 plane set with black (Y 0x00, Cb/Cr 0x80). */
static void fill_rows(char *d, unsigned y0, unsigned y1)
{
    unsigned s = H(d, D_S), y, x;
    u32 *p;
    for (y = y0; y < y1; y++) {
        p = (u32 *)(W(d, D_Y) + y * s);
        for (x = 0; x < s / 4; x++)
            p[x] = 0;
        p = (u32 *)(W(d, D_CB) + y * (s / 2));
        for (x = 0; x < s / 8; x++)
            p[x] = 0x80808080UL;
        p = (u32 *)(W(d, D_CR) + y * (s / 2));
        for (x = 0; x < s / 8; x++)
            p[x] = 0x80808080UL;
    }
}

/* Letterbox bars of a preview plane set (the content rows are written by the FRes job afterwards). */
static void bars(char *src, char *d)
{
    u16 top = 0, rows = 0;
    unsigned h = H(d, D_H);
    CALL(FW_CROP)(0, src, d, &top, &rows);
    if (top < h && top + rows <= h) {
        fill_rows(d, 0, top);
        fill_rows(d, top + rows, h);
    }
}

#define RQ_SNAIL   0xA08
#define RQ_THUMB   0xA24

/* Replaces the CalcCenterCrop call in PrepFRes (0x103DD972; src = req + 0x9B4, dst = the screennail). */
void xpan_fres_crop(void *tmp, char *src, void *dst, u16 *top, u16 *rows)
{
    char *rq = src - RQ_OUT2;
    if (xpan_req(rq)) {
        if (g_xpan_cfg.crop_preview) {
            band(src);
        }
        if (!g_xpan_cfg.use_resizer)
            B(rq, RQ_RESIZE) = 0;          /* no resize job in stage 0C: the encoder reads the band in place */
    }
    CALL(FW_CROP)(tmp, src, dst, top, rows);
}

/* Called by the trampoline at the start of PrepJpegEncode (0x103DDCB0), r4 = request. */
void xpan_pre_jpeg(char *rq)
{
    char *d = rq + RQ_MAIN;
    if (!xpan_req(rq))
        return;
    if (!g_xpan_cfg.use_resizer && H(d, D_W) == XPAN_W && H(d, D_H) > XPAN_H)
        band(d);
    /* The wider XPan letterbox bars: black instead of left-over buffer contents.  Done here, after FRes, because
     * out2 (FRes's source) lies inside the screennail planes' memory (out2 Y = screennail Y + 0x8800). */
    if (g_xpan_cfg.crop_preview) {
        bars(rq + RQ_OUT2, rq + RQ_SNAIL);
        bars(rq + RQ_OUT2, rq + RQ_THUMB);
    }
}

/* ---------------------------------------------------------------- live-view framelines and masks */
/* LvOverlay_LayoutGrid(this, show) at 0x102DB2FA: six GuiRect line parts 0x015D0001..6 (1-3 vertical, 4-6
 * horizontal at cy - H/4, cy, cy + H/4 with cx/cy = this+0x30A/0x30C, W/H = this+0x300/0x302), palette index 0x10.
 * It lays them out only when line 1 is hidden; otherwise it just shows them again.
 * For XPan the grid is forced on; afterwards lines 4 and 6 are moved to the band edges, lines 3 and 5 hidden, and
 * lines 1 and 2 become the masks above and below the band (g_xpan_cfg.lv_mask). */
#define LV_W       0x300
#define LV_H       0x302
#define LV_CX      0x30A
#define LV_CY      0x30C
#define LV_GRIDON  0x33C
#define PT_VIS     0x08           /* GuiComponent: visible byte; +0 = its drawable */
#define RC_COLOUR  0x3C           /* GuiRect drawable: fill palette index, then width, height */
#define RC_W       0x3E

static void *lvp(void *t, unsigned k)
{
    return part(t, 0x015D0000UL + k);
}

static void show_part(void *p, int on)
{
    vcall(p, 0x24, 0x08, on, 0);
}

static void place(void *p, int x, int y, unsigned w, unsigned h, unsigned colour)
{
    u32 pt[2];
    pt[0] = (u32)x;
    pt[1] = (u32)y;
    H(P(p, 0), RC_COLOUR) = (u16)colour;
    vcall(p, 0x24, 0x10, (int)pt, 0);         /* SetPosition */
    set_h(p, w, h);                           /* SetSize; marks the part dirty */
}

static int vis(void *p)
{
    return B(p, PT_VIS);
}

/* Called by the hook stub before the stock layout.
 *  - Lines 1/2 get the stock colour back (that of line 3, never changed here); a no-op unless they were masks.
 *  - XPan leftovers (line 3 hidden while line 1, 2, 4 or 6 shows: the stock grid shows all six or none): hide 1, 2,
 *    4 and 6, so the stock code lays all six out again, or leaves them hidden when its gates (Show Grid, magnify, ...)
 *    say so.
 *  - XPan (and show): force the Show Grid flag for the stock call; the post-hook places the parts. */
void xpan_lv_pre(void *t, int show, u32 *save)
{
    void *p1, *p2, *p3, *p4, *p6;
    save[1] = 0;
    if (!show)
        return;
    p1 = lvp(t, 1);
    p2 = lvp(t, 2);
    p3 = lvp(t, 3);
    p4 = lvp(t, 4);
    p6 = lvp(t, 6);
    if (p1 == 0 || p2 == 0 || p3 == 0 || p4 == 0 || p6 == 0)
        return;
    H(P(p1, 0), RC_COLOUR) = H(P(p3, 0), RC_COLOUR);
    H(P(p2, 0), RC_COLOUR) = H(P(p3, 0), RC_COLOUR);
    if (!vis(p3) && (vis(p1) || vis(p2) || vis(p4) || vis(p6))) {
        show_part(p1, 0);
        show_part(p2, 0);
        show_part(p4, 0);
        show_part(p6, 0);
    }
    if (!g_xpan_cfg.lv_lines || size_setting(t) != XPAN_ID)
        return;
    save[0] = B(t, LV_GRIDON);
    save[1] = 1;
    B(t, LV_GRIDON) = 1;
}

/* Called after it: lines 4/6 on the band edges, lines 1/2 as the masks above and below it, lines 3/5 hidden. */
void xpan_lv_post(void *t, u32 *save)
{
    unsigned w, h, cx, cy, crop, x0, y0, top, bot, colour;
    if (!save[1])
        return;
    B(t, LV_GRIDON) = (u8)save[0];
    if (!vis(lvp(t, 3)))                          /* the stock gates kept the grid hidden */
        return;
    show_part(lvp(t, 3), 0);
    show_part(lvp(t, 5), 0);
    w = H(t, LV_W);
    h = H(t, LV_H);
    cx = H(t, LV_CX);
    cy = H(t, LV_CY);
    crop = (h * XPAN_H / DEV_H + 1) & ~1U;        /* 236 of 424 rows */
    x0 = cx >= w / 2 ? cx - w / 2 : 0;
    y0 = cy >= h / 2 ? cy - h / 2 : 0;
    top = cy - crop / 2;                          /* first row of the band */
    bot = cy + crop / 2;                          /* first row below it */
    colour = H(P(lvp(t, 3), 0), RC_COLOUR);       /* stock line colour */
    place(lvp(t, 4), x0, top - 1, w, 2, colour);
    place(lvp(t, 6), x0, bot - 1, w, 2, colour);
    if (g_xpan_cfg.lv_mask == 0) {
        show_part(lvp(t, 1), 0);
        show_part(lvp(t, 2), 0);
        return;
    }
    colour = g_xpan_cfg.lv_mask == 1 ? 0x10 : 0x00;   /* ROM palette: half-transparent black / opaque black */
    place(lvp(t, 1), x0, y0, w, top - y0, colour);
    place(lvp(t, 2), x0, bot, w, y0 + h - bot, colour);
    if (colour == 0x00) {                         /* opaque masks are the frame edge themselves */
        show_part(lvp(t, 4), 0);
        show_part(lvp(t, 6), 0);
    }
}

/* ---------------------------------------------------------------- Rec 1 menu: the 5th drop-down item */
static const GuiRec t_m1[] = {
    {XP_ITEM, 6, (const void *)r_xpan, 2, 0,     0},
    {XP_HL,   4, (const void *)0xA2,   2, 0xA0,  0x30},
    {0, 0, 0, 0, 0, 0}
};

void xpan_m1_build(void *t, int arg)
{
    void *f, *it, *hl, *g, *i12, *i2;
    CALL(FW_M1_BUILD)(t, arg);
    f = (void *)CALL(FW_GUI_FACTORY)();
    CALL(FW_GUI_REGISTER)(f, t_m1);
    it = (void *)CALL(FW_GUI_CREATE)(f, XP_ITEM, 464, 368);
    hl = (void *)CALL(FW_GUI_CREATE)(f, XP_HL, 464, 368);
    g = part(t, M1_LIST);
    i12 = part(t, M1_IT_12M);
    i2 = part(t, M1_IT_2M);
    CALL(FW_GUI_ADD)(g, it);
    CALL(FW_GUI_DECOR)(it, hl);
    CALL(FW_GUI_SHIFT)(g, it, 4, 0xC);
    /* 2M <-> XPan <-> 12M (the stock list wraps 2M <-> 12M) */
    CALL(FW_GUI_UNLINK)(i2, i12, 9);
    CALL(FW_GUI_UNLINK)(i12, i2, 10);
    CALL(FW_GUI_LINK)(i2, it, 9);
    CALL(FW_GUI_LINK)(it, i2, 10);
    CALL(FW_GUI_LINK)(it, i12, 9);
    CALL(FW_GUI_LINK)(i12, it, 10);
    set_h(part(t, M1_BOX), 164, 244);        /* drop-down frame: 4 x 48 + 4 -> 5 x 48 + 4 */
}

u32 xpan_m1_focus(void *t, u32 c)
{
    if (c == M1_LIST && B(t, 0xA1) == XPAN_ID) {
        vcall(part(t, XP_ITEM), 0x24, 0x38, 1, 0);
        return XP_ITEM;
    }
    return (u32)CALL(FW_M1_FOCUS)(t, c);
}

/* What sub_101C060A does for the stock items 0x4B..0x4E, for ours (value 41). */
void xpan_m1_fin(void *t, u32 id)
{
    u8 en;
    CALL(FW_M1_FIN)(t, id);                   /* host UI event, focused id -> this+0x88 */
    if (id != XP_ITEM)
        return;
    en = B(t, 0x98);
    B(t, 0xA4) = XPAN_ID;
    vcall(part(t, M1_LIST), 0x24, 0x30, en, 0);
    vcall(part(t, M1_ROW), 0x24, 0x30, en, 0);
    vcall(part(t, XP_ITEM), 0x24, 0x30, en, 0);
    if (en)
        CALL(FW_GUI_STATE)(part(t, M1_LIST), 1, XP_ITEM);
    CALL(FW_M1_SHOTS)(t, XPAN_ID);
    CALL(FW_M1_GUIDE)(t, 1);
}

void xpan_m1_fout(void *t, u32 id)
{
    if (id != XP_ITEM) {
        CALL(FW_M1_FOUT)(t, id);
        return;
    }
    vcall(part(t, M1_LIST), 0x24, 0x30, 0, 0);
    vcall(part(t, M1_ROW), 0x24, 0x30, 0, 0);
    vcall(part(t, XP_ITEM), 0x24, 0x30, 0, 0);
    CALL(FW_M1_SHOTS)(t, 0);
    CALL(FW_M1_GUIDE)(t, 0);
}

/* ---------------------------------------------------------------- hook stubs (assembly, after the last C function) */
/* _xpan_lv_hook: LvOverlay_LayoutGrid (0x102DB2FA) jumps here with r4 = this, r5 = show.
 *   pre(this, show, save) ; stock layout (its 4 replaced instructions, then 0x102DB302) ; post(this, save)
 * _xpan_tramp_jpeg: PrepJpegEncode (0x103DDCB0) jumps here with r4 = request: xpan_pre_jpeg(request), then its
 *   3 replaced instructions and back to 0x103DDCB8.
 * The last .DATA.H keeps the code section a multiple of 4 bytes (build.sh checks; drop it if the size changes). */
#pragma asm
	.global	_xpan_lv_hook
_xpan_lv_hook:
	ST	RP,@-R15
	ST	R5,@-R15
	ST	R4,@-R15
	ADDSP	#-8
	MOV	R15,R6
	LDI:32	#_xpan_lv_pre,R12
	CALL	@R12
	LD	@(R15,8),R4
	LD	@(R15,12),R5
	LDI:32	#_xpan_lv_orig,R12
	CALL	@R12
	LD	@(R15,8),R4
	MOV	R15,R5
	LDI:32	#_xpan_lv_post,R12
	CALL	@R12
	ADDSP	#16
	LD	@R15+,RP
	RET
_xpan_lv_orig:
	ST	RP,@-R15
	ENTER	#0x3C
	STM1	(R8,R9,R10,R11)
	MOV	R4,R8
	LDI:32	#0x102DB302,R12
	JMP	@R12
	.global	_xpan_tramp_jpeg
_xpan_tramp_jpeg:
	ST	RP,@-R15
	ST	R4,@-R15
	LDI:32	#_xpan_pre_jpeg,R12
	CALL	@R12
	LD	@R15+,R4
	LD	@R15+,RP
	LDI:8	#0x40,R13
	LDI:20	#0x116C,R0
	LDUB	@(R13,R4),R1
	LDI:32	#0x103DDCB8,R12
	JMP	@R12
;	.DATA.H	0x9FA0	; PAD (build.sh toggles this NOP to keep the code section a multiple of 4)
#pragma endasm

/* Added after the assembly stubs (2026-11-14) so that every entry point the card-9 image patched in keeps its address:
 * from that image the update then rewrites only 0x103D0000 (the new hook), 0x10680000 and 0x107F0000. */

/* Fill rows [y0, y1) of a 4:2:0 plane set (chroma at stride / 2, half the rows) with black. */
static void fill_420(char *d, unsigned y0, unsigned y1)
{
    unsigned s = H(d, D_S), n, x;
    u32 *p = (u32 *)(W(d, D_Y) + y0 * s);
    for (n = (y1 - y0) * s / 4, x = 0; x < n; x++)
        p[x] = 0;
    for (n = (y1 - y0) / 2 * (s / 2) / 4, x = 0; x < n; x++) {
        ((u32 *)(W(d, D_CB) + y0 / 2 * (s / 2)))[x] = 0x80808080UL;
        ((u32 *)(W(d, D_CR) + y0 / 2 * (s / 2)))[x] = 0x80808080UL;
    }
}

/* ---------------------------------------------------------------- instant review */
/* BackEndContractor::PostResize (0x103D6B4A) resizes the screennail's content rows (req+0x840 top, +0x842 rows) into
 * the 640 x 480 4:2:0 review buffer; in the shot path (mode 3) the destination height becomes the same row count, at
 * the top of the buffer.  A 3:2 shot fills rows 0-425; the XPan band would sit in rows 0-235.  The patched call at
 * 0x103D6D20 (the job message's constructor 0x101AE228, r4 = the message at fp - 0x14) comes here once both
 * descriptors are built: dst at fp - 0x4C, src (screennail window) at fp - 0x30, fp - 0x5C = src pointer for the job,
 * fp - 0x64 = the review buffer descriptor (full height).  For an XPan window the buffer is painted black and the
 * destination moved down so the band is centred in the 3:2 picture area (rows 96-331; live view: 94-329).  The top row
 * is a multiple of 4: the video layer scans every other row and reads chroma row 2 x (panel line / 2), so a band
 * starting on an odd panel line would show one line of wrong colour at each edge. */
#define FW_MSG_CTOR  0x101AE228UL

int xpan_review(char *msg)
{
    char *dst = msg - 0x38, *src = msg - 0x1C, *buf = (char *)P(msg, -0x50);
    unsigned w, rows, full, s, top;
    if (g_xpan_cfg.crop_preview && P(msg, -0x48) == (void *)src && buf != 0) {
        w = H(src, D_W);
        rows = H(src, D_H);
        full = H(buf, D_H);
        s = H(dst, D_S);
        top = ((w * 2 / 3 - rows) / 2 + 2) & ~3U;  /* 96: the layer shows chroma row 2*(line/2) per panel line */
        if (rows == ((w * XPAN_H / XPAN_W + 1) & ~1U) && H(dst, D_W) == w && H(dst, D_H) == rows &&
            H(dst, 0x18) == 0 && W(dst, D_Y) == W(buf, D_Y) && top + rows <= full) {
            fill_420(dst, 0, top);
            fill_420(dst, top + rows, full);
            W(dst, D_Y) += top * s;
            W(dst, D_CB) += (top / 2) * (s / 2);
            W(dst, D_CR) += (top / 2) * (s / 2);
        }
    }
    return CALL(FW_MSG_CTOR)(msg);
}
