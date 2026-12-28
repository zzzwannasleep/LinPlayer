#!/usr/bin/env python3
"""本地开发测试用：构建后把本地私有凭据注入到 STAGE/userdata/config.json。

隐私红线：
  - 凭据文件默认读取仓库根的 `dev-test-account.local`（已被 `.gitignore` 的 `*.local` 永久忽略）。
  - 该脚本必须在分发 zip 打完之后才调用，确保分发 zip 永远不含任何私密配置。
  - 若凭据文件不存在，或处于 CI 环境（CI=true），脚本静默退出。
  - 日志严禁打印任何服务器地址、用户名、密码或 token。

凭据文件格式（纯文本 UTF-8，忽略空行与 `#` 开头注释行）：
  第 1 行：Emby 服务器地址（如 https://your-server.example:8096）
  第 2 行：用户名
  第 3 行：密码
  （也支持多行分享文本，末尾两行为用户名与密码，自动走 batchParse + batchAddServers 兜底。）
"""

import ctypes
import json
import os
import sys
import time
from pathlib import Path


def load_lpcore(dll_path: Path):
    if hasattr(os, "add_dll_directory"):
        os.add_dll_directory(str(dll_path.parent))
    lib = ctypes.CDLL(str(dll_path))
    lib.lp_abi_version.restype = ctypes.c_int32
    lib.lp_init.argtypes = [ctypes.c_char_p]
    lib.lp_init.restype = ctypes.c_int32
    lib.lp_call.argtypes = [ctypes.c_int64, ctypes.c_char_p, ctypes.c_char_p]
    lib.lp_call.restype = ctypes.c_int32
    lib.lp_next_event.argtypes = [ctypes.c_int32]
    lib.lp_next_event.restype = ctypes.c_void_p
    lib.lp_free.argtypes = [ctypes.c_void_p]
    lib.lp_free.restype = None
    lib.lp_shutdown.argtypes = []
    lib.lp_shutdown.restype = None
    return lib


class CoreClient:
    def __init__(self, dll_path: Path, data_dir: Path):
        self.lib = load_lpcore(dll_path)
        self.seq = 1
        cfg = json.dumps(
            {"dataDir": str(data_dir), "platform": "windows", "version": "dev-seed"},
            ensure_ascii=False,
        ).encode("utf-8")
        rc = self.lib.lp_init(cfg)
        if rc != 0:
            raise RuntimeError(f"lp_init 失败: rc={rc}")

    def call(self, cmd: str, args: dict, timeout_sec: float = 30.0):
        seq = self.seq
        self.seq += 1
        rc = self.lib.lp_call(
            seq,
            cmd.encode("utf-8"),
            json.dumps(args, ensure_ascii=False).encode("utf-8"),
        )
        if rc != 0:
            return False, f"lp_call 失败: rc={rc}", None

        deadline = time.monotonic() + timeout_sec
        while time.monotonic() < deadline:
            remain_ms = max(100, int((deadline - time.monotonic()) * 1000))
            ptr = self.lib.lp_next_event(min(remain_ms, 1000))
            if not ptr:
                continue
            try:
                raw = ctypes.string_at(ptr).decode("utf-8", errors="replace")
            finally:
                self.lib.lp_free(ptr)
            try:
                ev = json.loads(raw)
            except Exception:
                continue
            if ev.get("t") == "result" and ev.get("seq") == seq:
                if ev.get("ok"):
                    return True, None, ev.get("data")
                err = ev.get("err") or {}
                return False, err.get("msg") or "命令失败", None
        return False, "请求超时", None

    def shutdown(self):
        self.lib.lp_shutdown()


def parse_cred_file(path: Path, depth: int = 0):
    if depth > 3 or not path.is_file():
        return None
    raw_lines = path.read_text(encoding="utf-8-sig").splitlines()
    lines = [ln.strip() for ln in raw_lines if ln.strip() and not ln.strip().startswith("#")]
    if len(lines) == 1 and lines[0].lower().startswith("file="):
        target = Path(lines[0].split("=", 1)[1].strip().strip('"').strip("'"))
        if not target.is_absolute():
            target = (path.parent / target).resolve()
        return parse_cred_file(target, depth + 1)
    if len(lines) < 3:
        return None
    if len(lines) == 3:
        return {"mode": "single", "server": lines[0], "username": lines[1], "password": lines[2]}
    return {
        "mode": "batch",
        "text": "\n".join(lines[:-2]),
        "username": lines[-2],
        "password": lines[-1],
    }


def main() -> int:
    if os.environ.get("CI"):
        return 0
    if len(sys.argv) < 2:
        print("用法: seed-dev-account.py <stage_dir> [cred_file]", file=sys.stderr)
        return 2

    root = Path(__file__).resolve().parent.parent
    stage_dir = Path(sys.argv[1]).resolve()
    if len(sys.argv) >= 3:
        cred_file = Path(sys.argv[2]).resolve()
    else:
        cred_file = root / "scripts" / ".local" / "dev-test-account.local"
        if not cred_file.is_file():
            cred_file = root / "dev-test-account.local"

    if not cred_file.is_file():
        return 0

    parsed = parse_cred_file(cred_file)
    if not parsed:
        print("本地测试凭据格式不足 3 行，已跳过注入。")
        return 0

    dll_path = stage_dir / "lpcore.dll"
    if not dll_path.is_file():
        print("未找到 lpcore.dll，跳过本地测试凭据注入。", file=sys.stderr)
        return 1

    data_dir = stage_dir / "userdata"
    data_dir.mkdir(parents=True, exist_ok=True)

    client = CoreClient(dll_path, data_dir)
    try:
        logged_servers = []
        if parsed["mode"] == "single":
            ok, err, data = client.call(
                "emby.login",
                {
                    "server": parsed["server"],
                    "username": parsed["username"],
                    "password": parsed["password"],
                    "device_id": "linplayer-desktop",
                },
            )
            if ok and isinstance(data, dict) and data.get("server"):
                logged_servers.append(data["server"])
            else:
                # 尝试作为分享/线路文本解析兜底
                ok_p, _, blocks = client.call("account.batchParse", {"text": parsed["server"]})
                if ok_p and isinstance(blocks, list) and blocks:
                    ok_a, _, added = client.call(
                        "account.batchAddServers",
                        {
                            "blocks": blocks,
                            "fallback_username": parsed["username"],
                            "fallback_password": parsed["password"],
                        },
                    )
                    if ok_a and isinstance(added, list):
                        for item in added:
                            if isinstance(item, dict) and item.get("ok") and item.get("server"):
                                logged_servers.append(item["server"])
                if not logged_servers:
                    print(f"本地测试账号登录未成功（{err or '未知原因'}），请检查本地凭据文件。")
                    return 0
        else:
            ok_p, _, blocks = client.call("account.batchParse", {"text": parsed["text"]})
            if ok_p and isinstance(blocks, list) and blocks:
                ok_a, _, added = client.call(
                    "account.batchAddServers",
                    {
                        "blocks": blocks,
                        "fallback_username": parsed["username"],
                        "fallback_password": parsed["password"],
                    },
                )
                if ok_a and isinstance(added, list):
                    for item in added:
                        if isinstance(item, dict) and item.get("ok") and item.get("server"):
                            logged_servers.append(item["server"])

        # 登录成功后顺带尝试同步该服备用线路（部分服不支持该接口，失败静默忽略）
        total_lines = 0
        for srv in logged_servers:
            ok_s, _, sdata = client.call("account.syncLines", {"server_id": srv}, timeout_sec=15.0)
            if ok_s and isinstance(sdata, dict):
                lines = sdata.get("lines")
                if isinstance(lines, list):
                    total_lines += len(lines)

        ok_l, _, accs = client.call("account.listAccounts", {})
        acc_count = len(accs) if (ok_l and isinstance(accs, list)) else len(logged_servers)
        if total_lines == 0 and ok_l and isinstance(accs, list):
            for a in accs:
                if isinstance(a, dict) and isinstance(a.get("lines"), list):
                    total_lines += len(a["lines"])

        print(
            f"本地测试凭据已写入运行目录 userdata/（服务器 {acc_count} 台，线路 {total_lines} 条；分发 zip 保持纯净无凭据）。"
        )
        return 0
    finally:
        client.shutdown()


if __name__ == "__main__":
    raise SystemExit(main())
