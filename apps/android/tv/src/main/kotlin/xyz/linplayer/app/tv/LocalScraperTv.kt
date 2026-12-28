package xyz.linplayer.app.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.data.Block
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.dbl
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.data.strList
import xyz.linplayer.app.tv.kit.Badge
import xyz.linplayer.app.tv.kit.FullState
import xyz.linplayer.app.tv.kit.PageHead
import xyz.linplayer.app.tv.kit.PanelItem
import xyz.linplayer.app.tv.kit.ScopeChips
import xyz.linplayer.app.tv.kit.Skel
import xyz.linplayer.app.tv.kit.TvButton
import xyz.linplayer.app.tv.kit.TvC
import xyz.linplayer.app.tv.kit.TvR
import xyz.linplayer.app.tv.kit.TvSp
import xyz.linplayer.app.tv.kit.TvText
import xyz.linplayer.app.tv.kit.TvW
import xyz.linplayer.app.tv.kit.contentArea
import xyz.linplayer.app.tv.kit.tvType
import xyz.linplayer.app.ui.pages.args
import xyz.linplayer.app.ui.pages.fmtSize
import xyz.linplayer.app.ui.theme.LpIcons

private val CloudDriveKinds = setOf(
    "openlist", "115", "quark", "uc", "aliyun", "baidu",
    "123pan", "cloud189", "cloud139", "thunder", "pikpak",
    "onedrive", "gdrive",
)

private val MultiSpaceCloudKinds = setOf("aliyun", "cloud189", "cloud139")

fun isCloudDriveKind(kind: String?): Boolean = !kind.isNullOrBlank() && kind.lowercase() in CloudDriveKinds

fun isScrapableSourceKind(kind: String?): Boolean =
    kind.equals("local", ignoreCase = true) || isCloudDriveKind(kind)

fun cloudDriveDisplayName(kind: String?): String = when (kind?.lowercase()) {
    "openlist" -> "OpenList / AList"
    "115" -> "115 网盘"
    "quark" -> "夸克网盘"
    "uc" -> "UC 网盘"
    "aliyun" -> "阿里云盘"
    "baidu" -> "百度网盘"
    "123pan" -> "123 云盘"
    "cloud189" -> "天翼云盘 (189)"
    "cloud139" -> "移动云盘 (139)"
    "thunder" -> "迅雷云盘"
    "pikpak" -> "PikPak"
    "onedrive" -> "OneDrive"
    "gdrive" -> "Google Drive"
    "local" -> "本机文件夹"
    else -> kind.orEmpty()
}

/** 当前活跃本地/网盘源的刮削状态（Emby / UHD / 插件数据源为 null）。 */
data class TvSourceScrapeState(
    val serverId: String,
    val sourceKind: String,
    val sourceName: String = cloudDriveDisplayName(sourceKind),
    val enabled: Boolean,
    val defaultView: String,
    val scanRoots: List<String> = emptyList(),
    val scanRootNames: Map<String, String> = emptyMap(),
) {
    val isLibraryMode: Boolean get() = enabled && defaultView == "library"
    val isCloudDrive: Boolean get() = isCloudDriveKind(sourceKind)
    val supportsSpaces: Boolean get() = sourceKind.lowercase() in MultiSpaceCloudKinds
}

val LocalSourceScrapeState = staticCompositionLocalOf<TvSourceScrapeState?> { null }
val LocalRefreshSourceScrape = staticCompositionLocalOf<() -> Unit> { {} }

private data class TvScanStatus(
    val state: String = "idle",
    val phase: String = "idle",
    val scannedFiles: Long = 0,
    val matched: Long = 0,
    val unmatched: Long = 0,
    val totalDiscovered: Long = 0,
    val currentName: String = "",
    val error: String = "",
    val offlineRoots: List<String> = emptyList(),
) {
    val isScanning: Boolean get() = state == "scanning"
    val isOffline: Boolean
        get() = offlineRoots.isNotEmpty() ||
            (state == "error" && (error.contains("离线") || error.contains("不可访问") || error.contains("拔出")))
}

private fun parseScanStatus(o: JsonObject?): TvScanStatus {
    if (o == null) return TvScanStatus()
    return TvScanStatus(
        state = o.str("state") ?: "idle",
        phase = o.str("phase") ?: "idle",
        scannedFiles = o.long("scanned_files") ?: 0L,
        matched = o.long("matched") ?: 0L,
        unmatched = o.long("unmatched") ?: 0L,
        totalDiscovered = o.long("total_discovered") ?: 0L,
        currentName = o.str("current_name") ?: "",
        error = o.str("error") ?: "",
        offlineRoots = o.strList("offline_roots"),
    )
}

private fun scanPhaseLabel(phase: String): String = when (phase) {
    "probing" -> "检测挂载目录"
    "listing" -> "列举媒体文件"
    "clustering" -> "聚类剧集与影片"
    "ai" -> "AI 智能识别中"
    "matching" -> "匹配 TMDB 元数据"
    "saving" -> "保存媒体库索引"
    "done" -> "扫描完成"
    else -> "扫描中"
}

/**
 * TV 媒体库顶栏（本地文件夹 & 网盘源共用）：
 * - 遥控器可达的「扫描」「文件夹视图 ↔ 海报墙视图」「未识别 (N)」与多空间切换按钮；
 * - 轻量扫描进度条（由 `localmedia.scanProgress` / `localmedia.scanFinished` 驱动）+「取消扫描」；
 * - 友好离线 U 盘 / 目录提示（明确告知既有媒体库数据与观影记录已完整保留）。
 */
@Composable
fun LocalScraperTopBar(
    inFolderView: Boolean,
    overlay: Overlay? = null,
    onScanFinished: () -> Unit = {},
) {
    val scrape = LocalSourceScrapeState.current ?: return
    val refreshScrape = LocalRefreshSourceScrape.current
    val app = LocalApp.current
    val nav = LocalNav.current
    val scope = rememberCoroutineScope()
    val t = tvType

    var status by remember(scrape.serverId) { mutableStateOf(TvScanStatus()) }
    var unmatchedCount by remember(scrape.serverId) { mutableStateOf(0L) }
    var busyToggle by remember { mutableStateOf(false) }

    suspend fun loadUnmatchedCount() {
        val r = runCatching {
            app.call("localmedia.unmatched", args("server_id" to scrape.serverId, "start" to 0, "limit" to 1))
        }.getOrNull().obj()
        unmatchedCount = r.long("total") ?: 0L
    }

    LaunchedEffect(scrape.serverId) {
        launch {
            val st = runCatching {
                app.call("localmedia.scanStatus", args("server_id" to scrape.serverId))
            }.getOrNull().obj()
            status = parseScanStatus(st)
        }
        launch { loadUnmatchedCount() }
        var lastLiveRefreshMs = 0L
        app.core.events.collect { ev ->
            if (ev.name != "localmedia.scanProgress" && ev.name != "localmedia.scanFinished") return@collect
            val o = ev.data.obj() ?: return@collect
            val sid = o.str("server_id")
            if (!sid.isNullOrBlank() && sid != scrape.serverId) return@collect
            status = parseScanStatus(o)
            if (ev.name == "localmedia.scanProgress" && o.bool("index_updated")) {
                val now = System.currentTimeMillis()
                if (now - lastLiveRefreshMs >= 1500L) {
                    lastLiveRefreshMs = now
                    onScanFinished()
                }
            }
            if (ev.name == "localmedia.scanFinished") {
                launch { loadUnmatchedCount() }
                onScanFinished()
            }
        }
    }

    Column(Modifier.fillMaxWidth()) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(TvSp.x8),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TvButton(
                label = if (status.isScanning) "扫描中…" else "扫描",
                icon = LpIcons.refresh,
                enabled = !status.isScanning,
                modifier = Modifier.memo("scrape.scan"),
                onClick = {
                    scope.launch {
                        if (!scrape.enabled) {
                            runCatching {
                                app.call(
                                    "localmedia.setSourceConfig",
                                    args("server_id" to scrape.serverId, "enabled" to true, "default_view" to "library"),
                                )
                            }
                            refreshScrape()
                        }
                        runCatching { app.call("localmedia.scan", args("server_id" to scrape.serverId)) }
                            .onSuccess { res ->
                                val started = res.obj().bool("started")
                                app.toast(if (started) "已开始扫描媒体库" else "当前已在扫描中", ToastKind.Info)
                            }
                            .onFailure { app.report(it) }
                    }
                },
            )
            TvButton(
                label = if (inFolderView) "海报墙视图" else "文件夹视图",
                icon = if (inFolderView) LpIcons.grid else LpIcons.folder,
                enabled = !busyToggle,
                modifier = Modifier.memo("scrape.view"),
                onClick = {
                    if (busyToggle) return@TvButton
                    busyToggle = true
                    scope.launch {
                        val nextView = if (inFolderView) "library" else "folder"
                        runCatching {
                            app.call(
                                "localmedia.setSourceConfig",
                                args(
                                    "server_id" to scrape.serverId,
                                    "enabled" to true,
                                    "default_view" to nextView,
                                ),
                            )
                        }.onSuccess {
                            refreshScrape()
                            app.toast(
                                if (nextView == "library") "已切换为海报墙视图" else "已切换为文件夹视图",
                                ToastKind.Ok,
                            )
                            nav.rail(TvRoute.Library())
                        }.onFailure { app.report(it) }
                        busyToggle = false
                    }
                },
            )
            TvButton(
                label = if (unmatchedCount > 0) "未识别 ($unmatchedCount)" else "未识别",
                icon = LpIcons.info,
                modifier = Modifier.memo("scrape.unmatched"),
                onClick = { nav.push(TvRoute.Unmatched(scrape.serverId)) },
            )
            if (overlay != null && scrape.sourceKind.lowercase() in MultiSpaceCloudKinds) {
                TvButton(
                    label = "切换空间",
                    icon = LpIcons.cloud,
                    modifier = Modifier.memo("scrape.space"),
                    onClick = {
                        overlay.open {
                            CloudSpacePickerPanel(
                                serverId = scrape.serverId,
                                onClose = { overlay.close() },
                                onSwitched = {
                                    refreshScrape()
                                    onScanFinished()
                                },
                            )
                        }
                    },
                )
            }
        }

        // 轻量扫描进度条（带取消按钮）
        if (status.isScanning) {
            Spacer(Modifier.height(TvSp.x8))
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(TvR.md)
                    .background(TvC.surface1)
                    .border(1.dp, TvC.acc.copy(alpha = 0.45f), TvR.md)
                    .padding(horizontal = TvSp.x12, vertical = TvSp.x8),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(TvSp.x12),
            ) {
                Column(Modifier.weight(1f)) {
                    val counts = buildString {
                        append(scanPhaseLabel(status.phase))
                        if (status.totalDiscovered > 0) {
                            append(" · ${status.scannedFiles}/${status.totalDiscovered}")
                        } else if (status.scannedFiles > 0) {
                            append(" · 已扫 ${status.scannedFiles}")
                        }
                        if (status.matched > 0 || status.unmatched > 0) {
                            append(" · 匹配 ${status.matched} / 未识别 ${status.unmatched}")
                        }
                    }
                    TvText(counts, t.meta, TvC.fg, weight = TvW.semi)
                    if (status.currentName.isNotBlank()) {
                        Spacer(Modifier.height(2.dp))
                        TvText(status.currentName, t.meta, TvC.fg3)
                    }
                    Spacer(Modifier.height(TvSp.x6))
                    if (status.totalDiscovered > 0) {
                        val frac = (status.scannedFiles.toFloat() / status.totalDiscovered.toFloat()).coerceIn(0f, 1f)
                        LinearProgressIndicator(
                            progress = { frac },
                            modifier = Modifier.fillMaxWidth().height(4.dp).clip(TvR.pill),
                            color = TvC.acc,
                            trackColor = TvC.surface3,
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth().height(4.dp).clip(TvR.pill),
                            color = TvC.acc,
                            trackColor = TvC.surface3,
                        )
                    }
                }
                TvButton(
                    label = "取消扫描",
                    icon = LpIcons.close,
                    modifier = Modifier.memo("scrape.cancel"),
                    onClick = {
                        scope.launch {
                            runCatching { app.call("localmedia.cancelScan", args("server_id" to scrape.serverId)) }
                                .onSuccess { app.toast("已请求取消扫描", ToastKind.Info) }
                                .onFailure { app.report(it) }
                        }
                    },
                )
            }
        }

        // 友好离线 U 盘 / 存储目录保护提示
        if (status.isOffline || (status.state == "paused" && status.error.isNotBlank())) {
            Spacer(Modifier.height(TvSp.x8))
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(TvR.md)
                    .background(TvC.surface1)
                    .border(1.dp, TvC.warn.copy(alpha = 0.6f), TvR.md)
                    .padding(horizontal = TvSp.x12, vertical = TvSp.x8),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(TvSp.x8),
            ) {
                Icon(LpIcons.info, null, Modifier.size(t.iconS), tint = TvC.warn)
                Column(Modifier.weight(1f)) {
                    TvText(
                        if (status.isOffline) "存储设备或扫描目录当前离线（已保留既有媒体库数据）"
                        else "扫描已暂停",
                        t.meta,
                        TvC.warn,
                        weight = TvW.semi,
                    )
                    val detail = status.error.ifBlank {
                        "U 盘或外接存储可能已拔出，您的海报墙索引与观影记录均安全保留，重新接入后可继续扫描与播放。"
                    }
                    TvText(detail, t.meta, TvC.fg2, maxLines = 2)
                }
            }
        }
    }
}

// ---------------------------------------------------------------- 未识别文件列表页

private data class UnmatchedEntry(
    val fileId: String,
    val relPath: String,
    val fileName: String,
    val sizeBytes: Long?,
    val parsedHeight: Long?,
    val parsedRange: String?,
)

@Composable
fun UnmatchedFilesPage(r: TvRoute.Unmatched) {
    val app = LocalApp.current
    val nav = LocalNav.current
    val t = tvType
    var block by remember { mutableStateOf<Block<List<UnmatchedEntry>>>(Block.Loading) }
    var reload by remember { mutableIntStateOf(0) }
    var rematching by remember { mutableStateOf<UnmatchedEntry?>(null) }

    LaunchedEffect(r.serverId, reload) {
        block = Block.Loading
        block = runCatching {
            app.call("localmedia.unmatched", args("server_id" to r.serverId, "start" to 0, "limit" to 200))
        }.fold(
            onSuccess = { res ->
                val list = res.obj()?.get("items").arr().mapNotNull { it.obj() }.mapNotNull { o ->
                    val fid = o.str("file_id") ?: return@mapNotNull null
                    UnmatchedEntry(
                        fileId = fid,
                        relPath = o.str("rel_path") ?: "",
                        fileName = o.str("file_name") ?: fid,
                        sizeBytes = o.long("size_bytes"),
                        parsedHeight = o.long("parsed_height"),
                        parsedRange = o.str("parsed_range"),
                    )
                }
                Block.Ok(list)
            },
            onFailure = { e -> Block.Fail("E_UNMATCHED", e.message ?: "读取未识别列表失败") },
        )
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.contentArea()) {
            PageHead(
                "未识别文件",
                count = (block as? Block.Ok)?.value?.size?.let { "$it 项" },
                sub = "按确认键打开快速重新识别（自动推荐 Top 5 TMDB 候选）",
            )
            Spacer(Modifier.height(TvSp.x12))
            when (val b = block) {
                is Block.Loading -> Column(verticalArrangement = Arrangement.spacedBy(TvSp.x6)) {
                    repeat(5) { Skel(Modifier.fillMaxWidth().height(60.dp)) }
                }
                is Block.Fail -> FullState(
                    LpIcons.info, "加载未识别列表失败", detail = b.message,
                    buttons = listOf("重试", "返回"), tone = TvC.bad,
                    onButton = { if (it == 0) reload++ else nav.pop() },
                )
                is Block.Ok -> if (b.value.isEmpty()) {
                    FullState(
                        LpIcons.check, "没有未识别文件",
                        sub = "当前媒体源中的所有视频都已完成元数据匹配",
                        buttons = listOf("返回"), onButton = { nav.pop() },
                    )
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(TvSp.x6),
                        contentPadding = PaddingValues(bottom = TvSp.x24),
                    ) {
                        itemsIndexed(b.value, key = { _, it -> it.fileId }) { i, entry ->
                            val meta = listOfNotNull(
                                entry.relPath.takeIf { it.isNotBlank() && it != entry.fileName },
                                fmtSize(entry.sizeBytes),
                                entry.parsedHeight?.let { "${it}p" },
                                entry.parsedRange?.takeIf { it.isNotBlank() && !it.equals("SDR", true) },
                            ).joinToString(" · ")
                            TvListRow(
                                Modifier.memo("unmatched.${entry.fileId}", initial = i == 0),
                                height = 64.dp,
                                onClick = { rematching = entry },
                            ) {
                                Icon(LpIcons.file, null, Modifier.size(22.dp))
                                Spacer(Modifier.width(TvSp.x12))
                                Column(Modifier.weight(1f)) {
                                    RowText(entry.fileName, t.body, maxLines = 2)
                                    if (meta.isNotBlank()) RowText(meta, t.meta, .68f)
                                }
                                Spacer(Modifier.width(TvSp.x12))
                                RowText("重新识别", t.meta, .85f)
                            }
                        }
                    }
                }
            }
        }

        rematching?.let { entry ->
            TvRematchDialog(
                serverId = r.serverId,
                targetId = "",
                fileIds = listOf(entry.fileId),
                initialTitle = entry.fileName,
                initialMediaType = "all",
                onDismiss = { rematching = null },
                onMatched = {
                    rematching = null
                    reload++
                },
            )
        }
    }
}

// ---------------------------------------------------------------- TV 优化版「重新识别」弹窗（自动 Top 5 候选 + 底部手动搜索）

private data class MatchCand(
    val tmdbId: Long,
    val mediaType: String,
    val title: String,
    val originalTitle: String,
    val year: Long?,
    val overview: String,
    val posterUrl: String?,
    val rating: Double?,
)

private val CleanExtRegex = Regex("""\.[a-zA-Z0-9]{2,4}$""")
private val CleanBracketRegex = Regex("""\[[^\]]*]|【[^】]*】|\([^)]*\)""")
private val CleanSeasonEpRegex = Regex("""(?i)\bS\d{1,2}E\d{1,3}\b.*$""")
private val CleanQualityRegex = Regex("""(?i)\b(2160p|1080p|720p|480p|4K|UHD|HDR10\+?|DV|DoVi|BluRay|BDRip|WEB-?DL|WEBRip|REMUX|x264|x265|H\.?264|H\.?265|HEVC|AAC|DTS|TrueHD|Atmos|10bit)\b.*$""")
private val CleanSepRegex = Regex("""[._]+""")

/** 从文件名或条目名提取干净片名，供 TV 端进入重识别弹窗时自动搜出 Top 5 TMDB 候选。 */
fun cleanSearchTitle(raw: String): String {
    var s = raw.trim()
    s = CleanExtRegex.replace(s, "")
    s = CleanBracketRegex.replace(s, " ")
    s = CleanSeasonEpRegex.replace(s, "")
    s = CleanQualityRegex.replace(s, "")
    s = CleanSepRegex.replace(s, " ")
    return s.replace(Regex("""\s+"""), " ").trim().ifBlank { raw.trim() }
}

/**
 * TV 端「重新识别」优化弹窗（LOCAL-SCRAPER-SPEC.md §10.3）：
 * - 进入弹窗后自动按清洗后的片名调用 `localmedia.searchMatch`，展示 Top 5 TMDB 候选，方向键直接选定；
 * - 底部提供手动搜索框（已自动接入 `companion.text` 手机键盘输入）+ 类型筛选作为兜底。
 */
@Composable
fun TvRematchDialog(
    serverId: String,
    targetId: String,
    fileIds: List<String> = emptyList(),
    initialTitle: String,
    initialMediaType: String = "all",
    onDismiss: () -> Unit,
    onMatched: (newItemId: String) -> Unit,
) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val t = tvType

    val cleaned = remember(initialTitle) { cleanSearchTitle(initialTitle) }
    var query by remember(initialTitle) { mutableStateOf(cleaned) }
    var mediaTypeIdx by remember(initialMediaType) {
        mutableIntStateOf(
            when (initialMediaType.lowercase()) {
                "movie" -> 1
                "tv" -> 2
                else -> 0
            },
        )
    }
    val typeValues = listOf("all", "movie", "tv")
    val typeLabels = listOf("全部", "电影", "剧集")

    var searching by remember { mutableStateOf(true) }
    var applyingId by remember { mutableStateOf<Long?>(null) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var candidates by remember { mutableStateOf<List<MatchCand>>(emptyList()) }

    fun runSearch(q: String, mt: String) {
        val trimmed = q.trim()
        if (trimmed.isEmpty()) {
            candidates = emptyList()
            searching = false
            return
        }
        searching = true
        errorMsg = null
        scope.launch {
            runCatching {
                app.call(
                    "localmedia.searchMatch",
                    args("query" to trimmed, "media_type" to mt),
                )
            }.onSuccess { res ->
                val list = res.obj()?.get("candidates").arr().mapNotNull { it.obj() }.mapNotNull { o ->
                    val tid = o.long("tmdb_id") ?: return@mapNotNull null
                    MatchCand(
                        tmdbId = tid,
                        mediaType = o.str("media_type") ?: "movie",
                        title = o.str("title") ?: "",
                        originalTitle = o.str("original_title") ?: "",
                        year = o.long("year")?.takeIf { it > 0 },
                        overview = o.str("overview") ?: "",
                        posterUrl = o.str("poster_url")?.takeIf { it.isNotBlank() },
                        rating = o.dbl("rating")?.takeIf { it > 0 },
                    )
                }.take(5)
                candidates = list
                searching = false
            }.onFailure { e ->
                errorMsg = e.message ?: "TMDB 搜索失败"
                searching = false
            }
        }
    }

    LaunchedEffect(cleaned) {
        runSearch(cleaned, typeValues[mediaTypeIdx])
    }

    BackHandler {
        if (applyingId == null) onDismiss()
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(TvC.scrim)
            .clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) {},
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .width(680.dp)
                .heightIn(max = 560.dp)
                .clip(TvR.lg)
                .background(TvC.surface2)
                .border(1.dp, TvC.lineStrong, TvR.lg)
                .padding(TvSp.x20)
                .focusProperties { onExit = { cancelFocusChange() } }
                .focusGroup(),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    TvText("重新识别", t.title, TvC.fg, weight = TvW.semi)
                    TvText("已自动按「$cleaned」推荐 Top 5 TMDB 候选，方向键直接确认", t.meta, TvC.fg3)
                }
                TvButton("关闭", LpIcons.close, modifier = Modifier.memo("rematch.close"), onClick = onDismiss)
            }
            Spacer(Modifier.height(TvSp.x12))

            // Top 5 候选区
            Box(Modifier.weight(1f, fill = false).heightIn(min = 180.dp, max = 330.dp)) {
                when {
                    searching -> Column(verticalArrangement = Arrangement.spacedBy(TvSp.x6)) {
                        repeat(4) { Skel(Modifier.fillMaxWidth().height(58.dp)) }
                    }
                    errorMsg != null -> Column(Modifier.padding(vertical = TvSp.x12)) {
                        TvText("搜索失败：$errorMsg", t.body, TvC.bad, maxLines = 3)
                    }
                    candidates.isEmpty() -> Column(Modifier.padding(vertical = TvSp.x12)) {
                        TvText("未找到匹配候选，请在下方输入关键词重新搜索（也可使用手机伴侣输文字）", t.body, TvC.fg2, maxLines = 2)
                    }
                    else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(TvSp.x6)) {
                        itemsIndexed(candidates, key = { _, c -> "${c.mediaType}:${c.tmdbId}" }) { i, c ->
                            val isApplying = applyingId == c.tmdbId
                            TvListRow(
                                Modifier.memo("rematch.cand.$i", initial = i == 0),
                                height = 64.dp,
                                onClick = {
                                    if (applyingId != null) return@TvListRow
                                    applyingId = c.tmdbId
                                    scope.launch {
                                        val payload = JsonObject(buildMap {
                                            put("server_id", JsonPrimitive(serverId))
                                            if (targetId.isNotBlank()) put("target_id", JsonPrimitive(targetId))
                                            if (fileIds.isNotEmpty()) {
                                                put("file_ids", JsonArray(fileIds.map { JsonPrimitive(it) }))
                                            }
                                            put("media_type", JsonPrimitive(c.mediaType))
                                            put("tmdb_id", JsonPrimitive(c.tmdbId))
                                        })
                                        runCatching { app.call("localmedia.applyMatch", payload) }
                                            .onSuccess { res ->
                                                val newId = res.obj().str("new_item_id") ?: ""
                                                app.toast("已匹配为「${c.title}」", ToastKind.Ok)
                                                applyingId = null
                                                onMatched(newId)
                                            }
                                            .onFailure { e ->
                                                applyingId = null
                                                app.report(e)
                                            }
                                    }
                                },
                            ) {
                                Box(Modifier.size(36.dp, 50.dp).clip(TvR.sm)) {
                                    TvImage(c.posterUrl)
                                }
                                Spacer(Modifier.width(TvSp.x12))
                                Column(Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        RowText(c.title.ifBlank { c.originalTitle }, t.body, maxLines = 1)
                                        Spacer(Modifier.width(TvSp.x6))
                                        Badge(if (c.mediaType == "tv") "剧集" else "电影", TvC.accDim, TvC.acc)
                                    }
                                    val sub = listOfNotNull(
                                        c.year?.toString(),
                                        c.rating?.let { "★ %.1f".format(it) },
                                        c.originalTitle.takeIf { it.isNotBlank() && it != c.title },
                                    ).joinToString(" · ")
                                    if (sub.isNotBlank()) RowText(sub, t.meta, .72f)
                                }
                                Spacer(Modifier.width(TvSp.x8))
                                RowText(if (isApplying) "应用中…" else "选定", t.meta, .9f)
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(TvSp.x12))
            // 底部手动搜索兜底区
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(TvSp.x8)) {
                ScopeChips(
                    typeLabels,
                    mediaTypeIdx,
                    itemModifier = { idx -> Modifier.memo("rematch.type.$idx") },
                    onSelect = { idx ->
                        mediaTypeIdx = idx
                        runSearch(query, typeValues[idx])
                    },
                )
            }
            Spacer(Modifier.height(TvSp.x8))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(TvSp.x8)) {
                TvTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = "手动输入片名或 TMDB 关键词",
                    width = 480.dp,
                    modifier = Modifier.memo("rematch.input"),
                    icon = LpIcons.search,
                    onSubmit = { runSearch(it, typeValues[mediaTypeIdx]) },
                )
                TvButton(
                    label = "搜索",
                    icon = LpIcons.search,
                    primary = true,
                    modifier = Modifier.memo("rematch.go"),
                    onClick = { runSearch(query, typeValues[mediaTypeIdx]) },
                )
            }
        }
    }
}
