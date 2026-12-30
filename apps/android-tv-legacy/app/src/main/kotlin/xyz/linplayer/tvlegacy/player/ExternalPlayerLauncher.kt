package xyz.linplayer.tvlegacy.player

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import xyz.linplayer.app.core.Logs
import xyz.linplayer.tvlegacy.BuildConfig
import xyz.linplayer.tvlegacy.R

/**
 * 外部播放器启动器（第三逃生舱）。
 *
 * 构造兼容 MX Player / Kodi / Nova Video Player / 系统内置播放器的 `Intent.ACTION_VIEW`，
 * 透传视频 MIME 类型、`title`、`headers`（`String[]`）与可选起播位置，
 * 并在从外部播放器返回后弹出对话框询问是否将该片标记为已看。
 */
class ExternalPlayerLauncher(
    fragment: Fragment,
    private val onMarkWatched: () -> Unit,
) {
    private companion object {
        const val TAG = "lp-ext-player"
    }

    private var pendingTitle: String = ""
    private var pendingCanMarkWatched: Boolean = false

    private val launcher: ActivityResultLauncher<Intent> =
        fragment.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            val ctx = fragment.context ?: return@registerForActivityResult
            if (pendingCanMarkWatched) {
                showMarkWatchedPrompt(ctx, pendingTitle)
            }
            pendingCanMarkWatched = false
        }

    fun launch(
        context: Context,
        url: String,
        title: String,
        headers: Map<String, String> = emptyMap(),
        positionSecs: Double = 0.0,
        canMarkWatched: Boolean = true,
    ): Boolean {
        if (url.isBlank()) return false
        pendingTitle = title
        pendingCanMarkWatched = canMarkWatched

        val effectiveHeaders = LinkedHashMap<String, String>().apply {
            put("User-Agent", "LinPlayer/${BuildConfig.VERSION_NAME}")
            putAll(headers)
        }
        val headerArray = ArrayList<String>(effectiveHeaders.size * 2).apply {
            effectiveHeaders.forEach { (k, v) ->
                add(k)
                add(v)
            }
        }.toTypedArray()

        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(url), "video/*")
            putExtra("title", title)
            putExtra("headers", headerArray)
            if (positionSecs > 0.0) {
                // MX Player / Nova 通用续播毫秒字段
                putExtra("position", (positionSecs * 1000.0).toInt())
                putExtra("return_result", true)
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        val chooser = Intent.createChooser(intent, "选择外部播放器")
        return runCatching {
            launcher.launch(chooser)
            true
        }.onFailure { err ->
            Logs.w(TAG, "拉起外部播放器失败: ${err.message}")
            pendingCanMarkWatched = false
        }.getOrDefault(false)
    }

    private fun showMarkWatchedPrompt(context: Context, title: String) {
        val label = title.ifBlank { "当前影片" }
        AlertDialog.Builder(context, R.style.TvDialogTheme)
            .setTitle("外部播放已结束")
            .setMessage("是否将「$label」标记为已看？")
            .setPositiveButton("标记已看") { d, _ ->
                d.dismiss()
                onMarkWatched()
            }
            .setNegativeButton("暂不标记") { d, _ ->
                d.dismiss()
            }
            .show()
    }
}
