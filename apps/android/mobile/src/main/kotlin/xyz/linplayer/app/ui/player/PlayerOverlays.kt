package xyz.linplayer.app.ui.player

import xyz.linplayer.app.ui.theme.lpTween
import xyz.linplayer.app.ui.theme.LpTheme
import xyz.linplayer.app.ui.theme.LpDuration
import xyz.linplayer.app.data.Item
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.animation.fadeOut
import androidx.compose.animation.fadeIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import xyz.linplayer.app.data.ToastKind
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import xyz.linplayer.app.ui.components.Dim3
import xyz.linplayer.app.ui.components.lpGlass
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.ui.pages.fmtTime
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpR as R
import xyz.linplayer.app.ui.theme.Sp
import xyz.linplayer.app.ui.theme.lpPressScale
import kotlin.math.abs

@Composable
internal fun PlayerOpeningCurtain(
    app: xyz.linplayer.app.data.AppState,
    openFailed: Boolean,
    buffering: Boolean,
    failReason: String?,
    allowEngineSwitch: Boolean,
    engine: String,
    onRetry: () -> Unit,
    onSwitchEngine: (String) -> Unit,
    onLeave: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var reportSending by remember { mutableStateOf(false) }
    var reportSent by remember { mutableStateOf(false) }
    Box(
        Modifier.fillMaxSize().background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        if (openFailed) Column(
            Modifier.padding(horizontal = Sp.x26),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("这一片没能播起来", color = Color.White, style = Lp.type.section)
            Spacer(Modifier.height(Sp.x8))
            Dim3(failReason ?: "原因还没拿到。设置 → 存储与数据目录 → 导出日志。", maxLines = 6)
            Spacer(Modifier.height(Sp.x16))
            Row(
                horizontalArrangement = Arrangement.spacedBy(Sp.x10),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                xyz.linplayer.app.ui.components.LpButton(
                    "重试",
                    onClick = {
                        reportSent = false
                        onRetry()
                    },
                    kind = xyz.linplayer.app.ui.components.BtnKind.Primary,
                )
                if (allowEngineSwitch) {
                    val nextEngine = if (engine == "exo") "mpv" else "exo"
                    val nextLabel = if (nextEngine == "exo") "切换 ExoPlayer" else "切换 mpv"
                    xyz.linplayer.app.ui.components.LpButton(
                        nextLabel,
                        onClick = {
                            reportSent = false
                            onSwitchEngine(nextEngine)
                        },
                        kind = xyz.linplayer.app.ui.components.BtnKind.Secondary,
                    )
                }
                xyz.linplayer.app.ui.components.LpButton(
                    when {
                        reportSending -> "发送中…"
                        reportSent -> "已发送"
                        else -> "发送脱敏日志"
                    },
                    onClick = {
                        if (reportSending || reportSent) return@LpButton
                        reportSending = true
                        val err = failReason ?: "unknown"
                        val eng = engine
                        scope.launch {
                            val res = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                val log = xyz.linplayer.app.core.Logs.dump()
                                xyz.linplayer.app.Telemetry.reportPlaybackError("mobile", eng, err, log)
                            }
                            reportSending = false
                            when (res) {
                                xyz.linplayer.app.Telemetry.ReportResult.Sent -> {
                                    reportSent = true
                                    app.toast("已发送脱敏日志，谢谢", ToastKind.Ok)
                                }
                                xyz.linplayer.app.Telemetry.ReportResult.NotConfigured ->
                                    app.toast("当前构建未启用 Sentry 上报", ToastKind.Error)
                                xyz.linplayer.app.Telemetry.ReportResult.Failed ->
                                    app.toast("发送失败，请稍后重试", ToastKind.Error)
                            }
                        }
                    },
                    kind = xyz.linplayer.app.ui.components.BtnKind.Secondary,
                )
                xyz.linplayer.app.ui.components.LpButton(
                    "返回", onLeave, kind = xyz.linplayer.app.ui.components.BtnKind.Secondary,
                )
            }
        } else Dim3(if (buffering) "正在缓冲…" else "正在打开…")
    }
}

@Composable
internal fun PlayerManualSkipPill(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier
            .clip(RoundedCornerShape(R.pill))
            .background(OsdHudBg)
            .pressable(onClick)
            .padding(horizontal = Sp.x16, vertical = Sp.x8),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.x6),
    ) {
        Text(label, color = Color.White, style = Lp.type.meta, fontWeight = FontWeight.Medium)
        Icon(LpIcons.skipNext, null, Modifier.size(14.dp), tint = Color.White)
    }
}

@Composable
internal fun PlayerUnlockButton(
    onUnlock: () -> Unit,
) {
    val unlockInteraction = remember { MutableInteractionSource() }
    Box(
        Modifier
            .size(44.dp)
            .lpPressScale(unlockInteraction)
            .lpGlass(shape = CircleShape, alpha = 0.72f, border = true)
            .clickable(
                interactionSource = unlockInteraction,
                indication = null,
                onClick = onUnlock,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(LpIcons.lock, "解锁", Modifier.size(18.dp), tint = Color.White)
    }
}

@Composable
internal fun TopGestureHud(hud: GestureHud) {
    Row(
        Modifier
            .clip(RoundedCornerShape(R.pill))
            .background(OsdHudBg)
            .padding(horizontal = Sp.x16, vertical = Sp.x8),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.x10),
    ) {
        when (hud) {
            is GestureHud.Brightness -> {
                Icon(LpIcons.sun, "亮度", Modifier.size(16.dp), tint = Color.White)
                HudMeterBar(hud.value)
                Text(
                    "${(hud.value * 100).toInt()}%",
                    color = Color.White,
                    style = Lp.type.metaNum,
                    modifier = Modifier.widthIn(min = 34.dp),
                )
            }
            is GestureHud.Volume -> {
                Icon(LpIcons.audio, "音量", Modifier.size(16.dp), tint = Color.White)
                HudMeterBar(hud.value)
                Text(
                    "${(hud.value * 100).toInt()}%",
                    color = Color.White,
                    style = Lp.type.metaNum,
                    modifier = Modifier.widthIn(min = 34.dp),
                )
            }
            is GestureHud.Seek -> {
                val sign = if (hud.delta >= 0) "+" else "−"
                Text(
                    fmtTime(hud.target),
                    color = Color.White,
                    style = Lp.type.bodyNum,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "$sign${fmtTime(kotlin.math.abs(hud.delta))}",
                    color = Color.White.copy(alpha = .72f),
                    style = Lp.type.metaNum,
                )
            }
            GestureHud.Boost2x -> {
                Icon(LpIcons.forward, null, Modifier.size(15.dp), tint = Color.White)
                Text(
                    "2.0x 快进中",
                    color = Color.White,
                    style = Lp.type.metaNum,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}

@Composable
private fun HudMeterBar(value: Float) {
    Box(
        Modifier
            .width(88.dp)
            .height(4.dp)
            .clip(RoundedCornerShape(R.pill))
            .background(Color.White.copy(alpha = .24f)),
    ) {
        Box(
            Modifier
                .fillMaxWidth(value.coerceIn(0f, 1f))
                .height(4.dp)
                .clip(RoundedCornerShape(R.pill))
                .background(Color.White),
        )
    }
}

/** OSD 底排文字按钮（≥44dp 命中区，无底块补丁，支持弹幕启用状态点）。 */

@Composable
internal fun BoxScope.PlayerStatusOverlays(
    everMoved: Boolean,
    buffering: Boolean,
    boost2x: Boolean,
    seekPreview: Double?,
    seekStartPos: Double,
    timedHud: GestureHud?,
    position: Double,
    introRange: SkipRange?,
    outroRange: SkipRange?,
    skipAuto: Boolean,
    nextEpisode: Item?,
    locked: Boolean,
    panel: String?,
    osd: Boolean,
    onSkipIntro: (Double) -> Unit,
    onSkipOutro: (Double) -> Unit,
    onNextEpisode: (Item) -> Unit,
) {
    // 出画后的缓冲提示
    if (everMoved && buffering) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(
            "正在缓冲…",
            Modifier.clip(RoundedCornerShape(R.pill)).background(OsdHudBg)
                .padding(horizontal = Sp.x16, vertical = Sp.x8),
            color = Color.White,
            style = Lp.type.meta,
        )
    }

    // 顶部居中手势 HUD 胶囊（2.0x 快进 / 进度差值 / 亮度 / 音量）
    val activeHud: GestureHud? = when {
        boost2x -> GestureHud.Boost2x
        seekPreview != null -> GestureHud.Seek(seekPreview, seekPreview - seekStartPos)
        else -> timedHud
    }
    AnimatedVisibility(
        visible = activeHud != null,
        modifier = Modifier.align(Alignment.TopCenter).safeDrawingPadding().padding(top = Sp.x16),
        enter = fadeIn(lpTween(LpDuration.fast)),
        exit = fadeOut(lpTween(LpDuration.fast)),
    ) {
        activeHud?.let { TopGestureHud(it) }
    }

    // 手动跳过片头 / 片尾浮标（非自动跳过且正处于片头或片尾区间时显示）
    val manualSkipLabel: Pair<String, () -> Unit>? = remember(
        position, introRange, outroRange, skipAuto, nextEpisode, locked, panel,
    ) {
        if (locked || panel != null || skipAuto) return@remember null
        val intro = introRange
        if (intro != null && position in intro.start..(intro.end - 1.5)) {
            return@remember "跳过片头" to { onSkipIntro(intro.end) }
        }
        val outro = outroRange
        if (outro != null && position in outro.start..(outro.end - 1.5)) {
            val next = nextEpisode
            return@remember if (next != null) {
                "下一集" to { onNextEpisode(next) }
            } else {
                "跳过片尾" to { onSkipOutro(outro.end) }
            }
        }
        null
    }
    AnimatedVisibility(
        visible = manualSkipLabel != null && everMoved,
        modifier = Modifier
            .align(Alignment.BottomEnd)
            .safeDrawingPadding()
            .padding(end = Sp.x16, bottom = if (osd && panel == null) 96.dp else Sp.x20),
        enter = fadeIn(lpTween(LpDuration.fast)),
        exit = fadeOut(lpTween(LpDuration.fast)),
    ) {
        manualSkipLabel?.let { (label, action) ->
            PlayerManualSkipPill(label = label, onClick = action)
        }
    }
}

@Composable
internal fun BoxScope.PlayerHudAndPanels(
    portrait: Boolean,
    netSpeed: String,
    clockTime: String,
    activeItemId: String,
    activeTitle: String,
    position: Double,
    seekPreview: Double?,
    bufferedPosition: Double,
    duration: Double,
    paused: Boolean,
    speed: Double,
    speedMenuOpen: Boolean,
    ringSpeedOpen: Boolean,
    osd: Boolean,
    locked: Boolean,
    lockButtonVisible: Boolean,
    leaving: Boolean,
    turning: Boolean,
    turnGaveUp: Boolean,
    panel: String?,
    hasEpisodes: Boolean,
    hasPrevEpisode: Boolean,
    hasNextEpisode: Boolean,
    exo: androidx.media3.exoplayer.ExoPlayer?,
    videoFit: VideoFit,
    danmakuEnabled: Boolean,
    heat: List<Float>,
    introRange: SkipRange?,
    outroRange: SkipRange?,
    chapterMarkers: List<Double>,
    pluginPanels: List<xyz.linplayer.app.ui.plugin.PlayerSurfaceInfo>,
    wpConnected: Boolean,
    wpMemberCount: Int,
    wpBusy: Boolean,
    subtitleSessionId: String = "",
    loadedOnlineSubs: List<LoadedOnlineSubtitle> = emptyList(),
    onOnlineSubAttached: (LoadedOnlineSubtitle) -> Unit = {},
    onOnlineSubRemoved: (LoadedOnlineSubtitle) -> Unit = {},
    onBack: () -> Unit,
    onTogglePause: () -> Unit,
    onPrevEpisode: () -> Unit,
    onNextEpisode: () -> Unit,
    onScrubPreview: (Double?) -> Unit,
    onSeek: (Double) -> Unit,
    onToggleSpeedMenu: () -> Unit,
    onSpeedChange: (Double) -> Unit,
    onDismissSpeedMenu: () -> Unit,
    onLock: () -> Unit,
    onUnlock: () -> Unit,
    onShot: () -> Unit,
    onOpenPanel: (String) -> Unit,
    onClosePanel: () -> Unit,
    onSearchDanmaku: () -> Unit,
    onFitChange: (VideoFit) -> Unit,
    onSwitchItem: (targetId: String, newTitle: String?, mediaSourceId: String?, serverId: String?, resumeSecs: Double?) -> Unit,
) {
    LpTheme(darkOverride = true) {
        val showOsd = osd && !locked && !ringSpeedOpen && panel == null && !(leaving || turning && !turnGaveUp)
        AnimatedVisibility(
            visible = showOsd,
            enter = fadeIn(lpTween(LpDuration.fast)),
            exit = fadeOut(lpTween(LpDuration.fast)),
        ) {
            Osd(
                portrait = portrait,
                netSpeed = netSpeed,
                clockTime = clockTime,
                title = activeTitle,
                position = seekPreview ?: position,
                bufferedPosition = bufferedPosition,
                duration = duration,
                paused = paused,
                speed = speed,
                speedMenuOpen = speedMenuOpen,
                hasEpisodes = hasEpisodes,
                hasPrevEpisode = hasPrevEpisode,
                hasNextEpisode = hasNextEpisode,
                supportsEnhance = exo == null,
                danmakuEnabled = danmakuEnabled,
                heat = heat,
                introRange = introRange,
                outroRange = outroRange,
                chapterMarkers = chapterMarkers,
                pluginPanels = pluginPanels,
                wpConnected = wpConnected,
                wpMemberCount = wpMemberCount,
                wpBusy = wpBusy,
                onBack = onBack,
                onToggle = onTogglePause,
                onPrevEpisode = onPrevEpisode,
                onNextEpisode = onNextEpisode,
                onScrubPreview = onScrubPreview,
                onSeek = onSeek,
                onToggleSpeedMenu = onToggleSpeedMenu,
                onSpeed = onSpeedChange,
                onLock = onLock,
                onShot = onShot,
                onPanel = onOpenPanel,
            )
        }

        // 长按视频或点击倍速后：全屏隐藏其他 HUD，仅在右侧显示圆环刻度倍速条
        AnimatedVisibility(
            visible = (ringSpeedOpen || speedMenuOpen) && !locked && panel == null,
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .displayCutoutPadding()
                .navigationBarsPadding()
                .padding(end = Sp.x8),
            enter = fadeIn(lpTween(LpDuration.fast)),
            exit = fadeOut(lpTween(LpDuration.fast)),
        ) {
            RingSpeedOverlay(
                speed = speed,
                interactive = speedMenuOpen && !ringSpeedOpen,
                onSpeedChange = onSpeedChange,
                onDismiss = onDismissSpeedMenu,
            )
        }

        // 锁屏后的干净解锁按钮（异形屏安全区 + 紧凑尺寸 + 半透明玻璃）
        AnimatedVisibility(
            visible = locked && lockButtonVisible,
            modifier = Modifier
                .align(Alignment.CenterStart)
                .displayCutoutPadding()
                .navigationBarsPadding()
                .padding(start = Sp.x12),
            enter = fadeIn(lpTween(LpDuration.fast)),
            exit = fadeOut(lpTween(LpDuration.fast)),
        ) {
            PlayerUnlockButton(onUnlock = onUnlock)
        }

        // 右侧深色半透明玻璃抽屉（打开时主 OSD 自动淡出）
        PlayerPanel(
            visible = panel != null,
            kind = panel,
            itemId = activeItemId,
            activeTitle = activeTitle,
            duration = duration,
            subtitleSessionId = subtitleSessionId,
            loadedOnlineSubs = loadedOnlineSubs,
            exo = exo,
            fit = videoFit,
            position = position,
            pluginPanel = panel?.let { k ->
                pluginPanels.firstOrNull { p ->
                    xyz.linplayer.app.ui.plugin.pluginPanelKind(p) == k
                }
            },
            pluginPanels = pluginPanels,
            onOpen = onOpenPanel,
            onSearch = onSearchDanmaku,
            onFit = onFitChange,
            onSwitchItem = onSwitchItem,
            onOnlineSubAttached = onOnlineSubAttached,
            onOnlineSubRemoved = onOnlineSubRemoved,
            onClose = onClosePanel,
        )
    }
}
