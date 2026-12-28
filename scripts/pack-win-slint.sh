#!/usr/bin/env bash
# 出新版 Rust + Slint Windows 绿色包。
#
# 「绿色」= 解压即用、数据全在 exe 同级 userdata/、无需 .NET 运行时。
# 产物: lpcore.dll + libmpv-2.dll + LinPlayer.exe
#
#   bash scripts/pack-win-slint.sh [输出目录]
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="${1:-$ROOT/build/pack-slint}"
APP="$ROOT/apps/windows-slint"
STAGE="$OUT/LinPlayer"

if [ -f "$ROOT/scripts/env.sh" ] && [ -d "$ROOT/.toolchain/go" ]; then
  source "$ROOT/scripts/env.sh"
fi
[ -f "$ROOT/scripts/sentry-dsn.sh" ] && source "$ROOT/scripts/sentry-dsn.sh" || true

BASE_VER="$(sed -n 's/^version = "\([^"]*\)"/\1/p' "$ROOT/apps/windows-slint/Cargo.toml" | head -n 1)"
export LP_VERSION="${LP_VERSION:-${BASE_VER:-2.0.0}-dev}"
echo "版本: $LP_VERSION"

rm -rf "$STAGE"
mkdir -p "$STAGE"

echo "== 1/3 编核心层 =="
# 统一复用 build-core.sh（包含 sealsecrets 编译期凭据注入 + VERSION 注入 + libmpv 拷贝），
# 杜绝走外部 Go 时漏注弹弹Play/反馈/CF 测速凭据的静默回归（#47）。
bash "$ROOT/scripts/build-core.sh" "$STAGE"
rm -f "$STAGE/lpcore.h"

echo "== 2/3 编 Rust + Slint 外壳(Release) =="
( cd "$APP" && cargo build --release )
cp -f "$APP/target/release/linplayer-win.exe" "$STAGE/LinPlayer.exe"

echo "== 3/3 打包 =="
rm -rf "$STAGE/userdata"
ZIP="$OUT/LinPlayer-Windows-Native-v$LP_VERSION.zip"
rm -f "$ZIP"
powershell -NoProfile -Command \
  "Compress-Archive -Path '$(cygpath -w "$STAGE")' -DestinationPath '$(cygpath -w "$ZIP")' -CompressionLevel Optimal"

echo
echo "产物: $ZIP  ($(du -m "$ZIP" | cut -f1) MB)"
echo "目录: $STAGE"

# 仅在本地开发环境且存在被 .gitignore 忽略的 dev-test-account.local 时,
# 在纯净分发 zip 打完之后才把测试账号写进本地运行目录 userdata/,确保 zip 永远零隐私。
DEV_CRED=""
if [ -f "$ROOT/scripts/.local/dev-test-account.local" ]; then
  DEV_CRED="$ROOT/scripts/.local/dev-test-account.local"
elif [ -f "$ROOT/dev-test-account.local" ]; then
  DEV_CRED="$ROOT/dev-test-account.local"
fi
if [ -z "${CI:-}" ] && [ -n "$DEV_CRED" ]; then
  echo "== 本地测试凭据注入(不进 zip、不进仓库) =="
  python "$ROOT/scripts/seed-dev-account.py" "$STAGE" "$DEV_CRED" || true
fi

ls -lh "$STAGE"
