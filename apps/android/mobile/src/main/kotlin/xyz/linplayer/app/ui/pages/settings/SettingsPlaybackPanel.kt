package xyz.linplayer.app.ui.pages

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.UiPrefs
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.data.strList
import xyz.linplayer.app.ui.components.BtnKind
import xyz.linplayer.app.ui.components.LpButton
import xyz.linplayer.app.ui.components.StepperRow
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.Sp

// ---------------------------------------------------------------- 播放（内核解码 + 跳过片头尾 + 网络加载 + mpv 配置）

@Composable
internal fun PlayerPrefsPanel(
    onOpenOnlineSubtitles: () -> Unit = {},
) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    val session by app.session.collectAsStateWithLifecycle()

    // 播放偏好
    var prefs by remember { mutableStateOf<JsonObject?>(null) }
    var pickEngine by remember { mutableStateOf(false) }
    var pickHwdec by remember { mutableStateOf(false) }

    // 网络加载（多线程预取）
    var prefetchLoaded by remember { mutableStateOf(false) }
    var prefetchServers by remember { mutableStateOf<List<String>>(emptyList()) }
    var prefetchLines by remember { mutableStateOf<List<String>>(emptyList()) }
    var activeLineUrl by remember { mutableStateOf<String?>(null) }
    var activeLineEnabled by remember { mutableStateOf(false) }
    var prefetchThreads by remember { mutableStateOf(2.0) }
    var prefetchCacheBytes by remember { mutableStateOf(256L shl 20) }

    // mpv.conf
    var mpvConf by remember { mutableStateOf<JsonObject?>(null) }

    LaunchedEffect(Unit) {
        launch { prefs = runCatching { app.call("player.getPlaybackPrefs") }.getOrNull().obj() }
        launch {
            val o = runCatching { app.call("prefs.getPrefetchSettings") }.getOrNull().obj()
            prefetchServers = o.strList("servers")
            prefetchLines = o.strList("lines")
            val activeLine = o?.get("all_lines").arr()
                .mapNotNull { it.obj() }
                .firstOrNull { it.bool("active") }
            activeLineUrl = activeLine?.str("line_url")?.takeIf { it.isNotBlank() }
            activeLineEnabled = activeLine?.bool("enabled") ?: false
            prefetchThreads = (o.long("threads") ?: 2L).toDouble()
            val cb = o.long("cache_bytes") ?: 0L
            if (cb > 0L) prefetchCacheBytes = cb
            prefetchLoaded = true
        }
        launch { mpvConf = runCatching { app.call("player.getMpvConf") }.getOrNull().obj() }
    }

    fun flip(key: String, v: Boolean) {
        val before = prefs
        prefs = patch(before, key, JsonPrimitive(v))
        scope.launch {
            runCatching { app.call("player.setPlaybackPrefs", args(key to v)) }
                .onSuccess { r -> r.obj()?.let { prefs = it } }
                .onFailure { prefs = before; app.report(it) }
        }
    }

    fun pick(key: String, v: String) {
        val before = prefs
        prefs = patch(before, key, JsonPrimitive(v))
        scope.launch {
            runCatching { app.call("player.setPlaybackPrefs", args(key to v)) }
                .onSuccess { r -> r.obj()?.let { prefs = it } }
                .onFailure { prefs = before; app.report(it) }
        }
    }

    suspend fun pushPrefetch(
        newServers: List<String>,
        newLines: List<String>,
        newThreads: Int,
        sendLines: Boolean,
    ) {
        val body = buildMap<String, kotlinx.serialization.json.JsonElement> {
            put("servers", JsonArray(newServers.map { JsonPrimitive(it) }))
            if (sendLines) {
                put("lines", JsonArray(newLines.map { JsonPrimitive(it) }))
            }
            put("threads", JsonPrimitive(newThreads))
            put("cache_bytes", JsonPrimitive(prefetchCacheBytes.coerceAtLeast(64L shl 20)))
        }
        app.call("prefs.setPrefetchSettings", JsonObject(mapOf("settings" to JsonObject(body))))
    }

    suspend fun pushMpvConf(body: String) {
        runCatching { app.call("player.setMpvConf", args("text" to body)) }
            .onSuccess { r -> mpvConf = r.obj() }
            .onFailure { app.report(it) }
    }

    val pickMpvFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val body = withContext(Dispatchers.IO) {
                runCatching {
                    ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
                }.getOrNull()
            }
            if (body == null || body.size > (256 shl 10)) {
                app.toast("这个文件读不了，或者根本不是配置文件", ToastKind.Error)
                return@launch
            }
            pushMpvConf(String(body, Charsets.UTF_8))
            app.toast("已导入，重启应用后生效", ToastKind.Ok)
        }
    }

    val shortEngine = if (UiPrefs.engine.value == "exo") "ExoPlayer" else "mpv"
    val longEngine = if (shortEngine == "mpv") "ExoPlayer" else "mpv"
    val hwdecLabel = if (prefs.str("hwdec") == "no") "关闭" else "自动"
    val curServer = session?.server
    val prefetchOn = if (activeLineUrl != null) activeLineEnabled else (curServer != null && curServer in prefetchServers)
    val mpvText = mpvConf.str("text").orEmpty()
    val mpvActive = mpvConf.bool("active")

    Column {
        GroupLabel("内核与解码")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "播放键短按内核",
                sub = "长按播放键自动使用 $longEngine",
                value = shortEngine,
                arrow = true,
                onClick = { pickEngine = true },
            )
            InsetHairline()
            SettingsRow(
                label = "硬件解码",
                sub = "少数机型花屏或绿屏时可关闭",
                value = hwdecLabel,
                arrow = true,
                onClick = { pickHwdec = true },
            )
            InsetHairline()
            SettingsRow(
                label = "杜比视界自动软解",
                sub = "DoVi 片源走硬解偏色时自动切软解",
                switch = prefs.bool("dolby_auto_sw"),
                onSwitch = { flip("dolby_auto_sw", it) },
            )
        }

        OnlineSubtitlesSettingsEntryCard(onClick = onOpenOnlineSubtitles)

        ArnetSettingsSection()

        GroupLabel("跳过片头片尾")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "跳过片头",
                switch = prefs.bool("skip_intro"),
                onSwitch = { flip("skip_intro", it) },
            )
            InsetHairline()
            SettingsRow(
                label = "跳过片尾",
                switch = prefs.bool("skip_outro"),
                onSwitch = { flip("skip_outro", it) },
            )
            InsetHairline()
            SettingsRow(
                label = "到了就自动跳",
                sub = "关闭时仅弹出「跳过」按钮由你确认",
                switch = prefs.bool("skip_auto"),
                onSwitch = { flip("skip_auto", it) },
            )
        }

        GroupLabel("网络加载")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "对当前服务器开启多线程加载",
                sub = "收益取决于服务端是否允许并发连接",
                switch = prefetchOn,
                onSwitch = { v ->
                    if (!prefetchLoaded) return@SettingsRow
                    val srv = curServer
                    val line = activeLineUrl
                    if (srv == null && line == null) return@SettingsRow
                    val oldServers = prefetchServers
                    val oldLines = prefetchLines
                    val oldEnabled = activeLineEnabled
                    val nextServers = if (srv != null) {
                        if (v) (prefetchServers + srv).distinct() else prefetchServers - srv
                    } else prefetchServers
                    val touchLines = line != null && (prefetchLines.isNotEmpty() || !v)
                    val nextLines = if (touchLines) {
                        if (v) (prefetchLines + line).distinct() else prefetchLines - line
                    } else prefetchLines
                    prefetchServers = nextServers
                    prefetchLines = nextLines
                    activeLineEnabled = v
                    scope.launch {
                        runCatching {
                            pushPrefetch(nextServers, nextLines, prefetchThreads.toInt(), sendLines = touchLines)
                        }.onFailure {
                            prefetchServers = oldServers
                            prefetchLines = oldLines
                            activeLineEnabled = oldEnabled
                            app.report(it)
                        }
                    }
                },
            )
            InsetHairline()
            StepperRow(
                "并发连接数",
                prefetchThreads,
                2.0,
                4.0,
                1.0,
                { v ->
                    if (!prefetchLoaded) return@StepperRow
                    val before = prefetchThreads
                    prefetchThreads = v
                    scope.launch {
                        runCatching {
                            pushPrefetch(prefetchServers, prefetchLines, v.toInt(), sendLines = prefetchLines.isNotEmpty())
                        }.onFailure { prefetchThreads = before; app.report(it) }
                    }
                },
                sub = "支持 2~4，越界核心层会拒绝并回滚",
                fmt = { it.toInt().toString() },
            )
        }

        GroupLabel("高级 · mpv 配置")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "当前配置",
                value = if (mpvActive) "${mpvText.lineSequence().count()} 行" else "未导入",
                numericValue = mpvActive,
                arrow = false,
            )
            InsetHairline()
            SettingsRow(
                label = "导入 mpv.conf",
                sub = "仅对 mpv 内核有效，重启应用后生效",
                arrow = true,
                onClick = { pickMpvFile.launch(arrayOf("*/*")) },
            )
            if (mpvActive) {
                InsetHairline()
                SettingsRow(
                    label = "清除配置",
                    sub = "恢复出厂默认参数，重启应用后生效",
                    arrow = false,
                    danger = true,
                    onClick = { scope.launch { pushMpvConf("") } },
                )
            }
        }
        if (mpvActive && mpvText.isNotBlank()) {
            Spacer(Modifier.height(Sp.x10))
            SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
                Text(
                    mpvText.lineSequence().take(20).joinToString("\n"),
                    Modifier.padding(Sp.x12),
                    color = Lp.colors.fg2,
                    fontSize = 12.sp,
                )
            }
        }
    }

    if (pickEngine) {
        OptionPickerSheet(
            title = "播放键短按内核",
            options = listOf("mpv", "ExoPlayer"),
            current = shortEngine,
            onDismiss = { pickEngine = false },
            onPick = { v -> UiPrefs.setEngine(ctx, if (v == "ExoPlayer") "exo" else "mpv") },
        )
    }
    if (pickHwdec) {
        OptionPickerSheet(
            title = "硬件解码",
            options = listOf("自动", "关闭"),
            current = hwdecLabel,
            onDismiss = { pickHwdec = false },
            onPick = { v -> pick("hwdec", if (v == "关闭") "no" else "auto-safe") },
        )
    }
}

private fun patch(o: JsonObject?, key: String, v: JsonPrimitive): JsonObject =
    JsonObject((o ?: JsonObject(emptyMap())).toMutableMap().apply { put(key, v) })

@Composable
private fun ArnetSettingsSection() {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val c = Lp.colors

    var state by remember { mutableStateOf<ArnetStateSnapshot?>(null) }
    var advancedExpanded by remember { mutableStateOf(false) }

    suspend fun reload() {
        val raw = runCatching { app.call("player.arnetState") }.getOrNull().obj()
        parseArnetState(raw)?.let { state = it }
    }

    LaunchedEffect(Unit) {
        reload()
    }

    LaunchedEffect(Unit) {
        app.core.events.collect { ev ->
            if (ev.name != "player.arnetProgress") return@collect
            val progress = parseArnetProgress(ev.data.obj()) ?: return@collect
            state = state?.applyProgress(progress)
            when (progress.stage) {
                "ready" -> {
                    val label = state?.levels?.firstOrNull { it.id == progress.level }?.name ?: progress.level
                    app.toast("$label 已就绪", ToastKind.Ok)
                    reload()
                }
                "failed" -> {
                    if (progress.message.isNotBlank()) {
                        app.toast(progress.message, ToastKind.Error)
                    }
                    reload()
                }
            }
        }
    }

    val snap = state ?: return
    if (snap.levels.isEmpty()) return

    fun prepare(levelId: String) {
        scope.launch {
            runCatching { app.call("player.arnetPrepare", args("level" to levelId)) }
                .onSuccess {
                    state = state?.copy(
                        busy = true,
                        levels = state?.levels.orEmpty().map {
                            if (it.id == levelId && !it.isReady) {
                                it.copy(status = "downloading", error = "", progressMessage = "准备下载…")
                            } else it
                        },
                    )
                }
                .onFailure { app.report(it) }
        }
    }

    fun selectLevel(levelId: String) {
        scope.launch {
            runCatching {
                val r = app.call("player.setShaderLevel", args("level" to levelId)).obj()
                if (r.bool("reverted")) {
                    app.toast(r.str("note") ?: "这档在这台机器上跑不起来", ToastKind.Error)
                } else {
                    app.toast(if (levelId == "off") "已关闭默认超分" else "已设为默认超分", ToastKind.Ok)
                }
            }.onFailure { app.report(it) }
            reload()
        }
    }

    fun removeLevel(levelId: String) {
        scope.launch {
            runCatching { app.call("player.arnetRemove", args("level" to levelId)) }
                .onSuccess { app.toast("已删除本地超分模型", ToastKind.Ok) }
                .onFailure { app.report(it) }
            reload()
        }
    }

    GroupLabel("ARNet 轻量超分")
    SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
        Text(
            text = "仅对 mpv 内核有效 · 下载就绪后在播放页画质面板随时切换（Anime4K 已内置）",
            color = c.fg3,
            style = Lp.type.meta,
            modifier = Modifier.padding(horizontal = Sp.x16, vertical = Sp.x12),
        )
        snap.defaultLevels.forEachIndexed { idx, item ->
            InsetHairline()
            ArnetLevelMobileRow(
                item = item,
                globalBusy = snap.busy,
                onPrepare = { prepare(item.id) },
                onSelect = { selectLevel(if (item.selected) "off" else item.id) },
                onRemove = { removeLevel(item.id) },
            )
        }
        if (snap.advancedLevels.isNotEmpty()) {
            InsetHairline()
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .pressable(onClick = { advancedExpanded = !advancedExpanded })
                    .padding(horizontal = Sp.x16, vertical = Sp.x8),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("高级设置 · 老番线条修复", color = c.fg, style = Lp.type.body)
                    Text(
                        "面向 480p/720p 或线条模糊的老番片源",
                        color = c.fg3,
                        style = Lp.type.meta,
                        modifier = Modifier.padding(top = Sp.x2),
                    )
                }
                Text(
                    if (advancedExpanded) "收起" else "展开",
                    color = c.fg2,
                    style = Lp.type.meta,
                    modifier = Modifier.padding(end = Sp.x6),
                )
                Icon(
                    if (advancedExpanded) LpIcons.chevD else LpIcons.chevR,
                    null,
                    Modifier.size(16.dp),
                    tint = c.fg3,
                )
            }
            if (advancedExpanded) {
                snap.advancedLevels.forEach { item ->
                    InsetHairline()
                    ArnetLevelMobileRow(
                        item = item,
                        globalBusy = snap.busy,
                        onPrepare = { prepare(item.id) },
                        onSelect = { selectLevel(if (item.selected) "off" else item.id) },
                        onRemove = { removeLevel(item.id) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ArnetLevelMobileRow(
    item: ArnetLevelItem,
    globalBusy: Boolean,
    onPrepare: () -> Unit,
    onSelect: () -> Unit,
    onRemove: () -> Unit,
) {
    val c = Lp.colors
    val sizeText = formatArnetBytes(item.bytes)
    val subLine = listOf(item.subtitle, sizeText).filter { it.isNotBlank() }.joinToString(" · ")
    val statusText = arnetStatusLabel(item)
    val statusColor = when {
        item.isReady && item.selected -> c.ok
        item.isReady -> c.fg
        item.isFailed -> c.bad
        item.isBusy -> c.fg2
        else -> c.fg3
    }

    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Sp.x16, vertical = Sp.x12),
        verticalArrangement = Arrangement.spacedBy(Sp.x8),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Sp.x8),
        ) {
            Text(
                text = item.name,
                color = c.fg,
                style = Lp.type.body,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = statusText,
                color = statusColor,
                style = Lp.type.meta,
                fontWeight = if (item.selected || item.isBusy) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
            )
        }
        if (subLine.isNotBlank()) {
            Text(
                text = subLine,
                color = c.fg3,
                style = Lp.type.meta,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (item.isBusy) {
            val frac = item.progressFraction
            if (frac != null) {
                LinearProgressIndicator(
                    progress = { frac },
                    modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(LpRadius.pill)),
                    color = c.primaryBg,
                    trackColor = c.s3,
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(LpRadius.pill)),
                    color = c.primaryBg,
                    trackColor = c.s3,
                )
            }
            if (item.progressMessage.isNotBlank()) {
                Text(
                    text = item.progressMessage,
                    color = c.fg2,
                    style = Lp.type.meta,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else if (item.isFailed && item.error.isNotBlank()) {
            Text(
                text = item.error,
                color = c.bad,
                style = Lp.type.meta,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(Sp.x8),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            when {
                item.isBusy -> {
                    LpButton(
                        text = if (item.status == "compiling") "编译中…" else "下载中…",
                        onClick = {},
                        kind = BtnKind.Secondary,
                        enabled = false,
                        loading = true,
                    )
                }
                item.isReady -> {
                    LpButton(
                        text = if (item.selected) "已设为默认" else "设为默认",
                        onClick = onSelect,
                        kind = if (item.selected) BtnKind.Secondary else BtnKind.Primary,
                        enabled = !globalBusy,
                        icon = if (item.selected) LpIcons.check else LpIcons.sparkle,
                    )
                    LpButton(
                        text = "删除",
                        onClick = onRemove,
                        kind = BtnKind.Danger,
                        enabled = !globalBusy,
                        icon = LpIcons.trash,
                    )
                }
                else -> {
                    LpButton(
                        text = if (item.isFailed) "重试下载" else "下载并准备",
                        onClick = onPrepare,
                        kind = BtnKind.Primary,
                        enabled = !globalBusy,
                        icon = if (item.isFailed) LpIcons.refresh else LpIcons.download,
                    )
                }
            }
        }
    }
}

