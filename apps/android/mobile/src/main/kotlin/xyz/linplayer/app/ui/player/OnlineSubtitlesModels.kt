package xyz.linplayer.app.ui.player

import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.data.AppState
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.data.strList
import xyz.linplayer.app.ui.pages.args
import java.io.File

internal data class OnlineSubSourceOption(
    val id: String,
    val label: String,
    val localOnly: Boolean = false,
)

internal data class OnlineSubLangFilter(
    val tag: String,
    val label: String,
)

internal val ONLINE_SUB_SOURCES = listOf(
    OnlineSubSourceOption("all", "聚合"),
    OnlineSubSourceOption("xunlei", "迅雷"),
    OnlineSubSourceOption("assrt", "伪射手"),
    OnlineSubSourceOption("opensubtitles", "OpenSubtitles"),
    OnlineSubSourceOption("subhd", "SubHD"),
    OnlineSubSourceOption("zimuku", "字幕库"),
    OnlineSubSourceOption("shooter", "射手哈希", localOnly = true),
)

internal val ONLINE_SUB_LANG_FILTERS = listOf(
    OnlineSubLangFilter("all", "全部"),
    OnlineSubLangFilter("bilingual", "双语"),
    OnlineSubLangFilter("zh-hans", "简中"),
    OnlineSubLangFilter("zh-hant", "繁中"),
    OnlineSubLangFilter("en", "英语"),
    OnlineSubLangFilter("ja", "日语"),
    OnlineSubLangFilter("ko", "韩语"),
    OnlineSubLangFilter("other", "其他"),
)

internal data class OnlineSubtitleHit(
    val id: String,
    val source: String,
    val title: String,
    val heading: String,
    val summary: String,
    val lang: String,
    val langLabel: String,
    val langTags: List<String>,
    val ext: String,
    val action: String,
    val durationMs: Long,
    val durationUnknown: Boolean,
    val exactMatch: Boolean,
    val downloads: Int,
    val group: String,
    val webUrl: String,
) {
    val displayHeading: String get() = heading.ifBlank { title.ifBlank { "未命名字幕" } }
}

data class OnlineSubtitleChallenge(
    val challengeId: String,
    val source: String,
    val kind: String,
    val title: String,
    val hint: String,
    val imageDataUri: String,
    val inputPlaceholder: String,
    val fallbackUrl: String,
    val canRefresh: Boolean,
)

internal data class OnlineSubtitleSourceStatus(
    val source: String,
    val name: String,
    val enabled: Boolean,
    val requiresVerify: Boolean,
    val verifyState: String,
    val verifiedAt: Long,
    val configured: Boolean,
    val activeMirror: String,
    val message: String,
)

internal data class OnlineSubtitleConfig(
    val enabledSources: List<String>,
    val assrtToken: String,
    val openSubtitlesApiKey: String,
    val openSubtitlesUser: String,
    val openSubtitlesPass: String,
    val zimukuMirror: String,
    val subhdMirror: String,
    val autoSuggestZh: Boolean,
    val usingDefaultAssrtToken: Boolean,
    val assrtTokenUrl: String,
    val openSubtitlesKeyUrl: String,
    val sourceStatuses: List<OnlineSubtitleSourceStatus>,
)

internal data class OnlineSubtitleDownloadResult(
    val status: String,
    val localPath: String,
    val ext: String,
    val title: String,
    val lang: String,
    val sha256: String,
    val challenge: OnlineSubtitleChallenge?,
    val archiveFiles: List<OnlineSubtitleHit>,
    val message: String,
)

data class OnlineSubtitleVerifyResult(
    val ok: Boolean,
    val retryReady: Boolean,
    val localPath: String,
    val ext: String,
    val title: String,
    val lang: String,
    val sha256: String,
    val challenge: OnlineSubtitleChallenge?,
    val message: String,
)

internal data class OnlineSubtitleContext(
    val query: String,
    val aliases: List<String>,
    val fileName: String,
    val localPath: String,
    val tmdbId: String,
    val imdbId: String,
    val isMovie: Boolean,
    val season: Int,
    val episode: Int,
    val durationMs: Long,
) {
    val hasLocalFile: Boolean get() = localPath.isNotBlank()

    fun initialQueryText(): String {
        val parts = buildList<String> {
            if (query.isNotBlank()) add(query.trim())
            aliases.forEach { a ->
                val t = a.trim()
                if (t.isNotBlank() && none { it.equals(t, ignoreCase = true) }) add(t)
            }
        }
        return parts.take(3).joinToString(" | ")
    }
}

data class LoadedOnlineSubtitle(
    val key: String,
    val trackId: String,
    val title: String,
    val lang: String,
    val localPath: String,
    val source: String,
    val isSecondary: Boolean,
    val isLibassExo: Boolean = false,
)

// ── JSON 解析 ─────────────────────────────────────────────────────────────────

internal fun parseSubtitleHit(o: JsonObject?): OnlineSubtitleHit? {
    if (o == null) return null
    val id = o.str("id").orEmpty()
    val title = o.str("title").orEmpty()
    val heading = o.str("heading").orEmpty()
    if (id.isBlank() && title.isBlank() && heading.isBlank()) return null
    return OnlineSubtitleHit(
        id = id,
        source = o.str("source").orEmpty(),
        title = title,
        heading = heading,
        summary = o.str("summary").orEmpty(),
        lang = o.str("lang").orEmpty(),
        langLabel = o.str("lang_label").orEmpty(),
        langTags = o.strList("lang_tags"),
        ext = o.str("ext").orEmpty(),
        action = o.str("action").orEmpty().ifBlank { "download" },
        durationMs = o.long("duration_ms") ?: 0L,
        durationUnknown = o.bool("duration_unknown"),
        exactMatch = o.bool("exact_match"),
        downloads = (o.long("downloads") ?: 0L).toInt(),
        group = o.str("group").orEmpty(),
        webUrl = o.str("web_url").orEmpty(),
    )
}

internal fun parseSubtitleChallenge(o: JsonObject?): OnlineSubtitleChallenge? {
    if (o == null) return null
    val id = o.str("challenge_id").orEmpty()
    if (id.isBlank()) return null
    return OnlineSubtitleChallenge(
        challengeId = id,
        source = o.str("source").orEmpty(),
        kind = o.str("kind").orEmpty(),
        title = o.str("title").orEmpty().ifBlank { "人机验证" },
        hint = o.str("hint").orEmpty(),
        imageDataUri = o.str("image_data_uri").orEmpty(),
        inputPlaceholder = o.str("input_placeholder").orEmpty().ifBlank { "请输入验证码" },
        fallbackUrl = o.str("fallback_url").orEmpty(),
        canRefresh = o.bool("can_refresh"),
    )
}

internal fun parseSubtitleSourceStatus(o: JsonObject?): OnlineSubtitleSourceStatus? {
    if (o == null) return null
    val src = o.str("source").orEmpty()
    if (src.isBlank()) return null
    return OnlineSubtitleSourceStatus(
        source = src,
        name = o.str("name").orEmpty().ifBlank { src },
        enabled = o.bool("enabled"),
        requiresVerify = o.bool("requires_verify"),
        verifyState = o.str("verify_state").orEmpty().ifBlank { "none" },
        verifiedAt = o.long("verified_at") ?: 0L,
        configured = o.bool("configured"),
        activeMirror = o.str("active_mirror").orEmpty(),
        message = o.str("message").orEmpty(),
    )
}

internal fun parseSubtitleConfig(o: JsonObject?): OnlineSubtitleConfig? {
    if (o == null) return null
    return OnlineSubtitleConfig(
        enabledSources = o.strList("enabled_sources"),
        assrtToken = o.str("assrt_token").orEmpty(),
        openSubtitlesApiKey = o.str("opensubtitles_api_key").orEmpty(),
        openSubtitlesUser = o.str("opensubtitles_user").orEmpty(),
        openSubtitlesPass = o.str("opensubtitles_pass").orEmpty(),
        zimukuMirror = o.str("zimuku_mirror").orEmpty(),
        subhdMirror = o.str("subhd_mirror").orEmpty(),
        autoSuggestZh = o.bool("auto_suggest_zh"),
        usingDefaultAssrtToken = o.bool("using_default_assrt_token"),
        assrtTokenUrl = o.str("assrt_token_url").orEmpty().ifBlank { "https://assrt.net/usercp.php" },
        openSubtitlesKeyUrl = o.str("opensubtitles_key_url").orEmpty()
            .ifBlank { "https://www.opensubtitles.com/en/consumers" },
        sourceStatuses = o["source_statuses"].arr().mapNotNull { parseSubtitleSourceStatus(it.obj()) },
    )
}

internal fun parseDownloadResult(o: JsonObject?): OnlineSubtitleDownloadResult {
    return OnlineSubtitleDownloadResult(
        status = o.str("status").orEmpty(),
        localPath = o.str("local_path").orEmpty(),
        ext = o.str("ext").orEmpty(),
        title = o.str("title").orEmpty(),
        lang = o.str("lang").orEmpty(),
        sha256 = o.str("sha256").orEmpty(),
        challenge = parseSubtitleChallenge(o?.get("challenge").obj()),
        archiveFiles = o?.get("archive_files").arr().mapNotNull { parseSubtitleHit(it.obj()) },
        message = o.str("message").orEmpty(),
    )
}

internal fun parseVerifyResult(o: JsonObject?): OnlineSubtitleVerifyResult {
    return OnlineSubtitleVerifyResult(
        ok = o.bool("ok"),
        retryReady = o.bool("retry_ready"),
        localPath = o.str("local_path").orEmpty(),
        ext = o.str("ext").orEmpty(),
        title = o.str("title").orEmpty(),
        lang = o.str("lang").orEmpty(),
        sha256 = o.str("sha256").orEmpty(),
        challenge = parseSubtitleChallenge(o?.get("challenge").obj()),
        message = o.str("message").orEmpty(),
    )
}

// ── 纯逻辑（JVM 单测覆盖） ──────────────────────────────────────────────────────

internal fun filterOnlineSubtitleHits(
    hits: List<OnlineSubtitleHit>,
    langTag: String,
): List<OnlineSubtitleHit> {
    if (langTag.isBlank() || langTag == "all") return hits
    return hits.filter { hit ->
        if (hit.langTags.isEmpty()) true
        else langTag in hit.langTags
    }
}

internal fun splitSubtitleQueryAndAliases(
    rawInput: String,
    fallbackAliases: List<String> = emptyList(),
): Pair<String, List<String>> {
    val segments = rawInput.split('|')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
    if (segments.isEmpty()) return "" to fallbackAliases
    val primary = segments.first()
    val extras = buildList<String> {
        segments.drop(1).forEach { s ->
            if (!s.equals(primary, ignoreCase = true) && none { it.equals(s, ignoreCase = true) }) {
                add(s)
            }
        }
        if (segments.size == 1) {
            fallbackAliases.forEach { a ->
                val t = a.trim()
                if (t.isNotEmpty() && !t.equals(primary, ignoreCase = true) && none { it.equals(t, ignoreCase = true) }) {
                    add(t)
                }
            }
        }
    }
    return primary to extras.take(3)
}

internal fun hasChineseSubtitleTrack(tracks: List<Pair<String?, String?>>): Boolean {
    val tokens = listOf("zh", "chi", "chs", "cht", "zho", "简", "繁", "双语", "中文", "国语", "中字", "sc", "tc")
    return tracks.any { (lang, title) ->
        val l = lang.orEmpty().lowercase()
        val t = title.orEmpty().lowercase()
        val merged = "$l $t"
        tokens.any { tok ->
            if (tok == "sc" || tok == "tc") {
                Regex("(^|[\\s._\\-/\\[(])$tok($|[\\s._\\-/\\])])").containsMatchIn(merged)
            } else {
                merged.contains(tok)
            }
        }
    }
}

internal fun extractDataUriBase64(dataUri: String): String? {
    val trimmed = dataUri.trim()
    if (trimmed.isEmpty()) return null
    val idx = trimmed.indexOf("base64,", ignoreCase = true)
    return if (idx >= 0) trimmed.substring(idx + 7).trim() else trimmed
}

internal fun decodeChallengeImageBytes(dataUri: String): ByteArray? {
    val b64 = extractDataUriBase64(dataUri) ?: return null
    if (b64.isEmpty()) return null
    return runCatching { Base64.decode(b64, Base64.DEFAULT) }
        .getOrNull()
        ?.takeIf { it.isNotEmpty() }
}

internal fun verifyStateLabel(state: String): String = when (state) {
    "verified" -> "已验证"
    "expired" -> "已过期"
    "unverified" -> "未验证"
    else -> "免验证"
}

internal fun buildOnlineSubtitleContext(
    itemDetail: JsonObject?,
    activeTitle: String,
    durationSecs: Double,
): OnlineSubtitleContext {
    val seriesName = itemDetail.str("series_name").orEmpty().trim()
    val itemName = itemDetail.str("name").orEmpty().trim()
    val originalTitle = itemDetail.str("original_title").orEmpty().trim()
    val rawPath = itemDetail.str("path").orEmpty().trim()
    val localPath = if (rawPath.startsWith("/") && File(rawPath).exists()) rawPath else ""
    val fileName = rawPath.substringAfterLast('/').substringAfterLast('\\')
    val season = (itemDetail.long("season_no") ?: itemDetail.long("parent_index_number") ?: 0L).toInt()
    val episode = (itemDetail.long("episode_no") ?: itemDetail.long("index_number") ?: 0L).toInt()
    val type = itemDetail.str("type").orEmpty().lowercase()
    val isMovie = when {
        season > 0 || episode > 0 || seriesName.isNotBlank() || type == "episode" || type == "series" -> false
        type == "movie" -> true
        else -> true
    }
    val query = when {
        !isMovie && seriesName.isNotBlank() -> seriesName
        itemName.isNotBlank() -> itemName
        else -> activeTitle.trim()
    }
    val aliases = buildList<String> {
        listOf(originalTitle, itemName, activeTitle.trim()).forEach { cand ->
            if (cand.isNotBlank() && !cand.equals(query, ignoreCase = true) && none { it.equals(cand, ignoreCase = true) }) {
                add(cand)
            }
        }
    }.take(3)
    val tmdbId = itemDetail.str("tmdb_id").orEmpty().ifBlank {
        itemDetail?.get("provider_ids").obj().str("Tmdb").orEmpty()
    }
    val imdbId = itemDetail.str("imdb_id").orEmpty().ifBlank {
        itemDetail?.get("provider_ids").obj().str("Imdb").orEmpty()
    }
    return OnlineSubtitleContext(
        query = query,
        aliases = aliases,
        fileName = fileName,
        localPath = localPath,
        tmdbId = tmdbId,
        imdbId = imdbId,
        isMovie = isMovie,
        season = season,
        episode = episode,
        durationMs = (durationSecs.coerceAtLeast(0.0) * 1000.0).toLong(),
    )
}

internal fun buildSubtitlesSearchArgs(
    source: String,
    query: String,
    aliases: List<String>,
    ctx: OnlineSubtitleContext,
    sessionId: String,
): JsonObject = JsonObject(buildMap {
    put("source", JsonPrimitive(source))
    put("query", JsonPrimitive(query))
    if (aliases.isNotEmpty()) put("aliases", JsonArray(aliases.map { JsonPrimitive(it) }))
    if (ctx.fileName.isNotBlank()) put("file_name", JsonPrimitive(ctx.fileName))
    if (ctx.localPath.isNotBlank()) put("local_path", JsonPrimitive(ctx.localPath))
    if (ctx.tmdbId.isNotBlank()) put("tmdb_id", JsonPrimitive(ctx.tmdbId))
    if (ctx.imdbId.isNotBlank()) put("imdb_id", JsonPrimitive(ctx.imdbId))
    put("is_movie", JsonPrimitive(ctx.isMovie))
    if (ctx.season > 0) put("season", JsonPrimitive(ctx.season))
    if (ctx.episode > 0) put("episode", JsonPrimitive(ctx.episode))
    if (ctx.durationMs > 0L) put("duration_ms", JsonPrimitive(ctx.durationMs))
    if (sessionId.isNotBlank()) put("session_id", JsonPrimitive(sessionId))
})

// ── 播放器字幕挂轨 / 移除 / 本地导入 ───────────────────────────────────────────

@OptIn(UnstableApi::class)
internal suspend fun attachSubtitleToPlayer(
    app: AppState,
    exo: ExoPlayer?,
    localPath: String,
    title: String,
    lang: String,
    source: String,
    asSecondary: Boolean,
): Result<LoadedOnlineSubtitle> = runCatching {
    val label = title.ifBlank { File(localPath).nameWithoutExtension.ifBlank { "在线字幕" } }
    if (exo == null) {
        val addRes = app.call(
            "player.addSubtitle",
            args("url" to localPath, "title" to label, "select" to !asSecondary),
        ).obj()
        val trackId = addRes.str("id").orEmpty()
        if (asSecondary && trackId.isNotBlank()) {
            app.call("player.setSecondarySub", args("id" to trackId))
        }
        LoadedOnlineSubtitle(
            key = "$localPath#${if (asSecondary) "sec" else "pri"}",
            trackId = trackId,
            title = label,
            lang = lang,
            localPath = localPath,
            source = source,
            isSecondary = asSecondary,
        )
    } else {
        val low = localPath.lowercase()
        if (low.endsWith(".ass") || low.endsWith(".ssa")) {
            val bytes = withContext(Dispatchers.IO) { File(localPath).readBytes() }
            if (Libass.available && Libass.activateFile(localPath, bytes, "/system/fonts")) {
                return@runCatching LoadedOnlineSubtitle(
                    key = "$localPath#libass",
                    trackId = "libass:$localPath",
                    title = label,
                    lang = lang,
                    localPath = localPath,
                    source = source,
                    isSecondary = false,
                    isLibassExo = true,
                )
            }
        }
        val mime = when {
            low.endsWith(".vtt") || low.endsWith(".webvtt") -> MimeTypes.TEXT_VTT
            low.endsWith(".ttml") || low.endsWith(".xml") -> MimeTypes.APPLICATION_TTML
            low.endsWith(".ass") || low.endsWith(".ssa") -> MimeTypes.TEXT_SSA
            else -> MimeTypes.APPLICATION_SUBRIP
        }
        val uri = Uri.fromFile(File(localPath))
        val curItem = exo.currentMediaItem ?: error("当前未加载媒体")
        val pos = exo.currentPosition
        val wasPlaying = exo.playWhenReady
        val existing = curItem.localConfiguration?.subtitleConfigurations.orEmpty()
            .filter { it.uri != uri }
        val newCfg = MediaItem.SubtitleConfiguration.Builder(uri)
            .setMimeType(mime)
            .setLanguage(lang.ifBlank { null })
            .setLabel(label)
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            .build()
        val nextItem = curItem.buildUpon()
            .setSubtitleConfigurations(existing + newCfg)
            .build()
        exo.setMediaItem(nextItem, pos)
        exo.prepare()
        exo.playWhenReady = wasPlaying
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .build()
        LoadedOnlineSubtitle(
            key = "$localPath#exo",
            trackId = uri.toString(),
            title = label,
            lang = lang,
            localPath = localPath,
            source = source,
            isSecondary = false,
        )
    }
}

@OptIn(UnstableApi::class)
internal suspend fun removeLoadedSubtitle(
    app: AppState,
    exo: ExoPlayer?,
    entry: LoadedOnlineSubtitle,
) {
    if (exo == null) {
        if (entry.isSecondary) {
            runCatching { app.call("player.setSecondarySub", args("id" to "")) }
        }
        if (entry.trackId.isNotBlank()) {
            runCatching {
                app.call(
                    "player.mpvCommand",
                    JsonObject(
                        mapOf(
                            "args" to JsonArray(
                                listOf(JsonPrimitive("sub-remove"), JsonPrimitive(entry.trackId)),
                            ),
                        ),
                    ),
                )
            }
        }
    } else if (entry.isLibassExo) {
        Libass.deactivate()
    } else {
        val uri = Uri.fromFile(File(entry.localPath))
        val curItem = exo.currentMediaItem
        if (curItem != null) {
            val pos = exo.currentPosition
            val wasPlaying = exo.playWhenReady
            val kept = curItem.localConfiguration?.subtitleConfigurations.orEmpty()
                .filter { it.uri != uri }
            val nextItem = curItem.buildUpon()
                .setSubtitleConfigurations(kept)
                .build()
            exo.setMediaItem(nextItem, pos)
            exo.prepare()
            exo.playWhenReady = wasPlaying
            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .build()
        }
    }
    withContext(Dispatchers.IO) {
        runCatching {
            val f = File(entry.localPath)
            if (f.exists() && entry.localPath.contains("subtitles")) f.delete()
        }
    }
}

internal suspend fun copyLocalSubtitleToCache(
    ctx: Context,
    uri: Uri,
    sessionId: String,
): Pair<String, String>? = withContext(Dispatchers.IO) {
    val bytes = runCatching {
        ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
    }.getOrNull() ?: return@withContext null
    if (bytes.isEmpty() || bytes.size > 5 * 1024 * 1024) return@withContext null
    val rawName = uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')
        ?.takeIf { it.isNotBlank() } ?: "local_sub.srt"
    val safeName = rawName.replace(Regex("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]"), "_")
    val finalName = if (safeName.contains('.')) safeName else "$safeName.srt"
    val dir = File(ctx.cacheDir, "subtitles/$sessionId").apply { mkdirs() }
    val out = File(dir, "local_${System.currentTimeMillis()}_$finalName")
    out.writeBytes(bytes)
    out.absolutePath to finalName.substringBeforeLast('.')
}
