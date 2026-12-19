package xyz.linplayer.app.ui.pages

import android.net.Uri
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import xyz.linplayer.app.data.AppState
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.dbl
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import java.util.Locale

data class CfLineItem(
    val server: String,
    val serverName: String,
    val lineName: String,
    val lineUrl: String,
    val displayName: String,
    val active: Boolean,
    val pinnedIp: String,
) {
    val enabled: Boolean get() = pinnedIp.isNotEmpty()
}

data class CfSpeedResult(
    val ip: String,
    val colo: String,
    val latencyMs: Long,
    val lossRate: Double,
    val downloadKbps: Double?,
) {
    val speedText: String
        get() {
            val kbps = downloadKbps ?: 0.0
            return if (kbps > 0.0) {
                val mbps = kbps / 1024.0
                if (mbps >= 1.0) String.format(Locale.US, "%.2f MB/s", mbps)
                else String.format(Locale.US, "%.0f KB/s", kbps)
            } else {
                "${latencyMs} ms"
            }
        }
}

val CF_IP_MODES: List<Pair<String, String>> = listOf(
    "自动" to "auto",
    "IPv4" to "v4",
    "IPv6" to "v6",
)

fun normalizeCfLineKey(raw: String): String =
    raw.trim().trimEnd('/').lowercase(Locale.US)

fun extractCfValidateHost(lineUrl: String): String {
    val trimmed = lineUrl.trim()
    if (trimmed.isEmpty()) return ""
    val host = runCatching { Uri.parse(trimmed).host }.getOrNull().orEmpty()
    if (host.isNotEmpty()) return host
    // 兼容未带 scheme 的裸域名
    val noScheme = trimmed.substringAfter("://", trimmed)
    val hostPort = noScheme.substringBefore('/')
    return if (hostPort.startsWith("[")) {
        hostPort.substringAfter('[').substringBefore(']')
    } else {
        hostPort.substringBefore(':')
    }
}

/**
 * 并行读取全部服务器线路与当前 CF 优选反代活跃表，拼装出按线路粒度的列表。
 * 与 PC 端 `refresh_network_settings` 逻辑保持一致。
 */
suspend fun loadCfLines(app: AppState): List<CfLineItem> = coroutineScope {
    val pfDeferred = async { runCatching { app.call("prefs.getPrefetchSettings") }.getOrNull().obj() }
    val statusDeferred = async { runCatching { app.call("prefs.cfProxyStatus") }.getOrNull().arr() }

    val pf = pfDeferred.await()
    val statusArr = statusDeferred.await()

    val pinnedMap = buildMap<String, String> {
        statusArr.mapNotNull { it.obj() }.forEach { item ->
            val lu = normalizeCfLineKey(item.str("line_url").orEmpty())
            val ip = item.str("ip").orEmpty()
            if (lu.isNotEmpty() && ip.isNotEmpty()) {
                put(lu, ip)
            }
        }
    }

    val lines = pf?.get("all_lines").arr().mapNotNull { el ->
        val o = el.obj() ?: return@mapNotNull null
        val lineUrl = o.str("line_url").orEmpty().trim()
        if (lineUrl.isEmpty()) return@mapNotNull null
        val server = o.str("server").orEmpty()
        val serverName = o.str("server_name").orEmpty()
        val lineName = o.str("line_name").orEmpty()
        val display = o.str("display_name").orEmpty().ifBlank {
            listOf(serverName, lineName).filter { it.isNotBlank() }.joinToString("：").ifBlank { lineUrl }
        }
        val active = o.bool("active")
        val pinned = pinnedMap[normalizeCfLineKey(lineUrl)].orEmpty()
        CfLineItem(
            server = server,
            serverName = serverName,
            lineName = lineName,
            lineUrl = lineUrl,
            displayName = display,
            active = active,
            pinnedIp = pinned,
        )
    }
    lines
}

fun parseCfSpeedResults(res: JsonElement?, limit: Int = 12): List<CfSpeedResult> {
    val arr: JsonArray = when (res) {
        is JsonObject -> res["results"] as? JsonArray ?: JsonArray(emptyList())
        is JsonArray -> res
        else -> JsonArray(emptyList())
    }
    return arr.mapNotNull { el ->
        val o = el.obj() ?: return@mapNotNull null
        val ip = o.str("ip").orEmpty().trim()
        if (ip.isEmpty()) return@mapNotNull null
        CfSpeedResult(
            ip = ip,
            colo = o.str("colo").orEmpty(),
            latencyMs = o.long("latency_ms") ?: 0L,
            lossRate = o.dbl("loss_rate") ?: 0.0,
            downloadKbps = o.dbl("download_kbps"),
        )
    }.take(limit)
}
