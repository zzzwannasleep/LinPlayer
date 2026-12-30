package xyz.linplayer.tvlegacy.data

import android.app.ActivityManager
import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 设备本地 UI 与低端 TV 性能偏好（`SharedPreferences` 持久化 + `StateFlow` 响应式订阅）。
 *
 * 仅存放设备本地呈现/性能相关选项（跨账号/跨设备业务偏好仍由 Go Core `prefs.*` 负责）。
 */
object UiPrefs {
    private const val FILE = "lp_tv_legacy_ui"

    private const val K_THEME = "theme"
    private const val K_DISABLE_ANIMATIONS = "disable_animations"
    private const val K_LOW_MEM_RGB565 = "low_mem_rgb565"
    private const val K_DEFAULT_ENGINE = "default_engine"
    private const val K_MPV_HWDEC = "mpv_hwdec"
    private const val K_DANMAKU_MAX_COUNT = "danmaku_max_count"
    private const val K_DANMAKU_FPS = "danmaku_fps"
    private const val K_TRUST_ALL_SSL = "trust_all_ssl"
    private const val K_AUDIO_SOFT_DECODE = "audio_soft_decode"

    private const val K_TV_SEEK_STEP = "tv_seek_step"
    private const val K_TV_HOLD_SPEED = "tv_hold_speed"
    private const val K_TV_AUTO_NEXT = "tv_auto_next"
    private const val K_TV_EPISODE_VIEW = "tv_episode_view"
    private const val K_SHOW_RATING_BADGE = "show_rating_badge"
    private const val K_CARD_TITLE_LINES = "card_title_lines"
    private const val K_FONT_SCALE = "font_scale"

    const val ENGINE_EXO = "exo"
    const val ENGINE_MPV = "mpv"
    const val ENGINE_EXTERNAL = "external"

    const val HWDEC_MEDIACODEC_COPY = "mediacodec-copy"
    const val HWDEC_MEDIACODEC = "mediacodec"
    const val HWDEC_NO = "no"

    private val _theme = MutableStateFlow("dark")
    val theme: StateFlow<String> = _theme.asStateFlow()

    /** 关闭过渡动画（老盒子低性能模式）。 */
    private val _disableAnimations = MutableStateFlow(false)
    val disableAnimations: StateFlow<Boolean> = _disableAnimations.asStateFlow()

    /** Glide 海报解码使用 RGB_565 省内存模式（低 RAM 设备默认开启）。 */
    private val _lowMemRgb565 = MutableStateFlow(true)
    val lowMemRgb565: StateFlow<Boolean> = _lowMemRgb565.asStateFlow()

    /** 默认播放内核：`"exo"` | `"mpv"` | `"external"`。 */
    private val _defaultEngine = MutableStateFlow(ENGINE_EXO)
    val defaultEngine: StateFlow<String> = _defaultEngine.asStateFlow()

    /** libmpv 硬解策略：`"mediacodec-copy"` | `"mediacodec"` | `"no"`。 */
    private val _mpvHwdec = MutableStateFlow(HWDEC_MEDIACODEC_COPY)
    val mpvHwdec: StateFlow<String> = _mpvHwdec.asStateFlow()

    /** 弹幕同屏最大条数（低端盒子限流）。 */
    private val _danmakuMaxCount = MutableStateFlow(30)
    val danmakuMaxCount: StateFlow<Int> = _danmakuMaxCount.asStateFlow()

    /** 弹幕渲染帧率上限（15 / 30 / 60）。 */
    private val _danmakuFps = MutableStateFlow(30)
    val danmakuFps: StateFlow<Int> = _danmakuFps.asStateFlow()

    /** 忽略自签/不受信任 HTTPS 证书（仅用户主动开启时生效）。 */
    private val _trustAllSsl = MutableStateFlow(false)
    val trustAllSsl: StateFlow<Boolean> = _trustAllSsl.asStateFlow()

    /** ExoPlayer 默认开启 FFmpeg 音频软解（覆盖 AC3/EAC3/DTS/TrueHD）。 */
    private val _audioSoftDecode = MutableStateFlow(true)
    val audioSoftDecode: StateFlow<Boolean> = _audioSoftDecode.asStateFlow()

    private val _tvSeekStep = MutableStateFlow(10)
    val tvSeekStep: StateFlow<Int> = _tvSeekStep.asStateFlow()

    private val _tvHoldSpeed = MutableStateFlow(3.0)
    val tvHoldSpeed: StateFlow<Double> = _tvHoldSpeed.asStateFlow()

    private val _tvAutoNext = MutableStateFlow(true)
    val tvAutoNext: StateFlow<Boolean> = _tvAutoNext.asStateFlow()

    /** `"compact"` | `"detail"`。 */
    private val _tvEpisodeView = MutableStateFlow("compact")
    val tvEpisodeView: StateFlow<String> = _tvEpisodeView.asStateFlow()

    private val _showRatingBadge = MutableStateFlow(true)
    val showRatingBadge: StateFlow<Boolean> = _showRatingBadge.asStateFlow()

    private val _cardTitleLines = MutableStateFlow(1)
    val cardTitleLines: StateFlow<Int> = _cardTitleLines.asStateFlow()

    private val _fontScale = MutableStateFlow(1.0f)
    val fontScale: StateFlow<Float> = _fontScale.asStateFlow()

    /** 是否检测到低内存设备（`< 1GB RAM` 或 `ActivityManager.isLowRamDevice`）。 */
    @Volatile
    var isLowRamDevice: Boolean = false
        private set

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun load(ctx: Context) {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val lowRam = am?.isLowRamDevice == true ||
            (Runtime.getRuntime().maxMemory() <= 192L * 1024L * 1024L)
        isLowRamDevice = lowRam

        val sp = prefs(ctx)
        _theme.value = sp.getString(K_THEME, "dark") ?: "dark"
        _disableAnimations.value = sp.getBoolean(K_DISABLE_ANIMATIONS, false)
        _lowMemRgb565.value = if (sp.contains(K_LOW_MEM_RGB565)) {
            sp.getBoolean(K_LOW_MEM_RGB565, lowRam)
        } else {
            lowRam
        }
        _defaultEngine.value = sanitizeEngine(sp.getString(K_DEFAULT_ENGINE, ENGINE_EXO))
        _mpvHwdec.value = sanitizeHwdec(sp.getString(K_MPV_HWDEC, HWDEC_MEDIACODEC_COPY))
        _danmakuMaxCount.value = sp.getInt(K_DANMAKU_MAX_COUNT, if (lowRam) 25 else 40).coerceIn(10, 120)
        _danmakuFps.value = sp.getInt(K_DANMAKU_FPS, 30).coerceIn(15, 60)
        _trustAllSsl.value = sp.getBoolean(K_TRUST_ALL_SSL, false)
        _audioSoftDecode.value = sp.getBoolean(K_AUDIO_SOFT_DECODE, true)

        _tvSeekStep.value = sp.getInt(K_TV_SEEK_STEP, 10).coerceIn(5, 60)
        _tvHoldSpeed.value = sp.getFloat(K_TV_HOLD_SPEED, 3.0f).toDouble().coerceIn(1.5, 4.0)
        _tvAutoNext.value = sp.getBoolean(K_TV_AUTO_NEXT, true)
        _tvEpisodeView.value = sp.getString(K_TV_EPISODE_VIEW, "compact") ?: "compact"
        _showRatingBadge.value = sp.getBoolean(K_SHOW_RATING_BADGE, true)
        _cardTitleLines.value = sp.getInt(K_CARD_TITLE_LINES, 1).coerceIn(1, 2)
        _fontScale.value = sp.getFloat(K_FONT_SCALE, 1.0f).coerceIn(0.85f, 1.25f)
    }

    /** 长按播放键切换到的备用内置内核。 */
    fun otherEngine(of: String = _defaultEngine.value): String =
        if (of == ENGINE_EXO) ENGINE_MPV else ENGINE_EXO

    fun setTheme(ctx: Context, value: String) {
        _theme.value = value
        prefs(ctx).edit().putString(K_THEME, value).apply()
    }

    fun setDisableAnimations(ctx: Context, enabled: Boolean) {
        _disableAnimations.value = enabled
        prefs(ctx).edit().putBoolean(K_DISABLE_ANIMATIONS, enabled).apply()
    }

    fun setLowMemRgb565(ctx: Context, enabled: Boolean) {
        _lowMemRgb565.value = enabled
        prefs(ctx).edit().putBoolean(K_LOW_MEM_RGB565, enabled).apply()
    }

    fun setDefaultEngine(ctx: Context, engine: String) {
        val v = sanitizeEngine(engine)
        _defaultEngine.value = v
        prefs(ctx).edit().putString(K_DEFAULT_ENGINE, v).apply()
    }

    fun setMpvHwdec(ctx: Context, hwdec: String) {
        val v = sanitizeHwdec(hwdec)
        _mpvHwdec.value = v
        prefs(ctx).edit().putString(K_MPV_HWDEC, v).apply()
    }

    fun setDanmakuMaxCount(ctx: Context, count: Int) {
        val v = count.coerceIn(10, 120)
        _danmakuMaxCount.value = v
        prefs(ctx).edit().putInt(K_DANMAKU_MAX_COUNT, v).apply()
    }

    fun setDanmakuFps(ctx: Context, fps: Int) {
        val v = fps.coerceIn(15, 60)
        _danmakuFps.value = v
        prefs(ctx).edit().putInt(K_DANMAKU_FPS, v).apply()
    }

    fun setTrustAllSsl(ctx: Context, enabled: Boolean) {
        _trustAllSsl.value = enabled
        prefs(ctx).edit().putBoolean(K_TRUST_ALL_SSL, enabled).apply()
    }

    fun setAudioSoftDecode(ctx: Context, enabled: Boolean) {
        _audioSoftDecode.value = enabled
        prefs(ctx).edit().putBoolean(K_AUDIO_SOFT_DECODE, enabled).apply()
    }

    fun setTvSeekStep(ctx: Context, seconds: Int) {
        val v = seconds.coerceIn(5, 60)
        _tvSeekStep.value = v
        prefs(ctx).edit().putInt(K_TV_SEEK_STEP, v).apply()
    }

    fun setTvHoldSpeed(ctx: Context, speed: Double) {
        val v = speed.coerceIn(1.5, 4.0)
        _tvHoldSpeed.value = v
        prefs(ctx).edit().putFloat(K_TV_HOLD_SPEED, v.toFloat()).apply()
    }

    fun setTvAutoNext(ctx: Context, enabled: Boolean) {
        _tvAutoNext.value = enabled
        prefs(ctx).edit().putBoolean(K_TV_AUTO_NEXT, enabled).apply()
    }

    fun setTvEpisodeView(ctx: Context, mode: String) {
        val v = if (mode == "detail") "detail" else "compact"
        _tvEpisodeView.value = v
        prefs(ctx).edit().putString(K_TV_EPISODE_VIEW, v).apply()
    }

    fun setShowRatingBadge(ctx: Context, show: Boolean) {
        _showRatingBadge.value = show
        prefs(ctx).edit().putBoolean(K_SHOW_RATING_BADGE, show).apply()
    }

    fun setCardTitleLines(ctx: Context, lines: Int) {
        val v = lines.coerceIn(1, 2)
        _cardTitleLines.value = v
        prefs(ctx).edit().putInt(K_CARD_TITLE_LINES, v).apply()
    }

    fun setFontScale(ctx: Context, scale: Float) {
        val v = scale.coerceIn(0.85f, 1.25f)
        _fontScale.value = v
        prefs(ctx).edit().putFloat(K_FONT_SCALE, v).apply()
    }

    private fun sanitizeEngine(raw: String?): String = when (raw) {
        ENGINE_EXO, ENGINE_MPV, ENGINE_EXTERNAL -> raw
        else -> ENGINE_EXO
    }

    private fun sanitizeHwdec(raw: String?): String = when (raw) {
        HWDEC_MEDIACODEC_COPY, HWDEC_MEDIACODEC, HWDEC_NO -> raw
        else -> HWDEC_MEDIACODEC_COPY
    }
}
