/* @fw code  0x10650000 */
/* Film-sim mod: load Cross Processing Preset 1-3 recipes from g_filmRecipes.
 * Called from the hook that replaces the hard-coded Preset 1-3 block of the CCrossProcess
 * constructor (0x1054BA64: LDI:32 #film_load,R12 / CALL @R12 / BRA 0x1054BAEA). The constructor's
 * epilogue returns R4, so this returns its argument unchanged.
 * Recipe slots m_preset5..7 sit at this+0x9C, +0xB4, +0xCC (0x18 apart); FilmRecipe has their
 * layout for +0x00..+0x13, so 5 words are copied per recipe and the vptr at +0x14 is kept. */
#include "film.h"

void *film_load(void *xp)
{
    unsigned long *d = (unsigned long *)((char *)xp + 0x9C);
    const unsigned long *s = (const unsigned long *)g_filmRecipes;
    int i, k;
    for (i = 0; i < FILM_LOOKS; i++, d += 0x18 / 4)
        for (k = 0; k < (int)(sizeof(FilmRecipe) / 4); k++)
            d[k] = *s++;
    return xp;
}

/* Keep this section a multiple of 4 bytes (see looks.py): one NOP after the 0x3E-byte function.
 * build.sh fails if the size changes and this needs adjusting. */
#pragma asm
	.DATA.H	0x9FA0
#pragma endasm
