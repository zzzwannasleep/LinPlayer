# LinPlayer 多端应用更新系统与旧壳清理设计规范（APP-UPDATE-SPEC）

> **文档状态**：正式施工规范（基于仓库真实代码审计编写）  
> **适用端**：Go Core (`core/`) · Windows Native (`apps/windows-slint/`, Rust + Slint) · Android Mobile (`apps/android/mobile/`) · Android TV (`apps/android/tv/`) · CI/Release (`.github/workflows/`, `scripts/`)  
> **明确废弃**：Windows C# Avalonia 旧壳（`apps/windows/`）不再做任何修复，纳入本文档第 6 章彻底下线与清理。

---

## 1. 背景与目标

### 1.1 现状问题总览（基于代码审计）

基于仓库当前实现，现役更新链路存在四类系统性缺陷：

| 编号 | 级别 | 现状根因（精确位置） | 用户可见故障 |
| --- | --- | --- | --- |
| **U-1** | P0 | `apps/windows-slint/src/pages/settings.rs` 读取 `latest_version`/`notes`/`state`/`percent`，与 Core 返回的 `update.version`/`update.notes`/`phase`/`downloaded`/`total` 契约完全错位；且 `installUpdate` 返回 `action:"restart"` 后未退出进程 | Windows 原生端更新状态显示错乱、进度恒 0%、覆盖脚本干等 120s 后强行覆盖被锁文件 |
| **U-2** | P0 | `apps/android/shared/src/main/kotlin/xyz/linplayer/app/LinPlayerApp.kt` 将 `BuildConfig.VERSION_NAME`（取自 `Cargo.toml`，无 `-buildN`）传给 `CoreClient.start()`；`core/ffi/main.go:113-115` 无条件用它覆盖了 `liblpcore.so` 通过 `-ldflags -X` 注入的 `system.Version` | Android 端更新后仍上报 `2.0.0`，陷入无限提示更新死循环 |
| **U-3** | P0 | `core/system/update_install.go` 的 `fetchAsset` 仅校验 `AssetSize`，**未校验 `SHA256SUMS.txt`**；`updateDir()` 位于 `paths.CacheDir()/update`，会被「清理缓存」误删 | 代理/镜像投毒风险；半下载/篡改包可进入解压覆盖；清理缓存直接毁掉待装更新 |
| **U-4** | P0 | `apps/android/{mobile,tv}/build.gradle.kts` 在缺 `keystore.properties` 时静默回退 `debug` 签名；`scripts/pack-android.sh` 只检查 `META-INF/*.RSA` 与 `APK Sig Block 42` 魔数，不校验证书主体/指纹；`publish.yml` 缺产物不阻断发布 | Debug 签名包混入正式发行，导致老用户覆盖安装失败（签名冲突）；残缺 Release 被设为 `latest` |
| **U-5** | P1 | `core/system/update.go` 检查无缓存、无 ETag，`system.downloadUpdate` 二次请求 GitHub API；无公共代理自动 fallback；`UpdateProxy` 无 URL 合法性校验；`?per_page=10` 无翻页、未过滤非客户端 Release（如 `libmpv-android-*`、`interp-runtime-*`） | 墙内频繁超时或触发 GitHub 未认证 60 次/小时限流；TOCTOU 快照不一致 |
| **U-6** | P1 | `apply-update.ps1` 超时 120s 后仍执行 `robocopy`；缺少 `/XD userdata` 防御性排除；无关键二进制备份与回滚；失败仍删除 `staged/`；无下次启动失败告警 | Windows 更新中途失败可能导致程序目录损坏且无从回滚与排查 |
| **U-7** | P1 | `updState` 无任务代数（generation）保护；不支持 `Range` 断点续传；无磁盘空间预检；不清理历史版本安装包/脚本 | 并发取消+重下竞态覆盖状态；弱网每次从 0 重下；磁盘爆满 |
| **U-8** | P1 | `parseVersion`/`CompareVersions` 仅识别 `-buildN` 与 `-pre`，忽略 `-alpha`/`-beta`/`-rc`/`-dev`，且把 `-buildN` 排在 `isPre` 之前；Android `versionCode` 忽略 `run_number` | 预发布版本号偏序错误；同 `x.y.z` 下不同构建无法区分 `versionCode` |
| **U-9** | P1 | `assetKeywordSetsFor` 未在 Android `arm64` 排除 `-tv-`，`androidABI` 未知分支误回退 `runtime.GOARCH`，非 Win/Android 分支误回退 `"linux"`；`stageZip` 未拦截 Windows 盘符相对路径、symlink 与 Zip Bomb | 潜在跨形态错配 APK；恶意压缩包安全隐患 |
| **U-10** | P2 | Android Mobile 进入设置/关于无视 `auto_check` 强查且吞错报「已是最新」；`REQUEST_INSTALL_PACKAGES` 授权返回后不自动续装；`FileProvider.getUriForFile` 未捕获异常；TV 端缺代理设置、进度条、长日志被 `maxLines=12` 截断；全端缺「忽略此版本」与播放中延后弹窗；Windows Slint 缺启动自动检查与完整更新 UI | 体验割裂、误导用户、TV 盒子装包中断 |
| **U-11** | P2 | `scripts/release.sh` 漂移（未打 TV 包、输出路径误指 `build/pack`、指引过时 `git push origin v$VER`、仍调只检查旧壳的 `check-style.sh`）；`apps/windows/` 旧壳及 `LinPlayer-Windows-v*.zip` fallback 残留 | 发版脚本不可用；死代码持续拖累维护与门禁 |

### 1.2 核心目标

1. **正确性**：全端版本号单一权威源、单调递增构建号、严格可测的 SemVer 预发布偏序，根治无限更新循环与降级伪装升级。
2. **安全性（供应链红线）**：强制 `SHA256SUMS.txt` 摘要校验、`stageZip` 防越界/防 symlink/防 Zip Bomb、Android Release 严禁 debug 签名、严禁 UI 传入下载 URL。
3. **韧性（老用户升级红线）**：代理自动 fallback、ETag/TTL 缓存、快照复用、断点续传、并发代数保护、Windows 覆盖前备份 + 失败回滚 + 保护 `userdata/`、失败保留现场并提示。
4. **一致性与克制**：聚焦 **Go Core + Windows Slint + Android Mobile + Android TV + CI/Release** 四条现役链路，彻底清理 Windows C# Avalonia 旧壳与死代码。

### 1.3 红线约束（所有并行 PR 必须遵守）

- **老用户数据红线**：Windows 更新脚本严禁使用 `/MIR` 或删除安装目录；必须显式 `/XD userdata`；`userdata/` 内账号、历史、插件配置必须零损失。
- **签名连续性红线**：`ANDROID_KEYSTORE_BASE64` 缺失时正式构建与发版流水线必须硬失败，绝不允许静默回退 `debug` 签名。正式包证书 SHA-256 指纹变化时必须阻断发布。
- **升级链路安全红线**：`system.downloadUpdate` 绝不接受 UI 传入任意 URL；安装包必须经过 Core 侧 `SHA256SUMS.txt` 校验通过后才允许进入 `ready` / 解压 / 拉起系统安装器。
- **非破坏式检查红线**：「检查更新失败（断网/限流/代理失败）」与「已是最新版本」必须严格区分，严禁将错误吞成「已是最新」。
- **默认不打扰红线**：`update_auto_check_optin` 默认值保持 `false`；播放中禁止弹窗打断用户；支持「忽略此版本」。

---

## 2. 总体更新链路架构与状态机

### 2.1 端到端架构流

```mermaid
flowchart LR
    subgraph CI["CI / Release 流水线"]
        Cargo["apps/windows-slint/Cargo.toml (基础 SemVer)"]
        RunNum["github.run_number (构建号)"]
        BuildWin["build-windows (pack-win-slint.sh)"]
        BuildMob["build-mobile (pack-android.sh arm64-v8a)"]
        BuildTV["build-tv (pack-android.sh tv)"]
        SignGate["apksigner 验签闸门 (拒绝 Debug / 校验指纹)"]
        Sum["SHA256SUMS.txt 生成"]
        GH["GitHub Releases (*-pre / latest)"]
        Cargo --> BuildWin & BuildMob & BuildTV
        RunNum --> BuildWin & BuildMob & BuildTV
        BuildMob & BuildTV --> SignGate
        BuildWin & SignGate --> Sum --> GH
    end

    subgraph Core["Go Core 更新引擎 (core/system)"]
        Ver["SemVer + buildN 解析比较"]
        Cache["检查缓存 (ETag + TTL + Release 快照)"]
        Proxy["代理校验 + 公共代理自动 Fallback"]
        Picker["非客户端过滤 + 变体/ABI 精确匹配"]
        DL["Range 断点续传 + generation 代数 + 空间预检"]
        Verify["强制 SHA256SUMS.txt 校验"]
        Dir["paths.UpdateDir() (独立于 CacheDir)"]
        Stage["stageZip 安全解压 (防盘符/symlink/Bomb)"]
        Script["apply-update.ps1 (等退出/备份/回滚/日志)"]
        Ver --> Cache --> Proxy --> Picker --> DL --> Verify --> Dir --> Stage --> Script
    end

    subgraph Clients["现役宿主端"]
        Win["Windows Slint (优雅退出 / 完整 UI)"]
        Mob["Android Mobile (权限续装 / 不强查)"]
        TV["Android TV (代理配置 / 进度条 / 盒子兜底)"]
    end

    GH --> Proxy
    Win & Mob & TV <--> Core
    Dir --> Mob & TV
    Script --> Win
```

### 2.2 Core 更新任务状态机（`updState`）

```mermaid
stateDiagram-v2
    [*] --> idle
    idle --> downloading: "system.downloadUpdate (gen++)"
    downloading --> verifying: "文件写满且 Size 匹配"
    verifying --> ready: "SHA256 校验通过 (原子 rename)"
    verifying --> failed: "SHA256SUMS 缺失 / 不匹配 (删除坏包)"
    downloading --> failed: "网络错误 / 空间不足 / URL 缺失"
    downloading --> idle: "system.cancelUpdate (cancel ctx, 保留 .part 供续传)"
    verifying --> idle: "system.cancelUpdate"
    ready --> staging: "桌面端 system.installUpdate"
    staging --> restarting: "stageZip + 脚本启动成功"
    staging --> failed: "不可写 / 解压校验失败 / 脚本起不来"
    ready --> idle: "Android 交出 APK 后保持或按新版本覆盖"
    failed --> downloading: "重试 (gen++)"
    failed --> idle: "system.cancelUpdate / 重置"
    restarting --> [*]: "宿主优雅退出, 脚本接管覆盖"
```

> 说明：`phase` 对外仍保持兼容并扩展为枚举 `idle | downloading | verifying | staging | ready | failed | restarting`。现有 UI 轮询逻辑只需把 `downloading | verifying | staging` 均视为进行中状态。

---

## 3. 版本号体系与 CI/Release 契约设计

### 3.1 统一版本号权威源

为避免重复引入已废弃的根 `VERSION` 文件，沿用仓库现行事实：

- **基础 SemVer 权威源**：`apps/windows-slint/Cargo.toml` 的 `[package].version`（例如 `2.0.0`）。
  - 已引用方：`build.yml`、`scripts/build-core.sh`、`scripts/build-core-android.sh`、`scripts/pack-win-slint.sh`、`scripts/build-lp.sh`、`scripts/release.sh`、`apps/android/{shared,mobile,tv}/build.gradle.kts`、`core/cmd/lp/main.go`、`core/plugin/market_official_test.go`。
- **完整发行版本号（`LP_VERSION`）**：
  - CI 预发布/默认构建：`<BASE>-build<github.run_number>`（如 `2.0.0-build105`），对应 GitHub pre-release tag 为 `v2.0.0-build105-pre`。
  - 正式版晋升（`publish.yml`）：tag 为 `v2.0.0-build105`（或手动指定的 `v2.0.0`），与安装包内注入的版本串严格一致。
  - 本地开发构建：`<BASE>-dev`（如 `2.0.0-dev`）。
- **Android `versionCode` 单调递增契约（`LP_VERSION_CODE`）**：
  - 废弃旧公式 `major*10000 + minor*100 + patch`（同 `x.y.z` 下所有 `-buildN` 的 `versionCode` 全部相等，无法区分升级与防止降级）。
  - 新公式（上限满足 Android `Int` 最大值 `2_147_483_647`）：
    - 若存在 `-buildN`：`versionCode = major * 100_000_000 + minor * 1_000_000 + patch * 10_000 + min(build, 9999)`
    - 若为同 `x.y.z` 纯正式版（无 `-buildN`）：`versionCode = major * 100_000_000 + minor * 1_000_000 + patch * 10_000 + 9999`
    - *风险防御*：当仓库未来 `github.run_number >= 9999` 时，Gradle 与 CI 改用显式 `LP_VERSION_CODE`（如 `major * 1_000_000_000` 超界风险前先评估；目前 2.x 远低于 21，且 `build` 在 0~9998 范围内足够数年使用；同时在 CI 中校验 `build < 9999` 并打印警告，也可通过 `LP_VERSION_CODE` 环境变量覆盖）。
    - **重要兼容验证**：升级前必须确认历史已发布线上包的最大 `versionCode`（旧公式 `2.0.0` = `20000`），新公式 `2.0.0-build1` = `200_000_001` > `20000`，严格单调大于历史所有包，保证老用户无缝覆盖安装！

### 3.2 全端版本注入契约表

| 产物 | 注入入口 | 环境变量 / 参数 | 运行时读取源 | 禁止行为 |
| --- | --- | --- | --- | --- |
| Go Core (`lpcore.dll` / `liblpcore.so`) | `scripts/build-core.sh`、`scripts/build-core-android.sh` | `-ldflags "-X linplayer/core/system.Version=$LP_VER"` | `system.Version` | 禁止被宿主传来的裸 `x.y.z` 覆盖 |
| Windows Native (`LinPlayer.exe`) | `apps/windows-slint/build.rs` | `LP_VERSION` → `cargo:rustc-env=LP_VERSION` + `VERSIONINFO` | `env!("LP_VERSION")` | 禁止只写 `2.0.0` 丢失 `-buildN` |
| Android Shared/Mobile/TV | `apps/android/*/build.gradle.kts` | `LP_VERSION` / `-Plp.version`、`LP_VERSION_CODE` / `-Plp.versionCode` | `BuildConfig.VERSION_NAME`、`versionName`、`versionCode` | 禁止忽略 `LP_VERSION` 直接只读 `Cargo.toml` |

**`LinPlayerApp.onCreate` 与 `core/ffi/main.go` 根治方案（U-2）**：

1. `apps/android/shared/build.gradle.kts`、`mobile/build.gradle.kts`、`tv/build.gradle.kts` 统一抽取函数读取：
   - `lpVersion = findProperty("lp.version") ?: System.getenv("LP_VERSION") ?: cargoTomlVersion`
   - `lpVersionCode = (findProperty("lp.versionCode") ?: System.getenv("LP_VERSION_CODE"))?.toIntOrNull() ?: computeVersionCode(lpVersion)`
2. `scripts/pack-android.sh` 计算好 `LP_VER`（与 `build-core-android.sh` 同口径）并透传 `-Plp.version="$LP_VER"` 给 Gradle。
3. **`core/ffi/main.go` 守卫**：
   - 将 `system.Version` 的默认值与 `-ldflags` 注入值视为**核心层权威编译版本**。
   - 若 `system.Version` 在编译期已被注入有效非开发值（非空且不等于 `"0.0.0"` / `"0.0.0-dev"`），`lp_init` **不再允许** `hostCfg.Version` 将其覆盖（仅记录 `bus.Logf("warn", ...)` 当宿主传入值与 `system.Version` 不一致时，便于 CI/真机第一时间发现漂移）。
   - 同时保留当 `system.Version == ""` 或 `"0.0.0"`（极少数未传 ldflags 的测试场景）时回退采用 `hostCfg.Version`。
4. **`LinPlayerApp.onCreate()`**：
   - `CoreClient.start(dataDir = filesDir.absolutePath, version = BuildConfig.VERSION_NAME, variant = BuildConfig.APP_VARIANT)`（或传空串让 Core 用内建值，但传正确带 `-buildN` 的 `BuildConfig.VERSION_NAME` 便于双方一致性校验日志）。
   - `BuildConfig.APP_VARIANT` 在 `:mobile` 固定为 `"mobile"`，在 `:tv` 固定为 `"tv"`，由 `mobile/build.gradle.kts` / `tv/build.gradle.kts` 通过 `lp_init` 传入 `hostCfg.Variant`（彻底杜绝只靠 ABI 猜端型）。

> **同步修掉 Android 设置页展示版本不一致**：`AboutAndUpdatePanel` 与 `TvAboutGroup` 优先显示 Core 返回的 `prefs.getUpdateSettings.current_version`（即 `system.Version`）。

### 3.3 `parseVersion` / `CompareVersions` 重构设计（U-8）

支持完整 SemVer + 预发布通道 + `-buildN` 偏序关系。

#### 解析结构体

```go
type preRank int

const (
    preDev     preRank = 1 // -dev
    preAlpha   preRank = 2 // -alpha, -alpha.N, -alphaN
    preBeta    preRank = 3 // -beta, -beta.N, -betaN
    preRC      preRank = 4 // -rc, -rc.N, -rcN
    preGeneric preRank = 5 // -pre, -pre.N, -buildN-pre, -buildN (预发布构建)
    preStable  preRank = 6 // 正式版（无预发布标记）
)

type parsedVersion struct {
    major, minor, patch int64
    rank                preRank
    preNum              int64 // alpha/beta/rc/dev 后的序号，无则为 0
    build               int64 // -buildN 的构建号，无则为 0
    hasBuild            bool
    hasPreFlag          bool  // 显式带 -pre
}
```

#### 规则与偏序优先级

1. **剥离前缀与构建元数据**：去掉前后空白、前导 `v`/`V`，丢弃 `+buildmeta`（如 `+commit`）。
2. **核心三段**：匹配开头的 `^(\d+)\.(\d+)\.(\d+)`；缺失则判定为无效版本。
3. **预发布后缀拆分**（仅看首个 `-` 之后的部分，转小写；**严格边界匹配**，避免 `-preview-x` 被误判为 `-pre`）：
   - 提取 `-build(\d+)\b` → `build = N`, `hasBuild = true`。
   - 提取预发布阶段标识（按单词边界匹配，兼容 `.N` 与紧贴 `N`）：
     - `dev(?:\.?(\d+))?\b` → `preDev`, `preNum = N`
     - `alpha(?:\.?(\d+))?\b` → `preAlpha`, `preNum = N`
     - `beta(?:\.?(\d+))?\b` → `preBeta`, `preNum = N`
     - `rc(?:\.?(\d+))?\b` → `preRC`, `preNum = N`
     - `pre\b` → `hasPreFlag = true`
   - 若没有任何 `dev/alpha/beta/rc/pre` 标识：
     - **语义关键点（兼顾历史与正式版）**：仓库的正式版晋升流程（`publish.yml`）会把 `v2.0.0-build100-pre` 晋升为 `v2.0.0-build100`（不带 `-pre`），而纯手打正式版为 `v2.0.0`。因此：
       - 若 `hasBuild == false`：一定是 `preStable`（`rank = 6`）。
       - 若 `hasBuild == true` 且 `!hasPreFlag`：`rank = preStable`（代表已晋升的正式构建 `2.0.0-build100`）。
       - 若 `hasBuild == true` 且 `hasPreFlag`：`rank = preGeneric`（代表预发布构建 `2.0.0-build100-pre`）。
4. **比较顺序（逐级比较，非零即返回）**：
   1. `major`
   2. `minor`
   3. `patch`
   4. `rank` 分类规则：
      - 当**一边是 `dev/alpha/beta/rc`（标准预发布），另一边是 `preStable` 且无 `-buildN`** 时：`preStable > rc > beta > alpha > dev`（**正式版永远高于同 `x.y.z` 预发布版**，如 `2.0.0 > 2.0.0-rc.1 > 2.0.0-beta.2 > 2.0.0-alpha.1 > 2.0.0-dev.1`）。
      - 当**两边都带 `dev/alpha/beta/rc`** 时：先比 `rank`，再比 `preNum`，再比 `build`。
      - 当**两边都是同 `x.y.z` 的 `-buildN` / `-buildN-pre` 渠道**：先比 `build`（确保 `2.0.0-build91-pre > 2.0.0-build88-pre`），再比 `rank`（确保晋升后的正式版 `2.0.0-build91 > 2.0.0-build91-pre`）。
      - 当**一边是纯正式版 `2.0.0`（无 build）另一边是 `2.0.0-build100-pre`** 时：纯正式版 `2.0.0 > 2.0.0-build100-pre`（正式版永远高于同 `x.y.z` 预发布版）。
      - 当**一边是纯正式版 `2.0.0` 另一边是已晋升的 `2.0.0-build100`**：按 `build` 比较，`2.0.0-build100 > 2.0.0`（因为 `publish.yml` 实际以 `v2.0.0-buildN` 发布正式版，避免用户从 `2.0.0` 升级不到 `2.0.0-build100`）。
   5. **`-preview-x` 回归保护**：不含独立 `-pre\b` 边界、`dev/alpha/beta/rc` 或 `buildN` 时，按 `preStable` 处理，与 `2.0.0` 判等（保留原有用例 `TestCompareVersions_preview不算预览版`）。

> 施工要求：将上述比较矩阵写成完整的表驱动单元测试（见第 9.1 节），确保每一种组合均具备自反性、反对称性与可传递性（避免 `sort`/选最大值时出现环）。

**无环性检查表（关键样例）**：
`2.0.0-dev.1 < 2.0.0-alpha.1 < 2.0.0-alpha.2 < 2.0.0-beta.1 < 2.0.0-rc.1 < 2.0.0-rc.2 < 2.0.0-build1-pre < 2.0.0-build99-pre < 2.0.0 < 2.0.0-build1 < 2.0.0-build99 < 2.0.1-alpha.1 < 2.0.1`

Wait — 再仔细核对 `2.0.0-build91` 与 `2.0.0-build92-pre` 的关系！
- 在 **prerelease 渠道**：用户装了 `2.0.0-build91`（正式版），次日主干推了 `2.0.0-build92-pre`（更新代码！），用户理应能检测到 `2.0.0-build92-pre`！
- 在 **stable 渠道**：GitHub `/releases/latest` 只会返回非 prerelease 正式版，所以不会看到 `2.0.0-build92-pre`，只会看到下一个 `2.0.0-build100`。
- 因此最终**严格全序**（无任何环，满足传递性）为：
  1. 先比 `(major, minor, patch)`；
  2. 如果任意一方是 `dev / alpha / beta / rc` 且另一方不是，则 `dev/alpha/beta/rc < (preStable/buildN)`；如果双方都是 `dev/alpha/beta/rc`，先比 `(rank, preNum)` 再比 `build`；
  3. 否则（均属于 `buildN` / `buildN-pre` / 纯 `x.y.z`）：
     - 若**双方均无 `build`**（如 `2.0.0` vs `2.0.0-pre`）：比 `isStable`（`2.0.0 > 2.0.0-pre`）；
     - 若**至少一方有 `build`**：先比 `build`（未带 `-buildN` 视为 `0`；例外：`2.0.0` 无 build 与 `2.0.0-buildN-pre` 比较时，**稳定版渠道由 API 决定不会遇到 `-pre`**，而在全序比较中直接把 `(major, minor, patch, isBuildPreTier, build, !isPre)` 作为元组即可做到 **100% 严格传递**！）：
       - 元组键：`tier = 0`（dev/alpha/beta/rc），`tier = 1`（有 `-buildN` 且带 `-pre` 或无 `-buildN` 带 `-pre`），`tier = 2`（正式版，无 `-pre`）—— **只在同 channel 或晋升判断时**：
       - 具体推荐**双模严格全序**（函数签名保持 `CompareVersions(a, b string) int`，或新增 `CompareVersionsForChannel(a, b, channel string) int`）：
         - **默认 `CompareVersions(a, b)`（严格全序，保证 `PickNewestRelease` 绝对无环）**：
           - 键 1：`major, minor, patch`
           - 键 2：`isSemverPre`（`dev/alpha/beta/rc` = 0，其余 = 1）
           - 键 3（仅当 `isSemverPre == 0`）：`rank (dev<alpha<beta<rc), preNum`
           - 键 4：`build`（无 `-buildN` 时为 0）
           - 键 5：`!hasPreFlag`（0 = `-pre`，1 = 非 `-pre`）
         - 校验几个核心场景：
           - `2.0.0 > 2.0.0-rc.2 > 2.0.0-beta.1 > 2.0.0-alpha.1 > 2.0.0-dev.1` ✅
           - `2.0.0-build91-pre > 2.0.0-build88-pre` ✅
           - `2.0.0-build91 > 2.0.0-build91-pre` ✅
           - `2.0.0-build92-pre > 2.0.0-build91` ✅（预览版渠道追新不漏）
           - `2.0.0-build100 > 2.0.0` ✅（正式版晋升追新不漏）
           - `2.0.0 > 2.0.0-pre` ✅
           - `2.0.0-preview-x == 2.0.0` ✅
           - `2.0.0-build100-pre > 2.0.0`（注意：`stable` 渠道因为只查 `/releases/latest` 且过滤 `prerelease==true`，**永远不会**把 `2.0.0-build100-pre` 推给正式版用户！）
           - 若要进一步防误用：在 `CheckUpdate` 中，当 `channel == "stable"` 时强制拒绝 `rel.Prerelease == true` 或 `parseVersion(rel.TagName).hasPreFlag == true` 的 Release。

---

## 4. Core 更新引擎详细设计

### 4.1 精确跨语言 JSON 契约

> 所有返回结构体保持具名 struct + 明确 json tag，兼容现有字段名门禁（`check-android-fields.py`）与三端绑定（`COMMANDS.md`）。

#### 4.1.1 `system.checkUpdate`

请求参数（全部可选，兼容空对象 `{}`）：

```json
{
  "force": false,
  "variant": "mobile"
}
```

- `force`（bool，可选）：`true` 时跳过内存 TTL 缓存，但仍可发送 `If-None-Match` ETag 节省 GitHub 配额。手动点「检查更新」传 `true`，后台自动检查传 `false`。
- `variant`（string，可选）：`"desktop" | "mobile" | "tv"`；省略时优先使用 `lp_init` 传入的 `hostCfg.Variant`。

响应 `CheckResult`：

```go
type UpdateInfo struct {
    Tag         string `json:"tag"`
    Version     string `json:"version"`
    Name        string `json:"name"`
    Notes       string `json:"notes"`
    HTMLURL     string `json:"html_url"`
    Prerelease  bool   `json:"prerelease"`
    AssetName   string `json:"asset_name"`
    AssetURL    string `json:"asset_url"`
    AssetSize   int64  `json:"asset_size"`
    SHA256      string `json:"sha256,omitempty"`       // 可选：来自 SHA256SUMS.txt 预解析值（下载时强制二次拉取/校验）
    ChecksumURL string `json:"checksum_url,omitempty"` // 对应 Release 的 SHA256SUMS.txt 下载地址
}

type CheckResult struct {
    HasUpdate     bool        `json:"has_update"`
    Current       string      `json:"current"`
    Update        *UpdateInfo `json:"update"`
    CanSelfUpdate bool        `json:"can_self_update"`
    Ignored       bool        `json:"ignored"`                  // 该版本是否被用户设置为了 ignored_version
    LastError     string      `json:"last_update_error,omitempty"` // 上次桌面覆盖脚本失败诊断摘要（若有）
    FromCache     bool        `json:"from_cache,omitempty"`
}
```

#### 4.1.2 `system.downloadUpdate`

请求参数（**严禁接收 URL**，仅允许可选 `tag` 与 `variant` 做一致性确认）：

```json
{
  "tag": "v2.0.0-build105"
}
```

- 执行规则：
  1. 优先复用 `CheckUpdate` 缓存中匹配 `channel` + `variant`（且若传了 `tag` 则 `tag` 匹配）的 `UpdateInfo` 快照，**不再二次请求 GitHub API**。
  2. 仅当内存快照不存在或已过期且超过快照宽限期（如 30 分钟）时，才触发一次带 ETag 的 `CheckUpdate`。
  3. 若 `info.AssetURL == ""`，返回 `ENotFound`；若 `info.ChecksumURL == ""`，返回错误明确提示「该版本缺少 `SHA256SUMS.txt` 校验文件，已阻止下载，请前往发布页核对」。
  4. 立即启动后台 goroutine 并返回当前 `UpdateProgress` 快照。

#### 4.1.3 `system.updateProgress`

响应 `UpdateProgress`：

```go
type UpdateProgress struct {
    Phase      string `json:"phase"`       // idle | downloading | verifying | staging | ready | failed | restarting
    Tag        string `json:"tag"`
    AssetName  string `json:"asset_name"`
    File       string `json:"file"`
    Error      string `json:"error"`
    ErrorCode  string `json:"error_code,omitempty"` // network | rate_limit | checksum_missing | checksum_mismatch | disk_full | extract_failed | not_writable | cancelled
    Downloaded int64  `json:"downloaded"`
    Total      int64  `json:"total"`
    Percent    int    `json:"percent"`     // 0~100，未知 total 时为 -1（Core 统一算好，防各端公式分叉）
    Generation uint64 `json:"generation"`  // 当前任务代数
    ProxyUsed  string `json:"proxy_used,omitempty"` // 实际命中的代理（"" 表示直连）
}
```

#### 4.1.4 `system.cancelUpdate`

保持现有接口，递增 `generation` 并取消 `ctx`：
- **默认保留 `.part` 文件**以便下次断点续传；仅当传 `{"discard": true}` 时删除 `.part`。

#### 4.1.5 `system.installUpdate`

响应 `InstallResult`：

```go
type InstallResult struct {
    Action string `json:"action"` // "restart" | "apk"
    File   string `json:"file"`
}
```

- 进入 `staging` 前再次确认 `phase == "ready"` 且目标文件存在、已通过校验标记匹配（同目录 `<asset>.sha256.ok` 或内存 `verifiedTag+verifiedSHA`）。

#### 4.1.6 `prefs.getUpdateSettings` / `prefs.setUpdateSettings`

在 `config.Prefs` 新增：

```go
UpdateIgnoredVersion string `json:"update_ignored_version"`
```

在 `prefs.UpdateSettings` 新增：

```go
type UpdateSettings struct {
    Channel         string   `json:"channel"`
    AutoCheck       bool     `json:"auto_check"`
    Proxy           string   `json:"proxy"`
    Proxies         []string `json:"proxies"`
    CurrentVersion  string   `json:"current_version"`
    CanSelfUpdate   bool     `json:"can_self_update"`
    IgnoredVersion  string   `json:"ignored_version"`
    LastUpdateError string   `json:"last_update_error,omitempty"` // 若检测到上次安装失败标记
}
```

`prefs.setUpdateSettings` 新增支持可选字段：
- `ignored_version`（string）：传入版本 tag（如 `"v2.0.0-build105"`）表示忽略该版本；传入 `""` 表示清除忽略；未传则不动。
- `proxy`（string）：保存前执行 `validateProxyURL(v)`，非法 URL 直接返回 `bus.EInvalid` 并提示原因。
- `clear_last_error`（bool）：传入 `true` 时删除失败诊断标记文件（用户点击「知道了」后不再重复弹出）。

> 若严格遵循“不增加新命令名”，以上全部需求均可复用既有 6 条命令完成，零破坏 `COMMANDS.md` / `bindings` 生成器。

### 4.2 更新检查缓存与非客户端 Release 过滤（U-5）

1. **内存缓存 + ETag**：
   - 缓存键：`(channel, variant)`。
   - 内存 TTL：`10 分钟`（自动检查命中直接返回 `FromCache: true`，不发网络请求）。
   - 保存响应头 `ETag` 与对应 `rel` 对象；TTL 过期或 `force: true` 时发送 `If-None-Match: <etag>`：
     - 收到 `304 Not Modified` → 续期 TTL 并直接复用缓存 Release（GitHub 文档明确 304 不计入未认证限流配额！）。
   - 独立保存 `lastCheckedRelease` 快照供 `system.downloadUpdate` 直接复用（有效期 30 分钟）。
2. **过滤非客户端 Release + 翻页**：
   - 仅保留符合客户端发布命名规则的 Release：
     - 排除已知附属组件前缀（大小写不敏感）：`libmpv-`、`interp-runtime-`、`asr-`、`mihomo-` 等非客户端 tag。
     - 要求 `tag_name` 必须能被 `parseVersion` 成功解析出 `major.minor.patch`（如 `v2.0.0...` 或 `2.0.0...`），且 `Draft == false`。
     - 若 `channel == "stable"`：强制要求 `Prerelease == false && !parseVersion(tag).hasPreFlag`。
   - `prerelease` 渠道请求 `/releases?per_page=30&page=N`，最多翻页 `3 页`（90 条）；只要已找到至少 1 个合格客户端 Release 且当前页不含更多合格新版本即可停止。
   - 若 `stable` 渠道请求 `/releases/latest` 命中了非客户端 Release 或返回不符合条件，则回退走翻页列表筛选最新的正式客户端 Release。

### 4.3 代理 URL 校验与自动 Fallback（U-5）

1. **`validateProxyURL(raw string) (string, error)`**：
   - 空串合法（代表直连）。
   - `url.Parse` 必须成功；Scheme 仅允许 `https`（对 `http` 仅允许测试环境的 `.invalid` 或明确回环，生产拒绝明文 `http://` 代理以防中间人篡改）；必须有非空 `Host`；禁止 `Userinfo`（防凭据注入）、禁止 `RawQuery` 与 `Fragment`；归一化去掉末尾 `/`。
2. **候选链顺序（`proxyCandidates(userProxy string)`）**：
   - 若 `raw` 不是 GitHub 官方域（`api.github.com`、`github.com`、`objects.githubusercontent.com`），只返回 `[""]`（直连，保护 `LP_UPDATE_API` 假上游与测试）。
   - 若用户配置了非空 `UpdateProxy`：先尝试 `[userProxy, "", GithubProxies...]`（去重）。
   - 若用户未配置（直连）：先尝试 `["", GithubProxies...]`（**直连优先**，失败后自动逐个 fallback 到内置公共代理，不改变“默认直连”契约，同时保障墙内用户零配置也能更新！）。
3. **何时触发 fallback**：
   - 仅在传输层错误（DNS/超时/连接拒绝/TLS 失败）、HTTP `403`（仅限 GitHub API 限流且非明确业务错误）/ `429` / `5xx`、或代理返回 `404`（代理本身失效）时切换下一个候选。
   - 每次切换检查 `ctx.Err()`，已取消立即退出。
   - 对单次候选设置合理连接/响应超时（如检查 API 8s，下载响应头 15s），避免单个坏代理卡死 60s。
   - **安全铁律**：公共代理 fallback 仅负责搬运字节；真正把关包完整与未被投毒的是强制 `SHA256SUMS.txt` 校验！
4. **与软件全局代理（HTTP / SOCKS5 / TV 内置 Mihomo 代理）的协同**：
   - 更新检查、下载安装包与拉取 `SHA256SUMS.txt` 一律继续严格复用 `httpx.Client()`（严禁自建独立 `http.Client`），确保直连 GitHub / CF 困难地区的 TV 与全端用户开启软件代理（或 TV 内置 Mihomo 代理）后，更新流量自动走代理出站。
   - **避免“软件代理 + 公共镜像”双重绕路**：当 `httpx.ProxyURL() != ""`（已启用软件全局代理/Mihomo）且用户未手动指定 `UpdateProxy` 时，优先走软件代理直连官方 GitHub（`""`），仅在直连超时/失败时再 fallback 公共镜像。
   - **代理变更联动缓存失效**：`prefs.setProxy`（以及 TV 端 Mihomo 启停/切换节点调用 `setProxy`）生效时，自动清空更新检查的内存 TTL 缓存，避免切完代理后立刻点检查仍命中旧失败态。
   - **TV 冷启动防竞态**：TV 端若开启了内置 Mihomo 代理，启动自动更新检查需等待 Mihomo 代理启动就绪后再开始计时（或在其启动回调后触发），避免代理尚未起好就提前请求超时。

### 4.4 强制 `SHA256SUMS.txt` 校验（U-3）

1. **定位校验文件**：
   - 在 Release `assets` 中精确匹配 `SHA256SUMS.txt`（兼容纯大小写不敏感匹配 `sha256sums.txt`）。
   - 若 Release 中不存在校验文件：直接失败（`error_code: "checksum_missing"`），禁止跳过校验继续下载/安装。
   - （*灰度说明*：确保 `build.yml` 与 `publish.yml` 已稳定产出 `SHA256SUMS.txt`；当前两份 workflow 均已包含生成步骤，可直接强制执行。）
2. **解析规则**：
   - 支持标准 `sha256sum` 输出格式：`<64位hex>  <filename>` 或 `<64位hex> *<filename>` 或 `<64位hex>  ./<filename>`（注意：当前 `build.yml` 使用 `FILES=(./*.zip ./*.apk)`，实际 `SHA256SUMS.txt` 行内路径带有 `./` 前缀！解析时必须执行 `strings.TrimPrefix(name, "./")` 并取 `path.Base` 比对！）。
   - 匹配 `info.AssetName` 必须精确唯一；找不到该资产行或 hex 非 64 位视为 `checksum_missing`。
   - **防同代理投毒增强**：拉取 `SHA256SUMS.txt` 时优先走与安装包**不同源**的候选链路（例如直连 GitHub 或另一候选代理），若不同源不可达再回退当前可用代理（至少保证双路交叉确认尽可能发生）；此外若将来引入签名校验文件 `SHA256SUMS.txt.minisig` 或公钥签名，可在此无缝挂接。
3. **验证时机**：
   - **已有缓存包复用前**：如果磁盘上已存在 `dst` 且大小等于 `info.AssetSize`，也必须计算其 SHA-256 与期望值比对；不一致则删掉 `dst` 重新下载，**绝不凭文件大小直接复用**。
   - **下载完成后、进入 `ready` 之前**：`phase` 切换为 `verifying`，流式计算 `.part` 的 SHA-256（大文件不爆内存）。
   - 校验失败：立即删除 `.part` 与任何旧校验标记，置 `phase = "failed"`、`error_code = "checksum_mismatch"`，错误文案明确说明「安装包校验失败，可能传输损坏或被篡改，已删除临时文件」。
   - 校验通过：原子 `os.Rename(part, dst)`，写入 `<dst>.sha256`（记录期望 hash + `tag`）用于 `installUpdate` 二次核对，随后置 `phase = "ready"`。

### 4.5 下载器升级（U-7）

1. **任务代数（generation）防并发竞态**：
   - `updState` 增加 `gen uint64`。
   - `start()` 锁内：若正在 `downloading|verifying|staging` 且同 `tag` 则直接幂等返回；若不同 `tag` 或非进行中状态，则递增 `s.gen++`，`myGen := s.gen`，启动 goroutine。
   - `cancelUpdate` 锁内：递增 `s.gen++`，调用旧 `cancel()`，清空 `s.cancel` 并置 `phase = "idle"`。
   - 后台 goroutine 的**所有**状态回写（progress、`verifying`、`ready`、`failed`）必须先加锁校验 `if s.gen != myGen { return }`，彻底消除旧任务收尾覆盖新任务状态的竞态。
2. **`Range` 断点续传**：
   - 读取 `.part` 当前大小 `offset`：
     - 若 `info.AssetSize > 0 && offset > info.AssetSize`：视为损坏，截断重来（`offset = 0`）。
     - 若 `info.AssetSize > 0 && offset == info.AssetSize`：直接进入 `verifying`（无需再发 HTTP 请求！）。
     - 若 `offset > 0`：请求头附带 `Range: bytes=<offset>-` 与 `If-Range`（若有记录 `ETag`/`Last-Modified` 在同目录 `.part.meta`）：
       - 收到 `206 Partial Content`：核对 `Content-Range` 起始字节等于 `offset`，以 `O_APPEND|O_WRONLY` 追加写入。
       - 收到 `200 OK`（服务器/代理不支持 Range 或文件已变更）：重新 `os.Create(part)` 从 0 开始写入，避免重复拼接！
       - 收到 `416 Range Not Satisfiable`：删除 `.part` 并重试一次从 0 下载。
   - 支持写入速度/进度平滑回调（按 ≥100ms 节流或 ≥64KB 更新，避免高频锁争用）。
3. **磁盘空间预检**：
   - 在创建/续传 `.part` 前检查目标分区可用空间：
     - 桌面端（需同时保留压缩包 + 解压暂存 + 关键文件备份）：要求可用空间 ≥ `max(assetSize * 3, 256MB)`（减去已存在的 `.part` 大小）。
     - Android 端（下载 APK 交给系统安装器）：要求可用空间 ≥ `max(assetSize * 2, 128MB)`（减去已存在的 `.part` 大小）。
   - 平台实现：`diskFreeBytes(dir string) (uint64, error)`（拆 `disk_windows.go` 用 `GetDiskFreeSpaceExW` / `disk_unix.go` 用 `syscall.Statfs`）。
   - 空间不足返回明确错误（`error_code: "disk_full"`），展示需要空间与当前剩余空间。
4. **独立更新目录 `paths.UpdateDir()`**：
   - 在 `core/paths/paths.go` 新增：`func UpdateDir() string { return sub("update") }`。
   - 更新包、`.part`、`.sha256`、`staged/`、`backup/`、`apply-update.ps1`、`last-update-error.json` **全部落入 `paths.UpdateDir()`**，与 `CacheDir()` 彻底解耦，用户点击「清理缓存」不再误删已下载更新或待跑脚本！
   - `paths.EnsureDirs()` 创建 `UpdateDir()`（或按需创建），`paths.ClearCache()` 与 `paths.CacheSize()` 均**不包含** `UpdateDir()`。
   - **Android `FileProvider` 同步修改**：`apps/android/shared/src/main/res/xml/file_paths.xml` 将 `<files-path name="lp-update" path="cache/update/" />` 更新为 `<files-path name="lp-update" path="update/" />`。
   - **旧目录清理迁移**：首次启动或更新完成时顺手清理遗留的 `filepath.Join(paths.CacheDir(), "update")`。
5. **旧安装包/临时文件自动清理**：
   - 每次下载新版本前及 `lp_init` 后台空闲时清理 `paths.UpdateDir()` 下：
     - 非当前 `tag`/资产名的旧 `.apk`、`.zip`、`.part`、`.part.meta`、`.sha256`。
     - 当 `System.Version` 已达到或高于记录的已安装版本且无失败标记时，删除遗留的 `staged/`、`backup/`、`apply-update.*`。

### 4.6 资产匹配精确化（U-9）

```go
func assetKeywordSetsFor(goos, goarch, variant string) [][]string {
    switch goos {
    case "windows":
        // Windows 旧壳 (LinPlayer-Windows-v*.zip) 已废弃，仅匹配现役原生端包。
        return [][]string{{"windows", "native", ".zip"}}
    case "android":
        abi := androidABI(goarch)
        if abi == "" {
            return nil
        }
        // 显式按 variant 匹配；未传 variant 时兼容按 32 位 arm 推断 TV。
        isTV := variant == "tv" || (variant == "" && goarch == "arm")
        if isTV {
            return [][]string{{".apk", "-tv-", abi}}
        }
        // Mobile 严格排除 -tv- 资产（使用负向关键词 "!-tv-"）
        return [][]string{{".apk", abi, "!-tv-"}}
    default:
        // 不再错误回退 "linux"：无对应平台实现则返回空，引导用户前往发布页。
        return nil
    }
}
```

- **修复 `androidABI`**：未知 `goarch` 返回 `""`（绝不误用 `runtime.GOARCH`），让调用方安全返回 `-1` 并引导前往发布页 `html_url`。
- **支持负向匹配**：`pickAsset` 中以 `!` 开头的关键词表示「文件名小写后**不得**包含该子串」，保证 Mobile 永远不会误选未来可能发布的 `arm64-v8a` TV 包。

### 4.7 `stageZip` 安全加固（U-9）

解压任意压缩包前必须逐条执行以下安全闸门：

1. **条目数上限**：`maxZipEntries = 10_000`，超出立即拒绝。
2. **单文件与总解压大小上限（防 Zip Bomb）**：
   - `maxSingleFileBytes = 512 << 20`（512 MB，足够容纳 `libmpv-2.dll` 等大型二进制）。
   - `maxTotalBytes = 2 << 30`（2 GB）。
   - **同时以声明大小与真实 `io.LimitReader` 计费**（伪造 Zip Header 里的 `UncompressedSize64` 无法绕过！）。
3. **路径越界与 Windows 盘符相对路径拦截**：
   - 归一化前检查原始 `f.Name`：拒绝包含 `\x00`、前导 `/` 或 `\`。
   - 拦截 Windows 盘符路径（含 `C:foo` 盘符相对路径、`C:\foo`、`\\server\share` UNC）：若 `len(raw) >= 2 && isASCIIAlpha(raw[0]) && raw[1] == ':'` 或 `strings.HasPrefix(raw, "\\\\")` 一律拒绝。
   - 归一化后检查 `filepath.Clean` + `filepath.Rel(destDir, target)`，必须满足 `!strings.HasPrefix(rel, "..")` 且 `rel != "."`。
4. **Symlink 与特殊文件拦截**：
   - 检查 `f.Mode()&os.ModeSymlink != 0` 以及 `!(f.Mode().IsRegular() || f.Mode().IsDir())`，发现 symlink / FIFO / device 一律拒绝！
5. **保护 `userdata/` 目录**：
   - 若 zip 负载中出现顶级或任意规范化路径段等于 `userdata`（大小写不敏感），直接拒绝解压（防止异常更新包覆盖用户数据）。
6. **失败原子清理**：
   - 解压或 `wantExe` 校验失败时，清理 `staged/` 并返回明确错误。

### 4.8 Windows `apply-update.ps1` 健壮性、备份与自动回滚（U-6）

脚本由 `applyScript("windows", p applyPlan)` 生成，保持 **UTF-8 BOM** 落盘（防止中文路径按 GBK 误读）。

关键流程升级：

1. **严格等待目标进程退出**：
   - 不再在 `Wait-Process -Timeout 120` 后无论结果如何就强行覆盖！
   - 若等待 60s（或 120s）后目标 PID 仍存在：
     - 写入 `last-update-error.json`（`stage: "wait_process"`, `message: "旧进程未在规定时间内退出，已取消覆盖以保护现有文件"`）。
     - **保留 `staged/`**，不触碰安装目录，直接记录日志并退出非零。
   - 退出后再做 500ms 文件锁缓冲，并对 `LinPlayer.exe`、`lpcore.dll`、`libmpv-2.dll` 做最多 10 次 × 300ms 的可写探针等待（防杀软短暂占用）。
2. **覆盖前关键文件备份（`paths.UpdateDir()/backup/`）**：
   - 清空并重建 `backupDir`。
   - 备份当前安装目录中存在的旧版核心文件与顶层可执行/动态库（`*.exe`、`*.dll`；体积可控且足以完全恢复启动）。
   - 若备份本身失败：写入失败标记、保留 `staged/`、尝试重新拉起旧版 `LinPlayer.exe`、退出。
3. **防御性覆盖**：
   - `robocopy` 命令**严禁 `/MIR` 或 `/PURGE`**，并**显式追加 `/XD userdata`**：
     ```powershell
     & robocopy $staged $dir /E /XD 'userdata' /R:3 /W:1 /NFL /NDL /NJH /NJS | Out-Null
     $rc = $LASTEXITCODE
     ```
   - `robocopy` 退出码 `< 8` 视为成功；`>= 8` 视为失败。
4. **失败自动回滚与现场保留**：
   - 若 `$rc -ge 8`：
     - 将 `backupDir` 内的旧版文件覆盖回 `$dir`（`/E /R:3 /W:1`）。
     - 写入 `last-update-error.json`（包含 `timestamp`、`target_tag`、`exit_code`、`rolled_back: true/false`、`log_path`）。
     - **不删除 `staged/`**（供排查或重试），启动回滚后的旧版 `LinPlayer.exe` 并在启动后提示用户。
5. **成功清理与重启**：
   - 仅当 `$rc -lt 8` 时：
     - 删除 `last-update-error.json`（若存在）。
     - 删除 `staged/`、`backupDir`。
     - 启动新版 `LinPlayer.exe`（工作目录设为 `$dir`）。

> 同步说明：保留 `apply-update.ps1` 的 `Test覆盖脚本真跑一遍就地换文件` 实跑单测，并新增「模拟 PID 未退出不覆盖」「模拟覆盖失败触发回滚并保留 staged/」两条实跑用例。

---

## 5. 各端交互与适配详细设计

### 5.1 Windows Native（`apps/windows-slint/`）

1. **彻底对齐 Core JSON 契约（修复 U-1）**：
   - `settings.rs::check_update`：
     - 正确解析 `v["has_update"]`、`v["can_self_update"]`、`v["ignored"]`、`v["current"]`、`v["last_update_error"]`。
     - 从 `v["update"]` 子对象读取 `tag`、`version`、`notes`、`asset_name`、`asset_url`、`asset_size`、`html_url`。
     - 缓存当前 `UpdateInfo` 摘要到 `AppCtx` 供 UI 展示「前往发布页下载」或「忽略此版本」。
   - `settings.rs::refresh_update_and_about`：
     - 修复 `auto_check` 默认值为 `false`（当前错误写成了 `.unwrap_or(true)`）。
     - 同步读取 `proxies`、`can_self_update`、`current_version`、`ignored_version`、`last_update_error`。
     - 若存在 `last_update_error`，启动时弹出一次可关闭的错误提示（含日志路径与「知道了」按钮调用 `clear_last_error: true`）。
   - `settings.rs::download_and_install_update`：
     - 正确读取 `p["phase"]`、`p["downloaded"]`、`p["total"]`、`p["percent"]`、`p["error"]`、`p["error_code"]`。
     - 将 `downloading` / `verifying` / `staging` 均展示为进行中状态与对应文案（如「正在下载 18.2 / 42.0 MB」「正在校验安装包完整性…」「正在解压准备安装…」）。
     - 取消按钮调用 `core.system_cancel_update(json!({}))` 并复位 UI 状态。
     - 当 `phase == "ready"` 后调用 `core.system_install_update(json!({}))`：
       - 若返回 `action == "restart"`：**立即执行优雅退出流程**（弹出短确认提示或倒计时 1.5s 后调用 `player_ctrl.shutdown_app(&ctx)`，确保释放 `lpcore.dll` / `libmpv-2.dll` / `LinPlayer.exe` 锁并正常 `core.shutdown()`），切勿像现在一样只 toast 后继续运行！
2. **启动延迟自动检查**：
   - 在 `main.rs` 主窗口就绪后启动后台线程（延迟 6 秒），先调用 `prefs_get_update_settings`：
     - 若 `auto_check == false`：直接结束，零联网。
     - 若 `auto_check == true`：调用 `system_check_update(json!({"force": false, "variant": "desktop"}))`。
     - 若 `has_update && !ignored`：
       - 若当前正在播放（`player_ctrl.is_playing()`）：将提示挂起到 `pending_update_offer`，等退出播放后再提示，绝不打断观影！
       - 若未在播放：在侧栏/设置红点与状态区展示新版本提示（或轻量弹窗）。
   - 移除 `main.rs` 中无人发射的 `update.available` 死事件订阅（或保留明确注释）。
3. **设置页 UI 补齐（`ui/pages/settings.slint`）**：
   - **当前版本与检查按钮**：更新面板内直接放置「检查更新」按钮与检查中禁用态。
   - **更新说明区**：可滚动多行纯文本区渲染 `update_notes`（不截断长日志）。
   - **进度条 + 取消按钮**：下载/校验期间展示线性进度条（未知 total 时 indeterminate，已知时百分比）+ 字节进度文案 + 「取消」按钮。
   - **代理预设芯片**：直接消费 `prefs.getUpdateSettings.proxies` 渲染「直连」+ 各内置代理快捷选项（用户仍可手输自定义 URL），保存时透出 `validateProxyURL` 校验失败提示。
   - **不可自更新与无资产兜底**：
     - 当 `!can_self_update` 或 `asset_url == ""` 时，隐藏「下载安装」主按钮，显示清晰原因（安装目录不可写 / 当前版本暂无安装包）与「前往发布页下载」按钮（系统默认浏览器打开 `html_url`）。
   - **忽略此版本**：检测到新版时提供「忽略此版本」次按钮，调用 `prefs.setUpdateSettings({"ignored_version": tag})` 并收起红点；若设置里存在已忽略版本，提供「恢复提醒」按钮。

### 5.2 Android Mobile（`apps/android/mobile/` & `shared/`）

1. **禁止无视 `auto_check` 强查 + 区分失败与最新（U-10）**：
   - `SettingsPage.kt`（一级页 line 301）：移除进入设置页无条件调用 `system.checkUpdate`！仅在本次进程内已由 `autoCheckUpdate`（`auto_check == true`）或用户手动检查缓存到结果时展示「有新版」角标。
   - `AboutAndUpdatePanel`（line 2188）：进入「关于与更新」不再无视 `auto_check` 自动强查；仅展示上次结果与「立即检查更新」按钮（点击传 `force: true`）。
   - **区分网络/限流失败与已是最新**：`check()` 保留 `Result`，失败时 UI 明确显示「检查失败：`<advice>`」（红色/警示色），绝不再用 `runCatching { ... }.getOrNull()` 吞错成「已是最新」！
2. **播放中延后弹窗**：
   - `PhoneRoot.kt` 中的 `autoCheckUpdate` 检出结果后，若当前 `route.endsWith("Player")`，暂存到 `pendingOffer`；一旦离开播放页且 `!ignored` 再弹出 `UpdateFlow`。
3. **未知来源安装权限自动续装 + `FileProvider` 异常处理（`SharedHelpers.kt`）**：
   - 引入挂起安装上下文（如 `PendingInstallState` 保存待装 APK 路径）。
   - 在 `MainActivity` 或 `UpdateFlow` 中注册 `rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult())` 启动 `Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES`：
     - 用户授权返回后，立即重查 `canRequestPackageInstalls()`；若已授权，**自动续装**待装 APK；若仍未授权，给出清晰提示并保留「重新安装」入口。
   - **`FileProvider.getUriForFile` 必须纳入 `runCatching`**：捕获 `IllegalArgumentException` / `SecurityException` 等并透出真实错误消息，杜绝崩溃闪退。
   - `file_paths.xml` 同步改为 `<files-path name="lp-update" path="update/" />`。
4. **交互补齐**：
   - `UpdateFlow`：
     - 当 `asset_url.isNullOrBlank()` 时，主按钮改为「前往发布页下载」，点击使用 `Intent.ACTION_VIEW` 打开 `html_url`（同样包裹 `runCatching`）。
     - 下载弹窗识别 `downloading | verifying | staging | failed | ready` 全阶段文案，展示进度条（未知 total 时 indeterminate）。
     - 新增「忽略此版本」按钮，调用 `prefs.setUpdateSettings(ignored_version = tag)` 并关闭弹窗。

### 5.3 Android TV（`apps/android/tv/`）

1. **播放中延后弹窗**：
   - `TvApp.kt::UpdateCheck` 检查当前 `nav.top.route` 是否为 `TvRoute.Player`；若是则延后到退出播放页后弹出。
2. **TV `UpdateDialog` 升级**：
   - **长更新说明完整滚动**：去掉 `maxLines = 12` 截断限制，保留 `verticalScroll` 并在遥控器聚焦时支持上下滚动阅读完整更新说明。
   - **下载进度条**：在文字进度上方增加遥控器清晰可见的线性进度条（`downloading` 确定/不确定进度，`verifying` 提示「正在校验安装包…」）。
   - **空资产兜底**：`asset_url` 为空时切换按钮为「前往发布页下载」（部分盒子无浏览器时捕获 `ActivityNotFoundException` 并直接完整显示 `html_url` 与扫码/手动下载指引）。
   - **忽略此版本**：按钮栏增加「忽略此版本」（遥控器方向键可达），避免每次开机重复打扰客厅用户。
3. **TV 盒子未知来源安装权限兜底**：
   - 跳转 `ACTION_MANAGE_UNKNOWN_APP_SOURCES` 前包裹 `runCatching`：
     - 若系统支持该页面且授权返回后自动续装（复用 shared 的 `PendingInstallState`）。
     - 若盒子系统精简掉了权限设置页（抛出 `ActivityNotFoundException`）或权限拒绝：弹窗明确展示兜底指引（如「此设备系统未提供应用内授权页，请到系统设置 → 安全/应用安装中允许 LinPlayer 安装未知应用，或使用安装包路径通过 U 盘/ADB 安装」并展示 `html_url` / 文件名）。
4. **补齐 GitHub 代理配置入口（`tv/SettingsPage.kt::AboutGroup`）**：
   - 在「更新」组新增「GitHub 代理」菜单项，点击打开 `TvSidePanel`：列出「直连」+ `prefs.getUpdateSettings.proxies` 预设选项 + 自定义 URL 输入框（支持遥控器/手机遥控页输入）。
   - 保存时传真实 `proxy` 值，不再硬编码丢弃或写死旧值；同时展示 `current_version`（来自 Core）。
   - 若存在 `ignored_version`，提供「恢复被忽略的版本提醒」菜单项。

---

## 6. 老旧代码与 Windows C# Avalonia 旧壳彻底清理

> **决策确认**：Windows 旧壳（C# Avalonia，`apps/windows/`）已废弃不用，不再为其做任何修复，作为本规范的一环安全彻底下线。

### 6.1 删除与改造清单

| 类别 | 路径 | 处置 | 理由 / 依赖说明 |
| --- | --- | --- | --- |
| 旧壳源码 | `apps/windows/`（整目录） | **删除** | C# Avalonia 桌面壳已废弃，现役桌面端为 `apps/windows-slint/` |
| 旧打包脚本 | `scripts/pack-win.sh` | **删除** | 仅用于打包 `LinPlayer.Desktop`，生成废弃的 `LinPlayer-Windows-v*.zip` |
| Core 旧资产回退 | `core/system/update.go` | **删除回退项** | 移除 `{"windows", ".zip"}` fallback，仅保留 `{"windows", "native", ".zip"}` |
| 测试旧命名断言 | `core/system/update_test.go`、`core/system/update_install_test.go` | **同步更新** | 断言改为 `LinPlayer-Windows-Native-v*.zip`；移除「旧命名回退」用例，新增「非 Native 旧 zip 不再被错误选中」反向用例 |
| 插件 UI 门禁脚本 | `scripts/check-plugin-ui.py` | **改造** | 当前硬编码读取 `apps/windows/LinPlayer.Desktop/Views/PluginUi*.cs`、`PluginShell.cs`（会直接导致 `check-core.sh` 第 10 关崩溃！）；删除旧桌面 C# 分支，保留 Android 校验并规划未来 Slint 校验占位或显式标注 |
| 旧风格门禁脚本 | `scripts/check-style.sh` | **删除或重定位** | 当前第 9 行写死 `D=apps/windows/LinPlayer.Desktop`，且第 133 行调 `gen-icon-font.py --check` |
| 旧图标字体脚本 | `scripts/gen-icon-font.py` | **删除** | 产物写死到 `apps/windows/LinPlayer.Desktop/Assets/LinIcons.ttf`，现役 Slint/Android 均使用 SVG/矢量图标 |
| 旧上报接线检查 | `scripts/report-wiring.py` | **删除或改造** | 第 36 行写死 `apps/windows/LinPlayer.Desktop` |
| Workflow 闸门 | `scripts/check-workflows.sh` | **修改** | 从 `BUILD_STEPS` 元组中移除 `'pack-win.sh'`；同步修正注释 |
| 注释漂移 | `scripts/sentry-dsn.sh`、`core/system/update_install.go`、`core/system/update_install_test.go` | **更新注释** | 将 `dotnet publish` / `pack-win.sh` 注释更新为现役 `pack-win-slint.sh` |
| Ignore 规则 | `.gitignore` | **清理** | 删除第 155–156 行 `apps/windows/**/bin/`、`apps/windows/**/obj/` |
| 根 `VERSION` 引用 | 全仓扫描确认 | **核验无残留** | 已扫描非代码文档，无构建脚本再依赖根 `VERSION` 文件；统一以 `apps/windows-slint/Cargo.toml` 为基础 SemVer 源 |

### 6.2 明确保留清单（**严禁误删！**）

以下路径虽然涉及 `.NET / C#`，但仍是现役 **Go Core 门禁基础设施**，删除 `apps/windows/` 时**必须保留**：

- `bindings/csharp/`：由 `scripts/check-bindings.sh` 第 2 关编译验证（四方/多方绑定契约）。
- `tools/corecheck/`：由 `scripts/check-core.sh` 第 4 关运行 FFI 契约测试（35 条 C ABI 判据）。
- `.github/workflows/build.yml` 中的 `actions/setup-dotnet@v4`：`check-core.sh` 与 `check-bindings.sh` 依赖它跑 `corecheck` 与绑定编译检查。

### 6.3 安全下线检查清单

执行清理 PR 时必须依次通过以下门禁确认零断裂：

1. `git grep -n "apps/windows/" -- ':!docs/'` → **0 命中**（文档归档引用除外）。
2. `git grep -n "pack-win\.sh" -- ':!docs/'` → **0 命中**。
3. `bash scripts/check-workflows.sh` → **通过**。
4. `bash scripts/check-core.sh`（特别验证第 1 关 Go 单测、第 4 关 `corecheck`、第 10 关 `check-plugin-ui.py`）→ **通过**。
5. `bash scripts/check-bindings.sh` → **通过**。
6. `cargo test --release`（在 `apps/windows-slint/`）→ **通过**。
7. `./gradlew --no-daemon :mobile:testDebugUnitTest :tv:testDebugUnitTest`（在 `apps/android/`）→ **通过**。

---

## 7. CI / Release 流水线与签名红线加固

### 7.1 Android 签名红线（U-4）

1. **`apps/android/mobile/build.gradle.kts` & `tv/build.gradle.kts`**：
   - **严禁 `release` 变体静默回退 `debug` 签名**！
   - 改为：
     - 当 `hasKeystore == true` 时挂接 `signingConfigs.getByName("release")`。
     - 当 `hasKeystore == false` 时：
       - 若环境变量 `CI == "true"` 或显式传 `-Plp.requireReleaseSigning=true`，在 Gradle 配置/执行 `assembleRelease` 时直接 `throw GradleException("Missing release keystore: refusing to fall back to debug signing")`！
       - 本地开发未配置 keystore 时亦不静默挂 debug，改为保留未签名或要求显式 `-Plp.allowDebugSigning=true`（默认安全失败）。
2. **`.github/workflows/build.yml`（`build-mobile` & `build-tv`）**：
   - 在 `push`（`main`）与 `workflow_dispatch` 触发下：增加硬闸门步骤 `Require Android keystore`，当 `HAS_KEYSTORE != 'true'` 时**直接 `exit 1`**！
   - （若为外部 Fork PR 无法访问 Secrets，则 PR 事件仅运行 JVM 单测，不执行正式签名出包，或显式注明跳过发布签名。）
   - 增加 `LP_VERSION_CODE` 与 `LP_VERSION` 计算输出（来自 `version` job），统一传递给 `build-windows`、`build-mobile`、`build-tv`。
3. **`scripts/pack-android.sh` 升级验签闸门**：
   - 保留现有 `unsigned` 文件名拦截、`META-INF/*.RSA|EC|DSA` 与 `APK Sig Block 42` 检查。
   - **新增强制 `apksigner` 验签**：
     - 定位 `$SDK/build-tools/<latest>/apksigner`。
     - 执行 `apksigner verify --print-certs "$OUT/$base"`。
     - **硬拒绝 `CN=Android Debug`**（只要证书 DN 命中 `Android Debug` 且未显式允许调试，立即 `bad` 并退出非零）。
     - 若环境变量 `ANDROID_CERT_SHA256`（建议配置为 GitHub Repo Variable/Secret）存在，严格比对 `Signer #1 certificate SHA-256 digest`，不匹配立即阻断（根治换错 keystore 导致全量老用户无法覆盖安装！）。
   - 同时输出 `versionName` 与 `versionCode`（使用 `aapt2 dump badging`）到构建日志与校验断言，确认与 `LP_VERSION` 完全一致！

### 7.2 `publish.yml` 阻断缺包与发布前复检（U-4）

1. 增加 `workflow_dispatch` 输入参数：
   ```yaml
   allow_partial:
     description: '允许缺失部分平台产物继续发布（默认 false，缺包即阻断）'
     required: false
     default: false
     type: boolean
   ```
2. `Verify assets` 步骤升级为**硬闸门**：
   - 必须齐全：`LinPlayer-Windows-Native-v$VER.zip`、`LinPlayer-Mobile-arm64-v8a-v$VER.apk`、`LinPlayer-TV-armeabi-v7a-v$VER.apk`、`SHA256SUMS.txt`。
   - 任一核心产物缺失且 `inputs.allow_partial != true` → **立即 `exit 1` 阻断发布**。
3. **晋升前完整性与签名复检**：
   - 若预发布包附带 `SHA256SUMS.txt`，在重新生成正式 checksums 前先执行 `sha256sum -c SHA256SUMS.txt`，防止预发布资产损坏或被篡改。
   - 对两个 APK 再次校验不包含 `CN=Android Debug`（及比对 `ANDROID_CERT_SHA256`）。
   - 仅当 `SHA256SUMS.txt` 成功包含全部现役端安装包且非空时才创建正式 Release 并 `make_latest: true`。

### 7.3 `scripts/release.sh` 修复漂移（U-11）

对齐现行 CI/Release 流程：

1. 第 4 关：随 `check-style.sh` 废弃移除旧壳风格门禁调用（或改为现役校验占位）。
2. 第 5 关：补齐 TV 包构建：
   ```bash
   run bash "$ROOT/scripts/pack-win-slint.sh"
   run bash "$ROOT/scripts/pack-android.sh" arm64-v8a
   run bash "$ROOT/scripts/pack-android.sh" tv
   ```
3. 产物展示路径修复为实际默认目录：`"$ROOT/build/pack-slint"/*.zip` 与 `"$ROOT/build/android"/*.apk`。
4. 发布指引修正为仓库真实触发方式（**不再打印无人监听的 `git push origin v$VER`**）：
   - 推送 `main` 分支（或在 GitHub Actions 手动触发 **Build** workflow）自动构建三端包并发布 `*-pre` 预发布；
   - 验证无误后，在 GitHub Actions 手动触发 **Publish Release** workflow 将指定 `*-pre` 晋升为正式版（`latest`）。

---

## 8. 分阶段并行施工拆分

为最大化并行效率、避免文件冲突，按依赖拆分为 **3 个 Phase**，每个子任务划定严格文件边界。

```mermaid
flowchart TD
    P1A["Phase 1-A: CI/签名/版本注入红线"]
    P1B["Phase 1-B: Core 版本比较与更新引擎重构"]
    P1C["Phase 1-C: 旧壳 Avalonia 与死代码清理"]

    P2A["Phase 2-A: Windows Slint 对齐契约与完整 UI"]
    P2B["Phase 2-B: Android Mobile 权限续装与体验加固"]
    P2C["Phase 2-C: Android TV 代理/滚动/进度条/盒子兜底"]

    P3["Phase 3: 联调、真机端到端演练与门禁收口"]

    P1A --> P3
    P1B --> P2A & P2B & P2C
    P1C --> P3
    P2A & P2B & P2C --> P3
```

### Phase 1（基础契约、核心安全与清理，三轨并行）

- **Task 1-A｜CI / Release / Android 版本与签名红线**
  - **文件边界**：`.github/workflows/build.yml`、`.github/workflows/publish.yml`、`scripts/pack-android.sh`、`scripts/release.sh`、`apps/android/shared/build.gradle.kts`、`apps/android/mobile/build.gradle.kts`、`apps/android/tv/build.gradle.kts`、`apps/android/shared/src/main/kotlin/xyz/linplayer/app/LinPlayerApp.kt`
  - **交付**：统一 `LP_VERSION` + 单调 `LP_VERSION_CODE` + `BuildConfig.APP_VARIANT`；禁 debug 回退；`apksigner` + `ANDROID_CERT_SHA256` 验签闸门；`publish.yml` 缺包阻断与 `allow_partial`；修复 `release.sh`。
  - **依赖**：无。

- **Task 1-B｜Go Core 更新引擎与路径重构**
  - **文件边界**：`core/paths/paths.go`、`core/config/prefs.go`、`core/config/prefs_test.go`、`core/prefs/prefs.go`、`core/prefs/prefs_test.go`、`core/ffi/main.go`、`core/system/update.go`、`core/system/update_install.go`、`core/system/update_disk_windows.go`（新）、`core/system/update_disk_other.go`（新）、`core/system/update_test.go`、`core/system/update_install_test.go`、`apps/android/shared/src/main/res/xml/file_paths.xml`
  - **交付**：防 `hostCfg.Version` 覆盖；`parseVersion`/`CompareVersions` 全偏序；检查 ETag/TTL 缓存 + 下载快照复用；非客户端 Release 过滤与翻页；`UpdateProxy` 校验与公共代理自动 fallback；强制 `SHA256SUMS.txt` 校验；`generation` 代数 + `Range` 续传 + 磁盘预检 + `paths.UpdateDir()`（同步改 `file_paths.xml`）+ 旧包清理；精确资产匹配（`variant` + `!-tv-` + 移除 Windows 旧命名）；`stageZip` 安全加固；Windows `apply-update.ps1` 退出守卫 + `/XD userdata` + 备份回滚 + `last-update-error.json`。
  - **依赖**：无（与 Task 1-A 文件零重叠；需注意 `file_paths.xml` 归 Task 1-B 独占，避免与 Android 冲突）。

- **Task 1-C｜Windows C# Avalonia 旧壳与死代码清理**
  - **文件边界**：`apps/windows/`（删）、`scripts/pack-win.sh`（删）、`scripts/check-style.sh`（删/改）、`scripts/gen-icon-font.py`（删）、`scripts/report-wiring.py`（删/改）、`scripts/check-plugin-ui.py`、`scripts/check-workflows.sh`、`scripts/sentry-dsn.sh`、`.gitignore`
  - **交付**：完成第 6 章除 `core/system/update.go` 之外的所有旧壳清理，保证 `check-core.sh`、`check-bindings.sh`、`check-workflows.sh` 全绿。
  - **依赖**：与 Task 1-A / 1-B 注意 `scripts/release.sh`（归 1-A，由 1-A 顺手去掉 `check-style.sh` 调用）及 `core/system/update.go`（归 1-B，由 1-B 顺手移除旧 zip fallback）。

### Phase 2（三端宿主 UI 与交互改造，三轨并行）

> 前置条件：Task 1-B 契约冻结并合入（或按第 4.1 节 JSON 契约并行开发）。

- **Task 2-A｜Windows Native（Rust + Slint）**
  - **文件边界**：`apps/windows-slint/src/pages/settings.rs`、`apps/windows-slint/src/main.rs`、`apps/windows-slint/ui/pages/settings.slint`、`apps/windows-slint/ui/app.slint`（如需新增属性透传）、`apps/windows-slint/src/pages/mod.rs`（如需挂更新缓存/待弹提示）
  - **交付**：对齐 Core JSON；`restart` 优雅退出；启动延迟自动检查（遵循 `auto_check`、播放中延后）；完整设置页更新 UI（检查按钮、更新说明、进度条、取消按钮、代理预设、不可自更新/空资产浏览器兜底、忽略此版本、上次失败告警展示）。

- **Task 2-B｜Android Mobile**
  - **文件边界**：`apps/android/shared/src/main/kotlin/xyz/linplayer/app/ui/pages/SharedHelpers.kt`、`apps/android/shared/src/main/kotlin/xyz/linplayer/app/MainActivity.kt`（如需托管权限回调）、`apps/android/mobile/src/main/kotlin/xyz/linplayer/app/PhoneRoot.kt`、`apps/android/mobile/src/main/kotlin/xyz/linplayer/app/ui/pages/SettingsPage.kt`
  - **交付**：禁进设置/关于无视 `auto_check` 强查；区分网络/限流失败与已是最新；播放中延后弹窗；未知来源安装权限自动续装；`FileProvider.getUriForFile` 异常捕获；忽略此版本；`asset_url` 为空跳转 `html_url`；全阶段进度文案。

- **Task 2-C｜Android TV**
  - **文件边界**：`apps/android/tv/src/main/kotlin/xyz/linplayer/app/tv/TvApp.kt`、`apps/android/tv/src/main/kotlin/xyz/linplayer/app/tv/SettingsPage.kt`
  - **交付**：播放中延后弹窗；`UpdateDialog` 去 `maxLines=12` 完整滚动 + 进度条 + 忽略此版本 + 空资产兜底；TV 盒子无权限页指引与安全兜底；`AboutGroup` 补齐 GitHub 代理配置与恢复忽略版本入口。

### Phase 3（集成验收与发布演练）

- **文件边界**：无业务代码大改，仅修联调问题 + 更新文档（如 `docs/plugin-system/RELEASE-RUNBOOK.md` 与 `docs/go-migration/BUILD-SECRETS.md` 中新增 `ANDROID_CERT_SHA256` 说明）。
- **交付**：全套测试矩阵通过 + 三端真机升级演练记录。

---

## 9. 验收标准与测试矩阵

### 9.1 Go Core 单元测试（`go test -count=1 ./system ./prefs ./config`）

| 模块 | 必测用例 | 期望结果 |
| --- | --- | --- |
| 版本比较 | `dev < alpha < beta < rc < stable`、`-build91-pre > -build88-pre`、`-build91 > -build91-pre`、`-build92-pre > -build91`、`-build100 > 2.0.0`、`-preview-x == 2.0.0`、无环传递性全组合 | 100% 通过 |
| `lp_init` 版本守卫 | `system.Version` 已被注入 `"2.0.0-build105"` 时，`lp_init` 传入 `"2.0.0"` | `system.Version` 仍为 `"2.0.0-build105"` |
| 检查缓存与 ETag | 10 分钟 TTL 命中不打网络；`304` 续期复用；`downloadUpdate` 复用快照只请求 1 次 API | 请求计数精确断言 |
| 过滤与翻页 | 列表中混入 `libmpv-android-v1.0`、`interp-runtime-v2.0`、`Draft`、`Prerelease`；跨页存在更大客户端版本 | `stable` 与 `prerelease` 均精确选中客户端最新版 |
| 代理校验与 fallback | 非法 URL（`ftp://`、`http://` 含 userinfo/query）被拒；默认直连失败后自动切 `GithubProxies`；假上游 `.invalid` 不套代理 | 全部通过 |
| 强制 SHA256 校验 | 缺少 `SHA256SUMS.txt` 阻断；`./` 前缀正常解析；篡改 1 字节返回 `checksum_mismatch` 并删 `.part`；磁盘已有同名同大小但 hash 错的包触发重下 | 零篡改包进入 `ready` |
| 下载并发与续传 | 取消后立刻开新任务，旧 goroutine 不污染新状态；服务器支持 `206` 时只发剩余字节；服务器回 `200` 时正确重写不拼接；模拟磁盘不足拒绝开下 | 全部通过 |
| 资产匹配 | Windows 仅匹配 `Native` zip（拒旧 `LinPlayer-Windows-v*.zip`）；Android `mobile`（含 `arm64`）拒绝 `-tv-`；`tv` 匹配 `-tv-`；未知平台/未知 ABI 返回 `-1` | 全部通过 |
| `stageZip` 安全 | 拦 `../`、`C:foo`、`C:\x`、`\\srv\s`、symlink、Zip Bomb（伪造小 header 实际超限）、`userdata/` 注入 | 全部拒绝并清理 `staged/` |
| `apply-update.ps1` 实跑（Windows） | ① 中文路径 + `userdata/` 存活 + 无多层 `LinPlayer/`；② 模拟目标 PID 存活超时不覆盖并保留 `staged/`；③ 模拟 `robocopy` 失败触发 `backup/` 回滚、写 `last-update-error.json` 且保留 `staged/` | 全部通过 |
| 独立目录 | `paths.ClearCache()` 后 `paths.UpdateDir()` 内已下载包与脚本完好无损 | 完好保留 |

### 9.2 CI 与签名闸门测试

| 验证项 | 操作 / 负向用例 | 期望结果 |
| --- | --- | --- |
| 缺 keystore 硬失败 | `build.yml` 缺 `ANDROID_KEYSTORE_BASE64` 运行 `main` / `workflow_dispatch` | Job 立即红灯退出，不产生 APK |
| Debug 签名拦截 | 用 debug 签名 APK 跑 `pack-android.sh` 第 3 步验签 | `apksigner` 命中 `Android Debug` 并退出非零 |
| 指纹不匹配拦截 | 设错误的 `ANDROID_CERT_SHA256` 跑验签 | 摘要不匹配并退出非零 |
| `publish.yml` 缺包阻断 | 模拟预发布缺少 TV APK 且 `allow_partial=false` | 阻断发布，不改 `latest` |
| `publish.yml` `SHA256SUMS` 校验 | 预发布中篡改某包 1 字节 | `sha256sum -c` 失败阻断发布 |
| `release.sh` 一致性 | 检查输出命令、产物路径与 TV 构建步骤 | 无旧 `build/pack`、无 `git push origin v$VER`、含 `tv` |
| 旧壳清理回归 | 全仓 `check-workflows.sh` + `check-core.sh` + `check-bindings.sh` + `cargo test --release` + `:mobile/:tv` 单测 | 全部绿灯，零断裂 |

### 9.3 真机端到端验证用例

1. **Windows Native（Slint）**：
   - 安装旧版 `v2.0.0-buildA`（含测试账号于 `userdata/`），分别在「可写个人目录」与「只读 `Program Files`」验证：
     - 可写目录：启动延迟自动检查（开/关 `auto_check`）→ 播放中不弹窗、退出后提示 → 手动检查展示完整说明 → 下载进度条 + 取消续传 → 校验通过 → 点安装后进程优雅退出 → 黑框无闪烁 → 新版自动重启、版本号变为 `buildB`、账号与历史完整保留。
     - 只读目录：隐藏「下载安装」，显示权限说明与「前往发布页下载」。
     - 模拟 `apply-update.ps1` 覆盖失败：下次启动正常弹出失败提示并保留日志路径与 `staged/`。
     - 点击「忽略此版本」后重启不再提示；设置页可恢复提醒。
2. **Android Mobile**：
   - 从 `buildA` 覆盖安装 `buildB`：启动后 `current_version` 精确为 `buildB`（不再无限提示更新！）。
   - 关闭 `auto_check` 后进设置/关于页：**不发出 `system.checkUpdate` 请求**。
   - 断网/限流下手动检查：明确显示「检查失败」，绝不显示「已是最新」。
   - 撤销「安装未知应用」权限后点更新：跳转授权页，打开开关返回 app **自动拉起系统安装器**。
   - 「清理缓存」后已下载待装 APK 不被删除，可直接安装。
   - 播放中触发自动检查：不打断播放，退出播放器后弹出。
3. **Android TV（32 位盒机）**：
   - 验证版本展示与更新检查精确命中 `-tv-armeabi-v7a` 包。
   - 验证设置页可配置「GitHub 代理」并持久化生效。
   - 验证更新弹窗长说明可遥控器完整滚动、下载有清晰进度条、可忽略此版本。
   - 验证盒机无未知来源授权页时弹出明确指引（不闪退）。
   - 断网下点击检查更新明确报错。
