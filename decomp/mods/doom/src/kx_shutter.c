/* kx_shutter.c: keep the camera from taking a picture while Doom runs.
 *
 * The launcher parks the camera's key handler, so the DSP never starts a release from SW-R.  With the built-in flash
 * down that is enough: the body CPU's normal release path (output-compare interrupt 0xC40F6 -> 0xB8FF8) waits for the
 * DSP (simulator, realistic body: -DbodyOc=true -DbodyFlashUp=true).  But while the flash is UP AND CHARGING the body
 * runs the release itself from its charge loop (0x82052 -> 0xB8FF8) and the DSP follows into capture and instant
 * review over Doom (camera 2026-11-16, a dim room: the K-x pops the flash on the half-press = Doom's "use"; reproduced
 * with the emulated body, whose default is flash up and charging; agents/doom/shutter).
 *
 * The charge loop only runs while the charge controller 0xA1A08 says "charging", and that stops while DSP status byte
 * 5 bit 0 is set (body 0x34555; the bit the DSP itself sets during sensor readout).  So while Doom runs the DSP
 * reports that bit (no charging, so no release from the charge loop); its old value is put back before Doom returns.
 *
 * DSP side: CpuCom_Instance 0x1037E1DC, +8 = the 01 status object; DspStatus01_SetField 0x1038888A(obj, field, value)
 * and the getter 0x103889A2(obj, field); field 18 = byte 5 bit 0 (table 0x105DDC38).  Setting a field only changes
 * the buffer; the camera's controller sends the frame with 0x104A12AC(CamCtl).  CamCtl = SysCtl + 0x8C =
 * *(SysCtl's key listener + 0x84) (simulator: SysCtl 0x805FB444, listener +8, CamCtl 0x805FB688); the parked listener
 * is in the launcher's state block next to the launcher's own listener (key slot 1..3: vptr, 'KXAP', km, saved_l0).
 * The capture code also writes the bit, so kx_shutter_keep() puts it back about once a second.
 */
#include <stdio.h>
#include "kxapp.h"
#include "kx_doom.h"

typedef unsigned long u32;
typedef u32 (*FwFn)();

#define FW_CPUCOM       0x1037E1DCUL    /* CpuCom_Instance(): +8 = 01 status object */
#define FW_ST01_SET     0x1038888AUL    /* (obj, field, value) */
#define FW_ST01_GET     0x103889A2UL    /* (obj, field) -> value */
#define FW_CAMCTL_SEND  0x104A12ACUL    /* (CamCtl): send the 01 status frame */
#define FW_KM_HOLDER    0x103A0374UL    /* key manager holder (+4 = key manager) */
#define KM_LISTENERS    0x68
#define APP_MAGIC       0x4B584150UL    /* 'KXAP': the launcher's state, after its listener's vptr */
#define ST_NOCHARGE     18              /* 01 status byte 5 bit 0: "readout", the body stops charging the flash */

static u32 obj, camctl, saved, t_last;

/* the camera controller, through the SysCtl listener the launcher parked (0 = not found) */
static u32 find_camctl(void)
{
    char *km = *(char **)((char *)((FwFn)FW_KM_HOLDER)() + 4);
    u32 i, o, l0, c;
    if (km == 0)
        return 0;
    for (i = 1; i < 4; i++) {
        o = *(u32 *)(km + KM_LISTENERS + 4 * i);
        if (o == 0 || *(u32 *)(o + 4) != APP_MAGIC || *(u32 *)(o + 8) != (u32)km)
            continue;
        l0 = *(u32 *)(o + 12);
        if ((l0 >> 28) != 8 || (*(u32 *)l0 >> 28) != 1)       /* RAM object with a vtable in ROM */
            return 0;
        c = *(u32 *)(l0 + 0x84);
        return (c >> 28) == 8 && (*(u32 *)c >> 28) == 1 ? c : 0;
    }
    return 0;
}

static void set_nocharge(u32 v)
{
    ((FwFn)FW_ST01_SET)(obj, ST_NOCHARGE, v);
    if (camctl)
        ((FwFn)FW_CAMCTL_SEND)(camctl);
}

void kx_shutter_block(void)
{
    u32 inst = ((FwFn)FW_CPUCOM)();
    obj = inst ? *(u32 *)(inst + 8) : 0;
    camctl = find_camctl();
    if (obj == 0 || camctl == 0) {
        kx_api->log("DOOM: shutter: camera status not found, release while charging not blocked");
        obj = 0;
        return;
    }
    saved = ((FwFn)FW_ST01_GET)(obj, ST_NOCHARGE);
    set_nocharge(1);
    t_last = kx_api->ticks_ms();
    kx_api->log("DOOM: shutter: flash charging held off while Doom runs");
}

/* about once a second: the camera's capture code also writes the bit */
void kx_shutter_keep(void)
{
    u32 t;
    if (obj == 0)
        return;
    t = kx_api->ticks_ms();
    if (t - t_last < 1000)
        return;
    t_last = t;
    if (((FwFn)FW_ST01_GET)(obj, ST_NOCHARGE) != 1)
        set_nocharge(1);
}

void kx_shutter_unblock(void)
{
    if (obj == 0)
        return;
    set_nocharge(saved);
    obj = 0;
}
