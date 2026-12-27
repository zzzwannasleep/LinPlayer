package xyz.linplayer.app.ui.pages

import kotlinx.serialization.json.JsonObject
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str

/** 单个 ARNet 档位在设置页展示的状态（对应 Go `player.ArnetLevelState`）。 */
data class ArnetLevelItem(
    val id: String,
    val name: String,
    val subtitle: String,
    val category: String,
    val bytes: Long,
    val status: String, // "not_installed" | "downloading" | "compiling" | "ready" | "failed"
    val selected: Boolean,
    val error: String = "",
    val progressDone: Long = 0L,
    val progressTotal: Long = bytes,
    val progressMessage: String = "",
) {
    val isBusy: Boolean get() = status == "downloading" || status == "compiling"
    val isReady: Boolean get() = status == "ready"
    val isFailed: Boolean get() = status == "failed"

    val progressFraction: Float?
        get() = when (status) {
            "downloading" -> {
                val total = if (progressTotal > 0L) progressTotal else bytes
                if (total > 0L) (progressDone.toFloat() / total.toFloat()).coerceIn(0f, 1f) else null
            }
            "compiling" -> null
            else -> null
        }
}

/** `player.arnetState` 返回快照。 */
data class ArnetStateSnapshot(
    val gpu: String,
    val busy: Boolean,
    val activeLevel: String,
    val levels: List<ArnetLevelItem>,
) {
    val defaultLevels: List<ArnetLevelItem> get() = levels.filter { it.category != "advanced" }
    val advancedLevels: List<ArnetLevelItem> get() = levels.filter { it.category == "advanced" }
}

/** `player.arnetProgress` 事件载荷。 */
data class ArnetProgressUpdate(
    val level: String,
    val stage: String, // "downloading" | "compiling" | "ready" | "failed"
    val done: Long,
    val total: Long,
    val message: String,
)

fun parseArnetState(obj: JsonObject?): ArnetStateSnapshot? {
    if (obj == null) return null
    val levels = obj["levels"].arr().mapNotNull { el ->
        val o = el.obj() ?: return@mapNotNull null
        val id = o.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val bytes = (o.long("bytes") ?: 0L).coerceAtLeast(0L)
        ArnetLevelItem(
            id = id,
            name = o.str("name")?.takeIf { it.isNotBlank() } ?: id,
            subtitle = o.str("subtitle").orEmpty(),
            category = o.str("category")?.takeIf { it.isNotBlank() } ?: "default",
            bytes = bytes,
            status = o.str("status")?.takeIf { it.isNotBlank() } ?: "not_installed",
            selected = o.bool("selected"),
            error = o.str("error").orEmpty(),
            progressTotal = bytes,
        )
    }
    return ArnetStateSnapshot(
        gpu = obj.str("gpu").orEmpty(),
        busy = obj.bool("busy"),
        activeLevel = obj.str("active_level").orEmpty(),
        levels = levels,
    )
}

fun parseArnetProgress(obj: JsonObject?): ArnetProgressUpdate? {
    if (obj == null) return null
    val level = obj.str("level")?.takeIf { it.isNotBlank() } ?: return null
    val stage = obj.str("stage")?.takeIf { it.isNotBlank() } ?: return null
    return ArnetProgressUpdate(
        level = level,
        stage = stage,
        done = (obj.long("done") ?: 0L).coerceAtLeast(0L),
        total = (obj.long("total") ?: 0L).coerceAtLeast(0L),
        message = obj.str("message").orEmpty(),
    )
}

fun ArnetStateSnapshot.applyProgress(ev: ArnetProgressUpdate): ArnetStateSnapshot {
    val updated = levels.map { item ->
        if (item.id != ev.level) return@map item
        val nextStatus = when (ev.stage) {
            "downloading", "compiling", "ready", "failed" -> ev.stage
            else -> item.status
        }
        item.copy(
            status = nextStatus,
            error = if (ev.stage == "failed") ev.message.ifBlank { item.error } else "",
            progressDone = ev.done,
            progressTotal = if (ev.total > 0L) ev.total else item.bytes,
            progressMessage = ev.message,
        )
    }
    val nextBusy = updated.any { it.isBusy }
    return copy(busy = nextBusy, levels = updated)
}

fun formatArnetBytes(bytes: Long): String = when {
    bytes <= 0L -> ""
    bytes >= 1024L * 1024L -> "%.2f MB".format(bytes / (1024.0 * 1024.0))
    else -> "${((bytes + 512L) / 1024L).coerceAtLeast(1L)} KB"
}

fun arnetStatusLabel(item: ArnetLevelItem): String = when {
    item.status == "downloading" -> {
        val frac = item.progressFraction
        if (frac != null) "下载中 ${(frac * 100).toInt()}%" else "下载中"
    }
    item.status == "compiling" -> "编译中…"
    item.status == "ready" && item.selected -> "已设为默认"
    item.status == "ready" -> "已就绪"
    item.status == "failed" -> "失败"
    else -> "未下载"
}
