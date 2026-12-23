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

MAX_LINES=40
if [ "$MODE" = "release" ]; then
  MAX_LINES=120
fi

PRE_TAGS=""
if [ "$MODE" = "release" ]; then
  PRE_TAGS=$(git tag --list 'v*-pre' --merged "$TARGET" --sort=version:refname 2>/dev/null | awk -v prev="$PREV" '
    {
      if (prev != "") {
        tags[++n] = $0
      } else {
        tags[++n] = $0
      }
    }
    END {
      for (i = 1; i <= n; i++) print tags[i]
    }' || true)
  if [ -n "$PREV" ] && [ -n "$PRE_TAGS" ]; then
    PRE_TAGS=$(printf '%s\n' "$PRE_TAGS" | while IFS= read -r t; do
      if git merge-base --is-ancestor "$PREV" "$t" 2>/dev/null && [ "$t" != "$PREV" ]; then
        echo "$t"
      fi
    done)
  fi
fi

# 区间内非合并提交数较少（≤ 8 条）时，自动展开结构化正文要点，避免大提交只剩一行标题。
COMMIT_COUNT=$(git rev-list --no-merges --count "$RANGE" 2>/dev/null || echo 0)
EXPAND_BODY=0
if [ "$COMMIT_COUNT" -gt 0 ] && [ "$COMMIT_COUNT" -le 8 ]; then
  EXPAND_BODY=1
fi
MAX_SUB=12

RAW=$(git log --no-merges --pretty=format:'<<<LP_COMMIT>>>%n%s%n<<<LP_BODY>>>%n%b%n<<<LP_END>>>' "$RANGE" 2>/dev/null || true)

GROUPED=$(printf '%s\n' "$RAW" | awk -v max_lines="$MAX_LINES" -v expand_body="$EXPAND_BODY" -v max_sub="$MAX_SUB" '
function trim(s) {
  sub(/^[ \t]+/, "", s)
  sub(/[ \t]+$/, "", s)
  return s
}

function is_trailer(line,    low) {
  low = tolower(line)
  return (low ~ /^(co-authored-by|signed-off-by|reviewed-by|acked-by|tested-by|reported-by|suggested-by|helped-by|change-id|cherry-picked-from|closes|fixes|resolves|refs|see-also|breaking-change|breaking change|link|bug|issue|pr)[ \t]*:/)
}

function classify(t) {
  if (t == "feat") return 1
  if (t == "fix") return 2
  if (t == "perf") return 3
  if (t == "refactor" || t == "style" || t == "ui") return 4
  return 5
}

function flush_commit(    s, type, scope, desc, rest, open_p, close_p, grp, entry, k, subline) {
  s = trim(subj)
  if (s == "") return

  type = ""
  scope = ""
  desc = s

  if (match(s, /^[A-Za-z][A-Za-z0-9_-]*(\([^)]+\))?!?:[ \t]*/)) {
    prefix = substr(s, 1, RLENGTH)
    desc = trim(substr(s, RLENGTH + 1))

    open_p = index(prefix, "(")
    if (open_p > 0) {
      type = tolower(substr(prefix, 1, open_p - 1))
      rest = substr(prefix, open_p + 1)
      close_p = index(rest, ")")
      if (close_p > 0) {
        scope = trim(substr(rest, 1, close_p - 1))
      }
    } else {
      type = prefix
      sub(/!?:[ \t]*$/, "", type)
      type = tolower(trim(type))
    }
  }

  if (desc == "") desc = s

  if (scope != "") {
    entry = "- **" scope "**：" desc
  } else {
    entry = "- " desc
  }

  if (seen_entry[entry]++) return

  grp = classify(type)
  g_count[grp]++
  g_items[grp, g_count[grp]] = entry

  if (expand_body == 1 && sub_n > 0) {
    for (k = 1; k <= sub_n; k++) {
      subline = sub_arr[k]
      g_count[grp]++
      g_items[grp, g_count[grp]] = subline
    }
  }
}

BEGIN {
  titles[1] = "### ✨ 新功能"
  titles[2] = "### 🐛 问题修复"
  titles[3] = "### ⚡ 性能优化"
  titles[4] = "### ♻️ 优化改进"
  titles[5] = "### 🔧 其他变更"
  state = 0
}

{
  sub(/\r$/, "")
  if ($0 == "<<<LP_COMMIT>>>") {
    state = 1
    subj = ""
    sub_n = 0
    delete seen_sub
    delete sub_arr
    next
  }
  if ($0 == "<<<LP_BODY>>>") {
    state = 2
    next
  }
  if ($0 == "<<<LP_END>>>") {
    if (state != 0) flush_commit()
    state = 0
    next
  }

  if (state == 1) {
    if (subj == "" && trim($0) != "") {
      subj = $0
    }
  } else if (state == 2 && expand_body == 1 && sub_n < max_sub) {
    t = trim($0)
    if (t == "" || t ~ /^#/ || t ~ /^---+$/ || is_trailer(t)) next

    item = ""
    if (t ~ /^[0-9]+[.)][ \t]+/) {
      sub(/^[0-9]+[.)][ \t]+/, "", t)
      t = trim(t)
      if (t != "") {
        if (index(t, "**") == 0) item = "  - **" t "**"
        else item = "  - " t
      }
    } else if (t ~ /^[0-9]+、[ \t]*/) {
      sub(/^[0-9]+、[ \t]*/, "", t)
      t = trim(t)
      if (t != "") {
        if (index(t, "**") == 0) item = "  - **" t "**"
        else item = "  - " t
      }
    } else if (t ~ /^([-*•])[ \t]+/) {
      sub(/^([-*•])[ \t]+/, "", t)
      t = trim(t)
      if (t != "") item = "  - " t
    }

    if (item != "" && !seen_sub[item]++) {
      sub_n++
      sub_arr[sub_n] = item
    }
  }
}

END {
  total = 0
  printed_any = 0
  for (g = 1; g <= 5; g++) {
    if (g_count[g] == 0 || total >= max_lines) continue
    if (printed_any) print ""
    print titles[g]
    printed_any = 1
    for (i = 1; i <= g_count[g] && total < max_lines; i++) {
      print g_items[g, i]
      total++
    }
  }
}
')

{
  echo "## 更新内容"
  echo
  if [ "$MODE" = "release" ] && [ -n "$PRE_TAGS" ]; then
    PRE_COUNT=$(printf '%s\n' "$PRE_TAGS" | grep -c .)
    PRE_FIRST=$(printf '%s\n' "$PRE_TAGS" | head -n 1)
    PRE_LAST=$(printf '%s\n' "$PRE_TAGS" | tail -n 1)
    if [ "$PRE_COUNT" -eq 1 ]; then
      echo "> 汇总预发布版本：\`$PRE_FIRST\`${PREV:+（自上一正式版 \`$PREV\` 起）}"
    else
      echo "> 汇总 \`$PRE_FIRST\` ～ \`$PRE_LAST\` 共 $PRE_COUNT 个预发布版本的更新${PREV:+（自上一正式版 \`$PREV\` 起）}"
    fi
    echo
  fi
  if [ -z "$GROUPED" ]; then
    echo "- 这一版没有新的代码改动（仅重新打包）。"
  else
    printf '%s\n' "$GROUPED"
  fi
} > "$OUT"

echo "已生成 $OUT ($MODE, range=$RANGE, commits=$COMMIT_COUNT, expand=$EXPAND_BODY):"
cat "$OUT"
