package xyz.linplayer.app.ui.pages

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.FileProvider
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import xyz.linplayer.app.core.CoreException
import xyz.linplayer.app.core.toJsonObject
import xyz.linplayer.app.data.AppState
import xyz.linplayer.app.data.Block
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.dbl
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.ui.components.Body
import xyz.linplayer.app.ui.components.BtnKind
import xyz.linplayer.app.ui.components.H2
import xyz.linplayer.app.ui.components.LpButton
import xyz.linplayer.app.ui.components.LpCell
import xyz.linplayer.app.ui.components.LpField
import xyz.linplayer.app.ui.components.OptRow
import xyz.linplayer.app.ui.theme.Sp
import java.io.File

fun args(vararg pairs: Pair<String, Any>): JsonObject =
    JsonObject(pairs.associate { (k, v) ->
        k to when (v) {
            is JsonElement -> v
            is Number -> JsonPrimitive(v)
            is Boolean -> JsonPrimitive(v)
            else -> JsonPrimitive(v.toString())
        }
    })

fun jsonArrayOf(items: List<String>) = JsonArray(items.map { JsonPrimitive(it) })

fun j(vararg pairs: Pair<String, Any?>): JsonObject = toJsonObject(mapOf(*pairs))

fun <T, Rn> Block<T>.map(f: (T) -> Rn): Block<Rn> = when (this) {
    is Block.Loading -> Block.Loading
    is Block.Fail -> this
    is Block.Ok -> Block.Ok(f(value))
}

fun JsonObject?.img(k: String): String? = this?.get(k).obj().str("url")

fun JsonObject?.yearText(): String =
    (this.dbl("year") ?: 0.0).toInt().takeIf { it > 0 }?.toString() ?: ""

data class SrcErr(val kind: String, val retryAfter: Int, val verifyUrl: String, val advice: String)

fun srcErr(e: Throwable): SrcErr {
    val ce = e as? CoreException
    val d = ce?.detail?.let { runCatching { Json.parseToJsonElement(it).obj() }.getOrNull() }
    return SrcErr(
        d.str("kind") ?: "",
        (d.long("retryAfter") ?: 0L).toInt(),
        d.str("verifyUrl") ?: "",
        ce?.message?.takeIf { it.isNotEmpty() } ?: e.message ?: "出错了",
    )
}

fun linesOf(d: JsonObject): List<JsonObject> =
    d["lines"].arr().mapNotNull { it.obj() } +
        d["seasons"].arr().flatMap { s -> s.obj()?.get("lines").arr().mapNotNull { it.obj() } }

fun episodesOf(d: JsonObject, lineId: String): List<JsonObject> =
    linesOf(d).firstOrNull { it.str("id") == lineId }?.get("episodes").arr().mapNotNull { it.obj() }

data class Stream(
    val index: Long, val type: String, val codec: String, val profile: String?,
    val title: String?, val display: String?, val lang: String?,
    val width: Long?, val height: Long?,
    val bitrate: Long?, val channels: Long?, val layout: String?, val fps: Double?,
    val range: String?, val isDefault: Boolean, val isExternal: Boolean,
) {
    val label: String
        get() = title ?: display ?: listOfNotNull(langCn(lang), codec.uppercase()).joinToString(" ")

    val langAndCodec: String
        get() = listOfNotNull(
            langCn(lang) ?: lang,
            codec.uppercase().takeIf { it.isNotBlank() },
        ).joinToString(" / ")
}

data class Version(
    val id: String, val name: String, val preferred: Boolean,
    val container: String? = null, val sizeBytes: Long? = null, val bitrate: Long? = null,
    val streams: List<Stream> = emptyList(),
) {
    fun of(kind: String) = streams.filter { it.type == kind }
    companion object {
        fun list(e: JsonElement?): List<Version> = e.arr().mapNotNull {
            val o = it.obj() ?: return@mapNotNull null
            Version(
                id = o.str("id") ?: return@mapNotNull null,
                name = o.str("name") ?: "版本",
                preferred = o.bool("preferred"),
                container = o.str("container"),
                sizeBytes = o.long("size_bytes"),
                bitrate = o.long("bitrate"),
                streams = o["streams"].arr().mapNotNull inner@{ se ->
                    val s = se.obj() ?: return@inner null
                    Stream(
                        index = s.long("index") ?: 0, type = s.str("type_") ?: "",
                        codec = s.str("codec") ?: "", profile = s.str("profile"),
                        title = s.str("title"), display = s.str("display_title"),
                        lang = s.str("language"),
                        width = s.long("width"), height = s.long("height"),
                        bitrate = s.long("bitrate"), channels = s.long("channels"),
                        layout = s.str("channel_layout"), fps = s.dbl("frame_rate"),
                        range = s.str("video_range_type") ?: s.str("video_range"),
                        isDefault = s.bool("is_default"), isExternal = s.bool("is_external"),
                    )
                },
            )
        }
    }
}

fun defaultVersion(vs: List<Version>): Version? = vs.firstOrNull { it.preferred }

fun langCn(code: String?): String? = when (code?.lowercase()) {
    null, "" -> null
    "chi", "zho", "zh", "cmn" -> "中文"
    "jpn", "ja" -> "日语"
    "eng", "en" -> "英语"
    "kor", "ko" -> "韩语"
    "fre", "fra", "fr" -> "法语"
    "ger", "deu", "de" -> "德语"
    "spa", "es" -> "西班牙语"
    "rus", "ru" -> "俄语"
    "ita", "it" -> "意大利语"
    "und" -> "未标注"
    else -> code
}

fun fmtSize(bytes: Long?): String? {
    val b = bytes ?: return null
    if (b <= 0) return null
    val g = b / 1024.0 / 1024.0 / 1024.0
    return if (g >= 1) "%.1f GB".format(g) else "%.0f MB".format(b / 1024.0 / 1024.0)
}

fun fmtRate(bps: Long?): String? {
    val v = bps ?: return null
    if (v <= 0) return null
    return "%.1f Mbps".format(v / 1_000_000.0)
}

fun fmtTime(secs: Double): String {
    val s = secs.toLong()
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60)
    else "%d:%02d".format(s / 60, s % 60)
}

fun fmtDur(secs: Double): String {
    val m = (secs / 60).toLong()
    return if (m >= 60) "${m / 60} 小时 ${m % 60} 分" else "$m 分钟"
}

fun withScheme(raw: String): String {
    val t = raw.trim()
    if (t.isEmpty()) return t
    return if (t.startsWith("http://", true) || t.startsWith("https://", true)) t else "http://$t"
}

fun folderName(path: String): String =
    path.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')
        .ifBlank { path.ifBlank { "本机文件夹" } }

val iconCache = HashMap<String, ImageBitmap?>()

@Composable
fun rememberServerIcon(serverId: String): ImageBitmap? {
    val app = LocalApp.current
    var img by remember(serverId) { mutableStateOf(iconCache[serverId]) }
    LaunchedEffect(serverId) {
        if (iconCache.containsKey(serverId)) return@LaunchedEffect
        val uri = runCatching { app.call("account.icon", args("server_id" to serverId)) }
            .getOrNull().obj().str("data_uri")
        val bmp = uri?.substringAfter("base64,", "")?.takeIf { it.isNotEmpty() }?.let { b64 ->
            runCatching {
                val bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
            }.getOrNull()
        }
        iconCache[serverId] = bmp
        img = bmp
    }
    return img
}

suspend fun calendarUnlocked(app: AppState): Boolean =
    !runCatching { app.call("prefs.getPrefs") }.getOrNull().obj().str("calendar_unlock_order").isNullOrEmpty()

suspend fun runUpdate(app: AppState, ctx: Context, onProgress: (JsonObject?) -> Unit) {
    if (runCatching { app.call("system.downloadUpdate") }.onFailure { app.report(it) }.isFailure) return
    while (true) {
        delay(400)
        val p = runCatching { app.call("system.updateProgress") }.getOrNull().obj() ?: continue
        onProgress(p)
        when (p.str("phase")) {
            "downloading" -> continue
            "failed" -> { onProgress(null); app.toast(p.str("error") ?: "下载失败", ToastKind.Error); return }
            "ready" -> Unit
            else -> { onProgress(null); return }
        }
        break
    }
    val f = runCatching { app.call("system.installUpdate") }.getOrNull().obj().str("file")
    onProgress(null)
    if (f == null) app.toast("安装包没准备好", ToastKind.Error)
    else openInstaller(ctx, f) { app.toast(it, ToastKind.Info) }
}

fun openInstaller(ctx: Context, path: String, say: (String) -> Unit) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !ctx.packageManager.canRequestPackageInstalls()) {
        say("请先允许本应用安装未知应用,然后再点一次更新")
        runCatching {
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + ctx.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        return
    }
    val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", File(path))
    runCatching {
        ctx.startActivity(Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    }.onFailure { say("装不起来:" + it.message) }
}

suspend fun autoCheckUpdate(app: AppState): JsonObject? {
    delay(6000)
    val s = runCatching { app.call("prefs.getUpdateSettings") }.getOrNull().obj()
    if (!s.bool("auto_check")) return null
    val r = runCatching { app.call("system.checkUpdate") }.getOrNull().obj()
    return if (r.bool("has_update")) r?.get("update").obj() else null
}

@Composable
fun SettingRow(app: AppState, id: String, s: JsonObject, cur: JsonElement?) {
    val scope = rememberCoroutineScope()
    val key = s.str("key") ?: return
    val title = s.str("title")?.takeIf { it.isNotEmpty() } ?: key
    fun save(v: Any?) = scope.launch {
        runCatching { app.call("plugin.setSetting", j("id" to id, "key" to key, "value" to v)) }.onFailure { app.report(it) }
    }
    when (s.str("type")) {
        "toggle" -> LpCell(title, sub = s.str("description"), switch = (cur as? JsonPrimitive)?.booleanOrNull == true, onSwitch = { save(it) })
        "select" -> {
            val opts = s["options"].arr().mapNotNull { it.obj() }
            Column(Modifier.padding(horizontal = Sp.x16)) {
                Body(title)
                opts.forEach { o ->
                    val v = o.str("value") ?: ""
                    var picked by remember { mutableStateOf((cur as? JsonPrimitive)?.content == v) }
                    OptRow(o.str("label") ?: v, { save(v); picked = true }, selected = picked)
                }
            }
        }
        "button" -> LpCell(title, sub = s.str("description"), onClick = {
            scope.launch {
                runCatching { app.call("source.runCommand", args("plugin_id" to id, "command" to (s.str("action") ?: ""))) }
                    .onSuccess { app.toast("完成") }.onFailure { app.report(it) }
            }
        })
        "group" -> H2(title, Modifier.padding(Sp.x16))
        "text", "password", "number", "slider" -> {
            var v by remember { mutableStateOf((cur as? JsonPrimitive)?.content ?: "") }
            Column(Modifier.padding(horizontal = Sp.x16, vertical = Sp.x6)) {
                LpField(v, { v = it }, s.str("description") ?: "", label = title, password = s.str("type") == "password",
                    lines = if (s.bool("multiline")) 4 else 1)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    LpButton("保存", { save(if (s.str("type") in listOf("number", "slider")) v.toDoubleOrNull() ?: 0.0 else v) }, kind = BtnKind.Secondary)
                }
            }
        }
        else -> Unit
    }
}
