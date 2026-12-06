# 开发与构建

## 技术栈

| 层 | 技术 | 说明 |
|:--|:--|:--|
| 核心层 | [Go](https://go.dev) | 业务逻辑（Emby / 播放控制 / 弹幕 / 补帧 / 画质增强 / 网络 / 插件运行时），编译为 `lpcore` 动态库经 C ABI 供各端调用 |
| 播放内核 | [libmpv](https://mpv.io) | 核心层 cgo 直接调用 |
| Windows 外壳 | [Rust](https://www.rust-lang.org) + [Slint](https://github.com/slint-ui/slint) | `apps/windows-slint/` 原生桌面端，零外部运行时依赖 |
| Android 外壳 | [Kotlin](https://kotlinlang.org) + Jetpack Compose / Compose for TV | `apps/android/` 手机、平板与 TV 统一工程 |
| 命令绑定 | `bindings/{rust,kotlin,csharp}` | 从 `docs/go-migration/COMMANDS.md` 自动生成 |

## 仓库结构

```text
core/                 Go 核心层（lpcore.dll / liblpcore.so）
apps/
  windows-slint/      Rust + Slint Windows 原生客户端
  android/            Kotlin + Compose（Android 手机 / 平板 / TV）
bindings/             由 COMMANDS.md 自动生成的命令绑定
plugins/              官方插件源码
third_party/libmpv/   libmpv 头文件与导入库（libmpv-2.dll 不入库，CI 现拉）
scripts/              构建、打包与门禁脚本
docs/                 架构规范、命令契约与插件文档
```

## 本地构建（Windows）

```bash
bash scripts/fetch-toolchain.sh     # 拉取项目级 Go + zig 工具链至 .toolchain/
source scripts/env.sh               # 激活工具链（PowerShell: . .\scripts\env.ps1）
bash scripts/pack-win-slint.sh      # 编译核心层与 Rust + Slint 外壳，输出绿色包
```

运行需要 `third_party/libmpv/libmpv-2.dll`（请使用 shinchiro 完整版构建，以支持蓝光 PGS/SUP 图形字幕）。

## 常用门禁

| 命令 | 用途 |
|:--|:--|
| `bash scripts/check-core.sh` | Go 核心层全量门禁（vet / test / 出库 / FFI 契约 / 差分对账 / 插件检查） |
| `bash scripts/check-bindings.sh` | 命令绑定同步校验（`COMMANDS.md ↔ Go ↔ Rust ↔ Kotlin ↔ C#`） |
| `bash scripts/check-workflows.sh` | CI workflow shell 语法与编译期凭据闸门 |
| `bash scripts/check-secrets.sh` | 敏感地址与凭据扫描 |
| `cd apps/windows-slint && cargo test --release` | Windows 原生外壳单测 |

## 版本号与编译期凭据

- **版本号**：由 `apps/windows-slint/Cargo.toml` 的 `version` 定义；CI 构建时通过 `LP_VERSION` 注入 `<主版本>-build<run_number>`。
- **编译期凭据**：弹幕、TMDB、CF 测速、插件市场等编译期凭据通过 `core/cmd/sealsecrets` 注入，详见 [`go-migration/BUILD-SECRETS.md`](go-migration/BUILD-SECRETS.md)。
