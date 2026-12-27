# ARNet 实时超分辨率集成规格（ARNET-SUPER-RES-SPEC）

本文档定义 LinPlayer 集成 **ARNet**（来源：[TianZerL/ACNetGLSL](https://github.com/TianZerL/ACNetGLSL)，固定 commit `c7d2d8dbb5364c550e5bfb738860fc9bcc0ea424`）实时动漫超分辨率能力的完整架构、算力分档、下载镜像复用、设置页预编译与多端 UI 规范。

---

## 1. 产品定位与页面分工

1. **Anime4K 保持默认内置，移出「画质与补帧」设置页**
   - Anime4K 6 个官方档位（`ak_a` ~ `ak_ca`）已内置在二进制中、开箱即用，用户直接在**播放器内画质面板**随时切换，不再占用设置页「画质与补帧」板块。
2. **「画质与补帧」设置页聚焦“需下载/预编译”的画质增强能力**
   - 区块 1：**ARNet 神经网络超分**（按算力划分档位，支持在线下载 + 预编译着色器缓存 + 设为默认 + 删除清理）。
   - 区块 2：**GPU 视频补帧**（保持现有原生平滑 + AI/TensorRT 补帧逻辑不变）。
3. **先下载编译、再进播放器播放**
   - ARNet 大模型（尤其是 32/64 残差块）首次编译 GLSL 耗时较长。所有下载、校验、显存守卫改写与 GLSL 预编译都在「画质与补帧」页完成。
   - 只有状态为 **`ready`（已下载且已编译就绪）** 的 ARNet 档位才会出现在播放器内画质切换面板中，进播放器后直接命中 `gpu-shader-cache` 秒开不卡顿。
4. **选型定型结论（选项 A：Anime4K 与 ARNet 各自独立）**
   - **独立切换，不做串联叠加**：内置 Anime4K（6 档）与下载编译的 ARNet（默认 4 档 `hdn` + 高级 4 档 `box_hdn`）在播放器面板中各自独立选用，满足“偏锐化风格看 Anime4K、偏保真抗模糊看 ARNet”的不同观感偏好。
   - **坚持纯 Fragment Shader 路线**：实测对比过 ArtCNN、CuNNy、ACNet-GAN 后确认，超过 500 KB 的 Compute Shader（`//!COMPUTE`）在 Windows D3D11 + `libplacebo` 下首次编译极易卡死或长达数分钟；而纯 Fragment Shader 的 ARNet（如 `arnet_b32` 658 KB）仅需数秒即可编译完成并满速运行。因此正式方案仅保留纯 Fragment Shader 的 ARNet 系列，并通过单元测试守卫禁止引入 Compute Shader。

---

## 2. 算力分档与模型清单

所有 ARNet 着色器均为 **纯 Fragment Shader（不含 `//!COMPUTE`）**，通过 `//!HOOK LUMA` 对亮度通道执行 2× 超分，全平台（D3D11 / OpenGL / ANGLE / GLES / Vulkan）兼容。

### 2.1 默认 4 档（`hdn` 轻度降噪，泛用推荐）

按网络残差块深度（算力线性翻倍）划分：

| 档位 ID | 显示名称 | 副标题说明 | 上游文件名 | 参数量 / 相对算力 | 精确字节数 | SHA256 | PC 端 | 移动端 |
|---|---|---|---|---|---|---|---|---|
| `arnet_b8` | ARNet Lite · 轻量超分 | 9.8K 参数 · 1× 算力 · 手机/TV/核显适用 | `arnet_f8b8_hdn.glsl` | 9,860 (1×) | `171068` | `b88b47c7b554e0106c3531f5cce491bc14161735d45463de2ace896243eeac8a` | 开放 | **开放（最低档）** |
| `arnet_b16` | ARNet Standard · 均衡超分 | 19.3K 参数 · 2× 算力 · 主流核显/入门独显 | `arnet_f8b16_hdn.glsl` | 19,268 (2×) | `333285` | `8659f37ff5877f0e7d084301997850b03bad472c7a615fe0f0e21967e7dd7012` | 开放 | 隐藏 |
| `arnet_b32` | ARNet High · 高清超分 | 38.1K 参数 · 4× 算力 · 主流独显推荐 | `arnet_f8b32_hdn.glsl` | 38,084 (4×) | `658347` | `e6125775f878f70a038c57e7ac63a85f4bf28c157d355db57514fcc46903fd6a` | 开放 | 隐藏 |
| `arnet_b64` | ARNet Ultra · 极致超分 | 75.7K 参数 · 8× 算力 · 中高端独显 | `arnet_f8b64_hdn.glsl` | 75,716 (8×) | `1308422` | `b042892a291f518d223597e674b9c062db1f6df2034bd39d13875eb06596d0c0` | 开放 | 隐藏 |

### 2.2 高级设置：老番线条修复（`box_hdn` 变体，默认折叠）

面向 480p/720p 或线条模糊、锯齿明显的老番片源，在设置页「高级设置 · 老番线条修复」折叠区提供下载与编译：

| 档位 ID | 显示名称 | 副标题说明 | 上游文件名 | 参数量 / 相对算力 | 精确字节数 | SHA256 | PC 端 | 移动端 |
|---|---|---|---|---|---|---|---|---|
| `arnet_b8_box` | 老番线条修复 · 轻量 | Box 退化线条还原 + 轻降噪 · 1× 算力 | `arnet_f8b8_box_hdn.glsl` | 9,860 (1×) | `171021` | `8f672e8aca3e1a1065631f26c6409f51cf94c033b1f4d10b1a4bbb28fcece08c` | 开放 | **开放（最低档）** |
| `arnet_b16_box` | 老番线条修复 · 均衡 | Box 退化线条还原 + 轻降噪 · 2× 算力 | `arnet_f8b16_box_hdn.glsl` | 19,268 (2×) | `333425` | `2c530e8132335b1a1da6f9f9a9942085af5e6f5d02234d90181f88139a982ac5` | 开放 | 隐藏 |
| `arnet_b32_box` | 老番线条修复 · 高清 | Box 退化线条还原 + 轻降噪 · 4× 算力 | `arnet_f8b32_box_hdn.glsl` | 38,084 (4×) | `659009` | `d554085759f56272e510a570b379c2a85677bad4675f2ae1ec01661b7b519de5` | 开放 | 隐藏 |
| `arnet_b64_box` | 老番线条修复 · 极致 | Box 退化线条还原 + 轻降噪 · 8× 算力 | `arnet_f8b64_box_hdn.glsl` | 75,716 (8×) | `1309166` | `98f860aa54780af70a5891e896ed9bcfd140c5843136db600da3d8436fcd7b83` | 开放 | 隐藏 |

### 2.3 跨端同步降级规则
- 若用户在 PC 端选中 `arnet_b16` / `arnet_b32` / `arnet_b64` 并同步偏好到移动端（`TierMedium`）：
  - 移动端查找预设时，自动将 `arnet_b*` 映射到 `arnet_b8`，将 `arnet_b*_box` 映射到 `arnet_b8_box`。
  - 若降级目标已在移动端就绪则直接生效；未就绪则本次起播回落为 `off`，**不覆盖用户已同步的偏好值**。

---

## 3. 下载、镜像源复用与目录规范

### 3.1 目录定义（`core/paths/paths.go`）
- 新增 `ArnetDir() string { return sub("shaders", "arnet") }`，落盘于 `userdata/shaders/arnet/`（非 `cache/`，避免被“清理缓存”误删）。
- 目录内文件布局：
  - `<level>.glsl`：经显存守卫改写后的最终可用着色器文件（如 `arnet_b8.glsl`）。
  - `<level>.ready.json`：下载与预编译完成标记，记录 `level`、`raw_sha256`、`compiled`、`vo`、`compiled_at`。

### 3.2 GitHub 下载源与镜像复用
- 原始 URL 模板：
  ```
  https://raw.githubusercontent.com/TianZerL/ACNetGLSL/c7d2d8dbb5364c550e5bfb738860fc9bcc0ea424/glsl/arnet/<upstream_file>
  ```
- **复用设置中的 GitHub 镜像源**：
  - 在 `core/system/update.go` 导出辅助函数（如 `GitHubDownloadURLs(rawURL string) []string` 及 `ShouldFallbackProxy(candidate string, status int, err error) bool`），复用 `config.Current().PrefsOf().UpdateProxy` + `GithubProxies` 候选链：
    - 用户配置了 `UpdateProxy`：优先走用户镜像 → 直连 → 内置公共代理 fallback。
    - 用户未配置：优先直连 → 内置公共代理 fallback。
  - 下载全程走 `httpx.Client()`，对下载的原始字节校验 SHA256，校验失败立即删除 `.part` 临时文件并报错。

### 3.3 显存安全守卫改写（与 Anime4K 一致）
- 上游 `.glsl` 默认带 `//!WHEN OUTPUT.w LUMA.w / 1.2 > OUTPUT.h LUMA.h / 1.2 > *`，导致 1080p 屏幕播 1080p 时整条跳过、4K 放大时可能爆显存。
- 校验原始 SHA256 通过后，写入 `<level>.glsl` 前自动将上述 `//!WHEN` 行替换为：
  ```glsl
  //!WHEN LUMA.w 2048 < LUMA.h 1200 < *
  ```
- 效果：≤1080p 片源在任意窗口尺寸下均执行 2× 亮度超采 + 原生高质量下缩；4K 片源自动跳过防爆显存。

---

## 4. 设置页离屏预编译机制

### 4.1 预编译目标
在用户点击「下载并编译」后，下载校验落盘完毕即自动进入 `compiling` 阶段：
1. 提前触发 mpv / `libplacebo` 将该 `.glsl` 编译并写入 `paths.ShaderCacheDir()`（`userdata/cache/shader-bin/`）。
2. 提前捕获当前显卡/驱动的编译或派发错误（复用 `isShaderCompileError`），在设置页直接提示失败原因。

### 4.2 Windows 端离屏预编译实现（`core/player/arnet_precompile_windows.go`）
- 互斥控制：同一时刻只允许一个 ARNet 准备任务（`arnetBusy`），避免并发抢占显存。
- 创建 1×1 不可见 Win32 隐藏窗口（`CreateWindowExW`，无边框、不激活、不显示），启动独立临时 `mpv_handle`：
  - 选项与正式播放器完全对齐：复用 `baseOptions` + `windowsSurfaceOptions(hiddenHWND)`（确保 `vo=gpu-next`、`gpu-api=d3d11`、`gpu-context=d3d11`、`gpu-shader-cache=yes`、`gpu-shader-cache-dir=paths.ShaderCacheDir()`、缩放参数完全一致，从而保证缓存哈希 100% 命中）。
  - 附加静音/极速参数：`ao=null`、`hwdec=no`、`keep-open=no`、`frames=2`、`glsl-shaders=<target.glsl>`。
  - 加载虚拟源：`av://lavfi:color=c=black:s=1280x720:d=0.1` + `vf=format=yuv420p`（确保存在 `LUMA` 平面且满足 `LUMA.w < 2048` 触发编译）。
  - 等待首帧渲染结束或 `MPV_EVENT_END_FILE`（超时上限 90 秒，支持大号 `b64` 首次编译），期间收集 `evLogMessage` 日志。
  - 结束后立即 `mpv_terminate_destroy` 并销毁隐藏 HWND。
- 若日志出现 `isShaderCompileError` 或超时/初始化失败，返回具体错误信息；否则写入 `<level>.ready.json`（`compiled: true`）。

### 4.3 非 Windows / Android 端（`core/player/arnet_precompile_other.go`）
- Android 端仅开放最低档 `arnet_b8` / `arnet_b8_box`（~171 KB，纯 Fragment Shader）。
- 下载校验并改写落盘后，若平台无独立离屏预编译通道，直接写入 `<level>.ready.json`（`compiled: true`），首次播放时由 mpv 实时编译并写入 `ShaderCacheDir`（`f8b8` 编译仅需约 1 秒）。

---

## 5. 命令与事件协议（`COMMANDS.md`）

需在 `docs/go-migration/COMMANDS.md` 注册以下 3 条命令并运行 `scripts/gen-bindings.py` 同步所有端绑定：

### 5.1 `player.arnetState`
- **参数**：无 `{}`
- **返回**：
  ```json
  {
    "gpu": "NVIDIA GeForce RTX 4060",
    "busy": false,
    "active_level": "arnet_b16",
    "levels": [
      {
        "id": "arnet_b8",
        "name": "ARNet Lite · 轻量超分",
        "subtitle": "9.8K 参数 · 1× 算力 · 手机/TV/核显适用",
        "category": "default",
        "bytes": 171068,
        "status": "ready",
        "selected": false,
        "error": ""
      }
    ]
  }
  ```
  - `category`：`"default"`（默认 4 档）或 `"advanced"`（老番线条修复）。
  - `status`：`"not_installed"` | `"downloading"` | `"compiling"` | `"ready"` | `"failed"`。
  - 移动端（`TierMedium`）仅返回 `arnet_b8`（default）和 `arnet_b8_box`（advanced）。

### 5.2 `player.arnetPrepare`
- **参数**：`{ "level": "arnet_b32" }`
- **行为**：异步启动（或若已 `ready` 直接返回）下载 → SHA256 校验 → 守卫改写 → 预编译流程；立即返回 `{ "started": true, "level": "arnet_b32" }`。
- **进度事件**：通过总线持续推送 `player.arnetProgress`：
  ```json
  {
    "level": "arnet_b32",
    "stage": "downloading",
    "done": 327680,
    "total": 658347,
    "message": "正在下载 50%"
  }
  ```
  - `stage`：`"downloading"` → `"compiling"` → `"ready"` | `"failed"`。

### 5.3 `player.arnetRemove`
- **参数**：`{ "level": "arnet_b32" }`
- **行为**：删除 `userdata/shaders/arnet/<level>.glsl` 与 `<level>.ready.json`。若当前生效/记住的档位正好是该档位，自动切回 `off`。

### 5.4 与现有命令的联动
- `player.shaderLevels`：返回 `off` + 内置 `Anime4K`（6 档）+ **所有当前状态为 `ready` 的 ARNet 档位**（`Group: "ARNet"`）。
- `player.setShaderLevel`：支持 `arnet_*`；若目标 `arnet_*` 未就绪，返回明确错误提示“请先在「画质与补帧」页下载并编译该档位”。
- `applySavedShader`：启动/起播恢复记住的 `arnet_*` 档位（含移动端跨端降级）。

---

## 6. 多端 UI 改造要点

### 6.1 Windows (Slint)
- **`apps/windows-slint/ui/pages/settings.slint` & `app.slint`**：
  - Tab 2「画质与补帧」副标题更新为“ARNet 神经网络超分与 GPU 补帧（Anime4K 已内置于播放器）”。
  - 移除原先的 `shader-levels`（Anime4K）瓦片网格。
  - 顶部新增 **ARNet 神经网络超分** 卡片：
    - 状态条（显示进度或提示“先下载并编译，进入播放器后秒开无卡顿”）。
    - 默认 4 档网格（Lite / Standard / High / Ultra），每张卡片展示名称、算力说明、文件大小、状态徽章与操作（未下载→「下载并编译」；已就绪→点击设为默认 + 小删除按钮；下载/编译中→禁用并显示进度）。
    - 可折叠的 **高级设置 · 老番线条修复** 区块（默认折叠，展开后展示对应的 4 档 `box_hdn` 下载/编译/选用卡片）。
- **`apps/windows-slint/src/pages/settings.rs` & `main.rs`**：
  - 对接 `player_arnet_state`、`player_arnet_prepare`、`player_arnet_remove`，订阅 `player.arnetProgress` 事件实时更新进度与状态，就绪后自动刷新。
  - 补全 `shader_subtitle_for` 对 `arnet_*` 的说明（供播放器内面板复用）。

### 6.2 Android (Mobile / TV)
- 播放器内画质面板已消费 `playerShaderLevels`，就绪的 `arnet_b8` / `arnet_b8_box` 会自动出现。
- 在 Android 设置页（Mobile & TV）中增加「ARNet 轻量超分」下载卡片（默认档 `arnet_b8` + 可展开高级档 `arnet_b8_box`），复用 `playerArnetState` / `playerArnetPrepare` / `playerArnetRemove`。
