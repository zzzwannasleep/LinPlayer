#!/usr/bin/env bash
#
# 发版前本地预检脚本:门禁 → 出三端包 → 生成更新说明。
#
# ☠ **它不推**。推与发布是外发操作,由人通过 GitHub Actions 触发
#   (见 docs/plugin-system/RELEASE-RUNBOOK.md)。
#
#   bash scripts/release.sh            # 全跑一遍,最后停在「可以推了」
#   bash scripts/release.sh --no-pack  # 只跑门禁与说明(出包很慢,改文档时用)
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
source "$ROOT/scripts/env.sh" >/dev/null 2>&1 || true

VER="$(sed -n 's/^version = "\([^"]*\)"/\1/p' "$ROOT/apps/windows-slint/Cargo.toml" | head -n 1)"
VER="${VER:-2.0.0}"
PACK=1
[ "${1:-}" = "--no-pack" ] && PACK=""

step() { echo; echo "===== $* ====="; }
fail=0
run() { "$@" || fail=$((fail + 1)); }

echo "准备检查 v$VER"

step "1/5 红线"
run bash "$ROOT/scripts/check-secrets.sh"

step "2/5 核心层门禁"
run bash "$ROOT/scripts/check-core.sh"

step "3/5 绑定层门禁"
run bash "$ROOT/scripts/check-bindings.sh"

if [ -n "$PACK" ]; then
  step "4/5 出包(Windows 原生端 + Android Mobile + Android TV)"
  run bash "$ROOT/scripts/pack-win-slint.sh"
  run bash "$ROOT/scripts/pack-android.sh" arm64-v8a
  run bash "$ROOT/scripts/pack-android.sh" tv
else
  step "4/5 出包(--no-pack,跳过)"
fi

step "5/5 更新说明"
run bash "$ROOT/scripts/release-notes.sh" "$ROOT/build/notes-$VER.md"

echo
if [ $fail -ne 0 ]; then
  echo "有 $fail 关没过 —— **不要推**。"
  exit $fail
fi

echo "全过。产物:"
ls -1 "$ROOT/build/pack-slint"/*.zip "$ROOT/build/android"/*.apk 2>/dev/null | sed 's/^/  /' || true
echo "  $ROOT/build/notes-$VER.md"
echo
echo "接下来(人来做,见 docs/plugin-system/RELEASE-RUNBOOK.md):"
echo "  1. 推送 main 分支（或在 GitHub Actions 手动触发 Build workflow），自动构建三端包并发布 *-pre 预发布"
echo "  2. 验证预发布无误后，在 GitHub Actions 手动触发 Publish Release workflow，将对应 *-pre 晋升为正式版 (latest)"
echo
echo "☠ 这个脚本没有推任何东西。"
