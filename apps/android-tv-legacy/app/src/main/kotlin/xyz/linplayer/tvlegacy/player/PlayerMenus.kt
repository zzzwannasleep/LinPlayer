package xyz.linplayer.tvlegacy.player

import android.content.Context
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.view.ViewGroup
import android.widget.Button
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.data.AppState
import xyz.linplayer.tvlegacy.data.Item
import xyz.linplayer.tvlegacy.data.UiPrefs
import xyz.linplayer.tvlegacy.data.bool
import xyz.linplayer.tvlegacy.data.long
import xyz.linplayer.tvlegacy.data.str
import kotlin.math.abs

/** API 21–35 兼容音频焦点管理器。 */
internal class PlayerAudioFocus(
    private val context: Context,
    private val onFocusLost: () -> Unit,
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var focusRequest: AudioFocusRequest? = null
    private val listener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            onFocusLost()
        }
    }

    @Suppress("DEPRECATION")
    fun request() {
        val am = audioManager ?: return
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
            am.requestAudioFocus(listener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        }
    }

    @Suppress("DEPRECATION")
    fun abandon() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { am.abandonAudioFocusRequest(it) }
        } else {
            am.abandonAudioFocus(listener)
        }
    }
}

/** 选集快捷横向列表适配器。 */
internal class QuickEpisodeAdapter(
    private val items: List<Item>,
    private val activeId: String,
    private val onPick: (Item) -> Unit,
) : RecyclerView.Adapter<QuickEpisodeAdapter.Holder>() {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val btn = Button(parent.context, null, 0, R.style.TvButton).apply {
            minWidth = 0
            minimumWidth = 0
            setPadding(20, 6, 20, 6)
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = 8 }
        }
        return Holder(btn)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val ep = items[position]
        val no = ep.episodeNo?.let { "E$it" } ?: "${position + 1}"
        holder.btn.text = "$no ${ep.name}".take(18)
        holder.btn.setTextColor(
            if (ep.id == activeId) Color.parseColor("#4DA3FF") else Color.parseColor("#F2F5F8")
        )
        holder.btn.setOnClickListener { onPick(ep) }
    }

    override fun getItemCount(): Int = items.size

    class Holder(val btn: Button) : RecyclerView.ViewHolder(btn)
}

/** 播放器设置抽屉菜单组装器（从 [PlayerFragment] 解耦）。 */
internal class PlayerMenuBuilder(
    private val context: Context,
    private val appState: AppState,
    private val scope: CoroutineScope,
    private val drawer: PlayerDrawerController,
) {
    companion object {
        val SPEEDS = listOf(0.5, 0.75, 1.0, 1.25, 1.5, 2.0, 2.5, 3.0)
    }

    interface Host {
        val activeEngine: String
        val canSwitchEngine: Boolean
        val speed: Double
        val videoFit: VideoFit
        val exoCtrl: ExoPlayerController?
        val mpvTracks: List<JsonObject>
        val versions: List<JsonObject>
        val mediaSourceId: String?
        val lines: List<JsonObject>
        val activeLineIdx: Int
        val currentItemId: String
        val currentTitle: String
        val sourceDanmakuInput: JsonObject?

        suspend fun refreshMpvTracks()
        fun onSwitchEngine(nextEngine: String)
        fun onOpenOnlineSubtitles()
        fun onSpeedChanged(speed: Double)
        fun onVideoFitChanged(fit: VideoFit)
        fun onVersionSelected(versionId: String)
        fun onLineSelected(index: Int)
        fun onLaunchExternal()
        fun onDanmakuToggled()
    }

    fun openRoot(h: Host) {
        val items = buildList {
            if (h.canSwitchEngine) {
                add(
                    DrawerEntry(
                        title = "播放内核",
                        value = if (h.activeEngine == UiPrefs.ENGINE_EXO) "ExoPlayer" else "libmpv",
                    ) {
                        drawer.close()
                        h.onSwitchEngine(if (h.activeEngine == UiPrefs.ENGINE_EXO) UiPrefs.ENGINE_MPV else UiPrefs.ENGINE_EXO)
                    }
                )
            }
            add(DrawerEntry("音轨", "选择") { openTracks(h, "audio") })
            add(DrawerEntry("字幕轨", "选择") { openTracks(h, "sub") })
            add(DrawerEntry("在线字幕", "6 大字幕源") {
                drawer.close()
                h.onOpenOnlineSubtitles()
            })
            add(DrawerEntry("字幕样式", "${(SubStyle.scale.value * 100).toInt()}%") { openSubStyle(h) })
            add(DrawerEntry("弹幕设置", if (DanmakuStyle.enabled.value) "已开启" else "已关闭") { openDanmaku(h) })
            add(DrawerEntry("播放倍速", "${h.speed}x") { openSpeed(h) })
            add(DrawerEntry("画面比例", h.videoFit.label) { openAspect(h) })
            if (h.versions.size > 1) {
                add(DrawerEntry("视频版本", "${h.versions.size} 个") { openVersions(h) })
            }
            if (h.lines.size > 1) {
                add(DrawerEntry("切换线路", "线路 ${h.activeLineIdx + 1}") { openLines(h) })
            }
            add(DrawerEntry("外部播放器打开", "Intent") {
                drawer.close()
                h.onLaunchExternal()
            })
        }
        drawer.showRoot("播放设置", items)
    }

    private fun openTracks(h: Host, kind: String) {
        val title = if (kind == "audio") "选择音轨" else "选择字幕"
        val exo = h.exoCtrl
        if (exo != null) {
            val cur = exo.currentTrackId(kind)
            val entries = exo.listTracks(kind).map { (id, _, label) ->
                DrawerEntry(label, selected = id == cur) {
                    exo.selectTrack(kind, id)
                    drawer.close()
                }
            }
            drawer.pushSubmenu(title, entries.ifEmpty { listOf(DrawerEntry("暂无可用轨道") {}) })
            return
        }
        scope.launch {
            h.refreshMpvTracks()
            val filtered = h.mpvTracks.filter { (it.str("kind") ?: it.str("type")) == kind }
            val entries = buildList {
                if (kind == "sub") {
                    add(DrawerEntry("关闭字幕") {
                        scope.launch {
                            runCatching { appState.call("player.setSub", JsonObject(mapOf("id" to JsonPrimitive("no")))) }
                        }
                        drawer.close()
                    })
                }
                filtered.forEach { tr ->
                    val id = tr.str("id") ?: tr.long("id")?.toString() ?: return@forEach
                    val label = listOfNotNull(tr.str("title"), tr.str("lang"), tr.str("codec"))
                        .filter { it.isNotBlank() }
                        .joinToString(" · ")
                        .ifBlank { "轨道 $id" }
                    add(DrawerEntry(label, selected = tr.bool("selected")) {
                        scope.launch {
                            val cmd = if (kind == "audio") "player.setAudio" else "player.setSub"
                            runCatching { appState.call(cmd, JsonObject(mapOf("id" to JsonPrimitive(id)))) }
                        }
                        drawer.close()
                    })
                }
            }
            drawer.pushSubmenu(title, entries.ifEmpty { listOf(DrawerEntry("暂无可用轨道") {}) })
        }
    }

    private fun openSubStyle(h: Host) {
        fun build(): List<DrawerEntry> = listOf(
            DrawerEntry("放大字号", "${(SubStyle.scale.value * 100).toInt()}%") {
                scope.launch {
                    SubStyle.set(appState, "scale", SubStyle.stepScale(SubStyle.scale.value, true))
                    h.exoCtrl?.applySubtitleStyle()
                    drawer.updateTop("字幕样式", build())
                }
            },
            DrawerEntry("缩小字号", "${(SubStyle.scale.value * 100).toInt()}%") {
                scope.launch {
                    SubStyle.set(appState, "scale", SubStyle.stepScale(SubStyle.scale.value, false))
                    h.exoCtrl?.applySubtitleStyle()
                    drawer.updateTop("字幕样式", build())
                }
            },
            DrawerEntry("上移位置", "${SubStyle.position.value}") {
                scope.launch {
                    SubStyle.set(appState, "position", SubStyle.stepPos(SubStyle.position.value, false))
                    h.exoCtrl?.applySubtitleStyle()
                    drawer.updateTop("字幕样式", build())
                }
            },
            DrawerEntry("下移位置", "${SubStyle.position.value}") {
                scope.launch {
                    SubStyle.set(appState, "position", SubStyle.stepPos(SubStyle.position.value, true))
                    h.exoCtrl?.applySubtitleStyle()
                    drawer.updateTop("字幕样式", build())
                }
            },
        )
        drawer.pushSubmenu("字幕样式", build())
    }

    private fun openDanmaku(h: Host) {
        fun build(): List<DrawerEntry> = listOf(
            DrawerEntry("弹幕开关", if (DanmakuStyle.enabled.value) "开" else "关") {
                scope.launch {
                    DanmakuStyle.toggle(appState, h.currentItemId, !DanmakuStyle.enabled.value, h.currentTitle, h.sourceDanmakuInput)
                    h.onDanmakuToggled()
                    drawer.updateTop("弹幕设置", build())
                }
            },
            DrawerEntry("显示区域", DanmakuStyle.areaLabel(DanmakuStyle.area.value)) {
                scope.launch {
                    DanmakuStyle.set(appState, "area", DanmakuStyle.nextArea(DanmakuStyle.area.value))
                    drawer.updateTop("弹幕设置", build())
                }
            },
            DrawerEntry("弹幕帧率", "${UiPrefs.danmakuFps.value} fps") {
                UiPrefs.setDanmakuFps(context, if (UiPrefs.danmakuFps.value <= 30) 60 else 30)
                drawer.updateTop("弹幕设置", build())
            },
            DrawerEntry("同屏上限", "${UiPrefs.danmakuMaxCount.value} 条") {
                val next = when {
                    UiPrefs.danmakuMaxCount.value < 30 -> 30
                    UiPrefs.danmakuMaxCount.value < 50 -> 50
                    else -> 20
                }
                UiPrefs.setDanmakuMaxCount(context, next)
                drawer.updateTop("弹幕设置", build())
            },
        )
        drawer.pushSubmenu("弹幕设置", build())
    }

    private fun openSpeed(h: Host) {
        drawer.pushSubmenu(
            "播放倍速",
            SPEEDS.map { s ->
                DrawerEntry("${s}x", selected = abs(s - h.speed) < 0.01) {
                    h.onSpeedChanged(s)
                    drawer.close()
                }
            },
        )
    }

    private fun openAspect(h: Host) {
        drawer.pushSubmenu(
            "画面比例",
            VideoFit.entries.map { f ->
                DrawerEntry(f.label, selected = f == h.videoFit) {
                    h.onVideoFitChanged(f)
                    drawer.close()
                }
            },
        )
    }

    private fun openVersions(h: Host) {
        val entries = h.versions.mapNotNull { v ->
            val id = v.str("id") ?: return@mapNotNull null
            val name = v.str("name")?.ifBlank { "版本 $id" } ?: "版本 $id"
            DrawerEntry(name, selected = id == h.mediaSourceId) {
                drawer.close()
                h.onVersionSelected(id)
            }
        }
        drawer.pushSubmenu("视频版本", entries)
    }

    private fun openLines(h: Host) {
        val entries = h.lines.mapIndexed { idx, line ->
            val name = line.str("name")?.ifBlank { "线路 ${idx + 1}" } ?: "线路 ${idx + 1}"
            DrawerEntry(name, selected = idx == h.activeLineIdx) {
                drawer.close()
                h.onLineSelected(idx)
            }
        }
        drawer.pushSubmenu("切换线路", entries)
    }
}
