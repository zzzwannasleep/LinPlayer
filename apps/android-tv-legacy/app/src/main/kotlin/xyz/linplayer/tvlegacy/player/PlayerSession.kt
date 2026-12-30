package xyz.linplayer.tvlegacy.player

import android.os.Bundle
import android.view.SurfaceView
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import androidx.media3.ui.SubtitleView
import androidx.recyclerview.widget.RecyclerView
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.data.AppState
import xyz.linplayer.tvlegacy.data.Item
import xyz.linplayer.tvlegacy.data.UiPrefs
import xyz.linplayer.tvlegacy.data.arr
import xyz.linplayer.tvlegacy.data.bool
import xyz.linplayer.tvlegacy.data.dbl
import xyz.linplayer.tvlegacy.data.long
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.nav.TvRoute
import java.util.Locale

internal class PlayerViews(v: View) {
    val root: View = v.findViewById(R.id.playerRoot)
    val surface: SurfaceView = v.findViewById(R.id.playerSurface)
    val libass: LibassOverlayView = v.findViewById(R.id.libassOverlay)
    val subtitle: SubtitleView = v.findViewById(R.id.exoSubtitleView)
    val danmaku: DanmakuOverlayView = v.findViewById(R.id.danmakuOverlay)
    val centerIndicator: View = v.findViewById(R.id.centerIndicator)
    val pbBuffering: ProgressBar = v.findViewById(R.id.pbBuffering)
    val tvCenterStatus: TextView = v.findViewById(R.id.tvCenterStatus)
    val errorOverlay: View = v.findViewById(R.id.errorOverlay)
    val tvErrorDetail: TextView = v.findViewById(R.id.tvErrorDetail)
    val btnErrorRetry: Button = v.findViewById(R.id.btnErrorRetry)
    val btnErrorSwitchEngine: Button = v.findViewById(R.id.btnErrorSwitchEngine)
    val btnErrorExternal: Button = v.findViewById(R.id.btnErrorExternal)
    val btnSkipSegment: Button = v.findViewById(R.id.btnSkipSegment)
    val osdTopBar: View = v.findViewById(R.id.osdTopBar)
    val osdBottomBar: View = v.findViewById(R.id.osdBottomBar)
    val tvTitle: TextView = v.findViewById(R.id.tvPlayerTitle)
    val tvEngineBadge: TextView = v.findViewById(R.id.tvEngineBadge)
    val rvQuickEpisodes: RecyclerView = v.findViewById(R.id.rvQuickEpisodes)
    val tvPosTime: TextView = v.findViewById(R.id.tvPosTime)
    val tvDurTime: TextView = v.findViewById(R.id.tvDurTime)
    val seekBar: SeekBar = v.findViewById(R.id.seekBar)
    val btnPlayPause: Button = v.findViewById(R.id.btnPlayPause)
    val btnPrevEp: Button = v.findViewById(R.id.btnPrevEp)
    val btnNextEp: Button = v.findViewById(R.id.btnNextEp)
    val btnEpisodes: Button = v.findViewById(R.id.btnEpisodes)
    val btnSpeed: Button = v.findViewById(R.id.btnSpeed)
    val btnDanmaku: Button = v.findViewById(R.id.btnDanmaku)
    val btnMenu: Button = v.findViewById(R.id.btnMenu)
    val panelRoot: View = v.findViewById(R.id.playerPanel)
}

internal object PlayerRouteCodec {
    private const val ARG_ITEM_ID = "item_id"
    private const val ARG_TITLE = "title"
    private const val ARG_VERSION_ID = "version_id"
    private const val ARG_AUDIO_INDEX = "audio_index"
    private const val ARG_SUB_INDEX = "sub_index"
    private const val ARG_SUB_OFF = "sub_off"
    private const val ARG_ENGINE = "engine"
    private const val ARG_FROM_START = "from_start"
    private const val ARG_LOCAL_ENTRY = "local_entry"
    private const val ARG_DOWNLOAD = "download"
    private const val ARG_RESUME_AT = "resume_at"
    private const val ARG_SRC = "src"

    fun toBundle(route: TvRoute.Player): Bundle = Bundle().apply {
        putString(ARG_ITEM_ID, route.itemId)
        putString(ARG_TITLE, route.title)
        route.versionId?.let { putString(ARG_VERSION_ID, it) }
        route.audioIndex?.let { putLong(ARG_AUDIO_INDEX, it) }
        route.subIndex?.let { putLong(ARG_SUB_INDEX, it) }
        putBoolean(ARG_SUB_OFF, route.subOff)
        route.engine?.let { putString(ARG_ENGINE, it) }
        putBoolean(ARG_FROM_START, route.fromStart)
        putBoolean(ARG_LOCAL_ENTRY, route.localEntry)
        putBoolean(ARG_DOWNLOAD, route.download)
        route.resumeAt?.let { putDouble(ARG_RESUME_AT, it) }
        route.src?.let { putString(ARG_SRC, it) }
    }

    fun fromBundle(b: Bundle?): TvRoute.Player {
        if (b == null) return TvRoute.Player("", "")
        return TvRoute.Player(
            itemId = b.getString(ARG_ITEM_ID).orEmpty(),
            title = b.getString(ARG_TITLE).orEmpty(),
            versionId = b.getString(ARG_VERSION_ID),
            audioIndex = if (b.containsKey(ARG_AUDIO_INDEX)) b.getLong(ARG_AUDIO_INDEX) else null,
            subIndex = if (b.containsKey(ARG_SUB_INDEX)) b.getLong(ARG_SUB_INDEX) else null,
            subOff = b.getBoolean(ARG_SUB_OFF, false),
            engine = b.getString(ARG_ENGINE),
            fromStart = b.getBoolean(ARG_FROM_START, false),
            localEntry = b.getBoolean(ARG_LOCAL_ENTRY, false),
            download = b.getBoolean(ARG_DOWNLOAD, false),
            resumeAt = if (b.containsKey(ARG_RESUME_AT)) b.getDouble(ARG_RESUME_AT) else null,
            src = b.getString(ARG_SRC),
        )
    }
}

internal data class StartPlayResult(
    val playUrl: String = "",
    val resumeSecs: Double = 0.0,
    val headers: Map<String, String> = emptyMap(),
    val externalSubs: JsonElement? = null,
    val mediaSourceId: String? = null,
    val localPath: String = "",
    val danmakuInput: JsonObject? = null,
)

internal data class LoadedMeta(
    val displayTitle: String,
    val itemIsMovie: Boolean,
    val season: Int,
    val episode: Int,
    val fileName: String,
    val tmdbId: String,
    val imdbId: String,
    val seriesName: String,
    val rawName: String,
    val episodes: List<Item>,
    val versions: List<JsonObject>,
    val lines: List<JsonObject>,
    val activeLineIdx: Int,
)

internal data class SegmentInfo(
    val intro: ClosedFloatingPointRange<Double>?,
    val outro: ClosedFloatingPointRange<Double>?,
    val skipAuto: Boolean,
)

/**
 * 播放器业务会话与核心层 RPC 辅助（从 [PlayerFragment] 拆出，保持单文件 < 650 行）。
 */
internal object PlayerSession {

    fun resolveEngine(route: TvRoute.Player): String {
        if (route.localEntry || route.download || route.src != null) return UiPrefs.ENGINE_MPV
        return when (route.engine ?: UiPrefs.defaultEngine.value) {
            UiPrefs.ENGINE_MPV -> UiPrefs.ENGINE_MPV
            UiPrefs.ENGINE_EXTERNAL -> UiPrefs.ENGINE_EXTERNAL
            else -> UiPrefs.ENGINE_EXO
        }
    }

    suspend fun startCorePlay(
        appState: AppState,
        route: TvRoute.Player,
        activeEngine: String,
    ): StartPlayResult = when {
        route.download -> {
            val r = appState.call("player.playLocal", JsonObject(mapOf("id" to JsonPrimitive(route.itemId)))).obj()
            StartPlayResult(localPath = r.str("local_path") ?: r.str("path") ?: "")
        }
        route.src != null -> {
            val srcObj = Json.parseToJsonElement(route.src).obj() ?: JsonObject(emptyMap())
            appState.call("source.playItem", srcObj)
            StartPlayResult()
        }
        route.localEntry -> {
            val r = appState.call(
                "source.play",
                JsonObject(
                    mapOf(
                        "entry_id" to JsonPrimitive(route.itemId),
                        "entry_name" to JsonPrimitive(route.title),
                        "resume_secs" to JsonPrimitive(route.resumeAt ?: 0.0),
                    )
                ),
            ).obj()
            StartPlayResult(
                localPath = r.str("local_path") ?: r.str("path") ?: "",
                danmakuInput = r?.get("danmaku_input").obj(),
            )
        }
        else -> {
            val argsMap = buildMap<String, JsonElement> {
                put("item_id", JsonPrimitive(route.itemId))
                put("engine", JsonPrimitive(activeEngine))
                route.versionId?.let { put("media_source_id", JsonPrimitive(it)) }
                if (route.fromStart) put("from_start", JsonPrimitive(true))
                route.resumeAt?.let { put("resume_secs", JsonPrimitive(it)) }
            }
            val res = appState.call("player.play", JsonObject(argsMap)).obj()
            val headers = (res?.get("headers") as? JsonObject)
                ?.mapValues { it.value.toString().trim('"') }
                ?: emptyMap()
            StartPlayResult(
                playUrl = res.str("play_url").orEmpty(),
                resumeSecs = res.dbl("resume_secs") ?: (route.resumeAt ?: 0.0),
                headers = headers,
                externalSubs = res?.get("external_subs"),
                mediaSourceId = res.str("media_source_id"),
            )
        }
    }

    suspend fun loadMetadata(appState: AppState, route: TvRoute.Player): LoadedMeta {
        val detail = runCatching {
            appState.call("emby.itemDetail", JsonObject(mapOf("item_id" to JsonPrimitive(route.itemId))))
        }.getOrNull().obj()

        val isMovie = detail.str("type_") != "Episode"
        val season = detail.long("season_no")?.toInt() ?: 0
        val episode = detail.long("episode_no")?.toInt() ?: 0
        val fileName = detail.str("file_name").orEmpty().ifBlank { route.title }
        val providers = detail?.get("provider_ids").obj()
        val tmdbId = detail.str("tmdb_id") ?: providers.str("Tmdb") ?: providers.str("tmdb") ?: ""
        val imdbId = detail.str("imdb_id") ?: providers.str("Imdb") ?: providers.str("imdb") ?: ""
        val seriesName = detail.str("series_name").orEmpty()
        val rawName = detail.str("name").orEmpty().ifBlank { route.title }

        var displayTitle = rawName
        var episodes: List<Item> = emptyList()
        if (!isMovie) {
            val epLabel = if (season > 0 && episode > 0) String.format(Locale.US, "S%dE%02d", season, episode) else ""
            displayTitle = listOf(seriesName, epLabel, rawName).filter { it.isNotBlank() }.joinToString(" · ")
            val parentId = detail.str("season_id") ?: detail.str("series_id")
            if (!parentId.isNullOrBlank()) {
                episodes = Item.list(
                    runCatching {
                        appState.call(
                            "emby.seasonEpisodes",
                            JsonObject(mapOf("parent_id" to JsonPrimitive(parentId), "limit" to JsonPrimitive(200))),
                        )
                    }.getOrNull()
                )
            }
        }

        val versions = runCatching {
            appState.call("emby.itemMedia", JsonObject(mapOf("item_id" to JsonPrimitive(route.itemId))))
        }.getOrNull().arr().mapNotNull { it.obj() }

        val activeAcc = runCatching {
            appState.call("account.listAccounts")
        }.getOrNull().arr().mapNotNull { it.obj() }.firstOrNull { it.bool("active") }
        val lines = activeAcc?.get("lines").arr().mapNotNull { it.obj() }
        val activeLineIdx = activeAcc.long("active_line")?.toInt() ?: 0

        return LoadedMeta(
            displayTitle = displayTitle,
            itemIsMovie = isMovie,
            season = season,
            episode = episode,
            fileName = fileName,
            tmdbId = tmdbId,
            imdbId = imdbId,
            seriesName = seriesName,
            rawName = rawName,
            episodes = episodes,
            versions = versions,
            lines = lines,
            activeLineIdx = activeLineIdx,
        )
    }

    suspend fun loadSegments(appState: AppState, itemId: String, durSecs: Double): SegmentInfo {
        val ch = runCatching {
            appState.call(
                "player.chapterInfo",
                JsonObject(mapOf("item_id" to JsonPrimitive(itemId), "runtime_secs" to JsonPrimitive(durSecs))),
            )
        }.getOrNull().obj()
        return SegmentInfo(
            intro = parseRange(ch?.get("intro").obj()),
            outro = parseRange(ch?.get("outro").obj()),
            skipAuto = ch.bool("skip_auto"),
        )
    }

    suspend fun applyMpvVideoFit(appState: AppState, fit: VideoFit) {
        val cmdArgs = when (fit) {
            VideoFit.Cover -> listOf("set", "panscan", "1.0")
            VideoFit.Stretch -> listOf("set", "keepaspect", "no")
            else -> listOf("set", "video-aspect-override", fit.mpvRatio)
        }
        runCatching {
            appState.call("player.mpvCommand", JsonObject(mapOf("args" to JsonArray(cmdArgs.map { JsonPrimitive(it) }))))
        }
    }

    suspend fun resolveExternalUrl(
        appState: AppState,
        itemId: String,
        cachedUrl: String,
        cachedHeaders: Map<String, String>,
        localPath: String,
        canQueryPlay: Boolean,
    ): Pair<String, Map<String, String>> {
        var url = cachedUrl
        var headers = cachedHeaders
        if (url.isBlank() && canQueryPlay) {
            val res = runCatching {
                appState.call(
                    "player.play",
                    JsonObject(mapOf("item_id" to JsonPrimitive(itemId), "engine" to JsonPrimitive("exo"))),
                )
            }.getOrNull().obj()
            url = res.str("play_url").orEmpty()
            headers = (res?.get("headers") as? JsonObject)?.mapValues { it.value.toString().trim('"') } ?: emptyMap()
        }
        if (url.isBlank() && localPath.isNotBlank()) {
            url = "file://$localPath"
        }
        return url to headers
    }

    private fun parseRange(o: JsonObject?): ClosedFloatingPointRange<Double>? {
        val s = o.dbl("start") ?: return null
        val e = o.dbl("end") ?: return null
        return if (e > s) s..e else null
    }
}
