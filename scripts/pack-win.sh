#!/usr/bin/env bash
# 出 Windows 绿色包。
#
# 「绿色」= 解压即用、**数据全在 exe 同级 userdata/**、卸载 = 删目录(SPEC §10.1)。
# 所以:
#   · self-contained 发布 —— 用户机器上不装 .NET
#   · 不写注册表、不写用户目录
#   · lpcore.dll / libmpv-2.dll 与 exe 同级
#
#   bash scripts/pack-win.sh [输出目录]
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="${1:-$ROOT/build/pack}"
APP="$ROOT/apps/windows/LinPlayer.Desktop"
STAGE="$OUT/LinPlayer"

source "$ROOT/scripts/env.sh"
source "$ROOT/scripts/sentry-dsn.sh"

BASE_VER="$(sed -n 's/^version = "\([^"]*\)"/\1/p' "$ROOT/apps/windows-slint/Cargo.toml" | head -n 1)"
export LP_VERSION="${LP_VERSION:-${BASE_VER:-2.0.0}-dev}"
echo "版本: $LP_VERSION"

rm -rf "$STAGE"
mkdir -p "$STAGE"

echo "== 1/3 编核心层 =="
bash "$ROOT/scripts/build-core.sh" "$STAGE" >/dev/null
# ★ lpcore.h 是给宿主开发用的,不进发行包
rm -f "$STAGE/lpcore.h"

echo "== 2/3 发布外壳(self-contained)=="
dotnet publish "$APP" -c Release -r win-x64 --self-contained true \
  -p:PublishSingleFile=false -p:DebugType=embedded -p:Version="$LP_VERSION" \
  -o "$STAGE" --nologo -v q >/dev/null
# 注了 DSN 却没进程序集 = 发行包静默不上报(csproj 那条 AssemblyMetadata 读的是环境变量)
if [ -n "$SENTRY_DSN" ] && ! grep -qF "$SENTRY_DSN" "$STAGE/LinPlayer.dll"; then
  echo "SENTRY_DSN 没编进 LinPlayer.dll"; exit 1
fi
# ☠ 不传 -p:Version 的话壳自报 csproj 里的 1.1.0-dev,核心层又拿它顶掉 ldflags 注的版本 ——
#   更新检查把每个装着的包都当成 build0,「更新完再开还提示更新」。版本错了不报错,所以这里断言
GOT="$("$STAGE/LinPlayer.exe" version | tr -d '\r')"
case "$GOT" in
  "$LP_VERSION"|"$LP_VERSION+"*) echo "  壳版本 $GOT ✓" ;;
  *) echo "壳自报版本是 $GOT,该是 $LP_VERSION —— -p:Version 没注进去"; exit 1 ;;
esac

echo "== 3/3 打包 =="
# ★ 发行包里**不许**有 userdata/:带上去等于把自检账号发给用户
rm -rf "$STAGE/userdata"
# ★ 名字是**发布契约**的一部分:publish.yml 按这个名字从预发布里捞资产,
#   release 说明里也是照这个名字写给用户的。改名要三处一起改。
ZIP="$OUT/LinPlayer-Windows-v$LP_VERSION.zip"
rm -f "$ZIP"
powershell -NoProfile -Command \
  "Compress-Archive -Path '$(cygpath -w "$STAGE")' -DestinationPath '$(cygpath -w "$ZIP")' -CompressionLevel Optimal"

echo
echo "产物:$ZIP  ($(du -m "$ZIP" | cut -f1) MB)"
echo "目录:$STAGE"
ls "$STAGE" | grep -E '\.(exe|dll)$' | head
