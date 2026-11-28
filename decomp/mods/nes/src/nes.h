/* nes.h: shared state of the NES runtime (recompiled 6502 code, interpreter, bus, PPU).  C89: Softune fcc911s and the
 * host compiler both build it.  Only NROM (mapper 0) for now.
 *
 * CPU registers live in `cpu`.  Recompiled functions copy the ones they use into locals and write them back at calls
 * and exits; the interpreter works on `cpu` directly, so the two can call each other at any 6502 call boundary.
 * Flags are kept unpacked: c and v are 0/1, Z is set iff z == 0, N is set iff n & 0x80.
 */
#ifndef NES_RT_H
#define NES_RT_H

typedef unsigned char u8;
typedef unsigned short u16;
typedef unsigned int u32;              /* 32 bits on the FR and the host */

typedef struct {
    unsigned a, x, y, s;        /* each 0..255 */
    unsigned c, z, n, v;        /* unpacked flags */
    unsigned i, d;
} Cpu;

extern Cpu cpu;
extern u8 RAM[0x800];
extern u8 PRG[0x8000];          /* $8000-$FFFF; a 16 KB ROM is stored twice */

#define PUSH(val)   (RAM[0x100 + cpu.s] = (u8)(val), cpu.s = (cpu.s - 1) & 0xFF)
#define PULL()      (cpu.s = (cpu.s + 1) & 0xFF, RAM[0x100 + cpu.s])

/* generic 6502 bus access (address known only at run time) */
#define RD(ad)      ((ad) < 0x2000 ? RAM[(ad) & 0x7FF] : (ad) >= 0x8000 ? PRG[(ad) & 0x7FFF] : bus_read((ad), 0))
#define WR(ad, val) do { unsigned wr_a_ = (ad); if (wr_a_ < 0x2000) RAM[wr_a_ & 0x7FF] = (u8)(val); \
                         else bus_write(wr_a_, (val)); } while (0)

unsigned bus_read(unsigned addr, unsigned pc);  /* $2000-$7FFF (and anything else); pc = reading instruction */
void bus_write(unsigned addr, unsigned val);

/* recompiled code <-> runtime */
typedef void (*RcFn)(void);
typedef struct { u16 addr; RcFn fn; } RcEnt;
extern const RcEnt rc_table[];          /* sorted by addr (generated) */
extern const int rc_count;
extern const u32 rc_rom_crc;            /* CRC-32 of the PRG the code was generated from */
extern const unsigned rc_vec_reset, rc_vec_nmi;
extern int rc_force_interp;             /* 1: ignore recompiled code (reference runs) */

void rc_call(unsigned addr);            /* 6502 jump/call to addr: recompiled function or the interpreter */
void rc_idle(void);                     /* the game waits for an interrupt: one frame passes */
void rc_nmi(void);                      /* push PC and P, run the NMI handler */
void rc_rts_dynamic(unsigned s_entry);  /* RTS whose stack depth was not known statically */
void rc_rti_dynamic(unsigned s_entry);
void rc_bail(unsigned pc, unsigned s_entry);    /* continue in the interpreter until this frame returns */
void rc_fault(unsigned pc, const char *why);
void interp_run(unsigned pc, unsigned s_top);   /* interpret until S > s_top */
RcFn rc_lookup(unsigned addr);
void rc_trace(unsigned pc, unsigned a, unsigned x, unsigned y);  /* RC_TRACE builds (host) */

/* machine */
int nes_load(const u8 *ines, u32 size);        /* 0 = ok */
void nes_reset(void);                   /* runs the game; returns only via the platform's exit */
void nes_frame(void);                   /* end of a frame: render, platform hook, NMI */
extern unsigned nes_pad;                /* controller 1: bit 0 A, 1 B, 2 Select, 3 Start, 4 Up, 5 Down, 6 Left, 7 Right */
extern unsigned long nes_frames;

/* platform, implemented per target */
void plat_frame(const u8 *fb);          /* 256 x 240 NES colour indices (0..63); input -> nes_pad; may not return */
void plat_log(const char *s);
void plat_audio(const short *s, int n);  /* one frame of 32 kHz mono audio (533 or 534 samples) */

/* APU */
void apu_reset(void);
void apu_write(unsigned reg, unsigned val);     /* reg = address - $4000 */
unsigned apu_status(void);              /* $4015 read */
int apu_frame(short *out);              /* render one frame of audio (<= 534 samples), returns the count */

/* PPU */
#define NES_W 256
#define NES_H 240
extern u8 *const nes_fb;                /* NES_W x NES_H, 4-byte aligned */
extern int nes_skip_render;             /* platform: 1 = run the next frame without rendering it */
void ppu_reset(void);
void ppu_load_chr(const u8 *chr, unsigned size);  /* size 0: 8 KB CHR RAM */
void ppu_set_mirroring(int vertical);
unsigned ppu_read(unsigned reg, unsigned pc);
void ppu_write(unsigned reg, unsigned val);
void ppu_oam_dma(const u8 *page);
void ppu_render(void);                  /* the frame the last NMI set up -> nes_fb */
void ppu_new_frame(void);
int ppu_nmi_enabled(void);

#endif
