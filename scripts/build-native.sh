#!/bin/bash
# Build all Flip 4 native binaries with the NDK (run in WSL). Outputs to $OUT
# (default: this repo's native/ — but on the Drive mirror prefer a scratch dir).
# Also runs the host-side ADPCM codec self-test.
set -e
NDK=${NDK:-~/android-ndk-r27c}
CC=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/armv7a-linux-androideabi21-clang
HERE=$(cd "$(dirname "$0")/.." && pwd)
SRC="$HERE/native"
OUT=${OUT:-"$SRC"}

echo "== ADPCM host self-test =="
gcc -DADPCM_SELFTEST -x c "$SRC/adpcm.h" -o /tmp/adptest -lm && /tmp/adptest

echo "== cross-compile (armv7, API 21) =="
"$CC" -O2 -Wall -o "$OUT/btbridge"     "$SRC/btbridge.c"
"$CC" -O2 -Wall -o "$OUT/btctl"        "$SRC/btctl.c"
"$CC" -O2 -Wall -o "$OUT/flip4-data"   "$SRC/flip4-data.c"
"$CC" -O2 -Wall -o "$OUT/flip4-audio"  "$SRC/flip4-audio.c"
"$CC" -O2 -Wall -o "$OUT/flip4-inject" "$SRC/flip4-inject.c"
ls -l "$OUT"/btbridge "$OUT"/btctl "$OUT"/flip4-data "$OUT"/flip4-audio "$OUT"/flip4-inject
echo "== done =="
