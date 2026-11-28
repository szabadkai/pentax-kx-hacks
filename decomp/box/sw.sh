#!/bin/bash
# Run a Softune tool under Wine, headless: sw.sh fcc911s args...
unset DISPLAY WAYLAND_DISPLAY
export WINEPREFIX=$HOME/kxdecomp/wineprefix WINEDEBUG=-all WINEDLLOVERRIDES="mscoree,mshtml=;winex11.drv=;winewayland.drv="
S="Z:${HOME//\//\\}\\kxdecomp\\softune"
export FETOOL="$S" INC911="$S\Lib\911\include" LIB911="$S\Lib\911" OPT911="$S\Lib\911" FELANG=ASCII
export WINEPATH="$S\Bin"
exec wine "$@" 2> >(grep -v -e '^MESA' -e '^pci id' >&2)
