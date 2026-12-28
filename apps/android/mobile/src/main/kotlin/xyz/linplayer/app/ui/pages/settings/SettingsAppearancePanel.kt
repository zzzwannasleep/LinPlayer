package xyz.linplayer.app.ui.pages

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.rememberAsyncImagePainter
import java.io.File
import kotlinx.coroutines.launch
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.UiPrefs
import xyz.linplayer.app.ui.components.SegRow
import xyz.linplayer.app.ui.components.lpGlass
import xyz.linplayer.app.ui.components.lpMediaGlass
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.ui.theme.Dim
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.Sp
import xyz.linplayer.app.ui.theme.accentColorFor

// ---------------------------------------------------------------- 外观（实时预览 + 色彩 + 材质 + 壁纸 + 字体）

internal data class AccentPreset(val key: String, val label: String)

internal val ACCENT_PRESETS = listOf(
    AccentPreset("default", "原色"),
    AccentPreset("gold", "香槟金"),
    AccentPreset("cyan", "极光青"),
    AccentPreset("blue", "深海蓝"),
    AccentPreset("purple", "霓虹紫"),
    AccentPreset("rose", "绯红"),
)

private val FONT_MIME_TYPES = arrayOf(
    "font/ttf",
    "font/otf",
    "application/x-font-ttf",
    "application/octet-stream",
    "*/*",
)

@Composable
internal fun AppearancePanel() {
    val ctx = LocalContext.current
    val app = LocalApp.current
    val c = Lp.colors

    val themeMode = UiPrefs.theme.value
    val accentKey = UiPrefs.accent.value
    val glassStyle = UiPrefs.glassStyle.value
    val radiusStyle = UiPrefs.radiusStyle.value
    val showRatingBadge = UiPrefs.showRatingBadge.value
    val cardTitleLines = UiPrefs.cardTitleLines.value
    val fontScale = UiPrefs.fontScale.value
    val font = UiPrefs.uiFont.value

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val path = importFont(ctx, uri)
        if (path == null) app.toast("这个文件不是能用的字体", ToastKind.Error)
        else {
            UiPrefs.setFont(ctx, path)
            app.toast("字体已更换", ToastKind.Ok)
        }
    }

    val currentGlassLabel = if (glassStyle == "tinted") "深邃雾面" else "透明模糊"
    val currentRadiusLabel = when (radiusStyle) {
        "sharp" -> "硬朗"
        "round" -> "圆润"
        else -> "标准"
    }
    val currentTitleLinesLabel = if (cardTitleLines >= 2) "双行" else "单行"
    val currentFontScaleLabel = when {
        fontScale <= 0.95f -> "紧凑"
        fontScale >= 1.05f -> "大号"
        else -> "标准"
    }
    val currentAccentLabel = ACCENT_PRESETS.firstOrNull { it.key == accentKey }?.label ?: "原色"

    Column {
        // 顶部实时外观预览卡
        AppearanceLivePreview(
            showRatingBadge = showRatingBadge,
            cardTitleLines = cardTitleLines,
            glassStyle = glassStyle,
            modifier = Modifier.padding(horizontal = Sp.x16, vertical = Sp.x12),
        )

        // 区块 1：色彩与主题
        GroupLabel("色彩与主题")
        Row(
            Modifier.fillMaxWidth().padding(horizontal = Sp.x16),
            horizontalArrangement = Arrangement.spacedBy(Sp.x10),
        ) {
            ThemeModeCard(
                mode = "system",
                label = "跟随系统",
                selected = themeMode != "dark" && themeMode != "light",
                onClick = { UiPrefs.setTheme(ctx, "system") },
                modifier = Modifier.weight(1f),
            )
            ThemeModeCard(
                mode = "dark",
                label = "深色",
                selected = themeMode == "dark",
                onClick = { UiPrefs.setTheme(ctx, "dark") },
                modifier = Modifier.weight(1f),
            )
            ThemeModeCard(
                mode = "light",
                label = "浅色",
                selected = themeMode == "light",
                onClick = { UiPrefs.setTheme(ctx, "light") },
                modifier = Modifier.weight(1f),
            )
        }

        Spacer(Modifier.height(Sp.x12))
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = Sp.x16, vertical = Sp.x12)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("强调色", color = c.fg, style = Lp.type.body, modifier = Modifier.weight(1f))
                    Text(currentAccentLabel, color = c.fg2, style = Lp.type.meta)
                }
                Spacer(Modifier.height(Sp.x12))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ACCENT_PRESETS.forEach { preset ->
                        AccentSwatchDot(
                            preset = preset,
                            selected = accentKey == preset.key,
                            isDark = c.isDark,
                            onClick = { UiPrefs.setAccent(ctx, preset.key) },
                        )
                    }
                }
            }
        }

        // 区块 2：界面材质与版式
        GroupLabel("界面材质与版式")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SegRow(
                label = "顶栏与浮层材质",
                options = listOf("透明模糊", "深邃雾面"),
                current = currentGlassLabel,
                onPick = { picked ->
                    UiPrefs.setGlassStyle(ctx, if (picked == "深邃雾面") "tinted" else "frosted")
                },
            )
            InsetHairline()
            SegRow(
                label = "界面圆角",
                options = listOf("硬朗", "标准", "圆润"),
                current = currentRadiusLabel,
                onPick = { picked ->
                    UiPrefs.setRadiusStyle(
                        ctx,
                        when (picked) {
                            "硬朗" -> "sharp"
                            "圆润" -> "round"
                            else -> "standard"
                        },
                    )
                },
            )
            InsetHairline()
            SettingsRow(
                label = "海报显示评分角标",
                sub = "控制海报卡片右上角的评分角标",
                switch = showRatingBadge,
                onSwitch = { UiPrefs.setShowRatingBadge(ctx, it) },
            )
            InsetHairline()
            SegRow(
                label = "海报标题行数",
                options = listOf("单行", "双行"),
                current = currentTitleLinesLabel,
                onPick = { picked ->
                    UiPrefs.setCardTitleLines(ctx, if (picked == "双行") 2 else 1)
                },
            )
        }

        // 区块 3：背景壁纸
        GroupLabel("背景壁纸")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            WallpaperPickerCell()
        }

        // 区块 4：字体与字号
        GroupLabel("字体与字号")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SegRow(
                label = "界面字号",
                options = listOf("紧凑", "标准", "大号"),
                current = currentFontScaleLabel,
                onPick = { picked ->
                    UiPrefs.setFontScale(
                        ctx,
                        when (picked) {
                            "紧凑" -> 0.92f
                            "大号" -> 1.10f
                            else -> 1.0f
                        },
                    )
                },
            )
            InsetHairline()
            SettingsRow(
                label = "界面字体",
                sub = if (font.isBlank()) "导入 .ttf / .otf 替换全局字体" else font.substringAfterLast('/'),
                value = if (font.isBlank()) "系统默认" else "自定义",
                arrow = true,
                onClick = { pick.launch(FONT_MIME_TYPES) },
            )
            InsetHairline()
            Column(Modifier.fillMaxWidth().padding(horizontal = Sp.x16, vertical = Sp.x10)) {
                Text("字体预览", color = c.fg3, style = Lp.type.meta)
                Spacer(Modifier.height(Sp.x4))
                Text(
                    text = "LinPlayer 影音画廊 · 2026",
                    color = c.fg,
                    style = Lp.type.section,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (font.isNotBlank()) {
                InsetHairline()
                SettingsRow(
                    label = "恢复默认字体",
                    arrow = false,
                    danger = true,
                    onClick = {
                        UiPrefs.setFont(ctx, "")
                        clearFonts(ctx)
                    },
                )
            }
        }

        // 区块 5：主题插件（仅安装第三方主题插件时显示）
        ThemePickerCell()
    }
}

@Composable
private fun AppearanceLivePreview(
    showRatingBadge: Boolean,
    cardTitleLines: Int,
    glassStyle: String,
    modifier: Modifier = Modifier,
) {
    val c = Lp.colors
    val panelShape = RoundedCornerShape(LpRadius.panel)
    val cardShape = RoundedCornerShape(LpRadius.card)
    val pillShape = RoundedCornerShape(LpRadius.pill)
    val localPath = UiPrefs.localWallpaper.value
    val localFile = remember(localPath) {
        localPath.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.isFile }
    }
    val hasDimWall = localFile != null

    Box(
        modifier
            .fillMaxWidth()
            .height(136.dp)
            .clip(panelShape)
            .background(c.bg)
            .border(Dim.hairline, c.line, panelShape)
    ) {
        // 背景层：有本机壁纸时同步微弱预览，否则呈现当前画布与轻微强调色光晕
        if (localFile != null) {
            Image(
                painter = rememberAsyncImagePainter(localFile),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().alpha(0.32f),
            )
            Box(
                Modifier.fillMaxSize()
                    .background(c.bg.copy(alpha = if (c.isDark) 0.56f else 0.42f))
            )
        } else {
            Box(
                Modifier.fillMaxSize()
                    .background(
                        Brush.linearGradient(
                            colors = listOf(
                                c.s1,
                                c.bg,
                                c.acc.copy(alpha = if (c.isDark) 0.08f else 0.06f),
                            )
                        )
                    )
            )
        }

        Column(
            Modifier.fillMaxSize().padding(horizontal = Sp.x12, vertical = Sp.x10),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            // 模拟悬浮顶栏：左侧透明模糊胶囊 + 右侧搜索圆钮
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier
                        .then(
                            if (glassStyle == "frosted") {
                                Modifier.lpMediaGlass(shape = pillShape, border = true)
                            } else {
                                Modifier.lpGlass(shape = pillShape, alpha = 0.86f, border = true)
                            }
                        )
                        .padding(horizontal = Sp.x10, vertical = Sp.x4),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier.size(6.dp).clip(CircleShape).background(c.acc)
                    )
                    Spacer(Modifier.width(Sp.x6))
                    Text(
                        text = if (glassStyle == "frosted") "透明模糊" else "深邃雾面",
                        color = c.fg,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                }

                Box(
                    Modifier.size(26.dp)
                        .lpGlass(shape = CircleShape, alpha = if (hasDimWall) 0.68f else 0.82f, border = true),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(LpIcons.search, null, Modifier.size(13.dp), tint = c.fg)
                }
            }

            // 下方内容预览：左侧 2:3 迷你海报 + 右侧标题/元信息/进度条/主操作胶囊
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(Sp.x12),
            ) {
                // 迷你 2:3 海报示意卡
                Box(
                    Modifier.size(width = 52.dp, height = 78.dp)
                        .clip(cardShape)
                        .background(
                            Brush.linearGradient(
                                colors = listOf(
                                    Color(0xFF232B3E),
                                    Color(0xFF392B47),
                                    Color(0xFF13151C),
                                )
                            )
                        )
                        .border(Dim.hairline, c.line, cardShape)
                ) {
                    if (showRatingBadge) {
                        Box(
                            Modifier.align(Alignment.TopEnd)
                                .padding(4.dp)
                                .lpMediaGlass(shape = RoundedCornerShape(LpRadius.tag), border = true)
                                .padding(horizontal = 4.dp, vertical = 1.dp)
                        ) {
                            Text(
                                text = "8.9",
                                color = Color(0xFFD9AE5F),
                                fontSize = 8.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                    // 底部单/双行标题示意条
                    Column(
                        Modifier.align(Alignment.BottomStart)
                            .fillMaxWidth()
                            .background(
                                Brush.verticalGradient(
                                    listOf(Color.Transparent, Color.Black.copy(alpha = 0.72f))
                                )
                            )
                            .padding(horizontal = 5.dp, vertical = 5.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Box(
                            Modifier.fillMaxWidth(0.84f)
                                .height(3.dp)
                                .clip(pillShape)
                                .background(Color.White.copy(alpha = 0.90f))
                        )
                        if (cardTitleLines >= 2) {
                            Box(
                                Modifier.fillMaxWidth(0.56f)
                                    .height(3.dp)
                                    .clip(pillShape)
                                    .background(Color.White.copy(alpha = 0.58f))
                            )
                        }
                    }
                }

                // 右侧文字与按钮预览
                Column(
                    Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(Sp.x6),
                ) {
                    Text(
                        text = "星际穿越",
                        color = c.fg,
                        style = Lp.type.body.copy(fontWeight = FontWeight.SemiBold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "2014 · 科幻 · 4K HDR",
                        color = c.fg2,
                        style = Lp.type.meta,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    // 强调色进度条
                    Box(
                        Modifier.fillMaxWidth()
                            .height(3.dp)
                            .clip(pillShape)
                            .background(c.s3)
                    ) {
                        Box(
                            Modifier.fillMaxWidth(0.62f)
                                .height(3.dp)
                                .clip(pillShape)
                                .background(c.acc)
                        )
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier.clip(pillShape)
                                .background(c.primaryBg)
                                .padding(horizontal = Sp.x10, vertical = 3.dp)
                        ) {
                            Text(
                                text = "立即播放",
                                color = c.primaryFg,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                            )
                        }
                        Box(
                            Modifier.clip(pillShape)
                                .background(c.s2)
                                .padding(horizontal = Sp.x8, vertical = 3.dp)
                        ) {
                            Text(
                                text = "收藏",
                                color = c.fg2,
                                fontSize = 10.sp,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ThemeModeCard(
    mode: String,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Lp.colors
    val cardShape = RoundedCornerShape(LpRadius.card)
    Column(
        modifier = modifier.pressable(onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.fillMaxWidth()
                .height(68.dp)
                .clip(cardShape)
                .border(
                    width = if (selected) 2.dp else Dim.hairline,
                    color = if (selected) c.acc else c.line2,
                    shape = cardShape,
                )
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                when (mode) {
                    "system" -> {
                        // 左深右浅双拼迷你画布
                        drawRect(color = Color(0xFF0A0A0D), topLeft = Offset.Zero, size = Size(w / 2f, h))
                        drawRect(color = Color(0xFFF3F4F6), topLeft = Offset(w / 2f, 0f), size = Size(w / 2f, h))
                        // 左侧暗灰卡片示意
                        drawRect(
                            color = Color(0xFF1F1F24),
                            topLeft = Offset(w * 0.10f, h * 0.24f),
                            size = Size(w * 0.34f, h * 0.56f),
                        )
                        // 右侧纯白卡片示意
                        drawRect(
                            color = Color.White,
                            topLeft = Offset(w * 0.56f, h * 0.24f),
                            size = Size(w * 0.34f, h * 0.56f),
                        )
                        // 中线
                        drawRect(
                            color = Color(0x33808080),
                            topLeft = Offset(w / 2f - 0.5f, 0f),
                            size = Size(1f, h),
                        )
                    }
                    "dark" -> {
                        drawRect(color = Color(0xFF050507), topLeft = Offset.Zero, size = size)
                        drawRect(
                            color = Color(0xFF19191E),
                            topLeft = Offset(w * 0.12f, h * 0.24f),
                            size = Size(w * 0.76f, h * 0.56f),
                        )
                        drawRect(
                            color = Color(0xFF3A3A44),
                            topLeft = Offset(w * 0.20f, h * 0.38f),
                            size = Size(w * 0.44f, h * 0.08f),
                        )
                        drawRect(
                            color = Color(0xFF2B2B33),
                            topLeft = Offset(w * 0.20f, h * 0.54f),
                            size = Size(w * 0.58f, h * 0.06f),
                        )
                    }
                    else -> {
                        drawRect(color = Color(0xFFF3F4F6), topLeft = Offset.Zero, size = size)
                        drawRect(
                            color = Color.White,
                            topLeft = Offset(w * 0.12f, h * 0.24f),
                            size = Size(w * 0.76f, h * 0.56f),
                        )
                        drawRect(
                            color = Color(0xFFCBD1DB),
                            topLeft = Offset(w * 0.20f, h * 0.38f),
                            size = Size(w * 0.44f, h * 0.08f),
                        )
                        drawRect(
                            color = Color(0xFFDDE2E8),
                            topLeft = Offset(w * 0.20f, h * 0.54f),
                            size = Size(w * 0.58f, h * 0.06f),
                        )
                    }
                }
            }
            if (selected) {
                Box(
                    Modifier.align(Alignment.TopEnd)
                        .padding(6.dp)
                        .size(16.dp)
                        .clip(CircleShape)
                        .background(c.acc),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(LpIcons.check, null, Modifier.size(10.dp), tint = c.accFg)
                }
            }
        }
        Spacer(Modifier.height(Sp.x6))
        Text(
            text = label,
            color = if (selected) c.fg else c.fg2,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            textAlign = TextAlign.Center,
            maxLines = 1,
        )
    }
}

@Composable
private fun AccentSwatchDot(
    preset: AccentPreset,
    selected: Boolean,
    isDark: Boolean,
    onClick: () -> Unit,
) {
    val c = Lp.colors
    val swatchColor = accentColorFor(preset.key, isDark)
    val ringColor = if (selected) (swatchColor ?: c.fg) else Color.Transparent

    Box(
        Modifier.size(38.dp)
            .clip(CircleShape)
            .then(if (selected) Modifier.border(width = 2.dp, color = ringColor, shape = CircleShape) else Modifier)
            .pressable(onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (swatchColor == null) {
            // 原色：左右黑/白半圆示意
            Canvas(
                Modifier.size(30.dp)
                    .clip(CircleShape)
                    .border(Dim.hairline, c.line2, CircleShape)
            ) {
                drawArc(
                    color = Color(0xFF141518),
                    startAngle = 90f,
                    sweepAngle = 180f,
                    useCenter = true,
                )
                drawArc(
                    color = Color.White,
                    startAngle = -90f,
                    sweepAngle = 180f,
                    useCenter = true,
                )
            }
            if (selected) {
                Box(
                    Modifier.size(16.dp).clip(CircleShape).background(c.fg),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(LpIcons.check, null, Modifier.size(11.dp), tint = c.bg)
                }
            }
        } else {
            Box(
                Modifier.size(30.dp)
                    .clip(CircleShape)
                    .background(swatchColor)
                    .border(Dim.hairline, Color.Black.copy(alpha = 0.08f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                if (selected) {
                    val luma = 0.2126f * swatchColor.red + 0.7152f * swatchColor.green + 0.0722f * swatchColor.blue
                    Icon(
                        LpIcons.check,
                        null,
                        Modifier.size(14.dp),
                        tint = if (luma > 0.58f) Color.Black else Color.White,
                    )
                }
            }
        }
    }
}

private fun importFont(ctx: android.content.Context, uri: android.net.Uri): String? = runCatching {
    clearFonts(ctx)
    val dst = java.io.File(ctx.filesDir, "ui-font-" + System.currentTimeMillis() + ".ttf")
    ctx.contentResolver.openInputStream(uri)!!.use { i -> dst.outputStream().use { o -> i.copyTo(o) } }
    if (android.graphics.Typeface.createFromFile(dst) == null) {
        dst.delete()
        return null
    }
    dst.absolutePath
}.getOrNull()

private fun clearFonts(ctx: android.content.Context) {
    ctx.filesDir.listFiles { f -> f.name.startsWith("ui-font-") }?.forEach { it.delete() }
}

