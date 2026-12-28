package xyz.linplayer.app.tv

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.MarqueeAnimationMode
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import xyz.linplayer.app.data.Block
import xyz.linplayer.app.data.Item
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.block
import xyz.linplayer.app.tv.kit.Badge
import xyz.linplayer.app.tv.kit.InlineError
import xyz.linplayer.app.tv.kit.ProgressLine
import xyz.linplayer.app.tv.kit.ProvideRowKeyline
import xyz.linplayer.app.tv.kit.Skel
import xyz.linplayer.app.tv.kit.TvButton
import xyz.linplayer.app.tv.kit.TvC
import xyz.linplayer.app.tv.kit.TvDim
import xyz.linplayer.app.tv.kit.TvR
import xyz.linplayer.app.tv.kit.TvSp
import xyz.linplayer.app.tv.kit.TvText
import xyz.linplayer.app.tv.kit.TvW
import xyz.linplayer.app.tv.kit.menuKey
import xyz.linplayer.app.tv.kit.tvType
import xyz.linplayer.app.ui.pages.fmtTime
import xyz.linplayer.app.ui.theme.LpIcons

private val PosterCardW = 116.dp
private val PosterCardH = 174.dp // 严格 2:3 电影海报比例

private fun posterPhaseLabel(phase: String): String = when (phase) {
    "probing" -> "检测挂载目录"
    "listing" -> "列举媒体文件"
    "clustering" -> "聚类剧集与影片"
    "ai" -> "AI 智能识别"
    "matching" -> "匹配 TMDB 元数据"
    "saving" -> "更新海报墙索引"
    "done" -> "扫描完成"
    else -> "正在扫描"
}

// ---------------------------------------------------------------- 顶部精简操作栏 + 流式进度胶囊

@Composable
internal fun PosterWallActionBar(
    scrape: TvSourceScrapeState,
    inFolderView: Boolean,
    scanStatus: PosterScanState,
    unmatchedTotal: Long,
    onToggleView: () -> Unit,
    onScan: () -> Unit,
    onCancelScan: () -> Unit,
    onOpenRoots: () -> Unit,
    onOpenUnmatched: () -> Unit,
    onOpenSpace: () -> Unit,
) {
    val t = tvType
    Column(Modifier.fillMaxWidth().padding(horizontal = TvDim.safeH)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(TvSp.x8),
        ) {
            // 当前源名称徽章（不可聚焦，高辨识度磨砂胶囊）
            Row(
                Modifier
                    .height(34.dp)
                    .clip(TvR.pill)
                    .background(Color(0xB316161B))
                    .border(1.dp, Color(0x33D9AE5F), TvR.pill)
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(TvSp.x6),
            ) {
                Icon(
                    if (scrape.isCloudDrive) LpIcons.cloud else LpIcons.folder,
                    null,
                    Modifier.size(15.dp),
                    tint = TvC.acc,
                )
                TvText(
                    scrape.sourceName.ifBlank { cloudDriveDisplayName(scrape.sourceKind) },
                    t.meta,
                    TvC.fg,
                    weight = TvW.semi,
                )
            }

            // 操作按钮组（紧凑胶囊按钮，D-Pad 左右连贯）
            PosterActionPill(
                label = if (inFolderView) "海报墙" else "文件夹",
                icon = if (inFolderView) LpIcons.grid else LpIcons.folder,
                modifier = Modifier.memo("wall.act.view"),
                onClick = onToggleView,
            )

            PosterActionPill(
                label = if (scanStatus.isScanning) "停止扫描" else "立即扫描",
                icon = if (scanStatus.isScanning) LpIcons.close else LpIcons.refresh,
                accent = scanStatus.isScanning,
                modifier = Modifier.memo("wall.act.scan"),
                onClick = { if (scanStatus.isScanning) onCancelScan() else onScan() },
            )

            val rootLabel = if (scrape.scanRoots.isNotEmpty()) "刮削目录 (${scrape.scanRoots.size})" else "刮削目录"
            PosterActionPill(
                label = rootLabel,
                icon = LpIcons.list,
                modifier = Modifier.memo("wall.act.roots"),
                onClick = onOpenRoots,
            )

            val unmatchedLabel = if (unmatchedTotal > 0) "未识别纠偏 ($unmatchedTotal)" else "未识别纠偏"
            PosterActionPill(
                label = unmatchedLabel,
                icon = LpIcons.info,
                accent = unmatchedTotal > 0,
                modifier = Modifier.memo("wall.act.unmatched"),
                onClick = onOpenUnmatched,
            )

            if (scrape.supportsSpaces) {
                PosterActionPill(
                    label = "切换空间",
                    icon = LpIcons.cloud,
                    modifier = Modifier.memo("wall.act.space"),
                    onClick = onOpenSpace,
                )
            }

            Spacer(Modifier.weight(1f))

            // 实时流式刮削进度胶囊（扫描中常驻右上角）
            if (scanStatus.isScanning) {
                ScanProgressCapsule(scanStatus)
            }
        }

        // 离线保护提示条
        if (scanStatus.isOffline || (scanStatus.state == "paused" && scanStatus.error.isNotBlank())) {
            Spacer(Modifier.height(TvSp.x8))
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(TvR.md)
                    .background(Color(0xCC1A1510))
                    .border(1.dp, TvC.warn.copy(alpha = 0.55f), TvR.md)
                    .padding(horizontal = TvSp.x12, vertical = TvSp.x8),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(TvSp.x8),
            ) {
                Icon(LpIcons.info, null, Modifier.size(16.dp), tint = TvC.warn)
                TvText(
                    if (scanStatus.isOffline) "存储目录当前离线（海报墙索引与观影记录已完整保留）"
                    else scanStatus.error,
                    t.meta,
                    TvC.warn,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun PosterActionPill(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    accent: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val src = remember { MutableInteractionSource() }
    val focused by src.collectIsFocusedAsState()
    Surface(
        onClick = onClick,
        interactionSource = src,
        modifier = modifier.height(34.dp),
        shape = ClickableSurfaceDefaults.shape(TvR.pill),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.05f, pressedScale = 0.97f),
        border = ClickableSurfaceDefaults.border(
            border = Border(
                BorderStroke(1.dp, if (accent) TvC.acc.copy(alpha = 0.55f) else Color(0x26FFFFFF)),
                shape = TvR.pill,
            ),
            focusedBorder = Border(BorderStroke(2.dp, TvC.focus), shape = TvR.pill),
        ),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (accent) Color(0x2BD9AE5F) else Color(0xA6141418),
            contentColor = if (accent) TvC.acc else TvC.fg,
            focusedContainerColor = TvC.focus,
            focusedContentColor = TvC.onFocus,
        ),
    ) {
        Row(
            Modifier.fillMaxHeight().padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(icon, null, Modifier.size(15.dp))
            Text(
                text = label,
                fontSize = 12.5.sp,
                fontWeight = if (focused || accent) TvW.semi else TvW.medium,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun ScanProgressCapsule(status: PosterScanState) {
    Column(
        Modifier
            .widthIn(min = 180.dp, max = 270.dp)
            .clip(TvR.md)
            .background(Color(0xCC14141A))
            .border(1.dp, TvC.acc.copy(alpha = 0.5f), TvR.md)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        val text = buildString {
            append(posterPhaseLabel(status.phase))
            if (status.totalDiscovered > 0) {
                append(" ${status.scannedFiles}/${status.totalDiscovered}")
            } else if (status.scannedFiles > 0) {
                append(" ${status.scannedFiles}")
            }
            if (status.matched > 0) append(" · 匹配 ${status.matched}")
        }
        TvText(text, 11.sp, TvC.acc, weight = TvW.semi)
        if (status.currentName.isNotBlank()) {
            TvText(status.currentName, 10.5.sp, TvC.fg2)
        }
        Spacer(Modifier.height(3.dp))
        if (status.totalDiscovered > 0) {
            val frac = (status.scannedFiles.toFloat() / status.totalDiscovered.toFloat()).coerceIn(0f, 1f)
            LinearProgressIndicator(
                progress = { frac },
                modifier = Modifier.fillMaxWidth().height(3.dp).clip(TvR.pill),
                color = TvC.acc,
                trackColor = TvC.surface3,
            )
        } else {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().height(3.dp).clip(TvR.pill),
                color = TvC.acc,
                trackColor = TvC.surface3,
            )
        }
    }
}

// ---------------------------------------------------------------- 动态 Backdrop Hero 信息区

@Composable
internal fun PosterWallHeroInfo(
    item: Item?,
    meta: HeroDetailCache?,
    sourceName: String,
) {
    val titleShadow = remember { Shadow(color = Color(0xCC000000), offset = Offset(0f, 2f), blurRadius = 12f) }
    Box(
        Modifier
            .fillMaxWidth()
            .height(178.dp)
            .padding(horizontal = TvDim.safeH),
        contentAlignment = Alignment.BottomStart,
    ) {
        if (item == null) {
            Column(Modifier.padding(bottom = TvSp.x12)) {
                Skel(Modifier.width(120.dp).height(14.dp), TvR.sm)
                Spacer(Modifier.height(TvSp.x8))
                Skel(Modifier.width(300.dp).height(30.dp), TvR.sm)
                Spacer(Modifier.height(TvSp.x8))
                Skel(Modifier.width(420.dp).height(16.dp), TvR.sm)
            }
        } else {
            Crossfade(
                targetState = item.id,
                animationSpec = tween(220),
                label = "posterHeroText",
            ) { _ ->
                val rating = meta?.rating ?: item.rating?.takeIf { it > 0 }
                val year = meta?.year ?: item.year
                val genres = (meta?.genres?.takeIf { it.isNotEmpty() } ?: item.genres).take(3)
                val runtimeSecs = (meta?.runtimeSecs ?: item.runtimeSecs).takeIf { it > 0 }
                val overview = meta?.overview?.takeIf { it.isNotBlank() }
                    ?: meta?.tagline?.takeIf { it.isNotBlank() }
                    ?: ""
                val kindLabel = when {
                    item.isSeries -> "剧集"
                    item.isEpisode -> "分集"
                    item.type.equals("Movie", true) -> "电影"
                    else -> "影片"
                }

                Column(
                    Modifier.widthIn(max = 560.dp).padding(bottom = TvSp.x12),
                    verticalArrangement = Arrangement.spacedBy(TvSp.x6),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(TvSp.x8),
                    ) {
                        Badge(kindLabel, Color(0x2AD9AE5F), TvC.acc)
                        if (rating != null && rating > 0) {
                            Text(
                                text = "★ %.1f".format(rating),
                                color = TvC.acc,
                                fontSize = 13.sp,
                                fontWeight = TvW.bold,
                            )
                        }
                        if (year != null) {
                            Text(year.toString(), color = TvC.fg2, fontSize = 13.sp, fontWeight = TvW.medium)
                        }
                        if (runtimeSecs != null) {
                            Text(fmtTime(runtimeSecs), color = TvC.fg2, fontSize = 13.sp)
                        }
                        if (genres.isNotEmpty()) {
                            Text(
                                genres.joinToString(" · "),
                                color = Color(0xCCF5F5F7),
                                fontSize = 12.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    Text(
                        text = cardTitleOf(item),
                        style = TextStyle(
                            color = TvC.fg,
                            fontSize = 28.sp,
                            lineHeight = 34.sp,
                            fontWeight = TvW.bold,
                            shadow = titleShadow,
                        ),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )

                    if (overview.isNotBlank()) {
                        Text(
                            text = overview,
                            color = Color(0xCCF5F5F7),
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    } else {
                        Text(
                            text = "来自「$sourceName」 · 按确认键查看详情或立即播放，长按打开快捷菜单",
                            color = TvC.fg3,
                            fontSize = 12.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------- 多行类 Emby 横向海报泳道

internal fun LazyListScope.posterLane(
    key: String,
    title: String,
    block: Block<List<Item>>,
    focusFirst: Boolean,
    isUnmatched: Boolean = false,
    onFocus: (Item) -> Unit,
    onOpen: (Item) -> Unit,
    onMenu: (Item) -> Unit,
) {
    if (block is Block.Ok && block.value.isEmpty()) return
    if (block is Block.Fail && block.isSilent) return
    item("lane.$key") {
        Column(Modifier.padding(top = TvSp.x16)) {
            val countMeta = (block as? Block.Ok)?.value?.size?.let { "$it 项" }
            Row(
                Modifier.padding(horizontal = TvDim.safeH),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(3.dp, 15.dp)
                        .clip(TvR.pill)
                        .background(if (isUnmatched) TvC.warn else TvC.acc)
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = title,
                    color = TvC.fg,
                    fontSize = 16.sp,
                    fontWeight = TvW.semi,
                    maxLines = 1,
                )
                if (countMeta != null) {
                    Spacer(Modifier.width(10.dp))
                    Text(countMeta, color = TvC.fg3, fontSize = 12.sp, fontWeight = TvW.medium)
                }
            }
            Spacer(Modifier.height(TvSp.x8))
            when (block) {
                is Block.Loading -> Row(
                    Modifier.padding(start = TvDim.safeH),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    repeat(6) { Skel(Modifier.size(PosterCardW, PosterCardH), TvR.md) }
                }
                is Block.Fail -> InlineError(block.message, Modifier.padding(start = TvDim.safeH))
                is Block.Ok -> ProvideRowKeyline(TvDim.safeH) {
                    LazyRow(
                        contentPadding = PaddingValues(start = TvDim.safeH, end = TvDim.safeH, top = 10.dp, bottom = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        itemsIndexed(block.value, key = { idx, it -> "${key}_${it.id}_$idx" }) { idx, item ->
                            CinemaPosterCard(
                                item = item,
                                isUnmatched = isUnmatched,
                                modifier = Modifier
                                    .memo("wall.$key.${item.id}", initial = focusFirst && idx == 0)
                                    .onFocusChanged { if (it.isFocused) onFocus(item) },
                                onClick = { onOpen(item) },
                                onLongClick = { onMenu(item) },
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 2:3 影院级圆角海报卡片：
 * - D-Pad 聚焦 1.06x 放大 + 纯白外描边；
 * - 右上角评分角标（香槟金 ★）；
 * - 左下角年份 / 集数徽章；
 * - 底部播放进度条 + 聚焦标题跑马灯。
 */
@Composable
private fun CinemaPosterCard(
    item: Item,
    isUnmatched: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val app = LocalApp.current
    val t = tvType
    val src = remember { MutableInteractionSource() }
    val focused by src.collectIsFocusedAsState()
    val posterUrl = item.posterUrl?.let { app.proxiedImage(it, 360) } ?: app.itemImageUrl(item, "Primary", 360)

    Column(Modifier.width(PosterCardW)) {
        Surface(
            onClick = onClick,
            onLongClick = onLongClick,
            interactionSource = src,
            modifier = modifier.size(PosterCardW, PosterCardH).menuKey(onLongClick),
            shape = ClickableSurfaceDefaults.shape(TvR.md),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.06f, pressedScale = 0.98f),
            border = ClickableSurfaceDefaults.border(
                border = Border(BorderStroke(1.dp, Color(0x1FFFFFFF)), shape = TvR.md),
                focusedBorder = Border(BorderStroke(2.5.dp, TvC.focus), inset = 3.dp, shape = TvR.md),
            ),
            colors = ClickableSurfaceDefaults.colors(
                containerColor = TvC.surface1,
                focusedContainerColor = TvC.surface1,
            ),
        ) {
            Box(Modifier.fillMaxSize()) {
                TvImage(posterUrl)

                // 底部微暗渐变托底，确保左下角徽章清晰可读
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                        .align(Alignment.BottomCenter)
                        .background(
                            Brush.verticalGradient(
                                0f to Color.Transparent,
                                1f to Color(0xCC000000),
                            )
                        )
                )

                // 左上角已看 / 未识别标识
                when {
                    isUnmatched -> Badge("未识别", Color(0xD9D9AE5F), Color.Black, Modifier.align(Alignment.TopStart).padding(6.dp))
                    item.played -> Box(
                        Modifier
                            .align(Alignment.TopStart)
                            .padding(6.dp)
                            .size(18.dp)
                            .clip(TvR.pill)
                            .background(TvC.ok),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(LpIcons.check, null, Modifier.size(11.dp), tint = Color(0xFF062418))
                    }
                }

                // 右上角评分角标
                item.rating?.takeIf { it > 0 }?.let { r ->
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp)
                            .clip(TvR.sm)
                            .background(Color(0xCC0A0A0E))
                            .border(0.6.dp, Color(0x40D9AE5F), TvR.sm)
                            .padding(horizontal = 5.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = "★ %.1f".format(r),
                            color = TvC.acc,
                            fontSize = 10.5.sp,
                            fontWeight = TvW.bold,
                            maxLines = 1,
                        )
                    }
                }

                // 左下角年份 / 集数徽章
                val bottomBadge = when {
                    item.isEpisode && item.seasonNo != null && item.episodeNo != null -> "S${item.seasonNo}E${item.episodeNo}"
                    item.isSeries && item.unplayed > 0 -> "${item.unplayed} 集"
                    item.year != null -> item.year.toString()
                    else -> null
                }
                if (bottomBadge != null) {
                    Box(
                        Modifier
                            .align(Alignment.BottomStart)
                            .padding(start = 6.dp, bottom = if (item.progress > 0f) 9.dp else 6.dp)
                            .clip(TvR.sm)
                            .background(Color(0xCC0C0C10))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = bottomBadge,
                            color = Color(0xF0F5F5F7),
                            fontSize = 10.5.sp,
                            fontWeight = TvW.semi,
                            maxLines = 1,
                        )
                    }
                }

                if (item.progress > 0f) {
                    ProgressLine(item.progress, Modifier.align(Alignment.BottomStart))
                }
            }
        }

        Spacer(Modifier.height(TvSp.x6))
        if (focused) {
            Text(
                text = cardTitleOf(item),
                modifier = Modifier.basicMarquee(
                    Int.MAX_VALUE,
                    MarqueeAnimationMode.Immediately,
                    repeatDelayMillis = 1200,
                    velocity = 30.dp,
                ),
                color = TvC.fg,
                fontSize = t.body,
                fontWeight = TvW.semi,
                maxLines = 1,
                overflow = TextOverflow.Clip,
            )
        } else {
            TvText(cardTitleOf(item), t.body, TvC.fg, weight = TvW.medium)
        }
        val sub = item.genres.take(2).joinToString(" · ").ifBlank { posterSubOf(item) }
        if (sub.isNotBlank()) {
            TvText(sub, t.meta, TvC.fg3)
        }
    }
}

// ---------------------------------------------------------------- 空状态引导卡片

@Composable
internal fun PosterWallEmptyCard(
    scrape: TvSourceScrapeState,
    isScanning: Boolean,
    onPickRoots: () -> Unit,
    onScanNow: () -> Unit,
    onSwitchFolder: () -> Unit,
) {
    val t = tvType
    val noRoots = scrape.scanRoots.isEmpty()
    Column(
        Modifier
            .width(560.dp)
            .clip(TvR.lg)
            .background(Color(0xE6141418))
            .border(1.dp, TvC.lineStrong, TvR.lg)
            .padding(horizontal = TvSp.x32, vertical = TvSp.x24),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .size(58.dp)
                .clip(TvR.lg)
                .background(TvC.accDim)
                .border(1.dp, TvC.acc.copy(alpha = 0.45f), TvR.lg),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (scrape.isCloudDrive) LpIcons.cloud else LpIcons.folder,
                null,
                Modifier.size(28.dp),
                tint = TvC.acc,
            )
        }
        Spacer(Modifier.height(TvSp.x16))
        TvText(
            if (noRoots) "打造专属大屏海报墙" else if (isScanning) "正在为您刮削影视海报…" else "媒体库还没有入库影片",
            t.headline,
            TvC.fg,
            weight = TvW.bold,
        )
        Spacer(Modifier.height(TvSp.x8))
        TvText(
            if (noRoots) {
                "选择「${scrape.sourceName}」中的电影或剧集目录，自动匹配 TMDB 高清海报、背景大图、评分与分集简介。"
            } else {
                "已配置 ${scrape.scanRoots.size} 个刮削目录，点击下方立即扫描，或随时切换到文件夹视图直接浏览播放。"
            },
            t.body,
            TvC.fg2,
            maxLines = 3,
        )
        Spacer(Modifier.height(TvSp.x20))
        Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x12)) {
            TvButton(
                label = if (noRoots) "选择刮削目录" else "立即扫描",
                icon = if (noRoots) LpIcons.folder else LpIcons.refresh,
                primary = true,
                modifier = Modifier.memo("wall.empty.primary", initial = true),
                onClick = { if (noRoots) onPickRoots() else onScanNow() },
            )
            TvButton(
                label = if (noRoots) "全盘立即扫描" else "管理刮削目录",
                icon = if (noRoots) LpIcons.refresh else LpIcons.list,
                modifier = Modifier.memo("wall.empty.secondary"),
                onClick = { if (noRoots) onScanNow() else onPickRoots() },
            )
            TvButton(
                label = "文件夹视图",
                icon = LpIcons.folder,
                modifier = Modifier.memo("wall.empty.folder"),
                onClick = onSwitchFolder,
            )
        }
    }
}
