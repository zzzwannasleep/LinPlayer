package xyz.linplayer.app.ui.pages

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.toRoute
import coil3.compose.AsyncImage
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.data.Account
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.dbl
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.data.strList
import xyz.linplayer.app.ui.Route
import xyz.linplayer.app.ui.switchTab
import xyz.linplayer.app.ui.components.Body
import xyz.linplayer.app.ui.components.BtnKind
import xyz.linplayer.app.ui.components.Dim2
import xyz.linplayer.app.ui.components.Dim3
import xyz.linplayer.app.ui.components.EmptyState
import xyz.linplayer.app.ui.components.Hairline
import xyz.linplayer.app.ui.components.LpButton
import xyz.linplayer.app.ui.components.LpDialog
import xyz.linplayer.app.ui.components.LpField
import xyz.linplayer.app.ui.components.LpIconButton
import xyz.linplayer.app.ui.components.LpScaffold
import xyz.linplayer.app.ui.components.LpSheet
import xyz.linplayer.app.ui.components.LpTag
import xyz.linplayer.app.ui.components.UhdBrandIcon
import xyz.linplayer.app.ui.components.lpGlass
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.ui.components.rememberScrolled
import xyz.linplayer.app.ui.components.uhdMarqueeBorder
import xyz.linplayer.app.ui.theme.Dim
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpDuration
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.Sp
import xyz.linplayer.app.ui.theme.lpPressScale
import xyz.linplayer.app.ui.theme.lpTween
import xyz.linplayer.app.ui.theme.tnum

/**
 * 服务器管理（Monochrome Gallery）：
 * - 支持条形列表 / 2 列矩形卡片切换，半透明玻璃材质（`lpGlass`），统一 `LpRadius.card` 圆角与弹簧微反馈。
 * - 仅展示服务器图标、名称、线路数与当前生效线路摘要，不展示服务器 URL / 线路地址。
 * - 单击切换当前服务器，长按弹出半透明 `LpSheet` 操作菜单（线路管理 / 编辑服务器 / 编辑图标 / 允许聚合 / 删除服务器）。
 */
@Composable
fun ServersPage(nav: NavController) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    val grid = rememberLazyGridState()

    val haptic = LocalHapticFeedback.current
    var gridMode by rememberSaveable { mutableStateOf(false) }

    var accounts by remember { mutableStateOf<List<Account>>(emptyList()) }
    var lineSummary by remember { mutableStateOf<Map<String, Pair<String, Int>>>(emptyMap()) }
    var status by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var sheetFor by remember { mutableStateOf<Account?>(null) }
    var editFor by remember { mutableStateOf<Account?>(null) }
    var iconFor by remember { mutableStateOf<Account?>(null) }
    var scrapeConfigFor by remember { mutableStateOf<Account?>(null) }
    var spacePickerFor by remember { mutableStateOf<Account?>(null) }
    var confirmDelete by remember { mutableStateOf<Account?>(null) }
    var reload by remember { mutableStateOf(0) }

    LaunchedEffect(reload) {
        val raw = runCatching { app.call("account.listAccounts") }.getOrNull()
        accounts = Account.list(raw).filter { it.plugin == null }
        lineSummary = raw.arr().mapNotNull { e ->
            val o = e.obj() ?: return@mapNotNull null
            if (o["plugin"] != null && o["plugin"].obj() != null) return@mapNotNull null
            val id = o.str("id") ?: o.str("server") ?: return@mapNotNull null
            val rawLines = o["lines"].arr().mapNotNull { it.obj() }
            if (rawLines.isEmpty()) {
                id to ("主线路" to 1)
            } else {
                val activeIdx = (o.long("active_line")?.toInt() ?: 0).coerceIn(0, rawLines.lastIndex)
                val activeName = rawLines[activeIdx].str("name")?.takeIf { it.isNotBlank() }
                    ?: "线路 ${activeIdx + 1}"
                id to (activeName to rawLines.size)
            }
        }.toMap()
        launch {
            val probed = runCatching { app.call("account.probeAccounts") }.getOrNull().arr()
            status = status + probed.mapNotNull { e ->
                val o = e.obj() ?: return@mapNotNull null
                val id = o.str("server") ?: return@mapNotNull null
                id to if (o.bool("ok")) "ok" else "down"
            }
        }
    }
    LaunchedEffect(Unit) { app.invalidate.collect { if (it == "accounts" || it == "all") reload++ } }

    val switchTo: (Account) -> Unit = { a ->
        scope.launch {
            runCatching { app.call("account.setActiveServer", args("server_id" to a.id)) }
                .onSuccess {
                    app.refreshSession()
                    reload++
                    app.toast("已切到「${a.name}」", ToastKind.Ok)
                    if (isLocalOrCloudKind(a.kind)) {
                        nav.switchTab(Route.Home)
                    }
                }
                .onFailure { app.report(it) }
        }
    }

    val setAggregate: (Account) -> Unit = { a ->
        scope.launch {
            runCatching { app.call("source.setAggregate", args("server_id" to a.id, "allow" to !a.aggregate)) }
                .onSuccess { reload++ }
                .onFailure { app.report(it) }
        }
    }

    val openUhdCenter: (Account) -> Unit = { a ->
        if (a.isActive) {
            nav.navigate(Route.Uhd)
        } else {
            scope.launch {
                runCatching { app.call("account.setActiveServer", args("server_id" to a.id)) }
                    .onSuccess {
                        app.refreshSession()
                        reload++
                        nav.navigate(Route.Uhd)
                    }
                    .onFailure { app.report(it) }
            }
        }
    }

    val hasUhd = remember(accounts) { accounts.any { it.isUhd } }
    val scrolled = if (gridMode) rememberScrolled(grid) else rememberScrolled(list)

    LpScaffold(
        title = "服务器",
        scrolled = scrolled,
        actions = {
            if (accounts.isNotEmpty()) {
                LpIconButton(
                    icon = if (gridMode) LpIcons.list else LpIcons.grid,
                    desc = if (gridMode) "条形视图" else "矩形视图",
                ) { gridMode = !gridMode }
            }
            LpIconButton(LpIcons.cloud, "添加网盘") { nav.navigate(Route.AddCloudDrive) }
            LpIconButton(LpIcons.plus, "添加服务器") { nav.navigate(Route.AddServer) }
            LpIconButton(LpIcons.settings, "设置") { nav.navigate(Route.Settings) }
        },
    ) { pad ->
        if (accounts.isEmpty()) {
            EmptyState(
                title = "还没有添加服务器",
                desc = "添加一台媒体服务器就能开始浏览和播放。",
                icon = LpIcons.server,
                actionLabel = "添加服务器",
                onAction = { nav.navigate(Route.AddServer) },
            )
            return@LpScaffold
        }
        val modeAnim = lpTween<Float>(LpDuration.fast)
        AnimatedContent(
            targetState = gridMode,
            transitionSpec = { fadeIn(modeAnim) togetherWith fadeOut(modeAnim) },
            label = "serversLayoutMode",
        ) { isGrid ->
            if (isGrid) {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(2),
                    modifier = Modifier.fillMaxSize(),
                    state = grid,
                    contentPadding = PaddingValues(
                        start = Sp.x16,
                        top = Sp.x10,
                        end = Sp.x16,
                        bottom = pad.calculateBottomPadding() + Sp.x16,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(Sp.x10),
                    verticalArrangement = Arrangement.spacedBy(Sp.x10),
                ) {
                    if (!hasUhd) {
                        item("uhd-login-card") {
                            UhdLoginGridCard(onClick = { nav.navigate(Route.AddUhdServer) })
                        }
                    }
                    gridItems(accounts, key = { it.id }) { a ->
                        val (lineName, lineCount) = lineSummary[a.id] ?: ("主线路" to 1)
                        ServerGridCard(
                            account = a,
                            lineName = lineName,
                            lineCount = lineCount,
                            health = status[a.id],
                            active = a.isActive,
                            onTap = { if (!a.isActive) switchTo(a) },
                            onOpenUhd = if (a.isUhd) ({ openUhdCenter(a) }) else null,
                            onLongPress = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                sheetFor = a
                            },
                        )
                    }
                    item("hint", span = { GridItemSpan(maxLineSpan) }) {
                        Dim3(
                            "轻点切换服务器，长按管理线路与编辑",
                            Modifier.padding(horizontal = Sp.x6, vertical = Sp.x6),
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    state = list,
                    contentPadding = PaddingValues(
                        start = Sp.x16,
                        top = Sp.x10,
                        end = Sp.x16,
                        bottom = pad.calculateBottomPadding() + Sp.x16,
                    ),
                    verticalArrangement = Arrangement.spacedBy(Sp.x10),
                ) {
                    if (!hasUhd) {
                        item("uhd-login-row") {
                            UhdLoginListCard(onClick = { nav.navigate(Route.AddUhdServer) })
                        }
                    }
                    items(accounts, key = { it.id }) { a ->
                        val (lineName, lineCount) = lineSummary[a.id] ?: ("主线路" to 1)
                        ServerCard(
                            account = a,
                            lineSubtitle = "$lineName · $lineCount 条线路",
                            health = status[a.id],
                            active = a.isActive,
                            onTap = { if (!a.isActive) switchTo(a) },
                            onOpenUhd = if (a.isUhd) ({ openUhdCenter(a) }) else null,
                            onLongPress = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                sheetFor = a
                            },
                        )
                    }
                    item("hint") {
                        Dim3(
                            "轻点切换服务器，长按管理线路与编辑",
                            Modifier.padding(horizontal = Sp.x6, vertical = Sp.x6),
                        )
                    }
                }
            }
        }
    }

    // 长按操作抽屉（无边框 LpSheet）
    sheetFor?.let { a ->
        val (lineName, lineCount) = lineSummary[a.id] ?: ("主线路" to 1)
        LpSheet(onDismiss = { sheetFor = null }, title = a.name) {
            Text(
                text = "$lineName · $lineCount 条线路",
                color = Lp.colors.fg3,
                style = Lp.type.metaNum,
                modifier = Modifier.padding(bottom = Sp.x12),
            )
            val sheetCardShape = RoundedCornerShape(LpRadius.card)
            Column(
                Modifier.fillMaxWidth()
                    .clip(sheetCardShape)
                    .background(Lp.colors.s2)
                    .border(Dim.hairline, Lp.colors.line, sheetCardShape)
            ) {
                if (a.isUhd) {
                    UhdSheetActionRow(
                        label = "UHD 中心",
                        trailing = "概览 · 同看",
                    ) {
                        sheetFor = null
                        openUhdCenter(a)
                    }
                    SheetHairline()
                }
                if (!a.isActive) {
                    SheetActionRow("设为当前服务器", LpIcons.check) {
                        sheetFor = null
                        switchTo(a)
                    }
                    SheetHairline()
                }
                if (isLocalOrCloudKind(a.kind)) {
                    SheetActionRow("刮削为媒体库配置", LpIcons.sparkle, trailing = "双模式") {
                        sheetFor = null
                        scrapeConfigFor = a
                    }
                    SheetHairline()
                    SheetActionRow("文件夹浏览", LpIcons.folder) {
                        sheetFor = null
                        scope.launch {
                            if (!a.isActive) {
                                runCatching { app.call("account.setActiveServer", args("server_id" to a.id)) }
                                    .onSuccess { app.refreshSession(); reload++ }
                            }
                            nav.navigate(Route.Browse)
                        }
                    }
                    SheetHairline()
                }
                if (isCloudDriveKind(a.kind)) {
                    SheetActionRow("切换网盘空间", LpIcons.cloud) {
                        sheetFor = null
                        spacePickerFor = a
                    }
                    SheetHairline()
                }
                SheetActionRow("线路管理", LpIcons.line, trailing = "$lineCount 条") {
                    sheetFor = null
                    nav.navigate(Route.Lines(a.id, a.name))
                }
                SheetHairline()
                SheetActionRow("编辑服务器", LpIcons.pencil) {
                    sheetFor = null
                    editFor = a
                }
                SheetHairline()
                SheetActionRow("编辑图标", LpIcons.image) {
                    sheetFor = null
                    iconFor = a
                }
                SheetHairline()
                SheetActionRow(
                    label = "允许聚合搜索",
                    icon = LpIcons.globe,
                    checked = a.aggregate,
                ) {
                    sheetFor = null
                    setAggregate(a)
                }
            }
            Spacer(Modifier.height(Sp.x10))
            Column(
                Modifier.fillMaxWidth()
                    .clip(sheetCardShape)
                    .background(Lp.colors.s2)
                    .border(Dim.hairline, Lp.colors.line, sheetCardShape)
            ) {
                SheetActionRow("删除服务器", LpIcons.trash, danger = true) {
                    sheetFor = null
                    confirmDelete = a
                }
            }
            Spacer(Modifier.height(Sp.x8))
        }
    }

    editFor?.let { a -> EditDialog(a, { editFor = null }) { reload++ } }
    iconFor?.let { a -> IconDialog(a, { iconFor = null }) { iconCache.remove(a.id); reload++ } }
    scrapeConfigFor?.let { a ->
        SourceScrapeConfigSheet(
            serverId = a.id,
            serverName = a.name,
            onDismiss = { scrapeConfigFor = null },
            onSaved = { scope.launch { app.refreshSession(); reload++ } },
        )
    }
    spacePickerFor?.let { a ->
        CloudSpacePickerSheet(
            serverId = a.id,
            serverName = a.name,
            onDismiss = { spacePickerFor = null },
            onPicked = { scope.launch { app.refreshSession(); reload++ } },
        )
    }

    confirmDelete?.let { a ->
        LpDialog({ confirmDelete = null }, "删除「${a.name}」?") {
            Body("这台服务器的账号、备注、图标和线路都会一起删掉。已下载的文件不受影响。")
            Spacer(Modifier.height(Sp.x16))
            Row(horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
                LpButton("取消", { confirmDelete = null }, Modifier.weight(1f), BtnKind.Secondary)
                LpButton("删除", {
                    scope.launch {
                        runCatching { app.call("account.removeAccount", args("server_id" to a.id)) }
                            .onSuccess { reload++; app.refreshSession() }
                            .onFailure { app.report(it) }
                        confirmDelete = null
                    }
                }, Modifier.weight(1f), BtnKind.Danger)
            }
        }
    }
}

@Composable
private fun UhdLoginListCard(onClick: () -> Unit) {
    val c = Lp.colors
    val interaction = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(LpRadius.card)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .lpPressScale(interaction, pressedScale = 0.97f, pressedAlpha = 0.90f)
            .lpGlass(shape = shape, alpha = 0.72f, border = true)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = Sp.x16, vertical = Sp.x16),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        UhdBrandIcon(size = 40.dp, grayscale = true)
        Spacer(Modifier.width(Sp.x12))
        Column(Modifier.weight(1f)) {
            Text(
                text = "UHD",
                color = c.fg2,
                style = Lp.type.body.copy(fontWeight = FontWeight.Medium),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(Sp.x2))
            Text(
                text = "未登录 · 点击登录",
                color = c.fg3,
                style = Lp.type.metaNum,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(Sp.x12))
        Icon(LpIcons.chevR, null, Modifier.size(16.dp), tint = c.fg3)
    }
}

@Composable
private fun UhdLoginGridCard(onClick: () -> Unit) {
    val c = Lp.colors
    val interaction = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(LpRadius.card)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .lpPressScale(interaction, pressedScale = 0.96f, pressedAlpha = 0.90f)
            .lpGlass(shape = shape, alpha = 0.72f, border = true)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(Sp.x16),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            UhdBrandIcon(size = 40.dp, grayscale = true)
            Icon(LpIcons.chevR, null, Modifier.size(16.dp), tint = c.fg3)
        }
        Spacer(Modifier.height(Sp.x12))
        Text(
            text = "UHD",
            color = c.fg2,
            style = Lp.type.body.copy(fontWeight = FontWeight.Medium),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(Sp.x4))
        Text(
            text = "未登录 · 点击登录",
            color = c.fg3,
            style = Lp.type.metaNum,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ServerCard(
    account: Account,
    lineSubtitle: String,
    health: String?,
    active: Boolean,
    onTap: () -> Unit,
    onOpenUhd: (() -> Unit)? = null,
    onLongPress: () -> Unit,
) {
    val c = Lp.colors
    val isUhd = account.isUhd
    val icon = if (isUhd) null else rememberServerIcon(account.id)
    val interaction = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(LpRadius.card)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .lpPressScale(interaction, pressedScale = 0.97f, pressedAlpha = 0.90f)
            .uhdMarqueeBorder(shape = shape, strokeWidth = 1.25.dp, enabled = isUhd)
            .lpGlass(shape = shape, alpha = if (active) 0.90f else 0.72f, border = !isUhd),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .combinedClickable(
                    interactionSource = interaction,
                    indication = null,
                    onClick = onTap,
                    onLongClick = onLongPress,
                )
                .padding(
                    start = Sp.x16,
                    top = Sp.x16,
                    bottom = Sp.x16,
                    end = if (onOpenUhd != null) Sp.x8 else Sp.x16,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isUhd) {
                UhdBrandIcon(size = 40.dp, grayscale = false)
            } else {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(LpRadius.card))
                        .background(if (icon != null) Color.Transparent else if (active) c.s3 else c.s2),
                    contentAlignment = Alignment.Center,
                ) {
                    if (icon != null) {
                        Image(
                            bitmap = icon,
                            contentDescription = null,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit,
                        )
                    } else {
                        Icon(
                            imageVector = serverKindIcon(account.kind),
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                            tint = if (active) c.fg else c.fg2,
                        )
                    }
                }
            }
            Spacer(Modifier.width(Sp.x12))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = account.name,
                        color = c.fg,
                        style = Lp.type.body.copy(fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (active) {
                        Spacer(Modifier.width(Sp.x8))
                        Box(
                            Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(c.ok)
                        )
                    }
                }
                Spacer(Modifier.height(Sp.x2))
                Text(
                    text = lineSubtitle,
                    color = c.fg3,
                    style = Lp.type.metaNum,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (onOpenUhd == null) {
                Spacer(Modifier.width(Sp.x12))
                if (active) {
                    Icon(
                        imageVector = LpIcons.check,
                        contentDescription = "当前服务器",
                        modifier = Modifier.size(18.dp),
                        tint = c.ok,
                    )
                } else if (health == "down") {
                    Box(
                        Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(c.bad)
                    )
                }
            }
        }
        if (onOpenUhd != null) {
            val pillSrc = remember { MutableInteractionSource() }
            Row(
                modifier = Modifier
                    .padding(end = Sp.x12)
                    .lpPressScale(pillSrc, pressedScale = 0.94f, pressedAlpha = 0.85f)
                    .lpGlass(shape = RoundedCornerShape(LpRadius.pill), alpha = 0.86f, border = true)
                    .clickable(interactionSource = pillSrc, indication = null, onClick = onOpenUhd)
                    .padding(horizontal = Sp.x12, vertical = Sp.x6),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Sp.x4),
            ) {
                Text(
                    text = "UHD 中心",
                    color = c.fg,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
                Icon(LpIcons.chevR, null, Modifier.size(13.dp), tint = c.fg2)
            }
        }
    }
}

@Composable
private fun ServerGridCard(
    account: Account,
    lineName: String,
    lineCount: Int,
    health: String?,
    active: Boolean,
    onTap: () -> Unit,
    onOpenUhd: (() -> Unit)? = null,
    onLongPress: () -> Unit,
) {
    val c = Lp.colors
    val isUhd = account.isUhd
    val icon = if (isUhd) null else rememberServerIcon(account.id)
    val interaction = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(LpRadius.card)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .lpPressScale(interaction, pressedScale = 0.96f, pressedAlpha = 0.90f)
            .uhdMarqueeBorder(shape = shape, strokeWidth = 1.25.dp, enabled = isUhd)
            .lpGlass(shape = shape, alpha = if (active) 0.90f else 0.72f, border = !isUhd),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    interactionSource = interaction,
                    indication = null,
                    onClick = onTap,
                    onLongClick = onLongPress,
                )
                .padding(
                    start = Sp.x16,
                    top = Sp.x16,
                    end = Sp.x16,
                    bottom = if (onOpenUhd != null) Sp.x10 else Sp.x16,
                ),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                if (isUhd) {
                    UhdBrandIcon(size = 40.dp, grayscale = false)
                } else {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(RoundedCornerShape(LpRadius.card))
                            .background(if (icon != null) Color.Transparent else if (active) c.s3 else c.s2),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (icon != null) {
                            Image(
                                bitmap = icon,
                                contentDescription = null,
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Fit,
                            )
                        } else {
                            Icon(
                                imageVector = serverKindIcon(account.kind),
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                                tint = if (active) c.fg else c.fg2,
                            )
                        }
                    }
                }
                when {
                    active -> Icon(
                        imageVector = LpIcons.check,
                        contentDescription = "当前服务器",
                        modifier = Modifier.size(18.dp),
                        tint = c.ok,
                    )
                    health == "down" -> Box(
                        Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(c.bad)
                    )
                }
            }
            Spacer(Modifier.height(Sp.x12))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = account.name,
                    color = c.fg,
                    style = Lp.type.body.copy(fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (active) {
                    Spacer(Modifier.width(Sp.x6))
                    Box(
                        Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(c.ok)
                    )
                }
            }
            Spacer(Modifier.height(Sp.x4))
            Text(
                text = "$lineName · $lineCount 条线路",
                color = c.fg3,
                style = Lp.type.metaNum,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (onOpenUhd != null) {
            Hairline()
            val stripSrc = remember { MutableInteractionSource() }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(if (c.isDark) Color.White.copy(alpha = 0.05f) else c.s2.copy(alpha = 0.72f))
                    .lpPressScale(stripSrc, pressedScale = 0.97f, pressedAlpha = 0.80f)
                    .clickable(interactionSource = stripSrc, indication = null, onClick = onOpenUhd)
                    .padding(horizontal = Sp.x12, vertical = Sp.x10),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "进入 UHD 中心 →",
                    color = c.fg,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun UhdSheetActionRow(
    label: String,
    trailing: String? = null,
    onClick: () -> Unit,
) {
    val c = Lp.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .pressable(onClick)
            .padding(horizontal = Sp.x16),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        UhdBrandIcon(size = 20.dp)
        Spacer(Modifier.width(Sp.x12))
        Text(
            text = label,
            color = c.fg,
            style = Lp.type.body.copy(fontWeight = FontWeight.Medium),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (trailing != null) {
            Text(
                text = trailing,
                color = c.fg3,
                style = Lp.type.metaNum,
                modifier = Modifier.padding(end = Sp.x6),
            )
        }
        Icon(LpIcons.chevR, null, Modifier.size(16.dp), tint = c.fg3)
    }
}

private fun serverKindIcon(kind: String?): ImageVector = when (kind?.lowercase()) {
    "local", "webdav", "smb" -> LpIcons.folder
    "uhd" -> LpIcons.cloud
    else -> LpIcons.server
}

@Composable
private fun SheetActionRow(
    label: String,
    icon: ImageVector,
    trailing: String? = null,
    checked: Boolean = false,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val c = Lp.colors
    val fg = if (danger) c.bad else c.fg
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .pressable(onClick)
            .padding(horizontal = Sp.x16),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(19.dp), tint = if (danger) c.bad else c.fg2)
        Spacer(Modifier.width(Sp.x12))
        Text(
            text = label,
            color = fg,
            style = Lp.type.body,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (trailing != null) {
            Text(
                text = trailing,
                color = c.fg3,
                style = Lp.type.metaNum,
                modifier = Modifier.padding(end = Sp.x6),
            )
        }
        if (checked) {
            Icon(LpIcons.check, null, Modifier.size(18.dp), tint = c.ok)
        } else if (!danger && trailing != null) {
            Icon(LpIcons.chevR, null, Modifier.size(16.dp), tint = c.fg3)
        }
    }
}

@Composable
private fun SheetHairline() {
    Hairline(Modifier.padding(start = Sp.x48))
}

/**
 * 编辑弹窗。字段顺序:服务器名称 / 账号 / 密码 / 备注。
 * 改账号 / 密码必须走 `emby.relogin`(真登一次换 token),不是 `emby.login`。
 */
@Composable
private fun EditDialog(a: Account, onClose: () -> Unit, onSaved: () -> Unit) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(a.name) }
    var user by remember { mutableStateOf(a.userName.orEmpty()) }
    var pass by remember { mutableStateOf("") }
    var remark by remember { mutableStateOf(a.remark.orEmpty()) }
    var busy by remember { mutableStateOf(false) }

    LpDialog(onClose, "编辑服务器") {
        LpField(name, { name = it }, "服务器名称", label = "服务器名称")
        Spacer(Modifier.height(Sp.x10))
        LpField(user, { user = it }, "账号", label = "账号")
        Spacer(Modifier.height(Sp.x10))
        LpField(pass, { pass = it }, "留空则不改", password = true, label = "密码")
        Spacer(Modifier.height(Sp.x10))
        LpField(remark, { remark = it }, "给自己看的备注", label = "备注")
        Spacer(Modifier.height(Sp.x16))
        Row(horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
            LpButton("取消", onClose, Modifier.weight(1f), BtnKind.Secondary)
            LpButton("保存", {
                busy = true
                scope.launch {
                    runCatching {
                        app.call(
                            "account.updateAccount",
                            args("server_id" to a.id, "name" to name, "remark" to remark),
                        )
                        if (pass.isNotBlank() || user != a.userName.orEmpty()) {
                            app.call(
                                "emby.relogin",
                                args("server_id" to a.id, "username" to user, "password" to pass),
                            )
                        }
                    }.onSuccess { onSaved(); app.refreshSession(); onClose() }
                        .onFailure { app.report(it) }
                    busy = false
                }
            }, Modifier.weight(1f), loading = busy)
        }
    }
}

/** 一条线路。`synthetic` = 账号根本没有线路表,这一行是补出来的主线。 */
private data class Line(
    val index: Int,
    val url: String,
    val name: String,
    val active: Boolean,
    val synthetic: Boolean = false,
)

private sealed interface LatencyState {
    data object Idle : LatencyState
    data object Probing : LatencyState
    data class Ok(val ms: Long) : LatencyState
    data object Failed : LatencyState
}

/**
 * 服务器线路管理（二级页，从服务器长按菜单进入）。
 * - 无边框 `s1` 分组列表 + 0.5dp 内缩发丝线
 * - 三态延迟徽章（ok <200ms / gold 200~599ms / bad >=600ms 或超时，使用 `tnum`）
 * - 支持一键测全部延迟、同步线路、添加 / 编辑 / 删除线路
 */
@Composable
fun LinesPage(nav: NavController, entry: NavBackStackEntry) {
    val route = entry.toRoute<Route.Lines>()
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val listState = rememberLazyListState()

    var lines by remember { mutableStateOf<List<Line>>(emptyList()) }
    var latency by remember { mutableStateOf<Map<String, LatencyState>>(emptyMap()) }
    var probingAll by remember { mutableStateOf(false) }
    var syncing by remember { mutableStateOf(false) }
    var sheetFor by remember { mutableStateOf<Line?>(null) }
    var editingLine by remember { mutableStateOf<Line?>(null) }
    var addingLine by remember { mutableStateOf(false) }
    var reload by remember { mutableStateOf(0) }

    LaunchedEffect(reload) {
        val acc = runCatching { app.call("account.listAccounts") }.getOrNull()
            .arr().firstOrNull {
                val o = it.obj()
                o.str("id") == route.serverId || o.str("server") == route.serverId
            }.obj()
        val activeIndex = acc.long("active_line")?.toInt() ?: 0
        lines = acc?.get("lines").arr().mapIndexedNotNull { i, e ->
            val o = e.obj() ?: return@mapIndexedNotNull null
            val url = o.str("url") ?: return@mapIndexedNotNull null
            Line(
                index = i,
                url = url,
                name = o.str("name")?.takeIf { it.isNotBlank() } ?: "线路 ${i + 1}",
                active = i == activeIndex,
            )
        }
        if (lines.isEmpty()) {
            val fallbackUrl = acc.str("server") ?: route.serverId
            lines = listOf(Line(0, fallbackUrl, "主线路", true, synthetic = true))
        }
    }

    suspend fun saveLines(updated: List<Line>) {
        val payload = JsonObject(
            mapOf(
                "server_id" to JsonPrimitive(route.serverId),
                "lines" to JsonArray(
                    updated.map {
                        JsonObject(
                            mapOf(
                                "name" to JsonPrimitive(it.name),
                                "url" to JsonPrimitive(it.url),
                            )
                        )
                    }
                ),
            )
        )
        app.call("account.setLines", payload)
    }

    fun probeAll() {
        if (probingAll) return
        probingAll = true
        scope.launch {
            try {
                lines.forEach { l -> latency = latency + (l.url to LatencyState.Probing) }
                lines.forEach { l ->
                    val r = runCatching {
                        app.call("account.probeLine", args("server_id" to route.serverId, "index" to l.index))
                    }.getOrNull()
                    val ms = r.obj().dbl("ms")?.toLong()
                    latency = latency + (l.url to if (ms != null) LatencyState.Ok(ms) else LatencyState.Failed)
                }
            } finally {
                probingAll = false
            }
        }
    }

    LpScaffold(
        title = route.name,
        subtitle = "线路管理",
        onBack = { nav.popBackStack() },
        scrolled = rememberScrolled(listState),
        actions = {
            LpIconButton(LpIcons.plus, "添加线路") { addingLine = true }
        },
    ) { pad ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = listState,
            contentPadding = PaddingValues(
                start = Sp.x16,
                top = Sp.x12,
                end = Sp.x16,
                bottom = pad.calculateBottomPadding() + Sp.x16,
            ),
        ) {
            item("actions") {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = Sp.x16),
                    horizontalArrangement = Arrangement.spacedBy(Sp.x10),
                ) {
                    LpButton(
                        text = if (probingAll) "测速中…" else "测试全部延迟",
                        onClick = { probeAll() },
                        m = Modifier.weight(1f),
                        kind = BtnKind.Secondary,
                        loading = probingAll,
                        icon = LpIcons.line,
                    )
                    LpButton(
                        text = "同步线路",
                        onClick = {
                            if (syncing) return@LpButton
                            syncing = true
                            scope.launch {
                                runCatching {
                                    app.call("account.syncLines", args("server_id" to route.serverId))
                                }.onSuccess {
                                    reload++
                                    app.toast("线路已同步", ToastKind.Ok)
                                }.onFailure { e ->
                                    val code = (e as? xyz.linplayer.app.core.CoreException)?.code
                                    if (code == "E_NOTFOUND") app.toast("这台服务器没有提供线路同步")
                                    else app.report(e)
                                }
                                syncing = false
                            }
                        },
                        m = Modifier.weight(1f),
                        kind = BtnKind.Secondary,
                        loading = syncing,
                        icon = LpIcons.sync,
                    )
                }
            }

            item("list") {
                Column(
                    Modifier.fillMaxWidth()
                        .lpGlass(shape = RoundedCornerShape(LpRadius.panel), alpha = 0.78f, border = true)
                ) {
                    lines.forEachIndexed { idx, l ->
                        if (idx > 0) Hairline(Modifier.padding(start = Sp.x16))
                        LineRow(
                            line = l,
                            latency = latency[l.url] ?: LatencyState.Idle,
                            onTap = {
                                if (l.active) return@LineRow
                                scope.launch {
                                    runCatching {
                                        app.call(
                                            "account.setActiveLine",
                                            args("server_id" to route.serverId, "index" to l.index),
                                        )
                                    }.onSuccess {
                                        reload++
                                        app.refreshSession()
                                        app.toast("已切到「${l.name}」", ToastKind.Ok)
                                    }.onFailure { app.report(it) }
                                }
                            },
                            onLongPress = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                sheetFor = l
                            },
                        )
                    }
                }
            }

            item("hint") {
                Dim3(
                    "轻点切换生效线路，长按编辑或删除线路",
                    Modifier.padding(horizontal = Sp.x6, vertical = Sp.x12),
                )
            }
        }
    }

    sheetFor?.let { l ->
        LpSheet(onDismiss = { sheetFor = null }, title = l.name) {
            val sheetCardShape = RoundedCornerShape(LpRadius.card)
            Column(
                Modifier.fillMaxWidth()
                    .clip(sheetCardShape)
                    .background(Lp.colors.s2)
                    .border(Dim.hairline, Lp.colors.line, sheetCardShape)
            ) {
                SheetActionRow("编辑线路", LpIcons.pencil) {
                    sheetFor = null
                    editingLine = l
                }
                if (!l.synthetic && lines.size > 1) {
                    SheetHairline()
                    SheetActionRow("删除线路", LpIcons.trash, danger = true) {
                        sheetFor = null
                        scope.launch {
                            runCatching {
                                saveLines(lines.filterNot { it.index == l.index })
                            }.onSuccess {
                                reload++
                                app.refreshSession()
                                app.toast("线路已删除", ToastKind.Ok)
                            }.onFailure { app.report(it) }
                        }
                    }
                }
            }
            Spacer(Modifier.height(Sp.x8))
        }
    }

    editingLine?.let { l ->
        LineEditorDialog(
            title = "编辑线路",
            initName = l.name,
            initUrl = l.url,
            onClose = { editingLine = null },
            onSave = { newName, newUrl ->
                scope.launch {
                    runCatching {
                        val updated = lines.map {
                            if (it.index == l.index) it.copy(
                                name = newName.ifBlank { it.name },
                                url = composeServerUrl(newUrl),
                            ) else it
                        }
                        saveLines(updated)
                    }.onSuccess {
                        editingLine = null
                        reload++
                        app.refreshSession()
                    }.onFailure { app.report(it) }
                }
            },
        )
    }

    if (addingLine) {
        LineEditorDialog(
            title = "添加线路",
            initName = "",
            initUrl = "",
            onClose = { addingLine = false },
            onSave = { newName, newUrl ->
                val url = composeServerUrl(newUrl)
                if (url.isBlank()) return@LineEditorDialog
                scope.launch {
                    runCatching {
                        val base = lines.map { it.copy(synthetic = false) }
                        val name = newName.ifBlank { "线路 ${base.size + 1}" }
                        saveLines(base + Line(base.size, url, name, active = false))
                    }.onSuccess {
                        addingLine = false
                        reload++
                        app.toast("线路已添加", ToastKind.Ok)
                    }.onFailure { app.report(it) }
                }
            },
        )
    }
}

@Composable
private fun LineRow(
    line: Line,
    latency: LatencyState,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
) {
    val c = Lp.colors
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (line.active) c.s2.copy(alpha = 0.72f) else Color.Transparent)
            .lpPressScale(interaction, pressedScale = 0.985f, pressedAlpha = 0.92f)
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                onClick = onTap,
                onLongClick = onLongPress,
            )
            .padding(horizontal = Sp.x16, vertical = Sp.x12),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(if (line.active) c.ok else c.line2)
        )
        Spacer(Modifier.width(Sp.x12))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = line.name,
                    color = c.fg,
                    style = Lp.type.body.copy(fontWeight = if (line.active) FontWeight.SemiBold else FontWeight.Normal),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (line.active) {
                    Spacer(Modifier.width(Sp.x8))
                    LpTag("生效中", ok = true)
                }
            }
            Text(
                text = line.url,
                color = c.fg3,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(top = Sp.x2),
            )
        }
        Spacer(Modifier.width(Sp.x10))
        LatencyBadge(latency)
    }
}

@Composable
private fun LatencyBadge(state: LatencyState) {
    val c = Lp.colors
    when (state) {
        LatencyState.Idle -> Unit
        LatencyState.Probing -> Text(
            text = "…",
            color = c.fg3,
            style = Lp.type.metaNum,
        )
        LatencyState.Failed -> Text(
            text = "超时",
            color = c.bad,
            style = Lp.type.metaNum.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
            modifier = Modifier
                .clip(RoundedCornerShape(LpRadius.tag))
                .background(c.badDim)
                .padding(horizontal = Sp.x8, vertical = Sp.x2),
        )
        is LatencyState.Ok -> {
            val (bg, fg) = when {
                state.ms < 200L -> c.okDim to c.ok
                state.ms < 600L -> c.goldDim to c.gold
                else -> c.badDim to c.bad
            }
            Text(
                text = "${state.ms} ms",
                color = fg,
                style = Lp.type.metaNum.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                modifier = Modifier
                    .clip(RoundedCornerShape(LpRadius.tag))
                    .background(bg)
                    .padding(horizontal = Sp.x8, vertical = Sp.x2),
            )
        }
    }
}

@Composable
private fun LineEditorDialog(
    title: String,
    initName: String,
    initUrl: String,
    onClose: () -> Unit,
    onSave: (String, String) -> Unit,
) {
    var name by remember { mutableStateOf(initName) }
    var url by remember { mutableStateOf(initUrl) }
    LpDialog(onClose, title) {
        LpField(name, { name = it }, "例如：主线路 / 备用线路", label = "线路名称")
        Spacer(Modifier.height(Sp.x10))
        LpField(url, { url = it }, "https://example.com/emby", label = "线路地址")
        Spacer(Modifier.height(Sp.x16))
        Row(horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
            LpButton("取消", onClose, Modifier.weight(1f), BtnKind.Secondary)
            LpButton("保存", {
                val composed = composeServerUrl(url)
                if (composed.isNotBlank()) onSave(name.trim(), composed)
            }, Modifier.weight(1f))
        }
    }
}

/**
 * 编辑服务器图标：支持本地图片与网络图标源。
 */
@Composable
private fun IconDialog(a: Account, onClose: () -> Unit, onChanged: () -> Unit) {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var lib by remember { mutableStateOf<JsonObject?>(null) }
    var q by remember { mutableStateOf("") }
    var newSrc by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    suspend fun load(force: Boolean) {
        lib = runCatching { app.call("prefs.iconLibrary", args("force" to force)) }.getOrNull().obj()
    }
    LaunchedEffect(Unit) { load(false) }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val path = copyToCache(ctx, uri)
        if (path == null) {
            app.toast("这张图读不出来", ToastKind.Error)
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            runCatching {
                app.call("account.setAccountIconFile", args("server_id" to a.id, "file_path" to path))
            }.onSuccess { onChanged(); app.toast("图标已换", ToastKind.Ok); onClose() }
                .onFailure { app.report(it) }
        }
    }

    suspend fun use(url: String) {
        runCatching {
            app.call("account.clearAccountIcon", args("server_id" to a.id))
            app.call("account.updateAccount", args("server_id" to a.id, "icon_url" to url))
        }.onSuccess { onChanged(); app.toast("图标已换", ToastKind.Ok); onClose() }
            .onFailure { app.report(it) }
    }

    val items = lib?.get("items").arr().mapNotNull { it.obj() }
        .filter { q.isBlank() || (it.str("name") ?: "").contains(q, ignoreCase = true) }
    val sources = lib.strList("sources")
    val builtin = lib.long("builtin") ?: 0L

    LpDialog(onClose, "编辑图标") {
        Row(horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
            LpButton("本地图片", { pick.launch(arrayOf("*/*")) }, Modifier.weight(1f), BtnKind.Secondary)
            LpButton("恢复默认", {
                scope.launch {
                    runCatching {
                        app.call("account.clearAccountIcon", args("server_id" to a.id))
                        app.call("account.updateAccount", args("server_id" to a.id, "icon_url" to ""))
                    }.onSuccess { onChanged(); onClose() }.onFailure { app.report(it) }
                }
            }, Modifier.weight(1f), BtnKind.Secondary)
        }
        Spacer(Modifier.height(Sp.x10))
        LpField(q, { q = it }, "搜图标名…", label = "图标库")
        Spacer(Modifier.height(Sp.x10))
        when {
            lib == null -> Dim2("正在取图标库…")
            items.isEmpty() && builtin == 0L && sources.isEmpty() ->
                Dim2("还没有任何图标源。可以在下面加一个，或者直接选本地图片。")
            items.isEmpty() -> Dim2("没有匹配的图标。")
            else -> LazyVerticalGrid(
                GridCells.Adaptive(72.dp),
                Modifier.heightIn(max = 260.dp),
                horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                verticalArrangement = Arrangement.spacedBy(Sp.x8),
            ) {
                items(items.size) { i ->
                    val e = items[i]
                    val url = e.str("url").orEmpty()
                    Box(
                        modifier = Modifier
                            .size(64.dp)
                            .lpGlass(shape = RoundedCornerShape(LpRadius.card), alpha = 0.65f, border = true)
                            .pressable({ scope.launch { use(url) } }),
                        contentAlignment = Alignment.Center,
                    ) {
                        AsyncImage(
                            model = url,
                            contentDescription = e.str("name"),
                            modifier = Modifier.size(48.dp),
                            contentScale = ContentScale.Fit,
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(Sp.x12))
        Dim3(
            if (builtin > 0) "内置图标源 $builtin 个（地址随构建走，不在这儿显示）"
            else "这个构建没有内置图标源。"
        )
        sources.forEach { u ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Dim3(u, Modifier.weight(1f))
                LpButton("移除", {
                    scope.launch { saveSources(app, sources - u); load(true) }
                }, kind = BtnKind.Secondary)
            }
        }
        Spacer(Modifier.height(Sp.x8))
        LpField(newSrc, { newSrc = it }, "粘一个图标源的 JSON 地址", label = "添加网络源")
        Spacer(Modifier.height(Sp.x10))
        Row(horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
            LpButton("关闭", onClose, Modifier.weight(1f), BtnKind.Secondary)
            LpButton("添加源", {
                val u = newSrc.trim()
                if (!u.startsWith("http")) {
                    app.toast("网络源要以 http:// 或 https:// 开头", ToastKind.Error)
                } else {
                    busy = true
                    scope.launch {
                        saveSources(app, sources + u)
                        newSrc = ""
                        load(true)
                        busy = false
                    }
                }
            }, Modifier.weight(1f), loading = busy)
        }
    }
}

private suspend fun saveSources(app: xyz.linplayer.app.data.AppState, list: List<String>) {
    runCatching {
        app.call("prefs.setIconSources", args("sources" to jsonArrayOf(list)))
    }.onFailure { app.report(it) }
}

private fun copyToCache(ctx: android.content.Context, uri: android.net.Uri): String? = runCatching {
    ctx.cacheDir.listFiles { f -> f.name.startsWith("srv-icon-") }?.forEach { it.delete() }
    val dst = java.io.File(ctx.cacheDir, "srv-icon-" + System.currentTimeMillis())
    ctx.contentResolver.openInputStream(uri)!!.use { i -> dst.outputStream().use { o -> i.copyTo(o) } }
    if (dst.length() == 0L) {
        dst.delete()
        return null
    }
    dst.absolutePath
}.getOrNull()
