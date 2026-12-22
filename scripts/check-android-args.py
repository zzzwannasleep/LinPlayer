#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""门禁:安卓 UI 发出去的命令参数名,核心层必须真的读。

    python scripts/check-android-args.py

## 为什么要有它

命令名有 `check-bindings.sh` 的四方比对守着,**参数名没有任何东西守**。
而参数名同样是字符串:传 `view_id` 而核心层读的是 `parent_id`,
两边都不报错 —— 表现是「筛选设了没反应」「最新那条轨拉的是全库」
「退出播放进度不落地」。本仓库为这一类烧过好几个月
(正则筛选从上线起一次都没生效)。

实测抓到的一批(2026-09-06 首次运行):
    emby.listLatest      传 view_id,核心层读 parent_id
    emby.setFavorite     传 favorite,核心层读 fav
    emby.reportProgress  传 position_secs,核心层读 pos
    emby.rankingFetch    传 category,核心层读 category_id
    account.setActiveLine 传 url,核心层读 index

## 怎么判

- Go 侧:`bus.Register("x.y", ...)` / `list("x.y", ...)` 的函数体里
  出现过的 `a["k"]` / `str(a,"k")` / `xxxArg(a,"k")` 就算「读过 k」。
- Kotlin 侧:`call("x.y", args("k" to …, …))` 里的每个 k。
- UI 传了而 Go 从没读过 → 红。

**反过来不查**(Go 读了而 UI 没传):可选参数本来就可以不传。
"""
import io
import os
import re
import sys

# Windows 的控制台默认是 GBK,`✗` 和中文一起会 UnicodeEncodeError ——
# 门禁自己崩掉比不报警更坏(看起来像「跑过了」)。
if hasattr(sys.stdout, 'reconfigure'):
    sys.stdout.reconfigure(encoding='utf-8', errors='replace')

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CORE = os.path.join(ROOT, 'core')
UI_DIRS = [
    os.path.join(ROOT, 'apps', 'android', mod, 'src', 'main', 'kotlin')
    for mod in ('shared', 'mobile', 'tv')
]

# 会话四件套由 AppState.call 统一注入,核心层在 sessionFrom 这个助手里读,
# 抓不到 —— 白名单放行。
SESSION = {'server', 'token', 'user_id', 'device_id'}

# 「读了一个参数」的各种写法。**漏一种就是一个假红**,而假红比没有门禁更坏
# —— 它会训练人无视这个门禁。
READ_PATTERNS = [
    re.compile(r'a(?:rgs)?\["([a-z_0-9]+)"\]'),
    # str / num / sub / strList / strPtr / intArg / int64Arg / boolArg …
    re.compile(r'\b\w+\(\s*a(?:rgs)?\s*,\s*"([a-z_0-9]+)"'),
    # 嵌套一层的:intArg(sub(a,"settings"), "threads", …)
    re.compile(r'\b\w+\(\s*s\s*,\s*"([a-z_0-9]+)"'),
    # `s := settingsOf(a)` 之后直接下标取:s["skip_intro"](player.setPlaybackPrefs 就是这么读的)
    re.compile(r'\bs\["([a-z_0-9]+)"\]'),
]


def go_commands():
    """command -> 它读过的参数名集合。"""
    out = {}
    # reg(...) 是 core/plugin 包装过的注册(把插件错误映射成 bus 错误),读参数的写法一样
    reg = re.compile(r'(?:bus\.Register|list|reg)\("([a-z]+\.[A-Za-z]+)",\s*(\w+)?')
    for base, _, files in os.walk(CORE):
        for f in files:
            if not f.endswith('.go'):
                continue
            src = io.open(os.path.join(base, f), encoding='utf-8', errors='ignore').read()
            marks = [(m.start(), m.end(), m.group(1), m.group(2))
                     for m in reg.finditer(src)]
            for i, (_, end, name, handler) in enumerate(marks):
                stop = marks[i + 1][0] if i + 1 < len(marks) else len(src)
                body = src[end:stop]
                # `bus.Register("x", cmdFoo)` —— 处理函数在别处,跟过去一起读
                if handler and handler != 'func':
                    # handler 可能写在同包另一个文件里(datasource 的 cmdXxx 分散在 forms.go / verbs.go)
                    for hsrc in [src] + pkg_sources(base):
                        fm = re.search(r'\nfunc ' + re.escape(handler) + r'\(', hsrc)
                        if fm:
                            nxt = hsrc.find('\nfunc ', fm.end())
                            body += hsrc[fm.end(): nxt if nxt > 0 else len(hsrc)]
                            break
                # `x := helper(a)` / `return h().foo(ctx, a)` —— 参数在同包的另一个函数
                # 或**方法**里读。方法这一种 2026-09-21 之前是盲区:plugin.backRequest 的
                # 注册体只有一句转发,判成「一个参数都没读」,壳传的 plugin 就被报成假红。
                for h in set(re.findall(r'\b(\w+)\(\s*(?:ctx\s*,\s*)?a\s*\)', body)):
                    for hsrc in pkg_sources(base):
                        hm = re.search(r'\nfunc (?:\([^)]*\) )?' + re.escape(h) +
                                       r'\((?:[^)]*?,\s*)?a\s+map\[string\]any', hsrc)
                        if hm:
                            nxt = hsrc.find('\nfunc ', hm.end())
                            body += hsrc[hm.end(): nxt if nxt > 0 else len(hsrc)]
                keys = set()
                for p in READ_PATTERNS:
                    keys |= set(p.findall(body))
                # `list(...)` 注册的 emby 命令一律先过 sessionFrom,它认 server_id(跨服查条目靠它)
                if src[marks[i][0]:marks[i][0] + 5] == 'list(':
                    keys.add('server_id')
                out.setdefault(name, set()).update(keys)
    return out


_PKG = {}


def pkg_sources(d):
    """同一个 Go 包目录里全部非测试源码。"""
    if d not in _PKG:
        _PKG[d] = [io.open(os.path.join(d, f), encoding='utf-8', errors='ignore').read()
                   for f in os.listdir(d) if f.endswith('.go') and not f.endswith('_test.go')]
    return _PKG[d]



CALL = re.compile(
    r'\b(?:call|block|callJson)\(\s*"([a-z]+\.[A-Za-z]+)"\s*,\s*args\((.*?)\)\s*\)',
    re.S)
# ☠ 连**驼峰**一起收。只认蛇形的话 `"autoCheck" to v` 整条从视野里消失,
# 闸门一声不吁 —— 而核心层清一色蛇形,驼峰正是这条边界上最容易写出来的错。
PAIR = re.compile(r'"([A-Za-z_0-9]+)"\s+to\b')

# `args(*a.toList().toTypedArray())` —— 参数名在**上面**那个 buildMap 里。
#
# ☠ 这个写法 2026-09-10 之前是本闸门的盲区,而三处里两处是真错的:
#   emby.listItemsPage 传 view_id/offset/limit(核心层读 parent_id + 嵌套 query)、
#   emby.search 传 view_id(核心层读 parent_id)。「点进媒体库出来的不是这个库」
#   和「库内搜索搜的是全站」这两条症状,都是从这个盲区长出来的。
SPREAD = re.compile(
    r'\b(?:call|block|callJson)\(\s*"([a-z]+\.[A-Za-z]+)"\s*,\s*args\(\s*\*\s*(\w+)\s*\.', re.S)
PUT = re.compile(r'\bput\(\s*"([A-Za-z_0-9]+)"')


def build_map_keys(src, var, before):
    """`val <var> = buildMap { put("k", …) }` 里的那些 k。认不出来返回 None。"""
    last = None
    for hit in re.finditer(r'\bval\s+' + re.escape(var) + r'\s*=\s*buildMap\b', src[:before]):
        last = hit
    if last is None:
        return None
    i = src.find('{', last.end())
    if i < 0:
        return None
    depth, j = 0, i
    while j < len(src):
        if src[j] == '{':
            depth += 1
        elif src[j] == '}':
            depth -= 1
            if depth == 0:
                break
        j += 1
    return PUT.findall(src[i:j])


def ui_calls():
    """[(文件, 行号, command, [参数名…])]"""
    found = []
    for ui_dir in UI_DIRS:
        if not os.path.isdir(ui_dir):
            continue
        for base, _, files in os.walk(ui_dir):
            for f in sorted(files):
                if not f.endswith('.kt'):
                    continue
                path = os.path.join(base, f)
                src = io.open(path, encoding='utf-8').read()
                rel = os.path.relpath(path, ROOT)
                for m in CALL.finditer(src):
                    line = src.count('\n', 0, m.start()) + 1
                    found.append((rel, line, m.group(1), PAIR.findall(m.group(2))))
                for m in SPREAD.finditer(src):
                    keys = build_map_keys(src, m.group(2), m.start())
                    # 认不出来就别算 —— 假红会训练人无视这道闸门
                    if keys is None:
                        continue
                    line = src.count('\n', 0, m.start()) + 1
                    found.append((rel, line, m.group(1), keys))
    return found


def main():
    go = go_commands()
    calls = ui_calls()
    if not calls:
        print('没扫到任何 UI 调用 —— 正则失效了。'
              '一个谁都拦不住的闸门比没有闸门更坏,所以判失败。')
        return 1

    bad = 0
    for path, line, cmd, keys in calls:
        known = go.get(cmd)
        if known is None:
            print('  ✗ %s:%d  %s 这条命令核心层没注册' % (path, line, cmd))
            bad += 1
            continue
        for k in keys:
            if k in SESSION or k in known:
                continue
            print('  ✗ %s:%d  %s 传了 `%s`,核心层从不读它(它读的是:%s)'
                  % (path, line, cmd, k, ', '.join(sorted(known)) or '(无)'))
            bad += 1

    if bad:
        print('\n%d 处参数名对不上。这类错**两边都不报错**,只会静默不生效。' % bad)
        return 1
    print('✓ %d 处 UI 调用的参数名,核心层都真的读' % len(calls))
    return 0


if __name__ == '__main__':
    sys.exit(main())
