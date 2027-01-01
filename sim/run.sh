#!/bin/sh
# Build and run the K-x boot harness on the Nikon Hacker emulator classes.
#   ./run.sh [DECRYPTED_MAIN.bin] [million-instructions] [stubs-file]
# Without a firmware argument it uses ../fw/kx103_main.bin, decrypting the update file the first time.
# Needs: JDK 17 (Homebrew openjdk@17), emulator classes compiled to $NH_CLASSES.
set -e
cd "$(dirname "$0")"
if [ -n "$JAVA_HOME" ]; then J=$JAVA_HOME/bin
elif command -v javac >/dev/null 2>&1; then J=$(dirname "$(command -v javac)")
elif [ -x /opt/homebrew/opt/openjdk@17/bin/javac ]; then J=/opt/homebrew/opt/openjdk@17/bin
else echo "no JDK found: set JAVA_HOME (JDK 17+)" >&2; exit 1; fi
NH=${NH:-$HOME/pentax-kx-hacks/ext/nikon-firmware-tools/Java/Emulator}
NH_CLASSES=${NH_CLASSES:-build/nhemu}
if [ ! -d "$NH_CLASSES/com" ]; then
  echo "compiling Nikon emulator into $NH_CLASSES ..."
  mkdir -p "$NH_CLASSES/gen/com/nikonhacker"
  sed -e 's/@APPNAME@/NikonEmulator/' -e 's/@APPVERSION@/kx-dev/' -e 's/@BUILDTIME@/local/' \
      "$NH/src/template/com/nikonhacker/ApplicationInfo.java" > "$NH_CLASSES/gen/com/nikonhacker/ApplicationInfo.java"
  { find "$NH/src/main" -name '*.java'; echo "$NH_CLASSES/gen/com/nikonhacker/ApplicationInfo.java"; } > "$NH_CLASSES/srcs.txt"
  "$J/javac" -nowarn -encoding UTF-8 -source 8 -target 8 -cp "$NH/lib/*" -d "$NH_CLASSES" @"$NH_CLASSES/srcs.txt" 2>&1 | grep -v '^Note' || true
  (cd "$NH/src/main" && find . -type f ! -name '*.java' | while read f; do mkdir -p "$OLDPWD/$NH_CLASSES/$(dirname "$f")"; cp "$f" "$OLDPWD/$NH_CLASSES/$f"; done)
fi
# Firmware: first argument if it is a file, else ../fw/kx103_main.bin (built from the update file on first use).
FW_SRC=${FW_SRC:-$HOME/Downloads/KX_E103M/FWDC206B.BIN}
if [ -f "${1:-}" ]; then FW="$1"; shift; else FW=../fw/kx103_main.bin; fi
if [ ! -f "$FW" ]; then
  echo "decrypting $FW_SRC -> $FW ..."
  mkdir -p ../fw
  python3 -I ../tools/kx_fw.py decrypt "$FW_SRC" ../fw/kx103_dec.bin
  head -c $((0xA00000)) ../fw/kx103_dec.bin > "$FW"
fi
mkdir -p build/kx
"$J/javac" -nowarn -cp "$NH_CLASSES:$NH/lib/*" -d build/kx src/Kx*.java
exec "$J/java" -Xmx1500m $JOPTS -cp "build/kx:$NH_CLASSES:$NH/lib/*" KxBoot "$FW" "$@"
