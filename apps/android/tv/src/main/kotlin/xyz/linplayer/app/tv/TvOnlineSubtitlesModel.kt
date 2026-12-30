package xyz.linplayer.app.tv

import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.core.toJsonObject
import xyz.linplayer.app.data.AppState
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.data.strList
import xyz.linplayer.app.ui.pages.args
import xyz.linplayer.app.ui.pages.jsonArrayOf
import xyz.linplayer.core.LinPlayerCommands
import xyz.linplayer.core.subtitlesBeginVerify
import xyz.linplayer.core.subtitlesCleanup
import xyz.linplayer.core.subtitlesDownload
import xyz.linplayer.core.subtitlesExpand
import xyz.linplayer.core.subtitlesGetConfig
import xyz.linplayer.core.subtitlesSearch
import xyz.linplayer.core.subtitlesSetConfig
import xyz.linplayer.core.subtitlesSuggestZh
import xyz.linplayer.core.subtitlesVerifyChallenge
import java.io.File

internal data class OnlineSubSourceOption(
    val id: String,
    val label: String,
    val localOnly: Boolean = false,
)

internal val TvOnlineSubSources = listOf(
    OnlineSubSourceOption("all", "聚合"),
    OnlineSubSourceOption("xunlei", "迅雷"),
    OnlineSubSourceOption("assrt", "伪射手"),
    OnlineSubSourceOption("opensubtitles", "OpenSubtitles"),
    OnlineSubSourceOption("subhd", "SubHD"),
    OnlineSubSourceOption("zimuku", "字幕库"),
    OnlineSubSourceOption("shooter", "射手哈希", localOnly = true),
)

internal val TvOnlineSubLangFilters = listOf(
    "all" to "全部",
    "bilingual" to "双语",
    "zh-hans" to "简中",
    "zh-hant" to "繁中",
    "en" to "英语",
    "ja" to "日语",
    "ko" to "韩语",
    "other" to "其他",
)

internal data class SubtitleHitUi(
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
    val displayTitle: String get() = heading.ifBlank { title }.ifBlank { id }
}

internal data class SubtitleChallengeUi(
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

internal data class OnlineSubSearchUi(
    val hits: List<SubtitleHitUi>,
    val challenge: SubtitleChallengeUi?,
    val message: String,
)

internal data class OnlineSubDownloadUi(
    val status: String,
    val localPath: String,
    val ext: String,
    val title: String,
    val lang: String,
    val sha256: String,
    val challenge: SubtitleChallengeUi?,
    val archiveFiles: List<SubtitleHitUi>,
    val message: String,
)

internal data class OnlineSubSourceStatusUi(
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

internal data class OnlineSubBeginVerifyUi(
    val verified: Boolean,
    val challenge: SubtitleChallengeUi?,
    val status: OnlineSubSourceStatusUi?,
    val message: String,
)

internal data class OnlineSubVerifyUi(
    val ok: Boolean,
    val retryReady: Boolean,
    val localPath: String,
    val ext: String,
    val title: String,
    val lang: String,
    val sha256: String,
    val challenge: SubtitleChallengeUi?,
    val message: String,
)

internal data class OnlineSubConfigUi(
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
    val sourceStatuses: List<OnlineSubSourceStatusUi>,
)

internal data class OnlineSubSuggestUi(
    val found: Boolean,
    val hit: SubtitleHitUi?,
)

internal data class LoadedOnlineSub(
    val trackId: String,
    val localPath: String,
    val title: String,
    val secondary: Boolean,
)

internal data class OnlineSubMediaContext(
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
    val sessionId: String,
) {
    val isLocal: Boolean get() = localPath.isNotBlank()
}

private class AppStateCommandsAdapter(private val app: AppState) : LinPlayerCommands {
    override suspend fun call(command: String, args: Map<String, Any?>?): JsonElement =
        app.call(command, args?.let(::toJsonObject))
}

internal fun AppState.subtitlesApi(): LinPlayerCommands = AppStateCommandsAdapter(this)

internal fun verifyStateLabel(state: String): String = when (state) {
    "verified" -> "已验证"
    "expired" -> "已过期"
    "unverified" -> "未验证"
    else -> "免验证"
}

internal fun sourceDisplayName(source: String): String = when (source) {
    "all" -> "聚合"
    "xunlei" -> "迅雷"
    "assrt" -> "伪射手"
    "opensubtitles" -> "OpenSubtitles"
    "subhd" -> "SubHD"
    "zimuku" -> "字幕库"
    "shooter" -> "射手哈希"
    else -> source
}

internal fun parseSubtitleHit(o: JsonObject?): SubtitleHitUi? {
    if (o == null) return null
    val id = o.str("id").orEmpty()
    if (id.isBlank()) return null
    return SubtitleHitUi(
        id = id,
        source = o.str("source").orEmpty(),
        title = o.str("title").orEmpty(),
        heading = o.str("heading").orEmpty(),
        summary = o.str("summary").orEmpty(),
        lang = o.str("lang").orEmpty(),
        langLabel = o.str("lang_label").orEmpty(),
        langTags = o.strList("lang_tags").ifEmpty { listOf("all") },
        ext = o.str("ext").orEmpty(),
        action = o.str("action")?.ifBlank { "download" } ?: "download",
        durationMs = o.long("duration_ms") ?: 0L,
        durationUnknown = o.bool("duration_unknown"),
        exactMatch = o.bool("exact_match"),
        downloads = (o.long("downloads") ?: 0L).toInt(),
        group = o.str("group").orEmpty(),
        webUrl = o.str("web_url").orEmpty(),
    )
}

internal fun parseSubtitleChallenge(o: JsonObject?): SubtitleChallengeUi? {
    if (o == null) return null
    val id = o.str("challenge_id").orEmpty()
    if (id.isBlank()) return null
    return SubtitleChallengeUi(
        challengeId = id,
        source = o.str("source").orEmpty(),
        kind = o.str("kind").orEmpty(),
        title = o.str("title")?.ifBlank { "人机验证" } ?: "人机验证",
        hint = o.str("hint").orEmpty(),
        imageDataUri = o.str("image_data_uri").orEmpty(),
        inputPlaceholder = o.str("input_placeholder")?.ifBlank { "请输入验证码" } ?: "请输入验证码",
        fallbackUrl = o.str("fallback_url").orEmpty(),
        canRefresh = o.bool("can_refresh"),
    )
}

internal fun parseSourceStatus(o: JsonObject?): OnlineSubSourceStatusUi? {
    if (o == null) return null
    val source = o.str("source").orEmpty()
    if (source.isBlank()) return null
    return OnlineSubSourceStatusUi(
        source = source,
        name = o.str("name")?.ifBlank { sourceDisplayName(source) } ?: sourceDisplayName(source),
        enabled = o.bool("enabled"),
        requiresVerify = o.bool("requires_verify"),
        verifyState = o.str("verify_state").orEmpty(),
        verifiedAt = o.long("verified_at") ?: 0L,
        configured = o.bool("configured"),
        activeMirror = o.str("active_mirror").orEmpty(),
        message = o.str("message").orEmpty(),
    )
}

internal fun parseOnlineSubSearch(el: JsonElement?): OnlineSubSearchUi {
    val o = el.obj()
    return OnlineSubSearchUi(
        hits = o?.get("hits").arr().mapNotNull { parseSubtitleHit(it.obj()) },
        challenge = parseSubtitleChallenge(o?.get("challenge").obj()),
        message = o.str("message").orEmpty(),
    )
}

internal fun parseOnlineSubDownload(el: JsonElement?): OnlineSubDownloadUi {
    val o = el.obj()
    return OnlineSubDownloadUi(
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

internal fun parseOnlineSubBeginVerify(el: JsonElement?): OnlineSubBeginVerifyUi {
    val o = el.obj()
    return OnlineSubBeginVerifyUi(
        verified = o.bool("verified"),
        challenge = parseSubtitleChallenge(o?.get("challenge").obj()),
        status = parseSourceStatus(o?.get("status").obj()),
        message = o.str("message").orEmpty(),
    )
}

internal fun parseOnlineSubVerify(el: JsonElement?): OnlineSubVerifyUi {
    val o = el.obj()
    return OnlineSubVerifyUi(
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

internal fun parseOnlineSubConfig(el: JsonElement?): OnlineSubConfigUi {
    val o = el.obj()
    return OnlineSubConfigUi(
        enabledSources = o.strList("enabled_sources"),
        assrtToken = o.str("assrt_token").orEmpty(),
        openSubtitlesApiKey = o.str("opensubtitles_api_key").orEmpty(),
        openSubtitlesUser = o.str("opensubtitles_user").orEmpty(),
        openSubtitlesPass = o.str("opensubtitles_pass").orEmpty(),
        zimukuMirror = o.str("zimuku_mirror").orEmpty(),
        subhdMirror = o.str("subhd_mirror").orEmpty(),
        autoSuggestZh = o.bool("auto_suggest_zh"),
        usingDefaultAssrtToken = o.bool("using_default_assrt_token"),
        assrtTokenUrl = o.str("assrt_token_url")?.ifBlank { "https://assrt.net/usercp.php" }
            ?: "https://assrt.net/usercp.php",
        openSubtitlesKeyUrl = o.str("opensubtitles_key_url")?.ifBlank { "https://www.opensubtitles.com/en/consumers" }
            ?: "https://www.opensubtitles.com/en/consumers",
        sourceStatuses = o?.get("source_statuses").arr().mapNotNull { parseSourceStatus(it.obj()) },
    )
}

internal fun parseOnlineSubSuggest(el: JsonElement?): OnlineSubSuggestUi {
    val o = el.obj()
    return OnlineSubSuggestUi(
        found = o.bool("found"),
        hit = parseSubtitleHit(o?.get("hit").obj()),
    )
}

internal fun filterHitsByLang(hits: List<SubtitleHitUi>, langTag: String): List<SubtitleHitUi> {
    if (langTag == "all" || langTag.isBlank()) return hits
    return hits.filter { langTag in it.langTags }
}

internal fun decodeDataUriBitmap(dataUri: String): ImageBitmap? {
    val raw = dataUri.trim()
    if (raw.isEmpty()) return null
    val b64 = if (raw.contains("base64,", ignoreCase = true)) {
        raw.substringAfter("base64,")
    } else {
        raw
    }
    return runCatching {
        val bytes = Base64.decode(b64.trim(), Base64.DEFAULT)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
    }.getOrNull()
}

private fun isChineseText(s: String?): Boolean {
    if (s.isNullOrBlank()) return false
    val low = s.lowercase()
    return low.contains("zh") ||
        low.contains("chi") ||
        low.contains("chs") ||
        low.contains("cht") ||
        low.contains("zho") ||
        low.contains("cmn") ||
        low.contains("简") ||
        low.contains("繁") ||
        low.contains("双语") ||
        low.contains("中文") ||
        low.contains("中字")
}

internal fun hasChineseSubtitleTrack(tracks: List<JsonObject>, exo: ExoPlayer?): Boolean {
    if (exo != null) {
        return exo.currentTracks.groups.any { g ->
            if (g.type != C.TRACK_TYPE_TEXT) return@any false
            (0 until g.length).any { idx ->
                val f = g.getTrackFormat(idx)
                isChineseText(f.language) || isChineseText(f.label)
            }
        }
    }
    return tracks.any { tr ->
        val kind = tr.str("kind") ?: tr.str("type")
        kind == "sub" && (isChineseText(tr.str("lang")) || isChineseText(tr.str("title")))
    }
}

internal suspend fun callSubtitlesSearch(
    app: AppState,
    source: String,
    query: String,
    media: OnlineSubMediaContext,
): OnlineSubSearchUi {
    val payload = buildMap<String, Any?> {
        put("source", source)
        put("query", query)
        if (media.aliases.isNotEmpty()) put("aliases", media.aliases)
        if (media.fileName.isNotBlank()) put("file_name", media.fileName)
        if (media.localPath.isNotBlank()) put("local_path", media.localPath)
        if (media.tmdbId.isNotBlank()) put("tmdb_id", media.tmdbId)
        if (media.imdbId.isNotBlank()) put("imdb_id", media.imdbId)
        put("is_movie", media.isMovie)
        if (media.season > 0) put("season", media.season)
        if (media.episode > 0) put("episode", media.episode)
        if (media.durationMs > 0L) put("duration_ms", media.durationMs)
        put("session_id", media.sessionId)
    }
    return parseOnlineSubSearch(app.subtitlesApi().subtitlesSearch(payload))
}

internal suspend fun callSubtitlesExpand(
    app: AppState,
    source: String,
    hitId: String,
    sessionId: String,
): OnlineSubSearchUi {
    val payload = mapOf(
        "source" to source,
        "hit_id" to hitId,
        "session_id" to sessionId,
    )
    return parseOnlineSubSearch(app.subtitlesApi().subtitlesExpand(payload))
}

internal suspend fun callSubtitlesDownload(
    app: AppState,
    source: String,
    hitId: String,
    sessionId: String,
): OnlineSubDownloadUi {
    val payload = mapOf(
        "source" to source,
        "hit_id" to hitId,
        "session_id" to sessionId,
    )
    return parseOnlineSubDownload(app.subtitlesApi().subtitlesDownload(payload))
}

internal suspend fun callSubtitlesBeginVerify(
    app: AppState,
    source: String,
    refresh: Boolean = false,
): OnlineSubBeginVerifyUi {
    val payload = mapOf(
        "source" to source,
        "refresh" to refresh,
    )
    return parseOnlineSubBeginVerify(app.subtitlesApi().subtitlesBeginVerify(payload))
}

internal suspend fun callSubtitlesVerifyChallenge(
    app: AppState,
    challengeId: String,
    code: String,
): OnlineSubVerifyUi {
    val payload = mapOf(
        "challenge_id" to challengeId,
        "code" to code,
    )
    return parseOnlineSubVerify(app.subtitlesApi().subtitlesVerifyChallenge(payload))
}

internal suspend fun callSubtitlesGetConfig(app: AppState): OnlineSubConfigUi =
    parseOnlineSubConfig(app.subtitlesApi().subtitlesGetConfig())

internal suspend fun callSubtitlesSetConfig(
    app: AppState,
    patch: Map<String, Any?>,
): OnlineSubConfigUi =
    parseOnlineSubConfig(app.subtitlesApi().subtitlesSetConfig(patch))

internal suspend fun callSubtitlesCleanup(app: AppState, sessionId: String) {
    runCatching {
        app.subtitlesApi().subtitlesCleanup(mapOf("session_id" to sessionId))
    }
}

internal suspend fun callSubtitlesSuggestZh(
    app: AppState,
    media: OnlineSubMediaContext,
): OnlineSubSuggestUi {
    val payload = buildMap<String, Any?> {
        put("query", media.query)
        if (media.aliases.isNotEmpty()) put("aliases", media.aliases)
        if (media.fileName.isNotBlank()) put("file_name", media.fileName)
        if (media.localPath.isNotBlank()) put("local_path", media.localPath)
        if (media.tmdbId.isNotBlank()) put("tmdb_id", media.tmdbId)
        if (media.imdbId.isNotBlank()) put("imdb_id", media.imdbId)
        put("is_movie", media.isMovie)
        if (media.season > 0) put("season", media.season)
        if (media.episode > 0) put("episode", media.episode)
        if (media.durationMs > 0L) put("duration_ms", media.durationMs)
        put("session_id", media.sessionId)
    }
    return parseOnlineSubSuggest(app.subtitlesApi().subtitlesSuggestZh(payload))
}

internal suspend fun mountOnlineSubtitle(
    app: AppState,
    ui: PlayerUi,
    exo: ExoPlayer?,
    localPath: String,
    title: String,
    ext: String,
    secondary: Boolean,
): LoadedOnlineSub? {
    val displayTitle = title.ifBlank { File(localPath).name.ifBlank { "在线字幕" } }
    if (exo != null) {
        val mounted = withContext(Dispatchers.Main) {
            val curItem = exo.currentMediaItem ?: return@withContext false
            val pos = exo.currentPosition
            val play = exo.playWhenReady
            val mime = when (ext.lowercase().removePrefix(".")) {
                "vtt", "webvtt" -> MimeTypes.TEXT_VTT
                "ass", "ssa" -> MimeTypes.TEXT_SSA
                "ttml", "xml" -> MimeTypes.APPLICATION_TTML
                else -> MimeTypes.APPLICATION_SUBRIP
            }
            val uri = Uri.fromFile(File(localPath))
            val existing = curItem.localConfiguration?.subtitleConfigurations.orEmpty()
                .filterNot { it.uri == uri }
            val newCfg = MediaItem.SubtitleConfiguration.Builder(uri)
                .setMimeType(mime)
                .setLabel(displayTitle)
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
            val updated = curItem.buildUpon()
                .setSubtitleConfigurations(existing + newCfg)
                .build()
            exo.setMediaItem(updated, pos)
            exo.prepare()
            exo.playWhenReady = play
            ui.exoTrackTick++
            true
        }
        if (!mounted) return null
        val entry = LoadedOnlineSub(
            trackId = localPath,
            localPath = localPath,
            title = displayTitle,
            secondary = false,
        )
        ui.onlineSubs = ui.onlineSubs.filterNot { it.localPath == localPath } + entry
        return entry
    }

    val res = app.call(
        "player.addSubtitle",
        args("url" to localPath, "title" to displayTitle, "select" to !secondary),
    ).obj()
    val rawId = res?.get("id")?.let { el ->
        (el as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() && it != "0" }
    }
    val refreshed = runCatching { app.call("player.tracks") }.getOrNull().arr().mapNotNull { it.obj() }
    if (refreshed.isNotEmpty()) ui.tracks = refreshed
    val resolvedId = rawId ?: refreshed.lastOrNull {
        it.str("kind") == "sub" && (it.str("title") == displayTitle || it.bool("external"))
    }?.str("id").orEmpty()

    if (secondary && resolvedId.isNotBlank()) {
        app.call("player.setSecondarySub", args("id" to resolvedId))
    }
    val entry = LoadedOnlineSub(
        trackId = resolvedId,
        localPath = localPath,
        title = displayTitle,
        secondary = secondary,
    )
    ui.onlineSubs = ui.onlineSubs.filterNot { it.localPath == localPath } + entry
    return entry
}

internal suspend fun removeOnlineSubtitle(
    app: AppState,
    ui: PlayerUi,
    exo: ExoPlayer?,
    loaded: LoadedOnlineSub,
    sessionId: String,
) {
    if (exo != null) {
        withContext(Dispatchers.Main) {
            val curItem = exo.currentMediaItem ?: return@withContext
            val pos = exo.currentPosition
            val play = exo.playWhenReady
            val uri = Uri.fromFile(File(loaded.localPath))
            val remaining = curItem.localConfiguration?.subtitleConfigurations.orEmpty()
                .filterNot { it.uri == uri }
            val updated = curItem.buildUpon()
                .setSubtitleConfigurations(remaining)
                .build()
            exo.setMediaItem(updated, pos)
            exo.prepare()
            exo.playWhenReady = play
            ui.exoTrackTick++
        }
    } else {
        if (loaded.secondary) {
            runCatching { app.call("player.setSecondarySub", args("id" to "")) }
        }
        if (loaded.trackId.isNotBlank()) {
            runCatching {
                app.call("player.mpvCommand", args("args" to jsonArrayOf(listOf("sub-remove", loaded.trackId))))
            }
        }
        val refreshed = runCatching { app.call("player.tracks") }.getOrNull().arr().mapNotNull { it.obj() }
        ui.tracks = refreshed
    }
    ui.onlineSubs = ui.onlineSubs.filterNot { it.localPath == loaded.localPath && it.trackId == loaded.trackId }
    runCatching { File(loaded.localPath).delete() }
    if (ui.onlineSubs.isEmpty()) {
        callSubtitlesCleanup(app, sessionId)
    }
}
