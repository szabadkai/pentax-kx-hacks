/* stdlib.h for the K-x Doom port: lib911 (Softune) conversions / qsort / abs, our own malloc family, exit, getenv,
 * system (src/kx_libc.c). */
#ifndef KX_STDLIB_H
#define KX_STDLIB_H
#include <stddef.h>
#define EXIT_FAILURE 1
#define EXIT_SUCCESS 0
#define RAND_MAX 0x7fffffff
typedef struct { int quot; int rem; } div_t;
typedef struct { long quot; long rem; } ldiv_t;
double atof(const char *s);
int atoi(const char *s);
long atol(const char *s);
double strtod(const char *s, char **e);
long strtol(const char *s, char **e, int base);
unsigned long strtoul(const char *s, char **e, int base);
int rand(void);
void srand(unsigned int seed);
void *malloc(size_t n);
void *calloc(size_t n, size_t size);
void *realloc(void *p, size_t n);
void free(void *p);
void abort(void);
int atexit(void (*f)(void));
void exit(int code);
char *getenv(const char *name);
int system(const char *cmd);
void *bsearch(const void *k, const void *b, size_t n, size_t size, int (*cmp)(const void *, const void *));
void qsort(void *b, size_t n, size_t size, int (*cmp)(const void *, const void *));
int abs(int x);
long labs(long x);
div_t div(int a, int b);
ldiv_t ldiv(long a, long b);
#endif
