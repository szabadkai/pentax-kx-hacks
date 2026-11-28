/* Film-sim mod: recipe table for Cross Processing Preset 1-3 (data in free flash, see looks.py). */
#ifndef FILM_H
#define FILM_H
typedef unsigned char u8;
#define FILM_LOOKS 3

typedef struct FilmRecipe {          /* 0x14 bytes, same layout as CCrossProcessRecipe +0x00..+0x13 */
    u8 matrix, saturation, hue, hue2, contrast, sharpness, pad0, pad1;
    const u8 *r, *g, *b;
} FilmRecipe;

#ifdef __cplusplus
extern "C" {
#endif
extern const FilmRecipe g_filmRecipes[FILM_LOOKS];
extern const char g_filmTag[];
#ifdef __cplusplus
}
#endif
#endif
