package xyz.linplayer.app.ui.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import xyz.linplayer.app.MainActivity
import xyz.linplayer.app.core.CoreClient
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.dbl
import xyz.linplayer.app.data.str

/**
 * 活跃播放内核控制回调口：允许 ExoPlayer 与 mpv 统一响应 MediaSession 媒体控制键与音频焦点变化。
 * 未注册时自动回落到核心层 `player.*` 命令（mpv 默认路径）。
 */
interface ActivePlaybackController {
    fun onPlay()
    fun onPause()
    fun onSeekTo(posSecs: Double)
    fun onStop()
    fun onSetVolume(volume01: Float)
}

/**
 * 前台服务 + MediaSession + 音频焦点(U1.21 / U1.22 / U1.23)。
 *
 * ★ **支持双内核（mpv / ExoPlayer）**：
 *   · 用平台的 `MediaSessionCompat` + `MediaStyle` 通知；
 *   · 优先将控制指令与音频焦点事件分发给已注册的 [ActivePlaybackController]，
 *     未注册时自动回落成 `player.*` 命令发给核心层。
 *
 * ★ Android 14 起 `foregroundServiceType` 必填(清单里写了 `mediaPlayback`),
 *   且 `startForeground` 必须在 5 秒内调,否则 ANR。所以它在 `onStartCommand` 的第一行。
 */
class PlaybackService : Service() {

    private lateinit var session: MediaSessionCompat
    private var focusRequest: AudioFocusRequest? = null
    private var focusListener: AudioManager.OnAudioFocusChangeListener? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotiTitle: String? = null
    private var lastNotiPaused: Boolean? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val core get() = CoreClient.get()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()

        session = MediaSessionCompat(this, "LinPlayer").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() = dispatchPlay()
                override fun onPause() = dispatchPause()
                override fun onSeekTo(pos: Long) = dispatchSeekTo(pos)
                override fun onStop() = dispatchStop()
            })
            isActive = true
        }

        // 播放状态跟着核心层的 player.status 走,不自己数
        scope.launch {
            core.events.collect { ev ->
                if (ev.name != "player.status") return@collect
                val o = ev.data as? JsonObject
                val paused = o.bool("paused")
                val pos = ((o.dbl("position") ?: 0.0) * 1000).toLong()
                session.setPlaybackState(
                    PlaybackStateCompat.Builder()
                        .setActions(
                            PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
                                PlaybackStateCompat.ACTION_SEEK_TO or PlaybackStateCompat.ACTION_STOP
                        )
                        .setState(
                            if (paused) PlaybackStateCompat.STATE_PAUSED else PlaybackStateCompat.STATE_PLAYING,
                            pos, if (paused) 0f else 1f,
                        ).build()
                )
                notify(o.str("title") ?: "LinPlayer", paused)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // ★ 5 秒内必须调,否则 ANR。放在第一行,别排在任何 IO 后面
        val title = lastNotiTitle ?: "LinPlayer"
        val paused = lastNotiPaused ?: false
        startForeground(NOTI_ID, buildNotification(title, paused))
        lastNotiTitle = title
        lastNotiPaused = paused
        requestFocus()
        acquireWake()
        // Android 12+ 禁止系统后台重启前台服务，必须返回 START_NOT_STICKY 防止 ForegroundServiceStartNotAllowedException
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWake()
        abandonFocus()
        lastNotiTitle = null
        lastNotiPaused = null
        session.isActive = false
        session.release()
        scope.cancel()
        super.onDestroy()
    }

    /**
     * 音频焦点(U1.23)。
     *
     * ★ **duck 走降音量而不是暂停** —— 导航提示音只有两三秒,
     *   为它暂停再恢复会打断观看节奏;而永久丢失(别的 App 开始播)才暂停。
     */
    private fun requestFocus() {
        if (focusListener != null) return
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val listener = AudioManager.OnAudioFocusChangeListener { change ->
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS -> dispatchPause()
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> dispatchPause()
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> dispatchVolume(30)
                AudioManager.AUDIOFOCUS_GAIN -> dispatchVolume(100)
            }
        }
        focusListener = listener
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .setOnAudioFocusChangeListener(listener)
                .build()
            focusRequest = req
            am.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(listener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        }
    }

    private fun abandonFocus() {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { am.abandonAudioFocusRequest(it) }
            focusRequest = null
        } else {
            @Suppress("DEPRECATION")
            focusListener?.let { am.abandonAudioFocus(it) }
        }
        focusListener = null
    }

    /** 后台播放期间保住 CPU。**屏幕常亮是 Activity 的事**(FLAG_KEEP_SCREEN_ON),不在这。 */
    private fun acquireWake() {
        val existing = wakeLock
        if (existing != null) {
            if (!existing.isHeld) existing.acquire(4 * 60 * 60 * 1000L)
            return
        }
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LinPlayer::playback").apply {
            setReferenceCounted(false)
            acquire(4 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWake() {
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
    }

    private fun dispatchPlay() {
        val ctl = activeController
        if (ctl != null) scope.launch { runCatching { ctl.onPlay() } }
        else send("player.setPause", "paused" to false)
    }

    private fun dispatchPause() {
        val ctl = activeController
        if (ctl != null) scope.launch { runCatching { ctl.onPause() } }
        else send("player.setPause", "paused" to true)
    }

    private fun dispatchSeekTo(posMs: Long) {
        val posSecs = posMs / 1000.0
        val ctl = activeController
        if (ctl != null) scope.launch { runCatching { ctl.onSeekTo(posSecs) } }
        else send("player.seek", "pos" to posSecs)
    }

    private fun dispatchStop() {
        val ctl = activeController
        if (ctl != null) scope.launch { runCatching { ctl.onStop() } }
        else send("player.stopPlayback")
    }

    private fun dispatchVolume(percent: Int) {
        val ctl = activeController
        if (ctl != null) scope.launch { runCatching { ctl.onSetVolume((percent / 100f).coerceIn(0f, 1f)) } }
        else send("player.setVolume", "volume" to percent)
    }

    private fun send(cmd: String, vararg pairs: Pair<String, Any>) {
        scope.launch {
            runCatching {
                core.callJson(cmd, JsonObject(pairs.associate { (k, v) ->
                    k to when (v) {
                        is Number -> kotlinx.serialization.json.JsonPrimitive(v)
                        is Boolean -> kotlinx.serialization.json.JsonPrimitive(v)
                        else -> kotlinx.serialization.json.JsonPrimitive(v.toString())
                    }
                }))
            }
        }
    }

    private fun notify(title: String, paused: Boolean) {
        // 仅在标题或暂停状态发生变化时刷新通知，消除 4Hz 高频 Binder IPC
        if (title == lastNotiTitle && paused == lastNotiPaused) return
        lastNotiTitle = title
        lastNotiPaused = paused
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .notify(NOTI_ID, buildNotification(title, paused))
    }

    private fun buildNotification(title: String, paused: Boolean): Notification {
        val launch = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(this, MainActivity::class.java)
        val open = PendingIntent.getActivity(
            this, 0, launch,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle(title)
            .setContentText(if (paused) "已暂停" else "正在播放")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(open)
            .setOngoing(!paused)
            .setStyle(androidx.media.app.NotificationCompat.MediaStyle()
                .setMediaSession(session.sessionToken))
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val ch = NotificationChannel(CHANNEL, "播放控制", NotificationManager.IMPORTANCE_LOW)
        ch.setShowBadge(false)
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
    }

    companion object {
        private const val CHANNEL = "playback"
        private const val NOTI_ID = 1001

        @Volatile
        private var activeController: ActivePlaybackController? = null

        fun registerController(controller: ActivePlaybackController) {
            activeController = controller
        }

        fun unregisterController(controller: ActivePlaybackController) {
            if (activeController === controller) {
                activeController = null
            }
        }

        fun start(ctx: Context) = androidx.core.content.ContextCompat.startForegroundService(ctx, Intent(ctx, PlaybackService::class.java))
        fun stop(ctx: Context) = ctx.stopService(Intent(ctx, PlaybackService::class.java))
    }
}
