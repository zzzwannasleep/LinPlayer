# 双内核与外部播放器规格 (`PLAYER-SPEC.md`)

> 播放体验是老电视盒子的生命线。本客户端采用 **「ExoPlayer (Media3) 为默认主内核 + `libmpv` 为全能兜底内核 + 外部播放器 Intent 为第三逃生舱」** 的三层播放架构，并完整保留特效字幕（`Libass`）、在线字幕、弹幕与片头片尾跳过。

---

## 1. 播放内核选型与职责划分

| 角色 | 内核 | 适用场景 | Android 5–7 专项调优 |
| :--- | :--- | :--- | :--- |
| **主内核（默认）** | **Media3 ExoPlayer** + **FFmpeg 音频软解扩展** + **现有 `Libass` JNI** | 90% 常规 Emby/网盘/本地片源（H.264 / H.265 / VP9 / MP4 / MKV / HLS） | 1. 视频走系统 `MediaCodec` 硬解，省 CPU/低发热；<br>2. 音频自动回退 FFmpeg 软解（解决老盒子无 AC3/EAC3/DTS/TrueHD 解码器导致有画无声）；<br>3. 绑定 `OkHttpDataSource` 兼容 TLS 1.2 与自签证书 |
| **兜底内核** | **`libmpv`**（Go Core 通道 A） | Hi10P 番剧、奇葩封装、PGS/复杂特效字幕、老盒子 `MediaCodec` 花屏/音画不同步 | 1. 默认 `hwdec=mediacodec-copy`（老 Android 5–6 上直通 `mediacodec` 易黑屏）；<br>2. 默认关闭 GLSL 着色器与补帧滤镜；<br>3. 统一使用 `SurfaceView` |
| **逃生舱** | **外部播放器 (`Intent`)** | 魔改芯片（海思/全志等）仅内置播放器支持私有硬解 4K/HDR 时 | 透传直链 URL、标题与 HTTP Headers（兼容 MX Player / Kodi / Nova / 盒子自带播放器） |

> **支持播放中无缝切核**：在播放器快捷菜单中切换 `ExoPlayer ↔ libmpv` 时，携带当前播放位置 `resumeAt` 重载当前路由，无缝续播不丢失服务端进度。

---

## 2. 视频渲染层硬性规范（必须用 `SurfaceView`）

无论是 ExoPlayer 还是 `libmpv`，**视频画布一律使用 `SurfaceView`，严禁使用 `TextureView`**：
- `SurfaceView` 走独立硬件合成层，零拷贝、零 Overdraw，对 Android 5–7 老旧 GPU 至关重要。
- **`libmpv` 同步解绑红线**（继承 [VideoSurface.kt](../../apps/android/shared/src/main/kotlin/xyz/linplayer/app/ui/player/VideoSurface.kt)）：
  - 仅在 `surfaceChanged(w > 0, h > 0)` 时调用 `core.setSurface(surface, w, h)`；
  - 在 `surfaceDestroyed` 中**必须同步阻塞调用 `core.setSurface(null, 0, 0)`**，严禁丢到协程或后台线程异步执行，否则必然触发 use-after-free 闪退。
  - 在 `PlayerFragment.onDestroyView()` 中再次兜底解绑。

---

## 3. ExoPlayer 字幕与 `Libass` 原生叠加层

为在 ExoPlayer 模式下保留完整的 ASS/SSA 特效字幕与双语字幕体验：
1. **复用现有 JNI 通道**：直接使用 [Libass.kt](../../apps/android/shared/src/main/kotlin/xyz/linplayer/app/ui/player/Libass.kt) 与 [MkvFonts.kt](../../apps/android/shared/src/main/kotlin/xyz/linplayer/app/ui/player/MkvFonts.kt)，字体目录保持 `/system/fonts` 并自动提取 MKV 内封字体。
2. **原生 `LibassOverlayView`**：
   - 继承普通 `View`（或 `ImageView`），叠放在 `SurfaceView` 上方。
   - 复用单张按视频渲染分辨率分配的 `Bitmap`（`ARGB_8888`，避免每帧 `Bitmap.createBitmap` 引发 Android 5 Dalvik/ART 频繁 GC 卡顿）。
   - 仅当 `Native.assChanged(...)` 返回帧有变化时才触发 `assRender` + `invalidate()`；静止字幕行 **0 CPU 渲染开销**。
3. **纯文本字幕（SRT / VTT）与 PGS 位图字幕**：使用原生 `SubtitleView`（或轻量自定义 `TextView` 描边控件）渲染，支持设置字号、颜色、描边粗细、底部边距与时间轴延迟偏移。

---

## 4. 弹幕层低端机优化 (`DanmakuView`)

- 复用现有 [DanmakuAtlas.kt](../../apps/android/shared/src/main/kotlin/xyz/linplayer/app/ui/player/DanmakuAtlas.kt) 与 `DanmakuRetainer.kt` 的轨道排版与碰撞检测逻辑。
- **渲染器改写**：放弃 Compose `Canvas`，改用原生自定义 `View` + `Choreographer` 驱动绘制，文字描边缓存到轻量 `LruCache<String, Bitmap>`（严格限制缓存字节上限，如 `8MB`）。
- **老盒子保护机制**：
  - 提供设置项：`弹幕同屏上限`（默认低端机 `30` 条）、`弹幕绘制帧率`（`30fps` / `60fps`，老盒子默认 `30fps` 即可大幅降低主线程负载）、`显示区域`（1/4 屏、半屏、全屏）、`透明度`。

---

## 5. 完整播控交互与功能清单

进入 `PlayerFragment` 时主动调用 `Glide.get(ctx).clearMemory()` 释放列表页海报内存，确保播放期内存充裕。

### 5.1 遥控器快捷键映射
| 按键 | 播控栏隐藏时 | 播控栏显示时 |
| :--- | :--- | :--- |
| `DPAD_CENTER / ENTER / MEDIA_PLAY_PAUSE` | 暂停 / 恢复并短显状态图标 | 触发当前聚焦按钮 |
| `DPAD_LEFT / RIGHT` | 快退 / 快进（短按 10s，长按加速步进，松手 Seek） | 调节进度条或切换按钮焦点 |
| `DPAD_UP` | 呼出底部选集条（剧集）或快捷面板 | 向上移动焦点 |
| `DPAD_DOWN` | 呼出底部播控栏（进度条 + 常用功能按钮） | 向下移动焦点 |
| `MENU` | 直接打开右侧抽屉面板（内核 / 音轨 / 字幕 / 弹幕 / 画面） | 关闭抽屉面板 |
| `BACK` | 首次按提示「再按一次退出播放」，2 秒内再按退出（防误触） | 关闭当前面板或隐藏播控栏 |

### 5.2 播放器功能全覆盖（与现有 TV 端一致）
- **核心播控**：播放/暂停、进度条与精确 Seek、上一集/下一集、自动连播、片头/片尾跳过浮窗（固定右下角，按 `OK` 立即跳过）。
- **轨道与版本**：音轨切换、内封/外挂字幕切换、主副双字幕、字幕偏移与字号调整、视频版本/清晰度切换、线路切换。
- **在线字幕面板**：完整接入 `core` 的 6 大在线字幕源搜索、下载与即时挂载；合规验证弹窗（如需要手动确认/验证码提示）采用轻量原生 `AlertDialog` 承载（遵循 [../ONLINE-SUBTITLES-SPEC.md](../ONLINE-SUBTITLES-SPEC.md)）。
- **画面与速度**：倍速播放（0.5x – 3.0x）、画面比例（适应 / 填充 / 拉伸 / 16:9 / 4:3）。
- **播放状态与进度回传**：复用 `ExoEventBridge.kt` 与 Go Core 的播放进度上报、历史记录写入、断点续播；退出播放器时同步刷新首页「继续观看」状态。
- **外部播放器调用**：点击「外部播放器打开」时，通过核心层获取当前直链与 Header，构造 `Intent(Intent.ACTION_VIEW)` 携带 `title`、`headers` 等通用 Extra（兼容 MX Player / Kodi / Nova / 系统播放器）拉起外部 App，返回后弹窗询问是否标记已看。

---

## 6. 音频焦点与系统兼容性（Android 5–7）

- **音频焦点**：使用 API 21 兼容的 `AudioManager.requestAudioFocus(listener, STREAM_MUSIC, AUDIOFOCUS_GAIN)`（API 26+ 才使用 `AudioFocusRequest`，通过 `Build.VERSION.SDK_INT` 分支）。
- **屏幕常亮**：播放期间在 `Activity.window` 设置 `FLAG_KEEP_SCREEN_ON`，暂停超过 60 秒或退出播放时清除。
- **音画同步与内存兜底**：ExoPlayer `DefaultLoadControl` 在 1GB 低内存设备上收紧缓冲上限（例如 `minBufferMs = 15_000`, `maxBufferMs = 30_000`, `targetBufferBytes = 16MB`），防止大码率 4K 影片直接把老盒子缓冲到 OOM。
