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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import xyz.linplayer.app.MainActivity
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

private fun collapsePathSlashes(path: String): String {
    if (!path.contains("//")) return path
    val out = StringBuilder(path.length)
    var i = 0
    while (i < path.length) {
        if (path[i] != '/') {
            out.append(path[i])
            i++
            continue
        }
        var j = i
        while (j < path.length && path[j] == '/') j++
        val keepDouble = (j - i >= 2) && run {
            val cur = out.toString().lowercase()
            listOf("https:", "http:").any { pref ->
                cur.endsWith(pref) && (cur.length == pref.length || cur[cur.length - pref.length - 1] == '/')
            }
        }
        out.append(if (keepDouble) "//" else "/")
        i = j
    }
    return out.toString()
}

fun withScheme(raw: String): String {
    val t = raw.trim()
    if (t.isEmpty()) return ""
    val withProto = when {
        t.startsWith("http://", true) || t.startsWith("https://", true) -> t
        else -> {
            val authority = t.substringBefore('/').substringBefore('?').substringBefore('#')
            val port = if (authority.startsWith("[")) {
                authority.substringAfter("]:", missingDelimiterValue = "")
            } else if (authority.contains(':')) {
                authority.substringAfterLast(':')
            } else {
                ""
            }
            if (port == "443" || port == "8443") "https://$t" else "http://$t"
        }
    }
    if (withProto.equals("http://", true) || withProto.equals("https://", true)) return ""
    val schemeEnd = withProto.indexOf("://") + 3
    val scheme = withProto.substring(0, schemeEnd)
    val rest = withProto.substring(schemeEnd).trimEnd('/')
    return if (rest.isEmpty()) "" else scheme + rest
}

private fun stripWebSuffix(path: String): String {
    val clean = path.trimEnd('/')
    return when {
        clean.endsWith("/web/index.html", ignoreCase = true) ->
            clean.dropLast("/web/index.html".length).trimEnd('/')
        clean.endsWith("/web", ignoreCase = true) ->
            clean.dropLast("/web".length).trimEnd('/')
        else -> clean
    }
}

fun normalizeServerPath(rawPath: String): String {
    var p = rawPath.trim()
        .substringBefore('?')
        .substringBefore('#')
    if (p.isEmpty()) return ""
    p = collapsePathSlashes(p)
    if (!p.startsWith("/")) p = "/$p"
    p = stripWebSuffix(p)
    return if (p == "/") "" else p
}

fun composeServerUrl(rawServer: String, rawPath: String = ""): String {
    val baseWithScheme = withScheme(rawServer)
    if (baseWithScheme.isEmpty()) return ""
    val schemeEnd = baseWithScheme.indexOf("://") + 3
    val scheme = baseWithScheme.substring(0, schemeEnd)
    val afterScheme = baseWithScheme.substring(schemeEnd)
        .substringBefore('?')
        .substringBefore('#')
    val slashIdx = afterScheme.indexOf('/')
    val authority = (if (slashIdx >= 0) afterScheme.substring(0, slashIdx) else afterScheme).trim()
    if (authority.isEmpty()) return ""
    val rawBasePath = if (slashIdx >= 0) afterScheme.substring(slashIdx) else ""
    val basePath = stripWebSuffix(collapsePathSlashes(rawBasePath))
    val normPath = normalizeServerPath(rawPath)
    val finalPath = when {
        normPath.isEmpty() -> basePath
        basePath.equals(normPath, ignoreCase = true) -> basePath
        basePath.endsWith(normPath, ignoreCase = true) -> basePath
        else -> basePath + normPath
    }.trimEnd('/')
    return scheme + authority + finalPath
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

/**
 * 进程内最近一次更新检查结果缓存（由 autoCheckUpdate 或手动检查写入）。
 * 设置主页与关于页直接展示它，不再无视 auto_check 强行联网检查。
 */
data class CachedUpdateCheck(
    val result: JsonObject? = null,
    val error: String? = null,
    val checked: Boolean = false,
) {
    val hasUpdate: Boolean get() = result.bool("has_update")
    val ignored: Boolean get() = result.bool("ignored")
    val update: JsonObject? get() = if (hasUpdate) result?.get("update").obj() else null
    val visibleUpdate: JsonObject? get() = if (hasUpdate && !ignored) result?.get("update").obj() else null
}

object UpdateCheckCache {
    private val _state = MutableStateFlow(CachedUpdateCheck())
    val state: StateFlow<CachedUpdateCheck> = _state.asStateFlow()

    val current: CachedUpdateCheck get() = _state.value

    fun recordSuccess(result: JsonObject?) {
        _state.value = CachedUpdateCheck(result = result, error = null, checked = true)
    }

    fun recordFailure(message: String) {
        _state.value = _state.value.copy(error = message, checked = true)
    }

    fun markIgnored(tag: String) {
        val cur = _state.value
        val res = cur.result ?: return
        val upd = res["update"].obj() ?: return
        if (upd.str("tag") == tag) {
            _state.value = cur.copy(result = JsonObject(res + ("ignored" to JsonPrimitive(true))))
        }
    }

    fun clearIgnored(tag: String) {
        val cur = _state.value
        val res = cur.result ?: return
        val upd = res["update"].obj() ?: return
        if (tag.isEmpty() || upd.str("tag") == tag) {
            _state.value = cur.copy(result = JsonObject(res + ("ignored" to JsonPrimitive(false))))
        }
    }

    fun reset() {
        _state.value = CachedUpdateCheck()
    }
}

/**
 * 挂起的待装 APK 上下文：当缺少 REQUEST_INSTALL_PACKAGES 权限跳往系统授权页时记录，
 * 授权返回后自动续装（兼容 ActivityResultLauncher 与 ON_RESUME 两条回调）。
 */
object PendingInstallState {
    private val _path = MutableStateFlow<String?>(null)
    val path: StateFlow<String?> = _path.asStateFlow()

    @Volatile private var pendingCallback: ((String) -> Unit)? = null
    @Volatile private var awaitingPermission: Boolean = false

    fun set(apkPath: String, onMessage: ((String) -> Unit)? = null) {
        _path.value = apkPath
        pendingCallback = onMessage
        awaitingPermission = true
    }

    fun peek(): String? = _path.value

    fun isAwaitingPermission(): Boolean = awaitingPermission && !_path.value.isNullOrBlank()

    fun markPermissionFlowFailed() {
        awaitingPermission = false
    }

    fun clear() {
        _path.value = null
        pendingCallback = null
        awaitingPermission = false
    }

    fun resumeIfPermitted(ctx: Context, say: ((String) -> Unit)? = null): Boolean {
        if (!isAwaitingPermission()) return false
        val apkPath = _path.value ?: return false
        val cb = pendingCallback ?: say ?: {}
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !ctx.packageManager.canRequestPackageInstalls()) {
            awaitingPermission = false
            cb("仍未允许安装未知应用，请在系统设置中授权后点击「重新安装」")
            return false
        }
        awaitingPermission = false
        val launched = launchApkInstaller(ctx, apkPath, cb)
        if (launched) clear()
        return launched
    }
}

/** 解析 Core 返回的 UpdateProgress，统一识别全阶段文案与百分比。 */
data class UpdateProgressDisplay(
    val phase: String,
    val label: String,
    val detail: String,
    val percent: Int, // 0..100，-1 表示总量未知（indeterminate）
    val downloaded: Long,
    val total: Long,
    val error: String?,
    val errorCode: String?,
    val isActive: Boolean,
)

fun parseUpdateProgress(prog: JsonObject?): UpdateProgressDisplay {
    val phase = prog.str("phase")?.ifBlank { "idle" } ?: "downloading"
    val downloaded = prog.long("downloaded") ?: 0L
    val total = prog.long("total") ?: 0L
    val rawPercent = prog.long("percent")?.toInt()
    val percent = when {
        rawPercent != null && rawPercent in 0..100 -> rawPercent
        rawPercent == -1 -> -1
        total > 0 -> ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
        else -> -1
    }
    val error = prog.str("error")?.takeIf { it.isNotBlank() }
    val errorCode = prog.str("error_code")?.takeIf { it.isNotBlank() }
    val sizeText = when {
        total > 0 -> "%.1f MB / %.1f MB".format(downloaded / 1048576.0, total / 1048576.0)
        downloaded > 0 -> "%.1f MB".format(downloaded / 1048576.0)
        else -> ""
    }
    val (label, detail, active) = when (phase) {
        "downloading" -> Triple(
            "正在下载更新…",
            if (percent >= 0 && sizeText.isNotEmpty()) "$sizeText（$percent%）"
            else sizeText.ifEmpty { "正在连接下载服务器…" },
            true,
        )
        "verifying" -> Triple(
            "正在校验安装包完整性…",
            if (sizeText.isNotEmpty()) "$sizeText · 校验 SHA-256" else "校验 SHA-256",
            true,
        )
        "staging" -> Triple(
            "正在准备安装包…",
            "即将拉起系统安装器",
            true,
        )
        "ready" -> Triple(
            "下载完成，准备安装…",
            sizeText,
            false,
        )
        "failed" -> Triple(
            "更新失败",
            error ?: "下载失败",
            false,
        )
        "idle" -> Triple(
            "已取消",
            "",
            false,
        )
        else -> Triple(
            "正在处理…",
            sizeText,
            true,
        )
    }
    return UpdateProgressDisplay(
        phase = phase,
        label = label,
        detail = detail,
        percent = percent,
        downloaded = downloaded,
        total = total,
        error = error,
        errorCode = errorCode,
        isActive = active,
    )
}

fun formatUpdateError(e: Throwable, fallback: String = "操作失败"): String {
    val ce = e as? CoreException
    return ce?.message?.takeIf { it.isNotBlank() }
        ?: ce?.advice?.takeIf { it.isNotBlank() }
        ?: e.message?.takeIf { it.isNotBlank() }
        ?: fallback
}

suspend fun checkUpdateNow(
    app: AppState,
    force: Boolean = false,
    variant: String? = null,
): Result<JsonObject> {
    val params = args(
        *(buildList<Pair<String, Any>> {
            add("force" to force)
            if (!variant.isNullOrBlank()) add("variant" to variant)
        }).toTypedArray()
    )
    return runCatching {
        app.call("system.checkUpdate", params).obj()
            ?: error("检查更新返回了空结果")
    }.onSuccess { res ->
        UpdateCheckCache.recordSuccess(res)
    }.onFailure { err ->
        UpdateCheckCache.recordFailure(formatUpdateError(err, "检查更新失败"))
    }
}

suspend fun cancelUpdate(app: AppState, discard: Boolean = false): Result<JsonElement> =
    runCatching {
        val params = if (discard) args("discard" to true) else null
        app.call("system.cancelUpdate", params)
    }

suspend fun ignoreUpdateVersion(app: AppState, tag: String): Result<Unit> =
    runCatching {
        app.call("prefs.setUpdateSettings", args("ignored_version" to tag))
        if (tag.isNotBlank()) UpdateCheckCache.markIgnored(tag)
        else UpdateCheckCache.clearIgnored("")
    }

fun openReleasePage(ctx: Context, url: String?, say: (String) -> Unit): Boolean {
    val target = url?.trim().orEmpty()
    if (target.isEmpty()) {
        say("当前版本未提供发布页地址")
        return false
    }
    return runCatching {
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(target))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }.onFailure { e ->
        say("无法打开浏览器：" + (e.message ?: target))
    }.isSuccess
}

suspend fun runUpdate(app: AppState, ctx: Context, onProgress: (JsonObject?) -> Unit) {
    runUpdateWithTag(app, ctx, tag = null, variant = null, onProgress = onProgress)
}

/**
 * 发起更新下载、校验与安装；保留 runUpdate 原签名向后兼容。
 * 返回 true 表示已成功拉起安装器或进入等待安装权限续装状态。
 */
suspend fun runUpdateWithTag(
    app: AppState,
    ctx: Context,
    tag: String? = null,
    variant: String? = null,
    onProgress: (JsonObject?) -> Unit,
): Boolean {
    val startArgs = buildList<Pair<String, Any>> {
        if (!tag.isNullOrBlank()) add("tag" to tag)
        if (!variant.isNullOrBlank()) add("variant" to variant)
    }.let { if (it.isEmpty()) null else args(*it.toTypedArray()) }

    val startErr = runCatching { app.call("system.downloadUpdate", startArgs) }.exceptionOrNull()
    if (startErr != null) {
        onProgress(null)
        app.toast(formatUpdateError(startErr, "发起下载失败"), ToastKind.Error)
        return false
    }
    while (true) {
        delay(400)
        val p = runCatching { app.call("system.updateProgress") }.getOrNull().obj() ?: continue
        onProgress(p)
        when (p.str("phase")) {
            "downloading", "verifying", "staging" -> continue
            "failed" -> {
                val msg = p.str("error")?.takeIf { it.isNotBlank() } ?: "下载失败"
                onProgress(null)
                app.toast(msg, ToastKind.Error)
                return false
            }
            "ready" -> break
            "idle" -> {
                onProgress(null)
                return false
            }
            else -> {
                onProgress(null)
                return false
            }
        }
    }
    val installRes = runCatching { app.call("system.installUpdate") }
    val installErr = installRes.exceptionOrNull()
    if (installErr != null) {
        onProgress(null)
        app.toast(formatUpdateError(installErr, "准备安装失败"), ToastKind.Error)
        return false
    }
    val f = installRes.getOrNull().obj().str("file")
    onProgress(null)
    if (f.isNullOrBlank()) {
        app.toast("安装包准备失败：未返回文件路径", ToastKind.Error)
        return false
    }
    return installApkOrRequestPermission(
        ctx = ctx,
        path = f,
        say = { app.toast(it, ToastKind.Info) },
        onError = { app.toast(it, ToastKind.Error) },
    )
}

fun openInstaller(ctx: Context, path: String, say: (String) -> Unit) {
    installApkOrRequestPermission(ctx, path, say, say)
}

fun installApkOrRequestPermission(
    ctx: Context,
    path: String,
    say: (String) -> Unit,
    onError: (String) -> Unit = say,
): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !ctx.packageManager.canRequestPackageInstalls()) {
        PendingInstallState.set(path, say)
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:" + ctx.packageName),
        )
        val launched = runCatching {
            if (ctx is MainActivity) {
                ctx.launchUnknownSourcesSettings(intent)
            } else {
                ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
        if (launched.isSuccess) {
            say("请先允许本应用安装未知应用，授权返回后将自动继续安装")
            return true
        }
        PendingInstallState.markPermissionFlowFailed()
        onError("当前系统未提供「安装未知应用」授权页，请前往系统设置手动允许安装未知应用后重试")
        return false
    }
    val ok = launchApkInstaller(ctx, path, onError)
    if (ok) PendingInstallState.clear()
    return ok
}

fun launchApkInstaller(ctx: Context, path: String, say: (String) -> Unit): Boolean {
    val file = File(path)
    if (!file.isFile) {
        say("安装包文件不存在：$path")
        return false
    }
    val uri = runCatching {
        FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", file)
    }.getOrElse { e ->
        say("生成安装包地址失败：" + (e.message ?: e::class.simpleName ?: "未知错误"))
        return false
    }
    return runCatching {
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }.onFailure { e ->
        say("无法拉起系统安装器：" + (e.message ?: e::class.simpleName ?: "未知错误"))
    }.isSuccess
}

suspend fun autoCheckUpdate(app: AppState): JsonObject? {
    delay(6000)
    val s = runCatching { app.call("prefs.getUpdateSettings") }.getOrNull().obj()
    if (!s.bool("auto_check")) return null
    val r = checkUpdateNow(app, force = false).getOrNull() ?: return null
    if (!r.bool("has_update") || r.bool("ignored")) return null
    return r["update"].obj()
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
