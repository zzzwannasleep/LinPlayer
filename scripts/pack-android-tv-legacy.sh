#!/usr/bin/env bash
# Android TV Legacy (Android 5.0–7.x, minSdk 21) 出包与验签。
#
#   bash scripts/pack-android-tv-legacy.sh [abi ...]   # 默认 armeabi-v7a
#
# 产物: build/android-tv-legacy/app-tv-legacy-<abi>-release.apk
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
source scripts/sentry-dsn.sh
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-${LOCALAPPDATA:-}/Android/Sdk}}"
OUT="$ROOT/build/android-tv-legacy"
JNILIBS_ROOT="$ROOT/apps/android-tv-legacy/app/src/main/jniLibs"

ABIS=("$@")
[ ${#ABIS[@]} -eq 0 ] && ABIS=(armeabi-v7a)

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

echo "== 1. native (API 21) =="
bash scripts/fetch-libmpv-android.sh "${ABIS[@]}" || { bad "libmpv 拉不到"; exit 1; }
LP_VERSION="$LP_VER" \
LP_ANDROID_MIN_API=21 \
LP_NO_MIHOMO=1 \
LP_ANDROID_JNILIBS_ROOT="$JNILIBS_ROOT" \
bash scripts/build-core-android.sh "${ABIS[@]}" || { bad "API 21 核心层编不出来"; exit 1; }

LP_ANDROID_MIN_API=21 \
LP_ANDROID_MIHOMO_JNILIBS_ROOT="$JNILIBS_ROOT" \
bash scripts/build-mihomo-android.sh "${ABIS[@]}" || { bad "API 21 Mihomo 子进程编不出来"; exit 1; }
ok "liblpcore.so + libmihomo.so + libmpv.so (API 21) × ${#ABIS[@]}"

echo "== 2. :app:assembleRelease (apps/android-tv-legacy) =="
abis_csv="$(IFS=,; echo "${ABIS[*]}")"
GRADLE_ARGS=(
  --no-daemon
  ":app:assembleRelease"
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
( cd apps/android-tv-legacy && ANDROID_HOME="$SDK" ./gradlew "${GRADLE_ARGS[@]}" ) \
  || { bad "tv-legacy :app:assembleRelease 失败"; exit 1; }

APKSIGNER="$(find_build_tool apksigner || true)"
AAPT2="$(find_build_tool aapt2 || true)"

mkdir -p "$OUT"
found=0
for abi in "${ABIS[@]}"; do
  apk="apps/android-tv-legacy/app/build/outputs/apk/release/app-$abi-release.apk"
  [ -f "$apk" ] || { bad "没出 $abi 的包: $apk"; continue; }
  found=1
  base="app-tv-legacy-$abi-release.apk"
  cp -f "$apk" "$OUT/$base"

  echo "== 3. 验签与元数据校验 $base =="
  case "$base" in
    *unsigned*) bad "$base 是未签名包 —— release 变体没挂 signingConfig"; continue ;;
  esac

  if unzip -l "$OUT/$base" | grep -qE 'META-INF/.*\.(RSA|EC|DSA)$'; then
    ok "v1 证书在"
  else
    bad "$base 里没有 META-INF 证书"
  fi

  if grep -aqs "APK Sig Block 42" "$OUT/$base"; then
    ok "APK Sig Block 42 在"
  else
    bad "$base 里没有 APK Sig Block 42 (v2/v3 签名缺失)"
  fi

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

  if [ -z "$AAPT2" ]; then
    bad "找不到 aapt2 ($SDK/build-tools/*/aapt2)，无法校验元数据"
  else
    badging="$("$AAPT2" dump badging "$OUT/$base" 2>&1 || true)"
    pkg_line="$(grep -m1 '^package:' <<< "$badging" || true)"
    sdk_line="$(grep -m1 -E '^(minSdkVersion|sdkVersion):' <<< "$badging" || true)"
    apk_ver_name="$(sed -n "s/.*versionName='\([^']*\)'.*/\1/p" <<< "$pkg_line")"
    apk_ver_code="$(sed -n "s/.*versionCode='\([^']*\)'.*/\1/p" <<< "$pkg_line")"
    apk_min_sdk="$(sed -n "s/.*'\([^']*\)'.*/\1/p" <<< "$sdk_line")"
    echo "  APK versionName=$apk_ver_name versionCode=$apk_ver_code minSdk=$apk_min_sdk"
    if [ "$apk_ver_name" != "$LP_VER" ]; then
      bad "APK versionName ($apk_ver_name) 与 LP_VERSION ($LP_VER) 不一致"
    else
      ok "versionName 一致 ($apk_ver_name / $apk_ver_code)"
    fi
    if [ -n "${LP_VERSION_CODE:-}" ] && [ "$apk_ver_code" != "$LP_VERSION_CODE" ]; then
      bad "APK versionCode ($apk_ver_code) 与 LP_VERSION_CODE ($LP_VERSION_CODE) 不一致"
    fi
    if [ "$apk_min_sdk" != "21" ]; then
      bad "APK minSdk ($apk_min_sdk) 不是 21"
    else
      ok "minSdk=21 校验通过"
    fi
  fi

  sz=$(( $(stat -c %s "$OUT/$base") / 1024 / 1024 ))
  echo "  体积 ${sz} MB"
  [ "$sz" -le 80 ] || bad "$base ${sz}MB 超预算"
done
[ "$found" = 1 ] || bad "release 目录里一个 APK 都没有"

printf '\n'
[ "$fail" = 0 ] && { echo "出包完成: $OUT"; ls -la "$OUT"; exit 0; }
echo "$fail 项没过。"
exit 1
