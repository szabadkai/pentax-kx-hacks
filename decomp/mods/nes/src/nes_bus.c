/* nes_bus.c: cartridge load (iNES, NROM), the CPU bus above $2000, controller 1, the frame loop. */
#include "nes.h"

unsigned nes_pad;
unsigned long nes_frames;
int nes_skip_render;
static u8 sram[0x2000];
static unsigned pad_shift, pad_strobe;

static u32 crc32(const u8 *p, u32 n)
{
    u32 c = 0xFFFFFFFFUL;
    while (n--) {
        int k;
        c ^= *p++;
        for (k = 0; k < 8; k++)
            c = (c >> 1) ^ (0xEDB88320UL & (0UL - (c & 1)));
    }
    return c ^ 0xFFFFFFFFUL;
}

int nes_load(const u8 *ines, u32 size)
{
    unsigned npr, nch, off, k;
    if (size < 16 || ines[0] != 'N' || ines[1] != 'E' || ines[2] != 'S' || ines[3] != 0x1A)
        return 1;
    npr = ines[4];
    nch = ines[5];
    if (((ines[6] >> 4) | (ines[7] & 0xF0)) != 0)
        return 2;                       /* not NROM */
    off = 16 + ((ines[6] & 4) ? 512 : 0);
    if ((npr != 1 && npr != 2) || size < off + npr * 16384UL + nch * 8192UL)
        return 3;
    for (k = 0; k < 0x8000; k++)
        PRG[k] = ines[off + (k % (npr * 16384UL))];
    ppu_reset();
    apu_reset();
    ppu_load_chr(nch ? ines + off + npr * 16384UL : 0, nch ? 0x2000 : 0);
    ppu_set_mirroring(ines[6] & 1);
    if (crc32(PRG, 0x8000) != rc_rom_crc) {
        plat_log("ROM differs from the one the code was recompiled from: interpreter only");
        rc_force_interp = 1;
    }
    return 0;
}

void nes_reset(void)
{
    unsigned k;
    for (k = 0; k < 0x800; k++)
        RAM[k] = 0;
    cpu.a = cpu.x = cpu.y = 0;
    cpu.c = cpu.v = cpu.d = 0;
    cpu.z = 1;
    cpu.n = 0;
    cpu.i = 1;
    cpu.s = 0xFD;
    if (rc_force_interp)
        interp_run(PRG[0x7FFC] | PRG[0x7FFD] << 8, 0x100);     /* reset never returns: no S ends it (TXS) */
    else
        rc_call(rc_vec_reset);
    rc_fault(0, "reset handler returned");
}

void nes_frame(void)
{
    if (!nes_skip_render)
        ppu_render();
    {
        static short snd[540];
        plat_audio(snd, apu_frame(snd));
    }
    plat_frame(nes_fb);
    nes_frames++;
    ppu_new_frame();
    if (ppu_nmi_enabled())
        rc_nmi();
}

unsigned bus_read(unsigned addr, unsigned pc)
{
    if (addr < 0x2000)
        return RAM[addr & 0x7FF];
    if (addr < 0x4000)
        return ppu_read(addr & 7, pc);
    if (addr == 0x4016) {
        unsigned r;
        if (pad_strobe)
            return 0x40 | (nes_pad & 1);
        r = pad_shift & 1;
        pad_shift = (pad_shift >> 1) | 0x80;
        return 0x40 | r;
    }
    if (addr == 0x4017)
        return 0x40;
    if (addr == 0x4015)
        return apu_status();
    if (addr < 0x6000)
        return 0;
    if (addr < 0x8000)
        return sram[addr - 0x6000];
    return PRG[addr & 0x7FFF];
}

void bus_write(unsigned addr, unsigned val)
{
    val &= 0xFF;
    if (addr < 0x2000)
        RAM[addr & 0x7FF] = (u8)val;
    else if (addr < 0x4000)
        ppu_write(addr & 7, val);
    else if (addr == 0x4014) {
        u8 page[256];
        unsigned k, base = val << 8;
        if (base < 0x2000)
            ppu_oam_dma(RAM + (base & 0x7FF));
        else {
            for (k = 0; k < 256; k++)
                page[k] = (u8)RD(base + k);
            ppu_oam_dma(page);
        }
    } else if (addr == 0x4016) {
        pad_strobe = val & 1;
        if (pad_strobe)
            pad_shift = nes_pad;
        else
            pad_shift = nes_pad;
    } else if (addr < 0x4018)
        apu_write(addr & 0x1F, val);
    else if (addr >= 0x6000 && addr < 0x8000)
        sram[addr - 0x6000] = (u8)val;
}
