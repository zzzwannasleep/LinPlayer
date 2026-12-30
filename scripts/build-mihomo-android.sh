#!/usr/bin/env bash
# 交叉编译独立 Mihomo 可执行子进程给 Android TV（每个 ABI 一份 libmihomo.so）。
#
#   bash scripts/build-mihomo-android.sh [abi ...]    # 默认 armeabi-v7a（TV 主 ABI）
#
# 产物: apps/android/tv/src/main/jniLibs/<abi>/libmihomo.so
# ★ 只打进 :tv 模块，绝不放进 :shared —— 手机端 APK 零体积负担。
# ★ 命名为 libmihomo.so 且 :tv 启用 useLegacyPackaging=true，安装时由系统自动解压至
#   applicationInfo.nativeLibraryDir 并赋予可执行权限，绕过 Android 10+ W^X 限制。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck source=/dev/null
source "$ROOT/scripts/env.sh"

MIN_API="${LP_ANDROID_MIN_API:-24}"
ABIS=("$@")
[ ${#ABIS[@]} -eq 0 ] && ABIS=(armeabi-v7a)

# ---- 找 NDK（与 build-core-android.sh 同口径）--------------------------------
find_ndk() {
  for v in "${ANDROID_NDK_HOME:-}" "${ANDROID_NDK_ROOT:-}" "${ANDROID_NDK:-}"; do
    if [ -n "$v" ] && [ -d "$v" ]; then echo "$v"; return; fi
  done
  local sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-${LOCALAPPDATA:-}/Android/Sdk}}"
  local pref="${LP_ANDROID_NDK:-28.2.13676358}"
  if [ -d "$sdk/ndk/$pref" ]; then echo "$sdk/ndk/$pref"; return; fi
  local v
  v="$(ls -1 "$sdk/ndk" 2>/dev/null | sort -V | tail -1)"
  [ -n "$v" ] && echo "$sdk/ndk/$v"
}
NDK="$(find_ndk)"
[ -n "$NDK" ] && [ -d "$NDK" ] || { echo "!! 找不到 Android NDK。设 ANDROID_NDK_HOME"; exit 1; }

case "$(uname -s)" in
  Linux*)  HOST_TAG=linux-x86_64 ;;
  Darwin*) HOST_TAG=darwin-x86_64 ;;
  *)       HOST_TAG=windows-x86_64 ;;
esac
TOOLBIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin"
[ -d "$TOOLBIN" ] || { echo "!! NDK 里没有 $TOOLBIN"; exit 1; }
echo "NDK: $NDK (API $MIN_API, mihomo-bin)"

for abi in "${ABIS[@]}"; do
  case "$abi" in
    arm64-v8a)
      GOARCH=arm64
      TRIPLE=aarch64-linux-android
      EXPECT_MACHINE="AArch64"
      NEED_CGO=0
      ;;
    armeabi-v7a)
      GOARCH=arm
      TRIPLE=armv7a-linux-androideabi
      EXPECT_MACHINE="ARM"
      # Go 的 android/arm 强制外部链接（android/arm requires external (cgo) linking），
      # 必须启用 CGO_ENABLED=1 并交给 NDK clang 链接为标准 Android PIE (ET_DYN)。
      NEED_CGO=1
      ;;
    x86_64)
      GOARCH=amd64
      TRIPLE=x86_64-linux-android
      EXPECT_MACHINE="X86-64"
      NEED_CGO=1
      ;;
    x86)
      GOARCH=386
      TRIPLE=i686-linux-android
      EXPECT_MACHINE="80386"
      NEED_CGO=1
      ;;
    *)
      echo "!! 不认识的 ABI: $abi"
      exit 1
      ;;
  esac

  MIHOMO_JNILIBS_ROOT="${LP_ANDROID_MIHOMO_JNILIBS_ROOT:-$ROOT/apps/android/tv/src/main/jniLibs}"
  OUT="$MIHOMO_JNILIBS_ROOT/$abi"
  mkdir -p "$OUT"
  TARGET="$OUT/libmihomo.so"

  echo "== 编 TV 独立 Mihomo 子进程 $abi ($GOARCH, cgo=$NEED_CGO) =="
  (
    cd "$ROOT/core"
    export GOOS=android GOARCH="$GOARCH"
    if [ "$abi" = "armeabi-v7a" ]; then
      export GOARM=7
    else
      unset GOARM || true
    fi
    if [ "$NEED_CGO" = "1" ]; then
      export CGO_ENABLED=1
      export CC="$TOOLBIN/$TRIPLE$MIN_API-clang"
      export CXX="$TOOLBIN/$TRIPLE$MIN_API-clang++"
      unset CGO_CFLAGS CGO_LDFLAGS || true
    else
      export CGO_ENABLED=0
      unset CC CXX CGO_CFLAGS CGO_LDFLAGS || true
    fi
    # 注意：编译 mihomo-bin 不加 no_mihomo tag，复用 core/mihomo 内嵌 geoip.metadb 与完整内核
    go build -trimpath -ldflags "-s -w" -o "$TARGET" ./cmd/mihomo-bin
  )

  if [ "$NEED_CGO" = "1" ]; then
    "$TOOLBIN/llvm-strip" --strip-unneeded "$TARGET"
  fi

  # 校验 ELF Machine 架构正确
  header="$("$TOOLBIN/llvm-readelf" -h "$TARGET")"
  machine_line="$(grep -E '^\s+Machine:' <<< "$header" || true)"
  echo "$machine_line"
  if ! grep -qi "$EXPECT_MACHINE" <<< "$machine_line"; then
    echo "!! ELF Machine 不匹配 ($abi 期望 $EXPECT_MACHINE): $machine_line"
    exit 1
  fi

  bytes="$(stat -c %s "$TARGET")"
  mb="$(awk "BEGIN { printf \"%.2f\", $bytes / 1024 / 1024 }")"
  echo "  -> $TARGET ($bytes 字节 / ${mb} MB)"
done

echo "Mihomo 子进程构建完成。"
