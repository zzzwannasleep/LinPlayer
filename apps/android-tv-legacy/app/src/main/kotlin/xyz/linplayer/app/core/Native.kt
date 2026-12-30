package xyz.linplayer.app.core

import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import android.view.Surface

/**
 * 核心层的 C ABI（SPEC §5.1）。**这是 UI 与业务之间唯一的边界。**
 *
 * JNI 符号绑定在 `Java_xyz_linplayer_app_core_Native_*`（`core/ffi/jni_android.go`），
 * 因此包名、类名与全部 `external` 方法签名必须与 `apps/android/shared` 严格一致。
 *
 * Android 5.0 / 5.1 (API 21–22) 的系统 `linker` 在加载 `liblpcore.so` 时可能不会按深度
 * 依赖顺序自动解析同目录的 `DT_NEEDED` 共享库，因此在 `init` 块中按依赖关系自底向上显式
 * `System.loadLibrary(...)`。
 *
 * ⚠️ `nextEvent` **有且仅有一个消费者线程**（SPEC §5.6），由 [CoreClient] 独占调用。
 */
internal object Native {
    private const val TAG = "LinPlayerNative"

    /**
     * 可选/前置依赖动态库（按自底向上顺序）。
     * 不同 ABI/裁剪构建中部分 FFmpeg 库（如 `avdevice`、`avfilter`）可能被静态合并或未打包，
     * 捕获 `UnsatisfiedLinkError` 仅记日志；真正必需的 `mpv` 与 `lpcore` 在下方强校验。
     */
    private val BOTTOM_UP_PRELOAD_LIBS = arrayOf(
        "c++_shared",
        "avutil",
        "swresample",
        "swscale",
        "avcodec",
        "avformat",
        "avfilter",
        "avdevice",
    )

    init {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            for (lib in BOTTOM_UP_PRELOAD_LIBS) {
                try {
                    System.loadLibrary(lib)
                } catch (e: UnsatisfiedLinkError) {
                    Log.d(TAG, "Optional native library '$lib' not loaded: ${e.message}")
                }
            }
        }
        loadRequiredLibrary("mpv")
        loadRequiredLibrary("lpcore")
    }

    private fun loadRequiredLibrary(lib: String) {
        try {
            System.loadLibrary(lib)
        } catch (e: UnsatisfiedLinkError) {
            Log.e(TAG, "Failed to load required native library '$lib'", e)
            throw UnsatisfiedLinkError(
                "Required native library 'lib$lib.so' failed to load: ${e.message}"
            ).apply { initCause(e) }
        }
    }

    external fun abiVersion(): Int
    external fun init(configJson: String): Int
    external fun call(seq: Long, cmd: String, argsJson: String): Int
    external fun cancel(seq: Long)

    /** 超时返回 null。C 侧已 `lp_free`，返回标准 UTF-8 字节避免 JNI Modified UTF-8 SIGABRT。 */
    external fun nextEvent(timeoutMs: Int): ByteArray?

    external fun shutdown()

    /**
     * 视频通道 A（SPEC §7.2）。`surface == null` 表示解绑。
     *
     * ☠ 解绑必须同步阻塞：`surfaceDestroyed` 中必须直接调用，不可切到异步线程。
     */
    external fun setSurface(surface: Surface?, width: Int, height: Int): Int

    // ---------------------------------------------------------------- libass (ExoPlayer 字幕通道)

    /** 这个构建的 libass API 版本。0 或负数 = 不可用。 */
    external fun assVersion(): Int

    /** 内封轨：header 是 MKV 的 CodecPrivate（`Format.initializationData[0]`）。 */
    external fun assOpen(header: ByteArray?, fontsDir: String): Int

    /** 外挂轨：整份 .ass / .ssa 文件的字节。 */
    external fun assOpenFile(file: ByteArray, fontsDir: String): Int

    /**
     * 一条事件。
     * ☠ body 必须是 Matroska 口径（`ReadOrder,Layer,Style,…,Text`），
     * 不带 `Dialogue:`、不带时间 —— 时间走后两个参数（毫秒）。
     */
    external fun assChunk(body: ByteArray, startMs: Long, durMs: Long)

    /** frame = 位图尺寸；video = 片源分辨率。 */
    external fun assSetSize(frameW: Int, frameH: Int, videoW: Int, videoH: Int)

    /** 返回 -1 出错 / 0 和上一帧一样（不必重绘） / 1 位图已更新。 */
    external fun assRender(bitmap: Bitmap, posMs: Long, force: Boolean): Int

    /** 这一帧的字幕内容变了没有。不碰位图 —— 双缓冲用它决定要不要画。 */
    external fun assChanged(posMs: Long): Boolean

    /** 字幕样式：缩放 + 竖直位置（mpv 口径：0 顶 .. 100 底）。 */
    external fun assSetStyle(scale: Double, position: Int)

    external fun assClose()

    /** 灌入内嵌字体（MKV 附件里抠出来的）。 */
    external fun assAddFont(name: String, data: ByteArray): Int
}
