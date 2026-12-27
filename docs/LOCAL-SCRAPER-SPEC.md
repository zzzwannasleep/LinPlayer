# LinPlayer 本地与网盘刮削技术规格说明书（SPEC v1）

> 状态：Draft（架构已定稿，待网盘接入规格补齐后启动开发）  
> 适用范围：Go Core（`core/`）+ Windows（`apps/windows-slint/`）+ Android 手机（`apps/android/mobile/`）+ Android TV（`apps/android/tv/`）

---

## 1. 目标与核心原则

为 LinPlayer 增加三端统一的 **本地刮削（兼顾后续网盘刮削）** 能力，将原本仅支持目录树浏览的本地文件夹与未来接入的网盘源，转化为具备完整海报墙、剧集详情、多季选集、版本切换、续播与三方同步能力的原生媒体库。

### 核心设计原则
1. **复用 `emby.Backend`，三端共享全套媒体库 UI**：
   - 核心刮削引擎与虚拟媒体库全部沉淀在 Go `core/`，通过实现 `core/emby/provider.go` 的 `emby.Backend` 接口注册接入。
   - Windows / Android 手机 / Android TV 自动复用现有首页（继续观看 / 下一集 / 最新入库）、海报墙、筛选排序、搜索、剧集/电影详情、演员页、收藏、观看历史与播放页，三端仅需新增少量管理与交互入口。
2. **双模式源（海报墙 ↔ 文件夹自由切换）**：
   - 现有 `KindLocal`（本机文件夹）及未来网盘源均采用**双模式**：开启刮削后默认进入海报墙视图，同时随时可切回「文件夹视图」直连目录浏览，兼顾杂项视频与未识别文件。
3. **纯应用内存储（对源严格只读）**：
   - 所有刮削索引、元数据、规则缓存与图片缓存均保存在应用数据/缓存目录内，**绝不向用户本地视频目录或网盘写入任何 `.nfo`、图片或隐藏文件**（避免污染磁盘、规避 Android 外置存储只读权限与网盘写风控）。
4. **扫描期零文件流读取 + 播放时回填真实元信息**：
   - 扫描阶段**仅列目录（`ListDir`）**，不换取播放直链、不发起 Range 字节流探测，从根源避免触发网盘风控。
   - 真实媒体元信息（准确时长、真实分辨率、编码、HDR/DV、码率、音轨、内封字幕轨）在用户**实际播放时由播放器顺手回填**并持久化；未播放前先展示文件名与目录解析出的初始标签（大小、4K/1080p、HDR/DV 等）。
5. **云端规则下发 + 目录聚类 + AI 语义识别（面向非规范路径）**：
   - 不在客户端硬编码大量脆弱正则；通过**云端规则包热更新** + **目录上下文聚类** + **可选 AI 批量识别**应对非规范路径与杂乱命名；元数据真相源统一为 **TMDB**，避免 AI 幻觉。
6. **存储源与刮削引擎解耦（为网盘接入铺路）**：
   - 抽象统一的 `MediaFS` 接口与可调并发风控调度器（默认 **2 线程**，支持 **2 ~ 12 线程**调节），后续接入任意网盘时刮削引擎与三端 UI 零改动复用。

---

## 2. 整体架构与模块划分

```text
[ Windows (Slint) ]   [ Android 手机 (Compose) ]   [ Android TV (Compose TV) ]
         └───────────────────────┬───────────────────────────┘
                                 │  emby.* (浏览/详情/播放) + localmedia.* (扫描/重识别/设置)
                                 ▼
┌────────────────────────────────────────────────────────────────────────────┐
│                   core/localmedia (统一刮削与虚拟媒体库引擎)                 │
│                                                                            │
│  ├── adapter.go      emby.Backend 适配器（复用到三端全套 Emby 视图与播放）   │
│  ├── fs.go           MediaFS 存储源抽象（本地实现 + 未来网盘实现注册口）     │
│  ├── scanner.go      增量目录扫描、指纹比对、离线挂载保护                    │
│  ├── scheduler.go    并发与风控调度器（2~12 线程、同源限流、429 熔断退避）   │
│  ├── rules.go        云端规则包热更新 + 内置基线规则 + 文件名清洗            │
│  ├── cluster.go      目录上下文聚类（非规范路径、平铺混放、多版本聚合）       │
│  ├── ai.go           AI 批量识别器（复用 core/translate LLM 配置与客户端）   │
│  ├── tmdb.go         TMDB 查询、整剧去重、候选打分与缓存                     │
│  ├── store.go        纯应用内索引持久化（原子写、内存倒排、损坏备份恢复）     │
│  ├── probe_backfill.go 播放期真实元信息回填与合并                            │
│  └── commands.go     Bus 命令与扫描进度事件推送                              │
└───────────────────────────────────────┬────────────────────────────────────┘
                                        │ MediaFS
                 ┌──────────────────────┼──────────────────────┐
                 ▼                      ▼                      ▼
          [ LocalFS ]           [ 未来：网盘 MediaFS ]   [ 未来：SMB/WebDAV ]
     (复用 core/source/local)    (115 / 夸克 / 阿里等)    (局域网只读浏览)
```

### 与现有核心模块的复用关系
| 现有模块 | 复用方式 |
|---|---|
| `core/emby/provider.go` | 实现 `emby.Backend`，按账号能力分发（开启刮削的 `local` / 未来网盘账号进入 `localmedia` 后端） |
| `core/source/local` | 复用 `IsVideoFileName`、`confine` 越狱防护与本地文件夹列表能力 |
| `core/ranking` & `core/emby/person_tmdb.go` | 复用 `TMDBKey()`、`httpx.Client()`（自动走内置代理 mihomo）与演员详情补齐 |
| `core/translate` | 直接复用 `translate.Config`（DeepSeek / OpenAI / 硅基流动 / Ollama / 自定义 OpenAI 兼容）供 AI 刮削调用 |
| `core/net/localserve` & `core/imgcache` | 复用 TMDB 图片代理与二级缓存；新增受限 `/local-img` 路由用于安全读取已登记库目录内的本地海报（可选） |
| `core/history` & `core/sync` | 填充 `ProviderIDs["Tmdb"]` / `ProviderIDs["Imdb"]` 并实现 `ItemForHistory`，自动打通跨服续播与 Trakt / Ducklog 同步 |

---

## 3. 统一存储源抽象（`MediaFS`）与网盘预留

为了确保后续接入网盘时刮削引擎无需修改，所有文件系统访问均经由 `MediaFS`：

```go
type FileNode struct {
    ID       string    // 源内唯一文件标识（本地为相对路径；网盘为 file_id）
    Name     string    // 文件/目录名
    RelPath  string    // 相对于扫描根目录的规范路径（统一用 '/' 分隔）
    IsDir    bool
    Size     int64
    ModTime  int64     // Unix 秒（若源不提供则为 0）
    ETag     string    // 网盘内容校验/版本号（可选，用于增量指纹）
    ParentID string    // 父目录 ID
}

type FSCapabilities struct {
    IsRemote          bool          // 本地 false，网盘 true
    SupportsSubtitle  bool          // 是否自动关联同目录外挂字幕
    DefaultMinDelay   time.Duration // 同源单次 ListDir 最小间隔（本地 0，网盘如 200~500ms）
    MaxSafeThreads    int           // 该源允许的并发上限提示
}

type MediaFS interface {
    Kind() string
    Capabilities() FSCapabilities

    // ProbeRoot 检查根目录是否在线/可访问。
    // 若返回 ErrRootOffline（如 TV 拔出 U 盘、网盘 Token 失效），扫描器保留已有索引不清空。
    ProbeRoot(ctx context.Context, serverID, rootID string) error

    // ListDir 列出单个目录的直接子项（仅返回目录元信息，不读取文件内容）。
    ListDir(ctx context.Context, serverID, dirID string) ([]FileNode, error)

    // ResolvePlay 仅在实际播放时调用，将文件节点解析为可播地址、Headers 与外挂字幕。
    ResolvePlay(ctx context.Context, serverID string, node FileNode) (*source.ResolvedPlay, error)
}
```

### 离线与未挂载保护（关键防呆）
- **场景**：Android TV 拔掉外接 U 盘、Windows 移动硬盘未插、或网盘登录态过期时触发扫描。
- **策略**：每次扫描先执行 `ProbeRoot`。若根目录不可达或返回鉴权失败，**立即中止本次删除清理阶段**，标记该扫描目录为 `offline` 状态并通知 UI，**绝不清空已刮削好的索引与观看记录**；待目录恢复挂载后无缝继续。

---

## 4. 识别与刮削管线（面向非规范路径）

### 4.1 阶段一：增量目录扫描与同目录附属发现
- 递归遍历用户勾选的扫描目录（受 `scheduler` 并发与风控限速控制）。
- 跳过隐藏目录/文件、以及规则包定义的忽略目录（如 `@eaDir`、`$RECYCLE.BIN`、`System Volume Information`、`Extras` 等）。
- **指纹比对**：对每个视频文件计算 `Fingerprint = sha1(rel_path + "|" + size + "|" + mod_time + "|" + etag)`：
  - 指纹未变且已识别 → 直接跳过；
  - 新增或变更 → 进入识别队列；
  - 源中已消失（且根目录处于在线状态）→ 从索引移除该文件绑定（保留全局观看历史）。
- **同目录附属关联（不读视频流）**：
  - 记录同目录或 `Subs/` 子目录下的外挂字幕文件（`.ass` / `.srt` / `.vtt` / `.sup`），播放时按文件名相似度自动挂载；
  - 记录同目录本地图片（`poster.jpg` / `fanart.jpg` / `backdrop.jpg`），仅在无网络或 TMDB 缺图时作兜底。

### 4.2 阶段二：云端规则包热更新（免发版维护）
客户端内置一份基线规则（`embed`），同时支持从云端拉取最新规则包（带 `ETag` / `version` 校验，静默缓存至 `userdata/local_media/scraper_rules.json`）。

规则包 JSON Schema（v1）：
```json
{
  "schema_version": 1,
  "version": "2026.12.25.1",
  "min_core_version": "1.0.0",
  "ignore": {
    "dir_names": ["@eaDir", "#recycle", "BDMV", "CERTIFICATE", "Sample", "Extras"],
    "file_keywords": ["sample", "trailer", "teaser", "ncop", "nced", "pv"],
    "min_video_bytes": 10485760
  },
  "noise_tokens": [
    "(?i)\\b(2160p|1080p|720p|4k|uhd|hdr10\\+?|hdr|dv|dovi|dolby[ ._-]?vision|hlg|sdr)\\b",
    "(?i)\\b(x264|x265|h\\.?264|h\\.?265|hevc|av1|10bit|8bit|remux|bluray|blu-ray|web-dl|webrip|bdrip|dvdrip)\\b",
    "(?i)\\b(atmos|truehd|dts-hd|dts|ddp?5\\.1|aac|flac|ac3)\\b",
    "(?i)(中文字幕|双语字幕|特效字幕|简繁|国粤双语|无删减|导演剪辑版|高码版|精校)"
  ],
  "group_bracket_patterns": [
    "^\\[[^\\]]{1,40}\\]",
    "^【[^】]{1,40}】"
  ],
  "episode_patterns": [
    "(?i)S(?P<season>\\d{1,2})[ ._-]*E(?P<ep>\\d{1,4})",
    "(?i)(?P<season>\\d{1,2})x(?P<ep>\\d{1,4})",
    "(?i)\\bEP?(?P<ep>\\d{1,4})\\b",
    "第\\s*(?P<ep>\\d{1,4})\\s*[集话話期]",
    "\\[(?P<ep>\\d{2,3})(?:v\\d)?\\]"
  ],
  "season_dir_patterns": [
    "(?i)^(?:season|s)[ ._-]*(?P<season>\\d{1,2})$",
    "^第\\s*(?P<season>[0-9一二三四五六七八九十]+)\\s*季$"
  ],
  "explicit_id_patterns": [
    "(?i)[{\\[]tmdb(?:id)?[=:-]?(?P<tmdb>\\d+)[}\\]]",
    "(?i)[{\\[]imdb(?:id)?[=:-]?(?P<imdb>tt\\d+)[}\\]]"
  ],
  "tag_extractors": {
    "resolution": { "2160p|4k|uhd": 2160, "1080p|1080i": 1080, "720p": 720 },
    "video_range": { "dv|dovi|dolby.?vision": "DV", "hdr10\\+": "HDR10+", "hdr10|hdr": "HDR10", "hlg": "HLG" }
  }
}
```
- **安全约束**：云端规则仅包含声明式正则与词表，不包含可执行脚本；加载前经 `regexp2`/标准正则编译校验与大小上限检查（≤ 1MB），校验失败自动回退上一份可用规则或内置基线。

### 4.3 阶段三：目录上下文聚类（处理非规范路径）
不孤立解析单个文件名，而是以「目录」为单位做上下文聚类：
1. **显式 ID 优先**：路径或文件名包含 `{tmdb-12345}` / `[tmdbid=12345]` → 直接跳过搜索，置信度 = `1.0`。
2. **同目录兄弟文件分析**：
   - 若同目录下存在 ≥ 2 个视频，且文件名存在递增序号模式（哪怕是 `01.mp4`、`02.mp4` 这种完全无片名的裸编号）→ 聚为同一部剧，片名向上继承父目录名（若父目录是 `Season 1` / `第一季`，再向上取祖父目录名）。
   - 若同目录全平铺混放（如 `Downloads/` 下 20 部不同电影 + 某剧 3 集）→ 先按清洗后的片名相似度分桶，各自独立成电影或剧集，不强行合并。
3. **置信度评分（Confidence `0.0 ~ 1.0`）**：
   - 明确提取出片名 + 年份 / 标准 `SxxExx` → 高置信度（`≥ 0.8`）；
   - 仅提取出模糊词、纯中文杂乱命名、无年份且多歧义、或正则无法拆出有效片名 → 低置信度（`< 0.6`），交由 AI 兜底或标记待人工确认。
4. **多版本聚合**：
   - 命中同一 TMDB 电影 ID（或同一剧的同一 `Season + Episode`）的多个文件，自动合并到同一条目的 `Versions` 列表，详情页与播放页直接切换版本。

### 4.4 阶段四：AI 刮削（LLM 语义识别）
- **配置复用**：默认直接复用 `core/translate` 中已配置的 AI 服务商（DeepSeek / OpenAI / 硅基流动 / Ollama / 自定义 OpenAI 兼容）与 API Key，允许在刮削设置中单独覆写 `model`（推荐轻量低价模型如 `deepseek-chat`、`gpt-4o-mini`、`Qwen2.5-7B`）。
- **三种运行模式**：
  - `off`：关闭 AI，仅用云端规则 + 目录聚类 + TMDB。
  - `fallback`（**默认推荐**）：规则置信度低（`< 0.6`）、或 TMDB 初次搜索无结果/候选分差过小时，自动送入 AI 批次识别。
  - `always`：所有新增待识别路径统一经 AI 批量语义清洗后再查 TMDB。
- **批量打包策略（省 Token、高准确）**：
  - 按目录把 **20 ~ 50 条相对路径**打包为单次 Chat Completions 请求（带 `response_format: json_object` 或严格 JSON 提取）。
  - **AI 职责边界**：AI **只负责理解路径语义**，输出结构化识别结果，**不生成简介/演员/海报**，最终全部以 TMDB 返回为准：
    ```json
    {
      "items": [
        {
          "idx": 0,
          "media_type": "tv",
          "title": "三体",
          "original_title": "Three-Body",
          "year": 2023,
          "season": 1,
          "episode": 5,
          "tmdb_query": "三体",
          "confidence": 0.95
        }
      ]
    }
    ```
- **AI 识别结果缓存**：以「相对路径模板」为键持久化缓存，同目录后续新增第 6 集时直接继承已识别的剧集映射，不再重复消耗 Token。

### 4.5 阶段五：TMDB 查询与整剧去重
- 复用 `core/ranking` 的 `TMDBKey()`（支持内置密钥与用户自定义 Key）和 `httpx.Client()`（自动走 mihomo 代理）。
- **剧集去重优化**：一部 40 集的剧在同一次扫描中，仅执行：
  1. `GET /3/search/tv`（1 次）
  2. `GET /3/tv/{id}?language=zh-CN&append_to_response=credits,external_ids,images`（1 次）
  3. 按实际出现的季号执行 `GET /3/tv/{id}/season/{n}?language=zh-CN`（每季 1 次，直接拿到整季分集名、简介、播出日与剧照）
- **候选打分**：综合 `标题精确/模糊相似度 + 年份偏差 + 热度（popularity）+ 原名匹配` 选取最高分；低于阈值则归入「未识别」列表，绝不硬塞错误结果。
- **TMDB 响应缓存**：写入 `CacheDir/localmedia_tmdb/`（TTL 7 天），重建库或跨库扫描同片时零重复请求。

---

## 5. 并发调度与网盘风控机制

设置项统一暴露 **扫描并发线程数**：默认 **`2`**，支持用户调节 **`2 ~ 12`**。

| 维度 | 本地目录（`IsRemote=false`） | 网盘源（`IsRemote=true`） |
|---|---|---|
| 目录遍历并发（`ListDir`） | 使用用户配置线程数（2 ~ 12） | 使用用户配置线程数，并叠加同源请求间隔抖动（如 200~500ms jitter） |
| TMDB / AI 并发 | 上限 `min(用户线程数, 6)`，保护 TMDB 速率限制 | 同左 |
| 429 / 403 限流退避 | 指数退避（1s → 2s → 4s → 8s） | 指数退避 + 动态降并发至 1；连续触发风控阈值（如 5 次）自动**熔断暂停**本次扫描并推送提示，不硬顶封号 |
| 断点续扫 | 支持取消与随时续扫，已完成条目实时落盘 | 同左 |

---

## 6. 纯应用内存储与数据模型

### 6.1 磁盘目录布局
- **索引数据（数据根目录 `paths.DataDir()`，清理缓存不丢失）**：
  - `userdata/local_media/settings.json`：全局刮削设置（线程数、AI 模式、自定义规则 URL、是否覆写 AI 模型）。
  - `userdata/local_media/rules_cache.json`：云端下发规则包缓存。
  - `userdata/local_media/<source_hash>/index.json`：每个源独立的媒体库索引（走 `fsx.WriteFileAtomic` 原子写，损坏自动 `.bad.<ts>` 备份）。
- **临时缓存（缓存根目录 `paths.CacheDir()`，可安全清理）**：
  - `cache/localmedia_tmdb/*.json`：TMDB 详情/季缓存。
  - `cache/imgcache/`：复用现有 `localserve` 二级图片缓存。

### 6.2 核心数据结构（`index.json`）

```go
type SourceScrapeConfig struct {
    Enabled      bool     `json:"enabled"`       // 是否开启海报墙刮削（双模式开关）
    ScanRoots    []string `json:"scan_roots"`    // 参与刮削的根目录/子目录 ID 列表（空=整个源根目录）
    DefaultView  string   `json:"default_view"`  // "library" | "folder"
}

type MediaIndex struct {
    SchemaVersion int64                   `json:"schema_version"`
    SourceID      string                  `json:"source_id"`
    UpdatedAt     int64                   `json:"updated_at"`
    Movies        map[string]*MovieItem   `json:"movies"`    // key: "tmdb:movie:<id>"
    Series        map[string]*SeriesItem  `json:"series"`    // key: "tmdb:tv:<id>"
    Unmatched     map[string]*FileBinding `json:"unmatched"` // key: file_id
    FileMap       map[string]string       `json:"file_map"`  // file_id -> item_id（增量反查）
    WatchStates   map[string]*WatchState  `json:"watch_states"` // item_id -> 进度/已看/收藏
}

type FileBinding struct {
    FileID        string           `json:"file_id"`
    RootID        string           `json:"root_id"`
    RelPath       string           `json:"rel_path"`
    FileName      string           `json:"file_name"`
    SizeBytes     int64            `json:"size_bytes"`
    ModTime       int64            `json:"mod_time"`
    Fingerprint   string           `json:"fingerprint"`
    AddedAt       int64            `json:"added_at"`
    ExternalSubs  []string         `json:"external_subs,omitempty"`

    // 扫描期从文件名提取的初始标签（零文件流读取）
    ParsedHeight  *int64           `json:"parsed_height,omitempty"`
    ParsedRange   *string          `json:"parsed_range,omitempty"`

    // 播放期由播放器回填的真实元信息（未播过为 nil）
    Probed        *ProbedMediaInfo `json:"probed,omitempty"`
}

type ProbedMediaInfo struct {
    ProbedAt     int64             `json:"probed_at"`
    DurationSecs float64           `json:"duration_secs"`
    VideoWidth   int64             `json:"video_width"`
    VideoHeight  int64             `json:"video_height"`
    VideoCodec   string            `json:"video_codec"`
    VideoRange   string            `json:"video_range"` // SDR / HDR10 / HDR10+ / DV / HLG
    Bitrate      int64             `json:"bitrate"`
    Container    string            `json:"container"`
    AudioTracks  []ProbedTrack     `json:"audio_tracks,omitempty"`
    SubTracks    []ProbedTrack     `json:"sub_tracks,omitempty"`
}

type ProbedTrack struct {
    Index    int    `json:"index"`
    Codec    string `json:"codec"`
    Language string `json:"language,omitempty"`
    Title    string `json:"title,omitempty"`
    Channels int    `json:"channels,omitempty"` // 仅音轨
}
```

---

## 7. 播放期真实元信息回填协议（Zero-Risk Probe）

1. **未播放前**：`emby.Item` / `MediaVersion` 使用 `FileBinding.SizeBytes` + `ParsedHeight` + `ParsedRange`（以及 TMDB 返回的片长 `RuntimeSecs` 兜底）展示卡片和版本标签。
2. **首次播放时**：
   - 当三端播放器（Windows `libmpv` / Android `libmpv` 或 `Media3`）成功加载媒体并拿到真实轨道与时长后，异步调用一次：
     `localmedia.reportMediaInfo({ server_id, item_id, file_id, duration_secs, video_width, video_height, video_codec, video_range, bitrate, container, audio_tracks, sub_tracks })`
   - 若该 `FileBinding.Probed` 已存在且指纹未变，直接忽略（避免重复写盘）。
3. **回填后**：后续详情页、选集栏、版本切换列表永久展示真实准确的时长、分辨率、编码、HDR/DV 与音轨/字幕轨信息。

---

## 8. `emby.Backend` 适配与跨服续播/同步打通

### 8.1 核心接口映射
| `emby.Backend` 方法 | `localmedia` 实现方式 |
|---|---|
| `Views` | 返回按类型/扫描目录组织的虚拟库（如「全部影视」「电影」「剧集」「未识别」） |
| `Latest` | 按 `FileBinding.AddedAt` 倒序返回最近入库影片/剧集 |
| `Resume` / `NextUp` | 基于 `WatchStates` 计算未看完条目与剧集下一集 |
| `Items` / `FiltersOf` / `Search` | 内存索引直接支持类型、年份、评分、排序、关键字与拼音/原名搜索 |
| `Detail` / `Seasons` / `SeasonEpisodes` | 返回完整 TMDB 元数据、演职员、季列表与分集列表（未入库的集不显示或灰显可选） |
| `MediaVersions` | 同一条目绑定多个 `FileBinding` 时，返回多版本供切换 |
| `ResolveStream` | 调 `MediaFS.ResolvePlay` 返回本地裸路径或网盘直链 + 外挂字幕 |
| `SetFavorite` / `SetPlayed` / `ReportStart/Progress/Stopped` | 更新 `WatchStates` 并落盘 |
| `ItemForHistory` | 返回携带 `ProviderIDs: {"Tmdb": "...", "Imdb": "..."}` 的 `emby.Item` |

### 8.2 跨服续播与 Trakt / Ducklog 同步
- 因为 `ItemForHistory` 与 `emby.Item` 均携带标准 `ProviderIDs["Tmdb"]` 和 `ProviderIDs["Imdb"]`，且播放链路走 `emby.Backend`：
  - 同一部片在本地/网盘看到一半，切去 Emby 服（或反之）可直接通过 `core/history` 的强匹配规则无缝续播；
  - 播放完成自动触发 `core/sync` 向 Trakt / Ducklog 同步观影记录。

### 8.3 图片通道
- **TMDB 海报/背景/剧照/演员头像**：直接填 `PosterURL` / `BackdropURL`，走 `localserve` 白名单代理 + `imgcache` 二级缓存。
- **本地兜底图**：`localserve` 新增 `/local-img?src=<encoded>&token=...`，严格经 `local.confine` 校验只允许访问已登记本地库目录下的图片后缀文件，防止越权读盘。

---

## 9. Bus 命令契约与事件（同步生成 `bindings/`）

### 命令清单
| 命令名 | 参数 | 返回 | 说明 |
|---|---|---|---|
| `localmedia.getSettings` | `{}` | `{ threads, ai_mode, ai_model_override, rules_url, rules_version, rules_updated_at }` | 读取全局刮削设置 |
| `localmedia.setSettings` | `{ threads?, ai_mode?, ai_model_override?, rules_url? }` | 同上 | 保存设置（`threads` 强钳在 `2..12`） |
| `localmedia.getSourceConfig` | `{ server_id }` | `SourceScrapeConfig` | 读取某源的双模式与扫描目录配置 |
| `localmedia.setSourceConfig` | `{ server_id, enabled, scan_roots?, default_view? }` | `SourceScrapeConfig` | 开启/关闭某源刮削，配置扫描目录 |
| `localmedia.scan` | `{ server_id, full?: bool }` | `{ started: bool }` | 触发增量或全量扫描 |
| `localmedia.cancelScan` | `{ server_id }` | `{ canceled: bool }` | 取消进行中的扫描 |
| `localmedia.scanStatus` | `{ server_id }` | `{ state, phase, scanned_files, matched, unmatched, total_discovered, current_name, error? }` | 查询扫描状态 |
| `localmedia.unmatched` | `{ server_id, start?, limit? }` | `{ items: FileBinding[], total }` | 获取未识别文件列表 |
| `localmedia.searchMatch` | `{ query, media_type?: "movie"\|"tv"\|"all", year?: int }` | `{ candidates: MatchCandidate[] }` | 手动重新识别时搜索 TMDB 候选 |
| `localmedia.applyMatch` | `{ server_id, target_id, file_ids?: [], media_type, tmdb_id, season?, episode? }` | `{ ok: true, new_item_id }` | 人工绑定/修正元数据（支持单文件或整目录重绑） |
| `localmedia.reportMediaInfo` | `{ server_id, item_id, file_id, duration_secs, ... }` | `{ updated: bool }` | 播放器回填真实元信息 |
| `localmedia.refreshRules` | `{}` | `{ version, updated: bool }` | 手动检查并更新云端规则包 |

### 推送事件
- `localmedia.scanProgress`：扫描状态变化或每处理 N 个文件推送一次（节流 ≥ 300ms），驱动三端进度条。
- `localmedia.scanFinished`：扫描完成/取消/熔断暂停时推送，触发当前页刷新媒体库。

---

## 10. 三端 UI 改动点

由于全部海报墙/详情/播放/搜索均复用了现有 Emby 界面，三端改动高度克制：

### 10.1 Windows 桌面端（`apps/windows-slint/`）
1. **源管理 / 添加本地文件夹**：增加「开启刮削为媒体库」开关与扫描子目录勾选；
2. **媒体库顶栏**：
   - 增加「扫描刷新」按钮 + 轻量扫描进度条（含取消按钮）；
   - 增加「文件夹视图 ↔ 海报墙视图」切换按钮；
   - 增加「未识别（N）」入口。
3. **详情页 / 未识别条目**：右键或更多菜单增加「重新识别」弹窗（输入关键词或 TMDB ID 搜索并绑定）。
4. **设置页**：新增「刮削设置」分组（并发线程滑块 `2~12`、AI 刮削模式、规则包版本与手动更新）。
5. **播放页**：起播拿到 `libmpv` 真实时长与轨道后，异步调用 `localmedia.reportMediaInfo`。

### 10.2 Android 手机端（`apps/android/mobile/`）
- 与 Windows 功能完全对齐，适配移动端 BottomSheet：
  - 扫描进度以顶部轻提示条展示；
  - 「重新识别」以半屏搜索面板实现；
  - `libmpv` / `Media3` 均在首帧/元信息就绪回调里异步上报 `localmedia.reportMediaInfo`。

### 10.3 Android TV 端（`apps/android/tv/`）
- 复用现有 `LocalPicker` 选本机或外接 U 盘目录创建/编辑刮削库；
- 媒体库顶栏增加遥控器可达的「扫描」与「文件夹视图」按钮；
- **TV 端「重新识别」优化**：遥控器打字成本高，进入重识别弹窗时**默认先按已解析片名自动搜出 Top 5 TMDB 候选**供方向键直接选择，底部再提供手动搜索框；
- 遇到 U 盘拔出/离线目录时，展示友好离线提示，不丢库。

---

## 11. 实施路线与后续网盘衔接

### Phase 1：本地刮削全栈 + 三端落地
- [ ] `core/localmedia` 完整引擎（`MediaFS` + `LocalFS` + 云端规则包 + 目录聚类 + AI 批量识别 + TMDB + `store` + `emby.Backend` 适配 + 播放回填）
- [ ] `docs/go-migration/COMMANDS.md` 补充 `localmedia.*` 命令并生成 `bindings/`（Rust / Kotlin）
- [ ] 三端（Windows / Android 手机 / Android TV）补齐开关、扫描进度、文件夹切换、手动重识别、刮削设置与播放回填
- [ ] 单元测试覆盖：云端规则解析、非规范路径聚类、AI 批量 JSON 解析与容错、离线目录防清空、并发限流与 429 退避、`emby.Backend` 契约与跨服续播

### Phase 2：网盘接入（详见 [CLOUD-DRIVE-SPEC.md](./CLOUD-DRIVE-SPEC.md)）
- [ ] 为各网盘后端（OpenList / 115 / 夸克 / UC / 阿里云盘 / 百度 / 123 / 天翼 189 / 移动 139 / 迅雷 / PikPak 等）实现 `MediaFS`（仅提供 `ProbeRoot`、`ListDir`、`ResolvePlay` 与 `Capabilities` 限流参数）
- [ ] 复用本规格书全部识别、AI、TMDB、纯应用内索引、双模式视图、播放回填与三端 UI
