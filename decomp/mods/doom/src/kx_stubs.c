/* kx_stubs.c: doomgeneric platform pieces the K-x has no use for (joystick needs SDL, ENDOOM a text screen). */
#include "doomtype.h"
#include "i_joystick.h"
#include "i_endoom.h"

void I_InitJoystick(void)
{
}

void I_BindJoystickVariables(void)
{
}

void I_Endoom(byte *data)
{
}
