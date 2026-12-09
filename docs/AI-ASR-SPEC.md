# LinPlayer AI 听译（本地开源 ASR）技术规格说明书（SPEC v1）

> 状态：Draft（已与用户确认核心原则：纯本地开源、禁用 VAD、绝对时间锚定切片、CPU/GPU 引擎解耦自选、淘汰老模型）  
> 适用范围：Go Core（`core/transcribe/`、`core/player/`、`core/config/`、`core/prefs/`）+ Windows Native 客户端（`apps/windows-slint/`）  
> 关联文档：[AI 字幕翻译技术规格说明书](file:///d:/WorkProgram/Linplayer/docs/AI-TRANSLATION-SPEC.md)

---

## 1. 目标与核心原则

当正在播放的媒体**既没有外挂字幕，也没有可用的内封文本字幕**（如无字幕生肉视频，或仅含 PGS / DVDSub / VOBSUB 等无法文本提取的图形字幕）时，通过**纯本地开源语音识别（ASR）**听出带精确时间轴的原文，并直接喂入已落地的 `core/translate` 翻译管线，实现**「边看边听 → 实时译出双语字幕 → 5 套样式托底渲染 → Emby 规范导出」**的完整闭环。

### 核心原则
1. **纯本地开源，不做云端 ASR**：
   - 云端听写按分钟计费且首包延迟高，不做云端 ASR 兜底；全部识别在本地完成，零额外 API 费用。
2. **禁用 VAD（拒绝语音活动检测切分）**：
   - 实测经验表明，前置 VAD（如 Silero VAD）切分气口和背景音极易导致时间戳漂移或句首尾被削。
   - 统一采用**固定时间窗口 + 媒体绝对时间锚定**切片，不经过任何 VAD 重组时间轴。
3. **淘汰旧模型，聚焦 3 类场景的 3 款主力模型**：
   - 移除 `core/transcribe/model.go` 中现有的 `tiny`、`base`、`medium`、`large-v3` 四档老模型；
   - 仅保留分别面向**日韩极速/轻量**、**日语专项**、**英文与广泛多语种**的三款现代开源模型。
4. **CPU / GPU 引擎解耦，下载时自选，不与补帧/超分抢显存**：
   - 播放器本身可能开启 GPU 补帧（SVP/RIFE）或超分（Anime4K/FSR/RTX），高负载 GPU 推理会抢占显存与着色器导致画面掉帧。
   - **模型权重与推理引擎分离**：模型权重（`.bin` / `.onnx`）CPU/GPU 通用，只需下载一次；推理引擎（Runtime）支持用户在下载时自选 **仅 CPU / 仅 GPU / CPU+GPU 全下**，并支持随时切换。
5. **流量友好（复用缓存边界）**：
   - 对于 `.strm` / 302 网盘直链等依赖本地预取缓存的远程流，严格只在 `prefetch.Handle.CachedSpans()` 已缓冲区间内抽音频听写，不额外偷跑上游带宽。

---

## 2. 模型清单与老模型淘汰策略

### 2.1 三款保留主力模型

| 模型 Key | 展示名称 | 适用语种与场景 | 推理引擎 | 权重文件 / 体积 | 默认源 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `sensevoice-small` | **SenseVoice-Small（日韩极速）** | **日 / 韩 / 英 / 中 / 粤**；非自回归架构，纯 CPU 即可极速跑通，低占用首选 | `sherpa-onnx` | `model.int8.onnx` + `tokens.txt`（打包约 **230 MB**） | GitHub `k2-fsa/sherpa-onnx` (`asr-models`) |
| `kotoba-whisper` | **Kotoba-Whisper v2.2（日语专项）** | **日剧 / 动画**；基于 ReazonSpeech 蒸馏自 `large-v3`，速度较 `large-v3` 快约 6 倍，显著降低日语复读幻觉 | `whisper.cpp` | `kotoba-whisper-v2.2-ggml-q5_0.bin`（约 **513 MB**） | Hugging Face `0x3/kotoba-whisper-v2.2-ggml`（支持镜像） |
| `whisper-turbo` | **Whisper-large-v3-turbo（通用多语种）** | **英文 / 欧美剧 / 广泛 99 语种**；精简解码层，兼顾速度与复杂口音、长难句高精度 | `whisper.cpp` | `ggml-large-v3-turbo-q5_0.bin`（约 **574 MB**） | Hugging Face（支持镜像） |

### 2.2 老模型淘汰与配置兼容
- 从 `core/transcribe/model.go` 的 `Models()` 列表移除 `tiny`、`base`、`medium`、`large`。
- `ModelOf(key)` 对旧配置键（`tiny`/`base`/`medium`/`large`）做向后迁移映射或显式引导：
  - UI 下拉框与设置页仅展示上述 3 款新模型；
  - 若旧配置文件残留旧 key，自动平滑回落到 `whisper-turbo`（或提示用户重新选择并下载新模型），并在“模型管理”中提供一键清理旧 `ggml-*.bin` 释放磁盘空间的入口。

---

## 3. CPU / GPU 引擎分离与下载选择

### 3.1 目录隔离（互不覆盖）
所有持久化文件继续存放在 `userdata/`（不进 `cache/`，防止清理缓存误删）：
```text
userdata/
├── models/
│   ├── ggml-large-v3-turbo-q5_0.bin          # Whisper Turbo 权重（CPU/GPU 共用）
│   ├── kotoba-whisper-v2.2-ggml-q5_0.bin     # Kotoba 日语权重（CPU/GPU 共用）
│   └── sense-voice-small-int8/               # SenseVoice 权重目录（CPU/GPU 共用）
│       ├── model.int8.onnx
│       └── tokens.txt
└── bin/
    └── asr/
        ├── cpu/                              # 纯 CPU 引擎（zero VRAM）
        │   ├── whisper-cli.exe               # whisper.cpp CPU 版
        │   ├── sherpa-onnx-offline.exe       # sherpa-onnx CPU 版
        │   └── onnxruntime.dll
        └── gpu/                              # GPU 加速引擎（Vulkan / CUDA）
            ├── whisper-cli.exe               # whisper.cpp Vulkan/CUDA 版
            ├── ggml-vulkan.dll / ggml-cuda.dll
            └── (可选) sherpa-onnx-cuda/      # N 卡 CUDA 版 sherpa-onnx
```

### 3.2 下载交互（三选一）
用户首次点击下载模型或打开「扩展组件 / AI 听译引擎」时：
1. 系统先探测本机硬件能力（是否存在 Vulkan 设备 / NVIDIA CUDA 环境）与当前播放器超分/补帧开关状态。
2. 弹出引擎选择提示：
   - **仅下载 CPU 引擎**：体积小、零显存占用；**推荐给同时开启视频补帧或超分的用户**。
   - **仅下载 GPU 引擎**：`whisper.cpp` 优先提供 **Vulkan 版**（AMD / Intel / NVIDIA 通用，无需用户另装 CUDA Toolkit），N 卡也可选择 CUDA 版；适合未开重度渲染或显存充裕的机器。
   - **CPU + GPU 全部下载**：两套二进制隔离存放，用户可在设置页或播放器抽屉随时一键切换。
3. **运行后端策略配置（`ASRBackend`）**：
   - `auto`（默认）：有 GPU 引擎且当前未开启重度GPU渲染（或用户偏好 GPU）时走 GPU，否则走 CPU；
   - `cpu`：强制走 CPU 引擎（绝对不抢补帧/超分显存）；
   - `gpu`：强制走 GPU 引擎（仅当 GPU 引擎已下载时可选）。

---

## 4. 禁用 VAD 的固定窗口切片与去重算法

为彻底避免 VAD 带来的时间戳漂移，采用**固定长度滑动时间窗口**：

### 4.1 窗口参数
- **窗口步长（`strideSec`）**：`30.0` 秒
- **重叠缓冲区（`overlapSec`）**：`1.5` 秒
- **单次抽取窗口**：第 $k$ 段覆盖媒体绝对时间区间 $[T_{\text{start}}, T_{\text{end}}]$：
  - $T_{\text{start}} = \max(0, P_0 + k \cdot \text{strideSec} - \text{overlapSec})$
  - $T_{\text{end}} = T_{\text{start}} + \text{strideSec} + \text{overlapSec}$

### 4.2 音频抽取（不偷跑 302 流量）
- **本地文件**：直接以 `ffmpeg -y -loglevel error -ss {T_start} -t {duration} -i "{path}" -vn -ac 1 -ar 16000 -f wav {out.wav}` 精准抽取。
- **远程流（Emby / `.strm` / 302）**：
  - 优先检查 `prefetch.Handle.CachedSpans()`：确认 $[T_{\text{start}}, T_{\text{end}}]$ 对应字节区间已落盘（与 [core/player/extract_sub.go](file:///d:/WorkProgram/Linplayer/core/player/extract_sub.go) 中的 `selectCachedTimeWindow` 复用同一缓存探测机制），从 `CachedURL` 抽取音频，**零额外网络请求**；
  - 若当前点尚未缓冲完成，等待预取推进或仅处理已缓冲部分，绝不发起整片全量拉流。

### 4.3 绝对时间锚定与重叠去重
1. **绝对时间戳恢复**：
   - ASR 引擎对切片 `out.wav` 产出的每条字幕相对时间为 $[t_s, t_e]$，换算回原片绝对时间：
     $$\text{AbsStart} = T_{\text{start}} + t_s, \quad \text{AbsEnd} = T_{\text{start}} + t_e$$
   - 注：`SenseVoice-Small` 若由 `sherpa-onnx` 输出 token 级时间戳与标点，同样以 `30s` 固定窗口喂入并按标点/最大字数切分为标准字幕行（每行 $\le 6\text{s}$ 或遇句末标点断句），再叠加 $T_{\text{start}}$，无需 VAD 即可获得稳定时间轴。
2. **重叠区（`overlapSec = 1.5s`）去重合并**：
   - 上一窗口末尾的 cue 若延伸进当前窗口的重叠区 $[T_{\text{start}}, T_{\text{start}} + 1.5\text{s}]$：
   - 比较上一窗口最后 1~2 条 cue 与当前窗口前 1~2 条 cue：
     - 若时间中心距 $\le 1.2\text{s}$ 且文本归一化编辑距离相似度 $\ge 0.6$（或存在明显前缀/后缀重叠），保留覆盖更完整的那一条（或将跨边界被截断的后半句替换/合并）。
   - 同时限制单条 cue 时长上限，防止 Whisper 极端情况下在静音段产生跨数十秒的“幻觉长句”。

---

## 5. 调度优先级与无缝对接 `core/translate`

### 5.1 边看边听译双阶段流水线
1. **Stage 1（ASR 听写调度器）**：
   - 从当前播放位置 $P_0$ 向后按 `30s` 窗口逐块推进（若用户拖动进度条 Seek 到新位置 $P_{\text{new}}$，立即取消旧队列尾部未执行块，从 $P_{\text{new}}$ 所在窗口优先重排）。
   - 每完成一个 `30s` 窗口的听写，立即：
     - 写入本地原文缓存 `userdata/cache/subs/asr/{mediaKey}_{model}_{lang}.json`（支持中断续听、切换翻译模型免重听）；
     - 推送该批新原文 cue 到 Stage 2。
2. **Stage 2（复用 `core/translate` 翻译与渲染）**：
   - 原文 cue 直接送入现有 [core/translate/scheduler.go](file:///d:/WorkProgram/Linplayer/core/translate/scheduler.go)（保留上下文滑窗、术语表、DeepSeek/OpenAI 批量请求）；
   - 译文按现有 `StylePresets`（5 套预设 + 2 套下大上小排布）实时写入输出 `.ass` 并触发播放器 `sub-add` / `sub-reload` 增量上屏。

### 5.2 导出与命名规范
- **导出双语字幕**：复用现有 `player.exportTranslatedSub`，按 Emby 规范命名为 `{视频基名}.{lang}.ass`（如 `.chs_jpn.ass`、`.chs_eng.ass`）。
- **导出纯听写原文**：额外支持导出听写出的纯原文 `.srt`（如 `{视频基名}.jpn.srt` / `{视频基名}.kor.srt` / `{视频基名}.eng.srt`），方便用户后续精校。

---

## 6. Bus 命令与配置扩展规划

### 6.1 配置结构（`core/config/prefs.go`）
新增 `ASRPrefs`（随 `Prefs` 持久化，不存任何敏感 Key）：
- `Enabled bool`：是否允许无字幕时使用 AI 听译
- `DefaultModel string`：`whisper-turbo` | `kotoba-whisper` | `sensevoice-small`
- `Backend string`：`auto` | `cpu` | `gpu`
- `Language string`：`auto` | `ja` | `ko` | `en` | `zh`
- `AutoTranslate bool`：听出原文后是否自动送入 AI 翻译出双语（默认 `true`）

### 6.2 新增 Bus 命令（实现时同步 `docs/go-migration/COMMANDS.md` 与三端绑定）
- `prefs.getAsr` / `prefs.setAsr`：读写 ASR 配置与已安装引擎/模型状态（CPU/GPU 引擎就绪状态、3 款模型下载进度/体积）。
- `prefs.probeAsrHardware`：探测本机 GPU（Vulkan/CUDA）可用性与推荐下载方案。
- `prefs.downloadAsrEngine`：按 `mode`（`cpu` / `gpu` / `both`）下载并校验对应推理引擎。
- `prefs.downloadAsrModel` / `prefs.deleteAsrModel`：下载或删除 3 款主力模型之一（支持镜像基址）。
- `prefs.purgeLegacyWhisperModels`：一键清理旧版 `tiny`/`base`/`medium`/`large-v3` 权重文件。
- `player.asrTranslate` / `player.cancelAsrTranslate` / `player.asrTranslateStatus`：从当前播放点启动/取消/查询边看边听译任务（并发出 `player.asrProgress` 事件）。

---

## 7. UI 交互规划（`apps/windows-slint/`）

1. **设置页「AI 听译（本地语音识别）」卡片**：
   - **默认听写模型**（3 选 1 卡片：`SenseVoice-Small 日韩极速` / `Kotoba-Whisper 日语专项` / `Whisper-Turbo 通用多语种`），显示已下载状态与一键下载/删除按钮；
   - **推理引擎管理**：显示本机硬件探测结果，点击下载时弹窗让用户选择「**仅 CPU（不抢补帧/超分显存）**」「**仅 GPU**」「**CPU + GPU 全下**」；
   - **运行时后端切换**：`自动` / `强制 CPU` / `优先 GPU`（未下载对应引擎时灰显提示）；
   - **旧模型清理**：若检测到旧 `ggml-tiny/base/medium/large*.bin`，提示一键释放空间。
2. **播放器 `C` 字幕抽屉兜底入口**：
   - 当检测到当前视频**无外挂字幕且无可用内封文本字幕**（或仅图形字幕）时，在 AI 翻译卡片区域展示「**未检测到可用文本字幕 → 使用本地 AI 听译**」；
   - 提供快捷选择：**模型（3 选 1）** + **源语种（自动 / 日 / 韩 / 英）** + **后端（CPU / GPU）**，点击「**开始边看边听译**」即刻运行，下方实时显示「已听写至 mm:ss · 已翻译 N 句」，完成后支持同样的 5 套样式热切换与 Emby 规范导出。

---

## 8. 里程碑与验证门禁

- **M1（模型与引擎层）**：重构 `core/transcribe/`，移除旧 4 档模型，接入 3 款新模型与 `cpu`/`gpu` 双目录探测、下载器、固定 `30s` 窗口 + 重叠去重单测。
- **M2（播放器边听边译管线）**：打通 `core/player/` 缓存边界音频切片 → ASR → `core/translate` 增量双语 ASS 上屏 + Seek 重排。
- **M3（Slint UI 与实测验收）**：完成设置页引擎下载选择弹窗、后端切换与播放器抽屉兜底入口；实测无字幕日剧/韩剧/英剧片段在 CPU 与 GPU 模式下时间轴误差与双语输出效果，全量跑通 `check-bindings.sh`、`go test`、`cargo test` 与 Release 打包。
