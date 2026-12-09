package xyz.linplayer.app.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import xyz.linplayer.app.data.Item
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.boolOrNull
import xyz.linplayer.app.data.dbl
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.strList
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.ui.components.Dim3
import xyz.linplayer.app.ui.components.glass
import xyz.linplayer.app.ui.components.OptRow
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.ui.pages.args
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpR as R
import xyz.linplayer.app.ui.theme.Sp

/** 让开底排控件和进度条的高度。改了 OSD 底排的高度就要改它,否则面板压在进度条上。 */
private val OsdClearance = 92.dp

/**
 * 播放器面板。**从侧边推入,只占屏宽 42%**,不做通栏 sheet(UI_MOBILE.md §8.1 收纳手法 4)。
 *
 * ★ 「源」把**版本 + 线路合成一个入口**:有的服务器十几个版本、三十几条线路,
 *   解法不是「给个滚动条」,是分组。
 * ★ 线路是**三态**:未探(转圈)/ 探过不通(显示「—」,**不装成 0 ms**)/ 毫秒数。
 */
@Composable
fun PlayerPanel(
    kind: String,
    itemId: String,
    exo: androidx.media3.exoplayer.ExoPlayer? = null,
    fit: VideoFit = VideoFit.Source,
    /** 这一格是插件标签时的那一行(`plugin.playerSurfaces` 的 panel),官方面板是 null。 */
    pluginPanel: xyz.linplayer.app.ui.plugin.PlayerSurfaceInfo? = null,
    onOpen: (String) -> Unit = {},
    onFit: (VideoFit) -> Unit = {},
    // 搜索弹幕是**居中大弹窗**,不塞进这个 236dp 的小面板里 ——
    // 搜索结果是「源 → 条目 → 集数」三层,一列 236dp 摊不开
    onSearch: () -> Unit = {},
    onClose: () -> Unit,
) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    val c = Lp.colors

    var options by remember { mutableStateOf<List<Triple<String, String?, String>>>(emptyList()) }
    var current by remember { mutableStateOf<String?>(null) }
    // 补帧和画质增强同在一个面板里,各自有「当前档」
    var currentInterp by remember { mutableStateOf<String?>(null) }
    // 核心层在安卓上拿不到窗口系统:补完超过刷新率的档由它按这个数藏掉
    val displayHz = androidx.compose.ui.platform.LocalView.current.display?.refreshRate ?: 0f
    var loading by remember { mutableStateOf(true) }

    LaunchedEffect(kind, itemId) {
        loading = true; options = emptyList()
        when (kind) {
            "audio", "subtitle" -> if (exo != null) {
                /* ☠☠ **Exo 内核不走 `player.tracks`。** 那条命令问的是 mpv,
                   而 Exo 那条路上 mpv 手里根本没有这一片 —— 表现是音轨/字幕面板
                   恒空、点了也没反应,而**一句错都不报**。轨道表要问 ExoPlayer 自己。 */
                options = exoTracks(exo, kind)
                current = exoCurrent(exo, kind)
            } else {
                // ☠ `player.tracks` 返回**裸数组**,轨道类型的字段名是 `kind` 不是 `type`。
                //    两处都错的表现是音轨/字幕面板恒空,而且一句错都不报。
                val t = runCatching { app.call("player.tracks") }.getOrNull()
                val want = if (kind == "audio") "audio" else "sub"
                // 字幕多给一项「关闭字幕」(id 空串 = 核心层设 sid=no),和 Exo 那边同一个理由
                val off = if (want == "sub") listOf(Triple("", null, "关闭字幕")) else emptyList()
                options = off + t.arr().mapNotNull {
                    val o = it.obj() ?: return@mapNotNull null
                    if (o.str("kind") != want) return@mapNotNull null
                    Triple(
                        o.str("id") ?: return@mapNotNull null,
                        o.str("lang"),
                        o.str("title") ?: o.str("lang") ?: "轨道",
                    )
                }
                current = t.arr().firstOrNull { it.obj().str("kind") == want && it.obj().bool("selected") }
                    .obj().str("id") ?: if (want == "sub") "" else null
            }
            "source" -> {
                val m = runCatching { app.call("emby.itemMedia", args("item_id" to itemId)) }
                    .getOrNull()
                options = m.arr().mapNotNull {
                    val o = it.obj() ?: return@mapNotNull null
                    Triple(o.str("id") ?: return@mapNotNull null,
                        if (o.bool("preferred")) "推荐" else null, o.str("name") ?: "版本")
                }
            }
            "episodes" -> {
                val d = runCatching { app.call("emby.itemDetail", args("item_id" to itemId)) }
                    .getOrNull().obj()
                // ★ 季的主键叫 season_id(核心层这次补上的);Emby 的 ParentId 不在详情里
                val season = d.str("season_id")
                if (season != null) {
                    // 播放中**只拉一屏 40 条**
                    options = Item.list(runCatching {
                        app.call("emby.seasonEpisodes", args("parent_id" to season, "limit" to 40))
                    }.getOrNull()).map {
                        Triple(it.id, "${(it.runtimeSecs / 60).toInt()} 分钟",
                            "S${it.seasonNo ?: 1}E${it.episodeNo ?: 1} ${it.name}")
                    }
                    current = itemId
                }
            }
            /* 画面增强。★ **`will_run == false` 的档位不进列表**
               ——【用户定 2026-09-04:「不生效的选项直接删掉,不要展示出来」】。
               核心层每档都带这个判据,上一版安卓侧把它整个丢了,于是 PC 藏起来的
               档位在手机上照样列出来,点了画面一点不变 —— 那正是用户说的
               「完全没看出来效果」。`off` 永远留着:它是「关掉」不是一档效果。 */
            "quality" -> {
                val lv = runCatching { app.call("player.shaderLevels") }.getOrNull().arr()
                options = lv.mapNotNull {
                    val o = it.obj() ?: return@mapNotNull null
                    val id = o.str("id") ?: return@mapNotNull null
                    // ★ 用 boolOrNull:没这个键 = 核心层还没法判断(没在播),那就全都留着
                    if (id != "off" && o.boolOrNull("will_run") == false) return@mapNotNull null
                    Triple(id, o.str("group"), o.str("name") ?: "档位")
                }
                current = lv.firstOrNull { it.obj().bool("selected") }.obj().str("id")
                /* 补帧【用户定 2026-09-17:画质增强 / 补帧 / SDR2HDR 分三类】。
                   同样只列 will_run 不为 false 的档;这台手机用不了时留一行说清原因 ——
                   OpenCL 能不能用因机型而异,整段消失的话用户只会以为是没做。 */
                val st = runCatching {
                    app.call("player.interpLevels", args("display_hz" to displayHz.toDouble()))
                }.getOrNull().obj()
                if (st != null && !st.bool("supported")) {
                    options = options + Triple("interp:na", "补帧", st.str("reason") ?: "这台手机用不了补帧")
                } else if (st != null) {
                    val il = st["levels"].arr()
                    options = options + il.mapNotNull {
                        val o = it.obj() ?: return@mapNotNull null
                        val id = o.str("id") ?: return@mapNotNull null
                        if (id != "off" && o.boolOrNull("will_run") == false) return@mapNotNull null
                        val g = o.str("group")
                        val fps = o.str("fps")  // 在播时的实际帧数,比如 24→48 帧
                        Triple("interp:$id", if (g.isNullOrEmpty()) "补帧" else "补帧 · $g",
                            (o.str("name") ?: "档位") + if (fps.isNullOrEmpty()) "" else " · $fps")
                    }
                    currentInterp = il.firstOrNull { it.obj().bool("selected") }.obj().str("id")?.let { "interp:$it" }
                }
            }
            /* 画面比例。★ 档位表由 [VideoFit] 一处定 —— 面板里再抄一遍的话,
               加一档就得改两处,而漏掉的那处不会报错,只是少一个选项。
               ☠ **只写档位名,不挂说明也不挂「片源未知」**【用户定 2026-09-07:
                 「我只是切换比例而已,这个提示对这个选项没有用处」】。
                 那行字本来是给我自己看的自检 —— 自检该进日志(`lp-exo` 已经在打了),
                 不该摆在用户每次切比例都要读一遍的地方。 */
            "ratio" -> {
                options = VideoFit.entries.map { Triple(it.name, null, it.label) }
                current = fit.name
            }
            /* 「更多」是**跳板**,不是设置项:选一条就换一个面板。
               ☠ 上一版把它当设置项走 `pick`,而 pick 的 when 里根本没有 "more"
                  这一支 —— 落到 `else -> Unit`,表现是「更多里点什么都没反应」。 */
            "more" -> {
                options = listOfNotNull(
                    Triple("ratio", null, "画面比例"),
                    Triple("source", null, "版本与线路"),
                    Triple("audio", null, "音轨"),
                    /* ☠ **Exo 内核下没有「画面增强」这一项。** 它是 mpv 的 glsl-shaders,
                       Exo 那条路上 mpv 手里根本没有这一片 —— 挂上去是空转,
                       而 `player.setShaderLevel` 照样返回成功。
                       一颗「点开永远没效果」的按钮比没有它更糟。 */
                    if (exo == null) Triple("quality", null, "画面增强") else null,
                    // 弹幕两个内核下都有:它画在 View 层,和 mpv 没关系(见 DanmakuLayer)
                    Triple("danmaku", null, "弹幕"),
                    Triple("substyle", null, "字幕样式"),
                )
            }
        }
        loading = false
    }

    // 字幕样式和弹幕不是「一列选项」,是开关加步进器 —— 它们不进上面那套 options 模型
    LaunchedEffect(kind) { if (kind == "substyle" && !SubStyle.loaded.value) SubStyle.load(app) }
    LaunchedEffect(kind) { if (kind == "danmaku") DanmakuStyle.load(app) }

    val title = when {
        pluginPanel != null -> pluginPanel.title.ifBlank { pluginPanel.target }
        else -> when (kind) {
            "source" -> "版本与线路"; "audio" -> "音轨"; "subtitle" -> "字幕"
            "episodes" -> "选集"; "quality" -> "画面增强"; "danmaku" -> "弹幕"
            "ratio" -> "画面比例"; "substyle" -> "字幕样式"; else -> "更多"
        }
    }

    Box(Modifier.fillMaxSize()) {
        /* scrim。★ OSD 在它之上(PlayerPage 的绘制顺序保证),面板开关期间上下栏一动不动。
           ★ **只压到能看出「后面那层不接受点击」的程度**(0.18):这一层的职责是
             接住面板外的点击,不是把画面调暗 —— 用户明说了面板挡画面挡得厉害。 */
        Box(Modifier.fillMaxSize().background(c.scrim.copy(alpha = .18f))
            .pointerInput(Unit) { detectTapClose(onClose) })
        /* ☠☠ **面板要小**【用户定 2026-09-07:「各个按钮的弹窗都太大了」】。
           上一版是**通高、占屏宽 46%** 的一整条侧栏 —— 切一次比例(四个选项)
           要让出半块屏幕、盖住整条进度条。现在它按内容收:贴着右下角,
           宽度固定一列,高度到多少算多少、封顶到半屏。
           ★ 贴**右下角**而不是右中:那儿离拇指最近,也不压住上面的画面主体。
           ★ 玻璃底和全站其它浮层同一块,不再自己调一套渐变。 */
        Column(
            Modifier.align(Alignment.BottomEnd)
                .safeDrawingPadding()
                .padding(end = Sp.x12, bottom = OsdClearance)
                .width(236.dp)
                .heightIn(max = 320.dp)
                .glass(R.md, solid = 1.6f)
                .padding(horizontal = Sp.x12, vertical = Sp.x10),
        ) {
            Dim3(title)
            Spacer(Modifier.height(Sp.x6))
            when {
                pluginPanel != null -> xyz.linplayer.app.ui.plugin.PluginSurface(
                    pluginPanel.pluginId, pluginPanel.target, "panel",
                    modifier = Modifier.fillMaxWidth(),
                    claimInitialFocus = false,
                    focusNs = "${pluginPanel.pluginId}/${pluginPanel.target}.",
                )
                kind == "substyle" -> SubStylePanel(app, scope)
                kind == "danmaku" -> DanmakuPanel(app, scope, itemId, onSearch = {
                    onClose(); onSearch()
                })
                loading -> Dim3("正在取…")
                options.isEmpty() -> Dim3("这里没有可选项", maxLines = 2)
                else -> LazyColumn(Modifier.fillMaxWidth(), list) {
                    // 字幕面板顶上挂一个「字幕样式…」的跳板:调样式和选轨是同一件事的两步,
                    // 让用户退出去再从「更多」进一遍等于把它藏起来
                    if (kind == "subtitle") item("substyle") {
                        OptRow("字幕样式…", { onOpen("substyle") }, selected = false)
                    }
                    items(options, key = { it.first }) { (id, badge, label) ->
                        OptRow(label, {
                            if (kind == "more" || id == "substyle") onOpen(id)
                            else if (id == "interp:na") app.toast(label, ToastKind.Error)
                            else if (kind == "ratio") { onFit(VideoFit.of(id)); onClose() }
                            else {
                                scope.launch { pick(app, kind, id, itemId, exo, displayHz) }
                                onClose()
                            }
                        }, selected = id == current || id == currentInterp, badge = badge)
                    }
                }
            }
        }
    }

    // 打开面板要**滚动到当前项**
    LaunchedEffect(options, current) {
        val i = options.indexOfFirst { it.first == current }
        if (i >= 0) list.scrollToItem(i)
    }
}

/**
 * 字幕样式面板:大小 / 位置 / 描边 / 粗体 / 随窗口缩放。
 *
 * ☠ **用步进器不用滑块。** 滑块拖一次会往核心层灌上百次落库(每一次都写配置文件);
 *   而这几项的实际分辨率就是一档一档的 —— 谁也不会去追求 1.37 倍的字号。
 * ★ 面板底下那行说明**必须留着**:描边和粗体对 ASS 特效字幕不生效,
 *   不写的话用户会以为那两项坏了(见 [SubStyle] 类注释)。
 */
@Composable
private fun SubStylePanel(
    app: xyz.linplayer.app.data.AppState,
    scope: kotlinx.coroutines.CoroutineScope,
) {
    LazyColumn(Modifier.fillMaxWidth()) {
        item("scale") {
            StepRow("字幕大小", "%.2f×".format(SubStyle.scale.doubleValue)) { up ->
                scope.launch {
                    SubStyle.set(app, "scale", SubStyle.stepScale(SubStyle.scale.doubleValue, up))
                }
            }
        }
        // 步长 5:1 个单位是画面高度的 1%,一格一格挪要按几十下
        item("pos") {
            StepRow("字幕位置", SubStyle.position.intValue.toString()) { up ->
                scope.launch {
                    SubStyle.set(app, "position", SubStyle.stepPos(SubStyle.position.intValue, up))
                }
            }
        }
        item("border") {
            StepRow("字幕描边", "%.1f".format(SubStyle.border.doubleValue)) { up ->
                scope.launch {
                    SubStyle.set(app, "border_size", SubStyle.stepBorder(SubStyle.border.doubleValue, up))
                }
            }
        }
        item("bold") {
            OptRow("粗体", { scope.launch { SubStyle.set(app, "bold", !SubStyle.bold.value) } },
                selected = SubStyle.bold.value)
        }
        item("bywin") {
            OptRow("字号跟窗口缩放",
                { scope.launch { SubStyle.set(app, "scale_by_window", !SubStyle.scaleByWindow.value) } },
                selected = SubStyle.scaleByWindow.value)
        }
        item("note") {
            Dim3("100 = 画面下沿。描边和粗体对 ASS 特效字幕不生效 —— 那种字幕自带样式。",
                maxLines = 4)
        }
    }
}

/**
 * 弹幕面板:开关 / 搜索 / 九项显示设置。
 *
 * <p>以前这一格只有「打开 / 关闭」两行,而核心层十六条 `danmaku.*` 里
 * 十一条零调用 —— 搜索、选集、换源、屏蔽词在两端都没有入口。</p>
 *
 * ★ 用步进器不用滑块:滑块拖一次会往核心层灌上百次重排,而重排要遍历几千条弹幕。
 */
@Composable
private fun DanmakuPanel(
    app: xyz.linplayer.app.data.AppState,
    scope: kotlinx.coroutines.CoroutineScope,
    itemId: String,
    onSearch: () -> Unit,
) {
    LazyColumn(Modifier.fillMaxWidth()) {
        item("on") {
            OptRow("显示弹幕", {
                scope.launch { toggleDanmaku(app, itemId, !DanmakuStyle.enabled.value) }
            }, selected = DanmakuStyle.enabled.value)
        }
        item("search") { OptRow("搜索弹幕…", onSearch, selected = false) }
        item("again") {
            OptRow("重新匹配这一集", {
                scope.launch { loadDanmakuFor(app, itemId, loud = true) }
            }, selected = false)
        }
        // 范围是**三档枚举**不是连续值,所以是「点一下换下一档」而不是步进器
        item("area") {
            OptRow("滚动范围:" + DanmakuStyle.areaLabel(DanmakuStyle.area.doubleValue), {
                scope.launch {
                    DanmakuStyle.set(app, "area", DanmakuStyle.nextArea(DanmakuStyle.area.doubleValue))
                }
            }, selected = false)
        }
        item("scale") {
            StepRow("弹幕缩放", "%.1f×".format(DanmakuStyle.scale.doubleValue)) { up ->
                scope.launch { DanmakuStyle.set(app, "scale", DanmakuStyle.step(DanmakuStyle.scale.doubleValue, up, 0.1, 0.1, 3.0)) }
            }
        }
        item("opacity") {
            StepRow("透明度", "%.0f%%".format(DanmakuStyle.opacity.doubleValue * 100)) { up ->
                scope.launch { DanmakuStyle.set(app, "opacity", DanmakuStyle.step(DanmakuStyle.opacity.doubleValue, up, 0.1, 0.1, 1.0)) }
            }
        }
        item("speed") {
            StepRow("滚动速度", "%.1f×".format(DanmakuStyle.speed.doubleValue)) { up ->
                scope.launch { DanmakuStyle.set(app, "speed", DanmakuStyle.step(DanmakuStyle.speed.doubleValue, up, 0.1, 0.1, 3.0)) }
            }
        }
        item("top") {
            StepRow("置顶行数", DanmakuStyle.topLines.intValue.toString()) { up ->
                scope.launch {
                    DanmakuStyle.set(app, "top_lines",
                        (DanmakuStyle.topLines.intValue + if (up) 1 else -1).coerceIn(0, 20))
                }
            }
        }
        item("bottom") {
            StepRow("置底行数", DanmakuStyle.bottomLines.intValue.toString()) { up ->
                scope.launch {
                    DanmakuStyle.set(app, "bottom_lines",
                        (DanmakuStyle.bottomLines.intValue + if (up) 1 else -1).coerceIn(0, 20))
                }
            }
        }
        item("merge") {
            OptRow("合并重复弹幕",
                { scope.launch { DanmakuStyle.set(app, "merge", !DanmakuStyle.merge.value) } },
                selected = DanmakuStyle.merge.value)
        }
        item("bold") {
            OptRow("粗体弹幕",
                { scope.launch { DanmakuStyle.set(app, "bold", !DanmakuStyle.bold.value) } },
                selected = DanmakuStyle.bold.value)
        }
        item("heat") {
            OptRow("进度条热力图",
                { scope.launch { DanmakuStyle.set(app, "heatmap", !DanmakuStyle.heatmap.value) } },
                selected = DanmakuStyle.heatmap.value)
        }
        item("note") {
            Dim3("行数设成 0 就是这一类不显示。屏蔽词在设置里加。", maxLines = 3)
        }
    }
}



/**
 * 一行步进器:标签 + 读数 + 两个键。
 *
 * ★ 两个键的命中区拉到 36dp:面板本身只有 236dp 宽,按 12sp 的字面大小去点
 *   在播放页(手指、还常常在动)上是点不中的。
 */
@Composable
private fun StepRow(label: String, readout: String, onStep: (Boolean) -> Unit) {
    androidx.compose.foundation.layout.Row(
        Modifier.fillMaxWidth().padding(vertical = Sp.x2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Dim3(label, Modifier.weight(1f))
        StepKey("−") { onStep(false) }
        androidx.compose.material3.Text(
            readout, Modifier.width(56.dp),
            color = Lp.colors.fg, fontSize = 13.sp,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
        StepKey("+") { onStep(true) }
    }
}

@Composable
private fun StepKey(glyph: String, onClick: () -> Unit) = Box(
    // pressable 是全站统一的那个(带按压反馈),不自己再搭一套
    Modifier.width(36.dp).height(36.dp).pressable(onClick, null),
    contentAlignment = Alignment.Center,
) {
    androidx.compose.material3.Text(glyph, color = Lp.colors.fg, fontSize = 16.sp)
}

private suspend fun pick(
    app: xyz.linplayer.app.data.AppState, kind: String, id: String, itemId: String,
    exo: androidx.media3.exoplayer.ExoPlayer? = null,
    displayHz: Float = 0f,
) {
    if (exo != null && (kind == "audio" || kind == "subtitle")) {
        runCatching { exoPick(exo, kind, id) }.onFailure { app.report(it) }
        return
    }
    runCatching {
        when (kind) {
            "audio" -> app.call("player.setTrack", args("kind" to "audio", "id" to id))
            "subtitle" -> app.call("player.setTrack", args("kind" to "sub", "id" to id))
            "source" -> app.call("player.play", args("item_id" to itemId, "media_source_id" to id))
            "episodes" -> app.call("player.play", args("item_id" to id))
            /* ★ 超分**必须看返回体**:`setShaderLevel` 在着色器跑不起来时会
               自己退回关闭并带上 `reverted` —— 不看就是「界面说已启用、实际是关的」,
               本仓最贵的那类 bug。核心层把原因写在 note 里,原样转给用户。 */
            // 补帧。挂上只说明滤镜收下了;跑不动由 player.interpReverted 事件回来说(PlayerPage 订阅)
            "quality" -> if (id.startsWith("interp:")) {
                val level = id.removePrefix("interp:")
                val r = app.call("player.setInterpLevel",
                    args("level" to level, "display_hz" to displayHz.toDouble())).obj()
                if (r.bool("reverted")) app.toast(r.str("note") ?: "补帧开不了", ToastKind.Error)
                else if (level != "off") app.toast("补帧已开启,光流起来要一两秒")
            } else {
                val r = app.call("player.setShaderLevel", args("level" to id)).obj()
                if (r.bool("reverted")) {
                    app.toast(r.str("note") ?: "这档在你这台机器上跑不起来", ToastKind.Error)
                }
            }
            else -> Unit
        }
    }.onFailure { app.report(it) }
}

/**
 * 匹配本片弹幕并灌进播放器。
 *
 * ★ 匹配不上**不弹错**:九成片子本来就没有弹幕,弹一次错等于骂用户一次。
 *   `danmaku.autoLoad` 分不够时返回 null,那是正常结果不是失败。
 */
/**
 * 起播时的弹幕。**换一集必须先清**:核心层存的是上一集的语料,
 * 这一集匹配不上时它会原样留着 —— 表现是新一集播着上一集的弹幕。
 */
private suspend fun androidx.compose.ui.input.pointer.PointerInputScope.detectTapClose(onClose: () -> Unit) {
    detectTapGestures { onClose() }
}
