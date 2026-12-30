# LinPlayer 文档索引 (`docs/INDEX.md`)

> 面向开发者与 AI 的文档导航。阅读规范前请优先查看标注为 **现行** 的文档，避免误用历史草稿。

---

## 1. 架构与工程规范（现行）

| 文档 | 说明 |
|---|---|
| [../AGENTS.md](../AGENTS.md) | AI 编程助手入口导航、构建命令与硬性红线 |
| [../core/README.md](../core/README.md) | Go Core 41 个包的 4 层依赖分层与命名约定 |
| [ARCHITECTURE-REFACTOR-SPEC.md](ARCHITECTURE-REFACTOR-SPEC.md) | 全仓库架构分层与 AI 可读性重构规范 |
| [go-migration/COMMANDS.md](go-migration/COMMANDS.md) | 跨端命令契约真源（驱动 `scripts/gen-bindings.py`） |
| [SPEC.md](SPEC.md) | 核心架构总规格书 |
| [DEVELOPMENT.md](DEVELOPMENT.md) | 本地开发环境与工具链搭建指南 |
| [BUILD-SECRETS.md](BUILD-SECRETS.md) | 编译期凭据与 CI Secret 守门全表 |
| [RELEASE-RUNBOOK.md](RELEASE-RUNBOOK.md) | 预发布与正式版发版操作手册 |
| [WINDOWS-SLINT-MODULARIZATION-SPEC.md](WINDOWS-SLINT-MODULARIZATION-SPEC.md) | Windows Slint 外壳模块化拆分规范 |

---

## 2. 核心功能规格书（现行）

| 文档 | 覆盖领域 |
|---|---|
| [ONLINE-SUBTITLES-SPEC.md](ONLINE-SUBTITLES-SPEC.md) | 跨端在线字幕搜索、6 大字幕源适配、合规验证交互与主副挂轨规格 |
| [LOCAL-SCRAPER-SPEC.md](LOCAL-SCRAPER-SPEC.md) | 本地目录与网盘统一刮削引擎、MoviePilot 识别词、AI 兜底与海报墙 |
| [CLOUD-DRIVE-SPEC.md](CLOUD-DRIVE-SPEC.md) | 13 家网盘直连驱动、认证流、只读风控与 TV 伴侣页重设计 |
| [AI-TRANSLATION-SPEC.md](AI-TRANSLATION-SPEC.md) | AI 字幕翻译配置、服务商预设与并发管线 |
| [AI-ASR-SPEC.md](AI-ASR-SPEC.md) | AI 听译 / 语音识别字幕规格 |
| [ARNET-SUPER-RES-SPEC.md](ARNET-SUPER-RES-SPEC.md) | ARNet 实时超分着色器规格 |
| [SYNC-DATA-SPEC.md](SYNC-DATA-SPEC.md) | 多端数据同步与 WebDAV/云同步协议 |
| [APP-UPDATE-SPEC.md](APP-UPDATE-SPEC.md) | 应用内自动更新与版本号公式 (`LP_VERSION_CODE`) |
| [backup-format.md](backup-format.md) | 配置导入/导出备份格式 |

---

## 3. UI 与插件系统文档

| 路径 | 说明 |
|---|---|
| [UI_PC.md](UI_PC.md) / [UI_MOBILE_V2.md](UI_MOBILE_V2.md) / [UI_TV.md](UI_TV.md) | PC / Android Mobile / Android TV 界面设计规范 |
| [tv-legacy/README.md](tv-legacy/README.md) | Android 5.0–7.x 低版本原生 View TV 端 (`apps/android-tv-legacy/`) 全套架构、构建、UI、页面与播放器规格 |
| [MOBILE-UHD-UI-SPEC.md](MOBILE-UHD-UI-SPEC.md) / [MOBILE-UI-REDESIGN-SPEC.md](MOBILE-UI-REDESIGN-SPEC.md) / [MOBILE-UI-POLISH-SPEC.md](MOBILE-UI-POLISH-SPEC.md) | Mobile 端改版与打磨记录 |
| [plugin-system/](plugin-system/) / [plugin-ui/](plugin-ui/) / [api/](api/) | 插件系统架构、UI 组件契约与 SDK 类型定义 |
| [DECISIONS.md](DECISIONS.md) / [COVERAGE.md](COVERAGE.md) | 架构决策记录（受 `coverage.py` 门禁校验，勿随意删改路径） |
| [go-migration/](go-migration/) / [spec/](spec/) / [knowledge/](knowledge/) | 历史迁移档案、补充子规格与踩坑知识库 |
