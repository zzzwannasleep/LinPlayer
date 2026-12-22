#!/usr/bin/env bash
# 编核心层 lpcore(C ABI 库)。
#
#   bash scripts/build-core.sh [输出目录]
#
# 前置:source scripts/env.sh(项目级工具链)。
# 产物:<输出目录>/lpcore.dll + lpcore.h(Windows)/ liblpcore.so(Linux)
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="${1:-$ROOT/build/core}"
mkdir -p "$OUT"
# ★ 转绝对路径:下面要 `cd "$ROOT/core"` 再往 $OUT 写,相对路径会在那儿再解一次 ——
#   产物静默落到 core/<你给的相对路径>/ 下,而**调用方看到的是「编译成功」**。
#   2026-08-31 真栽过:自检一直加载着一小时前的旧 lpcore.dll,查了半天以为是代码没生效。
OUT="$(cd "$OUT" && pwd)"

# shellcheck source=/dev/null
if [ -f "$ROOT/scripts/env.sh" ] && [ -d "$ROOT/.toolchain/go" ]; then
  source "$ROOT/scripts/env.sh"
fi

case "$(go env GOOS)" in
  windows) LIB="lpcore.dll" ;;
  darwin)  LIB="liblpcore.dylib" ;;
  *)       LIB="liblpcore.so" ;;
esac

# 编译期凭据(弹弹Play / 反馈代理 / 图标源 / CF 测速)。**只有密文进 ldflags** —— 明文会原样出现在
# 构建日志和进程命令行里。一个都没配时 SEAL 是空串,本地构建照常出得来,
# 对应功能会明说「此构建没有凭据」(honest,不是装作没数据)。
SEAL="$( cd "$ROOT/core" && go run ./cmd/sealsecrets )"
# ★★ 打印**注入了哪几个**(只打变量名,不打值)。
#   没这一行的时候,「弹幕搜不到」到底是 CI 漏配、sealsecrets 封错,
#   还是运行时解不开,**三者在日志里长得一模一样**(都是一片安静)。
#   这行把第一种当场排掉。值绝不能打 —— CI 日志是公开的。
echo "编译期凭据: $(sed -E 's/=[^ ]*//g; s/-X //g' <<< "$SEAL" | tr ' ' '\n' | sed 's/.*\.//' | paste -sd' ' -)"
if [ -n "$SEAL" ]; then
  echo "  已注入编译期凭据($(printf '%s' "$SEAL" | grep -o -- '-X' | wc -l) 项)"
fi

echo "== 编 $LIB =="
# 版本号注进核心层(system.Version,更新检查拿它和线上比)，默认取 apps/windows-slint/Cargo.toml。
BASE_VER="$(sed -n 's/^version = "\([^"]*\)"/\1/p' "$ROOT/apps/windows-slint/Cargo.toml" | head -n 1)"
LP_VER="${LP_VERSION:-${BASE_VER:-2.0.0}-dev}"
VER_FLAG="-X linplayer/core/system.Version=$LP_VER"
echo "  版本: $LP_VER"
BUILD_TAGS=()
if [ "${LP_WITH_MIHOMO:-0}" != "1" ]; then
  BUILD_TAGS=(-tags no_mihomo)
  echo "  (未编入 Mihomo 内核: -tags no_mihomo; 传 LP_WITH_MIHOMO=1 可启用)"
fi
( cd "$ROOT/core" && go build -buildmode=c-shared "${BUILD_TAGS[@]}" -ldflags "-s -w $SEAL $VER_FLAG" -o "$OUT/$LIB" ./ffi )

# libmpv 得在 DLL 搜索路径上。Windows 拷一份到产物旁边;
# Linux **不拷** —— 那边依赖系统安装的 libmpv(SPEC §15.4)。
if [ "$(go env GOOS)" = "windows" ]; then
  cp -f "$ROOT/third_party/libmpv/libmpv-2.dll" "$OUT/" 2>/dev/null || \
    echo "  !! 没找到 libmpv-2.dll,运行时会起不来"
fi

echo "产物:"
ls -la "$OUT"
