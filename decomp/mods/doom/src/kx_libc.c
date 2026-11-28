/* kx_libc.c: the C library pieces doomgeneric needs that Softune's lib911 does not give us (or gives in a form that
 * needs a POSIX layer): malloc on the app API, a read-only stdio over the API's file calls, printf to the debug UART,
 * a small sscanf, strdup / strcasecmp, exit() = return to the launcher.  SIMULATION ONLY (see ../README.md).
 * lib911 still provides memcpy/memset/str*, atoi/strtol, qsort, abs, ctype's table, math and the long long helpers.
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdarg.h>
#include <setjmp.h>
#include <errno.h>
#include "kxapp.h"
#include "kx_doom.h"

const KxApi *kx_api;
jmp_buf kx_exit_jmp;
int kx_exit_code;
int errno;

/* ------------------------------------------------------------------ memory */
/* Small blocks: a first-fit heap on one arena from the image pool (header = size | used, 8-byte granules; free
 * neighbours are merged while searching).  Blocks of KX_BIG bytes or more (the zone, the WAD) are separate image-pool
 * allocations; the launcher frees whatever is left at exit. */
#define ARENA   (1536UL * 1024)
#define KX_BIG  (128UL * 1024)
#define USED    1UL

static unsigned long *arena, *arena_end;
static void *bigs[8];

int kx_heap_init(void)
{
    arena = (unsigned long *)kx_to8(kx_api->alloc(ARENA));  /* used through the cached view (kx_cache.c) */
    if (arena == 0)
        return 0;
    arena = (unsigned long *)(((unsigned long)arena + 7) & ~7UL);
    arena_end = arena + (ARENA - 16) / 4;
    arena[0] = (unsigned long)((char *)arena_end - (char *)arena);   /* one free block */
    return 1;
}

static void *big_alloc(size_t n)
{
    int i;
    void *p;
    for (i = 0; i < 8 && bigs[i] != 0; i++)
        ;
    if (i == 8 || (p = kx_api->alloc(n)) == 0)
        return 0;
    bigs[i] = p;                    /* as the launcher gave it (it frees by that address) */
    return kx_to8(p);
}

static int big_free(void *p)
{
    int i;
    p = kx_toC(p);
    for (i = 0; i < 8; i++)
        if (bigs[i] == p) {
            kx_api->free(p);
            bigs[i] = 0;
            return 1;
        }
    return 0;
}

void kx_heap_done(void)
{
    int i;
    for (i = 0; i < 8; i++)
        if (bigs[i] != 0) {
            kx_api->free(bigs[i]);
            bigs[i] = 0;
        }
    if (arena != 0)
        arena = 0;          /* the arena allocation itself is freed with the launcher's allocs at exit */
}

void *malloc(size_t n)
{
    unsigned long *b, *nx, need, sz;
    if (n >= KX_BIG)
        return big_alloc(n);
    if (arena == 0)
        return 0;
    need = ((unsigned long)n + 4 + 7) & ~7UL;
    for (b = arena; b < arena_end; b = (unsigned long *)((char *)b + (*b & ~USED))) {
        if (*b & USED)
            continue;
        sz = *b;
        for (nx = (unsigned long *)((char *)b + sz); nx < arena_end && !(*nx & USED); nx = (unsigned long *)((char *)b + sz))
            sz += *nx;                              /* merge free neighbours */
        *b = sz;
        if (sz >= need) {
            if (sz - need >= 16) {
                *(unsigned long *)((char *)b + need) = sz - need;
                sz = need;
            }
            *b = sz | USED;
            return b + 1;
        }
    }
    return 0;
}

void free(void *p)
{
    unsigned long *b;
    if (p == 0)
        return;
    b = (unsigned long *)p - 1;
    if (arena != 0 && b >= arena && b < arena_end)
        *b &= ~USED;
    else
        big_free(p);
}

void *calloc(size_t n, size_t size)
{
    void *p = malloc(n * size);
    if (p != 0)
        memset(p, 0, n * size);
    return p;
}

void *realloc(void *p, size_t n)
{
    void *q;
    unsigned long old;
    if (p == 0)
        return malloc(n);
    q = malloc(n);
    if (q == 0)
        return 0;
    if ((unsigned long *)p > arena && (unsigned long *)p < arena_end)
        old = (((unsigned long *)p)[-1] & ~USED) - 4;
    else
        old = n;                                    /* a big block: copy what the caller asked for */
    memcpy(q, p, old < n ? old : n);
    free(p);
    return q;
}

char *strdup(const char *s)
{
    size_t n = strlen(s) + 1;
    char *d = (char *)malloc(n);
    if (d != 0)
        memcpy(d, s, n);
    return d;
}

/* ------------------------------------------------------------------ exit */
void exit(int code)
{
    kx_exit_code = code;
    longjmp(kx_exit_jmp, 1);
}

void abort(void)
{
    exit(-1);
}

int atexit(void (*f)(void))
{
    return -1;
}

char *getenv(const char *name)
{
    return 0;
}

int system(const char *cmd)
{
    return -1;
}

int isatty(int fd)
{
    return 0;
}

int mkdir(const char *path, int mode)
{
    errno = EACCES;
    return -1;
}

int remove(const char *path)
{
    return -1;
}

int rename(const char *from, const char *to)
{
    return -1;
}

char *strerror(int e)
{
    return "error";
}

/* ------------------------------------------------------------------ strings */
static int lc(int c)
{
    return c >= 'A' && c <= 'Z' ? c - 'A' + 'a' : c;
}

int strcasecmp(const char *a, const char *b)
{
    int d;
    for (;; a++, b++) {
        d = lc((unsigned char)*a) - lc((unsigned char)*b);
        if (d != 0 || *a == 0)
            return d;
    }
}

int strncasecmp(const char *a, const char *b, size_t n)
{
    int d;
    for (; n > 0; n--, a++, b++) {
        d = lc((unsigned char)*a) - lc((unsigned char)*b);
        if (d != 0 || *a == 0)
            return d;
    }
    return 0;
}

/* ------------------------------------------------------------------ printf */
typedef struct Out { char *p; size_t left; int n; } Out;

static void out_c(Out *o, int c)
{
    if (o->left > 1) {
        *o->p++ = (char)c;
        o->left--;
    }
    o->n++;
}

static void out_pad(Out *o, int c, int n)
{
    for (; n > 0; n--)
        out_c(o, c);
}

int vsnprintf(char *buf, size_t size, const char *fmt, va_list ap)
{
    Out o;
    char num[40], *s;
    const char *f;
    int left, plus, space, zero, alt, width, prec, lng, len, neg, i, base, upper;
    unsigned long u;
    double d;
    o.p = buf;
    o.left = size;
    o.n = 0;
    for (f = fmt; *f; f++) {
        if (*f != '%') {
            out_c(&o, *f);
            continue;
        }
        left = plus = space = zero = alt = 0;
        for (f++;; f++) {
            if (*f == '-') left = 1;
            else if (*f == '+') plus = 1;
            else if (*f == ' ') space = 1;
            else if (*f == '0') zero = 1;
            else if (*f == '#') alt = 1;
            else break;
        }
        width = 0;
        if (*f == '*') {
            width = va_arg(ap, int);
            if (width < 0) { left = 1; width = -width; }
            f++;
        } else
            while (*f >= '0' && *f <= '9')
                width = width * 10 + *f++ - '0';
        prec = -1;
        if (*f == '.') {
            f++;
            prec = 0;
            if (*f == '*') {
                prec = va_arg(ap, int);
                f++;
            } else
                while (*f >= '0' && *f <= '9')
                    prec = prec * 10 + *f++ - '0';
        }
        lng = 0;
        while (*f == 'l' || *f == 'h' || *f == 'L' || *f == 'z')
            f++, lng = 1;
        if (*f == 0)
            break;
        s = num;
        len = 0;
        neg = 0;
        upper = 0;
        base = 10;
        switch (*f) {
        case 'c':
            num[0] = (char)va_arg(ap, int);
            len = 1;
            zero = 0;
            break;
        case 's':
            s = va_arg(ap, char *);
            if (s == 0)
                s = "(null)";
            for (len = 0; s[len] && (prec < 0 || len < prec); len++)
                ;
            zero = 0;
            break;
        case 'd': case 'i':
            i = va_arg(ap, int);
            neg = i < 0;
            u = neg ? 0UL - (unsigned long)i : (unsigned long)i;
            goto unum;
        case 'X':
            upper = 1;
        case 'x':
            base = 16;
            u = va_arg(ap, unsigned int);
            goto unum;
        case 'p':
            base = 16;
            alt = 1;
            u = (unsigned long)va_arg(ap, void *);
            goto unum;
        case 'o':
            base = 8;
            u = va_arg(ap, unsigned int);
            goto unum;
        case 'u':
            u = va_arg(ap, unsigned int);
        unum:
            i = sizeof(num);
            do {
                num[--i] = (char)((upper ? "0123456789ABCDEF" : "0123456789abcdef")[u % base]);
                u /= base;
            } while (u != 0);
            while (prec >= 0 && (int)sizeof(num) - i < prec && i > 4)
                num[--i] = '0';
            if (alt && base == 16 && i > 3) {
                num[--i] = upper ? 'X' : 'x';
                num[--i] = '0';
            }
            if (neg) num[--i] = '-';
            else if (plus) num[--i] = '+';
            else if (space) num[--i] = ' ';
            s = num + i;
            len = sizeof(num) - i;
            if (prec >= 0)
                zero = 0;
            break;
        case 'f': case 'e': case 'g': case 'E': case 'G':
            d = va_arg(ap, double);
            if (prec < 0)
                prec = 6;
            if (prec > 6)
                prec = 6;
            neg = d < 0;
            if (neg) d = -d;
            i = sizeof(num);
            {
                unsigned long ip, fp, sc = 1;
                int k;
                for (k = 0; k < prec; k++)
                    sc *= 10;
                ip = (unsigned long)d;
                fp = (unsigned long)((d - (double)ip) * (double)sc + 0.5);
                if (fp >= sc) { fp -= sc; ip++; }
                for (k = 0; k < prec; k++) {
                    num[--i] = (char)('0' + fp % 10);
                    fp /= 10;
                }
                if (prec > 0)
                    num[--i] = '.';
                do {
                    num[--i] = (char)('0' + ip % 10);
                    ip /= 10;
                } while (ip != 0 && i > 1);
            }
            if (neg) num[--i] = '-';
            s = num + i;
            len = sizeof(num) - i;
            break;
        case '%':
            num[0] = '%';
            len = 1;
            break;
        default:
            num[0] = *f;
            len = 1;
            break;
        }
        if (!left && zero && (*s == '-' || *s == '+' || *s == ' ') && len > 0) {
            out_c(&o, *s++);
            len--;
            width--;
        }
        if (!left)
            out_pad(&o, zero ? '0' : ' ', width - len);
        for (i = 0; i < len; i++)
            out_c(&o, s[i]);
        if (left)
            out_pad(&o, ' ', width - len);
    }
    if (size > 0)
        *o.p = 0;
    return o.n;
}

int vsprintf(char *buf, const char *fmt, va_list ap)
{
    return vsnprintf(buf, 0x7FFFFFFF, fmt, ap);
}

int snprintf(char *buf, size_t n, const char *fmt, ...)
{
    va_list ap;
    int r;
    va_start(ap, fmt);
    r = vsnprintf(buf, n, fmt, ap);
    va_end(ap);
    return r;
}

int sprintf(char *buf, const char *fmt, ...)
{
    va_list ap;
    int r;
    va_start(ap, fmt);
    r = vsnprintf(buf, 0x7FFFFFFF, fmt, ap);
    va_end(ap);
    return r;
}

/* Console output: collected into lines, each line one api->log() call ("DOOM: " prefix).  The UART costs ~90 us per
 * character on the camera, so only start-up messages and errors are printed in practice. */
static char con[128];
static int con_n;

static void con_flush(void)
{
    char line[136];
    if (con_n == 0)
        return;
    memcpy(line, "DOOM: ", 6);
    memcpy(line + 6, con, con_n);
    line[6 + con_n] = 0;
    if (kx_api != 0)
        kx_api->log(line);
    con_n = 0;
}

static void con_puts(const char *s)
{
    for (; *s; s++) {
        if (*s == '\n')
            con_flush();
        else if (*s != '\r') {
            if (con_n == (int)sizeof(con) - 1)
                con_flush();
            con[con_n++] = *s;
        }
    }
}

int vprintf(const char *fmt, va_list ap)
{
    char buf[512];
    int r = vsnprintf(buf, sizeof(buf), fmt, ap);
    con_puts(buf);
    return r;
}

int printf(const char *fmt, ...)
{
    va_list ap;
    int r;
    va_start(ap, fmt);
    r = vprintf(fmt, ap);
    va_end(ap);
    return r;
}

int puts(const char *s)
{
    con_puts(s);
    con_puts("\n");
    return 0;
}

int putchar(int c)
{
    char s[2];
    s[0] = (char)c;
    s[1] = 0;
    con_puts(s);
    return c;
}

/* ------------------------------------------------------------------ stdio (read only) */
struct KxFILE { long h; int std, eof, err; };
static FILE std_files[3] = { {0, 1, 0, 0}, {0, 1, 0, 0}, {0, 1, 0, 0} };
FILE *stdin = &std_files[0], *stdout = &std_files[1], *stderr = &std_files[2];
#define NFILES 4
static FILE files[NFILES];

/* Only "C:\..." paths are passed to the camera's file system; nothing can be written. */
FILE *fopen(const char *path, const char *mode)
{
    int i;
    long h;
    const char *m;
    for (m = mode; *m; m++)
        if (*m == 'w' || *m == 'a' || *m == '+') {
            errno = EACCES;
            return 0;
        }
    if (kx_api == 0 || path == 0 || !((path[0] == 'C' || path[0] == 'c') && path[1] == ':' && path[2] == '\\')) {
        errno = ENOENT;
        return 0;
    }
    for (i = 0; i < NFILES && files[i].h != 0; i++)
        ;
    if (i == NFILES || (h = kx_api->fopen(path)) == 0) {
        errno = ENOENT;
        return 0;
    }
    files[i].h = h;
    files[i].std = files[i].eof = files[i].err = 0;
    return &files[i];
}

int fclose(FILE *f)
{
    if (f == 0 || f->std || f->h == 0)
        return EOF;
    kx_api->fclose(f->h);
    f->h = 0;
    return 0;
}

size_t fread(void *buf, size_t size, size_t n, FILE *f)
{
    long r;
    if (f == 0 || f->std || f->h == 0 || size == 0)
        return 0;
    /* into a cached buffer: the card data lands through the uncached view (as the card driver is known to work);
     * the data cache is emptied before (dirty lines) and after (stale lines) */
    if (kx_toC(buf) != buf) {
        kx_dcache_evict();
        r = kx_api->fread(f->h, kx_toC(buf), (unsigned long)(size * n));
        kx_dcache_evict();
    } else
        r = kx_api->fread(f->h, buf, (unsigned long)(size * n));
    if (r < 0) {
        f->err = 1;
        return 0;
    }
    if ((size_t)r < size * n)
        f->eof = 1;
    return (size_t)r / size;
}

size_t fwrite(const void *buf, size_t size, size_t n, FILE *f)
{
    char line[256];
    size_t k = size * n;
    if (f == stdout || f == stderr) {
        if (k > sizeof(line) - 1)
            k = sizeof(line) - 1;
        memcpy(line, buf, k);
        line[k] = 0;
        con_puts(line);
        return n;
    }
    return 0;
}

int fseek(FILE *f, long off, int whence)
{
    if (f == 0 || f->std || f->h == 0)
        return -1;
    if (kx_api->fseek(f->h, off, whence) < 0)
        return -1;
    f->eof = 0;
    return 0;
}

long ftell(FILE *f)
{
    if (f == 0 || f->std || f->h == 0)
        return -1;
    return kx_api->fseek(f->h, 0, SEEK_CUR);
}

int feof(FILE *f)
{
    return f != 0 && f->eof;
}

int ferror(FILE *f)
{
    return f != 0 && f->err;
}

int fflush(FILE *f)
{
    return 0;
}

int fileno(FILE *f)
{
    return f == stdin ? 0 : f == stdout ? 1 : f == stderr ? 2 : 3;
}

int fgetc(FILE *f)
{
    unsigned char c;
    return fread(&c, 1, 1, f) == 1 ? c : EOF;
}

char *fgets(char *s, int n, FILE *f)
{
    int i = 0, c;
    while (i < n - 1 && (c = fgetc(f)) != EOF) {
        s[i++] = (char)c;
        if (c == '\n')
            break;
    }
    if (i == 0)
        return 0;
    s[i] = 0;
    return s;
}

int vfprintf(FILE *f, const char *fmt, va_list ap)
{
    if (f == stdout || f == stderr)
        return vprintf(fmt, ap);
    return -1;
}

int fprintf(FILE *f, const char *fmt, ...)
{
    va_list ap;
    int r;
    va_start(ap, fmt);
    r = vfprintf(f, fmt, ap);
    va_end(ap);
    return r;
}

int fputc(int c, FILE *f)
{
    if (f == stdout || f == stderr)
        return putchar(c);
    return EOF;
}

int fputs(const char *s, FILE *f)
{
    if (f == stdout || f == stderr) {
        con_puts(s);
        return 0;
    }
    return EOF;
}

void kx_files_done(void)
{
    int i;
    con_flush();
    for (i = 0; i < NFILES; i++)
        if (files[i].h != 0) {
            kx_api->fclose(files[i].h);
            files[i].h = 0;
        }
}

/* ------------------------------------------------------------------ scanf (what m_misc / m_config use) */
static int is_sp(int c)
{
    return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f' || c == '\v';
}

static int digit(int c, int base)
{
    int v = c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'z' ? c - 'a' + 10 : c >= 'A' && c <= 'Z' ? c - 'A' + 10 : 99;
    return v < base ? v : -1;
}

typedef struct In { const char *s; FILE *f; int c; } In;

static int in_peek(In *in)
{
    if (in->f == 0)
        return (unsigned char)*in->s ? (unsigned char)*in->s : EOF;
    if (in->c == -2)
        in->c = fgetc(in->f);
    return in->c;
}

static void in_next(In *in)
{
    if (in->f == 0)
        in->s++;
    else
        in->c = -2;
}

static int vscan(In *in, const char *fmt, va_list ap)
{
    int count = 0, width, base, neg, any, c, inv, k;
    unsigned long v;
    char *dst, set[256];
    const char *f;
    for (f = fmt; *f; f++) {
        if (is_sp((unsigned char)*f)) {
            while (in_peek(in) != EOF && is_sp(in_peek(in)))
                in_next(in);
            continue;
        }
        if (*f != '%') {
            if (in_peek(in) != (unsigned char)*f)
                break;
            in_next(in);
            continue;
        }
        f++;
        width = 0;
        while (*f >= '0' && *f <= '9')
            width = width * 10 + *f++ - '0';
        if (width == 0)
            width = 0x7FFFFFFF;
        while (*f == 'l' || *f == 'h')
            f++;
        if (*f == '[') {
            inv = 0;
            f++;
            if (*f == '^') { inv = 1; f++; }
            for (k = 0; k < 256; k++)
                set[k] = (char)inv;
            if (*f == ']')
                set[(unsigned char)*f++] = (char)!inv;
            for (; *f && *f != ']'; f++)
                set[(unsigned char)*f] = (char)!inv;
            dst = va_arg(ap, char *);
            any = 0;
            while (width-- > 0 && (c = in_peek(in)) != EOF && set[c]) {
                *dst++ = (char)c;
                in_next(in);
                any = 1;
            }
            *dst = 0;
            if (!any)
                break;
            count++;
            continue;
        }
        if (*f != 'c')
            while (in_peek(in) != EOF && is_sp(in_peek(in)))
                in_next(in);
        if (in_peek(in) == EOF)
            return count ? count : EOF;
        if (*f == 's') {
            dst = va_arg(ap, char *);
            while (width-- > 0 && (c = in_peek(in)) != EOF && !is_sp(c)) {
                *dst++ = (char)c;
                in_next(in);
            }
            *dst = 0;
            count++;
            continue;
        }
        if (*f == 'c') {
            dst = va_arg(ap, char *);
            *dst = (char)in_peek(in);
            in_next(in);
            count++;
            continue;
        }
        base = *f == 'x' || *f == 'X' ? 16 : *f == 'o' ? 8 : 10;
        neg = 0;
        c = in_peek(in);
        if (c == '-' || c == '+') {
            neg = c == '-';
            in_next(in);
            width--;
        }
        if (*f == 'i' && in_peek(in) == '0') {
            in_next(in);
            width--;
            if (in_peek(in) == 'x' || in_peek(in) == 'X') {
                base = 16;
                in_next(in);
                width--;
            } else
                base = 8;
            any = 1;
        } else
            any = 0;
        v = 0;
        while (width-- > 0 && (c = in_peek(in)) != EOF && digit(c, base) >= 0) {
            v = v * base + digit(c, base);
            in_next(in);
            any = 1;
        }
        if (!any)
            break;
        *va_arg(ap, int *) = neg ? -(int)v : (int)v;
        count++;
    }
    return count;
}

int sscanf(const char *s, const char *fmt, ...)
{
    va_list ap;
    In in;
    int r;
    in.s = s;
    in.f = 0;
    in.c = -2;
    va_start(ap, fmt);
    r = vscan(&in, fmt, ap);
    va_end(ap);
    return r;
}

int fscanf(FILE *f, const char *fmt, ...)
{
    va_list ap;
    In in;
    int r;
    in.s = 0;
    in.f = f;
    in.c = -2;
    va_start(ap, fmt);
    r = vscan(&in, fmt, ap);
    va_end(ap);
    return r;
}
