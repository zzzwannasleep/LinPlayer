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


def _assemble_message(
    header: str, blockquote_lines: list[str], footer: str
) -> str:
    if not blockquote_lines:
        return f"{header}{footer}"
    body = "\n".join(blockquote_lines)
    return f"{header}\n\n<blockquote expandable>{body}</blockquote>{footer}"


def _trim_dangling_tail(lines: list[tuple[str, str]]) -> list[tuple[str, str]]:
    """截断时去掉末尾悬空的空行与无内容的分组标题。"""
    trimmed = list(lines)
    while trimmed and trimmed[-1][0] in ("blank", "heading"):
        trimmed.pop()
    return trimmed


def build_message(
    tag: str,
    notes_file: Path,
    max_len: int = MAX_MESSAGE_LEN,
    has_buttons: bool = True,
) -> str:
    """构建 Telegram HTML 消息，使用可展开引用块包裹更新日志并按 UTF-16 纯文本长度控制上限。"""
    header = f"<b>🚀 LinPlayer</b>  <code>{html.escape(tag)}</code>  <b>正式发布</b>"
    footer = "\n\n<i>点击下方按钮直达各平台安装包</i>" if has_buttons else ""
    trunc_hint = "… 更多细节请点击下方「GitHub Release」查看"

    note_entries = parse_release_notes(notes_file)
    if not note_entries:
        return f"{header}{footer}"

    full_text = _assemble_message(
        header, [text for _, text in note_entries], footer
    )
    if utf16_plain_len(full_text) <= max_len:
        return full_text

    kept: list[tuple[str, str]] = []
    for entry in note_entries:
        kind, text = entry
        if kind == "blank" and not kept:
            continue
        candidate_entries = kept + [entry]
        preview_lines = [t for _, t in candidate_entries]
        if kind not in ("blank", "heading"):
            preview_lines.append(trunc_hint)
        candidate = _assemble_message(header, preview_lines, footer)
        if utf16_plain_len(candidate) > max_len:
            break
        kept.append(entry)

    kept = _trim_dangling_tail(kept)
    if not kept:
        return f"{header}{footer}"

    final_lines = [text for _, text in kept]
    final_lines.append(trunc_hint)
    return _assemble_message(header, final_lines, footer)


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
    if photo is not None:
        img_bytes, img_name, source_url = photo
        reply_markup = build_reply_markup(assets_dir, repo, tag, source_url=source_url)
        message = build_message(
            tag,
            notes_file,
            max_len=MAX_CAPTION_LEN,
            has_buttons=bool(reply_markup.get("inline_keyboard")),
        )
    else:
        img_bytes, img_name = b"", ""
        reply_markup = build_reply_markup(assets_dir, repo, tag, source_url=None)
        message = build_message(
            tag,
            notes_file,
            max_len=MAX_MESSAGE_LEN,
            has_buttons=bool(reply_markup.get("inline_keyboard")),
        )

    plain_len = utf16_plain_len(message)
    if args.dry_run:
        mode = f"photo={img_name} ({len(img_bytes)} bytes)" if photo else "text-only"
        limit = MAX_CAPTION_LEN if photo else MAX_MESSAGE_LEN
        print(
            f"--- DRY RUN (channel={channel_id}, {mode}, "
            f"utf16_plain_len={plain_len}/{limit}, html_len={len(message)}) ---"
        )
        print(message)
        print("--- INLINE KEYBOARD ---")
        print(json.dumps(reply_markup, ensure_ascii=False, indent=2))
        return 0

    if not token:
        print("TG_BOT_TOKEN 未配置，跳过 Telegram 频道推送")
        return 0

    if photo is not None:
        try:
            send_telegram_photo(
                token, channel_id, message, img_bytes, img_name, reply_markup=reply_markup
            )
            return 0
        except Exception as exc:
            print(f"带图推送失败，回退为纯文本推送: {exc}", file=sys.stderr)
            fallback_markup = build_reply_markup(assets_dir, repo, tag, source_url=None)
            fallback_msg = build_message(
                tag,
                notes_file,
                max_len=MAX_MESSAGE_LEN,
                has_buttons=bool(fallback_markup.get("inline_keyboard")),
            )
            send_telegram_message(
                token, channel_id, fallback_msg, reply_markup=fallback_markup
            )
            return 0

    send_telegram_message(token, channel_id, message, reply_markup=reply_markup)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
