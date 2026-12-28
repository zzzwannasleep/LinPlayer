# LinPlayer 数据持久化、备份搬迁与跨端同步设计规范（SYNC-DATA-SPEC）

> **文档状态**：可执行设计规范 v1.0  
> **适用范围**：Go Core（`core/`）、Windows Native（Rust + Slint，`apps/windows-slint/`）、Android Mobile（`apps/android/mobile/`）、Android TV（`apps/android/tv/`）、官方同步插件（`plugins/sync/`）、OAuth 代理（`oauth-proxy/`）  
> **关联规范**：[13-storage-sync.md](file:///d:/WorkProgram/Linplayer/docs/plugin-system/spec/13-storage-sync.md)、[backup-format.md](file:///d:/WorkProgram/Linplayer/docs/backup-format.md)  
> **决策基线**：用户确认「都要做」——同步修牢全部大/中/小/杂问题 + 落地 WebDAV 云端自动配置同步 + 清理老旧废弃残留。  
> **废弃说明**：Windows 旧壳（C# Avalonia，`apps/windows/`）**已废弃停用**，不在本规范的修复与功能改造范围内；其清理边界见第 7 章。

---

## 1. 背景与目标

LinPlayer 的本地持久化、跨服续播、备份搬迁、第三方同步（Trakt / Bangumi）与插件存储横跨 Go 核心层、插件运行时和多个原生客户端壳。基于对真实代码的全面审计，当前存在多类**静默数据丢失、凭据泄露、跨服串片、契约错位、并发竞态与平台断链**问题，同时缺少符合 SPEC 13 的端到端加密云端自动同步能力。

### 1.1 核心目标

1. **零静默数据丢失与复活**：修复 `AppConfig.Save()` 清空字段重启复活、原子落盘不完整、损坏文件静默清空、并发读写覆盖、导入盲盖/下标漂移等根因。
2. **凭据零误泄**：严格执行「仅导出设置」6 类凭据剥离、`sync.*Account` 响应脱敏、非 Windows 插件主密钥保护、`uhd-builtin` 弹幕源去 Token 落盘、路径穿越与解压炸弹防护。
3. **跨服与第三方同步全链路闭环**：落地持久化异步跨服进度回传队列；收紧跨服续播匹配；打通 `plugins/sync` 边界修复与 Android ExoPlayer 生命周期事件上报 Core 插件事件总线。
4. **WebDAV / 云端自动配置同步落地**：严格对齐 [13-storage-sync.md](file:///d:/WorkProgram/Linplayer/docs/plugin-system/spec/13-storage-sync.md)，实现零知识端到端加密、字段/记录级 LWW、Tombstone 防删除复活、ETag 乐观锁与首次接入三选一防误覆写。
5. **现役多端契约与体验对齐**：以 Go Core 为唯一事实源，对齐 Windows Slint、Android Mobile、Android TV 的 JSON 契约、默认值与核心功能入口。
6. **清理老旧代码与废弃残留**：清理过期注释、空壳门禁、死写入路径及与已废弃 Avalonia 旧壳相关的残留引用。

### 1.2 安全红线（不可违背）

- **凭据不出核心层**：Emby/UHD Token、Trakt/Bangumi AccessToken 与 RefreshToken、代理账密、AI API Key 绝不经 `sync.*Account`、诊断导出、事件队列、日志或插件运行时外泄。
- **「只备份设置」零凭据**：`withAccounts=false` 导出的 `.lpbak` 不得包含任何可用于登录、代理鉴权、计费调用或访问私有弹幕 API 的凭据。
- **云端零知识**：WebDAV 同步的所有用户敏感域（账号、偏好、历史、收藏、换源链路、插件 KV/data、Tombstone）默认必须经过客户端口令派生的 AEAD 端到端加密，服务端仅存密文与不可逆校验元信息。
- **绝不因空状态或损坏文件覆盖真实数据**：配置文件损坏必须报错并保留现场；辅助数据文件损坏必须重命名为 `.bad.<ts>` 后再建空；WebDAV 首次接入严禁静默以本地空状态覆盖云端。
- **兼容第三方与旧版**：`.lpbak` 与 `LPSYNC1:` 保持 Richasy/Rodel `CommonConfig` 容器向后兼容；本地未知 JSON 键（`rest` / `unknown`）永不无故丢弃。

### 1.3 兼容原则

- **Schema 向后兼容**：旧版 `config.json`、`watch_history.json`（`schema_version: 1`）、`hidden_resume.json`、`source_favorites.json`、`source_links.json`、`calendar_notified.json` 与 `.lpbak` 必须可被新版无损读取，必要时在首次读取/启动阶段做幂等、可回滚的迁移。
- **未知版本保护**：WebDAV 云端 `manifest.json` 的 `schema_version` 若高于当前客户端支持上限，客户端必须**只读/拒写**并提示升级，严禁降级覆盖。
- **渐进切换**：`ScopeKey` 与 `hidden_resume` 键格式迁移期间保留旧键兼容读取，确保升级后用户已有历史记录与屏蔽状态不断链。

---

## 2. 总体架构与核心数据流

### 2.1 系统分层与数据流

```mermaid
flowchart TD
    subgraph UI["现役客户端壳（UI 层）"]
        SLINT["Windows Native (Rust + Slint)"]
        MOBILE["Android Mobile (Kotlin + Compose)"]
        TV["Android TV (Kotlin + Compose)"]
    end

    subgraph CORE["Go Core 统一核心层（唯一事实源）"]
        BUS["Bus 命令与事件总线"]
        CFG["Config 事务存储 (config.go / prefs.go / account.go / backup.go / transfer.go)"]
        FSX["统一原子落盘原语 (core/fsx/atomic.go)"]
        HIST["History 存储与匹配 (store.go / match.go / restore.go)"]
        WBQ["跨服回传异步队列 (writeback.go)"]
        SYNCM["Sync 模块 (trakt.go / bangumi.go / proxyreq.go / library.go)"]
        EV["播放器事件推导 (core/plugin/events.go)"]
        PRT["插件运行时存储 (rt/storage.go + protect_*.go)"]
        WDS["WebDAV 自动同步引擎 (core/cloudsync/)"]
    end

    subgraph EXT["外部与插件"]
        PLUG["plugins/sync (Trakt / Bangumi Scrobble)"]
        EXO["Android ExoPlayer 生命周期桥接"]
        OAUTH["oauth-proxy (Cloudflare Pages)"]
        EMBY["Emby / UHD 服务器集群"]
        DAV["WebDAV 云盘 / 自建存储"]
    end

    SLINT <-->|FFI / Bus| BUS
    MOBILE <-->|FFI / Bus| BUS
    TV <-->|FFI / Bus| BUS
    EXO -->|节流状态与生命周期上报| BUS

    BUS --> CFG
    BUS --> HIST
    BUS --> SYNCM
    BUS --> WDS
    BUS -->|player.status / appEvent| EV
    EV --> PLUG
    PLUG -->|traktRequest / bangumiRequest| SYNCM

    CFG --> FSX
    HIST --> FSX
    PRT --> FSX
    WBQ --> FSX
    WDS --> FSX

    HIST -->|播放/停播/标记事件| WBQ
    WBQ -->|异步重试与防环| EMBY
    SYNCM --> OAUTH
    WDS <-->|E2EE + ETag 乐观锁| DAV
    CFG -.->|变更防抖信号| WDS
    HIST -.->|变更防抖信号| WDS
    PRT -.->|KV/data 变更信号| WDS
```

### 2.2 现存问题全景映射（S-1 ~ S-11 + 杂项）

| 编号 | 问题描述 | 核心根因文件 | 严重级 | 归属章节 |
|---|---|---|---|---|
| S-1 | 仅导出设置仍泄漏 6 类凭据 | `core/config/backup.go`、`core/prefs/transfercmds.go` | P0 | §3.1 |
| S-2 | `AppConfig.Save()` 清空 `omitempty` 字段后重启复活 | `core/config/config.go` | P0 | §3.2 |
| S-3 | 「跨服务器进度回传」仅有设置项，无执行引擎 | `core/prefs/prefs.go`、`core/history/`、`core/player/` | P1 | §3.3 |
| S-4 | 多处 JSON 存储原子落盘不完整、损坏静默清空 | `history/store.go`、`hidden_resume.go`、`favorites.go`、`library.go`、`rt/storage.go` | P0 | §3.4 |
| S-5 | `ScopeKey` 混用 `ActiveLineURL()` / CF 本地端口与 `|`/`：` 分隔 | `player/playback.go`、`history/commands.go`、`emby/hidden_resume.go` | P0 | §3.5 |
| S-6 | Slint 观看历史与恢复扫描 JSON 字段错位且缺 UI | `apps/windows-slint/src/pages/settings.rs` | P1 | §3.6 / §6 |
| S-7 | `plugins/sync` 停播 0%、EOF 双发、切集漏发、seek 0 兜底错、ExoPlayer 断链 | `core/plugin/events.go`、`plugins/sync/src/*`、Android `PlayerPage.kt` / `TvPlayerPage.kt` | P1 | §5 |
| S-8 | `AppConfig`、`sync.Load/Save`、`bangumiUserKey`、`history.Capture` 缺并发锁 | `config.go`、`sync.go`、`bangumi.go`、`history/store.go` | P0 | §3.7 |
| S-9 | 备份导入盲盖布尔/`null`/账号元数据、`c.Active` 漂移、缺预览确认弹窗 | `backup.go`、`transfer.go`、Slint & Mobile `SettingsPage` | P0 | §3.8 |
| S-10 | 跨服续播误用 PUK、短片名 `Contains` 串片 | `core/history/match.go` | P0 | §3.9 |
| S-11 | 非 Windows 主密钥明文、Token 出 Core、`DecodeTransfer` 无解压上限、代理路径穿越 | `protect_other.go`、`sync/commands.go`、`transfer.go`、`proxyreq.go` | P0 | §3.10 |
| M-1~M-6 | `ScanRestore` 截断、Bangumi 分页/`sync.Once`、Trakt 轮询退避取消、UHD 时钟偏移、`uhd-builtin` 生命周期、多端默认与入口缺口 | 详见 §3.11 / §6 | P2 | §3.11 |
| C-1 | 缺少 SPEC 13 跨设备 WebDAV 自动配置同步 | 新增 `core/cloudsync/` + Bus + UI | P1 | §4 |
| L-1 | 老旧代码、Avalonia 残留注释、空壳门禁、死写入路径 | 详见 §7 | P2 | §7 |

---

## 3. 核心层（Go Core）详细设计

### 3.1 S-1：仅导出设置时 6 类凭据剥离与警告机制

**现状问题**：`core/config/backup.go` 的 `EncodeBackup(c, ts, false, true)` 仍原样序列化 `SyncTrakt`、`SyncBangumi`、`Proxy`（含 `username`/`password`）、`Prefs`（含 `ai_translate.api_key`、`calendar_unlock_order`）以及 `DanmakuSources`（含带 Token 的 `uhd-builtin` URL）。

**改造方案**：
1. 在 `core/config/backup.go` 新增 `SanitizeSettingsForShare(st backupSettings) (backupSettings, []string)`（仅当 `withAccounts=false` 时调用），返回脱敏后的设置与**实际被剥离的类别键名列表 `stripped`**：
   - **① Trakt Token**：置 `st.SyncTrakt = nil`，记录 `"trakt_token"`。
   - **② Bangumi Token**：置 `st.SyncBangumi = nil`，记录 `"bangumi_token"`。
   - **③ 代理账密**：解析 `ProxyConfig`，若 `Username != ""` 或 `Password != ""`，清空二者后重序列化（保留 `type`/`host`/`port`/`proxy_media`），记录 `"proxy_credentials"`。
   - **④ AI API Key**：解析 `Prefs`，若 `AITranslate != nil && strings.TrimSpace(AITranslate.APIKey) != ""`，清空 `APIKey` 后重序列化（保留 `provider`/`base_url`/`model`/样式/术语表），记录 `"ai_api_key"`。
   - **⑤ 爱发电订单号**：若 `CalendarUnlockOrder != ""`，置空 `CalendarUnlockOrder`，记录 `"calendar_unlock_order"`。
   - **⑥ UHD 弹幕源 URL Token**：解析 `DanmakuSources` 数组，移除 `id == "uhd-builtin"` 或匹配 `/api/v1/danmu/<token>` 模式的条目（同时对其他自定义源 URL 做凭据检测：若含 `token=`/`key=`/`api_key=`/`authorization=` 或 URL userinfo `user:pass@host`，保留可选「剥离 URL 参数凭据」或整体跳过该项并记录 `"uhd_danmaku_token"`）。
2. 若将来接入插件备份段（`linplayer_plugins`），当 `withAccounts=false` 时严格遵循 SPEC 13.3：**插件密钥区永不导出**。
3. **返回结构增强**（`core/prefs/transfercmds.go` 的 `BackupExported`）：
   ```go
   type BackupExported struct {
       Content         string   `json:"content,omitempty"`
       Path            string   `json:"path,omitempty"`
       Bytes           int      `json:"bytes"`
       Filename        string   `json:"filename"`
       Accounts        *int     `json:"accounts,omitempty"`
       StrippedSecrets []string `json:"stripped_secrets,omitempty"` // 实际被剥离的敏感项类别
       Warning         string   `json:"warning,omitempty"`
   }
   ```
   - `withAccounts=true`：`Warning = "这份备份包含服务器与第三方账号凭据（仅混淆级保护），请勿公开分享。"`
   - `withAccounts=false && len(stripped) > 0`：`Warning = "已自动剥离敏感凭据（Trakt/Bangumi 令牌、代理账密、AI Key、订单号、UHD 弹幕源 Token），可安全分享。"`
   - **附加防护**：即使 `withAccounts=false`，也对输出 JSON 做一次正则/键名自检（`access_token`、`refresh_token`、`api_key`、`calendar_unlock_order`、`/api/v1/danmu/`）；若命中则直接拒绝返回 `E_INTERNAL`，防止未来新增字段漏改导致意外泄露。

---

### 3.2 S-2：彻底修复 `AppConfig.Save()` 叠加 `omitempty` + `c.unknown` 清空复活

**根因定位**：`core/config/config.go` 的 `Load()` 将**全部**顶层 JSON 键存入 `c.unknown`，`Save()` 时先铺 `c.unknown` 再覆盖 `json.Marshal(c)`。而 `LastExePath`、`Prefs`、`DanmakuSources`、`Proxy`、`SyncTrakt`、`SyncBangumi` 均带有 `omitempty`：一旦被清空（`""` 或 `nil`），`overlay` 中缺失该键，于是 `c.unknown` 里的旧值原地复活（例如断开 Trakt/Bangumi 重启后又变回已连接）。

**根治方案（复用 `prefs.go` 经验证的反射机制）**：
1. 在 `core/config/config.go` 中定义包级只读表 `configTypedKeys`，**通过 `reflect.TypeOf(AppConfig{})` 提取全部带 `json` tag 的强类型键名**（与 `prefsTypedKeys` 完全同构）：
   ```go
   var configTypedKeys = func() map[string]bool {
       m := map[string]bool{}
       t := reflect.TypeOf(AppConfig{})
       for i := 0; i < t.NumField(); i++ {
           tag := t.Field(i).Tag.Get("json")
           if tag == "" || tag == "-" {
               continue
           }
           if idx := strings.IndexByte(tag, ','); idx >= 0 {
               tag = tag[:idx]
           }
           if tag != "" {
               m[tag] = true
           }
       }
       return m
   }()
   ```
2. `Load()` 中只把**不在 `configTypedKeys` 里**的未知键存入 `c.unknown`：
   ```go
   c.unknown = map[string]json.RawMessage{}
   for k, v := range raw {
       if !configTypedKeys[k] {
           c.unknown[k] = v
       }
   }
   ```
3. `Save()` 时**先写 `c.unknown`，再写 `overlay`**，但因为 `c.unknown` 不含任何强类型键，所以被清空的 `omitempty` 字段不会再被旧值覆盖，且未接入的第三方/未来版本键依然 100% 保留。
4. 同时排查 `Account`（`accountTypedKeys` 已手写维护）：补充单元测试校验反射得到的 `Account` JSON tag 集合与 `accountTypedKeys` **严格相等**，杜绝手写漏项。
5. 统一 `c.Save()` 落盘改走 §3.4 的 `fsx.WriteFileAtomic`。

---

### 3.3 S-3：真正落地「跨服务器进度回传」

**现状问题**：`core/prefs/prefs.go` 已有 `CrossServerWriteback`（默认 `false`）、`CrossServerWritebackRange`（`all`/`first`/`latest`，默认 `all`）、`CrossServerWritebackProgress`（默认 `true`）及 Bus 读写命令，但没有任何调度器、目标筛选、写回队列或状态展示。

**架构设计**：新增 `core/history/writeback.go`，由 `core/player/playback.go`（停播 `Stop()`、手动标记已看 `markPlayedLocally()`、切集）触发入队。

#### 3.3.1 触发与范围策略
- **前置门控**：仅当 `prefs.CrossServerWriteback == true` 且源记录为原生流媒体（Emby / UHD，排除纯本地浏览源）时触发。
- **目标服务器筛选**：
  - 排除当前源 `ScopeKey`（防回声环）。
  - 排除 `IsFileBrowse()` 账号（无服务端进度接口）。
  - 若 `include_progress == false`，则仅在 `record.Played == true` 时入队（只同步「已看完」）。
  - 依据 `range` 筛选有本地对应记录或可匹配到的目标服务器：
    - `all`：所有满足条件的目标服务器。
    - `first`：按 `EffectiveFirstPlayedAt()` 升序，仅回传到最早看过该内容的 1 台目标服。
    - `latest`：按 `LastPlayedAt` 降序，仅回传到最近看过该内容的 1 台目标服（排除当前源服）。
- **防环与幂等**：
  - 为每条回传任务生成幂等键 `idem_key = sha256(target_scope + "|" + canonical_key + "|" + played + "|" + bucket(pos_ticks, 30s))`。
  - 使用独立来源标记 `WriteSource = "cross_server_writeback"`；**凡来源为 `cross_server_writeback` 的更新绝不再触发新一轮回传入队**。
  - 与 `NeedsRestore(targetRec, remoteCandidate)` 协同：目标服已看完或远端进度落后不超过 `PositionToleranceTicks`（30 秒）时直接跳过，避免无意义写请求。
  - **跨服匹配安全**：必须复用 §3.9 收紧后的 `MatchRecordCrossServer`（禁用 PUK、仅 `ConfStrong` 允许自动无人值守写回；`ConfPossible` 只记录为待确认项或跳过，绝不盲写他人服务器）。

#### 3.3.2 持久化异步队列与重试/节流
- 落盘文件：`<数据根>/writeback_queue.json`（通过 `fsx.WriteFileAtomic` 持久化，重启不丢任务）。
- 单任务结构：
  ```go
  type WritebackTask struct {
      TaskID        string      `json:"task_id"`
      IdemKey       string      `json:"idem_key"`
      SourceScope   string      `json:"source_scope"`
      TargetServer  string      `json:"target_server"` // canonical server
      TargetScope   string      `json:"target_scope"`
      RecordID      string      `json:"record_id"`
      Title         string      `json:"title"`
      Played        bool        `json:"played"`
      PositionTicks int64       `json:"position_ticks"`
      RuntimeTicks  *int64      `json:"run_time_ticks,omitempty"`
      State         string      `json:"state"` // pending | running | succeeded | skipped | failed | cancelled
      Attempts      int         `json:"attempts"`
      NextRetryAt   int64       `json:"next_retry_at"` // epoch ms
      LastError     string      `json:"last_error,omitempty"`
      CreatedAt     int64       `json:"created_at"`
      UpdatedAt     int64       `json:"updated_at"`
  }
  ```
- **执行模型**：
  - 单后台 worker + 限流：按目标服务器串行、全局并发 ≤ 2，同一目标服相邻写入间隔 ≥ 500ms。
  - 同 `(target_scope, canonical_key)` 新任务到达时**合并覆盖**队列中尚未执行的旧任务（仅保留最新状态，但 `Played=true` 不被未看完低进度覆盖）。
  - 退避策略：最多重试 5 次（指数退避 `5s → 30s → 2m → 10m → 30m`），401/403/404 视为不可重试并标记 `failed`（附清晰中文原因），网络超时 / 429 / 5xx 允许重试。
  - 结果留痕：仅保留最近 100 条已完成/失败记录供 UI 展示；成功写回后调用 `RecordWritebackResult` 更新本地对应目标记录并置 `LastWriteSource = "cross_server_writeback"`。
- **新增 Bus 命令**：
  - `emby.writebackStatus`：返回 `{enabled, pending, running, succeeded_recent, failed_recent, last_error, items[]}`。
  - `emby.writebackRetry`：参数 `{task_id?}`（空 = 重试全部 `failed` 任务）。
  - `emby.writebackClearFinished`：清理已结束记录（保留 `pending`/`running`）。

---

### 3.4 S-4：统一原子落盘加固与损坏文件备份

**现状问题**：
- `core/history/store.go`、`core/emby/hidden_resume.go`、`core/datasource/favorites.go`、`core/plugin/rt/storage.go` 使用固定 `.tmp` 名且缺少 `Sync()` 与父目录同步；并发或崩溃易相互踩踏或落盘 0 字节。
- `core/datasource/favorites.go` 的 `cmdLinkSwitch` 与 `core/sync/library.go` 的 `calendarDue` 直接 `os.WriteFile` 覆盖写。
- `watch_history.json`、`hidden_resume.json`、`source_favorites.json`、`source_links.json`、`calendar_notified.json`、`secrets.bin` 损坏时静默当空（下次保存彻底覆灭），`kv.json` 损坏备份固定为 `.bad` 会被二次覆写。

**统一方案**：新增 `core/fsx/atomic.go`：

```go
// WriteFileAtomic 严格原子写：
// 1. 确保父目录存在 (0o755)
// 2. os.CreateTemp(dir, ".<base>-*.tmp") 唯一临时文件，显式 Chmod(perm)
// 3. 写入完整字节 + tmp.Sync() + tmp.Close()
// 4. os.Rename(tmpName, path)
// 5. syncDir(dir)（POSIX 执行 dir.Sync()；Windows 为 no-op 并保留错误忽略说明）
// 6. defer 中若未 commit 则删除 tmpName
func WriteFileAtomic(path string, data []byte, perm os.FileMode) error

// BackupCorrupt 将损坏文件重命名为 <path>.bad.<unix_ms>（冲突时追加序号），
// 记录 warn 日志并返回备份路径；绝不覆写既有 .bad 文件。
// 自动保留最近 5 份 .bad.* 备份，防止长期无限堆积。
func BackupCorrupt(path string, reason error) (string, error)
```

**全量覆盖清单**：

| 文件路径 | 写入方 | 权限 | 损坏策略 |
|---|---|---|---|
| `config.json` | `core/config/config.go` | `0600` | 返回 `ErrCorrupt`，**不退回空配置、不自动覆盖**，可选复制只读现场副本 |
| `watch_history.json` | `core/history/store.go` | `0644` | `BackupCorrupt` → 日志 + 事件提示 + 从空表恢复 |
| `hidden_resume.json` | `core/emby/hidden_resume.go` | `0600` | `BackupCorrupt` → 日志 + 从空表恢复 |
| `source_favorites.json` | `core/datasource/favorites.go` | `0644` | `BackupCorrupt` → 日志 + 从空表恢复 |
| `source_links.json` | `core/datasource/favorites.go` | `0644` | `BackupCorrupt` → 日志 + 从空表恢复（修复 `cmdLinkSwitch` 直写） |
| `calendar_notified.json` | `core/sync/library.go` | `0644` | `BackupCorrupt` → 日志 + 从空表恢复（修复 `calendarDue` 直写） |
| `writeback_queue.json` | `core/history/writeback.go` | `0600` | `BackupCorrupt` → 日志 + 从空表恢复 |
| `plugins/<author>/<name>/kv.json` | `core/plugin/rt/storage.go` | `0600` | `BackupCorrupt`（替代固定 `.bad`）→ 从空表恢复 |
| `plugins/<author>/<name>/secrets.bin` | `core/plugin/rt/storage.go` | `0600` | `BackupCorrupt` → **明确记录「主密钥变化或密文损坏」告警**再建空，严禁无声丢密钥 |
| `cloudsync_state.json` | `core/cloudsync/` | `0600` | `BackupCorrupt` → 触发重新拉取与三选一安全校验 |

> **注意**：`os.Rename` 在 Windows 上若目标文件被杀毒/索引软件瞬时占用可能返回 `ERROR_ACCESS_DENIED`，`fsx.WriteFileAtomic` 应内置短退避重试（如 3 次：20ms / 60ms / 150ms）。

---

### 3.5 S-5：统一 `ScopeKey` 规范与旧数据迁移

**现状问题**：
- `core/player/playback.go:361` 与 `core/history/commands.go:60` 使用 `s.Server` 生成 `ScopeKey`，而 `config.SessionOf()` 返回的是 `acc.ActiveLineURL()`（可能是备用线 URL，甚至是 CF 优选生成的 `http://127.0.0.1:<port>` 本地反代地址！）。切线路或开关优选后，同一账号被拆成多个不同 `scope_key`，导致历史分裂、续播失效、隐藏续播失效。
- `core/emby/hidden_resume.go` 使用 `srv + "|" + userID` 并做小写归一化，与 `history.ScopeKey` 的 `server + ":" + userID`（未做小写/去空格归一化）格式不统一。

**统一规范**：
1. 在 `core/config/account.go` 新增稳定身份方法：
   ```go
   // CanonicalServer 返回账号的稳定规范化主键（绝不受 ActiveLineURL 或 CF 本地代理端口影响）。
   func CanonicalServer(raw string) string {
       return strings.TrimRight(strings.ToLower(strings.TrimSpace(raw)), "/")
   }
   ```
2. 在 `core/history/match.go` 固化 `ScopeKey` 与 `CanonicalAccountScope`：
   - `ScopeKey(canonicalServer, userID)` → `CanonicalServer(canonicalServer) + ":" + strings.TrimSpace(userID)`。
   - **禁止**向 `ScopeKey` 传入 `acc.ActiveLineURL()` 或 CF 本地代理地址（`127.0.0.1` / `localhost` 临时端口）。
   - 为 `emby.Session` 增加可选字段 `CanonicalServer string`（内部字段，`json:"-"`），`SessionOf()` 同时填入 `Server = acc.ActiveLineURL()`（请求地址）和 `CanonicalServer = config.CanonicalServer(acc.Server)`（身份主键）；`emby.Session.IdentityServer()` 优先返回 `CanonicalServer`，空时回落 `Resolve(Server)` 还原主键。
   - 播放链路（`core/player/playback.go`、`external.go`）、手动标记（`core/history/commands.go`）、恢复扫描（`core/history/commands.go`）、隐藏续播（`core/emby/hidden_resume.go`）**全部改为使用 `s.IdentityServer()`**。
3. **旧数据无损迁移**（启动时在 `config.Load()` 之后、`history` 与 `hidden_resume` 初始化时执行一次，幂等）：
   - 建立映射表：`for each acc in AccountList`: 把 `acc.Server` 大小写变体及所有 `acc.Lines[i].URL` 映射到 `CanonicalServer(acc.Server)`。
   - 遍历 `watch_history.json`：
     - 将匹配到的备用线/未归一化 `scope_key` 迁到规范 `scope_key`，并重算 `record_id`。
     - 若发生碰撞（同一账号同一内容既有主线记录又有备用线记录）：合并保留 `Played = a.Played || b.Played`、较大 `LastPositionTicks`、较新 `LastPlayedAt`、较早 `FirstPlayedAt`、累加或取较大 `PlayCount`。
     - 对历史残留的 `http://127.0.0.1:<port>:<uid>` 孤儿记录：若无法确定归属账号，保留原状不删除，并在日志中标记。
   - 遍历 `hidden_resume.json`：将旧格式 `srv|uid` 兼容归一化到 `ScopeKey(canonicalServer, uid)`（同时升级读写统一使用 `history.ScopeKey` 格式；合并冲突取较大时间戳）。
   - 迁移前备份原文件为 `.pre-scope-mig.bak`（仅首次不存在时创建）。

---

### 3.6 S-6：观看历史与恢复扫描统一 JSON 契约（Go Core ↔ 全端）

`apps/windows-slint/src/pages/settings.rs` 当前读取的键名（`id` / `item_id` / `name` / `series_name` / `server_name` / `position_secs` / `duration_secs` / `type_` / `updated_at` / `candidates`）与 Go Core 完全不一致，导致观看历史列表空白/错位、恢复扫描恒显示 0 条。

**统一契约**：以 Go Core 为唯一事实源（**不破坏既有字段名，只做增量补充**）：

1. `emby.watchHistoryList` 返回 `[]HistoryListItem`（向后兼容 `Record` 全字段，额外附带只读展示辅助字段以减少各端重复查表）：
   ```json
   {
     "record_id": "https://emby.example:u1:episode:series:tmdb:123:s01:e02",
     "scope_key": "https://emby.example:u1",
     "server_name": "主力 Emby",
     "media_kind": "episode",
     "title": "第 2 集",
     "series_title": "某剧",
     "season_number": 1,
     "episode_number": 2,
     "last_emby_item_id": "456",
     "last_position_ticks": 12000000000,
     "run_time_ticks": 24000000000,
     "played": false,
     "last_played_at": 1760000000000
   }
   ```
   > `server_name` 由 Core 根据 `config.Current().Resolve(ServerFromScope(scope_key))` 填充，来源已移除时回落 `"已移除服务器"` 并附 `removed: true`。各端直接按 `record_id` / `last_emby_item_id` / `title` / `series_title` / `last_position_ticks` / `run_time_ticks` / `last_played_at` / `media_kind` 解析。
2. `emby.watchHistoryScanRestore` 新增支持可选入参 `offset`（默认 `0`）、`limit`（默认 `15`，最大 `50`），返回 `RestoreReport`：
   ```json
   {
     "scanned": 15,
     "total_records": 82,
     "offset": 0,
     "next_offset": 15,
     "truncated": true,
     "auto_restored": 4,
     "prompt_candidates": [ /* RestoreCandidate[] */ ],
     "updated_records": 7,
     "errors": []
   }
   ```
   各端 UI 必须展示：已扫描/总数、自动恢复数、**截断提示与「继续扫描下一批」按钮**、失败错误列表、以及**`prompt_candidates` 逐条确认弹窗**（调 `emby.watchHistoryRestoreCandidate`）。

---

### 3.7 S-8：并发锁与读写一致性加固

| 模块 | 现有竞态缺陷 | 加固方案 |
|---|---|---|
| `core/config/config.go` | `Current()` 返回裸指针 `*AppConfig`，各包直接读写字段且 `Save()` 无锁并发写同一 `c` 与 `unknown` | 为 `AppConfig` 增加实例级 `mu sync.RWMutex`；新增 `config.Update(fn func(*AppConfig) error) error`（持写锁修改并原子落盘）与 `config.Snapshot() AppConfig`（深拷贝只读快照）；`Save()` 内部持读锁序列化、`writeMu` 串行落盘（确保不会后写旧快照覆盖新快照）。 |
| `core/sync/sync.go` | `Load()` / `Save()` 裸读/裸写 `c.SyncTrakt` / `c.SyncBangumi`，与 `prefs.setPrefs` / `account.*` 并发易丢写或触发 `-race` | 改为经 `config.Snapshot()` 读、`config.Update(...)` 写；返回副本指针，严禁调用方原地修改内部状态。 |
| `core/sync/bangumi.go` | `bangumiUserKey` 直接改写传入指针 `a.UserID`/`a.Username` 并调 `Save("bangumi", a)`，并发刷新时会回写过期 Token | `bangumiUserKey` 返回 `(uid string)`，落盘时必须在 `config.Update` 内重新读取最新 `SyncBangumi`，仅当 `AccessToken` 仍一致且 `UserID` 为空时才补填元数据，**严禁整对象覆盖 Token**。 |
| `core/history/store.go` | `Capture()` 在 `writeMu` 外调用 `LoadScope` + `shouldPersist` + 构造 `rec`，再单独进 `SaveRecord`；双协程并发会互相吞更新、`play_count` 丢失 | 将 `Capture()` 的「读文档 → 查既有 → 节流判定 → 计算 `playCount`/`firstAt` → 替换/追加 → 写盘」合并为 `writeMu` 保护下的单个临界区；`RecordWritebackResult` 同样在 `writeMu` 内执行读-改-写，避免覆盖播放中最新进度。 |
| `core/datasource/favorites.go` | `mergeLinked` 未持 `favMu` 直接读 `linkFile()`，与 `cmdLinkSwitch` 并发 | `mergeLinked` 读文件统一加 `favMu`（后续 `fsx.WriteFileAtomic` 兜底），改为 `RLock/Lock`。 |
| `core/sync/library.go` | `calendarDue` 无锁读写 `calendar_notified.json` | 增加包级 `notifiedMu sync.Mutex` 并改走 `fsx.WriteFileAtomic`。 |

---

### 3.8 S-9：备份导入安全改造

**现状问题**：
- `core/config/backup.go` 中 `backupSettings.CompanionEnabled` 是值类型 `bool`：备份缺该键时反序列化为 `false`，导入会静默关掉电视扫码遥控。
- `assign()` 只判 `len(src) > 0`，传入 JSON `null`（4 字节）会清空现有 `Prefs`/`Proxy`/`DanmakuSources`/`SyncTrakt`/`SyncBangumi`。
- `MergeAccounts()` 直接丢弃旧账号并用 `incoming` 替换（冲掉用户本地已编辑的名称、备注、图标、备用线路、`active_line`、`allow_insecure_tls` 与 `uhd_mode` 等 `rest` 键），且新项追加到末尾导致 `c.Active` 下标指向错误服务器！
- Windows Slint `import_backup_file` 直接导入无预览；Android Mobile `openBackup` 调完 `backupPreview` 后不弹确认框直接调 `backupImport`。

**改造方案**：
1. **设置段指针化与 `null` 过滤**（`core/config/backup.go`）：
   ```go
   type backupSettings struct {
       Theme            *string         `json:"theme,omitempty"`
       CompanionEnabled *bool           `json:"companion_enabled,omitempty"`
       Prefs            json.RawMessage `json:"prefs,omitempty"`
       DanmakuSources   json.RawMessage `json:"danmaku_sources,omitempty"`
       Proxy            json.RawMessage `json:"proxy,omitempty"`
       SyncTrakt        json.RawMessage `json:"sync_trakt,omitempty"`
       SyncBangumi      json.RawMessage `json:"sync_bangumi,omitempty"`
   }
   ```
   - 辅助函数 `isNonEmptyJSON(raw json.RawMessage) bool`：去空白后非空且不等于 `"null"`。
   - **偏好段级合并**：`st.Prefs` 导入时改为在现有 `c.Prefs` 的 JSON map 上逐键 merge（而非整块替换），保留导入文件中不存在的新键与本机状态（如 `theme_failed`、`last_exe_path`、`update_auto_check_optin` 若未显式携带则不动）；再执行 `dropDeadPaths`。
   - **细粒度导入选项**：`prefs.backupImport` 与 `ApplyBackup` 支持可选参数 `sections` 对象（向后兼容旧的 `accounts`/`settings` 布尔）：
     `sections: { accounts, prefs, danmaku_sources, proxy, sync_accounts, companion, theme }`（未传时随 `accounts`/`settings` 默认值）。
   - `BackupPreview` 增补：`has_accounts`, `account_names`（最多前 10 个脱敏显示名，不含 Token）, `has_prefs`, `has_danmaku`, `has_proxy`, `has_sync_accounts`, `has_companion`, `has_theme`, `warnings[]`。
2. **账号安全合并与 `c.Active` 锚定**（`core/config/transfer.go`）：
   - `MergeAccounts(existing, incoming []Account) []Account` 改为**原位合并**：
     - 以 `CanonicalServer(a.Server)` 为匹配键（消除大小写/尾斜杠重复）。
     - 若同服已存在：**保持原索引位置**，仅用 `incoming` 中非空的新凭据（`Token`/`UserID`/`UserName`/`Password`）更新；`Name`/`Remark`/`IconURL`/`AllowInsecureTLS`/`ActiveLine` 若本地已有用户编辑则默认保留（仅当本地为空时补齐）；`Lines` 执行**按归一化 URL 并集只增不删合并**；`rest`（含 `uhd_mode`、`source_kind`、`source`）按**键级合并**，`incoming` 缺失的键（例如旧备份没有 `uhd_mode`）绝不抹掉本地值！
     - 若为新服务器：追加到末尾。
   - `ApplyBackup` 与 `prefs.configImportQr` 在合并前记录 `activeServer := CanonicalServer(activeAcc.Server)`，合并后按 `activeServer` 重算 `c.Active` 下标；仅当此前 `c.Active == nil` 且合并后列表非空时才指向 `0`。
3. **全端强制「先预览后确认」弹窗**：
   - Slint、Android Mobile、Android TV 任何导入入口（`.lpbak`、`.txt`、`LPSYNC1:` 口令）**必须**先调 `prefs.backupPreview`，弹出包含来源端、导出时间、账号数量与名称预览、将要恢复的各段细粒度复选框、覆盖策略提示的确认框，用户点击「确认合并导入」后才允许调用 `prefs.backupImport`。

---

### 3.9 S-10：修复跨服续播匹配误判

**现状问题**：
1. `core/history/match.go` 的 `MatchRecordToCandidate()` 无条件比较 `PresentationUniqueKey`（PUK），而 `crossServerTicks()` 和跨服 `ScanRestore()` 调用的正是它！不同 Emby 服务器的 PUK 可能撞车（甚至同为模板库或简短数字）。
2. `titlesCloseEnough(l, r)` 使用朴素 `strings.Contains(l, r) || strings.Contains(r, l)`；当 `unique=true` 时，片名 `"A"`、`"她"`、`"up"`、`"it"` 等短片名会与任何含该字符的电影配对并被提升至 `ConfPossible`（而 `ConfPossible.IsTrusted() == true`），直接导致跨服串片续播！

**改造方案**：
1. **跨服严禁 PUK**：
   - 将 `MatchRecordToCandidate` 改为显式区分同服与跨服：`MatchRecordToCandidate(record, candidate, seriesTmdbID, uniqueCandidate, sameServer bool)`，同时提供语义清晰的包装函数 `MatchRecordSameServer(...)` 和 `MatchRecordCrossServer(...)`。
   - `sameServer == false`（跨服续播 `crossServerTicks`、跨服回传 `writeback`、换服恢复 `ScanRestore` 当 `ServerFromScope(record.ScopeKey) != targetCanonicalServer`）时，**完全跳过 PUK 比较**，与 `MatchCandidates()` 行为一致。
2. **收紧 `titlesCloseEnough` 模糊匹配**：
   - 完全相等（`l == r`）直接为真。
   - 包含匹配（`strings.Contains`）必须同时满足：
     - 较短串按 rune 计数（中文按字符、英文按单词/字符）：纯 CJK 至少 **3 个汉字**（或 2 个汉字且长度比 `minLen/maxLen >= 0.6`），纯 ASCII 至少 **5 个字符**且命中**完整单词边界**（如 `"dune"` 不匹配 `"fortune"`）。
     - 长度比例门槛：`float64(shortRunes) / float64(longRunes) >= 0.55`（避免 `"love"` 匹配 `"love actually in paris"`）。
     - 若双方均有 `Year` 且不相等（差值 > 1），`closeTitle` 直接判 false。
3. **跨服续播置信度收紧**：
   - `matchMovie` 中：`case closeTitle && unique` 若**没有 `sameYear` 且没有 `samePathStem`**，最高只给 `ConfWeak`（不再直接升为 `ConfPossible` 触发自动跨服续播）；只有 `sameTitle && sameYear` 或 `sameTmdb` 或 `closeTitle && sameYear && samePathStem` 才允许 `IsTrusted()`。
   - `crossServerTicks` 与 `writeback` 严格只接受 `sameServer == false` 下的 `ConfStrong` /（仅续播可选）`ConfPossible`；自动跨服回传写他人服务器**仅认 `ConfStrong`**。

---

### 3.10 S-11：核心安全加固

#### 3.10.1 插件主密钥保护（Android / Linux / macOS）
- 现状：`core/plugin/rt/protect_windows.go` 已用 Windows DPAPI；`protect_other.go` 为明文透传。
- **Android 方案（推荐，硬件级保护）**：
  - 在 `apps/android/shared` 实现 `KeystoreMasterKeyHelper`（使用 `AndroidKeyStore` 中的 `AES/GCM/NoPadding` 256-bit 不可导出密钥，alias = `linplayer_plugin_master_v1`）。
  - 在 `core/ffi` 新增启动期注册的回调接口（类似宿主函数桥）：`protect(plain []byte) ([]byte, error)` / `unprotect(blob []byte) ([]byte, error)`，由 Kotlin 在 `lp_init` 之前注入；Core 的 `protect_android.go`（`//go:build android`）调用该回调包裹 `.key`（存储格式：`[4B magic "LPK2"][12B IV][ciphertext+tag]`）。
  - 若旧 `.key` 是明文（无 magic），首次成功读取后自动使用 Android Keystore 重新封装落盘。
- **Linux / macOS 方案**：
  - `protect_darwin.go`：预留 Keychain（Security.framework `SecItemAdd`/`SecItemCopyMatching`）封装。
  - `protect_linux.go`：优先调用 D-Bus Secret Service（`org.freedesktop.secrets`）；无桌面 keyring（如 headless / 最小化容器）时退回设备绑定派生密钥（HKDF-SHA256 from 随机安装盐 + machine-id/UID，magic `"LPK1"`），并在诊断信息与开发者面板明确标注 `keystore_level: "hardware" | "os_keyring" | "software_fallback"`。
  - 严禁静默覆盖未识别 magic 的 `.key`（走 `BackupCorrupt` + 显式错误）。

#### 3.10.2 `sync.*Account` 接口脱敏（Token 不出 Core）
- 在 `core/sync/sync.go` 定义对外公共 DTO：
  ```go
  // PublicAccount 面向 UI/Bus 的脱敏同步账号信息。绝不包含任何令牌字段。
  type PublicAccount struct {
      Service     string  `json:"service"` // trakt | bangumi
      Connected   bool    `json:"connected"`
      Username    *string `json:"username,omitempty"`
      UserID      *string `json:"user_id,omitempty"`
      ExpiresAt   *int64  `json:"expires_at,omitempty"`
      NeedsReauth bool    `json:"needs_reauth"`
      HasRefresh  bool    `json:"has_refresh"`
  }
  ```
- 修改 `sync.traktAccount`、`sync.bangumiAccount`、`sync.traktPoll`（`TraktPollResult`）、`sync.bangumiExchange`、`sync.bangumiLoginToken`：**全部返回 `PublicAccount`（或其内嵌）**，禁止将 `AccessToken`、`RefreshToken` 序列化到 Bus 响应。

#### 3.10.3 `DecodeTransfer` 解压上限保护（防 Zip Bomb）
- 在 `core/config/transfer.go` 新增常量：
  - `maxTransferRawBase64Bytes = 4 << 20`（4 MiB，前置拒收超大输入）
  - `maxTransferUncompressedBytes = 8 << 20`（8 MiB）
  - `maxBackupFileBytes = 16 << 20`（16 MiB，`backupBytes` 读盘前检查 `os.Stat` 大小）
- 解压读取改为：
  ```go
  lr := io.LimitReader(zr, maxTransferUncompressedBytes+1)
  jsonb, err := io.ReadAll(lr)
  if err != nil {
      return nil, fmt.Errorf("载荷解压失败")
  }
  if len(jsonb) > maxTransferUncompressedBytes {
      return nil, fmt.Errorf("载荷解压后超过安全上限（8MB）")
  }
  ```

#### 3.10.4 `core/sync/proxyreq.go` 路径穿越拦截
- 现有代码仅检查 `strings.Contains(p, "://")` 与前缀 `/`，可被 `//evil.com/...`、`/../other`、`/\%2e%2e/`、控制字符绕过或污染上游路径。
- 在 `ProxyRequest` 中增加严格校验 `sanitizeProxyPath(service, rawPath string) (string, error)`：
  1. 拒绝空串、含 `\r`/`\n`/`\x00`/其他控制字符、含 `\`、含 `://` 或以 `//` 开头。
  2. 用 `url.ParseRequestURI(p)` 解析：要求 `u.Scheme == ""`、`u.Host == ""`、`u.Opaque == ""`、`u.User == nil`。
  3. 对 `u.Path` 和 `url.PathUnescape(u.Path)` 同时检查：不得包含 `..` 路径段，不得解码出 `\` 或控制字符。
  4. `cleaned := path.Clean("/" + u.Path)`，并按服务校验路径前缀白名单：
     - `trakt`：允许 `/users/`, `/scrobble/`, `/sync/`, `/calendars/`, `/shows/`, `/movies/`, `/search/`
     - `bangumi`：允许 `/v0/me`, `/v0/users/`, `/v0/subjects/`, `/v0/episodes/`, `/calendar`
  5. 拼装请求时以解析后的 `baseURL.ResolveReference(...)` 生成并断言最终 `req.URL.Scheme == baseURL.Scheme && req.URL.Host == baseURL.Host`。

---

### 3.11 同步修齐的小问题与杂问题

1. **`ScanRestore` 分页与截断提示**（`core/history/restore.go`）：
   - `ScanRestore` 支持 `offset` / `limit`（默认 15、上限 50），返回 `total_records`、`next_offset`、`truncated`；消除 `RestoreOne` 与末尾 `pending` 的重复写盘。
2. **Bangumi `collections` 分页拉取**（`core/sync/bangumi.go`）：
   - `BangumiCalendar` 拉取在看动画时，按 `limit=50&offset=0,50,100...` 循环分页，依据响应 `total` 结束（设安全上限如 `maxPages = 20`，即 1000 条），避免追番超 50 部的用户漏掉日历提醒。
3. **Bangumi `broadcastIndex` 可重试**（`core/sync/bangumi.go`）：
   - 废除永久冻结的 `sync.Once`；改为 `bcastMu sync.Mutex` + `bcastLoaded bool` + `bcastRetryAfter time.Time`：失败后冷却 10 分钟即可自动重试，成功或命中有效本地缓存（< 7 天）后才置 `bcastLoaded = true`；缓存落盘改走 `fsx.WriteFileAtomic`。
4. **Trakt 轮询取消、退避与防重入**：
   - Slint 端引入 `AtomicU64` generation token（重新发起授权或离开页面/断开时递增，旧轮询自动退出）；增加 `slowDown` 动态退避（`interval += 5s`，上限 `30s`）；单次会话最大有效期取服务端 `expires_in`（上限 600s）；超时后清空 `pref_trakt_code_hint` 并弹 Toast 提示重试。
   - Android Mobile 与 TV 保持 `LaunchedEffect` 生命周期自动取消 + `slowDown` 退避 + 显式取消按钮 + `expires_in` 截止判定。
5. **UHD 隐藏续播时钟偏移处理**（`core/uhd/adapter.go`）：
   - 在 `uhd.Client` 响应拦截中读取 HTTP `Date` 响应头，维护按 server 的平滑时钟偏移 `clockOffsetSec`（客户端 UTC 与服务端 UTC 差值）。
   - `unhideIfPlayedAfterHidden` 比较时统一将服务端 `LastPlayedAt` 转换到客户端时间轴（`ts.Unix() - clockOffsetSec > hiddenAt + 5`），避免设备时间慢于/快于服务器导致「刚隐藏就立刻重新出现」或「重新播了也取消不了隐藏」。
6. **`uhd-builtin` 弹幕源生命周期清理**（`core/uhd/adapter.go`、`core/account/account.go`）：
   - **不再将带 Token 的 `uhd-builtin` 写入 `danmaku_sources.json`**：运行时完全通过已有的 `danmaku.ExtraSourcesFunc` 动态提供（仅在当前活跃账号为 UHD 时生效）。
   - 废弃 `SyncDanmuSource` 的写盘行为；启动迁移时自动清除用户 `config.json` `danmaku_sources` 里残留的 `id == "uhd-builtin"` 条目（先在内存过滤并落盘）。
   - `AppConfig.Remove(serverID)` 同步清理：`PrefetchServers`、`PrefetchLines`（属于该账号的线路 URL）、`HideCollectionServers`、`CFPinnedLines`（属于该账号的线路 URL）。
7. **各端默认值对齐**：
   - `cross_server_resume`：全端默认值统一为 **`false`**（修正 Slint `settings.rs:2020` 误用 `true`）。
   - `cross_server_writeback_progress`：全端默认值统一为 **`true`**（修正 Slint `settings.rs:2034` 误用 `false`）。

---

## 4. WebDAV 云端自动同步详细设计（对接 SPEC 13）

新增独立包 `core/cloudsync/`，严格落实 [13-storage-sync.md](file:///d:/WorkProgram/Linplayer/docs/plugin-system/spec/13-storage-sync.md) §13.2 的同步边界。

### 4.1 同步范围矩阵

| 数据域 | 云端文件 | 是否同步 | 加密策略 | 说明 / 排除项 |
|---|---|---|---|---|
| **服务器账号表** | `accounts.enc` | ✅ 默认可选（用户开关，默认**关**） | **强制 E2EE** | 含 Emby/UHD/浏览型源与线路；不含 `active`、不含 `device_id` |
| **全局偏好设置** | `prefs.enc` | ✅ 默认开 | **E2EE** | **排除**本机绝对路径（`ui_font`、`screenshot_dir`、`external_player`）、窗口尺寸（`window_w`/`h`/`max`）、`last_exe_path`、`theme_failed`、`dev_mode`；**默认排除** `ai_translate.api_key` 与 `calendar_unlock_order`（仅用户显式开启「同步敏感凭据」时进 E2EE 包） |
| **代理与第三方账号** | `credentials.enc` | ⚠️ 默认**关**（需显式开启） | **强制 E2EE** | 含代理配置（含账密）、Trakt/Bangumi Token；未开启时绝不上传 |
| **弹幕源（自定义）** | `danmaku_sources.enc` | ✅ 默认开 | **E2EE** | **排除** `uhd-builtin` 动态源 |
| **观看记录与进度** | `history.enc` | ✅ 默认开 | **E2EE** | 含 Emby/UHD/数据源记录（`SourceRef`），使用 §3.5 规范化 `ScopeKey` |
| **数据源收藏与换源链路** | `sources.enc` | ✅ 默认开 | **E2EE** | `source_favorites.json` + `source_links.json` |
| **隐藏续播屏蔽表** | `hidden_resume.enc` | ✅ 默认开 | **E2EE** | 规范化 `ScopeKey` 作用域 |
| **搜索历史** | `prefs.enc`（独立键） | ✅ 默认开 | **E2EE** | 上限 50 条（D339） |
| **TVBox 订阅与源列表设置** | `tvbox.enc` | ✅ 默认开 | **E2EE** | 勾选、排序/隐藏、允许聚合、手改 host；**不同步**解析接口列表 |
| **已装插件清单** | `plugins/manifest.json` | ✅ 默认开 | **E2EE**（可选） | 仅 id + 来源 + 版本；另一端提示「是否安装这 N 个插件」，不支持平台跳过；**不同步**启用状态与接管位选择 |
| **插件 KV 与 `data/`** | `plugins/kv/<id>.enc`、`plugins/data/<id>/*.enc` | ✅ 默认开 | **E2EE** | KV 按键记修改时间；单文件上限 20MB |
| **插件密钥区 (`secrets.bin`)** | — | ❌ **永不同步** | — | 严格遵循 SPEC 13.2，每设备独立保护 |
| **插件 `cache/` / 图片缓存 / 预取缓存** | — | ❌ **永不同步** | — | 临时数据 |
| **本机身份 `device_id` / `active` / `companion_enabled`** | — | ❌ **永不同步** | — | 避免设备互相踢会话、避免桌面与电视互相覆盖遥控开关 |

### 4.2 云端目录与文件布局

```text
<WebDAV Base URL>/linplayer-sync/v1/
├── manifest.json                 # 根索引：schema_version、kdf 参数、key_check、各分片 revision/sha256/updated_at、writers
├── devices/
│   └── <device_id>.json          # 设备元信息（名称、平台、app_version、last_sync_at；仅用于展示，不含凭据）
├── blobs/
│   ├── accounts.enc              # 账号记录（按 canonical server 为 key + _ts + tombstone）
│   ├── prefs.enc                 # 偏好键值对（按 key 记 _ts + tombstone）
│   ├── credentials.enc           # [可选] 代理账密、Trakt/Bangumi Token、AI Key、订单号
│   ├── danmaku_sources.enc       # 自定义弹幕源（按 id 合并）
│   ├── history.enc               # 观看记录（按 record_id 合并 + tombstone）
│   ├── sources.enc               # 数据源收藏（按 server+item）+ 换源链路（集合并集 + tombstone）
│   ├── hidden_resume.enc         # 隐藏续播（按 scope+key 合并 + tombstone）
│   ├── tvbox.enc                 # TVBox 订阅与源列表设置
│   └── tombstones.enc            # 跨分片集中 tombstone 归档索引（GC 窗口 90 天）
└── plugins/
    ├── manifest.enc              # 已装插件清单
    ├── kv/
    │   └── <safe_plugin_id>.enc  # 按插件分片，避免一个大插件拖慢全量
    └── data/
        └── <safe_plugin_id>/
            └── <sha256_path>.enc # 私有 data 文件（密文头含原始相对路径校验）
```

**`manifest.json` 示例**：
```json
{
  "schema_version": 1,
  "min_compatible_schema": 1,
  "encryption": {
    "alg": "aes-256-gcm",
    "kdf": "argon2id",
    "kdf_params": { "time": 2, "memory_kb": 65536, "threads": 2 },
    "salt_b64": "...",
    "key_check_b64": "..."
  },
  "revision": 42,
  "updated_at_ms": 1760000000000,
  "updated_by": "device-uuid",
  "blobs": {
    "prefs": { "sha256": "...", "bytes": 4120, "hlc": "1760000000000:0001:devA", "updated_at_ms": 1760000000000 },
    "history": { "sha256": "...", "bytes": 38900, "hlc": "1760000000100:0002:devA", "updated_at_ms": 1760000000100 }
  }
}
```
> 兼容说明：若目标 WebDAV 是低内存环境或用户未配置独立加密口令，**首次启用时必须引导用户设置「同步加密口令」**（不支持明文上传账号/凭据域）；`memory_kb` 默认 `65536`（64MB，Android TV 兼容）。

### 4.3 端到端加密（E2EE）方案

- **零知识原则**：同步口令**绝不**上传到 WebDAV，本机持久化使用 DPAPI / Android Keystore / OS Keyring（复用 `core/plugin/rt` 的 `protect`/`unprotect` 能力，抽离至 `core/keystore/`）。
- **密钥派生**：
  1. 首次创建云端库生成 16B 随机 `salt`。
  2. 主密钥：`MK = Argon2id(passphrase, salt, time=2, memory=64MiB, threads=2, len=32)`。
  3. 域隔离校验与加密子密钥（HKDF-SHA256）：
     - `key_check = HMAC-SHA256(MK, "linplayer-sync-key-check-v1")`（存入 `manifest.json`，用于输入口令后立即判断对错，不暴露口令）。
     - `blobKey(name) = HKDF-Expand(MK, "linplayer-sync-v1/blob/" + name, 32)`（每分片独立子密钥）。
- **AEAD 封装格式**（所有 `.enc` 文件）：
  ```text
  [4B magic "LPE1"][1B version=1][12B random nonce][AES-256-GCM ciphertext + 16B tag]
  AAD = "LPE1|schema=" + schema_version + "|blob=" + blob_name
  ```
  篡改路径、替换分片或回放其他分片密文都会导致 GCM 验签失败，绝不静默接受。
- **口令更换流程**：支持本地重加密（全量拉取 → 用新口令+新 salt 生成新 `MK` → 逐分片重加密上传 → 带 ETag 原子更新 `manifest.json`）。

### 4.4 时间戳、HLC 与 Tombstone（防删除复活）

1. **混合逻辑时钟（HLC）**：每条记录/键携带 `hlc = "<wall_ms_13d>:<counter_4d>:<device_id_short>"` 字符串，全序比较（先比物理毫秒，再比逻辑计数，最后比设备 ID），消除两台设备相差几秒时钟漂移导致的抖动覆盖。
2. **Envelope 通用结构**：
   ```json
   {
     "entries": {
       "<key>": {
         "hlc": "1760000000000:0001:a1b2c3",
         "deleted": false,
         "value": { ... }
       }
     }
   }
   ```
   - 删除操作（删账号、删观看记录、取消收藏、移除弹幕源、删插件 KV、取消隐藏续播）**不直接抹掉键**，而是写入 `deleted: true, value: null` 且推进 `hlc`。
   - **合并规则**（按 key 独立比较）：
     - 仅一侧存在：保留该侧（含 tombstone）。
     - 两侧均存在：`hlc` 大者胜；若 `deleted` 在较新侧为 `true`，则本地也执行删除（彻底杜绝「A 端删了、B 端离线同步又把它复活」）。
     - `history` 特殊平局/进度保护：两侧均未删除且物理时间相差在 60s 内时，`Played=true` 优先于 `false`；均未看完时取较大 `LastPositionTicks`。
     - `source_links`：按 `from#to` 边做集合并集，支持边级 tombstone。
3. **Tombstone GC**：仅清理 `age > 90 天` 且所有已知活跃设备 `last_sync_at` 均晚于该 tombstone 的墓碑记录，避免无限膨胀；长期离线（> 90 天）设备重连时自动提示「检测到长期未同步，建议按云端为准」。

### 4.5 同步触发时机与冲突解决

#### 4.5.1 触发时机
- **启动同步**：应用启动完成 `config.Load` 后延迟 **3 秒**执行一次轻量检查（仅 `GET manifest.json` + 比对 ETag/revision）。
- **变更防抖**：本地修改配置/账号/历史/收藏/隐藏续播/插件 KV 时，发送脏分片信号，防抖 **5 秒**（批量合并）后推送变更分片。
- **播放期抑制**：视频播放过程中不频繁上传 `history.enc`（停播、暂停、切集或间隔 ≥ 5 分钟才推一次）。
- **手动立即同步**：设置页点击「立即同步」无视节流立即执行全量双向同步。
- **后台周期节流**：前台运行每 **15 分钟**检查一次；移动端可选「仅 Wi-Fi 自动同步」（默认开，节省流量）。
- **网络错误退避**：连续失败按 `30s → 2m → 10m → 30m` 退避，恢复联网立即重置。
- **强制复用软件全局代理（含 TV 内置 Mihomo）**：`core/cloudsync` 的全部 WebDAV 请求以及 `core/sync` 的 CF OAuth Proxy / Trakt / Bangumi 请求，一律复用 `httpx.Client()`（严禁自建 `&http.Client{}`）；当 TV 或其他端开启 HTTP/SOCKS5 或内置 Mihomo 代理时自动走代理出站，且代理开关/节点切换后立即可重置退避计时器，保障直连 CF / 海外 WebDAV 不佳地区的稳定同步。

#### 4.5.2 ETag 乐观锁与并发防覆盖
1. 拉取远端 `manifest.json`，记录响应头 `ETag` 与本地 `last_manifest_etag`。
2. 若远端 `revision == local_revision` 且本地无脏分片 → 结束（零多余下载）。
3. 若远端有更新 → 仅下载 `sha256` 发生变化的 `.enc` 分片 → 本地解密 → **按 key 执行 HLC 合并** → 生成合并后分片。
4. 若有需要上传的分片：
   - 先上传新分片至临时路径或覆盖内容寻址分片；
   - 再以 `PUT manifest.json` 附带 `If-Match: <remote_etag>` 原子提交；
   - **若返回 `412 Precondition Failed`**（另一台设备并发抢先写入）：重新拉取最新 `manifest.json` 和变化分片，重新合并后重试（最多 3 次）。
   - 对不支持 `If-Match` 的简陋 WebDAV 服务器：退化为 `manifest` 写前 `HEAD`/`GET` 二次校验并在上传后回读验证 `updated_by` + `revision`，若检测到竞争则重新合并，同时在同步状态中提示 `"server_etag_unsupported"`。

#### 4.5.3 首次接入三选一强制引导（严禁空状态覆写云端）
当本地首次接入一个**已存在 `linplayer-sync/v1/manifest.json`** 的 WebDAV 目录时，**严禁自动双向合并或推送**，必须返回 `state: "needs_initial_choice"` 并提供远端摘要（账号数、历史条数、偏好更新时间、设备数），由用户强制三选一：
1. **合并两端（推荐）**：拉取云端与本地按 HLC 合并后写回两端。
2. **以云端为准（新设备推荐）**：先将本地现有数据快照备份到 `<数据根>/backups/pre-cloudsync-<ts>/`，再用云端覆盖本地。
3. **以本地为准（覆盖云端）**：要求二次确认，将云端旧 `manifest` 归档为 `manifest.bak.<ts>.json`，再用本地全量推送。

> 若本地配置为空（账号数 = 0 且历史数 = 0）且云端非空，UI 应默认高亮「以云端为准」，并禁用误点「以本地为准」的单步确认。

### 4.6 同步状态机

```mermaid
stateDiagram-v2
    [*] --> Disabled
    Disabled --> NeedsInitialChoice: 配置 WebDAV 且检测到远端已有库
    Disabled --> Idle: 配置 WebDAV 且初始化新库
    NeedsInitialChoice --> Syncing: 用户选择 合并 / 云端为准 / 本地为准
    Idle --> Checking: 启动 / 手动 / 周期 / 变更防抖
    Checking --> Idle: 远端无变化且本地无脏
    Checking --> Merging: 存在远端更新或本地脏分片
    Merging --> Uploading: 生成变更密文分片
    Uploading --> Checking: 412 ETag 冲突 (<=3 次)
    Uploading --> Idle: 提交成功
    Checking --> Error: 网络/鉴权/解密失败
    Merging --> Error: 口令错误或 Schema 过高
    Uploading --> Error: 空间不足/权限/重试耗尽
    Error --> Checking: 手动重试或退避到期
```

### 4.7 统一 Bus 命令契约（`sync.webdav*`）

| 命令 | 参数 | 返回 / 行为 |
|---|---|---|
| `sync.webdavGetConfig` | — | `{enabled, endpoint, username, has_password, has_passphrase, wifi_only, scopes, last_sync_at, last_state, last_error, etag_supported}`（**绝不返回密码与加密口令**） |
| `sync.webdavSetConfig` | `{enabled, endpoint, username, password?, passphrase?, wifi_only?, scopes?}` | 校验 HTTPS（非局域网 HTTP 告警）、加密存储密码与口令至系统密钥库 |
| `sync.webdavTest` | `{endpoint, username, password?}` | 执行 `PROPFIND` 校验连通性与读写权限，探测 `manifest.json` 是否存在及 `ETag` 支持情况；返回摘要供「三选一引导」使用 |
| `sync.webdavResolveInitial` | `{mode: "merge"|"pull_overwrite"|"push_overwrite"}` | 处理首次接入冲突并执行首轮同步 |
| `sync.webdavSyncNow` | `{force_full?: bool}` | 立即触发一轮同步，返回最新 `SyncStatus` |
| `sync.webdavStatus` | — | 当前状态机状态、最近同步结果、各分片同步时间、失败原因与待处理插件安装建议列表 |
| `sync.webdavChangePassphrase` | `{old_passphrase, new_passphrase}` | 验证旧口令并重加密全量云端分片 |
| `sync.webdavDisable` | `{wipe_local_state?: bool}` | 关闭同步并停止后台定时器（保留云端与本地数据） |

同步过程向 Bus 推送事件 `cloudsync.status`（节流），各端无需轮询。

---

## 5. 插件与播放器事件打通设计

### 5.1 `core/plugin/events.go` 生命周期修复

**现状缺陷**：
1. 用户停止播放后 `player.status` 中 `item_id` 变空且 `position` 归 `0`，`onPlayerStatus` 用当前 `s.Position`（0）发出 `player.end`，导致 Trakt scrobble 停播上报 0%、Bangumi 永远达不到标记阈值。
2. 自然播完时先 `eof: false -> true` 发一次 `player.end`（100%），随后清空 `item_id` 时 `started: true -> false` **再发一次 `player.end`**（0%），二次覆盖把刚标完的 100% 冲成 0%。
3. 切集（`now.itemID != prev.itemID`）只发了 `player.episodeChange`，没有为上一集补发 `player.end`。

**修复方案**：在 `evLast` (`playerSnapshot`) 中新增字段：
```go
type playerSnapshot struct {
    itemID       string
    position     float64 // 最后一次有效位置（仅在 itemID 非空且 >= 0 时更新）
    duration     float64 // 最后一次有效时长（> 0 时更新）
    paused       bool
    eof          bool
    endEmitted   bool    // 本次播放会话是否已经发出过 player.end（严格防双发）
    buffering    bool
    started      bool
}
```
状态转移规则：
- **`started && !prev.started`**：重置 `endEmitted = false`，记录 `position/duration`，发送 `player.start`。
- **`started && prev.started && now.itemID != prev.itemID`**（切集）：
  1. 若 `!prev.endEmitted`，先用 `prev.itemID` + `prev.position` + `prev.duration` 发送 `player.end`（`reason: "switch"`）。
  2. 重置 `endEmitted = false`，用新条目发送 `player.episodeChange` 与 `player.start`（或统一约定插件收到 `episodeChange` 即视为新集开始，不双发 `start`）。
- **`now.eof && !prev.eof && !prev.endEmitted`**：置 `endEmitted = true`，用 `now.itemID` + `max(s.Position, s.Duration)`（`s.Duration > 0` 时）发送 `player.end`（`reason: "eof"`）。
- **`!now.started && prev.started`**（停播）：
  - 若 `prev.endEmitted == true`：**忽略，严禁双发！**
  - 否则置 `endEmitted = true`，用 `prev.itemID` + `prev.position`（非零最后有效位置，避免停播瞬间的 0）+ `prev.duration` 发送 `player.end`（`reason: prev.eof ? "eof" : "stop"`）。
- 若播放期间持续收到 `s.Duration > 0`，更新 `now.duration`；停播后 `s.Position == 0` 且此前 `prev.position > 0` 时保留 `prev.position`。

### 5.2 `plugins/sync` 插件修复（`src/main.tsx` / `src/sync.ts`）

1. **修复 seek 0 秒与 0% 误回退**：
   - 现状：`const p = Number(np && np.positionSec) || (st && st.position) || 0`（`0` 是 falsy，会回退到旧的 `st.position`！）。
   - 修复：统一工具函数 `pickNumber(primary: unknown, fallback: unknown): number`：
     ```ts
     function pickNumber(a: unknown, b: unknown): number {
       if (typeof a === 'number' && Number.isFinite(a) && a >= 0) return a
       if (typeof b === 'number' && Number.isFinite(b) && b >= 0) return b
       return 0
     }
     ```
2. **补发与去重**：
   - `player.episodeChange` 回调确保按新条目重新 `scrobbleStart(np)`（Core 侧已先补发旧集 `player.end`）。
   - `onEnd(np)` 中增加短期幂等去重（同一 `item.id` 3 秒内忽略重复 `end`），作为 Core 状态机的双保险。
   - 仅当 `item.externalIds` 或记忆表命中有效外部 ID 时调用上游，避免空请求噪音。
3. **Bangumi 单集标记完善**：
   - 严格保持「先 `POST /v0/users/-/collections/{subject}` 设在看（若尚未在看/看过，避免把已看过降级为在看！）→ 再 `PUT /v0/users/-/collections/-/episodes/{ep}` 标看过」。
   - 先查一次 `GET /v0/users/-/collections/{subject}`：若已为 `type === 2`（看过）则不再降回 `type === 3`（在看）。
4. **错误透出（不打断看片）**：
   - 维持「播放中不弹窗打断看片」原则，但把最近一次同步状态写入插件 KV `sync:lastStatus`（`{service, action, itemTitle, ok, error, at}`，保留最近 20 条 `sync:recentLogs`）。
   - `SettingsBlock` 展示最近同步状态与失败原因（例如 `Trakt 401 需重新连接`、`Bangumi 404 未匹配单集 ID`），并修复 `statusOf()` 区分「未连接 / 未收藏 / 网络错误」，不把网络故障静默隐藏成「还没看过」。
   - `ManagePage` 补充 Bangumi 翻页加载与错误重试按钮。

### 5.3 Android ExoPlayer 生命周期事件打通 Core 插件总线

**现状问题**：Android Mobile 与 Android TV 使用 ExoPlayer 时，完全不发送 `player.status` 或生命周期事件给 Go Core（`TvPlayerPage.kt:194` 注释已明确指出），导致使用 ExoPlayer 的安卓/TV 用户 `linplayer/sync` 插件、Trakt/Bangumi 自动 scrobble、以及依赖 Core `player.status` 的插件与服务全部失明。

**桥接方案**：
1. **Core Bus 新增轻量事件上报命令** `player.reportExternalState`（仅用于外部内核如 Android ExoPlayer，不启动 libmpv）：
   ```json
   {
     "engine": "exo",
     "item_id": "12345",
     "event": "status | start | pause | resume | seek | eof | stop | error | episode_change",
     "position": 120.5,
     "duration": 2400.0,
     "paused": false,
     "eof": false,
     "buffering": false,
     "error": ""
   }
   ```
   Core 接到后复用同一套 `observeExternalPlayerStatus()` 喂给 `bus` 的 `player.status` 广播通道与 `core/plugin/events.go` 状态机（**与 libmpv 路径 100% 统一**，插件无需感知播放内核差异）。
   同时在 Core 中缓存 `externalSession` 的 `position`/`duration`/`item_id`，避免 `player.state()` 在 ExoPlayer 下返回全零。
2. **Android 共享层抽取 `ExoEventBridge`**（`apps/android/shared/src/main/kotlin/xyz/linplayer/app/ui/player/ExoEventBridge.kt`）：
   - Mobile `PlayerPage.kt` 与 TV `TvPlayerPage.kt` 共用同一桥接类，挂接 ExoPlayer `Player.Listener`：
     - `onIsPlayingChanged` → `resume` / `pause`
     - `onPlaybackStateChanged`（`STATE_READY` 首帧 → `start`；`STATE_BUFFERING` → `status(buffering=true)`；`STATE_ENDED` → `eof`）
     - `onMediaItemTransition` → `episode_change`
     - `onPositionDiscontinuity`（seek）→ `seek`（含 `0.0` 秒）
     - `onPlayerError` → `error`
     - `onDispose` / 离开页面 → `stop`（带最后有效 `position`）
   - 播放中以 1 Hz~2 Hz（防 FFI 高频开销）发送 `status` 心跳，状态跳变事件**立即发送不节流**；全部经独立 `Dispatchers.IO` 串行 Channel 发出，确保不阻塞 UI 主线程。
   - `PlaybackService` 与 `WallpaperGate` 继续受益于统一的事件源。

### 5.4 `oauth-proxy` 配合加固

基于对 `oauth-proxy/` 结构的核查（`functions/api/trakt/*`、`functions/api/bangumi/*`、`functions/_middleware.js`）：
1. **密钥轮换**：`core/sync/sync.go` 已改为编译期注入，但历史泄露的 `SYNC_PROXY_KEY` 必须完成服务端轮换并按安全规范处理。
2. **请求限流与校验**：在 `functions/_middleware.js` 核查/补齐按 IP/路由的速率限制与严格 JSON 体大小上限；`/api/trakt/revoke` 确保登出时稳定释放应用配额。
3. **响应规范化**：代理失败时返回结构化 `{error, code, message}` 与正确 HTTP 状态码（保持 Trakt 设备码 `400`/`429`/`404`/`418` 语义原样透传）。

---

## 6. 各端改造矩阵（聚焦现役端）

> **明确范围**：已废弃的 Windows C# Avalonia（`apps/windows/`）**不做任何改造**。以下仅列出全部现役端。

| 能力模块 | Go Core (`core/`) | Windows Native (Rust + Slint) | Android Mobile (`apps/android/mobile/`) | Android TV (`apps/android/tv/`) | `plugins/sync` / `oauth-proxy` |
|---|---|---|---|---|---|
| **S-1 仅导出设置 6 类凭据剥离** | `SanitizeSettingsForShare` + 自检 + `stripped_secrets` | 导出对话框加「含账号凭据 / 仅设置」勾选，展示 `warning` 与已剥离项 | 已有双开关，补齐展示 `stripped_secrets` 摘要 | 新增 `.lpbak` 导出（双开关 + SAF/目录选择 + 警告展示） | — |
| **S-2 `AppConfig.Save()` 防复活** | `configTypedKeys` 反射过滤 + 单测 | 自动生效 | 自动生效 | 自动生效 | — |
| **S-3 跨服务器进度回传** | `writeback.go` 异步队列 + 3 条 Bus 命令 | 修正 `wb_prog` 默认 `true`，新增回传状态/失败列表与重试按钮 | 补齐跨服回传开关、范围、进度勾选与状态重试页 | 补齐跨服回传开关、范围、进度勾选（遥控器友好的单层侧面板） | — |
| **S-4 统一原子落盘 + `.bad.<ts>`** | `core/fsx/atomic.go` 覆盖全部 10 类文件 | 自动生效（损坏时展示提示） | 自动生效 | 自动生效 | — |
| **S-5 统一 `ScopeKey` + 迁移** | `CanonicalServer` + 迁移器 + `hidden_resume` 对齐 | 自动生效 | 自动生效 | 自动生效 | — |
| **S-6 观看历史 & 恢复扫描契约** | 补齐 `server_name` / 分页 / 截断字段 | **重写** `settings.rs` 字段解析 + 增加「恢复扫描报告 + `prompt_candidates` 逐条确认 + 下一页」UI | 观看历史页补齐「恢复扫描」入口、报告弹窗与逐条确认；显示分页截断 | 观看历史页补齐「恢复扫描」入口与遥控器确认侧面板 | — |
| **S-7 事件修复 & ExoPlayer 桥接** | 状态机防双发/保末帧/切集补发 + `player.reportExternalState` | 自动受益于 Core 修复 | 接入共享 `ExoEventBridge` | 接入共享 `ExoEventBridge` | 修复 seek 0、在看降级、错误透出与状态面板 |
| **S-8 并发锁与读写一致性** | `AppConfig.mu` + `Update` + `sync` + `history` | — | — | — | — |
| **S-9 备份导入安全 + 预览确认** | 指针化 + 段级 merge + 账号原位合并 + `c.Active` 锚定 | **新增**导入前 `backupPreview` 确认框 + 细粒度勾选；`LPSYNC1:` 同走预览 | **修复** `openBackup` 跳过确认框的漏洞，补齐预览弹窗与细粒度勾选 | **新增** `.lpbak` 导入（预览确认 + 细粒度勾选） | — |
| **S-10 跨服匹配收紧** | 禁用跨服 PUK + 收紧 `titlesCloseEnough` | 自动生效 | 自动生效 | 自动生效 | — |
| **S-11 安全加固** | DTO 脱敏、解压上限、路径穿越拦截、主密钥接口 | 自动生效 | 接入 `AndroidKeyStore` FFI 桥 | 接入 `AndroidKeyStore` FFI 桥 | `oauth-proxy` 限流与密钥轮换 |
| **口令搬迁 (`LPSYNC1:`)** | 解压上限 + `Active` 锚定 | 补齐导入预览确认（现有直接导入） | **补齐**导出/导入搬迁口令与扫码入口 | **补齐**导出/导入搬迁口令（支持局域网手机遥控页粘贴，方便输入） | — |
| **跨服续播默认值对齐** | 维持默认 `false` | **修正** `settings.rs:2020` 回落值为 `false` | 补齐入口（默认 `false`） | 已有入口，核对默认值与文案 | — |
| **Trakt 轮询取消/退避/防重入** | — | **修复** generation token、`slowDown` 退避、超时提示、防重入 | 核对退避与显式取消按钮 | 保留 `LaunchedEffect` 取消，补齐 `expires_in` 上限 | `oauth-proxy` 状态码核查 |
| **WebDAV 云端自动同步 (SPEC 13)** | `core/cloudsync/` + E2EE + HLC + Tombstone + Bus | 设置页「云同步」分组 + 首次三选一引导 + 状态/同步按钮 | 设置页「云同步」面板 + 仅 Wi-Fi 开关 + 三选一弹窗 | 设置页「云同步」分类 + 遥控器友好输入（支持手机遥控页填入）+ 三选一弹窗 | 遵循插件清单/KV/data 同步边界 |

---

## 7. 老旧代码与废弃残留清理

遵循「与同步/配置/备份强相关则本次一并清理；跨 SPEC 大目录删除明确边界避免冲突」原则。

### 7.1 已废弃 Windows Avalonia 旧壳（`apps/windows/`）边界

- **现状**：`apps/windows/`（C# Avalonia 桌面壳）已正式废弃不再维护。
- **清理边界**：
  - **本 SPEC 负责**：清理 `core/` 同步/配置/备份链路中仅面向 Avalonia 的过期注释与文档引用（如 `core/account/icon.go`、`core/account/icon_test.go` 中 `Avalonia 的 Bitmap` 注释改为 `Windows Native / Android` 现役口径；本 SPEC 文档及各改造清单不再列出 Avalonia）。
  - **统一归档/移除边界**：`apps/windows/` 整目录删除以及打包脚本、CI Workflow、发布清单中的 Avalonia 构建项移除，由**构建与更新清理线**统筹执行（本 SPEC 不重复删除 `apps/windows/` 文件，避免并行 PR 冲突）。

### 7.2 Core 过期注释与文档校准

| 文件 | 残留内容 | 清理动作 |
|---|---|---|
| `core/sync/commands.go:3` | `// sync.* 十五条命令。`（实际已 16 条，且后续新增 `sync.webdav*`） | 更新为准确的命令分组说明，不再硬编码易过期数量 |
| `core/config/transfer.go:33` | `必须与 Dart / Rust 侧逐字节一致` | 更新为与现役客户端 / 跨端协议测试矢量一致（保留密钥本身逐字节不变） |
| `core/config/account.go:485` | `ponytail: Go 侧的 HTTP 层还没有这个白名单` | 核实 `core/httpx` TLS 白名单现况，已接则删旧注释，未接则单列任务跟进 |
| `core/config/config.go:51` | `下面这些迁移期还没接,原样透传`（实际已全部接入业务） | 校准注释，准确说明 `configTypedKeys` 职责 |
| `docs/backup-format.md` | §4 未记录 `sync_trakt`/`sync_bangumi`、未说明 6 类凭据剥离、未说明段级合并与 `stripped_secrets` | 随 Phase 1 同步更新 `docs/backup-format.md` |

### 7.3 死代码、空壳包装与废弃写入路径

| 文件 / 符号 | 现状 | 清理动作 |
|---|---|---|
| `core/uhd/adapter.go` `SyncDanmuSource()` | 将含 Token 的 `uhd-builtin` 持久化写入 `danmaku_sources.json`，与 `danmaku.ExtraSourcesFunc` 重复且造成凭据泄露 | **移除持久化写盘逻辑**；保留启动时一次性清理残留 `uhd-builtin` 迁移函数，运行时统一走 `ExtraSourcesFunc` |
| `core/sync/calendar_gate.go` `registerGated()` | 追剧日历付费门禁已取消，现为纯透传空壳 | 保留 `calendar_gate_test.go` 的放行回归测试，评估将 `registerGated` 简化/内联为 `bus.Register`（同时保留 `calendar_unlock_order` 的 **S-1 脱敏剥离**，不因门禁移除而放任旧订单号随设置备份外泄） |
| `core/config/prefs.go` 旧键 `update_auto_check` | 已被 `update_auto_check_optin` 替代，注释明言死数据 | 仅在注释中维持说明，**不回读**；可选在「导出设置」时剔除无用死键 |
| 各处手写 `.tmp` + `os.Rename` 与直写 `os.WriteFile` | 散落在 `config.go`、`history/store.go`、`hidden_resume.go`、`favorites.go`、`library.go`、`rt/storage.go` | **全部收口**到 `core/fsx/atomic.go`，删除重复私有 `writeFileAtomic` |
| `core/emby/hidden_resume.go` 旧 `|` 分隔键 | 与 `history.ScopeKey` (`:`) 分叉 | 迁移完成后仅输出规范 `:` 格式，旧 `|` 仅保留单向启动迁移函数 |
| `apps/windows-slint/src/pages/settings.rs` 无效历史字段读取 | `id`/`position_secs`/`duration_secs`/`candidates` 等从未存在的字段 | **全部删除**，严格对齐 §3.6 契约 |

---

## 8. 分阶段并行施工拆分

### Phase 1：地基加固与 P0 安全/数据修复（优先阻塞项）

| 任务 ID | 端 / 包 | 文件边界（不重叠，可并行） | 前置依赖 | 关键交付物 |
|---|---|---|---|---|
| **P1-1** | Go Core | `core/fsx/atomic.go`、`core/fsx/atomic_test.go` | 无 | 统一原子写 + `Sync()` + 目录同步 + Windows rename 重试 + `.bad.<ts>` 备份 |
| **P1-2** | Go Core | `core/config/config.go`、`core/config/account.go`、`core/config/config_test.go`、`core/config/account_test.go` | P1-1 | `configTypedKeys` 反射防复活 (S-2)、`AppConfig.mu` + `Update`/`Snapshot` (S-8)、`CanonicalServer` (S-5)、`Remove` 清理线路/合集/CF 残留 |
| **P1-3** | Go Core | `core/config/backup.go`、`core/config/transfer.go`、`core/prefs/transfercmds.go`、对应 `*_test.go`、`docs/backup-format.md` | P1-2 | 6 类凭据剥离与自检 (S-1)、解压上限 (S-11)、指针化+段级 merge+账号原位合并+`Active` 锚定 (S-9) |
| **P1-4** | Go Core | `core/history/match.go`、`core/history/store.go`、`core/history/restore.go`、`core/history/commands.go`、对应 `*_test.go` | P1-1, P1-2 | 跨服禁 PUK + 收紧标题匹配 (S-10)、`Capture` 锁一致性 (S-8)、`ScopeKey` 规范化+迁移 (S-5)、`ScanRestore` 分页/截断 (S-6) |
| **P1-5** | Go Core | `core/sync/sync.go`、`core/sync/bangumi.go`、`core/sync/proxyreq.go`、`core/sync/commands.go`、`core/sync/library.go`、`core/sync/calendar_gate.go`、对应 `*_test.go` | P1-1, P1-2 | `PublicAccount` 脱敏 (S-11)、路径穿越拦截 (S-11)、`bangumiUserKey` 锁安全 (S-8)、分页、`broadcastIndex` 重试、门禁/注释清理 |
| **P1-6** | Go Core | `core/emby/hidden_resume.go`、`core/datasource/favorites.go`、`core/uhd/adapter.go` | P1-1, P1-2 | 原子写 + `.bad.<ts>`、`hiddenScope` 规范化+迁移、UHD 时钟偏移校准、移除 `SyncDanmuSource` 写盘与残留清理 |
| **P1-7** | Go Core + Android | `core/plugin/rt/storage.go`、`core/plugin/rt/protect_*.go`、`core/ffi/`、`apps/android/shared/.../KeystoreMasterKeyHelper.kt` | P1-1 | `kv.json`/`secrets.bin` `.bad.<ts>` 加固、Android Keystore FFI 桥、Linux/macOS 分级保护 |

### Phase 2：业务闭环与现役多端对齐

| 任务 ID | 端 / 包 | 文件边界 | 前置依赖 | 关键交付物 |
|---|---|---|---|---|
| **P2-1** | Go Core | `core/history/writeback.go`、`core/history/writeback_test.go`、`core/player/playback.go`、`core/player/external.go` | P1-4 | 持久化跨服回传异步队列 + 防环/幂等/重试 + 3 条 Bus 命令 (S-3) |
| **P2-2** | Go Core + 插件 | `core/plugin/events.go`、`core/player/`（外部内核上报入口）、`plugins/sync/src/main.tsx`、`plugins/sync/src/sync.ts` | P1-5 | 停播保末帧、EOF 防双发、切集补发、`player.reportExternalState`、seek 0 / 在看降级 / 错误透出 (S-7) |
| **P2-3** | Android Shared | `apps/android/shared/.../ExoEventBridge.kt`、`Mobile PlayerPage.kt`、`TvPlayerPage.kt` | P2-2 | ExoPlayer 生命周期与状态节流桥接 Core 事件总线 (S-7) |
| **P2-4** | Windows Slint | `apps/windows-slint/src/pages/settings.rs`、`apps/windows-slint/ui/pages/settings.slint`、`main.rs` | P1-3, P1-4, P2-1 | 历史/恢复扫描契约对齐 (S-6)、默认值对齐、导入预览确认+细粒度勾选 (S-9)、Trakt 轮询取消/退避/防重入、回传状态面板 |
| **P2-5** | Android Mobile | `apps/android/mobile/.../SettingsPage.kt`、`ListPages.kt` | P1-3, P1-4, P2-1 | 导入强制预览确认弹窗+细粒度勾选、口令搬迁、跨服回传 UI、恢复扫描弹窗与逐条确认 |
| **P2-6** | Android TV | `apps/android/tv/.../SettingsPage.kt`、`ListPages.kt` | P1-3, P1-4, P2-1 | `.lpbak` 导出/导入（预览确认）、口令搬迁（支持手机遥控页输入）、跨服回传 UI、恢复扫描弹窗 |
| **P2-7** | 代理与清理 | `oauth-proxy/functions/_middleware.js`、`core/account/icon*.go`（注释） | 无 | 共享密钥轮换指引与限流校验、清理过期 Avalonia 注释（`apps/windows/` 目录由构建清理线统筹） |

### Phase 3：WebDAV 云端自动配置同步（SPEC 13）

| 任务 ID | 端 / 包 | 文件边界 | 前置依赖 | 关键交付物 |
|---|---|---|---|---|
| **P3-1** | Go Core | `core/cloudsync/crypto.go`、`core/cloudsync/hlc.go`、`core/cloudsync/merge.go`、对应 `*_test.go` | P1-1, P1-2 | Argon2id + HKDF + AES-256-GCM AEAD、HLC 全序比较、Tombstone 合并与 90 天 GC |
| **P3-2** | Go Core | `core/cloudsync/webdav.go`、`core/cloudsync/engine.go`、`core/cloudsync/commands.go` | P3-1, P1-3, P1-4, P1-6, P1-7 | WebDAV 客户端（ETag/`If-Match`/412 重试/降级检测）、状态机、首次三选一、全量 `sync.webdav*` 命令、变更防抖 hooks |
| **P3-3** | 三端 UI | Slint `settings.rs/.slint`、Mobile `SettingsPage.kt`、TV `SettingsPage.kt` | P3-2 | 云同步配置（WebDAV + 加密口令 + 范围勾选 + 仅 Wi-Fi）、首次三选一引导弹窗、状态/错误/立即同步展示、插件清单安装提示 |

---

## 9. 验收标准与测试矩阵

### 9.1 Go Core 单元测试与竞态检查（必过 `go test -race ./...`）

| 对应需求 | 必测用例 | 验收判据 |
|---|---|---|
| **S-1** | `TestEncodeBackup_SettingsOnlyStripsAll6Secrets` | `withAccounts=false` 输出 JSON 中零出现 Trakt/Bangumi token、代理账密、AI Key、订单号、`uhd-builtin` URL；`stripped_secrets` 准确命中；`withAccounts=true` 含完整凭据与警告 |
| **S-2** | `TestAppConfig_ClearOmitEmptyDoesNotResurrect` | 设值并 `Save()` → 清空（`SyncTrakt=nil`、`SyncBangumi=nil`、`LastExePath=""`、`Proxy=nil`）→ `Save()` → 重新 `Load()`，字段保持空值；同时未接未知键 `future_key` 原样保留 |
| **S-3** | `TestWriteback_IdempotentAntiLoopRetry` | 播完/停播入队 → 并发节流写回 → `cross_server_writeback` 来源不再二次入队 → 模拟 500 重试退避、404 标记失败 → 重启后未完成任务不丢 |
| **S-4** | `TestAtomicWrite_CorruptCreatesTimestampedBak` | 连续两次写入损坏 JSON 分别生成不同时间戳 `.bad.<ts>`，不覆盖旧 `.bad`、不出现 0 字节目标文件 |
| **S-5** | `TestScopeKey_IndependentOfActiveLineAndCFProxy` | 切换备用线/CF 本地端口前后 `ScopeKey` 完全一致；旧记录与 `|` 格式 `hidden_resume` 启动迁移后合并无重复、无丢失 |
| **S-8** | `TestConcurrent_ConfigSyncHistoryCapture` | `-race` 下 32 协程并发调用 `sync.Save`、`bangumiUserKey`、`prefs.setPrefs`、`history.Capture`、`RecordWritebackResult`，零 race、无丢写 |
| **S-9** | `TestApplyBackup_NoBlindOverwriteAndAnchorActive` | 缺 `companion_enabled` 不关掉现有值；JSON `null` 不清空字段；老备份不抹 `uhd_mode`/账号备注/线路；合并后 `ActiveAccount().Server` 不变 |
| **S-10** | `TestMatchCrossServer_NoPUKAndNoShortTitleFalseMatch` | 跨服同 PUK 判 `ConfNone`；电影 `"她"` vs `"她的故事"` / `"it"` vs `"digital"` 判 `ConfNone` 或不 `IsTrusted()`；同 TMDB+标题判 `ConfStrong` |
| **S-11** | `TestSecurity_Hardening` | `sync.*Account` JSON 不含 `access_token`/`refresh_token`；构造 Zip Bomb（解压 > 8MB）被拒；`proxyreq` 拦截 `/../`、`//evil.com`、`\`、控制字符 |
| **S-7** | `TestPluginEvents_NoDoubleEndAndKeepLastPos` | 停播（`item_id=""`, `pos=0`）发出上次有效位置；EOF→stop 仅发出 1 次 `player.end`；切集先发旧集 `end` 再发新集事件 |
| **M-2/M-3** | `TestBangumi_PaginationAndBroadcastRetry` | mock > 50 条追番完整分页；`broadcastIndex` 首次 500 后推进时钟可重试成功 |
| **WebDAV** | `TestCloudSync_E2EE_Tombstone_ETag_EmptyLocal` | 密文篡改/错口令均拒解；A 删除 + B 离线同步不复活；双端并发写触发 412 重合并零丢数据；本地空接入非空云端强制返回 `needs_initial_choice` |

### 9.2 客户端静态检查与构建验证

- **Windows Slint**：`cargo check`、`cargo test`（覆盖 `WatchHistoryRow` 与 `RestoreReport` 新契约解析、默认值 `cross_resume=false`/`wb_prog=true`、Trakt 轮询取消/退避逻辑）。
- **Android Mobile & TV**：`./gradlew :shared:test :mobile:testDebugUnitTest :tv:testDebugUnitTest`（覆盖 `ExoEventBridge` 状态映射、seek 0 秒、`backupPreview` 确认流、`KeystoreMasterKeyHelper` 契约）。
- **插件**：`plugins/sync` TypeScript 类型检查与构建，验证 `pickNumber(0, 120) === 0` 及 Bangumi 不把「看过」降级为「在看」。

### 9.3 真机 / 多端联调场景矩阵

| 场景 | 参与端 | 关键验收点 |
|---|---|---|
| **1. 跨端 `.lpbak` 互导（仅设置）** | Win Slint 导出 → Mobile 导入 → TV 导入 | 确认 6 类凭据未进文件；三端导入前均弹预览确认框且可细粒度勾选；原有服务器与 `Active` 不漂移 |
| **2. 口令搬迁 (`LPSYNC1:`)** | Win Slint ↔ Mobile ↔ TV | 断网下口令合并账号完整（含备用线/UHD），先预览后确认，活跃服务器不变 |
| **3. CF 优选与备用线切换** | Win Slint / Mobile | 切线并开优选后播放 → 停播 → 历史仍落在同一规范 `ScopeKey` 下，无分裂记录 |
| **4. 观看历史与恢复扫描** | Win Slint / Mobile / TV | 历史列表标题、剧名、百分比、时间戳准确；换服扫描正确显示 `auto_restored`、`prompt_candidates`、截断「下一页」并可逐条确认恢复 |
| **5. 跨服续播与自动回传** | Emby A ↔ Emby B | 在 A 看片停播/标记已看 → 异步队列自动将已看/进度回传到 B；短片名库不串片；关闭回传不发请求 |
| **6. ExoPlayer ↔ `plugins/sync`** | Android Mobile / TV (ExoPlayer) | 起播/暂停/seek 0/切集/播完均在 `plugins/sync` 触发正确单次 Trakt scrobble（非 0%、无双发）与 Bangumi 标记；断网不弹窗打断看片且设置页可见最近错误 |
| **7. WebDAV 全链路自动同步** | Win Slint ↔ Mobile ↔ TV + WebDAV | 新设备首次接入弹三选一（空本地不冲掉云端）；A 改设置/删历史/加收藏 → B 自动拉取且删除不复活；错口令报错拒写；插件 KV/`data/` 同步且 `secrets`/`cache` 不上云 |
| **8. 损坏容灾与密钥保护** | 全端 | 人为写坏 `watch_history.json`/`kv.json` 启动生成 `.bad.<ts>` 不崩溃；Android 卸载重装/查 `.key` 无明文；写坏 `config.json` 明确报错不覆盖 |

---

## 10. 关键设计决策摘要

1. **宁报错不静默覆盖**：`config.json` 损坏拒载；辅助文件损坏统一 `.bad.<ts>` 备份留痕。
2. **反射白名单彻底根治 `omitempty` 复活**：`AppConfig` 全面复用 `prefs.go` 经验证的 `configTypedKeys` 反射机制。
3. **身份与传输彻底解耦**：`ScopeKey` 与 `hidden_resume` 恒定锚定 `CanonicalServer(acc.Server)`，永不混入 `ActiveLineURL()` 或 CF 本地反代端口。
4. **宁漏配不串片**：跨服严禁 PUK 匹配，短片名必须满足长度/比例/词边界门槛，自动回传仅认 `ConfStrong`。
5. **零知识、乐观锁与防复活**：WebDAV 同步以 Argon2id + HKDF + AES-256-GCM 封装、HLC + Tombstone 防删除复活、ETag `If-Match` 防并发写覆盖、首次接入三选一防空本地覆写云端。
6. **核心层收口一切事件源**：Android ExoPlayer 经 `player.reportExternalState` 复用同一 Core 事件状态机，让插件与服务无需感知内核差异。
7. **废弃壳清晰隔离**：Windows Avalonia（`apps/windows/`）不再投入修复，只清理 Core 侧过期注释，目录删除交构建清理线统一处理。
