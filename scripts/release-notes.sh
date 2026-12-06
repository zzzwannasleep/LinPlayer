#!/usr/bin/env bash
#
# 从提交历史生成更新说明（供 Pre-release 与 Release 共用），输出到 OUT（默认 /tmp/notes.md）。
#
# 用法:
#   bash scripts/release-notes.sh [输出路径] [目标提交/tag]
#     Pre-release 模式（默认）：列出上一个任意 v* tag（含预发布）到目标提交之间的改动。
#
#   bash scripts/release-notes.sh --release [输出路径] [目标提交/tag]
#     Release 模式：列出上一个正式版 v* tag（排除 *-pre）到目标提交之间的改动。
#
# 本地预览:
#   bash scripts/release-notes.sh /tmp/notes.md
#   bash scripts/release-notes.sh --release /tmp/notes.md
set -euo pipefail

MODE="pre"
if [ "${1:-}" = "--release" ]; then
  MODE="release"
  shift
fi

OUT="${1:-/tmp/notes.md}"
TARGET="${2:-HEAD}"

# 找「上一个版本」的 tag：
#   - Pre-release：上一个任意 v* tag（从 TARGET~1 往回找，避开 TARGET 自己刚打上的 tag）
#   - Release：上一个正式版 v* tag（排除 *-pre，汇总整轮预览期间的全部真实改动）
PREV=""
if [ "$MODE" = "release" ]; then
  PREV=$(git tag --list 'v*' --merged "${TARGET}~1" --sort=-version:refname 2>/dev/null \
    | grep -Ev -- '-pre$' \
    | head -n 1 || true)
else
  PREV=$(git describe --tags --abbrev=0 --match 'v*' "${TARGET}~1" 2>/dev/null || true)
fi

RANGE="${PREV:+$PREV..}${TARGET}"

# 一行一条提交标题，跳过无信息的合并提交。
RAW=$(git log --no-merges --pretty=format:'%s' "$RANGE" 2>/dev/null || true)

# `类型(范围): 说明` -> `【范围】说明`；`类型: 说明` -> `说明`。
# 截断用 awk 不用 `head`（避免 `set -o pipefail` 下触发 SIGPIPE 141）。
MAX_LINES=40
if [ "$MODE" = "release" ]; then
  MAX_LINES=60
fi

LINES=$(printf '%s\n' "$RAW" \
  | sed -E 's/^[a-zA-Z]+\(([^)]+)\): */【\1】/; s/^[a-zA-Z]+: *//' \
  | grep -v '^[[:space:]]*$' \
  | awk -v max="$MAX_LINES" '!seen[$0]++ && ++n <= max')

{
  echo "## 更新内容"
  echo
  if [ -z "$LINES" ]; then
    echo "- 这一版没有新的代码改动（仅重新打包）。"
  else
    printf '%s\n' "$LINES" | sed 's/^/- /'
  fi
} > "$OUT"

echo "已生成 $OUT ($MODE, range=$RANGE):"
cat "$OUT"
