#!/bin/bash
# The stock AF TEST debug screen (App slot 0x3D, borrowed by our screen while it is shown) still works after our
# screen was used.  Test-only in-memory patch: Setup 4's Pixel Mapping row opens screen 0x3D.  Stock: open it
# directly.  Mod: open AF Fine Adjust, MENU back, then open AF TEST.  The AF TEST LCD must be identical.
source "$(dirname "$0")/lib.sh"; sim_compile
O=$XP/decomp/build/aflens/test/debug_screen; rm -rf "$O"; mkdir -p "$O"; cp "$CFG" "$O/flash.bin"
simrun "$O/stock" 900 -Dfw="$STOCK" -DpatchFile="$T/pixelmap_to_aftest.patch" -Dflash="$O/flash.bin" -DflashOut="$O/stock/fo.bin" -Dscenario="$T/debug_stock.scn"
simrun "$O/mod" 1000 -Dfw="$(mod_main aflens)" -DpatchFile="$T/pixelmap_to_aftest.patch" -Dflash="$O/flash.bin" -DflashOut="$O/mod/fo.bin" -Dscenario="$T/debug_mod.scn"
c() { grep -h "shot $2 ->" "$O/$1/run.log" | sed 's/.*crc lcd //'; }
echo "  AF TEST lcd: stock $(c stock aftest)  mod $(c mod aftest)   (our screen before it: $(c mod afl))"
chk "[ -n '$(c stock aftest)' ] && [ '$(c stock aftest)' = '$(c mod aftest)' ]" "AF TEST debug screen identical to stock after using AF Fine Adjust"
exit $ok
