# LinPlayer Core 架构分层说明 (`core/`)

`core/` 是 LinPlayer 跨平台唯一的 Go 业务核心层，通过 CGO 导出 C ABI（`lpcore.dll` / `liblpcore.so`）供 Windows（Rust + Slint）与 Android（Kotlin + Compose）调用，所有业务通过统一 Command Bus 分发。

---

## 1. 四层依赖架构

遵循 **单向依赖原则（L3 → L2 → L1 → L0）**，下层不得反向导入上层包：

| 层级 | 职责 | 包含包 |
|---|---|---|
| **L0 基础设施** | C FFI、命令总线、配置、路径、文件系统、HTTP/代理/预取、密钥、图片缓存 | `ffi`, `bus`, `config`, `paths`, `fsx`, `httpx`, `net` (`net/prefetch`), `secrets`, `imgcache`, `internal` |
| **L1 数据源与媒体** | Emby/Jellyfin、UHD 原生站、13 家网盘驱动、本地与网盘媒体刮削、统一数据源抽象 | `datasource`, `source`, `media`, `emby`, `uhd`, `clouddrive`, `localmedia` |
| **L2 播放与增强** | libmpv 播放内核、弹幕、片头片尾跳过、GLSL 着色器/ARNet、补帧、AI 翻译/听译、排行榜、下载、插件运行时、Mihomo | `player`, `danmaku`, `segments`, `shaders`, `interp`, `translate`, `transcribe`, `ranking`, `download`, `plugin`, `mihomo` |
| **L3 应用编排与入口** | 账号会话、偏好设置、观看历史、多端同步、WebDAV/云同步、聚合搜索、屏蔽词、批量测速、系统工具、伴侣 WebUI、命令注册 | `commands`, `sourcecmd`, `companion`, `account`, `prefs`, `history`, `sync`, `cloudsync`, `aggregate`, `blocklist`, `serverbatch`, `system`, `cmd` |

---

## 2. 包内文件命名约定

为降低 AI 与开发者的阅读成本，单文件目标控制在 **300–700 行**，按职责采用统一命名：

- `types.go` / `model.go` — 对外数据结构、枚举、错误定义
- `store.go` / `db.go` — 持久化读写（JSON / SQLite / 缓存）
- `service.go` / `engine.go` / `adapter.go` — 核心业务编排与外部接口适配
- `scanner_*.go` / `adapter_*.go` / `engine_*.go` — 大模块的同包职责切分（如遍历、匹配、AI 兜底、查询、流媒体解析）
- `commands.go` — 注册到 `bus` 的命令处理器
- `*_test.go` — 单元测试（运行 `go test -count=1 ./...` 必须零外网依赖或可离线通过）

---

## 3. 核心约束

- **零外部依赖**：`core/go.mod` 保持零新增第三方依赖。
- **只读与风控**：`localmedia` / `clouddrive` 对用户目录与网盘严格只读；云盘 `net/prefetch` 拉取并发上限为 2 线程。
- **契约真源**：新增命令必须同步更新 `docs/COMMANDS.md` 并运行 `python scripts/gen-bindings.py`。
