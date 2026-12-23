package xyz.linplayer.app

import android.content.Context
import android.os.Build
import io.sentry.Sentry
import io.sentry.SentryEvent
import io.sentry.SentryLevel
import io.sentry.SentryOptions
import io.sentry.android.core.SentryAndroid
import io.sentry.protocol.Message
import xyz.linplayer.shared.BuildConfig

/**
 * 崩溃上报(Sentry)。口径与 PC 端 `Telemetry.cs` 一致:只报崩溃 + 匿名活跃人数,
 * 不采 PII、不开性能追踪;出站前抹掉 URL 里的 api_key/token(Emby 请求 URL 就带 token)。
 *
 * 播放报错时的「发送脱敏日志」按钮走 [reportPlaybackError],仅在用户主动点击时发送。
 */
object Telemetry {
    enum class ReportResult { Sent, NotConfigured, Failed }

    private const val MAX_LOG_CHARS = 12_000

    fun init(ctx: Context) {
        // 本地构建没注 DSN = 不启用,开发机的崩溃不灌进线上
        if (BuildConfig.SENTRY_DSN.isEmpty()) return
        SentryAndroid.init(ctx) { configure(it, BuildConfig.SENTRY_DSN, BuildConfig.VERSION_NAME) }
    }

    fun configure(o: SentryOptions, dsn: String, version: String) {
        o.dsn = dsn
        // 前缀和 PC 端区分:两端进同一个项目,活跃人数徽章要一起数
        o.release = "linplayer-android@$version"
        o.isSendDefaultPii = false
        o.tracesSampleRate = null
        o.isEnableAutoSessionTracking = true
        o.beforeSend = SentryOptions.BeforeSendCallback { ev, _ -> scrub(ev) }
    }

    /** 用户在播放报错页主动点击「发送脱敏日志」时调用。请在后台线程读取 [logDump]。 */
    fun reportPlaybackError(
        platform: String,
        engine: String,
        reason: String,
        logDump: String,
    ): ReportResult {
        if (!Sentry.isEnabled()) return ReportResult.NotConfigured
        return runCatching {
            val safeReason = scrubLog(reason).take(1000)
            val safeLog = scrubLog(logDump).takeLast(MAX_LOG_CHARS)
            val ev = SentryEvent().apply {
                level = SentryLevel.ERROR
                message = Message().apply {
                    formatted = "Playback error [$platform/$engine]: $safeReason"
                }
                setTag("platform", platform)
                setTag("engine", engine)
                setTag("source", "user_report")
                setTag("abi", Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown")
                setTag("android_sdk", Build.VERSION.SDK_INT.toString())
                setExtra("reason", safeReason)
                setExtra("log_tail", safeLog)
            }
            val id = Sentry.captureEvent(ev)
            Sentry.flush(3_000)
            if (id == io.sentry.protocol.SentryId.EMPTY_ID) ReportResult.Failed else ReportResult.Sent
        }.getOrDefault(ReportResult.Failed)
    }

    private fun scrub(ev: SentryEvent): SentryEvent {
        ev.message?.let { m -> ev.message = Message().apply { message = scrub(m.message); formatted = scrub(m.formatted) } }
        ev.exceptions?.forEach { it.value = scrub(it.value) }
        return ev
    }

    private val secretQuery =
        Regex("""(?i)\b(api_key|apikey|x-emby-token|token|access_token|pw|password|sign|authorization)=[^&\s"'<>]+""")

    private val urlAuthority =
        Regex("""(?i)(https?://)(?!127\.0\.0\.1(?::|/|\b)|localhost(?::|/|\b))[^/\s"'<>]+""")

    private val ipv4 =
        Regex("""\b(?!127\.0\.0\.1\b)(?:\d{1,3}\.){3}\d{1,3}\b""")

    fun scrub(s: String?): String? = s?.let { secretQuery.replace(it, "$1=<redacted>") }

    /** 日志脱敏:抹掉敏感查询参数、外部域名/端口/URL 凭据以及非回环 IPv4(保留 127.0.0.1 本地流代理信息)。 */
    fun scrubLog(s: String): String =
        s.let { secretQuery.replace(it, "$1=<redacted>") }
            .let { urlAuthority.replace(it, "$1<host>") }
            .let { ipv4.replace(it, "<ip>") }
}
