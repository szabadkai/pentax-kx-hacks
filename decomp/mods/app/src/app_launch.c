/* @fw code  0x10700000 */
/* @fw const 0x10704000 */
/* app_launch: app launcher for the K-x 1.03 DSP firmware.  SIMULATION ONLY -- never flash this.
 *
 * Trigger: hold Av (+/-) and press MENU, on the status screen or in any menu page.  Every MenuScreen (the status
 * screen is one) gets unhandled keys through MenuScreen::DispatchKey (0x101E534E); its first 8 bytes jump to
 * _app_dk_hook, which asks app_trigger() and otherwise runs the 4 replaced instructions and returns to 0x101E5356.
 * Stock Av + MENU just opens / closes the menu, so nothing else changes.
 *
 * Running an app (task "app", priority 20, created once, re-activated per launch):
 *   keys     key manager listener slot 0 (SysCtl) is parked; our listener (a free slot, found by its vtable) turns
 *            the 41-frame keys into events; the 4-way pad and OK are polled from GPIO 0x5A0.  So no key reaches
 *            the App / GUI while the app runs, and the GUI stays still.
 *   screen   the OSD layer (0x400400C0) is pointed at two buffers of our own.  The camera's palette is left alone: on
 *            a real K-x, palette words written while the layer is on are not shown (the firmware writes them once, at
 *            boot), so the app's colours are mapped to the nearest opaque, non-blinking entry of the camera's own
 *            palette and present() writes those indices.  The GUI's own buffers are never written.  If the GUI flips
 *            anyway (timer redraw), present() notices, remembers the GUI's new front buffer and points the layer back.
 *   exit     the app returns: OSD address back, SysCtl back in slot 0, memory freed.  The menu or status screen that
 *            was showing is shown again as it was.
 * No RAM is reserved in the firmware: the state block comes from the image pool at the first launch and is found
 * again through our key listener in the key manager's listener table.
 */
#include "kxapp.h"

typedef unsigned char u8;
typedef unsigned short u16;
typedef unsigned long u32;
typedef int (*F)();

#define CALL(a)   ((F)(a))
#define B(a)      (*(volatile u8 *)(a))
#define H(a)      (*(volatile u16 *)(a))
#define W(a)      (*(volatile u32 *)(a))

/* ---------------------------------------------------------------- firmware 1.03 */
#define FW_KM_HOLDER     0x103A0374UL   /* key manager holder (+4 = key manager) */
#define KM_LISTENERS     0x68           /* 4 listener pointers; slot 0 = SysCtl */
#define KM_KEYINFO       0x9C           /* KeyInfo snapshot of the last 41 scan */
#define FW_KI_PRESSED    0x1039EE56UL   /* KeyInfo::isPressed(ki, id) */
#define FW_KI_PEDGE      0x1039EEF0UL   /* pressEdge */
#define FW_KI_REDGE      0x1039EF1EUL   /* releaseEdge */
#define FW_KI_CHANGED    0x1039EF4CUL   /* changed */
#define FW_KI_VALUE      0x1039EF7AUL   /* getValue (signed) */
#define FW_MM            0x101AEB26UL   /* MemoryManager::Instance */
#define FW_MM_ALLOC      0x101AEB58UL   /* (mm, size, pool) -> pget_mpl */
#define FW_MM_FREE       0x101AEBA0UL   /* (mm, p) */
#define POOL_IMAGE       0              /* 247 MB image pool (frames come from it too) */
#define FW_TASK_SPAWN    0x101AF0F6UL   /* Task::Spawn(t, prio, stack size, pool) -> id */
#define FW_TASK_ACT      0x101AF152UL   /* Task::Activate(t) -> act_tsk */
#define FW_SLEEP         0x101AF08EUL   /* dly_tsk(ms) */
#define SYSTIM_LO        0x6A01423CUL   /* low word of the 64-bit system time (1 ms ticks) */
#define FW_DBG_PUTS      0x101AF3A2UL   /* string -> UART 0 */
#define FW_FS            0x10552890UL   /* file-system manager; +0x10 = FileSys object */
#define FW_FS_OPEN       0x10551AF2UL   /* (fs, path, mode, &h) -> 1 ok; mode 1 = read only */
#define FW_FS_CLOSE      0x10551BAAUL   /* (fs, h) */
#define FW_FS_READ       0x10551C28UL   /* (fs, h, buf, n) -> 1 ok (not a count) */
#define FW_FS_SEEK       0x10551D20UL   /* (fs, h, off, whence) -> 1 ok [L] */
#define FW_FS_SIZE       0x10551D9CUL   /* (fs, h, &size) -> 1 ok */
#define FW_MEMCPY        0x10579CF4UL
#define FW_MEMSET        0x10576EE0UL
#define FW_SPRINTF       0x10577802UL
#define GPIO_KEYS        0x5A0UL        /* bits 0..4 = OK, left, right, down, up; 0 = pressed */
#define DC               0x40040000UL   /* LCD display controller */
#define OSD_W            (DC + 0xC4)
#define OSD_H            (DC + 0xC6)
#define OSD_ADDR         (DC + 0xC8)
#define OSD_STRIDE       (DC + 0xCC)
#define OSD_CTRL         (DC + 0xC0)
#define DC_PAL           (DC + 0x400)   /* 256 words: bit 27 blink, 26..24 alpha, Y, Cb, Cr */
#define V_CTRL           (DC + 0x10)    /* video layer 0 (kx-display.md 4): bit 14 on */
#define V_MODE           (DC + 0x12)    /* 0x83; the firmware writes it before every address flip */
#define V_W              (DC + 0x14)
#define V_H              (DC + 0x16)
#define V_Y              (DC + 0x18)    /* Y / Cb / Cr plane addresses (physical) */
#define V_CB             (DC + 0x1C)
#define V_CR             (DC + 0x20)
#define V_YSTRIDE        (DC + 0x24)
#define V_CSTRIDE        (DC + 0x26)
#define V_MUTE           (DC + 0x28)    /* bit 31 set at idle, clear in live view (0x1053E308): "no frame" [L] */
#define FW_PALETTE       0x10645B08UL   /* ROM source of the LCD palette: 256 x {Y, Cb, Cr, blink flag, class}; class 0 =
                                           opaque.  ScreenControl::LoadPalette loads it once at boot (via 0xC0008308) */

/* idle timers (notes 2b): the screen's LCD-off alarm in the App, the auto power-off timer in SysCtl */
#define FW_APP_HOLDER    0x10487876UL   /* -> holder, +4 = App */
#define APP_VPTR         0x1059E4E8UL
#define APP_ALARM        0x48           /* Alarm (vptr, id): App::RestartScreenTimeout 0x1025000A arms it with the screen's
                                           GetTimeout(); on expiry App::TaskMain hides the OSD (LCD off) */
#define APP_FLAG         0x310          /* App task event flag; bit 2 = user activity (App::OnKeyInfo) */
#define FW_ALM_STOP      0x101AE440UL   /* Alarm::Stop(alarm) */
#define FW_FLG_SET       0x101AE6BCUL   /* EventFlag::Set(flag, bits) */
#define FW_APO_HOLDER    0x1048BB88UL   /* -> holder, +4 = auto power-off timer */
#define APO_VPTR         0x105F30F8UL
#define FW_APO_RESTART   0x1048B97AUL   /* (apo): Alarm::Start(apo + 0xC, apo->ms) if ms > 0 (SysCtl, on every 41 frame) */
#define FW_APO_STOP      0x1048B9ACUL   /* (apo): Alarm::Stop(apo + 0xC) */

#define UIK_MENU         0x0E           /* GUI key code of a MENU press in DispatchKey */
#define KEY_AV           0x10           /* logical key ids (kx-keys.md) */
#define KEY_POWER        0x02           /* CpuSwitch b0.2, main switch */
#define KEY_EDIAL        0x20
#define APP_PRIO         20             /* below the GUI (16), CPUCOM (7) and key (11) tasks */
#define APP_STACK        0x10000
#define MAGIC            0x4B584150UL   /* 'KXAP' */
#define NEV              64
#define NALLOC           16
#define VW               640            /* video frame as the firmware lays it out at idle: Y 640 x 480 (stride 1280 = */
#define VH               480            /* every other line scanned), Cb and Cr 320 x 240 (stride 640) right after it */
#define VFRAME           (VW * VH + 2 * (VW / 2) * (VH / 2))
#define NVBUF            3
#define PALTEST_SLOT     0x01           /* unused camera palette slot (black, blink flag) */

/* Softune vtable entry: {this delta, fn} */
typedef struct VEnt { short d; short pad; F fn; } VEnt;

/* firmware Task object (Task::Create / EntryTrampoline: body = vtable +0x10, called with this) */
typedef struct Task { long id; long prio; void *stk; u32 stksz; const VEnt *vptr; } Task;

typedef struct AppState {
    Task task;                  /* +0x00: the task body gets this pointer */
    const VEnt *lvptr;          /* +0x14: our key listener object starts here */
    u32 magic;
    char *km;                   /* key manager */
    void *saved_l0;             /* SysCtl's listener, parked while the app runs */
    volatile u8 running, quit, gpio_prev, pad;
    volatile u32 held;          /* body-CPU keys held, bit KX_K_x */
    volatile u16 ev[NEV];       /* key task -> app task, single producer / single consumer */
    volatile u32 ev_head, ev_tail;
    u32 gui_osd;                /* OSD address to give back to the GUI */
    u8 *osd_mem, *osd[2];
    u32 osd_phys[2];
    u32 osd_cur, osd_w, osd_h, osd_stride, flips, frames;
    u8 *fb_mem;
    void *allocs[NALLOC];
    u8 lut[256];                /* app colour -> camera palette index */
    KxApi api;
    /* version 2 */
    char *app, *apo;            /* App, auto power-off timer (0 = not recognised: timers left alone) */
    u32 ka_t;                   /* last keepalive (ms) */
    u8 *vmem;                   /* video frames (0 = video layer not ours) */
    u32 vphys[NVBUF], vcur;
    u32 vsave[9];               /* the camera's video layer registers: ctrl, w, h, Y, Cb, Cr, strides, mute */
    u32 vframes;
    u32 vlut[256];              /* pal index -> Y<<24 | Y<<16 | Cb<<8 | Cr */
    u32 vpal[256];              /* the pal vlut was made from */
    u8 paltest, pad2[3];
    u32 paltest_old;
} AppState;
#define LST_OFF  0x14

extern int app_main(const KxApi *api);       /* the app (app_hello.c) */

/* ---------------------------------------------------------------- small helpers */
static void *mem_alloc(u32 n)
{
    return (void *)CALL(FW_MM_ALLOC)(CALL(FW_MM)(0), n, POOL_IMAGE);
}

static void mem_free(void *p)
{
    if (p)
        CALL(FW_MM_FREE)(CALL(FW_MM)(0), p);
}

static void zero(void *p, u32 n)
{
    u32 *w = (u32 *)p;
    for (n >>= 2; n; n--)
        *w++ = 0;
}

static char *keymgr(void)
{
    return *(char **)((char *)CALL(FW_KM_HOLDER)() + 4);
}

static void klog(const char *s)
{
    CALL(FW_DBG_PUTS)(s);
    CALL(FW_DBG_PUTS)("\n");
}

static int lst_enabled(char *o);
static void lst_handle(char *o, char *ki);
static void app_task(AppState *st);
static void keepalive(AppState *st);

static const VEnt lst_vt[4] = { {0, 0, 0}, {0, 0, 0}, {0, 0, (F)lst_enabled}, {0, 0, (F)lst_handle} };
static const VEnt task_vt[3] = { {0, 0, 0}, {0, 0, 0}, {0, 0, (F)app_task} };

/* The state block, found through our listener in the key manager (slots 1..3), or 0. */
static AppState *state_of(char *km)
{
    int i;
    char *o;
    if (km == 0)
        return 0;
    for (i = 1; i < 4; i++) {
        o = *(char **)(km + KM_LISTENERS + 4 * i);
        if (o != 0 && *(const VEnt **)o == lst_vt)
            return (AppState *)(o - LST_OFF);
    }
    return 0;
}

static AppState *state(void)
{
    return state_of(*(char **)((char *)CALL(FW_KM_HOLDER)() + 4));
}

/* ---------------------------------------------------------------- keys */
static const u8 kmap[10][2] = {         /* logical id (41 frame) -> KX_K_x; 4-way and OK come from GPIO */
    {0x11, KX_K_MENU}, {0x0E, KX_K_INFO}, {0x0F, KX_K_PLAY}, {0x10, KX_K_AV}, {0x16, KX_K_ERASE},
    {0x18, KX_K_GREEN}, {0x19, KX_K_LV}, {0x05, KX_K_AF}, {0x00, KX_K_HALF}, {0x01, KX_K_FULL}
};
static const u8 gmap[5] = {KX_K_OK, KX_K_LEFT, KX_K_RIGHT, KX_K_DOWN, KX_K_UP};

static void push(AppState *st, int type, int key)
{
    u32 h = st->ev_head, n = (h + 1) & (NEV - 1);
    if (n == st->ev_tail)
        return;                                 /* full: drop */
    st->ev[h] = (u16)(type << 8 | key);
    st->ev_head = n;
}

/* key manager listener, called in the key task after every 41 scan */
static int lst_enabled(char *o)
{
    return ((AppState *)(o - LST_OFF))->running;
}

static void lst_handle(char *o, char *ki)
{
    AppState *st = (AppState *)(o - LST_OFF);
    int i, v;
    char *l0;
    const VEnt *vt;
    for (i = 0; i < 10; i++) {
        if (CALL(FW_KI_PEDGE)(ki, kmap[i][0])) {
            st->held |= 1UL << kmap[i][1];
            push(st, KX_EV_PRESS, kmap[i][1]);
        }
        if (CALL(FW_KI_REDGE)(ki, kmap[i][0])) {
            st->held &= ~(1UL << kmap[i][1]);
            push(st, KX_EV_RELEASE, kmap[i][1]);
        }
    }
    v = (signed char)CALL(FW_KI_VALUE)(ki, KEY_EDIAL);
    for (; v > 0 && v < 16; v--)
        push(st, KX_EV_PRESS, KX_K_DIAL_R);
    for (; v < 0 && v > -16; v++)
        push(st, KX_EV_PRESS, KX_K_DIAL_L);
    if (CALL(FW_KI_CHANGED)(ki, KEY_POWER)) {   /* main switch: the app quits, the camera sees the switch */
        st->quit = 1;
        push(st, KX_EV_PRESS, KX_K_POWER);
        l0 = (char *)st->saved_l0;
        if (l0 != 0) {
            vt = *(const VEnt **)l0;
            vt[3].fn(l0 + vt[3].d, ki);
        }
    }
}

/* ---------------------------------------------------------------- API */
static int api_poll(KxEvent *e)
{
    AppState *st = state();
    u32 g, c, t;
    int b;
    if (st == 0)
        return 0;
    keepalive(st);
    g = ~(u32)B(GPIO_KEYS) & 0x1F;
    c = g ^ st->gpio_prev;
    if (c) {
        for (b = 0; !(c & 1UL << b); b++)
            ;
        st->gpio_prev ^= (u8)(1 << b);
        e->type = (g >> b & 1) ? KX_EV_PRESS : KX_EV_RELEASE;
        e->key = gmap[b];
        return 1;
    }
    t = st->ev_tail;
    if (t == st->ev_head)
        return 0;
    e->type = (u8)(st->ev[t] >> 8);
    e->key = (u8)st->ev[t];
    st->ev_tail = (t + 1) & (NEV - 1);
    return 1;
}

static unsigned long api_held(void)
{
    AppState *st = state();
    u32 g = ~(u32)B(GPIO_KEYS) & 0x1F, k = 0;
    int b;
    for (b = 0; b < 5; b++)
        if (g >> b & 1)
            k |= 1UL << gmap[b];
    return st ? (k | st->held) : k;
}

static unsigned long api_ticks(void)
{
    return W(SYSTIM_LO);
}

static void api_sleep(unsigned long ms)
{
    CALL(FW_SLEEP)(ms);
}

static void *api_alloc(unsigned long n)
{
    AppState *st = state();
    int i;
    void *p;
    if (st == 0)
        return 0;
    for (i = 0; i < NALLOC && st->allocs[i] != 0; i++)
        ;
    if (i == NALLOC)
        return 0;
    p = mem_alloc(n);
    st->allocs[i] = p;
    return p;
}

static void api_free(void *p)
{
    AppState *st = state();
    int i;
    if (st == 0 || p == 0)
        return;
    for (i = 0; i < NALLOC; i++)
        if (st->allocs[i] == p) {
            st->allocs[i] = 0;
            mem_free(p);
        }
}

/* FileSys: Instance() returns the file-system manager; its +0x10 is the FileSys object the firmware calls
 * (kx-app-launcher.md).  Read and Seek return 1 / 0, not a byte count, so a handle carries its own position and size. */
typedef struct KxFile { long fh; u32 pos, size, magic; } KxFile;
#define FMAGIC 0x4B584649UL

static char *fsys(void)
{
    return *(char **)((char *)CALL(FW_FS)() + 0x10);
}

static KxFile *file_of(long h)
{
    KxFile *f = (KxFile *)h;
    return (f != 0 && f->magic == FMAGIC) ? f : 0;
}

static long api_fopen(const char *path)
{
    long fh = 0;
    u32 size = 0;
    KxFile *f;
    if (!CALL(FW_FS_OPEN)(fsys(), path, 1, &fh) || fh == 0)
        return 0;
    if (!CALL(FW_FS_SIZE)(fsys(), fh, &size) || (f = (KxFile *)api_alloc(sizeof(KxFile))) == 0) {
        CALL(FW_FS_CLOSE)(fsys(), fh);
        return 0;
    }
    f->fh = fh;
    f->pos = 0;
    f->size = size;
    f->magic = FMAGIC;
    return (long)f;
}

static long api_fread(long h, void *buf, unsigned long n)
{
    KxFile *f = file_of(h);
    if (f == 0)
        return -1;
    if (n > f->size - f->pos)
        n = f->size - f->pos;
    if (n == 0)
        return 0;
    if (!CALL(FW_FS_READ)(fsys(), f->fh, buf, n))
        return -1;
    f->pos += n;
    return (long)n;
}

static long api_fseek(long h, long off, int whence)
{
    KxFile *f = file_of(h);
    long p;
    if (f == 0)
        return -1;
    p = whence == 0 ? off : whence == 1 ? (long)f->pos + off : (long)f->size + off;
    if (p < 0 || p > (long)f->size)
        return -1;
    if (!CALL(FW_FS_SEEK)(fsys(), f->fh, p, 0))
        return -1;
    f->pos = (u32)p;
    return p;
}

static long api_fsize(long h)
{
    KxFile *f = file_of(h);
    return f ? (long)f->size : -1;
}

static void api_fclose(long h)
{
    KxFile *f = file_of(h);
    if (f == 0)
        return;
    CALL(FW_FS_CLOSE)(fsys(), f->fh);
    f->magic = 0;
    api_free(f);
}

static int api_quit(void)
{
    AppState *st = state();
    return st == 0 || st->quit;
}

static void api_log(const char *s)
{
    klog(s);
}

static u32 clamp8(long v)
{
    return v < 0 ? 0 : v > 255 ? 255 : (u32)v;
}

/* ---------------------------------------------------------------- hook stub (assembly) */
/* _app_dk_hook: MenuScreen::DispatchKey (0x101E534E) jumps here (r4 screen, r5 key, r6 arg, RP = its caller).
 * app_trigger() != 0: return (key taken).  Else the 4 replaced instructions and on at 0x101E5356.
 * Its address is patched into 0x101E5350, so it stays at 0x10701128, where the first version put it: an update of the
 * app then leaves sector 0x101E0000 alone.  HOOKPAD (NOPs, never executed) makes up the difference to the code before.
 * The last .DATA.H keeps the code section a multiple of 4 bytes (build.sh toggles it). */
#pragma asm
;	HOOKPAD 2816
	.global	_app_dk_hook
_app_dk_hook:
	ST	RP,@-R15
	ST	R4,@-R15
	ST	R5,@-R15
	ST	R6,@-R15
	LDI:32	#_app_trigger,R12
	CALL	@R12
	MOV	R4,R0
	LD	@R15+,R6
	LD	@R15+,R5
	LD	@R15+,R4
	LD	@R15+,RP
	CMP	#0,R0
	BEQ	_app_dk_orig
	RET
_app_dk_orig:
	ST	RP,@-R15
	STM1	(R8,R9,R10)
	MOV	R4,R8
	MOV	R5,R9
	LDI:32	#0x101E5356,R12
	JMP	@R12
	.DATA.H	0x9FA0	; PAD (build.sh toggles this NOP to keep the code section a multiple of 4)
#pragma endasm

/* the opaque, non-blinking camera palette entry nearest to Y, Cb, Cr (the palette is Y|Cb|Cr, kx-display.md) */
static u32 nearest(long y, long cb, long cr)
{
    const u8 *e = (const u8 *)FW_PALETTE;
    long d, dy, du, dv, best = 0x7FFFFFFFL;
    u32 i, k = 0;
    for (i = 0; i < 256; i++, e += 5) {
        if (e[3] == 1 || e[4] != 0)
            continue;
        dy = y - e[0];
        du = cb - e[1];
        dv = cr - e[2];
        d = 2 * dy * dy + du * du + dv * dv;
        if (d < best) {
            best = d;
            k = i;
        }
    }
    return k;
}

/* RGB -> full-range BT.601 Y, Cb, Cr -> the nearest camera colour */
static void api_palette(const unsigned char *rgb, int first, int n)
{
    AppState *st = state();
    long r, g, b;
    if (st == 0)
        return;
    for (; n > 0 && first < 256; n--, first++, rgb += 3) {
        if (first < 0)
            continue;
        r = rgb[0];
        g = rgb[1];
        b = rgb[2];
        st->lut[first] = (u8)nearest(clamp8((77 * r + 150 * g + 29 * b + 128) >> 8),
                                     clamp8((-43 * r - 85 * g + 128 * b + 32896) >> 8),
                                     clamp8((128 * r - 107 * g - 21 * b + 32896) >> 8));
    }
}

/* fb (320 x 240) -> the back OSD buffer, then flip.  The OSD layer is 960 x 240 dots (one byte per panel dot, every
 * other line of a 1920 stride): each fb pixel becomes 3 dots = one RGB triad. */
static void api_present(void)
{
    AppState *st = state();
    const u32 *s;
    u32 *d, p, a, b, c, e, cur, x, y, sx;
    u8 *dst;
    const u8 *src, *lut;
    if (st == 0 || st->osd_mem == 0)
        return;
    keepalive(st);
    lut = st->lut;
    st->osd_cur ^= 1;
    dst = st->osd[st->osd_cur];
    if (st->osd_w == 3 * KX_FB_W && st->osd_h == KX_FB_H) {
        for (y = 0; y < KX_FB_H; y++) {
            s = (const u32 *)(st->api.fb + y * KX_FB_W);
            d = (u32 *)(dst + y * st->osd_stride);
            for (x = 0; x < KX_FB_W / 4; x++) {
                p = *s++;
                a = lut[p >> 24];
                b = lut[p >> 16 & 0xFF];
                c = lut[p >> 8 & 0xFF];
                e = lut[p & 0xFF];
                d[0] = a << 24 | a << 16 | a << 8 | b;
                d[1] = b << 24 | b << 16 | c << 8 | c;
                d[2] = c << 24 | e << 16 | e << 8 | e;
                d += 3;
            }
        }
    } else {                                        /* any other layer size: nearest neighbour */
        for (y = 0; y < st->osd_h; y++) {
            src = st->api.fb + (y * KX_FB_H / st->osd_h) * KX_FB_W;
            for (x = 0, sx = 0; x < st->osd_w; x++, sx += KX_FB_W)
                dst[y * st->osd_stride + x] = lut[src[sx / st->osd_w]];
        }
    }
    cur = W(OSD_ADDR);
    if ((cur & 0x3FFFFFF0UL) != st->osd_phys[st->osd_cur ^ 1] && (cur & 0x3FFFFFF0UL) != st->osd_phys[st->osd_cur]) {
        st->gui_osd = cur;                          /* the GUI flipped while we ran: that is its front buffer now */
        st->flips++;
    }
    W(OSD_ADDR) = st->osd_phys[st->osd_cur];
    st->frames++;
}

/* ---------------------------------------------------------------- idle timers */
/* While an app runs no key reaches SysCtl / App, so the camera's own timers would run out: the screen's LCD-off alarm
 * (~30 s on the status screen) hides the OSD, and the auto power-off timer runs.  Both are stopped while the app runs
 * (again every second: a GUI redraw, e.g. the mode dial, re-arms the screen alarm) and restarted at exit the way a key
 * press restarts them, so the camera's normal auto-off starts counting from the exit. */
static void timers_find(AppState *st)
{
    char *a = *(char **)((char *)CALL(FW_APP_HOLDER)() + 4), *p = *(char **)((char *)CALL(FW_APO_HOLDER)() + 4);
    st->app = (a != 0 && W(a) == APP_VPTR) ? a : 0;
    st->apo = (p != 0 && W(p) == APO_VPTR) ? p : 0;
    if (st->app == 0 || st->apo == 0)
        klog("APP: camera timers not recognised, left running");
}

static void keepalive(AppState *st)
{
    u32 t = W(SYSTIM_LO);
    if (t - st->ka_t < 1000)
        return;
    st->ka_t = t;
    if (st->app)
        CALL(FW_ALM_STOP)(st->app + APP_ALARM);
    if (st->apo)
        CALL(FW_APO_STOP)(st->apo);
}

static void timers_restart(AppState *st)
{
    if (st->app)
        CALL(FW_FLG_SET)(st->app + APP_FLAG, 2);    /* as App::OnKeyInfo: the App task re-arms the screen alarm */
    if (st->apo)
        CALL(FW_APO_RESTART)(st->apo);
}

/* ---------------------------------------------------------------- video layer (version 2) */
static u32 ycc(u32 rgb)
{
    long r = rgb >> 16 & 0xFF, g = rgb >> 8 & 0xFF, b = rgb & 0xFF;
    return clamp8((77 * r + 150 * g + 29 * b + 128) >> 8) << 16 | clamp8((-43 * r - 85 * g + 128 * b + 32896) >> 8) << 8
           | clamp8((128 * r - 107 * g - 21 * b + 32896) >> 8);
}

static void video_regs(AppState *st, u32 phys)
{
    H(V_MODE) = H(V_MODE);                          /* the firmware's flip order: mode, Y, Cb, Cr */
    W(V_Y) = phys;
    W(V_CB) = phys + VW * VH;
    W(V_CR) = phys + VW * VH + (VW / 2) * (VH / 2);
}

static void api_video_off(void);

/* the camera's transparent palette entry (class 2; 0x7F) */
static u32 cam_clear(void)
{
    const u8 *e = (const u8 *)FW_PALETTE;
    u32 i;
    for (i = 0; i < 256 && e[5 * i + 4] != 2; i++)
        ;
    return i < 256 ? i : 0x7F;
}

/* take the video layer: 1 = ours */
static int video_on(AppState *st)
{
    u32 i, y;
    st->vsave[0] = H(V_CTRL);
    st->vsave[1] = H(V_W);
    st->vsave[2] = H(V_H);
    st->vsave[3] = W(V_Y);
    st->vsave[4] = W(V_CB);
    st->vsave[5] = W(V_CR);
    st->vsave[6] = H(V_YSTRIDE);
    st->vsave[7] = H(V_CSTRIDE);
    st->vsave[8] = W(V_MUTE);
    if ((st->vsave[1] & 0x7F8) != VW || st->vsave[2] != VH / 2) {
        klog("APP: video layer: unexpected size, not used");
        return 0;
    }
    st->vmem = (u8 *)mem_alloc(NVBUF * VFRAME + 256);
    if (st->vmem == 0) {
        klog("APP: video layer: out of memory");
        return 0;
    }
    y = ((u32)st->vmem + 255) & ~255UL;
    for (i = 0; i < NVBUF; i++) {
        st->vphys[i] = (y + i * VFRAME) & 0x3FFFFFFFUL;
        CALL(FW_MEMSET)((void *)(y + i * VFRAME), 0, VW * VH);                    /* black: Y 0, Cb Cr 128 */
        CALL(FW_MEMSET)((void *)(y + i * VFRAME + VW * VH), 128, VFRAME - VW * VH);
    }
    for (i = 0; i < 256; i++) {
        st->vpal[i] = 0;
        st->vlut[i] = 0x00008080UL;
    }
    st->vcur = 0;
    st->vframes = 0;
    H(V_YSTRIDE) = 2 * VW;
    H(V_CSTRIDE) = VW;
    video_regs(st, st->vphys[0]);
    if (W(V_Y) != st->vphys[0] || H(V_YSTRIDE) != 2 * VW) {
        klog("APP: video layer: registers do not read back, not used");
        api_video_off();
        return 0;
    }
    W(V_MUTE) = st->vsave[8] & 0x7FFFFFFFUL;
    if (!(st->vsave[0] & 0x4000))
        H(V_CTRL) = (u16)(st->vsave[0] | 0x4000);
    if (st->osd_mem != 0)                           /* the OSD: see-through until the app presents an overlay */
        CALL(FW_MEMSET)(st->osd[0], cam_clear(), 2 * st->osd_stride * st->osd_h);
    klog("APP: video layer on");
    return 1;
}

static void api_video_off(void)
{
    AppState *st = state();
    u32 cur;
    if (st == 0 || st->vmem == 0)
        return;
    cur = W(V_Y);
    if (cur == st->vphys[0] || cur == st->vphys[1] || cur == st->vphys[2]) {
        H(V_MODE) = H(V_MODE);
        W(V_Y) = st->vsave[3];
        W(V_CB) = st->vsave[4];
        W(V_CR) = st->vsave[5];
    }
    H(V_YSTRIDE) = (u16)st->vsave[6];
    H(V_CSTRIDE) = (u16)st->vsave[7];
    W(V_MUTE) = st->vsave[8];
    H(V_CTRL) = (u16)st->vsave[0];
    mem_free(st->vmem);
    st->vmem = 0;
    klog("APP: video layer off");
}

/* 8-bit indexed src (w x h) through pal into the next video frame, then flip.
 * Only what the layer scans is written (kx-display.md 4): Y stride 1280 = Y rows 0, 2, 4, .. (panel line p = row 2p);
 * C stride 640 per line pair = chroma rows 0, 2, 4, .. (panel lines 2k and 2k + 1 both use row 2k). */
static int api_present_rgb(const unsigned char *src8, const unsigned long *pal, int w, int h)
{
    AppState *st = state();
    u32 i, p, sy, prev, x, v, a, b, c, d, cur, *yr, *cb, *cr;
    const u32 *s, *lut;
    u8 *f, *yp, *cp;
    if (st == 0 || src8 == 0 || pal == 0 || w < 1 || h < 1 || w > VW || h > VH)
        return 0;
    keepalive(st);
    if (st->vmem == 0 && !video_on(st))
        return 0;
    for (i = 0; i < 256; i++)                       /* palette: only the entries that changed */
        if (pal[i] != st->vpal[i] || st->vframes == 0) {
            st->vpal[i] = pal[i];
            v = ycc(pal[i]);
            st->vlut[i] = (v >> 16) * 0x01010000UL | (v & 0xFFFF);
        }
    lut = st->vlut;
    st->vcur = st->vcur == NVBUF - 1 ? 0 : st->vcur + 1;
    f = (u8 *)(((u32)st->vmem + 255) & ~255UL) + st->vcur * VFRAME;
    prev = 0xFFFFFFFFUL;
    for (p = 0; p < VH / 2; p++) {
        sy = p * (u32)h / (VH / 2);
        yr = (u32 *)(f + 2 * p * VW);
        cb = (u32 *)(f + VW * VH + p * (VW / 2));
        cr = cb + (VW / 2) * (VH / 2) / 4;
        if (sy == prev && (p & 1)) {                /* same source row, no chroma row: copy the Y row above */
            for (x = 0; x < VW / 4; x++)
                yr[x] = yr[x - VW / 2];
            continue;
        }
        prev = sy;
        if (w == VW / 2 && ((u32)src8 & 3) == 0) {   /* 320 wide: 4 pixels = 2 Y words (+ 1 Cb + 1 Cr word) */
            s = (const u32 *)(src8 + sy * (u32)w);
            if (p & 1) {
                for (x = 0; x < VW / 8; x++, yr += 2) {
                    v = *s++;
                    yr[0] = (lut[v >> 24] & 0xFFFF0000UL) | lut[v >> 16 & 0xFF] >> 16;
                    yr[1] = (lut[v >> 8 & 0xFF] & 0xFFFF0000UL) | lut[v & 0xFF] >> 16;
                }
            } else {
                for (x = 0; x < VW / 8; x++, yr += 2) {
                    v = *s++;
                    a = lut[v >> 24];
                    b = lut[v >> 16 & 0xFF];
                    c = lut[v >> 8 & 0xFF];
                    d = lut[v & 0xFF];
                    yr[0] = (a & 0xFFFF0000UL) | b >> 16;
                    yr[1] = (c & 0xFFFF0000UL) | d >> 16;
                    *cb++ = (a & 0xFF00) << 16 | (b & 0xFF00) << 8 | (c & 0xFF00) | (d >> 8 & 0xFF);
                    *cr++ = (a & 0xFF) << 24 | (b & 0xFF) << 16 | (c & 0xFF) << 8 | (d & 0xFF);
                }
            }
        } else {                                    /* any other width: nearest neighbour, byte by byte */
            yp = (u8 *)yr;
            cp = (u8 *)cb;
            for (x = 0; x < VW / 2; x++) {
                a = lut[src8[sy * (u32)w + x * (u32)w / (VW / 2)]];
                yp[2 * x] = yp[2 * x + 1] = (u8)(a >> 24);
                if (!(p & 1)) {
                    cp[x] = (u8)(a >> 8);
                    cp[x + (VW / 2) * (VH / 2)] = (u8)a;
                }
            }
        }
    }
    cur = W(V_Y);                                   /* the camera moved the layer meanwhile: that is its frame now */
    if (cur != st->vphys[0] && cur != st->vphys[1] && cur != st->vphys[2]) {
        st->vsave[3] = cur;
        st->vsave[4] = W(V_CB);
        st->vsave[5] = W(V_CR);
    }
    if (W(V_MUTE) & 0x80000000UL)
        W(V_MUTE) &= 0x7FFFFFFFUL;
    video_regs(st, st->vphys[st->vcur]);
    st->vframes++;
    return 1;
}

/* (-1: none; that index keeps showing the camera's transparent entry until the app sets its colour again) */
static void api_set_transparent(int index)
{
    AppState *st = state();
    if (st != 0 && index >= 0 && index < 256)
        st->lut[index] = (u8)cam_clear();
}

/* the camera's own word for palette slot i, from the ROM table (as ScreenControl::LoadPalette builds it) */
static u32 rom_entry(u32 i)
{
    const u8 *e = (const u8 *)FW_PALETTE + 5 * i;
    return (e[3] == 1 ? 1UL << 27 : 0) | (u32)(e[4] == 0 ? 7 : e[4] == 1 ? 3 : 0) << 24 | (u32)e[0] << 16 | (u32)e[1] << 8 | e[2];
}

/* palette word written with the OSD layer stopped (hypothesis B), as ScreenControl stops it (0x1053D74C: 0x8000) */
static void pal_write_off(u32 slot, u32 word)
{
    u32 ctrl = H(OSD_CTRL);
    H(OSD_CTRL) = 0x8000;
    CALL(FW_SLEEP)(40);                             /* a couple of frames */
    W(DC_PAL + 4 * slot) = word;
    H(OSD_CTRL) = (u16)(ctrl & 0x4000 ? ctrl : 0x4000);
}

static int api_palette_test(int index, unsigned long rgb)
{
    AppState *st = state();
    u32 e = 7UL << 24 | ycc(rgb);
    if (st == 0 || index < 0 || index > 255)
        return 0;
    pal_write_off(PALTEST_SLOT, e);
    st->paltest = 1;
    st->lut[index] = PALTEST_SLOT;
    klog(W(DC_PAL + 4 * PALTEST_SLOT) == e ? "APP: palette test: slot 01 written (reads back)" : "APP: palette test: slot 01 does not read back");
    return W(DC_PAL + 4 * PALTEST_SLOT) == e;
}

/* ---------------------------------------------------------------- take over / give back the screen */
static int begin(AppState *st)
{
    u32 n, i;
    st->osd_w = H(OSD_W);
    st->osd_h = H(OSD_H);
    st->osd_stride = H(OSD_STRIDE) & 0x3FF0;
    if (st->osd_w < 320 || st->osd_w > 1920 || st->osd_h < 120 || st->osd_h > 480 || st->osd_stride < st->osd_w) {
        klog("APP: unexpected OSD layer, not started");
        return 0;
    }
    n = st->osd_stride * st->osd_h;
    st->osd_mem = (u8 *)mem_alloc(2 * n + 32);
    st->fb_mem = (u8 *)mem_alloc(KX_FB_W * KX_FB_H + 16);
    if (st->osd_mem == 0 || st->fb_mem == 0) {
        klog("APP: out of memory, not started");
        return 0;
    }
    st->osd[0] = (u8 *)(((u32)st->osd_mem + 15) & ~15UL);
    st->osd[1] = st->osd[0] + n;
    st->osd_phys[0] = (u32)st->osd[0] & 0x3FFFFFF0UL;
    st->osd_phys[1] = (u32)st->osd[1] & 0x3FFFFFF0UL;
    st->api.fb = (u8 *)(((u32)st->fb_mem + 15) & ~15UL);
    zero(st->osd[0], 2 * n);
    zero(st->api.fb, KX_FB_W * KX_FB_H);
    i = nearest(0, 128, 128);                       /* black until the app sets its palette */
    for (n = 0; n < 256; n++)
        st->lut[n] = (u8)i;
    st->gui_osd = W(OSD_ADDR);
    st->osd_cur = 1;
    st->paltest = 0;
    st->vmem = 0;
    timers_find(st);
    st->ka_t = W(SYSTIM_LO) - 1000;
    keepalive(st);
    api_present();                                  /* (counts the GUI's buffer as a flip: reset below) */
    st->flips = 0;
    st->frames = 0;
    return 1;
}

static void end(AppState *st)
{
    u32 i, cur;
    api_video_off();
    if (st->paltest) {
        pal_write_off(PALTEST_SLOT, rom_entry(PALTEST_SLOT));
        st->paltest = 0;
    }
    if (st->osd_mem != 0) {
        cur = W(OSD_ADDR) & 0x3FFFFFF0UL;
        if (cur == st->osd_phys[0] || cur == st->osd_phys[1])
            W(OSD_ADDR) = st->gui_osd;
    }
    mem_free(st->osd_mem);
    mem_free(st->fb_mem);
    st->osd_mem = 0;
    st->fb_mem = 0;
    st->api.fb = 0;
    for (i = 0; i < NALLOC; i++) {                 /* what the app left behind: open files, memory */
        if (file_of((long)st->allocs[i]))
            CALL(FW_FS_CLOSE)(fsys(), ((KxFile *)st->allocs[i])->fh);
        mem_free(st->allocs[i]);
        st->allocs[i] = 0;
    }
}

static void app_task(AppState *st)
{
    KxApi *a = &st->api;
    a->version = KXAPI_VERSION;
    a->size = sizeof(KxApi);
    a->present = api_present;
    a->set_palette = api_palette;
    a->poll_event = api_poll;
    a->keys_held = api_held;
    a->ticks_ms = api_ticks;
    a->sleep_ms = api_sleep;
    a->alloc = api_alloc;
    a->free = api_free;
    a->fopen = api_fopen;
    a->fread = api_fread;
    a->fseek = api_fseek;
    a->fsize = api_fsize;
    a->fclose = api_fclose;
    a->should_quit = api_quit;
    a->log = api_log;
    a->memcpy = (void *(*)(void *, const void *, unsigned long))FW_MEMCPY;
    a->memset = (void *(*)(void *, int, unsigned long))FW_MEMSET;
    a->sprintf = (int (*)(char *, const char *, ...))FW_SPRINTF;
    a->present_rgb_palette = api_present_rgb;
    a->video_off = api_video_off;
    a->set_transparent = api_set_transparent;
    a->palette_test = api_palette_test;
    if (begin(st)) {
        klog("APP: start");
        app_main(a);
        klog(st->flips ? "APP: exit (GUI flipped while running)" : "APP: exit");
    }
    end(st);
    *(void **)(st->km + KM_LISTENERS) = st->saved_l0;   /* keys go to the camera again */
    st->saved_l0 = 0;
    timers_restart(st);
    st->running = 0;
}

/* ---------------------------------------------------------------- trigger (GUI task, from _app_dk_hook) */
/* (a call, not CALL(): Softune -O4 hoists a constant call target out of a loop as "CALL32:D #imm", which fasm rejects) */
static int ki_pressed(char *ki, int id)
{
    return CALL(FW_KI_PRESSED)(ki, id);
}

static int launch(char *km)
{
    AppState *st = state_of(km);
    char *ki = km + KM_KEYINFO;
    int i;
    if (st == 0) {                                   /* first launch since power-on */
        for (i = 1; i < 4 && *(void **)(km + KM_LISTENERS + 4 * i) != 0; i++)
            ;
        if (i == 4)
            return 0;
        st = (AppState *)mem_alloc(sizeof(AppState));
        if (st == 0)
            return 0;
        zero(st, sizeof(AppState));
        st->task.vptr = task_vt;
        st->lvptr = lst_vt;
        st->magic = MAGIC;
        st->km = km;
        *(void **)(km + KM_LISTENERS + 4 * i) = &st->lvptr;     /* enabled() = 0 while no app runs */
    }
    if (st->running)
        return 1;
    if (st->task.id <= 0 && CALL(FW_TASK_SPAWN)(&st->task, APP_PRIO, APP_STACK, POOL_IMAGE) <= 0) {
        klog("APP: cannot create the task");
        return 0;
    }
    st->quit = 0;
    st->ev_head = st->ev_tail = 0;
    st->gpio_prev = (u8)(~B(GPIO_KEYS) & 0x1F);
    st->held = 0;
    for (i = 0; i < 10; i++)
        if (ki_pressed(ki, kmap[i][0]))
            st->held |= 1UL << kmap[i][1];
    st->saved_l0 = *(void **)(km + KM_LISTENERS);
    st->running = 1;
    *(void **)(km + KM_LISTENERS) = 0;              /* from now on keys go only to us */
    if (!CALL(FW_TASK_ACT)(&st->task)) {
        *(void **)(km + KM_LISTENERS) = st->saved_l0;
        st->running = 0;
        klog("APP: cannot start the task");
        return 0;
    }
    return 1;
}

/* MenuScreen::DispatchKey(screen, key, arg): 1 = key taken (the app starts), 0 = the stock code runs. */
int app_trigger(void *screen, int key, int arg)
{
    char *km;
    if (key != UIK_MENU)
        return 0;
    km = keymgr();
    if (km == 0 || !CALL(FW_KI_PRESSED)(km + KM_KEYINFO, KEY_AV))
        return 0;
    return launch(km);
}

/* keeps the CONST section a multiple of 4 bytes (build.sh adjusts the size) */
const unsigned char app_kpad_launch[7] = {0};
