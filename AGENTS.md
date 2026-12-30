# LinPlayer — AI Agent 入口导航 (`AGENTS.md`)

> 本文件面向 AI 编程助手与新加入的开发者，提供最短路径的仓库地图、架构分层、常用命令与硬性红线。完整文档索引见 [docs/INDEX.md](docs/INDEX.md)。

---

## 1. 仓库四层架构地图

```
Linplayer/
├── core/                    # [Layer 1-3] Go 核心层（跨平台唯一业务真源，编为 lpcore.dll / liblpcore.so）
├── bindings/                # [Layer 3]   自动生成的跨语言绑定（Rust / Kotlin / C#），由 docs/COMMANDS.md 驱动
├── apps/
│   ├── windows-slint/       # [Layer 4]   Windows 原生外壳（Rust + Slint）
│   └── android/
│       ├── mobile/          # [Layer 4]   Android 手机端（Kotlin + Jetpack Compose）
│       └── tv/              # [Layer 4]   Android TV 端（Kotlin + Jetpack Compose）
├── scripts/                 # 构建、打包、绑定生成与门禁脚本
├── docs/                    # 规格书与架构文档（索引见 docs/INDEX.md）
├── plugins/                 # 内置插件源码
└── third_party/libmpv/      # libmpv 头文件与运行时 DLL（完整 DLL 由 CI 现拉）
```

### Go Core 四层依赖规范（详见 `core/README.md`）
依赖方向**严格自上而下**，禁止反向依赖或循环依赖：
1. **L0 基础设施**：`bus`, `ffi`, `config`, `paths`, `fsx`, `httpx`, `net`, `secrets`, `imgcache`, `internal`
2. **L1 数据源与媒体**：`emby`, `uhd`, `clouddrive`, `localmedia`, `datasource`, `source`, `media`
3. **L2 播放与增强**：`player`, `danmaku`, `segments`, `shaders`, `interp`, `translate`, `transcribe`, `ranking`, `download`, `plugin`, `mihomo`
4. **L3 应用编排与命令入口**：`commands`, `sourcecmd`, `companion`, `account`, `prefs`, `history`, `sync`, `cloudsync`, `aggregate`, `blocklist`, `serverbatch`, `system`

---

## 2. 新增/修改功能的标准路径

1. **后端逻辑**：在 `core/<domain>/` 实现业务，优先保持单文件 300–700 行（按 `types.go` / `service.go` / `store.go` / `commands.go` 拆分）。
2. **命令契约**：若新增跨端命令：
   - 在 `core/commands/` 或对应模块注册 handler；
   - 在 `docs/COMMANDS.md` 声明命令；
   - 运行 `python scripts/gen-bindings.py` 同步生成 `bindings/{rust,kotlin,csharp}`。
3. **三端外壳**：
   - Windows：`apps/windows-slint/src/pages/<feature>/` + `apps/windows-slint/ui/pages/`（纯逻辑与 Slint UI 解耦，回调注册下沉到 `src/wire/`）。
   - Android Mobile：`apps/android/mobile/src/main/kotlin/xyz/linplayer/app/ui/`
   - Android TV：`apps/android/tv/src/main/kotlin/xyz/linplayer/app/tv/`

---

## 3. 常用构建与门禁命令（Windows PowerShell 5.1）

> **注意**：所有 Go CGO 命令前必须加载项目工具链并将 `third_party/libmpv` 加入 `PATH`。

```powershell
# 1. Go 核心层单元测试（指定包）
Push-Location core; . ..\scripts\env.ps1; $env:PATH = "$PWD\..\third_party\libmpv;$env:PATH"
go vet ./...; go test -count=1 ./localmedia/... ./clouddrive/... ./player/...
Pop-Location

# 2. 构建 Windows 核心库 lpcore.dll
bash scripts/build-core.sh build/pack-slint/LinPlayer

# 3. 构建 Windows 原生外壳 (Rust + Slint)
Push-Location apps/windows-slint; cargo check; cargo test; cargo build --release; Pop-Location

# 4. Android 编译与单测
Push-Location apps/android
.\gradlew.bat --no-daemon :mobile:compileDebugKotlin :mobile:testDebugUnitTest
.\gradlew.bat --no-daemon :tv:compileDebugKotlin :tv:testDebugUnitTest
Pop-Location

# 5. 全套门禁校验
python scripts/gen-bindings.py --check
bash scripts/check-workflows.sh
bash scripts/check-core.sh
bash scripts/check-bindings.sh
```

---

## 4. 硬性红线（不可违反）

1. **审慎控制外部依赖**：Go 核心层优先使用标准库实现；确需引入纯 Go 无 CGO 依赖（如解压库）须经维护者确认并评估体积与安全边界。
2. **数据源严格只读**：本地目录刮削与所有网盘驱动**绝不**向用户目录/网盘写入 `.nfo`、海报或任何文件；扫描阶段不拉取播放直链；云盘播放预取并发严格限制在 **1–2 线程** 防风控。
3. **契约与门禁同步**：增删命令必须同步 `docs/COMMANDS.md` 并通过 `gen-bindings.py --check`；`if:` 中严禁直接引用 `secrets.*`。
4. **单文件体积控制**：新增或重构源文件目标 **300–700 行**，原则上不超过 **1000 行**；禁止往已有大文件继续堆砌无关职责。
5. **零隐私泄露**：严禁打印或提交 `userdata/config.json`、`scripts/.local/*.local` 中的真实 Cookie / Token / API Key。
6. **CodeGraph 优先**：本仓库已建 `.codegraph/` 索引，定位符号与调用链时优先使用 `codegraph_explore`（`projectPath: "d:/WorkProgram/Linplayer"`）。
