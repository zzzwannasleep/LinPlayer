#!/usr/bin/env python3
"""
将 GitHub Release 发布信息与分平台下载按钮推送到 Telegram 频道（附带 MIKUPARA 随机初音插画）。

环境变量:
  TG_BOT_TOKEN   Telegram Bot Token（未配置时跳过推送并正常退出）
  TG_CHANNEL_ID  目标频道 ID 或 @用户名（默认 @MikudesuChannels）
  RELEASE_TAG    Release tag（如 v2.0.0-build100）
  GITHUB_REPO    仓库名（如 owner/repo，默认读取 GITHUB_REPOSITORY）
  ASSETS_DIR     安装包所在目录（默认 /tmp/assets）
  NOTES_FILE     更新说明文件路径（默认 /tmp/notes.md）
  SKIP_MIKUPARA  设为 1 时跳过抓取 MIKUPARA 插画，仅发送纯文本消息

用法:
  python3 scripts/notify-telegram.py [--dry-run] [--chat-id ID] [--tag TAG]
                                     [--repo OWNER/REPO] [--notes-file PATH]
                                     [--assets-dir DIR]
"""

from __future__ import annotations

import argparse
import html
import json
import os
import re
import sys
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path

DEFAULT_CHANNEL_ID = "@MikudesuChannels"
MIKUPARA_BASE = "https://www.mikupara.com/"
MIKUPARA_API_URL = "https://api.mikupara.com/api/"
TELEGRAPH_API_BASE = "https://api.telegra.ph"
MAX_MESSAGE_LEN = 4096
MAX_CAPTION_LEN = 1024
USER_AGENT = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
    "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
)

_HTML_TAG_RE = re.compile(r"<[^>]+>")
_INLINE_MD_RE = re.compile(
    r"`([^`]+)`"
    r"|\[([^\]]+)\]\((https?://[^)\s]+)\)"
    r"|\*\*(.+?)\*\*"
)
_HEADING_RE = re.compile(r"^(#{1,6})\s+(.*)$")
_SUB_ITEM_RE = re.compile(r"^(?:  +|\t+)[-*•]\s+(.*)$")
_TOP_ITEM_RE = re.compile(r"^[-*•]\s+(.*)$")
_MOD_BOLD_RE = re.compile(r"^\*\*(.+?)\*\*\s*[:：]\s*(.*)$")
_MOD_BRACKET_RE = re.compile(r"^【([^】]+)】\s*(.*)$")
_NOTES_TITLE_RE = re.compile(r"^#{1,2}\s*更新内容\s*$")


def utf16_plain_len(html_text: str) -> int:
    """按 Telegram Bot API 规范计算剥离 HTML 标签并反转义后的 UTF-16 code units 长度。"""
    plain = html.unescape(_HTML_TAG_RE.sub("", html_text))
    return len(plain.encode("utf-16-le")) // 2


def format_apk_label(filename: str) -> str:
    """从 APK 文件名提取简洁的架构/变体标签。"""
    lower = filename.lower()
    for abi, short in (
        ("arm64-v8a", "arm64"),
        ("armeabi-v7a", "armv7"),
        ("x86_64", "x64"),
        ("universal", "universal"),
    ):
        if abi in lower:
            return short
    if re.search(r"(?:^|[-_])x86(?:[-_.]|$)", lower):
        return "x86"
    stem = filename[:-4] if lower.endswith(".apk") else filename
    stem = re.sub(r"^(?:LinPlayer|app)-(?:TV-|tv-|Mobile-|mobile-)?", "", stem)
    stem = re.sub(r"-v\d.*$", "", stem)
    stem = re.sub(r"-release$", "", stem)
    return stem or filename


def format_pc_label(filename: str) -> str:
    """从 PC 安装包文件名提取简洁按钮标签。"""
    lower = filename.lower()
    suffix = Path(filename).suffix
    if "windows-native" in lower:
        return f"💻 Windows 原生版 ({suffix})"
    if "windows" in lower:
        return f"💻 Windows 桌面版 ({suffix})"
    if "linux" in lower:
        return f"🐧 Linux ({suffix})"
    if "macos" in lower or "darwin" in lower:
        return f"🍎 macOS ({suffix})"
    return f"💻 {filename}"


def _chunk_buttons(
    buttons: list[dict[str, str]], size: int = 2
) -> list[list[dict[str, str]]]:
    return [buttons[i : i + size] for i in range(0, len(buttons), size)]


def build_reply_markup(
    assets_dir: Path,
    repo: str,
    tag: str,
    source_url: str | None = None,
    telegraph_url: str | None = None,
) -> dict[str, list[list[dict[str, str]]]]:
    """扫描产物目录并生成按平台排版的 Telegram Inline Keyboard。"""
    base_url = f"https://github.com/{repo}/releases/download/{urllib.parse.quote(tag)}"
    release_url = f"https://github.com/{repo}/releases/tag/{urllib.parse.quote(tag)}"

    android_mobile: list[dict[str, str]] = []
    android_tv: list[dict[str, str]] = []
    pc_files: list[dict[str, str]] = []

    if assets_dir.is_dir():
        for entry in sorted(assets_dir.iterdir(), key=lambda p: p.name.lower()):
            if not entry.is_file():
                continue
            name = entry.name
            lower = name.lower()
            url = f"{base_url}/{urllib.parse.quote(name)}"
            if lower.endswith(".apk"):
                label = format_apk_label(name)
                if "-tv-" in lower:
                    android_tv.append({"text": f"📺 Android TV ({label})", "url": url})
                else:
                    android_mobile.append(
                        {"text": f"📱 Android 手机 ({label})", "url": url}
                    )
            elif lower.endswith((".zip", ".exe", ".msi", ".msix", ".appimage", ".dmg")):
                pc_files.append({"text": format_pc_label(name), "url": url})

    rows: list[list[dict[str, str]]] = []
    rows.extend(_chunk_buttons(android_mobile, 2))
    rows.extend(_chunk_buttons(android_tv, 2))
    rows.extend(_chunk_buttons(pc_files, 2))

    if telegraph_url:
        rows.append([{"text": "📖 完整更新日志（Telegraph）", "url": telegraph_url}])

    bottom_row: list[dict[str, str]] = [{"text": "📋 GitHub Release", "url": release_url}]
    if source_url:
        bottom_row.append({"text": "🎨 插画来源", "url": source_url})
    rows.append(bottom_row)

    return {"inline_keyboard": rows}


def convert_inline_md(text: str) -> str:
    """将行内 Markdown（粗体、行内代码、链接）安全转换为 Telegram HTML。"""
    out: list[str] = []
    pos = 0
    for match in _INLINE_MD_RE.finditer(text):
        start, end = match.span()
        if start > pos:
            out.append(html.escape(text[pos:start]))
        code, link_text, link_url, bold = match.groups()
        if code is not None:
            out.append(f"<code>{html.escape(code)}</code>")
        elif link_text is not None and link_url is not None:
            out.append(
                f'<a href="{html.escape(link_url, quote=True)}">'
                f"{html.escape(link_text)}</a>"
            )
        elif bold is not None:
            out.append(f"<b>{html.escape(bold)}</b>")
        pos = end
    if pos < len(text):
        out.append(html.escape(text[pos:]))
    return "".join(out)


def parse_release_notes(notes_file: Path) -> list[tuple[str, str]]:
    """
    读取 release-notes.sh 生成的 Markdown 并转为 Telegram HTML 行列表。
    返回 (kind, html_line)，kind 为 'heading' / 'item' / 'sub' / 'blank' / 'text'。
    """
    if not notes_file.is_file():
        return []

    raw_lines = notes_file.read_text(encoding="utf-8", errors="replace").splitlines()
    entries: list[tuple[str, str]] = []
    for raw in raw_lines:
        line = raw.rstrip()
        stripped = line.strip()
        if not stripped:
            continue
        if _NOTES_TITLE_RE.match(stripped):
            continue

        heading_m = _HEADING_RE.match(stripped)
        if heading_m:
            title = heading_m.group(2).strip()
            if entries and entries[-1][0] != "blank":
                entries.append(("blank", ""))
            entries.append(("heading", f"<b>{convert_inline_md(title)}</b>"))
            continue

        sub_m = _SUB_ITEM_RE.match(line)
        if sub_m:
            content = sub_m.group(1).strip()
            entries.append(("sub", f"  · {convert_inline_md(content)}"))
            continue

        top_m = _TOP_ITEM_RE.match(stripped)
        if top_m:
            content = top_m.group(1).strip()
            mod_bold_m = _MOD_BOLD_RE.match(content)
            if mod_bold_m:
                mod, desc = mod_bold_m.group(1).strip(), mod_bold_m.group(2).strip()
                entries.append(
                    (
                        "item",
                        f"▸ <b>{html.escape(mod)}</b>｜{convert_inline_md(desc)}",
                    )
                )
                continue
            mod_bracket_m = _MOD_BRACKET_RE.match(content)
            if mod_bracket_m:
                mod, desc = (
                    mod_bracket_m.group(1).strip(),
                    mod_bracket_m.group(2).strip(),
                )
                entries.append(
                    (
                        "item",
                        f"▸ <b>{html.escape(mod)}</b>｜{convert_inline_md(desc)}",
                    )
                )
                continue
            entries.append(("item", f"▸ {convert_inline_md(content)}"))
            continue

        entries.append(("text", convert_inline_md(stripped)))

    while entries and entries[-1][0] == "blank":
        entries.pop()
    return entries


def fetch_mikupara_image() -> tuple[bytes, str, str | None] | None:
    """通过 api.mikupara.com/api/ 获取随机初音插画，返回 (图片字节, 文件名, Pixiv来源链接)。"""
    try:
        req = urllib.request.Request(
            MIKUPARA_API_URL,
            headers={"User-Agent": USER_AGENT, "Referer": MIKUPARA_BASE},
        )
        with urllib.request.urlopen(req, timeout=20) as resp:
            img_bytes = resp.read()
            final_url = resp.geturl()
        if not img_bytes:
            return None

        filename = (
            Path(urllib.parse.urlparse(final_url).path).name or "mikupara.webp"
        )
        stem = filename.rsplit(".", 1)[0] if "." in filename else filename
        pixiv_id = stem.split("_", 1)[0]
        source_url = (
            f"https://www.pixiv.net/artworks/{pixiv_id}"
            if pixiv_id.isdigit()
            else None
        )
        return img_bytes, filename, source_url
    except Exception as exc:
        print(f"获取 MIKUPARA 插画失败: {exc}", file=sys.stderr)
        return None


def _inline_md_to_telegraph_nodes(text: str) -> list[str | dict]:
    """将行内 Markdown（粗体、行内代码、链接）转为 Telegraph Node 列表。"""
    nodes: list[str | dict] = []
    pos = 0
    for match in _INLINE_MD_RE.finditer(text):
        start, end = match.span()
        if start > pos:
            nodes.append(text[pos:start])
        code, link_text, link_url, bold = match.groups()
        if code is not None:
            nodes.append({"tag": "code", "children": [code]})
        elif link_text is not None and link_url is not None:
            nodes.append(
                {
                    "tag": "a",
                    "attrs": {"href": link_url},
                    "children": [link_text],
                }
            )
        elif bold is not None:
            nodes.append({"tag": "b", "children": [bold]})
        pos = end
    if pos < len(text):
        nodes.append(text[pos:])
    return nodes or [""]


def build_telegraph_content(
    notes_file: Path, repo: str, tag: str
) -> list[dict]:
    """将完整更新日志 Markdown 转为 Telegraph DOM 节点列表（全量无损）。"""
    nodes: list[dict] = []
    release_url = f"https://github.com/{repo}/releases/tag/{urllib.parse.quote(tag)}"
    if not notes_file.is_file():
        return [{"tag": "p", "children": ["暂无更新说明。"]}]

    raw_lines = notes_file.read_text(encoding="utf-8", errors="replace").splitlines()
    current_ul: dict | None = None
    last_li: dict | None = None
    current_sub_ul: dict | None = None

    def flush_lists() -> None:
        nonlocal current_ul, last_li, current_sub_ul
        current_ul = None
        last_li = None
        current_sub_ul = None

    for raw in raw_lines:
        line = raw.rstrip()
        stripped = line.strip()
        if not stripped:
            continue
        if _NOTES_TITLE_RE.match(stripped):
            continue

        heading_m = _HEADING_RE.match(stripped)
        if heading_m:
            flush_lists()
            level = len(heading_m.group(1))
            title = heading_m.group(2).strip()
            tg_tag = "h3" if level <= 2 else "h4"
            nodes.append(
                {"tag": tg_tag, "children": _inline_md_to_telegraph_nodes(title)}
            )
            continue

        sub_m = _SUB_ITEM_RE.match(line)
        if sub_m:
            content = sub_m.group(1).strip()
            if last_li is None:
                if current_ul is None:
                    current_ul = {"tag": "ul", "children": []}
                    nodes.append(current_ul)
                li = {"tag": "li", "children": _inline_md_to_telegraph_nodes(content)}
                current_ul["children"].append(li)
                last_li = li
            else:
                if current_sub_ul is None:
                    current_sub_ul = {"tag": "ul", "children": []}
                    last_li["children"].append(current_sub_ul)
                current_sub_ul["children"].append(
                    {"tag": "li", "children": _inline_md_to_telegraph_nodes(content)}
                )
            continue

        top_m = _TOP_ITEM_RE.match(stripped)
        if top_m:
            content = top_m.group(1).strip()
            current_sub_ul = None
            if current_ul is None:
                current_ul = {"tag": "ul", "children": []}
                nodes.append(current_ul)
            mod_bold_m = _MOD_BOLD_RE.match(content)
            mod_bracket_m = _MOD_BRACKET_RE.match(content)
            if mod_bold_m:
                mod, desc = mod_bold_m.group(1).strip(), mod_bold_m.group(2).strip()
                children: list[str | dict] = [
                    {"tag": "b", "children": [mod]},
                    "：",
                ] + _inline_md_to_telegraph_nodes(desc)
            elif mod_bracket_m:
                mod, desc = (
                    mod_bracket_m.group(1).strip(),
                    mod_bracket_m.group(2).strip(),
                )
                children = [
                    {"tag": "b", "children": [mod]},
                    "：",
                ] + _inline_md_to_telegraph_nodes(desc)
            else:
                children = _inline_md_to_telegraph_nodes(content)
            li = {"tag": "li", "children": children}
            current_ul["children"].append(li)
            last_li = li
            continue

        flush_lists()
        if stripped.startswith(">"):
            quote_text = stripped.lstrip(">").strip()
            nodes.append(
                {
                    "tag": "blockquote",
                    "children": _inline_md_to_telegraph_nodes(quote_text),
                }
            )
        else:
            nodes.append(
                {"tag": "p", "children": _inline_md_to_telegraph_nodes(stripped)}
            )

    flush_lists()
    nodes.append({"tag": "hr"})
    nodes.append(
        {
            "tag": "p",
            "children": [
                "📦 前往 ",
                {
                    "tag": "a",
                    "attrs": {"href": release_url},
                    "children": [f"GitHub Release ({tag})"],
                },
                " 下载各平台安装包。",
            ],
        }
    )
    return nodes


def _telegraph_post(method: str, payload: dict) -> dict:
    req = urllib.request.Request(
        f"{TELEGRAPH_API_BASE}/{method}",
        data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
        headers={"Content-Type": "application/json", "User-Agent": USER_AGENT},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=20) as resp:
        data = json.loads(resp.read().decode("utf-8", errors="replace"))
    if not data.get("ok"):
        raise RuntimeError(f"Telegraph API {method} 返回失败: {data}")
    return data.get("result") or {}


def publish_telegraph_page(
    tag: str, repo: str, notes_file: Path
) -> str | None:
    """将完整更新日志发布到 Telegraph（支持 Telegram Instant View），返回文章 URL。"""
    try:
        access_token = os.environ.get("TELEGRAPH_ACCESS_TOKEN", "").strip()
        if not access_token:
            acc = _telegraph_post(
                "createAccount",
                {
                    "short_name": "LinPlayer",
                    "author_name": "LinPlayer",
                    "author_url": f"https://github.com/{repo}",
                },
            )
            access_token = str(acc.get("access_token") or "").strip()
            if not access_token:
                raise RuntimeError("Telegraph createAccount 未返回 access_token")

        content = build_telegraph_content(notes_file, repo, tag)
        page = _telegraph_post(
            "createPage",
            {
                "access_token": access_token,
                "title": f"LinPlayer {tag} 更新日志",
                "author_name": "LinPlayer",
                "author_url": f"https://github.com/{repo}/releases/tag/{urllib.parse.quote(tag)}",
                "content": content,
                "return_content": False,
            },
        )
        url = str(page.get("url") or "").strip()
        if url:
            print(f"Telegraph 完整更新日志已发布: {url}")
            return url
        return None
    except Exception as exc:
        print(f"发布 Telegraph 页面失败，将回退为全量分条发送: {exc}", file=sys.stderr)
        return None


def build_telegraph_preview_message(
    header: str,
    note_entries: list[tuple[str, str]],
    telegraph_url: str,
    max_len: int = MAX_CAPTION_LEN,
    has_buttons: bool = True,
) -> str:
    """当内容超出单卡上限时，在消息中展示前部摘要并附带 Telegraph 完整日志链接。"""
    link_line = (
        f'📖 <a href="{html.escape(telegraph_url, quote=True)}">'
        f"查看完整更新日志（Telegraph）</a>"
    )
    footer = f"\n\n{link_line}"
    if has_buttons:
        footer += "\n<i>点击下方按钮直达各平台安装包</i>"

    entries = _strip_edge_blanks(note_entries)
    if not entries:
        return f"{header}{footer}"

    kept: list[tuple[str, str]] = []
    for entry in entries:
        kind, _ = entry
        if kind == "blank" and not kept:
            continue
        candidate = _build_single_message(header, kept + [entry], footer)
        if utf16_plain_len(candidate) > max_len:
            break
        kept.append(entry)

    while kept and kept[-1][0] in ("blank", "heading"):
        kept.pop()

    return _build_single_message(header, kept, footer)


def _strip_edge_blanks(entries: list[tuple[str, str]]) -> list[tuple[str, str]]:
    """去掉列表首尾的空行。"""
    start = 0
    end = len(entries)
    while start < end and entries[start][0] == "blank":
        start += 1
    while end > start and entries[end - 1][0] == "blank":
        end -= 1
    return entries[start:end]


def _assemble_message(
    header: str, blockquote_lines: list[str], footer: str
) -> str:
    if not blockquote_lines:
        return f"{header}{footer}"
    body = "\n".join(blockquote_lines)
    return f"{header}\n\n<blockquote expandable>{body}</blockquote>{footer}"


def _build_single_message(
    header: str, note_entries: list[tuple[str, str]], footer: str
) -> str:
    return _assemble_message(header, [text for _, text in note_entries], footer)


def build_message_chunks(
    first_header: str,
    note_entries: list[tuple[str, str]],
    footer: str,
    max_len: int = MAX_MESSAGE_LEN,
    cont_header: str = "<b>📝 更新内容（续）</b>",
) -> list[str]:
    """将全部更新内容完整拆分为不超过 max_len 的若干条消息，绝不省略任何条目。"""
    entries = _strip_edge_blanks(note_entries)
    if not entries:
        return [f"{first_header}{footer}"]

    # 先尝试单条完整发出
    single = _build_single_message(first_header, entries, footer)
    if utf16_plain_len(single) <= max_len:
        return [single]

    # 按行边界无损拆分，避免末尾悬空分组标题，并确保 footer 仅放在最后一条
    chunks_entries: list[list[tuple[str, str]]] = []
    remaining = list(entries)
    chunk_idx = 0

    while remaining:
        remaining = _strip_edge_blanks(remaining)
        if not remaining:
            break
        cur_header = first_header if chunk_idx == 0 else cont_header

        # 若剩余部分加 footer 能放进本条，直接作为最后一条发出
        if utf16_plain_len(_build_single_message(cur_header, remaining, footer)) <= max_len:
            chunks_entries.append(remaining)
            break

        # 否则尽可能多地装入当前消息（不带 footer）
        cur: list[tuple[str, str]] = []
        split_at = 0
        for i, entry in enumerate(remaining):
            if entry[0] == "blank" and not cur:
                split_at = i + 1
                continue
            candidate = _build_single_message(cur_header, cur + [entry], "")
            if utf16_plain_len(candidate) > max_len:
                break
            cur.append(entry)
            split_at = i + 1

        # 如果无法再放进任何一行（极端单行超长），强制放一行防止死循环
        if not cur:
            cur = [remaining[0]]
            split_at = 1
        else:
            # 避免把分组标题单独留在消息末尾
            while len(cur) > 1 and cur[-1][0] in ("blank", "heading"):
                cur.pop()
                split_at -= 1

        chunks_entries.append(_strip_edge_blanks(cur))
        remaining = remaining[split_at:]
        chunk_idx += 1

    messages: list[str] = []
    for idx, ch in enumerate(chunks_entries):
        cur_header = first_header if idx == 0 else cont_header
        cur_footer = footer if idx == len(chunks_entries) - 1 else ""
        messages.append(_build_single_message(cur_header, ch, cur_footer))
    return messages


def build_message(
    tag: str,
    notes_file: Path,
    max_len: int = MAX_MESSAGE_LEN,
    has_buttons: bool = True,
) -> str:
    """构建单条完整 Telegram HTML 消息（不省略内容）。"""
    header = f"<b>🚀 LinPlayer</b>  <code>{html.escape(tag)}</code>  <b>正式发布</b>"
    footer = "\n\n<i>点击下方按钮直达各平台安装包</i>" if has_buttons else ""
    note_entries = parse_release_notes(notes_file)
    return _build_single_message(header, _strip_edge_blanks(note_entries), footer)


def send_telegram_message(
    token: str,
    chat_id: str,
    text: str,
    reply_markup: dict | None = None,
) -> None:
    """调用 Telegram Bot API sendMessage 接口发送纯文本 HTML 消息。"""
    endpoint = f"https://api.telegram.org/bot{token}/sendMessage"
    body_obj: dict = {
        "chat_id": chat_id,
        "text": text,
        "parse_mode": "HTML",
        "disable_web_page_preview": True,
    }
    if reply_markup:
        body_obj["reply_markup"] = reply_markup
    payload = json.dumps(body_obj, ensure_ascii=False).encode("utf-8")

    req = urllib.request.Request(
        endpoint,
        data=payload,
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            body = json.loads(resp.read().decode("utf-8", errors="replace"))
            if not body.get("ok"):
                raise RuntimeError(f"Telegram API 返回失败: {body}")
            msg_id = (body.get("result") or {}).get("message_id")
            print(f"Telegram 推送成功 (channel={chat_id}, message_id={msg_id})")
    except urllib.error.HTTPError as exc:
        detail = exc.read().decode("utf-8", errors="replace")[:300]
        raise RuntimeError(f"Telegram API HTTP {exc.code}: {detail}") from exc


def send_telegram_photo(
    token: str,
    chat_id: str,
    caption: str,
    img_bytes: bytes,
    filename: str,
    reply_markup: dict | None = None,
) -> None:
    """调用 Telegram Bot API sendPhoto 接口发送带图 HTML 消息。"""
    endpoint = f"https://api.telegram.org/bot{token}/sendPhoto"
    boundary = f"----LinPlayerBoundary{uuid.uuid4().hex}"
    ext = Path(filename).suffix.lower()
    mime = {
        ".webp": "image/webp",
        ".png": "image/png",
        ".jpg": "image/jpeg",
        ".jpeg": "image/jpeg",
    }.get(ext, "application/octet-stream")

    fields: list[tuple[str, str]] = [
        ("chat_id", chat_id),
        ("caption", caption),
        ("parse_mode", "HTML"),
    ]
    if reply_markup:
        fields.append(("reply_markup", json.dumps(reply_markup, ensure_ascii=False)))

    parts: list[bytes] = []
    for name, val in fields:
        parts.append(
            (
                f"--{boundary}\r\n"
                f'Content-Disposition: form-data; name="{name}"\r\n\r\n'
                f"{val}\r\n"
            ).encode("utf-8")
        )

    parts.append(
        (
            f"--{boundary}\r\n"
            f'Content-Disposition: form-data; name="photo"; filename="{filename}"\r\n'
            f"Content-Type: {mime}\r\n\r\n"
        ).encode("utf-8")
        + img_bytes
        + f"\r\n--{boundary}--\r\n".encode("utf-8")
    )

    body_bytes = b"".join(parts)
    req = urllib.request.Request(
        endpoint,
        data=body_bytes,
        headers={"Content-Type": f"multipart/form-data; boundary={boundary}"},
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=45) as resp:
            body = json.loads(resp.read().decode("utf-8", errors="replace"))
            if not body.get("ok"):
                raise RuntimeError(f"Telegram API 返回失败: {body}")
            msg_id = (body.get("result") or {}).get("message_id")
            print(
                f"Telegram 带图推送成功 (channel={chat_id}, message_id={msg_id}, image={filename})"
            )
    except urllib.error.HTTPError as exc:
        detail = exc.read().decode("utf-8", errors="replace")[:300]
        raise RuntimeError(f"Telegram API HTTP {exc.code}: {detail}") from exc


def main() -> int:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    if hasattr(sys.stderr, "reconfigure"):
        sys.stderr.reconfigure(encoding="utf-8", errors="replace")

    parser = argparse.ArgumentParser(description="推送 Release 更新到 Telegram 频道")
    parser.add_argument("--dry-run", action="store_true", help="仅打印消息内容，不实际发送")
    parser.add_argument("--chat-id", help="目标频道/私聊 ID（优先于 TG_CHANNEL_ID）")
    parser.add_argument("--tag", help="Release tag（优先于 RELEASE_TAG）")
    parser.add_argument("--repo", help="GitHub 仓库 owner/repo（优先于 GITHUB_REPO/GITHUB_REPOSITORY）")
    parser.add_argument("--notes-file", help="更新说明文件路径（优先于 NOTES_FILE）")
    parser.add_argument("--assets-dir", help="安装包目录路径（优先于 ASSETS_DIR）")
    args = parser.parse_args()

    token = os.environ.get("TG_BOT_TOKEN", "").strip()
    channel_id = (
        (args.chat_id or "").strip()
        or os.environ.get("TG_CHANNEL_ID", "").strip()
        or DEFAULT_CHANNEL_ID
    )
    tag = (args.tag or "").strip() or os.environ.get("RELEASE_TAG", "").strip()
    repo = (
        (args.repo or "").strip()
        or os.environ.get("GITHUB_REPO", "").strip()
        or os.environ.get("GITHUB_REPOSITORY", "").strip()
    )
    assets_dir = Path(
        (args.assets_dir or "").strip() or os.environ.get("ASSETS_DIR", "/tmp/assets")
    )
    notes_file = Path(
        (args.notes_file or "").strip() or os.environ.get("NOTES_FILE", "/tmp/notes.md")
    )
    skip_miku = os.environ.get("SKIP_MIKUPARA", "").strip() == "1"

    if not tag or not repo:
        print("错误: 缺少 RELEASE_TAG/--tag 或 GITHUB_REPOSITORY/--repo", file=sys.stderr)
        return 1

    photo = None if skip_miku else fetch_mikupara_image()
    header = f"<b>🚀 LinPlayer</b>  <code>{html.escape(tag)}</code>  <b>正式发布</b>"
    note_entries = parse_release_notes(notes_file)
    telegraph_url: str | None = None

    if photo is not None:
        img_bytes, img_name, source_url = photo
        reply_markup = build_reply_markup(assets_dir, repo, tag, source_url=source_url)
        footer = (
            "\n\n<i>点击下方按钮直达各平台安装包</i>"
            if bool(reply_markup.get("inline_keyboard"))
            else ""
        )
        single_card = _build_single_message(
            header, _strip_edge_blanks(note_entries), footer
        )
        if utf16_plain_len(single_card) <= MAX_CAPTION_LEN:
            use_split_photo = False
            photo_caption = single_card
            text_chunks: list[str] = []
        else:
            if args.dry_run:
                telegraph_url = f"https://telegra.ph/LinPlayer-{tag}-preview"
            else:
                telegraph_url = publish_telegraph_page(tag, repo, notes_file)
            if telegraph_url:
                use_split_photo = False
                reply_markup = build_reply_markup(
                    assets_dir,
                    repo,
                    tag,
                    source_url=source_url,
                    telegraph_url=telegraph_url,
                )
                photo_caption = build_telegraph_preview_message(
                    header,
                    note_entries,
                    telegraph_url,
                    max_len=MAX_CAPTION_LEN,
                    has_buttons=bool(reply_markup.get("inline_keyboard")),
                )
                text_chunks = []
            else:
                use_split_photo = True
                photo_caption = header
                text_chunks = build_message_chunks(
                    first_header="<b>📝 更新内容</b>",
                    note_entries=note_entries,
                    footer=footer,
                    max_len=MAX_MESSAGE_LEN,
                )
    else:
        img_bytes, img_name = b"", ""
        reply_markup = build_reply_markup(assets_dir, repo, tag, source_url=None)
        footer = (
            "\n\n<i>点击下方按钮直达各平台安装包</i>"
            if bool(reply_markup.get("inline_keyboard"))
            else ""
        )
        use_split_photo = False
        photo_caption = ""
        text_chunks = build_message_chunks(
            first_header=header,
            note_entries=note_entries,
            footer=footer,
            max_len=MAX_MESSAGE_LEN,
        )
        if len(text_chunks) > 1:
            if args.dry_run:
                telegraph_url = f"https://telegra.ph/LinPlayer-{tag}-preview"
            else:
                telegraph_url = publish_telegraph_page(tag, repo, notes_file)
            if telegraph_url:
                reply_markup = build_reply_markup(
                    assets_dir, repo, tag, source_url=None, telegraph_url=telegraph_url
                )
                text_chunks = [
                    build_telegraph_preview_message(
                        header,
                        note_entries,
                        telegraph_url,
                        max_len=MAX_MESSAGE_LEN,
                        has_buttons=bool(reply_markup.get("inline_keyboard")),
                    )
                ]

    if args.dry_run:
        if photo is not None and not use_split_photo:
            plain_len = utf16_plain_len(photo_caption)
            print(
                f"--- DRY RUN (channel={channel_id}, photo={img_name} ({len(img_bytes)} bytes), "
                f"single-card, utf16_plain_len={plain_len}/{MAX_CAPTION_LEN}, html_len={len(photo_caption)}) ---"
            )
            print(photo_caption)
        elif photo is not None and use_split_photo:
            print(
                f"--- DRY RUN (channel={channel_id}, photo={img_name} ({len(img_bytes)} bytes), "
                f"split: photo + {len(text_chunks)} text msg(s)) ---"
            )
            print(f"[PHOTO CAPTION utf16={utf16_plain_len(photo_caption)}/{MAX_CAPTION_LEN}]")
            print(photo_caption)
            for idx, chunk in enumerate(text_chunks, 1):
                print(f"[TEXT {idx}/{len(text_chunks)} utf16={utf16_plain_len(chunk)}/{MAX_MESSAGE_LEN}]")
                print(chunk)
        else:
            print(
                f"--- DRY RUN (channel={channel_id}, text-only, {len(text_chunks)} msg(s)) ---"
            )
            for idx, chunk in enumerate(text_chunks, 1):
                print(f"[TEXT {idx}/{len(text_chunks)} utf16={utf16_plain_len(chunk)}/{MAX_MESSAGE_LEN}]")
                print(chunk)
        print("--- INLINE KEYBOARD ---")
        print(json.dumps(reply_markup, ensure_ascii=False, indent=2))
        return 0

    if not token:
        print("TG_BOT_TOKEN 未配置，跳过 Telegram 频道推送")
        return 0

    if photo is not None:
        try:
            if not use_split_photo:
                send_telegram_photo(
                    token,
                    channel_id,
                    photo_caption,
                    img_bytes,
                    img_name,
                    reply_markup=reply_markup,
                )
            else:
                send_telegram_photo(
                    token,
                    channel_id,
                    photo_caption,
                    img_bytes,
                    img_name,
                    reply_markup=None,
                )
                for idx, chunk in enumerate(text_chunks):
                    markup = reply_markup if idx == len(text_chunks) - 1 else None
                    send_telegram_message(token, channel_id, chunk, reply_markup=markup)
            return 0
        except Exception as exc:
            print(f"带图推送失败，回退为纯文本推送: {exc}", file=sys.stderr)
            fallback_markup = build_reply_markup(assets_dir, repo, tag, source_url=None)
            fallback_footer = (
                "\n\n<i>点击下方按钮直达各平台安装包</i>"
                if bool(fallback_markup.get("inline_keyboard"))
                else ""
            )
            fallback_chunks = build_message_chunks(
                first_header=header,
                note_entries=note_entries,
                footer=fallback_footer,
                max_len=MAX_MESSAGE_LEN,
            )
            for idx, chunk in enumerate(fallback_chunks):
                markup = fallback_markup if idx == len(fallback_chunks) - 1 else None
                send_telegram_message(token, channel_id, chunk, reply_markup=markup)
            return 0

    for idx, chunk in enumerate(text_chunks):
        markup = reply_markup if idx == len(text_chunks) - 1 else None
        send_telegram_message(token, channel_id, chunk, reply_markup=markup)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
