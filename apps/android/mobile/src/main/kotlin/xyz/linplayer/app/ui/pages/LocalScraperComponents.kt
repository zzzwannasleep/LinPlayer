package xyz.linplayer.app.ui.pages

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import xyz.linplayer.app.core.CoreException
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.dbl
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.data.strList
import xyz.linplayer.app.ui.components.Body
import xyz.linplayer.app.ui.components.BtnKind
import xyz.linplayer.app.ui.components.Dim3
import xyz.linplayer.app.ui.components.Hairline
import xyz.linplayer.app.ui.components.LpButton
import xyz.linplayer.app.ui.components.LpField
import xyz.linplayer.app.ui.components.LpPill
import xyz.linplayer.app.ui.components.LpSheet
import xyz.linplayer.app.ui.components.LpTag
import xyz.linplayer.app.ui.components.NetImage
import xyz.linplayer.app.ui.components.PrimaryButton
import xyz.linplayer.app.ui.components.Skeleton
import xyz.linplayer.app.ui.components.StepperRow
import xyz.linplayer.app.ui.components.lpGlass
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.ui.theme.Dim
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.Sp

internal data class ScanStatusSnap(
    val serverId: String = "",
    val state: String = "idle",
    val phase: String = "idle",
    val scannedFiles: Int = 0,
    val matched: Int = 0,
    val unmatched: Int = 0,
    val totalDiscovered: Int = 0,
    val currentName: String = "",
    val error: String = "",
    val offlineRoots: List<String> = emptyList(),
) {
    val isScanning: Boolean get() = state == "scanning"
    val progress: Float?
        get() = if (totalDiscovered > 0) (scannedFiles.toFloat() / totalDiscovered).coerceIn(0f, 1f) else null

    companion object {
        fun from(o: JsonObject?): ScanStatusSnap {
            if (o == null) return ScanStatusSnap()
            return ScanStatusSnap(
                serverId = o.str("server_id").orEmpty(),
                state = o.str("state").orEmpty().ifBlank { "idle" },
                phase = o.str("phase").orEmpty().ifBlank { "idle" },
                scannedFiles = (o.long("scanned_files") ?: 0L).toInt(),
                matched = (o.long("matched") ?: 0L).toInt(),
                unmatched = (o.long("unmatched") ?: 0L).toInt(),
                totalDiscovered = (o.long("total_discovered") ?: 0L).toInt(),
                currentName = o.str("current_name").orEmpty(),
                error = o.str("error").orEmpty(),
                offlineRoots = o.strList("offline_roots"),
            )
        }
    }
}

private fun scanPhaseLabel(phase: String): String = when (phase) {
    "probing" -> "检查挂载"
    "listing" -> "遍历目录"
    "clustering" -> "目录聚类"
    "ai" -> "AI 识别"
    "matching" -> "TMDB 匹配"
    "saving" -> "保存索引"
    "done" -> "扫描完成"
    else -> "扫描中"
}

/**
 * 顶部轻量扫描进度条（LOCAL-SCRAPER-SPEC §10.2）：
 * - 订阅 `localmedia.scanProgress` 与 `localmedia.scanFinished` 事件；
 * - 支持一键取消扫描（`localmedia.cancelScan`），扫描完成自动回调刷新媒体库。
 */
@Composable
fun ScanProgressBanner(
    serverId: String,
    modifier: Modifier = Modifier,
    onFinished: () -> Unit = {},
) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val c = Lp.colors

    var snap by remember(serverId) { mutableStateOf(ScanStatusSnap(serverId = serverId)) }
    var dismissedNotice by remember(serverId) { mutableStateOf(false) }

    LaunchedEffect(serverId) {
        val init = runCatching {
            app.call("localmedia.scanStatus", args("server_id" to serverId)).obj()
        }.getOrNull()
        snap = ScanStatusSnap.from(init)
    }

    LaunchedEffect(serverId) {
        var lastLiveRefreshMs = 0L
        app.core.events.collect { ev ->
            if (ev.name != "localmedia.scanProgress" && ev.name != "localmedia.scanFinished") return@collect
            val o = ev.data as? JsonObject ?: return@collect
            val sid = o.str("server_id").orEmpty()
            if (sid.isNotBlank() && sid != serverId) return@collect
            val next = ScanStatusSnap.from(o)
            snap = next
            dismissedNotice = false
            if (ev.name == "localmedia.scanProgress" && o.bool("index_updated")) {
                val now = System.currentTimeMillis()
                if (now - lastLiveRefreshMs >= 1500L) {
                    lastLiveRefreshMs = now
                    onFinished()
                }
            }
            if (ev.name == "localmedia.scanFinished") {
                onFinished()
                when (next.state) {
                    "done" -> app.toast(
                        "刮削完成：匹配 ${next.matched}，未识别 ${next.unmatched}",
                        ToastKind.Ok,
                    )
                    "paused" -> app.toast(
                        next.error.ifBlank { "触发风控已自动熔断暂停，已保存当前进度" },
                        ToastKind.Error,
                    )
                    "error" -> app.toast(
                        next.error.ifBlank { "扫描出现错误" },
                        ToastKind.Error,
                    )
                }
            }
        }
    }

    val showBanner = snap.isScanning ||
        (!dismissedNotice && (snap.state == "paused" || snap.state == "error" || snap.offlineRoots.isNotEmpty()))

    AnimatedVisibility(visible = showBanner, modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Sp.x16, vertical = Sp.x6)
                .lpGlass(shape = RoundedCornerShape(LpRadius.card), alpha = 0.84f, border = true)
                .padding(horizontal = Sp.x12, vertical = Sp.x10),
            verticalArrangement = Arrangement.spacedBy(Sp.x6),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Sp.x8),
            ) {
                Icon(
                    if (snap.isScanning) LpIcons.refresh else LpIcons.info,
                    null,
                    Modifier.size(17.dp),
                    tint = if (snap.state == "error" || snap.state == "paused") c.bad else c.fg,
                )
                Column(Modifier.weight(1f)) {
                    val headline = when {
                        snap.isScanning -> {
                            val counts = if (snap.totalDiscovered > 0) {
                                "${snap.scannedFiles}/${snap.totalDiscovered}"
                            } else {
                                "${snap.scannedFiles} 个文件"
                            }
                            "${scanPhaseLabel(snap.phase)} · $counts"
                        }
                        snap.offlineRoots.isNotEmpty() -> "部分目录离线（已保留现有索引）"
                        snap.state == "paused" -> "扫描已熔断暂停"
                        else -> "扫描异常"
                    }
                    Text(
                        text = headline,
                        color = c.fg,
                        style = Lp.type.meta.copy(fontWeight = FontWeight.SemiBold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val detail = when {
                        snap.isScanning && snap.currentName.isNotBlank() ->
                            "已匹配 ${snap.matched} · ${snap.currentName}"
                        snap.isScanning -> "已匹配 ${snap.matched} · 未识别 ${snap.unmatched}"
                        snap.error.isNotBlank() -> snap.error
                        else -> snap.offlineRoots.joinToString(", ")
                    }
                    if (detail.isNotBlank()) {
                        Text(
                            text = detail,
                            color = c.fg3,
                            style = Lp.type.meta,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (snap.isScanning) {
                    LpButton(
                        text = "取消",
                        onClick = {
                            scope.launch {
                                runCatching {
                                    app.call("localmedia.cancelScan", args("server_id" to serverId))
                                }.onFailure { app.report(it) }
                            }
                        },
                        kind = BtnKind.Secondary,
                    )
                } else {
                    LpButton(
                        text = "知道了",
                        onClick = { dismissedNotice = true },
                        kind = BtnKind.Secondary,
                    )
                }
            }
            if (snap.isScanning) {
                val p = snap.progress
                if (p != null) {
                    LinearProgressIndicator(
                        progress = { p },
                        modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)),
                        color = c.fg,
                        trackColor = c.s3,
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)),
                        color = c.fg,
                        trackColor = c.s3,
                    )
                }
            }
        }
    }
}

/**
 * 源刮削配置抽屉（双模式开关 + 扫描子目录 + 默认视图 + 立即扫描）。
 */
@Composable
fun SourceScrapeConfigSheet(
    serverId: String,
    serverName: String,
    onDismiss: () -> Unit,
    onSaved: () -> Unit = {},
) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val c = Lp.colors

    var loading by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var enabled by remember { mutableStateOf(false) }
    var defaultView by remember { mutableStateOf("library") }
    var selectedRoots by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var dirStack by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var dirEntries by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var dirLoading by remember { mutableStateOf(false) }
    var dirError by remember { mutableStateOf<String?>(null) }

    suspend fun loadPickerDir(dirId: String) {
        dirLoading = true
        dirError = null
        val r = runCatching {
            app.call(
                "source.listDir",
                args("server_id" to serverId, "dir_id" to dirId),
            )
        }
        r.onSuccess { res ->
            val arr = res.arr().ifEmpty {
                res.obj()?.get("entries").arr().ifEmpty { res.obj()?.get("items").arr() }
            }
            dirEntries = arr.mapNotNull { el ->
                val o = el.obj() ?: return@mapNotNull null
                if (!o.bool("is_dir")) return@mapNotNull null
                val id = o.str("id") ?: return@mapNotNull null
                val name = o.str("name") ?: id
                id to name
            }
        }.onFailure { e ->
            dirEntries = emptyList()
            dirError = (e as? CoreException)?.advice ?: e.message ?: "读取目录失败，请检查网络或登录状态"
        }
        dirLoading = false
    }

    LaunchedEffect(serverId) {
        loading = true
        val res = runCatching {
            app.call("localmedia.getSourceConfig", args("server_id" to serverId)).obj()
        }.getOrNull()
        if (res != null) {
            enabled = res.bool("enabled")
            defaultView = res.str("default_view")?.takeIf { it == "library" || it == "folder" } ?: "library"
            val namesObj = res["scan_root_names"].obj()
            selectedRoots = res.strList("scan_roots").map { id ->
                val label = namesObj?.str(id)?.takeIf { it.isNotBlank() } ?: id
                id to label
            }
        }
        loading = false
        dirStack = emptyList()
        loadPickerDir("")
    }

    fun buildRootNamesJson(): JsonObject = buildJsonObject {
        selectedRoots.forEach { (id, label) -> put(id, JsonPrimitive(label)) }
    }

    LpSheet(onDismiss = onDismiss, title = "$serverName · 刮削目录配置") {
        if (loading) {
            Skeleton(Modifier.fillMaxWidth().height(52.dp), LpRadius.card)
            Spacer(Modifier.height(Sp.x12))
            return@LpSheet
        }
        val shape = RoundedCornerShape(LpRadius.card)
        Column(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(c.s2)
                .border(Dim.hairline, c.line, shape),
        ) {
            SettingsRow(
                label = "开启刮削为媒体库",
                sub = "纯应用内只读索引，绝不向本地或网盘写入任何文件",
                switch = enabled,
                onSwitch = { enabled = it },
            )
        }
        Spacer(Modifier.height(Sp.x12))
        Dim3("默认视图")
        Spacer(Modifier.height(Sp.x6))
        Row(horizontalArrangement = Arrangement.spacedBy(Sp.x8)) {
            LpPill(
                text = "海报墙视图",
                selected = defaultView == "library",
                onClick = { defaultView = "library" },
                icon = LpIcons.grid,
            )
            LpPill(
                text = "文件夹视图",
                selected = defaultView == "folder",
                onClick = { defaultView = "folder" },
                icon = LpIcons.folder,
            )
        }
        Spacer(Modifier.height(Sp.x12))
        Dim3(
            if (selectedRoots.isEmpty()) "已选刮削目录：全部根目录（未限制）"
            else "已选刮削目录（${selectedRoots.size} 个）",
        )
        if (selectedRoots.isNotEmpty()) {
            Spacer(Modifier.height(Sp.x6))
            Column(verticalArrangement = Arrangement.spacedBy(Sp.x6)) {
                selectedRoots.forEach { (id, label) ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(LpRadius.card))
                            .background(c.s2)
                            .border(Dim.hairline, c.line, RoundedCornerShape(LpRadius.card))
                            .padding(horizontal = Sp.x12, vertical = Sp.x8),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                    ) {
                        Body(label, Modifier.weight(1f), maxLines = 1)
                        LpButton(
                            text = "移除",
                            onClick = { selectedRoots = selectedRoots.filterNot { it.first == id } },
                            kind = BtnKind.Secondary,
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(Sp.x12))
        Column(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(c.s2)
                .border(Dim.hairline, c.line, shape)
                .padding(Sp.x10),
            verticalArrangement = Arrangement.spacedBy(Sp.x8),
        ) {
            // 可点击层级面包屑
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Sp.x6),
            ) {
                LpPill(
                    text = "根目录",
                    selected = dirStack.isEmpty(),
                    onClick = {
                        if (dirStack.isNotEmpty()) {
                            dirStack = emptyList()
                            scope.launch { loadPickerDir("") }
                        }
                    },
                )
                dirStack.forEachIndexed { idx, (id, name) ->
                    Text("›", color = c.fg3, style = Lp.type.meta)
                    LpPill(
                        text = name,
                        selected = idx == dirStack.lastIndex,
                        onClick = {
                            if (idx != dirStack.lastIndex) {
                                val next = dirStack.take(idx + 1)
                                dirStack = next
                                scope.launch { loadPickerDir(id) }
                            }
                        },
                    )
                }
            }
            if (dirStack.isNotEmpty()) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                ) {
                    LpButton(
                        text = "上一级",
                        onClick = {
                            val next = dirStack.dropLast(1)
                            dirStack = next
                            scope.launch { loadPickerDir(next.lastOrNull()?.first ?: "") }
                        },
                        kind = BtnKind.Secondary,
                    )
                    val curId = dirStack.last().first
                    val curSelected = selectedRoots.any { it.first == curId }
                    LpButton(
                        text = if (curSelected) "✓ 已选当前目录" else "+ 选中当前目录",
                        onClick = {
                            val curLabel = dirStack.joinToString(" / ") { it.second }
                            if (!curSelected) {
                                selectedRoots = selectedRoots + (curId to curLabel)
                            }
                        },
                        kind = BtnKind.Secondary,
                    )
                }
            }
            when {
                dirLoading -> Column(verticalArrangement = Arrangement.spacedBy(Sp.x6)) {
                    repeat(3) { Skeleton(Modifier.fillMaxWidth().height(40.dp), LpRadius.card) }
                }
                dirError != null -> Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(LpRadius.card))
                        .background(c.badDim)
                        .border(Dim.hairline, c.bad.copy(alpha = 0.45f), RoundedCornerShape(LpRadius.card))
                        .padding(horizontal = Sp.x10, vertical = Sp.x8),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                ) {
                    Text(
                        text = dirError!!,
                        color = c.bad,
                        style = Lp.type.meta,
                        modifier = Modifier.weight(1f),
                    )
                    LpButton(
                        text = "重试",
                        onClick = { scope.launch { loadPickerDir(dirStack.lastOrNull()?.first ?: "") } },
                        kind = BtnKind.Secondary,
                    )
                }
                dirEntries.isEmpty() -> Dim3("当前目录下没有子文件夹")
                else -> LazyColumn(
                    Modifier.fillMaxWidth().heightIn(max = 200.dp),
                    verticalArrangement = Arrangement.spacedBy(Sp.x6),
                ) {
                    items(dirEntries, key = { it.first }) { (id, name) ->
                        val isPicked = selectedRoots.any { it.first == id }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(LpRadius.card))
                                .background(c.s1)
                                .padding(horizontal = Sp.x10, vertical = Sp.x8),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                        ) {
                            Icon(LpIcons.folder, null, Modifier.size(16.dp), tint = if (isPicked) c.gold else c.fg2)
                            Body(name, Modifier.weight(1f), maxLines = 1)
                            LpButton(
                                text = "进入",
                                onClick = {
                                    val next = dirStack + (id to name)
                                    dirStack = next
                                    scope.launch { loadPickerDir(id) }
                                },
                                kind = BtnKind.Secondary,
                            )
                            LpButton(
                                text = if (isPicked) "已选" else "+ 选择",
                                onClick = {
                                    if (isPicked) {
                                        selectedRoots = selectedRoots.filterNot { it.first == id }
                                    } else {
                                        val label = if (dirStack.isEmpty()) name
                                        else dirStack.joinToString(" / ") { it.second } + " / " + name
                                        selectedRoots = selectedRoots + (id to label)
                                    }
                                },
                                kind = BtnKind.Secondary,
                            )
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(Sp.x16))
        Row(horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
            LpButton(
                text = "保存",
                onClick = {
                    saving = true
                    scope.launch {
                        runCatching {
                            app.call(
                                "localmedia.setSourceConfig",
                                args(
                                    "server_id" to serverId,
                                    "enabled" to enabled,
                                    "default_view" to defaultView,
                                    "scan_roots" to jsonArrayOf(selectedRoots.map { it.first }),
                                    "scan_root_names" to buildRootNamesJson(),
                                ),
                            )
                        }.onSuccess {
                            app.toast("刮削配置已保存", ToastKind.Ok)
                            onSaved()
                            onDismiss()
                        }.onFailure { app.report(it) }
                        saving = false
                    }
                },
                m = Modifier.weight(1f),
                kind = BtnKind.Secondary,
                enabled = !saving,
            )
            PrimaryButton(
                text = "保存并扫描",
                onClick = {
                    saving = true
                    scope.launch {
                        runCatching {
                            app.call(
                                "localmedia.setSourceConfig",
                                args(
                                    "server_id" to serverId,
                                    "enabled" to true,
                                    "default_view" to defaultView,
                                    "scan_roots" to jsonArrayOf(selectedRoots.map { it.first }),
                                    "scan_root_names" to buildRootNamesJson(),
                                ),
                            )
                            app.call("localmedia.scan", args("server_id" to serverId))
                        }.onSuccess {
                            app.toast("已开始后台刮削扫描", ToastKind.Ok)
                            onSaved()
                            onDismiss()
                        }.onFailure { app.report(it) }
                        saving = false
                    }
                },
                m = Modifier.weight(1f),
                loading = saving,
            )
        }
        Spacer(Modifier.height(Sp.x8))
    }
}

data class UnmatchedEntry(
    val fileId: String,
    val fileName: String,
    val relPath: String,
    val sizeBytes: Long,
)

/**
 * 未识别文件列表 BottomSheet（`localmedia.unmatched`）。
 */
@Composable
fun UnmatchedSheet(
    serverId: String,
    onDismiss: () -> Unit,
    onPickForRematch: (UnmatchedEntry) -> Unit,
) {
    val app = LocalApp.current
    val c = Lp.colors

    var loading by remember { mutableStateOf(true) }
    var items by remember { mutableStateOf<List<UnmatchedEntry>>(emptyList()) }
    var total by remember { mutableStateOf(0) }

    LaunchedEffect(serverId) {
        loading = true
        val res = runCatching {
            app.call(
                "localmedia.unmatched",
                args("server_id" to serverId, "start" to 0, "limit" to 200),
            ).obj()
        }.getOrNull()
        total = (res.long("total") ?: 0L).toInt()
        items = res?.get("items").arr().mapNotNull { el ->
            val o = el.obj() ?: return@mapNotNull null
            val fid = o.str("file_id") ?: return@mapNotNull null
            UnmatchedEntry(
                fileId = fid,
                fileName = o.str("file_name")?.takeIf { it.isNotBlank() } ?: fid,
                relPath = o.str("rel_path").orEmpty(),
                sizeBytes = o.long("size_bytes") ?: 0L,
            )
        }
        loading = false
    }

    LpSheet(onDismiss = onDismiss, title = "未识别（$total）") {
        when {
            loading -> Column(verticalArrangement = Arrangement.spacedBy(Sp.x8)) {
                repeat(4) { Skeleton(Modifier.fillMaxWidth().height(54.dp), LpRadius.card) }
            }
            items.isEmpty() -> {
                Dim3("当前没有未识别的视频文件。")
                Spacer(Modifier.height(Sp.x12))
            }
            else -> {
                Dim3("点按任意条目进行手动重新识别（TMDB 绑定）", Modifier.padding(bottom = Sp.x10))
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(Sp.x8),
                ) {
                    items(items, key = { it.fileId }) { entry ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(LpRadius.card))
                                .background(c.s2)
                                .border(Dim.hairline, c.line, RoundedCornerShape(LpRadius.card))
                                .pressable({ onPickForRematch(entry) })
                                .padding(horizontal = Sp.x12, vertical = Sp.x10),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(LpIcons.file, null, Modifier.size(18.dp), tint = c.fg2)
                            Spacer(Modifier.width(Sp.x10))
                            Column(Modifier.weight(1f)) {
                                Body(entry.fileName, maxLines = 2)
                                val sub = buildList {
                                    if (entry.relPath.isNotBlank()) add(entry.relPath)
                                    fmtSize(entry.sizeBytes)?.let { add(it) }
                                }.joinToString(" · ")
                                if (sub.isNotBlank()) {
                                    Dim3(sub, maxLines = 1, m = Modifier.padding(top = Sp.x2))
                                }
                            }
                            Icon(LpIcons.chevR, null, Modifier.size(16.dp), tint = c.fg3)
                        }
                    }
                }
                Spacer(Modifier.height(Sp.x8))
            }
        }
    }
}

private data class MatchCandidateItem(
    val tmdbId: Long,
    val mediaType: String,
    val title: String,
    val originalTitle: String,
    val year: Int,
    val overview: String,
    val posterUrl: String?,
    val rating: Double,
)

/**
 * 半屏「重新识别」搜索绑定 BottomSheet（LOCAL-SCRAPER-SPEC §10.2）：
 * - 调用 `localmedia.searchMatch` 搜索 TMDB 候选；
 * - 点选候选调用 `localmedia.applyMatch` 绑定并刷新媒体库/详情。
 */
@Composable
fun RematchSheet(
    serverId: String,
    targetId: String = "",
    fileIds: List<String> = emptyList(),
    initialQuery: String = "",
    initialMediaType: String = "all",
    onDismiss: () -> Unit,
    onApplied: (newItemId: String) -> Unit = {},
) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val c = Lp.colors

    var query by remember(initialQuery) { mutableStateOf(cleanQueryHint(initialQuery)) }
    var mediaType by remember(initialMediaType) { mutableStateOf(initialMediaType) }
    var yearText by remember { mutableStateOf("") }
    var seasonText by remember { mutableStateOf("") }
    var episodeText by remember { mutableStateOf("") }

    var searching by remember { mutableStateOf(false) }
    var applying by remember { mutableStateOf(false) }
    var candidates by remember { mutableStateOf<List<MatchCandidateItem>>(emptyList()) }
    var err by remember { mutableStateOf<String?>(null) }

    fun doSearch() {
        val q = query.trim()
        if (q.isBlank()) return
        searching = true
        err = null
        scope.launch {
            runCatching {
                val a = buildMap<String, Any> {
                    put("query", q)
                    if (mediaType != "all") put("media_type", mediaType)
                    yearText.trim().toIntOrNull()?.takeIf { it > 1800 }?.let { put("year", it) }
                }
                app.call("localmedia.searchMatch", args(*a.toList().toTypedArray())).obj()
            }.onSuccess { res ->
                candidates = res?.get("candidates").arr().mapNotNull { el ->
                    val o = el.obj() ?: return@mapNotNull null
                    val tid = o.long("tmdb_id") ?: return@mapNotNull null
                    MatchCandidateItem(
                        tmdbId = tid,
                        mediaType = o.str("media_type").orEmpty().ifBlank { "movie" },
                        title = o.str("title").orEmpty().ifBlank { "TMDB #$tid" },
                        originalTitle = o.str("original_title").orEmpty(),
                        year = (o.long("year") ?: 0L).toInt(),
                        overview = o.str("overview").orEmpty(),
                        posterUrl = o.str("poster_url")?.takeIf { it.isNotBlank() },
                        rating = o.dbl("rating") ?: 0.0,
                    )
                }
                if (candidates.isEmpty()) err = "没有找到匹配的 TMDB 条目，请换个关键词试试"
            }.onFailure { e ->
                err = (e as? CoreException)?.advice ?: e.message ?: "搜索失败"
            }
            searching = false
        }
    }

    LaunchedEffect(initialQuery) {
        if (query.isNotBlank()) doSearch()
    }

    LpSheet(onDismiss = onDismiss, title = "重新识别") {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Sp.x8),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.weight(1f)) {
                LpField(
                    value = query,
                    onChange = { query = it },
                    placeholder = "输入片名或关键词",
                )
            }
            LpButton(
                text = "搜索",
                onClick = { doSearch() },
                enabled = !searching && query.isNotBlank(),
            )
        }
        Spacer(Modifier.height(Sp.x8))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(Sp.x8),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            listOf("all" to "全部", "movie" to "电影", "tv" to "剧集").forEach { (k, label) ->
                LpPill(text = label, selected = mediaType == k, onClick = { mediaType = k })
            }
        }
        if (mediaType == "tv" || fileIds.isNotEmpty()) {
            Spacer(Modifier.height(Sp.x8))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Sp.x8),
            ) {
                Box(Modifier.weight(1f)) {
                    LpField(yearText, { yearText = it }, "年份（可选）")
                }
                if (mediaType != "movie") {
                    Box(Modifier.weight(1f)) {
                        LpField(seasonText, { seasonText = it }, "季号（可选）")
                    }
                    Box(Modifier.weight(1f)) {
                        LpField(episodeText, { episodeText = it }, "集号（可选）")
                    }
                }
            }
        }
        Spacer(Modifier.height(Sp.x10))

        when {
            searching -> Column(verticalArrangement = Arrangement.spacedBy(Sp.x8)) {
                repeat(3) { Skeleton(Modifier.fillMaxWidth().height(72.dp), LpRadius.card) }
            }
            err != null -> Text(err!!, color = c.fg3, style = Lp.type.meta)
            else -> LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                verticalArrangement = Arrangement.spacedBy(Sp.x8),
            ) {
                items(candidates, key = { "${it.mediaType}:${it.tmdbId}" }) { cand ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(LpRadius.card))
                            .background(c.s2)
                            .border(Dim.hairline, c.line, RoundedCornerShape(LpRadius.card))
                            .pressable(
                                onClick = {
                                    applying = true
                                    scope.launch {
                                        runCatching {
                                            val a = buildMap<String, Any> {
                                                put("server_id", serverId)
                                                if (targetId.isNotBlank()) put("target_id", targetId)
                                                if (fileIds.isNotEmpty()) put("file_ids", jsonArrayOf(fileIds))
                                                put("media_type", cand.mediaType)
                                                put("tmdb_id", cand.tmdbId)
                                                seasonText.trim().toIntOrNull()?.takeIf { it > 0 }?.let { put("season", it) }
                                                episodeText.trim().toIntOrNull()?.takeIf { it > 0 }?.let { put("episode", it) }
                                            }
                                            app.call("localmedia.applyMatch", args(*a.toList().toTypedArray())).obj()
                                        }.onSuccess { res ->
                                            val newId = res.str("new_item_id").orEmpty()
                                            app.toast("已重新绑定为「${cand.title}」", ToastKind.Ok)
                                            onApplied(newId)
                                            onDismiss()
                                        }.onFailure { app.report(it) }
                                        applying = false
                                    }
                                },
                                enabled = !applying,
                            )
                            .padding(Sp.x10),
                        horizontalArrangement = Arrangement.spacedBy(Sp.x10),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier
                                .width(44.dp)
                                .aspectRatio(2f / 3f)
                                .clip(RoundedCornerShape(LpRadius.tag))
                                .background(c.s3),
                        ) {
                            NetImage(
                                url = app.proxiedImage(cand.posterUrl, 180),
                                desc = cand.title,
                                m = Modifier.matchParentSize(),
                            )
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Sp.x2)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(Sp.x6),
                            ) {
                                Text(
                                    text = cand.title,
                                    color = c.fg,
                                    style = Lp.type.body.copy(fontWeight = FontWeight.Medium),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                LpTag(if (cand.mediaType == "tv") "剧集" else "电影")
                            }
                            val meta = buildList {
                                if (cand.year > 0) add(cand.year.toString())
                                if (cand.rating > 0) add("★ %.1f".format(cand.rating))
                                if (cand.originalTitle.isNotBlank() && cand.originalTitle != cand.title) {
                                    add(cand.originalTitle)
                                }
                            }.joinToString(" · ")
                            if (meta.isNotBlank()) Dim3(meta, maxLines = 1)
                            if (cand.overview.isNotBlank()) {
                                Dim3(cand.overview, maxLines = 2)
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(Sp.x8))
    }
}

private fun cleanQueryHint(raw: String): String {
    val noExt = raw.substringBeforeLast('.')
    return noExt
        .replace(Regex("""\[[^\]]*]"""), " ")
        .replace(Regex("""【[^】]*】"""), " ")
        .replace(Regex("""(?i)\b(2160p|1080p|720p|4k|hdr|dv|x264|x265|hevc|web-?dl|bluray|remux)\b.*"""), "")
        .replace(Regex("""[._]+"""), " ")
        .trim()
        .ifBlank { noExt.trim() }
}

/**
 * 设置页 · 刮削与 AI 面板（LOCAL-SCRAPER-SPEC §10.2）：
 * - 扫描并发线程数（2~12，默认 2）
 * - AI 识别模式（off / fallback / always）与可选模型覆写
 * - 云端规则包版本、自定义规则地址与手动刷新（localmedia.refreshRules）
 */
@Composable
internal fun ScraperSettingsPanel() {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val c = Lp.colors

    var loading by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var refreshingRules by remember { mutableStateOf(false) }

    var threads by remember { mutableStateOf(2) }
    var aiMode by remember { mutableStateOf("fallback") }
    var aiModelOverride by remember { mutableStateOf("") }
    var rulesUrl by remember { mutableStateOf("") }
    var rulesVersion by remember { mutableStateOf("") }
    var rulesUpdatedAt by remember { mutableStateOf(0L) }
    var showAiPicker by remember { mutableStateOf(false) }

    fun applySettingsObj(o: JsonObject?) {
        if (o == null) return
        threads = (o.long("threads") ?: 2L).toInt().coerceIn(2, 12)
        aiMode = o.str("ai_mode")?.takeIf { it in listOf("off", "fallback", "always") } ?: "fallback"
        aiModelOverride = o.str("ai_model_override").orEmpty()
        rulesUrl = o.str("rules_url").orEmpty()
        rulesVersion = o.str("rules_version").orEmpty()
        rulesUpdatedAt = o.long("rules_updated_at") ?: 0L
    }

    LaunchedEffect(Unit) {
        loading = true
        applySettingsObj(runCatching { app.call("localmedia.getSettings") }.getOrNull().obj())
        loading = false
    }

    fun saveSettings(
        newThreads: Int = threads,
        newAiMode: String = aiMode,
        newModel: String = aiModelOverride,
        newRulesUrl: String = rulesUrl,
        toastOk: Boolean = true,
    ) {
        saving = true
        scope.launch {
            runCatching {
                app.call(
                    "localmedia.setSettings",
                    args(
                        "threads" to newThreads.coerceIn(2, 12),
                        "ai_mode" to newAiMode,
                        "ai_model_override" to newModel.trim(),
                        "rules_url" to newRulesUrl.trim(),
                    ),
                ).obj()
            }.onSuccess { res ->
                applySettingsObj(res)
                if (toastOk) app.toast("刮削设置已保存", ToastKind.Ok)
            }.onFailure { app.report(it) }
            saving = false
        }
    }

    val aiModeOptions = listOf(
        "off" to "关闭（仅规则 + TMDB）",
        "fallback" to "兜底（推荐，低置信度时调用）",
        "always" to "总是使用 AI 语义清洗",
    )
    val aiModeLabel = aiModeOptions.firstOrNull { it.first == aiMode }?.second ?: aiMode

    if (loading) {
        Column(Modifier.padding(Sp.x16), verticalArrangement = Arrangement.spacedBy(Sp.x10)) {
            repeat(3) { Skeleton(Modifier.fillMaxWidth().height(56.dp), LpRadius.panel) }
        }
        return
    }

    GroupLabel("扫描与风控并发")
    SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
        StepperRow(
            label = "扫描并发线程数",
            sub = if (threads > 4) "线程超过 4 可能增加 115 等网盘风控概率，建议保持 2~4" else "默认 2 线程，支持 2~12 调节",
            value = threads.toDouble(),
            min = 2.0,
            max = 12.0,
            step = 1.0,
            fmt = { "${it.toInt()} 线程" },
            onChange = { v ->
                val next = v.toInt().coerceIn(2, 12)
                threads = next
                saveSettings(newThreads = next, toastOk = false)
            },
        )
    }

    GroupLabel("AI 语义识别")
    SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
        SettingsRow(
            label = "AI 识别模式",
            sub = "复用翻译设置中的 LLM 服务商与 API Key，仅做路径清洗，元数据仍以 TMDB 为准",
            value = aiModeLabel,
            arrow = true,
            onClick = { showAiPicker = true },
        )
        InsetHairline()
        Column(
            Modifier.fillMaxWidth().padding(Sp.x16),
            verticalArrangement = Arrangement.spacedBy(Sp.x10),
        ) {
            LpField(
                value = aiModelOverride,
                onChange = { aiModelOverride = it },
                placeholder = "留空则复用翻译模型（推荐 deepseek-chat / gpt-4o-mini）",
                label = "AI 模型覆写（可选）",
            )
            LpButton(
                text = if (saving) "保存中…" else "保存 AI 模型配置",
                onClick = { saveSettings() },
                kind = BtnKind.Secondary,
                enabled = !saving,
            )
        }
    }

    GroupLabel("云端规则包")
    SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
        SettingsRow(
            label = "当前规则包版本",
            sub = if (rulesUpdatedAt > 0L) "已启用云端规则热更新" else "当前使用内置基线规则",
            value = rulesVersion.ifBlank { "内置基线" },
            numericValue = true,
            arrow = false,
        )
        InsetHairline()
        Column(
            Modifier.fillMaxWidth().padding(Sp.x16),
            verticalArrangement = Arrangement.spacedBy(Sp.x10),
        ) {
            LpField(
                value = rulesUrl,
                onChange = { rulesUrl = it },
                placeholder = "留空使用默认云端规则地址",
                label = "自定义规则包 URL（可选）",
            )
            Row(horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
                LpButton(
                    text = "保存地址",
                    onClick = { saveSettings() },
                    m = Modifier.weight(1f),
                    kind = BtnKind.Secondary,
                    enabled = !saving,
                )
                PrimaryButton(
                    text = "更新规则包",
                    onClick = {
                        refreshingRules = true
                        scope.launch {
                            runCatching { app.call("localmedia.refreshRules").obj() }
                                .onSuccess { res ->
                                    val ver = res.str("version").orEmpty()
                                    val updated = res.bool("updated")
                                    if (ver.isNotBlank()) rulesVersion = ver
                                    app.toast(
                                        if (updated) "规则包已更新至 $ver" else "已是最新规则包 ($ver)",
                                        ToastKind.Ok,
                                    )
                                }
                                .onFailure { app.report(it) }
                            refreshingRules = false
                        }
                    },
                    m = Modifier.weight(1f),
                    loading = refreshingRules,
                )
            }
        }
    }

    if (showAiPicker) {
        OptionPickerSheet(
            title = "AI 识别模式",
            options = aiModeOptions.map { it.second },
            current = aiModeLabel,
            onDismiss = { showAiPicker = false },
            onPick = { pickedLabel ->
                val pickedKey = aiModeOptions.firstOrNull { it.second == pickedLabel }?.first ?: "fallback"
                aiMode = pickedKey
                saveSettings(newAiMode = pickedKey)
            },
        )
    }
}
