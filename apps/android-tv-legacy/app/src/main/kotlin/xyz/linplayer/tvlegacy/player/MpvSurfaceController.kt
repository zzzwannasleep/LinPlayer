package xyz.linplayer.tvlegacy.player

import android.view.SurfaceHolder
import android.view.SurfaceView
import kotlinx.serialization.json.JsonArray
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
 * - 必须使用 `SurfaceView`，严禁使用 `TextureView`；
 * - 仅在 `surfaceChanged(w > 0, h > 0)` 时调用 `core.setSurface(h.surface, w, ht)`；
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

    private val callback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            // 不在此处绑定：需等 surfaceChanged 拿到非零尺寸后再传给 libmpv
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            if (width <= 0 || height <= 0 || !holder.surface.isValid) return
            Logs.d(TAG, "surfaceChanged ${width}x$height -> core.setSurface")
            core.setSurface(holder.surface, width, height)
            attached = true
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
        val frame = holder.surfaceFrame
        if (holder.surface != null && holder.surface.isValid && frame.width() > 0 && frame.height() > 0) {
            core.setSurface(holder.surface, frame.width(), frame.height())
            attached = true
        }
    }

    /** 同步阻塞解绑并移除 SurfaceHolder 回调。可在 `onDestroyView` / 切核时重复安全调用。 */
    fun release() {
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
     * 应用低版本 TV 专项 mpv 参数：
     * - 默认 `hwdec=mediacodec-copy`（按 [UiPrefs.mpvHwdec]）；
     * - 默认关闭 GLSL 着色器，避免老盒子 Mali-400/450 等 GPU 过载。
     */
    suspend fun applyLegacyDefaults(app: AppState) {
        val hwdec = UiPrefs.mpvHwdec.value
        runCatching {
            app.call(
                "player.mpvCommand",
                JsonObject(
                    mapOf(
                        "args" to JsonArray(
                            listOf(
                                JsonPrimitive("set"),
                                JsonPrimitive("hwdec"),
                                JsonPrimitive(hwdec),
                            )
                        )
                    )
                ),
            )
        }
        runCatching {
            app.call(
                "player.mpvCommand",
                JsonObject(
                    mapOf(
                        "args" to JsonArray(
                            listOf(
                                JsonPrimitive("set"),
                                JsonPrimitive("glsl-shaders"),
                                JsonPrimitive(""),
                            )
                        )
                    )
                ),
            )
        }
    }
}
