#!/usr/bin/env bash
#
# Fetch the official TEN VAD library for arm64-v8a (https://github.com/TEN-framework/ten-vad,
# pinned to a commit and checked by SHA-256) and build the small JNI glue around it
# (app/src/main/cpp/ten_vad_jni.c) with the NDK. Both end up in app/src/main/jniLibs/arm64-v8a/.
#
# Called by prepare-native.sh; can be run on its own:
#   export ANDROID_NDK=/path/to/ndk
#   ./scripts/prepare-ten-vad.sh
#
set -euo pipefail

# TEN VAD 1.0, "Raise when native VAD processing fails (#98)", 2026-12-07
TEN_VAD_COMMIT=d3bf5b1719f89e81c91d42c9bdc6b23fa5cf6a76
TEN_VAD_SO_SHA256=6bc63b352ff5d0752b7c90ca7eb0b23189d5e9cbea9979f82fac962d2ac3c5a5
TEN_VAD_H_SHA256=21409e22b80a104d1eeeb11527812baeaf96f9a59819e2e2fb3b3d462c609f7f
# must not be higher than minSdk in app/build.gradle.kts
API_LEVEL=29

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK_DIR=${WORK_DIR:-$ROOT/build/voice-native}
OUT=$ROOT/app/src/main/jniLibs/arm64-v8a
SRC=$ROOT/app/src/main/cpp/ten_vad_jni.c

if [ -z "${ANDROID_NDK:-}" ]; then
  ANDROID_NDK=${ANDROID_NDK_HOME:-${ANDROID_NDK_LATEST_HOME:-}}
fi
if [ -z "${ANDROID_NDK:-}" ] || [ ! -d "$ANDROID_NDK" ]; then
  echo "Please set ANDROID_NDK" >&2
  exit 1
fi

sha256() {
  if command -v sha256sum > /dev/null; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi
}

fetch() {
  # fetch <path in the repository> <output> <sha256>
  local url=https://raw.githubusercontent.com/TEN-framework/ten-vad/$TEN_VAD_COMMIT/$1
  if [ -f "$2" ] && [ "$(sha256 "$2")" = "$3" ]; then return 0; fi
  for i in 1 2 3 4 5; do
    if curl -fSL --retry 3 -o "$2.part" "$url"; then
      local got
      got=$(sha256 "$2.part")
      if [ "$got" = "$3" ]; then
        mv "$2.part" "$2"
        return 0
      fi
      echo "$1: unexpected SHA-256 $got (want $3)" >&2
      rm -f "$2.part"
      return 1
    fi
    echo "download failed ($i), retrying..." >&2
    sleep 5
  done
  return 1
}

DIR=$WORK_DIR/ten-vad-$TEN_VAD_COMMIT
mkdir -p "$DIR" "$OUT"
fetch lib/Android/arm64-v8a/libten_vad.so "$DIR/libten_vad.so" "$TEN_VAD_SO_SHA256"
fetch include/ten_vad.h "$DIR/ten_vad.h" "$TEN_VAD_H_SHA256"
cp -v "$DIR/libten_vad.so" "$OUT/"

CC=
for bin in "$ANDROID_NDK"/toolchains/llvm/prebuilt/*/bin; do
  if [ -x "$bin/aarch64-linux-android$API_LEVEL-clang" ]; then
    CC=$bin/aarch64-linux-android$API_LEVEL-clang
    break
  fi
done
if [ -z "$CC" ]; then
  echo "No aarch64-linux-android$API_LEVEL-clang in $ANDROID_NDK" >&2
  exit 1
fi

# 16 KB pages (Android 15+ devices may use them; libten_vad.so is already 16 KB aligned)
"$CC" -std=c11 -O2 -fPIC -shared -Wall -Wextra -Werror -fvisibility=hidden \
  -I"$DIR" "$SRC" -o "$OUT/libten_vad_jni.so" \
  -L"$OUT" -lten_vad \
  -Wl,-soname,libten_vad_jni.so -Wl,--no-undefined -Wl,-z,max-page-size=16384 \
  -Wl,--build-id=sha1 -s

# the JNI entry points are exported, and the glue links against libten_vad.so by its soname
# (output captured first: grep -q in a pipe would SIGPIPE readelf and trip pipefail)
READELF=$(dirname "$CC")/llvm-readelf
dynamic=$("$READELF" -d "$OUT/libten_vad_jni.so")
grep -q 'NEEDED.*\[libten_vad.so\]' <<<"$dynamic" \
  || { echo "libten_vad_jni.so does not link libten_vad.so" >&2; exit 1; }
symbols=$("$READELF" --dyn-syms "$OUT/libten_vad_jni.so")
for sym in nativeCreate nativeDestroy nativeProcess nativeVersion; do
  grep -Eq "GLOBAL +DEFAULT +[0-9]+ +Java_io_github_capsopasme_audioinput_asr_TenVad_$sym\$" <<<"$symbols" \
    || { echo "libten_vad_jni.so does not export $sym" >&2; exit 1; }
done
ls -l "$OUT/libten_vad.so" "$OUT/libten_vad_jni.so"
