/* @fw code  0x10660000 */
/* @fw const 0x10662000 */
/* aflens: per-lens AF fine adjustment for the K-x 1.03 DSP firmware.  SIMULATION ONLY -- not for a camera.
 *
 * A6 (AF focus shift, signed 16-bit um, added by the body to every phase-detect result) is sent as
 *   param[2] (the service "PINT OFFSET" in the camera-log store)  +  10 um x steps[lens]
 * at boot (hook on the boot A6 send) and whenever the body sends a 48 lens record (hook on the lens event 0xA0009).
 * Lens key = kind (byte0 & 15) and lens number (bytes 2-3) of the 48 record; kind 0 (no CPU lens) gets 0.
 *
 * Storage: camera-log store words 20..28 (flash sector 1, 0x10002000, written by the stock power-off save):
 *   word 20 = 'A' 'F' 0x01 xsum   (header; xsum = 0x5A ^ all bytes of words 21..28)
 *   words 21..28 = slots, most recently adjusted first: kind<<24 | lensNo<<8 | (u8)steps, 0 = empty.
 * A bad header means "no table" (every lens gets 0); the next save rewrites all nine words.
 *
 * UI: Setup tab 4 gets a 6th row "AF Fine Adjust" (the Setup-4 page ctor installs a derived vtable).  OK/Right
 * on it opens our screen, which is shown through App screen slot 0x3D (the AF TEST debug screen's slot: our
 * object sits there only while it is on screen).
 */
#include "afl.h"
#include "afl_gen.h"

/* ---------------------------------------------------------------- firmware entry points (fw 1.03) */
#define FW_NEW           0x101AEEBCUL   /* operator new(size) */
#define FW_SET_FLAG      0x101AE6BCUL   /* SetEventFlag(flag object, bits) */
#define FW_CPUCOM        0x1037E1DCUL   /* CPUCOM singleton: +0x1C cpu-info, +0x28 sender */
#define FW_SEND_A6       0x10387582UL   /* CpuCom_SendA6(sender, u16) (fire and forget) */
#define FW_LENS_CTOR     0x1038153EUL   /* lens-info object (0x48 bytes, data at +4) */
#define FW_LENS_GET      0x1037F756UL   /* (cpuinfo, obj): copy of the current 48 record */
#define FW_LENS_DTOR     0x10381598UL
#define FW_SETTINGS      0x1037A35CUL   /* settings singleton: +0x24 camera-log store */
#define FW_ST_GET        0x104E007CUL   /* ParamStore_Get(store, idx) */
#define FW_ST_SET        0x104E0028UL   /* ParamStore_Set(store, idx, val): RAM copy + backing image */
#define FW_ST_RELOAD     0x104DFF9AUL   /* ParamStore_Reload(store) */
#define FW_GUI_FACTORY   0x101B44E0UL
#define FW_GUI_REGISTER  0x101B4518UL   /* (factory, table) */
#define FW_GUI_CREATE    0x101B4574UL   /* (factory, id, x, y) -> part */
#define FW_GUI_ADD       0x101B09A6UL   /* (group, child) */
#define FW_GUI_DECOR     0x101B2464UL   /* (group, part): shown while the group has the focus */
#define FW_GUI_LINK      0x101B249EUL   /* (from, to, dir) 9 = down, 10 = up */
#define FW_GUI_UNLINK    0x101B24FEUL   /* (from, to, dir) */
#define FW_GUI_SHOWN     0x101B16AEUL   /* (part, 0/1) as the stock rows hide their plain label */
#define FW_GUI_DIRTY     0x101B1B16UL   /* (part, 1): redraw */
#define FW_TEXT_SETROW   0x101BBD22UL   /* (text drawable, message row, 0xFF) */
#define FW_WIN_SETROOT   0x10452C16UL   /* (window, root part) */
#define FW_SCR_GETPART   0x101E5444UL   /* MenuScreen::GetPart(screen, id) */
#define FW_SCR_BUILT     0x101E5410UL   /* MenuScreen: mark parts built */
#define FW_SCR_CTOR      0x101E503CUL   /* MenuScreen base ctor */
#define FW_SCR_ENTER     0x101E515AUL   /* MenuScreen::Enter */
#define FW_SCR_LEAVE     0x101E51CEUL   /* MenuScreen::Leave */
#define FW_SCR_CLOSE     0x101E5418UL   /* (screen, reason): host RequestClose, as the stock screens on PLAY */
#define FW_S4_BUILD      0x102F7FD4UL
#define FW_S4_FOCUS      0x102F87BCUL
#define FW_S4_FIN        0x102F8836UL
#define FW_S4_FOUT       0x102F8982UL
#define FW_S4_KEY        0x102F8AE2UL

/* ---------------------------------------------------------------- camera-log table */
#define T_HDR      20
#define T_SLOT     21
#define T_N        8
#define T_MAGIC    0x41460100UL
#define STORE_OK   0xA55A5AA5UL

static void *store(void)
{
    return P(CALL(FW_SETTINGS)(), 0x24);
}

/* Reload the store's RAM copy from its backing image; 0 if the store is not loaded yet. */
static int store_ready(void *s)
{
    CALL(FW_ST_RELOAD)(s);
    return W(s, 0x0C) == STORE_OK;
}

static unsigned tab_xsum(const u32 *w)
{
    unsigned x = 0x5A;
    int i;
    for (i = 0; i < T_N; i++)
        x ^= (unsigned)((w[i] >> 24) ^ (w[i] >> 16) ^ (w[i] >> 8) ^ w[i]) & 0xFF;
    return x;
}

/* Read the table; 1 if the header is valid, else 0 with every slot cleared. */
static int tab_load(u32 *w)
{
    void *s = store();
    u32 h;
    int i;
    for (i = 0; i < T_N; i++)
        w[i] = 0;
    if (!store_ready(s))
        return 0;
    h = (u32)CALL(FW_ST_GET)(s, T_HDR);
    for (i = 0; i < T_N; i++)
        w[i] = (u32)CALL(FW_ST_GET)(s, T_SLOT + i);
    if ((h & 0xFFFFFF00UL) == T_MAGIC && (h & 0xFF) == tab_xsum(w))
        return 1;
    for (i = 0; i < T_N; i++)
        w[i] = 0;
    return 0;
}

static void tab_save(const u32 *w)
{
    void *s = store();
    int i;
    for (i = 0; i < T_N; i++)
        CALL(FW_ST_SET)(s, T_SLOT + i, w[i]);
    CALL(FW_ST_SET)(s, T_HDR, T_MAGIC | tab_xsum(w));
}

static int slot_steps(u32 w)
{
    int st = (int)(signed char)(unsigned char)(w & 0xFF);
    if (st > AFL_MAX_STEPS || st < -AFL_MAX_STEPS)
        return 0;
    return st;
}

static int tab_find(const u32 *w, u32 key)
{
    int i;
    for (i = 0; i < T_N; i++)
        if (w[i] != 0 && (w[i] >> 8) == key)
            return i;
    return -1;
}

/* Correction of a lens in 10 um steps (0: unknown lens, no CPU lens, or no valid table). */
int afl_steps_for(u32 key)
{
    u32 w[T_N];
    int i;
    if (key == 0 || !tab_load(w))
        return 0;
    i = tab_find(w, key);
    return i < 0 ? 0 : slot_steps(w[i]);
}

/* Store a lens correction: the entry moves to the front; 0 removes it; a new lens drops the last
 * (least recently adjusted) entry when all 8 slots are in use. */
void afl_store(u32 key, int steps)
{
    u32 w[T_N];
    int i, j;
    if (key == 0)
        return;
    tab_load(w);
    i = tab_find(w, key);
    if (i >= 0) {
        for (j = i; j < T_N - 1; j++)
            w[j] = w[j + 1];
        w[T_N - 1] = 0;
    }
    if (steps != 0) {
        for (j = T_N - 1; j > 0; j--)
            w[j] = w[j - 1];
        w[0] = key << 8 | (u32)(steps & 0xFF);
    }
    tab_save(w);
}

/* ---------------------------------------------------------------- lens and A6 */
u32 afl_lens_key(const u8 *p)
{
    u32 kind = p[0] & 0x0F;
    if (kind == 0)
        return 0;
    return kind << 16 | (u32)p[2] << 8 | p[3];
}

u32 afl_cur_lens_key(void)
{
    u32 obj[0x50 / 4];
    u32 key;
    void *cc = (void *)CALL(FW_CPUCOM)();
    CALL(FW_LENS_CTOR)(obj);
    CALL(FW_LENS_GET)(P(cc, 0x1C), obj);
    key = afl_lens_key((const u8 *)obj + 4);
    CALL(FW_LENS_DTOR)(obj, 2);
    return key;
}

static void send_a6(void *sender, int v)
{
    CALL(FW_SEND_A6)(sender, v & 0xFFFF);
}

static void *a6_sender(void)
{
    return P(CALL(FW_CPUCOM)(), 0x28);
}

/* Send A6 = param[2] + correction of the lens on the body now (lens event hook, and the UI on OK). */
void afl_apply(void)
{
    void *s = store();
    int base;
    if (!store_ready(s))
        return;
    base = (int)CALL(FW_ST_GET)(s, 2);
    send_a6(a6_sender(), base + afl_steps_for(afl_cur_lens_key()) * AFL_STEP_UM);
}

/* Hook B: replaces the boot-time CpuCom_SendA6(sender, param[2]) call in 0x104A448E. */
void afl_boot(void *sender, int base)
{
    send_a6(sender, base + afl_steps_for(afl_cur_lens_key()) * AFL_STEP_UM);
}

/* Hook A: the camera-control event listener 0x104A115E calls SetEventFlag(this+0x24, bits) for its events; for
 * event 0xA0009 (posted by the CPUCOM notifier each time a 48 lens record has been stored) bits = 0x10.
 * The call site 0x104A11A6 is retargeted here: do the stock call, then resend A6 for the new lens. */
void afl_evt(void *flag, int bits)
{
    CALL(FW_SET_FLAG)(flag, bits);
    if (bits == 0x10)
        afl_apply();
}

/* ---------------------------------------------------------------- GUI helpers */
static int vcall(void *o, int vpoff, int slot, int a, int b)
{
    char *vt = (char *)P(o, vpoff);
    return CALL(W(vt, slot + 4))((char *)o + *(s16 *)(vt + slot), a, b);
}

static void *part(void *scr, u32 id)
{
    return (void *)CALL(FW_SCR_GETPART)(scr, id);
}

static void *mk(void *f, u32 id, int x, int y)
{
    return (void *)CALL(FW_GUI_CREATE)(f, id, x, y);
}

static void request_screen(void *scr, int idx)
{
    vcall(P(scr, SCR_HOST), 0, 0x10, idx, 0);
}

static void ui_event(void *scr)
{
    vcall(P(scr, SCR_HOST), 0, 0x28, 0x01120000L, 0);
}

static u8 *put_s(u8 *d, const char *s)
{
    while (*s)
        *d++ = (u8)(*s++ - 9);
    return d;
}

static u8 *put_u(u8 *d, unsigned v)
{
    u8 t[6];
    int n = 0;
    do {
        t[n++] = (u8)('0' + v % 10);
        v /= 10;
    } while (v != 0 && n < 6);
    while (n > 0)
        *d++ = (u8)(t[--n] - 9);
    return d;
}

/* ---------------------------------------------------------------- GUI tables (ids: prefix 0x7AF0 Setup-4 row, 0x7AF1 screen) */
static const GuiRec t_s4[] = {
    {S4_G,     18, 0,                 0, 0,     0},
    {S4_LABEL,  6, (const void *)r_s4label, 2, 0, 0},
    {S4_HL,     6, (const void *)r_s4label, 2, 0, 0},
    {S4_BAR,    4, (const void *)0xA2, 2, 0x280, 0x30},
    {S4_ARROW,  1, (const void *)0xC7, 2, 0,     0},
    {0, 0, 0, 0, 0, 0}
};

static const GuiRec t_scr[] = {
    {SC_ROOT,  18, 0,                    0, 0,     0},
    {SC_BG,     3, (const void *)0x00,   2, 0x280, 0x16C},
    {SC_LINE,   3, (const void *)0xA2,   2, 0x240, 0x08},
    {SC_TITLE,  5, (const void *)r_title, 2, 0,    0},
    {SC_LENS,   6, (const void *)r_blank, 2, 0,    0},
    {SC_VALG,  18, 0,                    0, 0,     0},
    {SC_BAR,    4, (const void *)0xA2,   2, 0x280, 0x30},
    {SC_NAME,   6, (const void *)r_shift, 2, 0,    0},
    {SC_VAL,    6, (const void *)r_blank, 2, 0,    0},
    {SC_LEFT,   1, (const void *)0xC6,   2, 0,     0},
    {SC_RIGHT,  1, (const void *)0xC7,   2, 0,     0},
    {SC_HELP1,  5, (const void *)r_help1, 2, 0,    0},
    {SC_HELP2,  5, (const void *)r_help2, 2, 0,    0},
    {SC_HELP3,  5, (const void *)r_help3, 2, 0,    0},
    {SC_MENUI,  1, (const void *)0x11E,  2, 0,     0},
    {SC_MENUT,  5, (const void *)r_cancel, 2, 0,   0},
    {SC_OKI,    1, (const void *)0xE3,   2, 0,     0},
    {SC_OKT,    5, (const void *)r_save, 2, 0,     0},
    {0, 0, 0, 0, 0, 0}
};

/* ---------------------------------------------------------------- Setup tab 4: the extra row */
/* Our screen object is created when the Setup-4 page builds its parts (once per page object).  The page has no
 * spare field, so the object is found again through the GUI tree: the row label's text drawable keeps its message
 * row pointer at +0x68 (GuiText, see 0x101BBD22), and that row lives inside our object (SC_ROWS4). */
static void *afl_new_scr(void *s4)
{
    char *host = (char *)P(s4, SCR_HOST);
    void *st = *(void **)(host + 0x140);             /* stock object of App slot 0x3D (App+0x9C+4*0x3D; host = App+0x50) */
    void *o = (void *)CALL(FW_NEW)(SC_SIZE);
    int i;
    if (o == 0)
        return 0;
    CALL(FW_SCR_CTOR)(o);
    W(o, 0) = (u32)g_afl_scr_vt;
    /* What App sets on every screen after construction (same values in all of them): the window's
     * ScreenControl (+0x34) and +0x40, settings, App links and host (+0x50..+0x60), +0x80. */
    W(o, 0x34) = W(st, 0x34);
    W(o, 0x40) = W(st, 0x40);
    for (i = 0x50; i < 0x64; i += 4)
        W(o, i) = W(st, i);
    W(o, 0x80) = W(st, 0x80);
    for (i = 0; i < 21; i++) {
        W(o, SC_ROWL + 4 * i) = (u32)((char *)o + SC_BUFL);
        W(o, SC_ROWV + 4 * i) = (u32)((char *)o + SC_BUFV);
        W(o, SC_ROWS4 + 4 * i) = (u32)s_s4label;
    }
    B(o, SC_BUFL) = 0;
    B(o, SC_BUFV) = 0;
    P(o, SC_S4) = s4;
    P(o, SC_STOCK) = 0;
    P(o, SC_PLENS) = 0;
    P(o, SC_PVAL) = 0;
    W(o, SC_BACK) = 0;
    return o;
}

static void *afl_obj(void *s4)
{
    char *row = (char *)P(P(part(s4, S4_LABEL), 0), 0x68);
    if (row == (char *)r_s4label)                     /* object could not be allocated */
        return 0;
    return row - SC_ROWS4;
}

void afl_s4_build(void *t, int arg)
{
    void *f, *g, *lab, *hl, *bar, *arr, *g2, *g7, *o;
    CALL(FW_S4_BUILD)(t, arg);
    f = (void *)CALL(FW_GUI_FACTORY)();
    CALL(FW_GUI_REGISTER)(f, t_s4);
    g = mk(f, S4_G, 0, 0);
    lab = mk(f, S4_LABEL, 16, S4_Y);
    hl = mk(f, S4_HL, 16, S4_Y);
    bar = mk(f, S4_BAR, 0, S4_Y);
    arr = mk(f, S4_ARROW, 608, S4_Y);
    o = afl_new_scr(t);
    if (o != 0) {
        CALL(FW_TEXT_SETROW)(P(lab, 0), (char *)o + SC_ROWS4, 0xFF);
        CALL(FW_TEXT_SETROW)(P(hl, 0), (char *)o + SC_ROWS4, 0xFF);
    }
    CALL(FW_GUI_ADD)(g, lab);
    CALL(FW_GUI_ADD)(part(t, 0x01EB0000UL), g);
    CALL(FW_GUI_DECOR)(g, bar);
    CALL(FW_GUI_DECOR)(g, hl);
    CALL(FW_GUI_DECOR)(g, arr);
    /* Format row <-> new row <-> tab bar (the stock list wrapped from Format to the tab bar) */
    g2 = part(t, 0x01EB0002UL);
    g7 = part(t, 0x01EB0007UL);
    CALL(FW_GUI_UNLINK)(g7, g2, 9);
    CALL(FW_GUI_UNLINK)(g2, g7, 10);
    CALL(FW_GUI_LINK)(g7, g, 9);
    CALL(FW_GUI_LINK)(g, g7, 10);
    CALL(FW_GUI_LINK)(g, g2, 9);
    CALL(FW_GUI_LINK)(g2, g, 10);
    vcall(g, 0x24, 0xD0, 1, 0);          /* enabled, as the stock rows' refresh does */
}

u32 afl_s4_focus(void *t, u32 c)
{
    void *o;
    if (c == 0x01EB0000UL && (o = afl_obj(t)) != 0 && W(o, SC_BACK)) {
        W(o, SC_BACK) = 0;
        return S4_G;
    }
    return (u32)CALL(FW_S4_FOCUS)(t, c);
}

void afl_s4_fin(void *t, u32 id)
{
    CALL(FW_S4_FIN)(t, id);
    if (id == S4_G)
        vcall(part(t, S4_G), 0x24, 0x30, B(t, 0x94), 0);
    else if (id == S4_LABEL)
        CALL(FW_GUI_SHOWN)(part(t, S4_LABEL), 0);
}

void afl_s4_fout(void *t, u32 id)
{
    CALL(FW_S4_FOUT)(t, id);
    if (id == S4_G)
        vcall(part(t, S4_G), 0x24, 0x30, 0, 0);
    else if (id == S4_LABEL)
        CALL(FW_GUI_SHOWN)(part(t, S4_LABEL), 1);
}

/* Open the AF screen: it sits in App slot 0x3D (the AF TEST slot) only while it is shown. */
static void afl_open(void *s4)
{
    void **slot = (void **)((char *)P(s4, SCR_HOST) + 0x140);
    void *o = afl_obj(s4);
    if (o == 0)
        return;
    if (*slot != o) {
        P(o, SC_STOCK) = *slot;
        *slot = o;
    }
    request_screen(s4, AFL_SLOT);
}

void afl_s4_key(void *t, int key, int arg)
{
    u32 f = W(t, 0x88);
    if ((key == KEY_OK || key == KEY_RIGHT) && (f == S4_G || f == S4_LABEL)) {
        ui_event(t);
        afl_open(t);
        return;
    }
    CALL(FW_S4_KEY)(t, key, arg);
}

/* ---------------------------------------------------------------- the AF fine-adjust screen */
static void fmt(void *t)
{
    u32 key = W(t, SC_KEY);
    int st = (int)W(t, SC_STEPS);
    u8 *d = (u8 *)t + SC_BUFL;
    if (key == 0) {
        d = put_s(d, "No CPU lens");
    } else {
        d = put_s(d, "Lens ");
        d = put_u(d, (unsigned)(key >> 16));
        d = put_s(d, "-");
        d = put_u(d, (unsigned)(key & 0xFFFF));
    }
    *d = 0;
    d = (u8 *)t + SC_BUFV;
    if (key == 0) {
        d = put_s(d, "--");
    } else {
        if (st > 0)
            d = put_s(d, "+");
        else if (st < 0)
            d = put_s(d, "-");
        d = put_u(d, (unsigned)(st < 0 ? -st : st) * AFL_STEP_UM);
        d = put_s(d, "um");
    }
    *d = 0;
}

static void redraw(void *t)
{
    if (P(t, SC_PLENS))
        CALL(FW_GUI_DIRTY)(P(t, SC_PLENS), 1);
    if (P(t, SC_PVAL))
        CALL(FW_GUI_DIRTY)(P(t, SC_PVAL), 1);
}

void afl_scr_build(void *t, int arg)
{
    void *f, *root, *g, *p;
    CALL(FW_SCR_BUILT)(t, 0);
    f = (void *)CALL(FW_GUI_FACTORY)();
    CALL(FW_GUI_REGISTER)(f, t_scr);
    root = mk(f, SC_ROOT, 0, 0);
    CALL(FW_GUI_ADD)(root, mk(f, SC_BG, 0, 64));
    CALL(FW_GUI_ADD)(root, mk(f, SC_LINE, 0, 64));
    CALL(FW_GUI_ADD)(root, mk(f, SC_TITLE, 16, 16));
    p = mk(f, SC_LENS, 16, 96);
    CALL(FW_TEXT_SETROW)(P(p, 0), (char *)t + SC_ROWL, 0xFF);
    P(t, SC_PLENS) = p;
    CALL(FW_GUI_ADD)(root, p);
    g = mk(f, SC_VALG, 0, 0);
    CALL(FW_GUI_ADD)(root, g);
    CALL(FW_GUI_DECOR)(g, mk(f, SC_BAR, 0, 160));
    CALL(FW_GUI_DECOR)(g, mk(f, SC_NAME, 16, 160));
    p = mk(f, SC_VAL, 464, 160);
    CALL(FW_TEXT_SETROW)(P(p, 0), (char *)t + SC_ROWV, 0xFF);
    P(t, SC_PVAL) = p;
    CALL(FW_GUI_DECOR)(g, p);
    CALL(FW_GUI_DECOR)(g, mk(f, SC_LEFT, 416, 160));
    CALL(FW_GUI_DECOR)(g, mk(f, SC_RIGHT, 608, 160));
    CALL(FW_GUI_ADD)(root, mk(f, SC_HELP1, 16, 240));
    CALL(FW_GUI_ADD)(root, mk(f, SC_HELP2, 16, 288));
    CALL(FW_GUI_ADD)(root, mk(f, SC_HELP3, 16, 336));
    CALL(FW_GUI_ADD)(root, mk(f, SC_MENUI, 16, 432));
    CALL(FW_GUI_ADD)(root, mk(f, SC_MENUT, 112, 432));
    CALL(FW_GUI_ADD)(root, mk(f, SC_OKI, 336, 432));
    CALL(FW_GUI_ADD)(root, mk(f, SC_OKT, 416, 432));
    vcall(g, 0x24, 0xD0, 1, 0);
    CALL(FW_WIN_SETROOT)((char *)t + 4, root);
}

u32 afl_scr_focus(void *t, u32 c)
{
    return c == SC_ROOT ? SC_VALG : c;
}

void afl_scr_enter(void *t, void *arg)
{
    u32 key = afl_cur_lens_key();
    int st = afl_steps_for(key);
    W(t, SC_KEY) = key;
    W(t, SC_STEPS) = (u32)st;
    fmt(t);
    CALL(FW_SCR_ENTER)(t, arg);
    redraw(t);
    vcall(t, 0, 0xB8, 1, 0);
}

int afl_scr_leave(void *t)
{
    char *host = (char *)P(t, SCR_HOST);
    void **slot = (void **)(host + 0x140);
    if (*slot == t && P(t, SC_STOCK) != 0)
        *slot = P(t, SC_STOCK);
    return CALL(FW_SCR_LEAVE)(t);
}

void afl_scr_key(void *t, int key, int arg)
{
    int st = (int)W(t, SC_STEPS);
    u32 lk = W(t, SC_KEY);
    int go = -1;
    ui_event(t);
    switch (key) {
    case KEY_RIGHT:
        if (lk != 0 && st < AFL_MAX_STEPS)
            st++;
        break;
    case KEY_LEFT:
        if (lk != 0 && st > -AFL_MAX_STEPS)
            st--;
        break;
    case KEY_GREEN:
        st = 0;
        break;
    case KEY_OK:
        if (lk != 0) {
            afl_store(lk, st);
            afl_apply();
        }
        go = 0x0A;
        break;
    case KEY_MENU:
        go = 0x0A;
        break;
    case KEY_SWS:
    case KEY_SWR:
        go = 0x6A;
        break;
    case KEY_PLAY:
        CALL(FW_SCR_CLOSE)(t, 1);
        return;
    default:
        return;
    }
    if (go >= 0) {
        if (go == 0x0A)
            W(t, SC_BACK) = 1;                 /* Setup 4 focuses our row again */
        request_screen(t, go);
        return;
    }
    if (st != (int)W(t, SC_STEPS)) {
        W(t, SC_STEPS) = (u32)st;
        fmt(t);
        redraw(t);
    }
}

/* Keep the code section a multiple of 4 bytes (fr2sft data alignment; build.sh checks): one NOP when needed. */
#pragma asm
	.DATA.H	0x9FA0
#pragma endasm
