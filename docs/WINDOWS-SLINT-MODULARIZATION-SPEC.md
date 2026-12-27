# Windows Slint 设置页模块化拆分规格（WINDOWS-SLINT-MODULARIZATION-SPEC）

本文档定义 `apps/windows-slint` 设置页超大单文件的模块化重构方案，目标是在 **零 UI 视觉变动、零交互回归、对外接口 100% 兼容** 的前提下，将单文件 5,700+ / 6,200+ 行的设置页拆分为职责清晰的小文件，降低后续维护与 AI 协作上下文成本。

---

## 1. 背景与目标

当前两个核心设置页文件体量过大：
- `apps/windows-slint/ui/pages/settings.slint`：**~5,742 行**（14 个内部控件 + 10 个 Tab 全部堆叠在单文件）
- `apps/windows-slint/src/pages/settings.rs`：**~6,213 行**（主题、ARNet、补帧、播放、弹幕、网络、同步、快捷键、存储、更新、AI 翻译、本地听译、刮削与全部单测混在单文件）

### 核心约束（红线）
1. **零 UI 视觉变动**：不改动任何现有页面布局、像素间距、配色、字号、控件样式、文案结构（ARNet 8 档回归文案除外）。
2. **外部契约 100% 兼容**：
   - `ui/pages/settings.slint` 导出的 `SettingsPage`、`WritebackTaskRow`、`RestoreCandidateRow` 名称、所有 `in` / `in-out` 属性与 `callback` 签名保持不变，`ui/app.slint` 无需做破坏性改动。
   - `src/pages/settings/mod.rs` 通过 `pub use` 重新导出原 `src/pages/settings.rs` 的全部 `pub` 与 `pub(crate)` 项，`src/main.rs`、`src/pages/player.rs` 等调用方无需修改路径。
3. **单测全绿 & 可直接打包**：重构后 `cargo test --release` 全部通过，`cargo build --release` 正常产出 `LinPlayer.exe`。

---

## 2. 路线一：模块化拆分方案

### 2.1 Slint UI 拆分（`ui/pages/settings.slint` → `ui/pages/settings/`）

保留 `ui/pages/settings.slint` 作为入口壳，新增 `apps/windows-slint/ui/pages/settings/` 目录：

| 文件路径 | 职责 |
|---|---|
| `ui/pages/settings/widgets.slint` | 导出设置页共用结构体（`WritebackTaskRow`、`RestoreCandidateRow`）与 14 个公共控件（`SettingCheckRow`、`SettingChip`、`ColorSwatchBtn`、`PreviewOutlinedText`、`SettingActionBtn`、`SettingsPanel`、`SettingRow`、`SliderNumberRow`、`OptionTile`、`ArnetTile`、`ThemePreviewCard`、`MultilineCodeBox`、`NavItem`、`SingleLinePathRow`），并新增轻量公共抽象（见第 3 节） |
| `ui/pages/settings/tab_general.slint` | Tab 0「外观与首页」（`SettingsTabGeneral`） |
| `ui/pages/settings/tab_playback.slint` | Tab 1「播放与字幕」（`SettingsTabPlayback`） |
| `ui/pages/settings/tab_quality.slint` | Tab 2「画质与补帧」（`SettingsTabQuality`，含 ARNet 默认 4 档 + 折叠高级区「高级设置 · 老番线条修复」4 档 + GPU 补帧） |
| `ui/pages/settings/tab_danmaku.slint` | Tab 3「弹幕」（`SettingsTabDanmaku`） |
| `ui/pages/settings/tab_network.slint` | Tab 4「网络与加速」（`SettingsTabNetwork`） |
| `ui/pages/settings/tab_sync.slint` | Tab 5「同步与记录」（`SettingsTabSync`） |
| `ui/pages/settings/tab_shortcuts.slint` | Tab 6「快捷键与手势」（`SettingsTabShortcuts`） |
| `ui/pages/settings/tab_storage.slint` | Tab 7「存储 · 备份 · 关于」（`SettingsTabStorage`） |
| `ui/pages/settings/tab_ai.slint` | Tab 8「AI 字幕与听译」（`SettingsTabAi`） |
| `ui/pages/settings/tab_scrape.slint` | Tab 9「刮削与 AI」（`SettingsTabScrape`） |
| `ui/pages/settings.slint` | 仅保留 `re-export`（`WritebackTaskRow`、`RestoreCandidateRow`）与 `SettingsPage` 导航壳、标题头、顶部操作区与 10 个 Tab 子组件挂载 |

> **Slint 双向绑定注意**：拆到子组件后，凡是 `SettingsPage` 上需要 `in-out property`（如 `TextInput` 绑定或外部读写属性）的字段，在子组件中同样使用 `in-out property` 并通过 `<=>` 与 `SettingsPage` 双向绑定，确保行为与未拆分前完全一致。

### 2.2 Rust 逻辑拆分（`src/pages/settings.rs` → `src/pages/settings/`）

将 `apps/windows-slint/src/pages/settings.rs` 替换为目录模块 `apps/windows-slint/src/pages/settings/`：

| 模块文件 | 职责范围 |
|---|---|
| `mod.rs` | 聚合子模块并 `pub use` 原有全部公开函数/结构体；保留 `load`、`tab_matches`、通用小工具（如 `fmt_bytes`） |
| `theme.rs` | `UiThemeConfig`、主题持久化与加载、`apply_theme_to_ui`、主题/字体/配色/圆角/透明度 setter、首页/详情模糊/日历通知等外观逻辑 |
| `arnet.rs` | `ArnetLevelDto`、`ParsedArnetState`、`parse_arnet_state`、`shader_subtitle_for`、`refresh_shaders`、`refresh_arnet`、`prepare_arnet`、`remove_arnet`、`select_arnet_level`、`set_shader_level` |
| `interp.rs` | `InterpLevelDto`、`refresh_interp`、`select_interp_level`、`install_interp` 等 GPU 补帧逻辑 |
| `playback.rs` | 播放开关、观看阈值、语言/字幕偏好、`mpv.conf` 读写与播放设置相关逻辑 |
| `danmaku.rs` | 弹幕参数、屏蔽词等弹幕设置逻辑 |
| `network.rs` | 代理、预热、预取、CF 优选等网络加速设置逻辑 |
| `sync.rs` | 跨服回传、Trakt、Bangumi、历史记录与同步相关逻辑 |
| `shortcuts.rs` | 快捷键绑定与鼠标手势逻辑 |
| `storage.rs` | 缓存清理、备份导出/导入、二维码导入导出、诊断信息与反馈逻辑 |
| `update.rs` | 更新设置、检查更新、忽略版本、自动检查与下载安装逻辑 |
| `ai.rs` | AI 字幕翻译与本地 ASR 语音听译相关逻辑 |
| `scrape.rs` | 刮削并发、AI 语义识别与规则包相关逻辑 |
| `tests.rs` | `#[cfg(test)]` 单元测试（覆盖全部原有单测 + ARNet 8 档单测） |

> 拆分时若某几个轻量领域代码较少，可按强相关性合理合并（保证单文件控制在 200~800 行以内、无循环依赖、无死代码告警）。

---

## 3. 路线二：零视觉变动的公共抽象

在不改变任何视觉像素的前提下：
1. 在 `ui/pages/settings/widgets.slint` 中统一收拢重复的状态提示横幅与选项组模式（例如 `SettingsBanner` 或在安全位置复用 `SettingChip` 循环数据驱动），避免不同 Tab 中复制粘贴完全相同的 `Rectangle { border-radius: ...; HorizontalLayout { ... } }` 样板。
2. 保持 `apps/windows-slint/Cargo.toml` 已落地的编译优化配置（`opt-level = 2`、`lto = false`、`codegen-units = 16`、`[profile.release.package."*"] opt-level = 3`），待拆分完成后对比生成 `app.rs` 行数与构建耗时。

---

## 4. 后续可选阶段（Phase 2，不在本次范围内）

本次聚焦 `settings.slint` + `settings.rs` 并同步完成 ARNet 8 档定型。验收通过后，如需进一步减负，可按同样规范推进：
- `ui/pages/player_overlay.slint`（3,935 行）与 `src/pages/player.rs`（5,013 行）模块化拆分。
- 评估将 `PlayerOverlayWindow` 独立为单独 `.slint` 编译单元以进一步加速增量编译。
