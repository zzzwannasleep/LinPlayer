#!/usr/bin/env python3
"""
将 GitHub Release 发布信息与分平台下载链接推送到 Telegram 频道（附带 MIKUPARA 随机初音插画）。

环境变量:
  TG_BOT_TOKEN   Telegram Bot Token（未配置时跳过推送并正常退出）
  TG_CHANNEL_ID  目标频道 ID 或 @用户名（默认 @MikudesuChannels）
  RELEASE_TAG    Release tag（如 v2.0.0-build100）
  GITHUB_REPO    仓库名（如 owner/repo，默认读取 GITHUB_REPOSITORY）
  ASSETS_DIR     安装包所在目录（默认 /tmp/assets）
  NOTES_FILE     更新说明文件路径（默认 /tmp/notes.md）
  SKIP_MIKUPARA  设为 1 时跳过抓取 MIKUPARA 插画，仅发送纯文本消息

用法:
  python3 scripts/notify-telegram.py [--dry-run]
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


def format_apk_label(filename: str) -> str:
    """从 APK 文件名提取简洁的架构/变体标签。"""
    stem = filename[:-4] if filename.lower().endswith(".apk") else filename
    stem = re.sub(r"^(?:LinPlayer|app)-(?:TV-|tv-)?", "", stem)
    stem = re.sub(r"-v\d.*$", "", stem)
    stem = re.sub(r"-release$", "", stem)
    return stem or filename


def format_pc_label(filename: str) -> str:
    """从 PC 安装包文件名提取简洁标签。"""
    lower = filename.lower()
    if "windows-native" in lower:
        return "Windows 原生版 (.zip)"
    if "windows" in lower:
        return "Windows 桌面版 (.zip)"
    if "linux" in lower:
        return f"Linux ({Path(filename).suffix})"
    if "macos" in lower or "darwin" in lower:
        return f"macOS ({Path(filename).suffix})"
    return filename


def collect_download_links(assets_dir: Path, repo: str, tag: str) -> list[str]:
    """扫描产物目录并按平台分组生成 HTML 超链接列表。"""
    base_url = f"https://github.com/{repo}/releases/download/{urllib.parse.quote(tag)}"
    release_url = f"https://github.com/{repo}/releases/tag/{urllib.parse.quote(tag)}"

    android_mobile: list[tuple[str, str]] = []
    android_tv: list[tuple[str, str]] = []
    pc_files: list[tuple[str, str]] = []

    if assets_dir.is_dir():
        for entry in sorted(assets_dir.iterdir(), key=lambda p: p.name.lower()):
            if not entry.is_file():
                continue
            name = entry.name
            lower = name.lower()
            url = f"{base_url}/{urllib.parse.quote(name)}"
            if lower.endswith(".apk"):
                if "-tv-" in lower:
                    android_tv.append((format_apk_label(name), url))
                else:
                    android_mobile.append((format_apk_label(name), url))
            elif lower.endswith((".zip", ".exe", ".msi", ".msix", ".appimage", ".dmg")):
                pc_files.append((format_pc_label(name), url))

    lines: list[str] = []
    if android_mobile:
        links = " / ".join(
            f'<a href="{html.escape(url, quote=True)}">{html.escape(label)}</a>'
            for label, url in android_mobile
        )
        lines.append(f"• 安卓移动端：{links}")
    if android_tv:
        links = " / ".join(
            f'<a href="{html.escape(url, quote=True)}">{html.escape(label)}</a>'
            for label, url in android_tv
        )
        lines.append(f"• 安卓 TV 端：{links}")
    if pc_files:
        links = " / ".join(
            f'<a href="{html.escape(url, quote=True)}">{html.escape(label)}</a>'
            for label, url in pc_files
        )
        lines.append(f"• PC 端：{links}")

    lines.append(
        f'• 发布页面：<a href="{html.escape(release_url, quote=True)}">GitHub Release</a>'
    )
    return lines


def parse_release_notes(notes_file: Path) -> list[str]:
    """读取 release-notes.sh 生成的 Markdown 并转为简洁的纯文本条目。"""
    if not notes_file.is_file():
        return []
    raw_lines = notes_file.read_text(encoding="utf-8", errors="replace").splitlines()
    items: list[str] = []
    for line in raw_lines:
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        if stripped.startswith("- "):
            stripped = stripped[2:].strip()
        elif stripped.startswith("* "):
            stripped = stripped[2:].strip()
        items.append(f"• {html.escape(stripped)}")
    return items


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


def build_message(
    tag: str,
    repo: str,
    assets_dir: Path,
    notes_file: Path,
    max_len: int = MAX_MESSAGE_LEN,
    source_url: str | None = None,
) -> str:
    """构建最终的 Telegram HTML 消息（更新内容在前，下载链接在后），确保不超过长度限制。"""
    header = f"🚀 <b>LinPlayer {html.escape(tag)} 正式发布</b>"
    download_lines = collect_download_links(assets_dir, repo, tag)
    download_section = "<b>📦 下载链接</b>\n" + "\n".join(download_lines)

    credit_line = ""
    if source_url:
        credit_line = (
            f'\n\n🎨 插画：<a href="{html.escape(source_url, quote=True)}">Pixiv</a>'
            f' · <a href="{MIKUPARA_BASE}">MIKUPARA</a>'
        )

    note_items = parse_release_notes(notes_file)
    if not note_items:
        return f"{header}\n\n{download_section}{credit_line}"

    notes_header = "<b>📝 更新内容</b>"
    prefix = f"{header}\n\n{notes_header}\n"
    suffix_download = f"\n\n{download_section}{credit_line}"
    trunc_hint = "\n…（完整更新日志请查看 GitHub Release）"

    reserved_len = len(prefix) + len(suffix_download)
    body_lines: list[str] = []
    current_len = reserved_len
    truncated = False
    for item in note_items:
        addition = ("\n" if body_lines else "") + item
        if current_len + len(addition) + len(trunc_hint) > max_len:
            truncated = True
            break
        body_lines.append(item)
        current_len += len(addition)

    if not body_lines:
        return f"{header}\n\n{download_section}{credit_line}"

    notes_body = "\n".join(body_lines)
    if truncated:
        notes_body += trunc_hint
    return f"{prefix}{notes_body}{suffix_download}"


def send_telegram_message(token: str, chat_id: str, text: str) -> None:
    """调用 Telegram Bot API sendMessage 接口发送纯文本 HTML 消息。"""
    endpoint = f"https://api.telegram.org/bot{token}/sendMessage"
    payload = json.dumps(
        {
            "chat_id": chat_id,
            "text": text,
            "parse_mode": "HTML",
            "disable_web_page_preview": True,
        }
    ).encode("utf-8")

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
    token: str, chat_id: str, caption: str, img_bytes: bytes, filename: str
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

    parts: list[bytes] = []
    for name, val in (
        ("chat_id", chat_id),
        ("caption", caption),
        ("parse_mode", "HTML"),
    ):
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
    parser = argparse.ArgumentParser(description="推送 Release 更新到 Telegram 频道")
    parser.add_argument("--dry-run", action="store_true", help="仅打印消息内容，不实际发送")
    args = parser.parse_args()

    token = os.environ.get("TG_BOT_TOKEN", "").strip()
    channel_id = os.environ.get("TG_CHANNEL_ID", "").strip() or DEFAULT_CHANNEL_ID
    tag = os.environ.get("RELEASE_TAG", "").strip()
    repo = (
        os.environ.get("GITHUB_REPO", "").strip()
        or os.environ.get("GITHUB_REPOSITORY", "").strip()
    )
    assets_dir = Path(os.environ.get("ASSETS_DIR", "/tmp/assets"))
    notes_file = Path(os.environ.get("NOTES_FILE", "/tmp/notes.md"))
    skip_miku = os.environ.get("SKIP_MIKUPARA", "").strip() == "1"

    if not tag or not repo:
        print("错误: 缺少 RELEASE_TAG 或 GITHUB_REPOSITORY 环境变量", file=sys.stderr)
        return 1

    photo = None if skip_miku else fetch_mikupara_image()
    if photo is not None:
        img_bytes, img_name, source_url = photo
        message = build_message(
            tag,
            repo,
            assets_dir,
            notes_file,
            max_len=MAX_CAPTION_LEN,
            source_url=source_url,
        )
    else:
        img_bytes, img_name = b"", ""
        message = build_message(
            tag, repo, assets_dir, notes_file, max_len=MAX_MESSAGE_LEN
        )

    if args.dry_run:
        mode = f"photo={img_name} ({len(img_bytes)} bytes)" if photo else "text-only"
        print(f"--- DRY RUN (channel={channel_id}, {mode}, len={len(message)}) ---")
        print(message)
        return 0

    if not token:
        print("TG_BOT_TOKEN 未配置，跳过 Telegram 频道推送")
        return 0

    if photo is not None:
        try:
            send_telegram_photo(token, channel_id, message, img_bytes, img_name)
            return 0
        except Exception as exc:
            print(f"带图推送失败，回退为纯文本推送: {exc}", file=sys.stderr)
            fallback_msg = build_message(
                tag, repo, assets_dir, notes_file, max_len=MAX_MESSAGE_LEN
            )
            send_telegram_message(token, channel_id, fallback_msg)
            return 0

    send_telegram_message(token, channel_id, message)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
