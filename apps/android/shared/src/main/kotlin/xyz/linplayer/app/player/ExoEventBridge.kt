package xyz.linplayer.app.player

import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import xyz.linplayer.app.core.CoreClient
import xyz.linplayer.app.core.Logs
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG_EXO_BRIDGE = "lp-exo-bridge"
private const val CMD_REPORT_EXTERNAL_STATE = "player.reportExternalState"
private const val DEFAULT_HEARTBEAT_MS = 1000L

/**
 * 外部播放内核上报给 Go Core 的媒体元数据。
 * 与 `core/plugin/events.go` 中 `player.reportExternalState` 的入参一一对应。
 */
data class ExoMediaMeta(
    val itemId: String,
    val title: String = "",
    val seriesName: String = "",
    val season: Int = 0,
    val episode: Int = 0,
) {
    /** 合并同条目的补充元数据，绝不用空值覆盖已有有效信息。 */
    fun mergeWith(incoming: ExoMediaMeta): ExoMediaMeta = ExoMediaMeta(
        itemId = itemId,
        title = incoming.title.ifBlank { title },
        seriesName = incoming.seriesName.ifBlank { seriesName },
        season = if (incoming.season > 0) incoming.season else season,
        episode = if (incoming.episode > 0) incoming.episode else episode,
    )
}

/**
 * Android ExoPlayer 生命周期与状态心跳桥接器（SYNC-DATA-SPEC §5.3 / P2-3）。
 *
 * 将 ExoPlayer 的 [Player.Listener] 事件与 1 Hz 状态心跳串行发送至 Go Core 的
 * `player.reportExternalState` 命令，统一复用 `core/plugin/events.go` 状态机，
 * 使 `plugins/sync`（Trakt / Bangumi 自动 scrobble）与其余插件在 ExoPlayer 下完整工作。
 *
 * 线程模型：
 * - 所有 ExoPlayer 属性读取与监听回调均发生在 `player.applicationLooper` 线程；
 * - 上报载荷写入无阻塞串行 [Channel]，由独立 `Dispatchers.IO` 协程按严格 FIFO 顺序发出；
 * - 所有 FFI 调用均包裹 `runCatching`，断网/异常绝不影响播放体验；
 * - `detach()` 会先将带**最后有效 `position` / `duration`**的 `stop` 事件入队，
 *   再关闭通道由 IO 协程排空送达（不因页面销毁而丢失 `stop`）。
 */
class ExoEventBridge(
    private val player: ExoPlayer,
    private val heartbeatMs: Long = DEFAULT_HEARTBEAT_MS,
    private val report: suspend (command: String, args: Map<String, Any?>) -> Unit = { cmd, args ->
        CoreClient.get().call(cmd, args)
    },
) {
    private val handler = Handler(player.applicationLooper)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val channel = Channel<Map<String, Any?>>(capacity = Channel.UNLIMITED)
    private val detached = AtomicBoolean(false)

    @Volatile private var attached = false
    @Volatile private var currentMeta = ExoMediaMeta(itemId = "")
    @Volatile private var hasStarted = false
    @Volatile private var startedForItem: String? = null
    @Volatile private var eofSentForItem: String? = null
    @Volatile private var lastPaused = false
    @Volatile private var wasBuffering = false
    @Volatile private var lastValidPosition = 0.0
    @Volatile private var lastValidDuration = 0.0

    private val heartbeatTask = object : Runnable {
        override fun run() {
            if (!attached || detached.get()) return
            runCatching {
                val state = player.playbackState
                if (state != Player.STATE_IDLE && state != Player.STATE_ENDED) {
                    val posMs = player.currentPosition
                    val durMs = player.duration
                    updatePositionDuration(posMs, durMs, preservePositiveOnZero = false)
                    if (hasStarted && player.isPlaying) {
                        enqueue(
                            buildPayload(
                                event = "status",
                                meta = currentMeta,
                                position = lastValidPosition,
                                duration = lastValidDuration,
                                playing = true,
                                paused = false,
                                buffering = state == Player.STATE_BUFFERING,
                                eof = false,
                            )
                        )
                    }
                }
            }
            if (attached && !detached.get()) {
                handler.postDelayed(this, heartbeatMs.coerceIn(500L, 1000L))
            }
        }
    }

    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (!attached || detached.get()) return
            when (playbackState) {
                Player.STATE_READY -> handleReady()
                Player.STATE_BUFFERING -> handleBuffering()
                Player.STATE_ENDED -> handleEnded()
                Player.STATE_IDLE -> Unit
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (!attached || detached.get() || !hasStarted) return
            val state = player.playbackState
            if (state == Player.STATE_ENDED || state == Player.STATE_IDLE) return
            if (isPlaying) {
                if (lastPaused) {
                    lastPaused = false
                    updateFromPlayer(preservePositiveOnZero = false)
                    enqueue(
                        buildPayload(
                            event = "resume",
                            meta = currentMeta,
                            position = lastValidPosition,
                            duration = lastValidDuration,
                            playing = true,
                            paused = false,
                            buffering = state == Player.STATE_BUFFERING,
                            eof = false,
                        )
                    )
                }
            } else if (!player.playWhenReady) {
                // 仅在非播放意愿时视作暂停，避免网络缓冲期间误报 pause/resume
                emitPauseIfNeeded(state)
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!attached || detached.get() || !hasStarted) return
            val state = player.playbackState
            if (state == Player.STATE_ENDED || state == Player.STATE_IDLE) return
            if (!playWhenReady) {
                emitPauseIfNeeded(state)
            } else if (state == Player.STATE_READY && lastPaused) {
                lastPaused = false
                updateFromPlayer(preservePositiveOnZero = false)
                enqueue(
                    buildPayload(
                        event = "resume",
                        meta = currentMeta,
                        position = lastValidPosition,
                        duration = lastValidDuration,
                        playing = player.isPlaying,
                        paused = false,
                        buffering = false,
                        eof = false,
                    )
                )
            }
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (!attached || detached.get()) return
            if (reason != Player.DISCONTINUITY_REASON_SEEK &&
                reason != Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT
            ) {
                return
            }
            val posSec = if (newPosition.positionMs >= 0L && newPosition.positionMs != C.TIME_UNSET) {
                newPosition.positionMs / 1000.0
            } else {
                0.0
            }
            // seek 必须完整透传 0.0 秒，绝不用旧位置兜底
            lastValidPosition = posSec
            val durMs = runCatching { player.duration }.getOrDefault(C.TIME_UNSET)
            if (durMs > 0L && durMs != C.TIME_UNSET) {
                lastValidDuration = durMs / 1000.0
            }
            if (!hasStarted) return
            val state = player.playbackState
            val isPaused = !player.playWhenReady
            lastPaused = isPaused
            if (state != Player.STATE_ENDED && eofSentForItem == currentMeta.itemId) {
                eofSentForItem = null
            }
            enqueue(
                buildPayload(
                    event = "seek",
                    meta = currentMeta,
                    position = posSec,
                    duration = lastValidDuration,
                    playing = player.isPlaying,
                    paused = isPaused,
                    buffering = state == Player.STATE_BUFFERING,
                    eof = false,
                )
            )
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (!attached || detached.get()) return
            val newId = mediaItem?.mediaId?.takeIf { it.isNotBlank() } ?: return
            if (newId == currentMeta.itemId) return
            val md = mediaItem.mediaMetadata
            val nextMeta = ExoMediaMeta(
                itemId = newId,
                title = md.title?.toString().orEmpty(),
                seriesName = md.albumTitle?.toString().orEmpty(),
                season = md.discNumber ?: 0,
                episode = md.trackNumber ?: 0,
            )
            applyMetaOnPlayerThread(nextMeta)
        }

        override fun onPlayerError(error: PlaybackException) {
            if (!attached || detached.get()) return
            updateFromPlayer(preservePositiveOnZero = true)
            val errMsg = buildString {
                append(error.errorCodeName)
                val msg = error.message
                if (!msg.isNullOrBlank()) {
                    append(": ")
                    append(msg)
                }
            }
            enqueue(
                buildPayload(
                    event = "error",
                    meta = currentMeta,
                    position = lastValidPosition,
                    duration = lastValidDuration,
                    playing = false,
                    paused = true,
                    buffering = false,
                    eof = false,
                    error = errMsg,
                    itemIdOverride = if (hasStarted) currentMeta.itemId else "",
                )
            )
            stopHeartbeat()
        }
    }

    init {
        ioScope.launch {
            for (payload in channel) {
                runCatching {
                    report(CMD_REPORT_EXTERNAL_STATE, payload)
                }.onFailure { e ->
                    Logs.w(TAG_EXO_BRIDGE, "上报外部播放状态失败(已忽略): ${e.message}")
                }
            }
        }
    }

    /** 挂载监听器并启动心跳。幂等。 */
    fun attach(initialMeta: ExoMediaMeta) {
        if (detached.get()) return
        runOnPlayerThread {
            if (attached || detached.get()) return@runOnPlayerThread
            currentMeta = initialMeta
            attached = true
            runCatching {
                player.addListener(listener)
                if (player.playbackState == Player.STATE_READY && initialMeta.itemId.isNotBlank()) {
                    handleReady()
                }
            }.onFailure { e ->
                Logs.w(TAG_EXO_BRIDGE, "挂载 ExoPlayer 监听失败: ${e.message}")
            }
            startHeartbeat()
        }
    }

    /**
     * 更新媒体元数据或通知切集。
     * - 同 `itemId`：补充 `title`/`seriesName`/`season`/`episode`（不覆盖已有有效值），已起播时同步一次 `status`；
     * - 不同 `itemId`：若当前会话已起播，立即发出 `episode_change`（核心层会先用旧位置补发上一集 `player.end`）。
     */
    fun updateMeta(meta: ExoMediaMeta) {
        if (detached.get() || meta.itemId.isBlank()) return
        runOnPlayerThread {
            if (!attached || detached.get()) return@runOnPlayerThread
            applyMetaOnPlayerThread(meta)
        }
    }

    /**
     * 卸载监听器、停止心跳并发送带最后有效 `position` / `duration` 的 `stop` 事件。
     * 幂等；即便 ExoPlayer 已先被 `release()` 也能安全使用已缓存的最后有效位置。
     */
    fun detach() {
        if (!detached.compareAndSet(false, true)) return
        val wasAttached = attached
        attached = false
        val doDetach: () -> Unit = {
            stopHeartbeat()
            runCatching { player.removeListener(listener) }
            // 仅在播放器仍在有效非结束态且返回正位置时采样，绝不用 0 覆盖最后有效位置
            runCatching {
                val state = player.playbackState
                if (state != Player.STATE_IDLE && state != Player.STATE_ENDED) {
                    val posMs = player.currentPosition
                    val durMs = player.duration
                    updatePositionDuration(posMs, durMs, preservePositiveOnZero = true)
                }
            }
            if (wasAttached && hasStarted && currentMeta.itemId.isNotBlank()) {
                enqueue(
                    buildPayload(
                        event = "stop",
                        meta = currentMeta,
                        position = lastValidPosition,
                        duration = lastValidDuration,
                        playing = false,
                        paused = true,
                        buffering = false,
                        eof = eofSentForItem == currentMeta.itemId,
                    )
                )
            }
            channel.close()
        }
        if (Looper.myLooper() == player.applicationLooper) {
            doDetach()
        } else {
            val posted = handler.post(doDetach)
            if (!posted) {
                // 若 Looper 已退出，仍补发 stop 并关闭通道，确保不丢末帧
                if (wasAttached && hasStarted && currentMeta.itemId.isNotBlank()) {
                    enqueue(
                        buildPayload(
                            event = "stop",
                            meta = currentMeta,
                            position = lastValidPosition,
                            duration = lastValidDuration,
                            playing = false,
                            paused = true,
                            buffering = false,
                            eof = eofSentForItem == currentMeta.itemId,
                        )
                    )
                }
                channel.close()
            }
        }
    }

    private fun applyMetaOnPlayerThread(incoming: ExoMediaMeta) {
        val prev = currentMeta
        if (prev.itemId.isNotBlank() && incoming.itemId != prev.itemId) {
            currentMeta = incoming
            if (hasStarted) {
                lastValidPosition = 0.0
                lastValidDuration = 0.0
                eofSentForItem = null
                wasBuffering = false
                lastPaused = false
                startedForItem = incoming.itemId
                val state = runCatching { player.playbackState }.getOrDefault(Player.STATE_BUFFERING)
                val playing = runCatching { player.playWhenReady }.getOrDefault(true)
                enqueue(
                    buildPayload(
                        event = "episode_change",
                        meta = incoming,
                        position = 0.0,
                        duration = 0.0,
                        playing = playing,
                        paused = !playing,
                        buffering = state == Player.STATE_BUFFERING,
                        eof = false,
                    )
                )
            } else {
                startedForItem = null
                eofSentForItem = null
                lastValidPosition = 0.0
                lastValidDuration = 0.0
            }
            return
        }

        val merged = if (prev.itemId.isBlank()) incoming else prev.mergeWith(incoming)
        val changed = merged != prev
        currentMeta = merged
        if (changed && hasStarted && merged.itemId.isNotBlank()) {
            val state = runCatching { player.playbackState }.getOrDefault(Player.STATE_READY)
            val isPlaying = runCatching { player.isPlaying }.getOrDefault(!lastPaused)
            enqueue(
                buildPayload(
                    event = "status",
                    meta = merged,
                    position = lastValidPosition,
                    duration = lastValidDuration,
                    playing = isPlaying,
                    paused = lastPaused,
                    buffering = state == Player.STATE_BUFFERING,
                    eof = eofSentForItem == merged.itemId,
                )
            )
        }
    }

    private fun handleReady() {
        val meta = currentMeta
        if (meta.itemId.isBlank()) return
        updateFromPlayer(preservePositiveOnZero = false)
        val playWhenReady = runCatching { player.playWhenReady }.getOrDefault(true)
        val isPlaying = runCatching { player.isPlaying }.getOrDefault(playWhenReady)
        if (!hasStarted || startedForItem != meta.itemId) {
            hasStarted = true
            startedForItem = meta.itemId
            eofSentForItem = null
            wasBuffering = false
            lastPaused = !playWhenReady
            enqueue(
                buildPayload(
                    event = "start",
                    meta = meta,
                    position = lastValidPosition,
                    duration = lastValidDuration,
                    playing = playWhenReady,
                    paused = !playWhenReady,
                    buffering = false,
                    eof = false,
                )
            )
        } else if (wasBuffering) {
            wasBuffering = false
            lastPaused = !playWhenReady
            enqueue(
                buildPayload(
                    event = "status",
                    meta = meta,
                    position = lastValidPosition,
                    duration = lastValidDuration,
                    playing = isPlaying,
                    paused = !playWhenReady,
                    buffering = false,
                    eof = false,
                )
            )
        }
        // 恢复 1Hz 进度心跳（防止 onPlayerError 停止心跳后重试成功却永久停摆）
        if (attached && !detached.get()) {
            startHeartbeat()
        }
    }

    private fun handleBuffering() {
        wasBuffering = true
        if (!hasStarted || currentMeta.itemId.isBlank()) return
        updateFromPlayer(preservePositiveOnZero = true)
        enqueue(
            buildPayload(
                event = "status",
                meta = currentMeta,
                position = lastValidPosition,
                duration = lastValidDuration,
                playing = false,
                paused = lastPaused,
                buffering = true,
                eof = false,
            )
        )
    }

    private fun handleEnded() {
        val meta = currentMeta
        if (meta.itemId.isBlank() || eofSentForItem == meta.itemId) return
        updateFromPlayer(preservePositiveOnZero = true)
        eofSentForItem = meta.itemId
        wasBuffering = false
        lastPaused = true
        enqueue(
            buildPayload(
                event = "eof",
                meta = meta,
                position = lastValidPosition,
                duration = lastValidDuration,
                playing = false,
                paused = true,
                buffering = false,
                eof = true,
            )
        )
    }

    private fun emitPauseIfNeeded(state: Int) {
        if (lastPaused) return
        lastPaused = true
        updateFromPlayer(preservePositiveOnZero = true)
        enqueue(
            buildPayload(
                event = "pause",
                meta = currentMeta,
                position = lastValidPosition,
                duration = lastValidDuration,
                playing = false,
                paused = true,
                buffering = state == Player.STATE_BUFFERING,
                eof = false,
            )
        )
    }

    private fun updateFromPlayer(preservePositiveOnZero: Boolean) {
        runCatching {
            updatePositionDuration(player.currentPosition, player.duration, preservePositiveOnZero)
        }
    }

    private fun updatePositionDuration(posMs: Long, durMs: Long, preservePositiveOnZero: Boolean) {
        if (posMs >= 0L && posMs != C.TIME_UNSET) {
            val sec = posMs / 1000.0
            if (!preservePositiveOnZero || sec > 0.0 || lastValidPosition <= 0.0) {
                lastValidPosition = sec
            }
        }
        if (durMs > 0L && durMs != C.TIME_UNSET) {
            lastValidDuration = durMs / 1000.0
        }
    }

    private fun buildPayload(
        event: String,
        meta: ExoMediaMeta,
        position: Double,
        duration: Double,
        playing: Boolean,
        paused: Boolean,
        buffering: Boolean,
        eof: Boolean,
        error: String = "",
        itemIdOverride: String? = null,
    ): Map<String, Any?> = buildMap {
        put("engine", "exo")
        put("event", event)
        put("item_id", itemIdOverride ?: meta.itemId)
        put("title", meta.title)
        put("series_name", meta.seriesName)
        put("season", meta.season)
        put("episode", meta.episode)
        put("position", position)
        put("duration", duration)
        put("playing", playing)
        put("paused", paused)
        put("buffering", buffering)
        put("eof", eof)
        if (error.isNotEmpty()) put("error", error)
    }

    private fun enqueue(payload: Map<String, Any?>) {
        channel.trySend(payload)
    }

    private fun startHeartbeat() {
        handler.removeCallbacks(heartbeatTask)
        handler.postDelayed(heartbeatTask, heartbeatMs.coerceIn(500L, 1000L))
    }

    private fun stopHeartbeat() {
        handler.removeCallbacks(heartbeatTask)
    }

    private fun runOnPlayerThread(block: () -> Unit) {
        if (Looper.myLooper() == player.applicationLooper) {
            block()
        } else {
            handler.post(block)
        }
    }
}
