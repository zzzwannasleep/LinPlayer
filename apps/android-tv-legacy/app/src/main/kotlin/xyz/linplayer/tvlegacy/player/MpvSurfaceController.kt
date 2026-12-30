package xyz.linplayer.tvlegacy.player

import android.view.SurfaceHolder
import android.view.SurfaceView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.core.CorePort
import xyz.linplayer.app.core.Logs
import xyz.linplayer.tvlegacy.data.AppState
import xyz.linplayer.tvlegacy.data.UiPrefs

/**
 * `libmpv` 视频渲染层控制器（通道 A）。
 *
 * 硬性红线：
 * - 必须使用独立的全新 `SurfaceView`，严禁使用 `TextureView` 或与 ExoPlayer 复用同一 Surface；
 * - 仅在 `surfaceChanged(w > 0, h > 0)` 时调用 `core.setSurface(h.surface, w, ht)`，
 *   并在确认返回 `0` 后通过 [awaitSurfaceReady] 放行 `player.play`；
 * - 在 `surfaceDestroyed` 与 [release] 中**必须同步阻塞调用 `core.setSurface(null, 0, 0)`**，
 *   严禁切到协程或后台线程异步执行，防止 Surface 销毁后 libmpv 写入触发 use-after-free 闪退。
 */
class MpvSurfaceController(
    private val core: CorePort,
    private val surfaceView: SurfaceView,
) {
    private companion object {
        const val TAG = "lp-mpv-surface"
    }

    @Volatile
    private var attached = false

    @Volatile
    private var released = false

    private val surfaceReady = CompletableDeferred<Boolean>()

    private val callback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            // 不在此处绑定：需等 surfaceChanged 拿到非零尺寸后再传给 libmpv
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            if (released || width <= 0 || height <= 0) return
            val surface = holder.surface ?: return
            if (!surface.isValid) return
            Logs.d(TAG, "surfaceChanged ${width}x$height -> core.setSurface")
            val rc = core.setSurface(surface, width, height)
            if (rc == 0) {
                attached = true
                surfaceReady.complete(true)
            } else {
                Logs.w(TAG, "core.setSurface failed rc=$rc (${width}x$height)")
            }
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            // ★ 同步阻塞解绑，绝对禁止异步化
            Logs.d(TAG, "surfaceDestroyed -> synchronous core.setSurface(null, 0, 0)")
            core.setSurface(null, 0, 0)
            attached = false
        }
    }

    fun bind() {
        surfaceView.holder.addCallback(callback)
        val holder = surfaceView.holder
        val surface = holder.surface
        val frame = holder.surfaceFrame
        if (surface != null && surface.isValid && frame.width() > 0 && frame.height() > 0) {
            val rc = core.setSurface(surface, frame.width(), frame.height())
            if (rc == 0) {
                attached = true
                surfaceReady.complete(true)
            } else {
                Logs.w(TAG, "bind core.setSurface failed rc=$rc (${frame.width()}x${frame.height()})")
            }
        }
    }

    /**
     * 等待 `SurfaceView` 完成 `surfaceChanged(w > 0, h > 0)` 且 `core.setSurface(...) == 0`。
     * 必须在发出 `player.play` 之前调用，避免 Go 核心层 `waitRenderCtx` 超时或 vo 建链失败。
     */
    suspend fun awaitSurfaceReady(timeoutMs: Long = 5000L): Boolean {
        if (attached) return true
        if (released) return false
        return withTimeoutOrNull(timeoutMs) { surfaceReady.await() } == true
    }

    /** 同步阻塞解绑并移除 SurfaceHolder 回调。可在 `onDestroyView` / 切核时重复安全调用。 */
    fun release() {
        released = true
        if (!surfaceReady.isCompleted) {
            surfaceReady.complete(false)
        }
        surfaceView.holder.removeCallback(callback)
        if (attached) {
            core.setSurface(null, 0, 0)
            attached = false
        } else {
            // 兜底确保核心层释放 vo 引用
            core.setSurface(null, 0, 0)
        }
    }

    /**
     * 在 `player.play` 成功起播后应用低版本 TV 专项 mpv 属性：
     * - 默认不强行覆盖核心层 `hwdec`（保留核心层 `auto-safe` 与硬解崩溃熔断保护，避免 10-bit HEVC 重复触发 MediaCodec 失败卡顿）；
     *   仅当用户显式选择了纯软解 `no` 或直通 `mediacodec` 时才覆盖；
     * - 清空 `glsl-shaders`，避免老盒子 Mali-400/450 等 GPU 过载。
     */
    suspend fun applyLegacyDefaults(app: AppState) {
        val hwdec = UiPrefs.mpvHwdec.value
        if (hwdec == UiPrefs.HWDEC_NO || hwdec == UiPrefs.HWDEC_MEDIACODEC) {
            runCatching {
                app.call(
                    "player.mpvSet",
                    JsonObject(
                        mapOf(
                            "name" to JsonPrimitive("hwdec"),
                            "value" to JsonPrimitive(hwdec),
                        )
                    ),
                )
            }
        }
        runCatching {
            app.call(
                "player.mpvSet",
                JsonObject(
                    mapOf(
                        "name" to JsonPrimitive("glsl-shaders"),
                        "value" to JsonPrimitive(""),
                    )
                ),
            )
        }
    }
}
