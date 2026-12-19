package xyz.linplayer.app.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.provider.Settings
import android.view.Window
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner

/**
 * 三端统一「纯黑 / 纯白画廊」设计令牌（对齐 PC `windows-slint/ui/tokens.slint` 与 TV `TvTheme.kt`）。
 * 纯中性黑白灰阶 + 高对比主操作 + 克制语义色（香槟金 / 翡翠绿 / 绯红）。
 */
@Immutable
data class LpColors(
    val bg: Color,
    val s1: Color,
    val s2: Color,
    val s3: Color,
    val line: Color,
    val line2: Color,
    val fg: Color,
    val fg2: Color,
    val fg3: Color,
    val acc: Color,
    val accDim: Color,
    val accFg: Color,
    val ok: Color,
    val warn: Color,
    val bad: Color,
    val scrim: Color,
    /** 叠在画面上的玻璃底（必须带 alpha）。 */
    val chip: Color,
    val isDark: Boolean,
    val bgElevated: Color = if (isDark) Color(0xFF0A0A0A) else Color(0xFFFFFFFF),
    val glass: Color = if (isDark) Color(0xE0101012) else Color(0xE6FFFFFF),
    val glassTop: Color = if (isDark) Color(0xFF1B1B1F) else Color(0xFFFFFFFF),
    val glassBottom: Color = if (isDark) Color(0xFF0E0E12) else Color(0xFFF5F6F8),
    val glassBorderTop: Color = if (isDark) Color(0x33FFFFFF) else Color(0x1F000000),
    val glassBorderBottom: Color = if (isDark) Color(0x10FFFFFF) else Color(0x0A000000),
    val gold: Color = if (isDark) Color(0xFFD9AE5F) else Color(0xFFA67312),
    val goldDim: Color = if (isDark) Color(0x22D9AE5F) else Color(0x18A67312),
    val okDim: Color = if (isDark) Color(0x2230D158) else Color(0x18248A3D),
    val badDim: Color = if (isDark) Color(0x22FF453A) else Color(0x18D70015),
) {
    /** 高对比发丝线别名（与 PC / 规范对齐）。 */
    val lineHi: Color get() = line2
    /** 主按钮 / 主操作背景（跟随默认无彩色高对比或用户/插件自定义强调色）。 */
    val primaryBg: Color get() = acc
    /** 主按钮 / 主操作前景文字。 */
    val primaryFg: Color get() = accFg
    /** 强调色别名。 */
    val accent: Color get() = acc
    /** 强调色上前景别名。 */
    val onAccent: Color get() = accFg
}

/* 主题 token 是 `var`:插件主题在**第一次组合之前**改它一次(重启生效,D69)。 */
internal var DarkColors = LpColors(
    bg = Color(0xFF000000),
    bgElevated = Color(0xFF0A0A0A),
    s1 = Color(0xFF141414),
    s2 = Color(0xFF1F1F22),
    s3 = Color(0xFF2A2A2E),
    glass = Color(0xE0101012),
    glassTop = Color(0xFF1B1B1F),
    glassBottom = Color(0xFF0E0E12),
    glassBorderTop = Color(0x33FFFFFF),
    glassBorderBottom = Color(0x10FFFFFF),
    line = Color(0x14FFFFFF),
    line2 = Color(0x24FFFFFF),
    fg = Color(0xFFF5F5F7),
    fg2 = Color(0xFFA1A1A6),
    fg3 = Color(0xFF6E6E73),
    acc = Color(0xFFFFFFFF),
    accDim = Color(0x1FFFFFFF),
    accFg = Color(0xFF000000),
    gold = Color(0xFFD9AE5F),
    goldDim = Color(0x22D9AE5F),
    ok = Color(0xFF30D158),
    okDim = Color(0x2230D158),
    warn = Color(0xFFD9AE5F),
    bad = Color(0xFFFF453A),
    badDim = Color(0x22FF453A),
    scrim = Color(0xCC000000),
    chip = Color(0xD9141414),
    isDark = true,
)

internal var LightColors = LpColors(
    bg = Color(0xFFF3F4F6),
    bgElevated = Color(0xFFFFFFFF),
    s1 = Color(0xFFFFFFFF),
    s2 = Color(0xFFE9ECF0),
    s3 = Color(0xFFDCE0E6),
    glass = Color(0xE6FFFFFF),
    glassTop = Color(0xFFFFFFFF),
    glassBottom = Color(0xFFF5F6F8),
    glassBorderTop = Color(0x1F000000),
    glassBorderBottom = Color(0x0A000000),
    line = Color(0x12000000),
    line2 = Color(0x21000000),
    fg = Color(0xFF141518),
    fg2 = Color(0xFF525660),
    fg3 = Color(0xFF8A909B),
    acc = Color(0xFF141518),
    accDim = Color(0x14000000),
    accFg = Color(0xFFFFFFFF),
    gold = Color(0xFFA67312),
    goldDim = Color(0x18A67312),
    ok = Color(0xFF248A3D),
    okDim = Color(0x18248A3D),
    warn = Color(0xFFA67312),
    bad = Color(0xFFD70015),
    badDim = Color(0x18D70015),
    scrim = Color(0x6B000000),
    chip = Color(0xD9FFFFFF),
    isDark = false,
)

/** 间距刻度。**允许的值只有这些** */
object Sp {
    val x0 = 0.dp
    var x2 = 2.dp; var x4 = 4.dp; var x6 = 6.dp; var x8 = 8.dp
    var x10 = 10.dp; var x12 = 12.dp; var x16 = 16.dp; var x20 = 20.dp
    var x26 = 26.dp; var x34 = 34.dp; var x48 = 48.dp

    /** 主题密度(`layout.density`)。整把尺一起缩放,启动时调一次。 */
    fun scale(k: Float) {
        x2 *= k; x4 *= k; x6 *= k; x8 *= k; x10 *= k; x12 *= k
        x16 *= k; x20 *= k; x26 *= k; x34 *= k; x48 *= k
    }
}

/** 五档圆角刻度（对齐 PC）：xs 6dp · sm 10dp · md 14dp · lg 18dp · pill 999dp。 */
object LpR {
    val none = 0.dp
    var xs by mutableStateOf(6.dp)
    var sm by mutableStateOf(10.dp)
    var md by mutableStateOf(14.dp)
    var lg by mutableStateOf(18.dp)
    var pill by mutableStateOf(999.dp)

    /** 圆角风格对应的缩放倍率（`sharp` / `standard` / `round`）。 */
    fun scaleForStyle(style: String): Float = when (style) {
        "sharp" -> 0.65f
        "round" -> 1.35f
        else -> 1.0f
    }

    /** 随用户圆角缩放（`radiusScale`）统一缩放，即时触发 Compose 重组。 */
    fun applyScale(k: Float) {
        xs = (6f * k).dp
        sm = (10f * k).dp
        md = (14f * k).dp
        lg = (18f * k).dp
    }

    /** 兼容旧调用点。 */
    fun scale(k: Float) = applyScale(k)
}

/**
 * 全站统一四档语义圆角（MOBILE-UI-REDESIGN-SPEC §2.2）：
 * - `tag`: 6.dp — 小标签 / 角标
 * - `card`: 10.dp — 海报卡 / 横版卡 / 演职员矩形卡 / 列表行
 * - `panel`: 18.dp — 大容器 / 弹窗菜单 / 底部面板
 * - `pill`: 999.dp — 全胶囊按钮 / 切换药丸
 */
object LpRadius {
    val none: Dp get() = LpR.none
    val tag: Dp get() = LpR.xs
    val card: Dp get() = LpR.sm
    val panel: Dp get() = LpR.lg
    val pill: Dp get() = LpR.pill
}

/** 固定尺寸。超过 48 的偏移不许写字面数字,抽成这里的具名常量 */
object Dim {
    val topBar = 52.dp
    val tabBar = 56.dp
    val tap = 48.dp
    val hairline = 0.5.dp
    /* 草稿里那几块「铺到屏幕顶」的图。它们不是间距,是**版面高度**,
       所以抽成具名常量 —— 改了 Hero 高度而没改让位高度的话,底下第一条轨会被压住。 */
    val coverLib = 212.dp    // 媒体库库头(草稿 02)
    val coverDetail = 236.dp // 剧/影详情页背景图(草稿 03)

    /** 贴底通栏底栏高度（不含系统手势条，contentInsets 会叠加 navigationBars）。 */
    val tabClearance = 56.dp
}

/**
 * 首页 Hero 的高度【用户定 2026-09-07:「占首屏的比例有点低,可以做大一点」】。
 *
 * ☠ **写成屏高的比例,不写死 dp。** 原来是固定 392dp —— 在 5 寸小屏上那已经过了半屏,
 *   在 6.7 寸长屏上却只有三分之一。同一个数字在两台机器上是两种版面。
 * ★ 上下都夹一下:再小也得放得下艺术字,再大也不能把下面那条轨整个推出首屏。
 */
@Composable
fun heroHeight(): Dp {
    val h = LocalConfiguration.current.screenHeightDp
    return (h * 0.62f).dp.coerceIn(380.dp, 620.dp)
}

val LocalLpColors = staticCompositionLocalOf { DarkColors }

/**
 * 动效倍率。跟随系统的「移除动画」设置(UI_MOBILE.md §2.4)。
 * 每个动画都要乘它 —— 散着判会漏,所以挂在 CompositionLocal 上。
 */
val LocalMotionScale: ProvidableCompositionLocal<Float> = compositionLocalOf { 1f }

/**
 * 沉浸封面顶部的状态栏图标反色覆盖：
 * 当浅色模式下页面顶部覆盖暗色媒体封面（如首页 Hero / 详情页封面）且尚未滚离时，
 * 临时保持白色状态栏图标，离开或滚离后自动恢复深色图标。
 */
val LocalDarkStatusIconsOverride: ProvidableCompositionLocal<MutableState<Boolean>> =
    compositionLocalOf { mutableStateOf(false) }

private class StatusIconsCounter {
    var count: Int = 0
    var target: MutableState<Boolean>? = null
    fun acquire() {
        count++
        target?.value = true
    }
    fun release() {
        count = (count - 1).coerceAtLeast(0)
        if (count == 0) target?.value = false
    }
}

private val LocalStatusIconsCounter = compositionLocalOf<StatusIconsCounter?> { null }

/**
 * 供首页 Hero 与详情页封面在暗幕顶部可见期间请求白色状态栏图标。
 * 页面退栈、暂停或滚动离开后自动释放并复原。
 */
@Composable
fun ForceLightStatusIcons(active: Boolean) {
    val override = LocalDarkStatusIconsOverride.current
    val counter = LocalStatusIconsCounter.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state by lifecycle.currentStateFlow.collectAsState()
    val effective = active && state.isAtLeast(Lifecycle.State.RESUMED)
    DisposableEffect(override, counter, effective) {
        if (!effective) return@DisposableEffect onDispose {}
        if (counter != null) {
            counter.target = override
            counter.acquire()
            onDispose { counter.release() }
        } else {
            override.value = true
            onDispose { override.value = false }
        }
    }
}

/** 强调色预设解析：浅色模式自动加深以保证可读对比度，`"default"` / 未知键返回 `null`。 */
fun accentColorFor(key: String): Color? = accentColorFor(key, dark = true)

fun accentColorFor(key: String, dark: Boolean): Color? = when (key) {
    "gold" -> if (dark) Color(0xFFD9AE5F) else Color(0xFFB5801D)
    "cyan" -> if (dark) Color(0xFF00C8E8) else Color(0xFF0284C7)
    "blue" -> if (dark) Color(0xFF3B82F6) else Color(0xFF2563EB)
    "purple" -> if (dark) Color(0xFFA855F7) else Color(0xFF7C3AED)
    "rose" -> if (dark) Color(0xFFF43F5E) else Color(0xFFE11D48)
    else -> null
}

/** 五档精简字阶 + 等宽数字（`tnum`）辅助，用于播放时长、倍速、评分、倒计时。 */
object LpType {
    val display = TextStyle(fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold)
    val title = TextStyle(fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold)
    val section = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold)
    val body = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Normal)
    val meta = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Normal)

    val titleNum = title.copy(fontFeatureSettings = "tnum")
    val bodyNum = body.copy(fontFeatureSettings = "tnum")
    val metaNum = meta.copy(fontFeatureSettings = "tnum")
}

/** 为任意 TextStyle 启用等宽数字（`tabular-nums`）。 */
fun TextStyle.tnum(): TextStyle = copy(fontFeatureSettings = "tnum")

private fun lpTypography(f: FontFamily?) = Typography(
    displayLarge = LpType.display.copy(fontFamily = f),
    titleLarge = LpType.title.copy(fontFamily = f),
    titleMedium = LpType.section.copy(fontFamily = f),
    bodyLarge = LpType.body.copy(fontFamily = f),
    bodyMedium = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontFamily = f),
    labelLarge = LpType.meta.copy(fontFamily = f),
    labelSmall = TextStyle(fontSize = 11.sp, lineHeight = 14.sp, fontFamily = f),
)

/**
 * 用户导入的界面字体。
 *
 * ☠ **文件不在就当没设过,不许抛。** 路径存在偏好里,而文件可能被清数据、换机恢复
 *   之后就没了 —— 那时整个应用不该起不来,只是回到默认字体。
 * ★ 用 `Typeface.createFromFile` 而不是 Compose 的 `Font(File)`:后者要 API 26,
 *   本应用 minSdk 是 24。
 */
@Composable
private fun userFontFamily(): FontFamily? {
    val path = xyz.linplayer.app.data.UiPrefs.uiFont.value
    return remember(path) {
        if (path.isBlank()) null
        else runCatching {
            val f = java.io.File(path)
            if (f.isFile) FontFamily(android.graphics.Typeface.createFromFile(f)) else null
        }.getOrNull()
    }
}

private fun Color.isLightColor(): Boolean {
    val luma = 0.2126f * red + 0.7152f * green + 0.0722f * blue
    return luma > 0.55f
}

private tailrec fun Context.findActivityWindow(): Window? = when (this) {
    is Activity -> window
    is ContextWrapper -> baseContext.findActivityWindow()
    else -> null
}

/**
 * 主题三态:跟随系统 / 强制深色 / 强制浅色。
 *
 * ★ **不用 Material You 动态取色。** 它会把整个界面染成用户壁纸的颜色,
 * 而本产品的底色是「影院沉浸」的一部分。这是主动放弃 M3 的默认能力(UI_MOBILE.md §1.1)。
 */
@Composable
fun LpTheme(
    darkOverride: Boolean? = null,
    accentOverride: Color? = null,
    fontScale: Float = 1f,
    content: @Composable () -> Unit,
) {
    val dark = darkOverride ?: isSystemInDarkTheme()
    val base = if (dark) DarkColors else LightColors
    val c = remember(base, accentOverride) {
        if (accentOverride == null) base
        else base.copy(
            acc = accentOverride,
            accDim = accentOverride.copy(alpha = if (base.isDark) 0.18f else 0.14f),
            accFg = if (accentOverride.isLightColor()) Color(0xFF000000) else Color(0xFFFFFFFF),
        )
    }
    val ctx = LocalContext.current
    val motion = remember(ctx) { animatorScale(ctx) }
    val darkStatusTop = remember { mutableStateOf(false) }
    val statusIconsCounter = remember { StatusIconsCounter() }
    val view = LocalView.current
    val forceLightStatus = darkStatusTop.value
    if (!view.isInEditMode) {
        SideEffect {
            val window = ctx.findActivityWindow() ?: return@SideEffect
            val controller = WindowInsetsControllerCompat(window, view)
            controller.isAppearanceLightNavigationBars = !dark
            controller.isAppearanceLightStatusBars = !dark && !forceLightStatus
        }
    }

    // M3 的 ColorScheme 完整映射到中性灰阶，杜绝默认薰衣草紫（如 LinearProgressIndicator 轨道）泄漏
    val scheme = if (dark) darkColorScheme(
        primary = c.acc, onPrimary = c.accFg,
        primaryContainer = c.s2, onPrimaryContainer = c.fg,
        secondary = c.fg2, onSecondary = c.bg,
        secondaryContainer = c.s2, onSecondaryContainer = c.fg,
        tertiary = c.fg2, onTertiary = c.bg,
        tertiaryContainer = c.s2, onTertiaryContainer = c.fg,
        background = c.bg, onBackground = c.fg,
        surface = c.s1, onSurface = c.fg,
        surfaceVariant = c.s2, onSurfaceVariant = c.fg2,
        surfaceContainerLowest = c.bg,
        surfaceContainerLow = c.bgElevated,
        surfaceContainer = c.s1,
        surfaceContainerHigh = c.s2,
        surfaceContainerHighest = c.s3,
        outline = c.line2, outlineVariant = c.line,
        error = c.bad, onError = Color.White,
        errorContainer = c.badDim, onErrorContainer = c.bad,
        scrim = c.scrim,
    ) else lightColorScheme(
        primary = c.acc, onPrimary = c.accFg,
        primaryContainer = c.s2, onPrimaryContainer = c.fg,
        secondary = c.fg2, onSecondary = c.bg,
        secondaryContainer = c.s2, onSecondaryContainer = c.fg,
        tertiary = c.fg2, onTertiary = c.bg,
        tertiaryContainer = c.s2, onTertiaryContainer = c.fg,
        background = c.bg, onBackground = c.fg,
        surface = c.s1, onSurface = c.fg,
        surfaceVariant = c.s2, onSurfaceVariant = c.fg2,
        surfaceContainerLowest = c.bg,
        surfaceContainerLow = c.bgElevated,
        surfaceContainer = c.s1,
        surfaceContainerHigh = c.s2,
        surfaceContainerHighest = c.s3,
        outline = c.line2, outlineVariant = c.line,
        error = c.bad, onError = Color.White,
        errorContainer = c.badDim, onErrorContainer = c.bad,
        scrim = c.scrim,
    )

    val density = LocalDensity.current
    val scaledDensity = remember(density, fontScale) {
        Density(density.density, density.fontScale * fontScale.coerceIn(0.7f, 1.5f))
    }

    /* ☠ **光换 Typography 不够。** 全站大半的 `Text(…, fontSize = 13.sp)` 走的是
       `LocalTextStyle`(M3 不把 Typography 灌进去,它的默认值是 `TextStyle.Default`)——
       只改 Typography 的表现是「标题换了字体,正文一个字都没变」。两处一起给。 */
    val family = userFontFamily()
    val typo = remember(family) { lpTypography(family) }
    CompositionLocalProvider(
        LocalLpColors provides c,
        LocalMotionScale provides motion,
        LocalDensity provides scaledDensity,
        LocalDarkStatusIconsOverride provides darkStatusTop,
        LocalStatusIconsCounter provides statusIconsCounter,
    ) {
        MaterialTheme(colorScheme = scheme, typography = typo) {
            CompositionLocalProvider(
                LocalTextStyle provides LocalTextStyle.current.copy(fontFamily = family),
                content = content,
            )
        }
    }
}

/** 系统的动画时长倍率。开发者选项里关掉动画时是 0f。 */
private fun animatorScale(ctx: android.content.Context): Float = runCatching {
    Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
}.getOrDefault(1f)

/** 本项目自己的 token 入口。写 `Lp.colors.acc` 而不是 `MaterialTheme.colorScheme.primary`。 */
object Lp {
    val colors: LpColors
        @Composable get() = LocalLpColors.current
    val type: LpType = LpType
    val radius: LpRadius = LpRadius
}

@Suppress("unused")
internal val sdkAtLeast31 = Build.VERSION.SDK_INT >= 31
