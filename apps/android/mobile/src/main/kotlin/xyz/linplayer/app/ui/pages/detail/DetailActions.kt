package xyz.linplayer.app.ui.pages

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import xyz.linplayer.app.data.AppState
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.ui.components.Hairline
import xyz.linplayer.app.ui.components.Layer
import xyz.linplayer.app.ui.components.OptRow
import xyz.linplayer.app.ui.components.lpGlass
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.ui.theme.Dim
import xyz.linplayer.app.ui.theme.LocalMotionScale
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpDuration
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.LpSpring
import xyz.linplayer.app.ui.theme.Sp
import xyz.linplayer.app.ui.theme.lpPressScale
import xyz.linplayer.app.ui.theme.lpTween

/** 同看双人线性图标（对齐 LpIcons 24×24、strokeWidth 1.9f 规范）。 */
private val WatchPartyIcon: ImageVector by lazy {
    val b = ImageVector.Builder(
        name = "watchParty",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    )
    val d = "M15 9.5a3 3 0 1 1-6 0 3 3 0 0 1 6 0M5.5 19v-1.2a4.2 4.2 0 0 1 4.2-4.2h4.6a4.2 4.2 0 0 1 4.2 4.2V19M18.2 7.5a2.2 2.2 0 0 1 0 4.4M21.5 19v-1a3 3 0 0 0-2-2.8M5.8 7.5a2.2 2.2 0 0 0 0 4.4M2.5 19v-1a3 3 0 0 1 2-2.8"
    b.addPath(
        PathParser().parsePathString(d).toNodes(),
        fill = null,
        stroke = SolidColor(Color.Black),
        strokeLineWidth = 1.9f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
    )
    b.build()
}



/** 主播放胶囊按钮：有播放进度时将进度条内嵌进按钮内部并伴随平滑填充动效，支持短按起播与长按切内核。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun DetailPlayButton(
    text: String,
    progress: Float,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Lp.colors
    val motionScale = LocalMotionScale.current
    val shape = RoundedCornerShape(LpRadius.pill)
    val src = remember { MutableInteractionSource() }
    val clamped = progress.coerceIn(0f, 1f)
    val animProgress by animateFloatAsState(
        targetValue = clamped,
        animationSpec = if (motionScale <= 0f) tween(0) else LpSpring.smooth(),
        label = "detailPlayProgress",
    )

    val hasProgress = clamped > 0.005f
    Box(
        modifier = modifier
            .height(48.dp)
            .lpPressScale(src)
            .then(
                if (hasProgress) {
                    Modifier.lpGlass(shape = shape, alpha = 0.78f, border = true)
                } else {
                    Modifier.clip(shape).background(c.fg)
                },
            )
            .combinedClickable(
                interactionSource = src,
                indication = null,
                onClick = onClick,
                onLongClick = onLongClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (hasProgress) {
            // 进度填充层（从左向右平滑填充）
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .drawWithContent {
                        val fillW = size.width * animProgress
                        if (fillW > 0f) {
                            clipRect(right = fillW) {
                                drawRect(color = c.fg)
                            }
                        }
                    },
            )
            // 未填充区域前景（亮色文字/图标）
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                modifier = Modifier.padding(horizontal = Sp.x16),
            ) {
                Icon(LpIcons.play, contentDescription = null, modifier = Modifier.size(16.dp), tint = c.fg)
                Text(
                    text = text,
                    color = c.fg,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            // 已填充区域前景（反色文字/图标，随进度条宽度裁切）
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .drawWithContent {
                        val fillW = size.width * animProgress
                        if (fillW > 0f) {
                            clipRect(right = fillW) {
                                this@drawWithContent.drawContent()
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                    modifier = Modifier.padding(horizontal = Sp.x16),
                ) {
                    Icon(LpIcons.play, contentDescription = null, modifier = Modifier.size(16.dp), tint = c.bg)
                    Text(
                        text = text,
                        color = c.bg,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                modifier = Modifier.padding(horizontal = Sp.x16),
            ) {
                Icon(LpIcons.play, contentDescription = null, modifier = Modifier.size(16.dp), tint = c.bg)
                Text(
                    text = text,
                    color = c.bg,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** 单排轻量图标动作：收藏（红心）、已看（绿勾）、下载、[同看（仅 UHD 原生）]、换源。 */
@Composable
internal fun DetailActionRow(
    favorite: Boolean,
    played: Boolean,
    showWatchParty: Boolean = false,
    creatingParty: Boolean = false,
    onFavorite: () -> Unit,
    onPlayed: () -> Unit,
    onDownload: () -> Unit,
    onWatchParty: () -> Unit = {},
    onSwitchSource: () -> Unit,
) {
    val c = Lp.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = if (showWatchParty) Sp.x8 else Sp.x16,
                end = if (showWatchParty) Sp.x8 else Sp.x16,
                top = Sp.x12,
            ),
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        MonoActionButton(
            icon = if (favorite) LpIcons.heartOn else LpIcons.heart,
            label = "收藏",
            active = favorite,
            activeTint = c.bad,
            compact = showWatchParty,
            onClick = onFavorite,
        )
        MonoActionButton(
            icon = LpIcons.check,
            label = "已看",
            active = played,
            activeTint = c.ok,
            compact = showWatchParty,
            onClick = onPlayed,
        )
        MonoActionButton(
            icon = LpIcons.download,
            label = "下载",
            active = false,
            activeTint = c.fg,
            compact = showWatchParty,
            onClick = onDownload,
        )
        if (showWatchParty) {
            MonoActionButton(
                icon = WatchPartyIcon,
                label = if (creatingParty) "创建中" else "同看",
                active = creatingParty,
                activeTint = c.gold,
                compact = true,
                onClick = onWatchParty,
            )
        }
        MonoActionButton(
            icon = LpIcons.search,
            label = "换源",
            active = false,
            activeTint = c.fg,
            compact = showWatchParty,
            onClick = onSwitchSource,
        )
    }
}

@Composable
private fun MonoActionButton(
    icon: ImageVector,
    label: String,
    active: Boolean,
    activeTint: Color,
    compact: Boolean = false,
    onClick: () -> Unit,
) {
    val c = Lp.colors
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(LpRadius.card))
            .pressable(onClick)
            .padding(horizontal = if (compact) Sp.x8 else Sp.x12, vertical = Sp.x6),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .lpGlass(
                    shape = RoundedCornerShape(LpRadius.pill),
                    alpha = if (active) 0.88f else 0.70f,
                    border = true,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                modifier = Modifier.size(19.dp),
                tint = if (active) activeTint else c.fg2,
            )
        }
        Spacer(Modifier.height(Sp.x6))
        Text(
            text = label,
            color = if (active) c.fg else c.fg3,
            fontSize = 11.sp,
            fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
            maxLines = 1,
        )
    }
}

/**
 * 纵向独立列表行选择器（版本 / 音频 / 字幕 / 线路）：
 * - 每项独立一行，展示标签 + 当前选中项 + 多选项时右侧展开箭头；
 * - 点击存在多个可选项的行时，在该行正下方平滑展开可滚动选项列表，点选后自动收起。
 */
@Composable
internal fun ConfigSelectorList(
    app: AppState,
    scope: kotlinx.coroutines.CoroutineScope,
    versions: List<Version>,
    pickedVersion: String?,
    onPickVersion: (String?) -> Unit,
    ver: Version?,
    audioLang: String?,
    onPickAudio: (String) -> Unit,
    subLang: String?,
    onPickSub: (String) -> Unit,
    lineLabel: String?,
    lineOptions: List<Pair<Int, String>>,
    activeLineIdx: Int,
    serverId: String?,
    serverName: String?,
    onLineChanged: (Int, String) -> Unit,
    onManageLines: () -> Unit,
    expandedKey: String?,
    onToggleExpand: (String) -> Unit,
) {
    val c = Lp.colors
    val versionVal = when {
        pickedVersion != null -> versions.firstOrNull { it.id == pickedVersion }?.name ?: "已选"
        versions.size > 1 -> "自动"
        else -> ver?.name ?: "默认"
    }
    val audioStreams = ver?.of("Audio").orEmpty()
    val audioLangs = remember(audioStreams) { audioStreams.mapNotNull { it.lang }.distinct() }
    val subStreams = ver?.of("Subtitle").orEmpty()
    val audioVal = trackShortLabel(audioStreams, audioLang)
    val subVal = trackShortLabel(subStreams, subLang, subOff = subLang == "")
    val lineVal = lineLabel ?: "默认"

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = Sp.x16, end = Sp.x16, top = 14.dp),
        verticalArrangement = Arrangement.spacedBy(Sp.x8),
    ) {
        // 1. 版本
        ConfigSelectorRow(
            icon = LpIcons.version,
            label = "版本",
            value = versionVal,
            highlighted = pickedVersion != null,
            expandable = versions.size > 1,
            expanded = expandedKey == "version",
            onHeaderClick = { if (versions.size > 1) onToggleExpand("version") },
        ) {
            val autoSub = defaultVersion(versions)?.name?.let { "规则匹配 · $it" }
                ?: "交由核心层自动选择"
            OptRow(
                label = "自动",
                onClick = {
                    onPickVersion(null)
                    onToggleExpand("version")
                },
                sub = autoSub,
                selected = pickedVersion == null,
            )
            versions.forEach { v ->
                OptRow(
                    label = v.name,
                    onClick = {
                        onPickVersion(v.id)
                        onToggleExpand("version")
                    },
                    sub = listOfNotNull(
                        v.container?.uppercase(),
                        fmtSize(v.sizeBytes),
                        fmtRate(v.bitrate),
                    ).joinToString(" · ").takeIf { it.isNotEmpty() },
                    selected = pickedVersion == v.id,
                    badge = if (v.preferred) "正则选中" else null,
                )
            }
        }

        // 2. 音频
        val audioExpandable = audioLangs.size > 1
        ConfigSelectorRow(
            icon = LpIcons.audio,
            label = "音频",
            value = audioVal,
            highlighted = !audioLang.isNullOrEmpty(),
            expandable = audioExpandable,
            expanded = expandedKey == "audio",
            onHeaderClick = { if (audioExpandable) onToggleExpand("audio") },
        ) {
            audioLangs.forEach { l ->
                OptRow(
                    label = langCn(l) ?: l,
                    onClick = {
                        onPickAudio(l)
                        onToggleExpand("audio")
                    },
                    sub = audioStreams.firstOrNull { it.lang == l }?.label,
                    selected = l == audioLang,
                )
            }
        }

        // 3. 字幕
        val subExpandable = subStreams.isNotEmpty()
        ConfigSelectorRow(
            icon = LpIcons.sub,
            label = "字幕",
            value = subVal,
            highlighted = subLang != null,
            expandable = subExpandable,
            expanded = expandedKey == "sub",
            onHeaderClick = { if (subExpandable) onToggleExpand("sub") },
        ) {
            subStreams.forEach { st ->
                OptRow(
                    label = st.label.ifBlank { langCn(st.lang) ?: "字幕轨 ${st.index}" },
                    onClick = {
                        val lang = st.lang.orEmpty()
                        onPickSub(lang)
                        onToggleExpand("sub")
                    },
                    sub = st.langAndCodec + if (st.isExternal) " · 外挂" else "",
                    selected = !subLang.isNullOrEmpty() && st.lang == subLang,
                )
            }
            OptRow(
                label = "不显示字幕",
                onClick = {
                    onPickSub("")
                    onToggleExpand("sub")
                },
                selected = subLang == "",
            )
        }

        // 4. 线路
        val lineExpandable = lineOptions.size > 1 && serverId != null
        ConfigSelectorRow(
            icon = LpIcons.line,
            label = "线路",
            value = lineVal,
            highlighted = false,
            expandable = lineExpandable,
            hasChevronWhenStatic = serverId != null,
            expanded = expandedKey == "line",
            onHeaderClick = {
                if (lineExpandable) {
                    onToggleExpand("line")
                } else if (serverId != null) {
                    onManageLines()
                }
            },
        ) {
            lineOptions.forEach { (idx, name) ->
                OptRow(
                    label = name,
                    onClick = {
                        onToggleExpand("line")
                        if (idx != activeLineIdx && serverId != null) {
                            scope.launch {
                                runCatching {
                                    app.call(
                                        "account.setActiveLine",
                                        args("server_id" to serverId, "index" to idx),
                                    )
                                }.onSuccess {
                                    onLineChanged(idx, name)
                                    app.refreshSession()
                                    app.toast("已切到「$name」", ToastKind.Ok)
                                }.onFailure { app.report(it) }
                            }
                        }
                    },
                    sub = serverName,
                    selected = idx == activeLineIdx,
                )
            }
            if (serverId != null) {
                OptRow(
                    label = "管理线路",
                    onClick = {
                        onToggleExpand("line")
                        onManageLines()
                    },
                    sub = "测速或编辑服务器线路",
                )
            }
        }
    }
}

@Composable
private fun ConfigSelectorRow(
    icon: ImageVector,
    label: String,
    value: String,
    highlighted: Boolean,
    expandable: Boolean,
    expanded: Boolean,
    hasChevronWhenStatic: Boolean = false,
    onHeaderClick: () -> Unit,
    optionsContent: @Composable () -> Unit,
) {
    val c = Lp.colors
    val motionScale = LocalMotionScale.current
    val sizeSpec: FiniteAnimationSpec<IntSize> = remember(motionScale) {
        if (motionScale <= 0f) tween(0) else LpSpring.smooth()
    }
    val chevRot by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = if (motionScale <= 0f) tween(0) else LpSpring.snappy(),
        label = "cfgChev",
    )
    val shape = RoundedCornerShape(LpRadius.card)
    val clickable = expandable || hasChevronWhenStatic

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .lpGlass(shape = shape, alpha = if (highlighted || expanded) 0.84f else 0.72f, border = true)
            .animateContentSize(animationSpec = sizeSpec),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = Dim.tap)
                .then(if (clickable) Modifier.pressable(onHeaderClick) else Modifier)
                .padding(horizontal = Sp.x12, vertical = Sp.x10),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp), tint = c.fg2)
            Spacer(Modifier.width(Sp.x10))
            Text(
                text = label,
                color = c.fg2,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
            Spacer(Modifier.width(Sp.x12))
            Text(
                text = value,
                color = c.fg,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.End,
                modifier = Modifier.weight(1f),
            )
            if (expandable) {
                Icon(
                    LpIcons.chevD,
                    contentDescription = if (expanded) "收起" else "展开",
                    modifier = Modifier
                        .padding(start = Sp.x8)
                        .size(16.dp)
                        .graphicsLayer { rotationZ = chevRot },
                    tint = c.fg3,
                )
            } else if (hasChevronWhenStatic) {
                Icon(
                    LpIcons.chevR,
                    contentDescription = null,
                    modifier = Modifier.padding(start = Sp.x8).size(16.dp),
                    tint = c.fg3,
                )
            }
        }
        AnimatedVisibility(
            visible = expandable && expanded,
            enter = fadeIn(lpTween(LpDuration.fast)) + expandVertically(LpSpring.smooth()),
            exit = fadeOut(lpTween(LpDuration.fast)) + shrinkVertically(LpSpring.smooth()),
        ) {
            val blockParentScroll = remember {
                object : NestedScrollConnection {
                    override fun onPostScroll(
                        consumed: Offset,
                        available: Offset,
                        source: NestedScrollSource,
                    ): Offset = available

                    override suspend fun onPostFling(
                        consumed: Velocity,
                        available: Velocity,
                    ): Velocity = available
                }
            }
            Column(Modifier.fillMaxWidth()) {
                Hairline(Modifier.padding(horizontal = Sp.x12))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 220.dp)
                        .nestedScroll(blockParentScroll)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = Sp.x6, vertical = Sp.x6),
                ) {
                    optionsContent()
                }
            }
        }
    }
}

/* ───────────────────────────── 简介与标签 ───────────────────────────── */

/**
 * 统一半透明玻璃标签区（置于标题 / 元信息区下方，不再混入简介正文）。
 * 所有可点击 Facet 与静态信息标签统一使用 `LpRadius.tag`（6.dp）+ `lpGlass`。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DetailTagRow(
    jumps: List<Triple<String, String, String>>,
    plain: List<String>,
    centered: Boolean,
    onFacet: (kind: String, value: String, label: String) -> Unit,
) {
    val c = Lp.colors
    val tagShape = RoundedCornerShape(LpRadius.tag)
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = Sp.x16, end = Sp.x16, top = Sp.x10),
        horizontalArrangement = if (centered) {
            Arrangement.spacedBy(Sp.x6, Alignment.CenterHorizontally)
        } else {
            Arrangement.spacedBy(Sp.x6)
        },
        verticalArrangement = Arrangement.spacedBy(Sp.x6),
    ) {
        jumps.forEach { (kind, value, label) ->
            val src = remember { MutableInteractionSource() }
            Text(
                text = label,
                color = c.fg2,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                modifier = Modifier
                    .lpPressScale(src, pressedScale = 0.95f)
                    .lpGlass(shape = tagShape, alpha = 0.72f, border = true)
                    .clickable(interactionSource = src, indication = null) {
                        onFacet(kind, value, label)
                    }
                    .padding(horizontal = Sp.x8, vertical = Sp.x4),
            )
        }
        plain.forEach { p ->
            Text(
                text = p,
                color = c.fg2,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                modifier = Modifier
                    .lpGlass(shape = tagShape, alpha = 0.64f, border = true)
                    .padding(horizontal = Sp.x8, vertical = Sp.x4),
            )
        }
    }
}

/**
 * 可展开 2 行简介：使用 `animateContentSize(LpSpring.smooth())` 平滑过渡。
 */
@Composable
internal fun ExpandableOverview(text: String) {
    val c = Lp.colors
    val motionScale = LocalMotionScale.current
    val sizeSpec: FiniteAnimationSpec<IntSize> = remember(motionScale) {
        if (motionScale <= 0f) tween(0) else LpSpring.smooth()
    }
    var expanded by remember { mutableStateOf(false) }

    Layer(
        m = Modifier.padding(start = Sp.x16, end = Sp.x16, top = Sp.x16),
        corner = LpRadius.card,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .animateContentSize(animationSpec = sizeSpec)
                .clickable { expanded = !expanded }
                .padding(horizontal = Sp.x16, vertical = Sp.x12),
        ) {
            Text(
                text = text,
                color = c.fg2,
                style = Lp.type.body,
                maxLines = if (expanded) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(Sp.x6))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (expanded) "收起" else "展开详情",
                    color = c.fg3,
                    style = Lp.type.meta.copy(fontWeight = FontWeight.Medium),
                )
            }
        }
    }
}

private fun trackShortLabel(
    streams: List<Stream>?,
    prefer: String?,
    subOff: Boolean = false,
): String {
    if (subOff) return "关闭"
    val ss = streams.orEmpty()
    if (ss.isEmpty()) return "无"
    val hit = prefer?.takeIf { it.isNotEmpty() }?.let { p -> ss.firstOrNull { it.lang == p } }
    val use = hit ?: ss.firstOrNull { it.isDefault } ?: ss.first()
    return langCn(use.lang) ?: use.label.ifBlank { use.codec.uppercase() }
}
