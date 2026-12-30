package xyz.linplayer.tvlegacy.player

import java.util.Locale

/**
 * 判断播放进度是否自然推进（用于区分续播首帧跳转与真实起播）。
 */
fun advancedNaturally(prev: Double, now: Double): Boolean = now - prev in 0.05..2.0

/** 将秒数格式化为 `MM:SS` 或 `H:MM:SS`。 */
fun formatTime(seconds: Double): String {
    val total = seconds.toLong().coerceAtLeast(0L)
    val h = total / 3600L
    val m = (total % 3600L) / 60L
    val s = total % 60L
    return if (h > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    } else {
        String.format(Locale.US, "%02d:%02d", m, s)
    }
}
