# 全仓库架构分层与 AI 可读性重构规范 (`ARCHITECTURE-REFACTOR-SPEC.md`)

> 目标：在不改变任何对外行为、不破坏任何跨端契约、零新增外部依赖的前提下，消灭仓库内超千行“上帝文件”，建立清晰的模块边界，显著降低 AI 编程助手的上下文读取成本与误改率。

---

## 1. 重构背景与基线数据

重构前基线统计（仅统计 `core/`、`apps/`、`bindings/` 下 `.go` / `.rs` / `.slint` / `.kt`）：
- **≥ 1000 行的源文件共 46 个**（`.kt` 20、`.rs` 12、`.slint` 8、`.go` 6）。
- Top 超大单文件：
  - `apps/windows-slint/src/pages/player.rs`：**4,908 行**
  - `apps/android/mobile/.../SettingsPage.kt`：**4,557 行**
  - `apps/windows-slint/ui/pages/player_overlay.slint`：**3,753 行**
  - `apps/android/tv/.../SettingsPage.kt`：**3,424 行**
  - `apps/windows-slint/ui/app.slint`：**3,008 行**
  - `apps/windows-slint/src/core/images.rs`：**2,722 行**
  - `apps/windows-slint/src/pages/detail.rs`：**2,681 行**
  - `apps/windows-slint/src/main.rs`：**2,465 行**
  - `apps/android/mobile/.../PlayerPage.kt`：**2,479 行**
  - `apps/android/mobile/.../DetailPage.kt`：**2,479 行**
  - `apps/windows-slint/ui/components.slint`：**2,104 行**
  - `apps/windows-slint/src/pages/localmedia.rs`：**2,043 行**
  - `core/localmedia/scanner.go`：**2,024 行**
  - `core/cloudsync/engine.go`：**1,980 行**
  - `apps/android/tv/.../LocalPosterWallTv.kt`：**1,956 行**
  - `core/uhd/adapter.go`：**1,792 行**
  - `core/localmedia/adapter.go`：**1,694 行**

---

## 2. 统一重构原则与红线

1. **纯结构重构，零行为变更**：不改变 UI 视觉、交互逻辑、RPC 命令名、配置字段名或默认值。
2. **对外接口 100% 向后兼容**：
   - Rust 模块目录化拆分后，`mod.rs` 通过 `pub use` 保持原有对外公开符号不变；
   - Slint 拆出子组件后，原 `.slint` 文件保持原有 `export component` 与全部 `in`/`out`/`in-out`/`callback` 签名不变；
   - Kotlin 同包拆分文件，保持原 Composable 入口签名不变；
   - Go 同包拆分文件，保持导出类型与方法签名不变。
3. **单文件目标体积**：拆分后的业务文件目标 **300–700 行**（合理上限 ≤ 900 行，测试文件可独立为 `tests.rs` / `*_test.go`）。
4. **单测一个不丢**：禁止删除、注释或弱化任何现有单元测试。
5. **零新增依赖**：不改动 `core/go.mod`、`apps/windows-slint/Cargo.toml`、`apps/android/**/build.gradle*`。

---

## 3. 分阶段实施计划与文件所有权边界

> 各阶段独占完全互不重叠的文件集合，支持多子 Agent 并行推进，严禁越界修改其他阶段的文件。

### Phase 0：AI 导航与架构文档（主 Agent）
- 产出：`AGENTS.md`、`core/README.md`、`docs/INDEX.md`、`docs/ARCHITECTURE-REFACTOR-SPEC.md`。

### Phase 1：Windows 播放器与图片引擎拆分 (`WinPlayerRefactor`)
- **独占范围**：
  - `apps/windows-slint/src/pages/player.rs` → 目录模块 `apps/windows-slint/src/pages/player/`（按播放控制、音轨/字幕、弹幕、AI 字幕/听译、事件/状态、单测拆分）
  - `apps/windows-slint/src/core/images.rs` → 目录模块 `apps/windows-slint/src/core/images/`（按缓存、网络拉取、解码/缩放、预取队列、单测拆分）
- **约束**：对外 `pub` API 与原文件 100% 等价，严禁修改 `main.rs` 及其他页面文件。

### Phase 2：Windows 详情页、本地媒体与 `main.rs` 瘦身 (`WinDetailMainRefactor`)
- **独占范围**：
  - `apps/windows-slint/src/pages/detail.rs` → 目录模块 `apps/windows-slint/src/pages/detail/`
  - `apps/windows-slint/src/pages/localmedia.rs` → 目录模块 `apps/windows-slint/src/pages/localmedia/`
  - `apps/windows-slint/src/main.rs` → 提取回调绑定层 `apps/windows-slint/src/wire/`（按导航、播放、详情、媒体库/刮削、设置等模块拆分），让 `main.rs` 瘦身至 ≤ 700 行。
- **约束**：严禁修改 `pages/player*`、`core/images*` 与 `ui/**`。

### Phase 3：Slint UI 组件化拆分 (`SlintUIRefactor`)
- **独占范围**：`apps/windows-slint/ui/**`（严禁修改任何 `.rs` 文件）
- **目标**：
  - `ui/pages/player_overlay.slint` (3,753 行) → 抽离独立子组件至 `ui/pages/player/`（顶栏、底栏控制条、选集面板、音轨/字幕面板、弹幕设置、AI 字幕/听译面板、超分/画质面板等）
  - `ui/components.slint` (2,104 行) → 按基础控件分组拆至 `ui/components/`，由 `components.slint` `export { ... }` 原样重导出，保持零破坏所有现有 import。
  - `ui/pages/player_overlay.slint` 与 `ui/app.slint` 对 Rust 暴露的全部属性与回调签名 **100% 保持不变**。

### Phase 4：Android Mobile 超大页面拆分 (`AndroidMobileRefactor`)
- **独占范围**：`apps/android/mobile/src/main/kotlin/xyz/linplayer/app/ui/**`
- **目标**：
  - `ui/pages/SettingsPage.kt` (4,557 行) → 按设置 Tab/板块拆分到 `ui/pages/settings/`（或同包 `Settings*.kt`），原 `SettingsPage` 入口签名不变。
  - `ui/player/PlayerPage.kt` (2,479 行) → 拆出顶/底控制栏、抽屉/弹窗、手势/状态辅助文件。
  - `ui/pages/DetailPage.kt` (2,479 行) → 拆出头部 Hero、剧集列表、版本/源选择与操作弹窗文件。

### Phase 5：Android TV 超大页面拆分 (`AndroidTvRefactor`)
- **独占范围**：`apps/android/tv/src/main/kotlin/xyz/linplayer/app/tv/**`
- **目标**：
  - `SettingsPage.kt` (3,424 行) → 按设置分组拆分为同包 `Settings*.kt` 文件，保留原 `SettingsPage` 入口。
  - `LocalPosterWallTv.kt` (1,956 行) → 拆分为同包海报墙筛选、网格卡片、挂载/扫描弹窗文件。

### Phase 6：Go Core 超千行核心文件拆分 (`GoCoreRefactor`)
- **独占范围**：`core/localmedia/*.go`、`core/cloudsync/*.go`、`core/uhd/*.go`
- **目标**（同包按职责拆分，对外导出 API 零变化）：
  - `core/localmedia/scanner.go` (2,024 行) → `scanner.go`, `scanner_walk.go`, `scanner_match.go`, `scanner_ai.go` 等
  - `core/localmedia/adapter.go` (1,694 行) → `adapter.go`, `adapter_query.go`, `adapter_stream.go` 等
  - `core/cloudsync/engine.go` (1,980 行) → `engine.go`, `engine_merge.go`, `engine_apply.go` 等
  - `core/uhd/adapter.go` (1,792 行) → `adapter.go`, `adapter_items.go`, `adapter_stream.go` 等

---

## 4. 主 Agent 最终验收标准

全部阶段完成后，由主 Agent 统一执行并验证全绿：
1. **Go Core**：`go vet ./...` + `go test -count=1 ./localmedia/... ./cloudsync/... ./uhd/...` 全通过，`core/go.mod` 无改动。
2. **Windows (Rust + Slint)**：`cargo test`（所有既有单测一个不少且全绿）+ `cargo build --release` 0 error。
3. **Android Mobile & TV**：`./gradlew --no-daemon :mobile:compileDebugKotlin :mobile:testDebugUnitTest :tv:compileDebugKotlin :tv:testDebugUnitTest` 全通过。
4. **契约与门禁**：`python scripts/gen-bindings.py --check` + `bash scripts/check-workflows.sh` 全通过。
5. **重构指标对比**：统计重构前后的超大文件数量与 Top 文件行数下降幅度。
