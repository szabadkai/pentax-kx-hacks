/* kx_sound.c: Doom's sound effects on the K-x speaker (no music), on top of kx_audio.c.
 * DMX lumps (8-bit unsigned, usually 11025 Hz) are played straight from the WAD in RAM.  kx_sound_pump() runs from
 * I_UpdateSound and from every presented frame (wipes don't run the sound update).
 */
#include <stdio.h>
#include <string.h>
#include "kx_doom.h"
#include "kx_audio.h"

#include "doomtype.h"
#include "deh_str.h"
#include "i_sound.h"
#include "m_misc.h"
#include "w_wad.h"
#include "z_zone.h"

#define HW_VOLUME   3                   /* driver level 1..5: the level the camera test used */

static int sound_ok, use_prefix;

void kx_sound_pump(void)
{
    if (sound_ok)
        ka_pump();
}

void kx_sound_done(void)
{
    if (sound_ok) {
        sound_ok = 0;
        ka_done();
    }
}

static boolean cache_sfx(sfxinfo_t *sfx)
{
    const unsigned char *d;
    unsigned long lumplen, len, rate;
    ka_sound_t *k;
    if (sfx->lumpnum < 0)
        return false;
    d = W_CacheLumpNum(sfx->lumpnum, PU_STATIC);
    lumplen = W_LumpLength(sfx->lumpnum);
    if (lumplen < 8 || d[0] != 3 || d[1] != 0)
        return false;
    rate = (unsigned long)d[3] << 8 | d[2];
    len = (unsigned long)d[7] << 24 | (unsigned long)d[6] << 16 | (unsigned long)d[5] << 8 | d[4];
    if (len > lumplen - 8 || len <= 48 || rate == 0)
        return false;
    k = Z_Malloc(sizeof(ka_sound_t), PU_STATIC, 0);
    k->data = d + 8 + 16;               /* DMX skips the first and last 16 samples */
    k->len = len - 32;
    k->step = (rate << 16) / KA_RATE;
    sfx->driver_data = k;
    return true;
}

static void lump_name(sfxinfo_t *sfx, char *buf)
{
    if (sfx->link != NULL)
        sfx = sfx->link;
    if (use_prefix)
        M_snprintf(buf, 9, "ds%s", DEH_String(sfx->name));
    else
        M_StringCopy(buf, DEH_String(sfx->name), 9);
}

static int kx_GetSfxLumpNum(sfxinfo_t *sfx)
{
    char name[9];
    lump_name(sfx, name);
    return W_CheckNumForName(name);
}

static void kx_PrecacheSounds(sfxinfo_t *sounds, int num)
{
    int i;
    char name[9];
    for (i = 0; i < num; i++) {
        lump_name(&sounds[i], name);
        sounds[i].lumpnum = W_CheckNumForName(name);
        if (sounds[i].lumpnum >= 0 && sounds[i].driver_data == NULL)
            cache_sfx(&sounds[i]);
    }
}

static void kx_UpdateSoundParams(int ch, int vol, int sep)
{
    ka_set_volume(ch, vol);
}

static int kx_StartSound(sfxinfo_t *sfx, int ch, int vol, int sep)
{
    if (!sound_ok || ch < 0 || ch >= KA_CHANNELS)
        return -1;
    ka_play(ch, 0, 0);
    if (sfx->driver_data == NULL && !cache_sfx(sfx))
        return -1;
    ka_play(ch, sfx->driver_data, vol);
    return ch;
}

static void kx_StopSound(int ch)
{
    ka_play(ch, 0, 0);
}

static boolean kx_SoundIsPlaying(int ch)
{
    return ka_playing(ch);
}

static void kx_ShutdownSound(void)
{
    kx_sound_done();
}

static boolean kx_InitSound(boolean prefix)
{
    use_prefix = prefix;
    sound_ok = ka_init(kx_api, HW_VOLUME);
    return sound_ok;
}

static void kx_UpdateSound(void)
{
    kx_sound_pump();
}

static snddevice_t sound_devices[] = {SNDDEVICE_SB, SNDDEVICE_PAS, SNDDEVICE_GUS, SNDDEVICE_WAVEBLASTER,
                                      SNDDEVICE_SOUNDCANVAS, SNDDEVICE_AWE32};

sound_module_t kx_sound_module = {
    sound_devices,
    sizeof(sound_devices) / sizeof(*sound_devices),
    kx_InitSound,
    kx_ShutdownSound,
    kx_GetSfxLumpNum,
    kx_UpdateSound,
    kx_UpdateSoundParams,
    kx_StartSound,
    kx_StopSound,
    kx_SoundIsPlaying,
    kx_PrecacheSounds,
};
