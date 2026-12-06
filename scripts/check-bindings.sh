#!/usr/bin/env bash
# 绑定层门禁(TODO B2.4)。
#
#   bash scripts/check-bindings.sh
#
# 四关:
#   1. 产物是最新的        —— 改了 COMMANDS.md 忘了重跑生成器 = 绑定里少一条命令
#   2. C# 编得过
#   3. Kotlin 编得过
#   4. 四方比对            —— COMMANDS.md ↔ Go 注册表 ↔ C# ↔ Kotlin
#
# 第 4 关是这套东西存在的理由:命令名是**字符串**,拼错了编译器不管,
# 表现是「点了没反应」。266 × 3 = 798 次抄写机会,靠人眼是守不住的。
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck source=/dev/null
source "$ROOT/scripts/env.sh"

fail=0
step() { echo; echo "===== $* ====="; }

step "1. 产物是否最新"
# ★ 2026-09-04:Rust 栈删除后 COMMANDS.md 改为**手维护真源**。
#   原先它由 scripts/gen-commands.py 从 Tauri 注册表生成,而 Go 的 handler 是
#   `map[string]any -> any`,没有静态签名可抽 —— 生成器随数据源一起下线了。
#   「表和事实分家」现在由**第 4 关**守:它对 Go 注册表做双向比对
#   (COMMANDS.md 有而 Go 没注册 / Go 注册了而 COMMANDS.md 没有,两个方向都红)。
python "$ROOT/scripts/gen-bindings.py" --check || fail=$((fail + 1))

step "2. C# 编译"
( cd "$ROOT/bindings/csharp" && dotnet build -c Release --nologo 2>&1 | tail -4 ) || fail=$((fail + 1))

step "3. Kotlin 编译"
# bindings/kotlin 自带 wrapper。2026-09-04 之前借的是安卓工程那份,
# Rust 栈删除时一并失去 —— 独立 wrapper 是那次补上的。
GRADLEW="$ROOT/bindings/kotlin/gradlew"
if [ -x "$GRADLEW" ]; then
  if "$GRADLEW" -p "$ROOT/bindings/kotlin" compileKotlin -q; then
    echo "Kotlin 编译通过。"
  else
    echo "Kotlin 编译失败。"
    fail=$((fail + 1))
  fi
else
  # ★ 不静默跳过。「环境里没有就当过了」正是假绿的一类(夹具不真实)。
  echo "!! 找不到 $GRADLEW —— Kotlin 这一关**没验**,不要当它过了。"
  fail=$((fail + 1))
fi

step "4. 多方比对(COMMANDS.md ↔ Go 注册表 ↔ C# ↔ Kotlin ↔ Rust)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

python "$ROOT/scripts/dump-command-names.py" "$ROOT" "$TMP" || fail=$((fail + 1))

# Go 注册表:cgo 出来的可执行文件要找得到 libmpv,否则起不来(0xc0000135)。
#
# ★ LC_ALL=C 不能省:导出脚本按码点排,系统 sort 默认按语言环境排
#   (会忽略标点、还可能不分大小写)。两种顺序混用时 comm 会把**每一条**
#   都报成差异,看起来像「Go 里全是野命令」—— 第一版就是这么红的。
( cd "$ROOT/core" && PATH="$ROOT/third_party/libmpv:$PATH" go run ./cmd/listcommands ) \
  | LC_ALL=C sort > "$TMP/go.txt"

# ★★ 拿不到注册表就**直接红**,不许退回「当作一条都没注册」。
#   2026-09-04 真实踩到:libmpv 搬家后 cgo 链不上,listcommands 一条都没吐,
#   而下面的野命令判断拿**空集**去比 —— comm 得空、判定通过、门禁报「全部通过」。
#   编译失败被伪装成绿灯,比直接红危险得多(见 docs/lessons 「测试必须先红」)。
if [ ! -s "$TMP/go.txt" ]; then
  echo "  Go    :!! 注册表是空的 —— go run ./cmd/listcommands 没吐出任何命令。"
  echo "          多半是 cgo 链不到 libmpv(third_party/libmpv 里要有 mpv.lib)。"
  echo "          **不当它通过** —— 空集会让下面的野命令判断恒真。"
  fail=$((fail + 1))
fi

cmp_sets() { # $1=名字 $2=实际 $3=期望
  if diff -u "$3" "$2" > "$TMP/d" 2>&1; then
    echo "  $1:与 COMMANDS.md 完全一致($(grep -c . "$2") 条)"
  else
    echo "  $1:与 COMMANDS.md 对不上 ——"
    sed -n '4,24p' "$TMP/d" | sed 's/^/    /'
    fail=$((fail + 1))
  fi
}
cmp_sets "C#    " "$TMP/cs.txt" "$TMP/md.txt"
cmp_sets "Kotlin" "$TMP/kt.txt" "$TMP/md.txt"
cmp_sets "Rust  " "$TMP/rs.txt" "$TMP/md.txt"

# ★ 两个方向都要红(2026-09-21 起;迁移完成之前只查了一个方向):
#   · Go 里有而 COMMANDS.md 没有 = **野命令**,三端绑定里根本调不到它;
#   · COMMANDS.md 有而 Go 没注册 = **空头承诺**,绑定层照样会生成方法,
#     壳调下去在运行时才报「没有这条命令」。这一头以前是放行的
#     (理由是「Go 侧只移植了一部分」),而 Rust 栈 2026-09-04 就删干净了 ——
#     这条豁免一直留着,于是我刚加的 5 条只写进文档没注册,门禁全绿。
# ★ debug.* 不进契约,是**设计如此**:那是探针 / 自检用的命令(SPEC §5 的 debug 组),
#   由 LP_DEBUG_CMDS 门控,三端绑定里不该出现它们。所以比对前先摘掉。
#   反过来说:凡是产品要用的命令,名字里就不许带 debug —— 一旦带了,
#   它会**静默地**从三端绑定里消失,而这个门禁还是绿的。
ORPHAN="$(LC_ALL=C comm -23 "$TMP/go.txt" "$TMP/md.txt" | grep -v "^debug\.")"
MISSING="$(LC_ALL=C comm -13 "$TMP/go.txt" "$TMP/md.txt")"
if [ -n "$ORPHAN" ]; then
  echo "  Go 注册表里有 COMMANDS.md 没有的命令(三端绑定调不到它):"
  echo "$ORPHAN" | sed 's/^/    /'
  fail=$((fail + 1))
fi
if [ -n "$MISSING" ]; then
  echo "  COMMANDS.md 里有而 Go 没注册的命令(绑定生成了、壳调下去才报没有这条命令):"
  echo "$MISSING" | sed 's/^/    /'
  fail=$((fail + 1))
fi
if [ -z "$ORPHAN" ] && [ -z "$MISSING" ]; then
  echo "  Go    :$(grep -c . "$TMP/go.txt") / $(grep -c . "$TMP/md.txt") 条已注册,两个方向都对得上"
fi

echo
if [ $fail -eq 0 ]; then echo "绑定层门禁:全部通过。"; else echo "绑定层门禁:$fail 关不通过。"; fi
exit $fail
