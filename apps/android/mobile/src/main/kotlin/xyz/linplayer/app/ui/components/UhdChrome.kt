package xyz.linplayer.app.ui.components

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.SweepGradient
import android.os.Build
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.serialization.json.JsonObject
import xyz.linplayer.app.MobileActivity
import xyz.linplayer.app.R
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.ui.Route
import xyz.linplayer.app.ui.theme.LocalMotionScale
import xyz.linplayer.app.ui.theme.Lp

/**
 * UHD 专属圆形品牌图标。
 *
 * - 激活态：原彩展示 + `0.5dp` 极弱高光内描边。
 * - 灰态（仅服务器管理页未登录卡片）：去饱和度灰阶滤镜 + `alpha = 0.45f`。
 */
@Composable
fun UhdBrandIcon(
    size: Dp,
    grayscale: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val colorFilter = remember(grayscale) {
        if (grayscale) {
            ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) })
        } else {
            null
        }
    }
    val borderColor = if (Lp.colors.isDark) {
        Color.White.copy(alpha = 0.22f)
    } else {
        Color.Black.copy(alpha = 0.14f)
    }
    Image(
        painter = painterResource(R.drawable.ic_uhd_brand),
        contentDescription = "UHD",
        contentScale = ContentScale.Crop,
        colorFilter = colorFilter,
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .then(
                if (grayscale) {
                    Modifier.alpha(0.45f)
                } else {
                    Modifier.border(0.5.dp, borderColor, CircleShape)
                }
            ),
    )
}

/** 深色模式：从 UHD 图标霓虹播放三角提取的跑马灯色带，余下约 58% 周长淡出为克制的发丝描边。 */
private val UhdMarqueeColorsDark: IntArray = intArrayOf(
    Color.White.copy(alpha = 0.10f).toArgb(), // 0.00
    Color.White.copy(alpha = 0.10f).toArgb(), // 0.56
    Color(0xFF00D4FF).toArgb(),               // 0.62 青蓝
    Color(0xFF2563EB).toArgb(),               // 0.69 湛蓝
    Color(0xFFA855F7).toArgb(),               // 0.77 霓虹紫
    Color(0xFFFF7A59).toArgb(),               // 0.84 珊瑚橙
    Color(0xFFFFD166).toArgb(),               // 0.90 柔金
    Color(0xFF4ADE80).toArgb(),               // 0.95 青绿
    Color.White.copy(alpha = 0.10f).toArgb(), // 1.00
)

/** 浅色模式：底轨切为暗色细线，并适度加深色带饱和度保证浅底清晰度。 */
private val UhdMarqueeColorsLight: IntArray = intArrayOf(
    Color.Black.copy(alpha = 0.12f).toArgb(), // 0.00
    Color.Black.copy(alpha = 0.12f).toArgb(), // 0.56
    Color(0xFF0284C7).toArgb(),               // 0.62 深青蓝
    Color(0xFF2563EB).toArgb(),               // 0.69 湛蓝
    Color(0xFF9333EA).toArgb(),               // 0.77 深霓虹紫
    Color(0xFFEA580C).toArgb(),               // 0.84 深珊瑚橙
    Color(0xFFD97706).toArgb(),               // 0.90 深琥珀金
    Color(0xFF16A34A).toArgb(),               // 0.95 深青绿
    Color.Black.copy(alpha = 0.12f).toArgb(), // 1.00
)

private val UhdMarqueePositions: FloatArray = floatArrayOf(
    0.00f, 0.56f, 0.62f, 0.69f, 0.77f, 0.84f, 0.90f, 0.95f, 1.00f,
)

/**
 * UHD 原生模式专属跑马灯描边动效。
 *
 * 仅当 `enabled == true`（`source_kind == "uhd"` 已登录态）生效；
 * 尊重 `LocalMotionScale`，动效关闭时静止于 `35f` 角度不闪烁、不耗电。
 */
fun Modifier.uhdMarqueeBorder(
    shape: Shape,
    strokeWidth: Dp = 1.25.dp,
    enabled: Boolean = true,
): Modifier {
    if (!enabled) return this
    return composed {
        val motionScale = LocalMotionScale.current
        val colors = if (Lp.colors.isDark) UhdMarqueeColorsDark else UhdMarqueeColorsLight
        val angle = if (motionScale > 0f) {
            val transition = rememberInfiniteTransition(label = "uhdMarquee")
            val animated by transition.animateFloat(
                initialValue = 0f,
                targetValue = 360f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 3800, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
                label = "uhdMarqueeAngle",
            )
            animated
        } else {
            35f
        }
        val matrix = remember { Matrix() }
        drawWithContent {
            drawContent()
            val strokePx = strokeWidth.toPx()
            val half = strokePx / 2f
            val cx = size.width / 2f
            val cy = size.height / 2f
            if (size.width <= 0f || size.height <= 0f) return@drawWithContent
            val shader = SweepGradient(cx, cy, colors, UhdMarqueePositions)
            matrix.reset()
            matrix.setRotate(angle, cx, cy)
            shader.setLocalMatrix(matrix)
            val outline = shape.createOutline(size, layoutDirection, this)
            drawOutline(
                outline = outline,
                brush = ShaderBrush(shader),
                style = Stroke(width = strokePx.coerceAtLeast(half)),
            )
        }
    }
}

/**
 * 系统通知 / Live Update 点击「返回播放」的进程内信号。
 *
 * 同时保存 `pending` 标记与 `MutableSharedFlow`：热启动直接触发，冷启动在
 * [WatchPartySystemNotifier] 挂载后补发一次，避免丢失或重复导航。
 */
object WatchPartyReturnSignal {
    const val EXTRA_RETURN = "lp_watchparty_return"

    @Volatile
    private var pending: Boolean = false

    private val _events = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val events = _events.asSharedFlow()

    fun trigger() {
        pending = true
        _events.tryEmit(Unit)
    }

    internal fun consumePending(): Boolean {
        val hit = pending
        pending = false
        return hit
    }
}

/**
 * 同看活跃状态系统级 Ongoing / Live Updates 通知。
 *
 * - Android 16+ (API 36+)：通过反射启用 `setRequestPromotedOngoing(true)` 与
 *   `setShortCriticalText("同看 · N人")`，交给系统实时活动 / 状态栏胶囊呈现。
 * - Android 15 及以下 / 不支持 ROM：在系统通知栏作为常驻通知展示，不在 App 内绘制任何悬浮岛。
 */
private object WatchPartyNotifier {
    private const val CHANNEL_ID = "watch_party"
    private const val NOTIF_ID = 41007

    fun sync(context: Context, wp: JsonObject?) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val connected = wp != null && wp.bool("connected")
            if (!connected) {
                nm.cancel(NOTIF_ID)
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED
                ) return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    val ch = NotificationChannel(
                        CHANNEL_ID,
                        "UHD 同看状态",
                        NotificationManager.IMPORTANCE_LOW,
                    ).apply {
                        setShowBadge(false)
                        description = "显示当前正在进行的 UHD 同看房间状态"
                    }
                    nm.createNotificationChannel(ch)
                }
            }
            val title = wp.str("media_title")?.takeIf { it.isNotBlank() } ?: "UHD 同看房间"
            val members = wp["members"].arr().size.coerceAtLeast(1)
            val phase = wp.str("phase")
            val phaseText = when (phase) {
                "playing" -> "同步播放中"
                "paused" -> "已暂停"
                "buffering" -> "缓冲对齐中"
                else -> "等待起播"
            }
            val returnIntent = Intent(context, MobileActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(WatchPartyReturnSignal.EXTRA_RETURN, true)
            }
            val returnPendingIntent = PendingIntent.getActivity(
                context,
                NOTIF_ID,
                returnIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(context, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(context)
            }
            builder
                .setSmallIcon(xyz.linplayer.shared.R.mipmap.ic_launcher)
                .setContentTitle("同看中 · ${members}人 · $phaseText")
                .setContentText("《$title》 · 点击返回播放")
                .setSubText("UHD 同看")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_STATUS)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(returnPendingIntent)
                .addAction(Notification.Action.Builder(null, "返回播放", returnPendingIntent).build())
            if (Build.VERSION.SDK_INT >= 36) {
                runCatching {
                    val m = builder.javaClass.getMethod("setRequestPromotedOngoing", Boolean::class.javaPrimitiveType)
                    m.invoke(builder, true)
                }
                runCatching {
                    val m = builder.javaClass.getMethod("setShortCriticalText", String::class.java)
                    m.invoke(builder, "同看 · ${members}人")
                }
            }
            nm.notify(NOTIF_ID, builder.build())
        }
    }
}

/**
 * 无 UI 的同看系统通知同步与点击返回导航桥接器。
 *
 * 监听 `app.watchParty` 状态并同步至 [WatchPartyNotifier]；当用户点击系统 Live Update /
 * 通知栏返回时，直接跳转至当前同看播放器（无影片时进入 UHD 中心）。
 */
@Composable
fun WatchPartySystemNotifier(nav: NavController) {
    val app = LocalApp.current
    val context = LocalContext.current
    val wp by app.watchParty.collectAsStateWithLifecycle()

    LaunchedEffect(wp) {
        WatchPartyNotifier.sync(context, wp)
    }

    LaunchedEffect(nav, app) {
        fun returnToWatchParty() {
            val active = app.watchParty.value?.takeIf { it.bool("connected") }
            val mediaObj = active?.get("media").obj()
            val mediaId = mediaObj?.str("item_id").orEmpty()
            val mediaTitle = active?.str("media_title")?.takeIf { it.isNotBlank() } ?: "同看影片"
            if (mediaId.isNotEmpty()) {
                nav.navigate(Route.Player(mediaId, mediaTitle)) { launchSingleTop = true }
            } else {
                nav.navigate(Route.Uhd) { launchSingleTop = true }
            }
        }

        if (WatchPartyReturnSignal.consumePending()) {
            returnToWatchParty()
        }
        WatchPartyReturnSignal.events.collect {
            if (WatchPartyReturnSignal.consumePending()) {
                returnToWatchParty()
            }
        }
    }
}
