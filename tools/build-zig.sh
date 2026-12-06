#!/usr/bin/env bash
# คอมไพล์คอร์ประมวลผลพิกเซล (Zig) เป็น shared library สำหรับ Android
# ใช้: ZIG=/path/to/zig bash tools/build-zig.sh [abi...]
# ค่าเริ่มต้น: arm64-v8a (abiFilters ใน app/build.gradle.kts)
set -euo pipefail
cd "$(dirname "$0")/.."

ZIG="${ZIG:-zig}"
SRC=core/src/main/zig
OUT=core/src/main/jniLibs

target_of() {
  case "$1" in
    arm64-v8a)   echo aarch64-linux-android ;;
    armeabi-v7a) echo armv7a-linux-androideabi ;;
    x86_64)      echo x86_64-linux-android ;;
    *) echo "" ;;
  esac
}

build() {
  local abi="$1" target="$2"
  mkdir -p "$OUT/$abi"
  echo "== libzcore.so  $abi  ($target)"
  # -nostdlib: คอร์ไม่พึ่ง libc เลย จึงไม่ต้องใช้ Android NDK
  "$ZIG" build-lib "$SRC/zcore.zig" "$SRC/jni_zcore.c" \
    -I "$SRC/jni" \
    -target "$target" \
    -dynamic -fPIC -O ReleaseFast \
    -femit-bin="$OUT/$abi/libzcore.so"
}

ABIS=("$@")
[ ${#ABIS[@]} -eq 0 ] && ABIS=(arm64-v8a)

for abi in "${ABIS[@]}"; do
  t="$(target_of "$abi")"
  if [ -z "$t" ]; then echo "ไม่รู้จัก ABI: $abi"; exit 1; fi
  build "$abi" "$t"
  file "$OUT/$abi/libzcore.so" 2>/dev/null || true
done
echo "เสร็จ: $OUT"
