#!/usr/bin/env bash
# Android 出包。
#
#   bash scripts/pack-android.sh [abi ...]      # 默认只有 arm64-v8a(x86_64 要显式传)
#   bash scripts/pack-android.sh tv             # TV 包 = armeabi-v7a【用户定 2026-09-14】
#
# ★ 32 位包一律叫 `app-tv-armeabi-v7a-release.apk`:应用内更新靠名字里的 `-tv-`
#   认 TV 包(core/system/update.go 的 assetKeywordSetsFor),改名前先改那儿。
#
# ☠ **「编译通过」不是交付。** 这个脚本的判据是「装得上的、已正式签名的 APK」,
#   而验签必须看**产物本身**:
#     · `META-INF/*.RSA|*.EC|*.DSA` —— v1 证书
#     · "APK Sig Block 42" 魔数 —— v2/v3 签名块
#     · `apksigner verify --print-certs` —— 硬拒绝 `CN=Android Debug`；
#       若设 `ANDROID_CERT_SHA256` 则严格校验 Signer #1 证书指纹
#     · `aapt2 dump badging` —— 校验并打印 `versionName` / `versionCode`
#   ★ 仅显式传 `LP_ALLOW_DEBUG_SIGNING=1` 时才允许本地调试签名。
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
# gradle 从环境变量读 SENTRY_DSN 编进 BuildConfig
source scripts/sentry-dsn.sh
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-${LOCALAPPDATA:-}/Android/Sdk}}"
OUT="$ROOT/build/android"
ABIS=()
IS_TV=0
for a in "$@"; do
  if [ "$a" = tv ]; then ABIS+=(armeabi-v7a); IS_TV=1; else ABIS+=("$a"); fi
done
# ★ 默认只编 arm64-v8a【用户定 2026-09-06】。x86_64 只有模拟器用得上,
#   32 位是 TV。要别的 ABI 就当参数传进来,映射表都还在。
[ ${#ABIS[@]} -eq 0 ] && ABIS=(arm64-v8a)
apk_name() { [ "$1" = armeabi-v7a ] && echo "app-tv-$1-release.apk" || echo "app-$1-release.apk"; }

BASE_VER="$(sed -n 's/^version = "\([^"]*\)"/\1/p' "$ROOT/apps/windows-slint/Cargo.toml" | head -n 1)"
LP_VER="${LP_VERSION:-${BASE_VER:-2.0.0}-dev}"
export LP_VERSION="$LP_VER"
echo "版本: $LP_VER${LP_VERSION_CODE:+ (versionCode=$LP_VERSION_CODE)}"

fail=0
bad() { fail=$((fail + 1)); echo "  ✗ $1"; }
ok()  { echo "  ✓ $1"; }

find_build_tool() {
  local name="$1"
  local latest=""
  if [ -d "$SDK/build-tools" ]; then
    latest="$(ls -1 "$SDK/build-tools" 2>/dev/null | sort -V | tail -n 1 || true)"
  fi
  if [ -n "$latest" ]; then
    for cand in \
      "$SDK/build-tools/$latest/$name" \
      "$SDK/build-tools/$latest/$name.bat" \
      "$SDK/build-tools/$latest/$name.exe"; do
      [ -f "$cand" ] && { echo "$cand"; return 0; }
    done
  fi
  command -v "$name" 2>/dev/null || return 1
}

echo "== 1. native =="
bash scripts/fetch-libmpv-android.sh "${ABIS[@]}" || { bad "libmpv 拉不到"; exit 1; }
# 手机端与 TV 端主库 liblpcore.so 统一通过 no_mihomo 剥离 Mihomo，立省 ~44MB；
# TV 端另行编译独立 Mihomo 可执行子进程 libmihomo.so（仅打进 :tv 模块）。
LP_VERSION="$LP_VER" LP_NO_MIHOMO=1 bash scripts/build-core-android.sh "${ABIS[@]}" || { bad "核心层编不出来"; exit 1; }
if [ "$IS_TV" = 1 ]; then
  bash scripts/build-mihomo-android.sh "${ABIS[@]}" || { bad "TV 独立 Mihomo 子进程编不出来"; exit 1; }
  ok "liblpcore.so + libmihomo.so + libmpv.so × ${#ABIS[@]}"
else
  ok "liblpcore.so + libmpv.so × ${#ABIS[@]}"
fi

MOD="mobile"
[ "$IS_TV" = 1 ] && MOD="tv"
echo "== 2. :$MOD:assembleRelease =="
abis_csv="$(IFS=,; echo "${ABIS[*]}")"
GRADLE_ARGS=(
  --no-daemon
  ":$MOD:assembleRelease"
  "-Plp.abis=$abis_csv"
  "-Plp.version=$LP_VER"
  -q
)
if [ -n "${LP_VERSION_CODE:-}" ]; then
  GRADLE_ARGS+=("-Plp.versionCode=$LP_VERSION_CODE")
fi
if [ "${LP_ALLOW_DEBUG_SIGNING:-0}" = "1" ]; then
  GRADLE_ARGS+=("-Plp.allowDebugSigning=true")
else
  GRADLE_ARGS+=("-Plp.requireReleaseSigning=true")
fi
( cd apps/android && ANDROID_HOME="$SDK" ./gradlew "${GRADLE_ARGS[@]}" ) \
  || { bad ":$MOD:assembleRelease 失败"; exit 1; }

APKSIGNER="$(find_build_tool apksigner || true)"
AAPT2="$(find_build_tool aapt2 || true)"

mkdir -p "$OUT"
found=0
# ★ 只认这次要出的 ABI:release 目录里可能还躺着上一次别的 ABI 的包,
#   按通配全拷就会把旧包当新包发出去;也不清空 $OUT —— 手机包和 TV 包是分两次出的
for abi in "${ABIS[@]}"; do
  apk="apps/android/$MOD/build/outputs/apk/release/$MOD-$abi-release.apk"
  [ -f "$apk" ] || { bad "没出 $abi 的包:$apk"; continue; }
  found=1
  base="$(apk_name "$abi")"
  cp -f "$apk" "$OUT/$base"

  echo "== 3. 验签与元数据校验 $base =="
  # ☠ 名字里带 unsigned = 没挂 signingConfig。这是硬闸门
  case "$base" in
    *unsigned*) bad "$base 是未签名包 —— release 变体没挂 signingConfig" ; continue ;;
  esac

  if unzip -l "$OUT/$base" | grep -qE 'META-INF/.*\.(RSA|EC|DSA)$'; then
    ok "v1 证书在"
  else
    bad "$base 里没有 META-INF 证书"
  fi

  # v2/v3 的签名块在 ZIP 的 Central Directory 之前,魔数是 "APK Sig Block 42"
  if grep -aqs "APK Sig Block 42" "$OUT/$base"; then
    ok "APK Sig Block 42 在"
  else
    bad "$base 里没有 APK Sig Block 42(v2/v3 签名缺失)"
  fi

  # apksigner 深度验签：硬拒绝 CN=Android Debug，并可选比对 ANDROID_CERT_SHA256
  if [ -z "$APKSIGNER" ]; then
    bad "找不到 apksigner ($SDK/build-tools/*/apksigner)，无法完成签名闸门校验"
  else
    if cert_out="$("$APKSIGNER" verify --print-certs "$OUT/$base" 2>&1)"; then
      ok "apksigner 校验通过"
      dn_line="$(grep -m1 -E 'Signer #1([[:space:]]+\([^)]*\))?[[:space:]]+certificate DN:' <<< "$cert_out" || grep -m1 -i 'certificate DN:' <<< "$cert_out" || true)"
      sha_line="$(grep -m1 -E 'Signer #1([[:space:]]+\([^)]*\))?[[:space:]]+certificate SHA-256 digest:' <<< "$cert_out" || grep -m1 -i 'certificate SHA-256 digest:' <<< "$cert_out" || true)"
      [ -n "$dn_line" ] && echo "  $dn_line"
      [ -n "$sha_line" ] && echo "  $sha_line"
      if [ "${LP_ALLOW_DEBUG_SIGNING:-0}" != "1" ] && grep -qi 'Android Debug' <<< "$cert_out"; then
        bad "$base 使用了 Android Debug 签名证书，严禁进入正式出包"
      fi
      if [ -n "${ANDROID_CERT_SHA256:-}" ]; then
        actual_sha="$(echo "$sha_line" | sed -E 's/^.*:[[:space:]]*//' | tr -d '[:space:]:' | tr '[:upper:]' '[:lower:]')"
        expect_sha="$(echo "$ANDROID_CERT_SHA256" | tr -d '[:space:]:' | tr '[:upper:]' '[:lower:]')"
        if [ -z "$actual_sha" ]; then
          bad "未能从 apksigner 输出提取 Signer #1 SHA-256 指纹"
          echo "$cert_out" | sed 's/^/    /'
        elif [ "$actual_sha" != "$expect_sha" ]; then
          bad "签名证书 SHA-256 不匹配！期望=$expect_sha 实际=$actual_sha"
        else
          ok "签名证书 SHA-256 指纹匹配"
        fi
      fi
    else
      bad "apksigner 验签失败: $base"
      echo "$cert_out" | sed 's/^/    /'
    fi
  fi

  # aapt2 校验并打印 versionName / versionCode
  if [ -z "$AAPT2" ]; then
    bad "找不到 aapt2 ($SDK/build-tools/*/aapt2)，无法校验 versionName/versionCode"
  else
    badging="$("$AAPT2" dump badging "$OUT/$base" 2>&1 || true)"
    pkg_line="$(grep -m1 '^package:' <<< "$badging" || true)"
    apk_ver_name="$(sed -n "s/.*versionName='\([^']*\)'.*/\1/p" <<< "$pkg_line")"
    apk_ver_code="$(sed -n "s/.*versionCode='\([^']*\)'.*/\1/p" <<< "$pkg_line")"
    echo "  APK versionName=$apk_ver_name versionCode=$apk_ver_code (期望 versionName=$LP_VER)"
    if [ -z "$apk_ver_name" ] || [ -z "$apk_ver_code" ]; then
      bad "无法从 $base 解析 versionName/versionCode"
    elif [ "$apk_ver_name" != "$LP_VER" ]; then
      bad "APK versionName ($apk_ver_name) 与 LP_VERSION ($LP_VER) 不一致"
    else
      ok "versionName 与 LP_VERSION 一致 ($apk_ver_name / $apk_ver_code)"
    fi
    if [ -n "${LP_VERSION_CODE:-}" ] && [ "$apk_ver_code" != "$LP_VERSION_CODE" ]; then
      bad "APK versionCode ($apk_ver_code) 与 LP_VERSION_CODE ($LP_VERSION_CODE) 不一致"
    fi
  fi

  # 全部 .so 已 strip 且 APK 启用 jniLibs 压缩（手机端不含 Mihomo 约 25-35MB，TV 端含 Mihomo 约 40-55MB）
  sz=$(( $(stat -c %s "$OUT/$base") / 1024 / 1024 ))
  echo "  体积 ${sz} MB"
  [ "$sz" -le 80 ] || bad "$base ${sz}MB 超预算(先看 .so 有没有 strip 或是否误关闭了压缩)"
done
[ "$found" = 1 ] || bad "release 目录里一个 APK 都没有"

printf '\n'
[ "$fail" = 0 ] && { echo "出包完成:$OUT"; ls -la "$OUT"; exit 0; }
echo "$fail 项没过。"
exit 1
