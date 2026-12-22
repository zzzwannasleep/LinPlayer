package xyz.linplayer.app.ui.player

import android.os.Build
import android.view.Surface
import xyz.linplayer.app.core.Logs

private const val TAG_AFR = "lp-afr"

/**
 * AFR（自动帧率匹配）封装。
 *
 * - API 31+：调用 `Surface.setFrameRate(fps, FRAME_RATE_COMPATIBILITY_FIXED_SOURCE, CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS)`，
 *   仅在无缝切换时匹配片源帧率，避免显示设备黑屏闪烁；
 * - API 30：回落到 2 参 `Surface.setFrameRate(fps, FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)`；
 * - API < 30：安全无操作。
 *
 * 仅当 `fps in 20f..120f` 时生效，离开播放页调用 [reset] 复位为 `0f`。
 */
object FrameRateMatcher {

    fun apply(surface: Surface?, fps: Float) {
        if (surface == null || !surface.isValid) return
        if (!fps.isFinite() || fps !in 20f..120f) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                surface.setFrameRate(
                    fps,
                    Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                    Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS,
                )
            } else {
                surface.setFrameRate(
                    fps,
                    Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                )
            }
        }.onFailure { e ->
            Logs.w(TAG_AFR, "setFrameRate($fps) 失败: ${e.message}")
        }
    }

    fun reset(surface: Surface?) {
        if (surface == null || !surface.isValid) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                surface.setFrameRate(
                    0f,
                    Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                    Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS,
                )
            } else {
                surface.setFrameRate(
                    0f,
                    Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                )
            }
        }.onFailure { e ->
            Logs.w(TAG_AFR, "reset frame rate 失败: ${e.message}")
        }
    }
}
