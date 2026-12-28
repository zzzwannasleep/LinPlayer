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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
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
import xyz.linplayer.app.core.CoreException
import xyz.linplayer.app.data.Block
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.block
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.tv.kit.FullState
import xyz.linplayer.app.tv.kit.PanelItem
import xyz.linplayer.app.tv.kit.Skel
import xyz.linplayer.app.tv.kit.TvButton
import xyz.linplayer.app.tv.kit.TvC
import xyz.linplayer.app.tv.kit.TvDim
import xyz.linplayer.app.tv.kit.TvR
import xyz.linplayer.app.tv.kit.TvSp
import xyz.linplayer.app.tv.kit.TvText
import xyz.linplayer.app.tv.kit.TvW
import xyz.linplayer.app.tv.kit.tvType
import xyz.linplayer.app.ui.pages.args
import xyz.linplayer.app.ui.pages.fmtSize
import xyz.linplayer.app.ui.pages.map
import xyz.linplayer.app.ui.theme.LpIcons

// ---------------------------------------------------------------- 内置文件夹视图（共用顶栏无缝切换）

private data class WallFolderEntry(val id: String, val name: String, val isDir: Boolean, val size: Long?)

@Composable
internal fun LocalPosterFolderView(
    scrape: TvSourceScrapeState,
    scanStatus: PosterScanState,
    unmatchedTotal: Long,
    overlay: Overlay,
    onSwitchToPoster: () -> Unit,
    onScan: () -> Unit,
    onCancelScan: () -> Unit,
    onOpenRootsPicker: () -> Unit,
    onOpenUnmatched: () -> Unit,
    onOpenSpacePicker: () -> Unit,
) {
    val app = LocalApp.current
    val nav = LocalNav.current
    val t = tvType
    var trail by remember(scrape.serverId) { mutableStateOf(listOf<Pair<String?, String>>(null to scrape.sourceName)) }
    val curDirId = trail.lastOrNull()?.first
    var block by remember(scrape.serverId, curDirId) { mutableStateOf<Block<List<WallFolderEntry>>>(Block.Loading) }
    var reload by remember { mutableIntStateOf(0) }

    BackHandler(enabled = trail.size > 1 && !overlay.isOpen) {
        trail = trail.dropLast(1)
    }

    LaunchedEffect(scrape.serverId, curDirId, reload) {
        block = Block.Loading
        block = runCatching {
            app.call("source.listDir", curDirId?.let { args("dir_id" to it) })
        }.fold(
            onSuccess = { v ->
                Block.Ok(
                    v.arr().mapNotNull { it.obj() }
                        .filter { it.bool("is_dir") || it.bool("is_video") }
                        .mapNotNull { o ->
                            WallFolderEntry(
                                id = o.str("id") ?: return@mapNotNull null,
                                name = o.str("name") ?: "",
                                isDir = o.bool("is_dir"),
                                size = o.long("size"),
                            )
                        },
                )
            },
            onFailure = { e ->
                Block.Fail((e as? CoreException)?.code ?: "E_DIR", (e as? CoreException)?.advice ?: (e.message ?: "无法读取目录"))
            },
        )
    }

    Column(Modifier.fillMaxSize().padding(top = TvDim.topBarH + TvSp.x8)) {
        PosterWallActionBar(
            scrape = scrape,
            inFolderView = true,
            scanStatus = scanStatus,
            unmatchedTotal = unmatchedTotal,
            onToggleView = onSwitchToPoster,
            onScan = onScan,
            onCancelScan = onCancelScan,
            onOpenRoots = onOpenRootsPicker,
            onOpenUnmatched = onOpenUnmatched,
            onOpenSpace = onOpenSpacePicker,
        )
        Spacer(Modifier.height(TvSp.x12))

        // 面包屑导航
        LazyRow(
            contentPadding = PaddingValues(horizontal = TvDim.safeH),
            horizontalArrangement = Arrangement.spacedBy(TvSp.x6),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            itemsIndexed(trail) { idx, (_, name) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (idx > 0) {
                        Icon(LpIcons.chevR, null, Modifier.size(14.dp), tint = TvC.fg3)
                        Spacer(Modifier.width(TvSp.x6))
                    }
                    TvButton(
                        label = name,
                        icon = if (idx == 0) LpIcons.folder else null,
                        modifier = Modifier.memo("wall.crumb.$idx"),
                        onClick = { trail = trail.take(idx + 1) },
                    )
                }
            }
        }
        Spacer(Modifier.height(TvSp.x12))

        Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = TvDim.safeH)) {
            when (val b = block) {
                is Block.Loading -> Column(verticalArrangement = Arrangement.spacedBy(TvSp.x6)) {
                    repeat(5) { Skel(Modifier.fillMaxWidth().height(56.dp)) }
                }
                is Block.Fail -> FullState(
                    LpIcons.folder,
                    "目录当前不可访问",
                    detail = b.message,
                    buttons = listOf("重试", "切回海报墙"),
                    onButton = { if (it == 0) reload++ else onSwitchToPoster() },
                )
                is Block.Ok -> if (b.value.isEmpty()) {
                    FullState(
                        LpIcons.folder,
                        "这个文件夹是空的",
                        sub = "里面没有视频文件或子目录",
                        buttons = listOf(if (trail.size > 1) "返回上一层" else "切回海报墙"),
                        onButton = { if (trail.size > 1) trail = trail.dropLast(1) else onSwitchToPoster() },
                    )
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(TvSp.x6),
                        contentPadding = PaddingValues(bottom = TvSp.x24),
                    ) {
                        itemsIndexed(b.value, key = { _, e -> e.id }) { idx, e ->
                            TvListRow(
                                Modifier.memo("wall.dir.${e.id}", initial = idx == 0),
                                height = 56.dp,
                                onClick = {
                                    if (e.isDir) trail = trail + (e.id to e.name)
                                    else nav.push(TvRoute.Player(e.id, e.name, localEntry = true))
                                },
                                onLongClick = if (e.isDir) null else ({
                                    overlay.open {
                                        TvSidePanel(e.name, { overlay.close() }) {
                                            PanelItem("播放", focused = true, onClick = {
                                                overlay.close()
                                                nav.push(TvRoute.Player(e.id, e.name, localEntry = true))
                                            })
                                            PanelItem("从头播放", onClick = {
                                                overlay.close()
                                                nav.push(TvRoute.Player(e.id, e.name, localEntry = true, resumeAt = 0.0))
                                            })
                                        }
                                    }
                                }),
                            ) {
                                Icon(if (e.isDir) LpIcons.folder else LpIcons.file, null, Modifier.size(22.dp))
                                Spacer(Modifier.width(TvSp.x12))
                                Column(Modifier.weight(1f)) {
                                    RowText(e.name, t.body, maxLines = 2)
                                    if (!e.isDir) {
                                        fmtSize(e.size)?.let { sz -> RowText(sz, t.meta, .68f) }
                                    }
                                }
                                if (e.isDir) Icon(LpIcons.chevR, null, Modifier.size(t.iconS))
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------- TV 刮削目录选择弹窗（D-Pad 友好）

private data class RootDirEntry(val id: String, val name: String)

@Composable
internal fun ScanRootsPickerOverlay(
    scrape: TvSourceScrapeState,
    onDismiss: () -> Unit,
    onSaved: (triggerScan: Boolean) -> Unit,
) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val t = tvType

    val selected = remember(scrape.serverId) {
        mutableStateMapOf<String, String>().apply {
            scrape.scanRoots.forEach { rid ->
                put(rid, scrape.scanRootNames[rid] ?: rid)
            }
        }
    }
    var trail by remember(scrape.serverId) { mutableStateOf(listOf<Pair<String?, String>>(null to scrape.sourceName)) }
    val curDirId = trail.lastOrNull()?.first
    val curDirName = trail.lastOrNull()?.second ?: scrape.sourceName
    var dirs by remember(curDirId) { mutableStateOf<Block<List<RootDirEntry>>>(Block.Loading) }
    var saving by remember { mutableStateOf(false) }

    LaunchedEffect(curDirId) {
        dirs = Block.Loading
        dirs = runCatching {
            app.call("source.listDir", curDirId?.let { args("dir_id" to it) })
        }.fold(
            onSuccess = { v ->
                Block.Ok(
                    v.arr().mapNotNull { it.obj() }
                        .filter { it.bool("is_dir") }
                        .mapNotNull { o ->
                            RootDirEntry(o.str("id") ?: return@mapNotNull null, o.str("name") ?: "")
                        },
                )
            },
            onFailure = { e -> Block.Fail("E_DIR", (e as? CoreException)?.advice ?: (e.message ?: "无法读取目录")) },
        )
    }

    BackHandler {
        if (saving) return@BackHandler
        if (trail.size > 1) trail = trail.dropLast(1) else onDismiss()
    }

    fun saveRoots(andScan: Boolean) {
        if (saving) return
        saving = true
        scope.launch {
            val payload = JsonObject(buildMap {
                put("server_id", JsonPrimitive(scrape.serverId))
                put("enabled", JsonPrimitive(true))
                put("default_view", JsonPrimitive("library"))
                put("scan_roots", JsonArray(selected.keys.map { JsonPrimitive(it) }))
                put("scan_root_names", JsonObject(selected.mapValues { JsonPrimitive(it.value) }))
            })
            runCatching { app.call("localmedia.setSourceConfig", payload) }
                .onSuccess {
                    saving = false
                    app.toast("已保存 ${selected.size} 个刮削目录", ToastKind.Ok)
                    onSaved(andScan)
                }
                .onFailure {
                    saving = false
                    app.report(it)
                }
        }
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
                .width(700.dp)
                .heightIn(max = 510.dp)
                .clip(TvR.lg)
                .background(TvC.surface2)
                .border(1.dp, TvC.lineStrong, TvR.lg)
                .padding(TvSp.x20)
                .focusProperties { onExit = { cancelFocusChange() } }
                .focusGroup(),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    TvText("选择刮削目录", t.title, TvC.fg, weight = TvW.semi)
                    TvText(
                        "当前位置：${trail.joinToString(" / ") { it.second }} · 已选 ${selected.size} 个目录（长按或点按钮勾选）",
                        t.meta,
                        TvC.fg3,
                        maxLines = 2,
                    )
                }
                TvButton("关闭", LpIcons.close, modifier = Modifier.memo("roots.close"), onClick = onDismiss)
            }
            Spacer(Modifier.height(TvSp.x12))

            // 快捷操作栏
            Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x8), verticalAlignment = Alignment.CenterVertically) {
                if (trail.size > 1) {
                    TvButton(
                        "返回上级",
                        LpIcons.back,
                        modifier = Modifier.memo("roots.up"),
                        onClick = { trail = trail.dropLast(1) },
                    )
                }
                if (curDirId != null) {
                    val isCurSelected = selected.containsKey(curDirId)
                    TvButton(
                        if (isCurSelected) "取消勾选当前目录" else "勾选当前目录",
                        if (isCurSelected) LpIcons.close else LpIcons.check,
                        primary = !isCurSelected,
                        modifier = Modifier.memo("roots.toggleCur"),
                        onClick = {
                            if (isCurSelected) selected.remove(curDirId)
                            else selected[curDirId] = curDirName
                        },
                    )
                }
                Spacer(Modifier.weight(1f))
                TvButton(
                    if (saving) "保存中…" else "保存并扫描",
                    LpIcons.refresh,
                    primary = true,
                    enabled = !saving,
                    modifier = Modifier.memo("roots.saveScan", initial = true),
                    onClick = { saveRoots(andScan = true) },
                )
                TvButton(
                    "仅保存",
                    LpIcons.check,
                    enabled = !saving,
                    modifier = Modifier.memo("roots.save"),
                    onClick = { saveRoots(andScan = false) },
                )
            }
            Spacer(Modifier.height(TvSp.x12))

            // 子目录列表
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (val b = dirs) {
                    is Block.Loading -> Column(verticalArrangement = Arrangement.spacedBy(TvSp.x6)) {
                        repeat(4) { Skel(Modifier.fillMaxWidth().height(52.dp)) }
                    }
                    is Block.Fail -> TvText("读取目录失败：${b.message}", t.body, TvC.bad, maxLines = 3)
                    is Block.Ok -> if (b.value.isEmpty()) {
                        TvText("当前目录下没有子目录，可点击上方「勾选当前目录」或返回上级", t.body, TvC.fg2, maxLines = 2)
                    } else {
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(TvSp.x6)) {
                            itemsIndexed(b.value, key = { _, d -> d.id }) { _, d ->
                                val isSel = selected.containsKey(d.id)
                                TvListRow(
                                    Modifier.memo("roots.item.${d.id}"),
                                    height = 54.dp,
                                    onClick = { trail = trail + (d.id to d.name) },
                                    onLongClick = {
                                        if (isSel) selected.remove(d.id) else selected[d.id] = d.name
                                    },
                                ) { focused ->
                                    Icon(
                                        if (isSel) LpIcons.check else LpIcons.folder,
                                        null,
                                        Modifier.size(20.dp),
                                        tint = if (focused) TvC.onFocus else if (isSel) TvC.ok else TvC.fg2,
                                    )
                                    Spacer(Modifier.width(TvSp.x12))
                                    Column(Modifier.weight(1f)) {
                                        RowText(d.name, t.body, maxLines = 1)
                                        RowText(
                                            if (isSel) "已选为刮削目录 · OK 进入 / 长按取消" else "OK 进入子目录 · 长按勾选",
                                            t.meta,
                                            .7f,
                                        )
                                    }
                                    Icon(LpIcons.chevR, null, Modifier.size(t.iconS))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
