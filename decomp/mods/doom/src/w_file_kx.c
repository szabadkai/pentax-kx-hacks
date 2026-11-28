/* w_file_kx.c: WAD files for the K-x port (replaces w_file_stdc.c; same class name, so w_file.c is unchanged).
 * The whole file is read into one image-pool block at open (DOOM1.WAD: 4 MB, ~1.5 s of card reads on a camera [G]);
 * if every lump starts on a 4-byte boundary (true for DOOM1.WAD v1.9) the block is also the "mapped" file, so
 * W_CacheLumpNum returns pointers into it and no lump is copied into the zone.  Otherwise lumps are copied (memcpy).
 * SIMULATION ONLY.
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "kx_doom.h"
#include "w_file.h"
#include "z_zone.h"
#include "i_system.h"

typedef struct
{
    wad_file_t wad;
    byte *data;
} kx_wad_file_t;

extern wad_file_class_t stdc_wad_file;

#define CHUNK (128UL * 1024)

static unsigned long le32(const byte *p)
{
    return p[0] | (unsigned long)p[1] << 8 | (unsigned long)p[2] << 16 | (unsigned long)p[3] << 24;
}

/* 1 = every lump of the directory starts 4-aligned (FR loads words / halfwords only from aligned addresses) */
static int lumps_aligned(const byte *d, unsigned long len)
{
    unsigned long n, ofs, i;
    if (len < 12 || (memcmp(d, "IWAD", 4) != 0 && memcmp(d, "PWAD", 4) != 0))
        return 0;
    n = le32(d + 4);
    ofs = le32(d + 8);
    if (ofs > len || n > (len - ofs) / 16)
        return 0;
    for (i = 0; i < n; i++)
        if (le32(d + ofs + 16 * i) & 3)
            return 0;
    return 1;
}

static wad_file_t *W_KX_OpenFile(char *path)
{
    kx_wad_file_t *result;
    FILE *f;
    long len, done, n;
    const char *name;
    byte *data;
    char what[64];

    f = fopen(path, "rb");
    if (f == NULL)
        return NULL;
    fseek(f, 0, SEEK_END);
    len = ftell(f);
    fseek(f, 0, SEEK_SET);
    data = len > 0 ? (byte *)malloc(len) : NULL;
    if (data == NULL)
    {
        fclose(f);
        I_Error("Not enough memory to load %s (%ld bytes)", path, len);
    }
    name = strrchr(path, '\\');
    sprintf(what, "LOADING %s", name ? name + 1 : path);
    for (done = 0; done < len; done += n)
    {
        kx_progress(what, done, len);
        kx_check_quit();
        n = (long)fread(data + done, 1, len - done > (long)CHUNK ? CHUNK : len - done, f);
        if (n <= 0)
        {
            fclose(f);
            free(data);
            I_Error("Read error in %s at %ld of %ld bytes", path, done, len);
        }
    }
    kx_progress(what, len, len);
    fclose(f);

    result = Z_Malloc(sizeof(kx_wad_file_t), PU_STATIC, 0);
    result->wad.file_class = &stdc_wad_file;
    result->wad.mapped = lumps_aligned(data, len) ? data : NULL;
    result->wad.length = len;
    result->data = data;
    printf("W_KX_OpenFile: %s, %ld bytes in RAM%s\n", path, len, result->wad.mapped ? ", mapped" : "");
    return &result->wad;
}

static void W_KX_CloseFile(wad_file_t *wad)
{
    kx_wad_file_t *kx_wad = (kx_wad_file_t *) wad;
    free(kx_wad->data);
    Z_Free(kx_wad);
}

static size_t W_KX_Read(wad_file_t *wad, unsigned int offset, void *buffer, size_t buffer_len)
{
    kx_wad_file_t *kx_wad = (kx_wad_file_t *) wad;
    if (offset >= wad->length)
        return 0;
    if (buffer_len > wad->length - offset)
        buffer_len = wad->length - offset;
    memcpy(buffer, kx_wad->data + offset, buffer_len);
    return buffer_len;
}

wad_file_class_t stdc_wad_file =
{
    W_KX_OpenFile,
    W_KX_CloseFile,
    W_KX_Read,
};
