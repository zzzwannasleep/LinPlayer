package xyz.linplayer.app.ui.pages

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.toRoute
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.data.Account
import xyz.linplayer.app.data.AppState
import xyz.linplayer.app.data.Block
import xyz.linplayer.app.data.Item
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.UiPrefs
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.block
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.dbl
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.namedList
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.data.strList
import xyz.linplayer.app.ui.Route
import xyz.linplayer.app.ui.components.ErrorState
import xyz.linplayer.app.ui.components.LpImmersive
import xyz.linplayer.app.ui.components.LpPill
import xyz.linplayer.app.ui.components.LpRow
import xyz.linplayer.app.ui.components.LpSheet
import xyz.linplayer.app.ui.components.SectionTitle
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.ui.plugin.AnchorScope
import xyz.linplayer.app.ui.plugin.Anchored
import xyz.linplayer.app.ui.plugin.LocalAnchors
import xyz.linplayer.app.ui.plugin.PluginAnchors
import xyz.linplayer.app.ui.plugin.detailProps
import xyz.linplayer.app.ui.plugin.rememberAnchorScope
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpDuration
import xyz.linplayer.app.ui.theme.LpEasing
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.Sp
import xyz.linplayer.app.ui.theme.lpTween

/** 一位演职人员。 */
internal data class Person(
    val id: String,
    val name: String,
    val role: String? = null,
    val imageUrl: String? = null,
)

/** 已创建的同看房间信息（用于弹窗展示与一键跳转）。 */
internal data class CreatedWatchParty(
    val invite: String,
    val itemId: String,
    val title: String,
)


/**
 * 这一版画面的宽高比。拿不到就 0。
 *
 * 用处是**在进播放页之前**就把横竖屏定下来(见 `Route.Player.ar`)。
 * 0 不是「方形」,是「不知道」—— strm / 网盘源常常没有这份数据,那时不许瞎猜一个方向,
 * 交给播放页自己去问。
 */
internal fun arOf(v: Version?): Float {
    val s = v?.of("Video")?.firstOrNull() ?: return 0f
    val w = s.width ?: return 0f
    val h = s.height ?: return 0f
    return if (w > 0 && h > 0) w.toFloat() / h else 0f
}

/* ───────────────────────────── 页面 ───────────────────────────── */

/**
 * 详情页（纯移动竖屏 Monochrome Gallery：剧集 / 电影 / 合集 + 单集详情）。
 *
 * - 剧 / 影：满屏顶部竖版封面（~58% 屏高）底部溶解融入纯黑/纯白画布，无左侧叠放小海报，居中 Logo + 条目名（或 Display 主标题）+ 单行 Meta + 通栏胶囊主播放键 + 4 枚单色动作。
 * - 单集：满宽 16:9 剧照 + 居中毛玻璃播放键 + 标题/Meta/进度条 + 通栏主播放键 + 横滑配置药丸（版本/音频/字幕/线路，均打开 LpSheet）+ 底部复用的横滑分集卡带（自动滚到当前集，无上下集按钮）。
 */
@Composable
fun DetailPage(nav: NavController, entry: NavBackStackEntry) {
    var switching by remember { mutableStateOf(false) }
    val route = entry.toRoute<Route.Detail>()
    var currentItemId by rememberSaveable(route.itemId) { mutableStateOf(route.itemId) }
    val app = LocalApp.current
    val session by app.session.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current
    val c = Lp.colors
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    if (switching) EmbySwitchSource(nav, currentItemId) { switching = false }

    var detail by remember { mutableStateOf<Block<JsonObject>>(Block.Loading) }
    var versions by remember { mutableStateOf<List<Version>>(emptyList()) }
    /** ☠ 「未选」是 `null` 不是 `0` —— 传了 id 核心层就走「手动指定」分支,版本正则整个被跳过。 */
    var pickedVersion by remember { mutableStateOf<String?>(null) }
    var seasons by remember { mutableStateOf<List<Item>>(emptyList()) }
    var curSeason by remember { mutableStateOf<Item?>(null) }
    var episodes by remember { mutableStateOf<List<Item>>(emptyList()) }
    var similar by remember { mutableStateOf<List<Item>>(emptyList()) }
    var people by remember { mutableStateOf<List<Person>>(emptyList()) }
    var favorite by remember { mutableStateOf(false) }
    var played by remember { mutableStateOf(false) }
    var audioLang by remember { mutableStateOf<String?>(null) }
    var subLang by remember { mutableStateOf<String?>(null) }
    var showRematch by remember { mutableStateOf(false) }
    var sheet by remember { mutableStateOf<String?>(null) }
    var creatingParty by remember { mutableStateOf(false) }
    var createdParty by remember { mutableStateOf<CreatedWatchParty?>(null) }
    var expandedSelector by remember(currentItemId) { mutableStateOf<String?>(null) }
    var serverId by remember { mutableStateOf<String?>(null) }
    var serverName by remember { mutableStateOf<String?>(null) }
    var lineOptions by remember { mutableStateOf<List<Pair<Int, String>>>(emptyList()) }
    var activeLineIdx by remember { mutableIntStateOf(0) }
    var lineLabel by remember { mutableStateOf<String?>(null) }

    // 详情与 itemMedia 并行;相似推荐并发;分集在拿到 series_id 后并发拉取
    LaunchedEffect(currentItemId) {
        pickedVersion = null
        expandedSelector = null
        launch {
            val d = app.block("emby.itemDetail", args("item_id" to currentItemId))
            detail = when (d) {
                is Block.Ok -> Block.Ok(d.value.obj() ?: JsonObject(emptyMap()))
                is Block.Fail -> d
                else -> Block.Loading
            }
            val o = d.valueOrNull.obj()
            favorite = o.bool("is_favorite")
            played = o.bool("played")
            people = o?.get("people").arr().mapNotNull {
                val p = it.obj() ?: return@mapNotNull null
                Person(
                    id = p.str("id") ?: return@mapNotNull null,
                    name = p.str("name") ?: "",
                    role = p.str("role")?.takeIf { r -> r.isNotBlank() },
                    imageUrl = p.str("image_url")?.takeIf { r -> r.isNotBlank() }
                        ?: p.str("photo_url")?.takeIf { r -> r.isNotBlank() },
                )
            }

            val seriesId = o.str("series_id") ?: currentItemId.takeIf { route.type == "Series" }
            // ★ 这两个值都从**详情**里取,在发下一条命令之前就读完(见 check-android-fields.py)
            val wantSeason = o.str("season_id") ?: currentItemId
            if (seriesId != null &&
                (route.type == "Series" || route.type == "Season" || route.type == "Episode")
            ) {
                launch {
                    val loadedSeasons = if (seasons.isEmpty()) {
                        Item.list(
                            app.block("emby.seriesSeasons", args("series_id" to seriesId)).valueOrNull,
                        ).also { seasons = it }
                    } else {
                        seasons
                    }
                    val s = loadedSeasons.firstOrNull { it.id == wantSeason } ?: loadedSeasons.firstOrNull()
                    if (s != null && (curSeason?.id != s.id || episodes.isEmpty())) {
                        curSeason = s
                        episodes = Item.list(
                            app.block("emby.seasonEpisodes", args("parent_id" to s.id)).valueOrNull,
                        )
                    }
                }
            }
        }
        launch {
            versions = Version.list(
                app.block("emby.itemMedia", args("item_id" to currentItemId)).valueOrNull,
            )
        }
        launch {
            similar = Item.list(
                app.block("emby.similarItems", args("item_id" to currentItemId)).valueOrNull,
            )
        }
        launch {
            val p = runCatching { app.call("prefs.getPrefs") }.getOrNull().obj()
            audioLang = p.str("audio_lang")
            subLang = p.str("sub_lang")
        }
        launch {
            val raw = app.block("account.listAccounts").valueOrNull
            val active = Account.list(raw).firstOrNull { it.isActive }
            serverId = active?.id
            serverName = active?.name
            val accObj = raw.arr().firstOrNull { it.obj().str("server") == active?.id }.obj()
            val idx = accObj.long("active_line")?.toInt() ?: 0
            val lines = accObj?.get("lines").arr()
            activeLineIdx = idx
            lineOptions = lines.mapIndexed { i, e ->
                val name = e.obj()?.str("name")?.takeIf { it.isNotBlank() } ?: "线路 ${i + 1}"
                i to name
            }
            val lineName = lineOptions.getOrNull(idx)?.second
                ?: if (lines.isEmpty()) "主线路" else "线路 ${idx + 1}"
            lineLabel = active?.name?.let { "$it · $lineName" } ?: lineName
        }
        launch { runCatching { app.call("prefs.preloadItem", args("item_id" to currentItemId)) } }
    }

    DisposableEffect(currentItemId) {
        onDispose { app.bg.launch { runCatching { app.call("prefs.preloadCancel") } } }
    }

    val d = detail.valueOrNull
    val title = d.str("name") ?: ""
    val isEpisode = route.type == "Episode"
    val isSeries = route.type == "Series" || route.type == "Season"
    val isBoxSet = route.type == "BoxSet"

    var boxMovies by remember(currentItemId) { mutableStateOf<List<Item>>(emptyList()) }
    var boxSeries by remember(currentItemId) { mutableStateOf<List<Item>>(emptyList()) }
    var boxOthers by remember(currentItemId) { mutableStateOf<List<Item>>(emptyList()) }
    var boxLoading by remember(currentItemId) { mutableStateOf(isBoxSet) }
    LaunchedEffect(currentItemId, isBoxSet) {
        if (!isBoxSet) return@LaunchedEffect
        val r = app.block("emby.collectionItems", args("item_id" to currentItemId)).valueOrNull.obj()
        boxMovies = Item.list(r?.get("movies"))
        boxSeries = Item.list(r?.get("series"))
        boxOthers = Item.list(r?.get("others"))
        boxLoading = false
    }

    // 展示可回落到第一条，发命令仍只认 pickedVersion / preferred
    val ver = versions.firstOrNull { it.id == pickedVersion }
        ?: defaultVersion(versions) ?: versions.firstOrNull()

    val toPlayer: (String, String?) -> Unit = { target, engine ->
        nav.navigate(
            Route.Player(
                itemId = target,
                title = title,
                versionId = pickedVersion ?: ver?.takeIf { it.preferred }?.id,
                engine = engine,
                ar = if (target == currentItemId) arOf(ver) else 0f,
            ),
        )
    }

    val onToggleFavorite: () -> Unit = {
        scope.launch {
            val want = !favorite
            favorite = want
            runCatching {
                app.call("emby.setFavorite", args("item_id" to currentItemId, "fav" to want))
            }.onFailure {
                favorite = !want
                app.report(it)
            }
        }
    }

    val onTogglePlayed: () -> Unit = {
        scope.launch {
            val want = !played
            played = want
            runCatching {
                app.call("emby.setPlayed", args("item_id" to currentItemId, "played" to want))
            }.onFailure {
                played = !want
                app.report(it)
            }
        }
    }

    val onDownload: () -> Unit = {
        scope.launch {
            runCatching {
                app.call("download.enqueue", args("item_id" to currentItemId))
            }.onSuccess {
                app.toast("已加入下载队列", ToastKind.Ok)
            }.onFailure { app.report(it) }
        }
    }

    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    val heroHeight = (screenHeightDp * 0.58f).dp.coerceIn(380.dp, 540.dp)
    val density = LocalDensity.current
    val collapseThresholdPx = with(density) {
        (if (isEpisode) 140.dp else (heroHeight - 96.dp)).toPx()
    }
    val scrolledPastHero by remember(list, collapseThresholdPx) {
        derivedStateOf {
            list.firstVisibleItemIndex > 0 ||
                list.firstVisibleItemScrollOffset > collapseThresholdPx
        }
    }

    val titleAlpha by animateFloatAsState(
        targetValue = if (scrolledPastHero) 1f else 0f,
        animationSpec = lpTween(LpDuration.fast, LpEasing.standard),
        label = "detailTopTitle",
    )

    LpImmersive(
        scrolled = scrolledPastHero,
        bar = {
            DetailGlassIconButton(
                icon = LpIcons.back,
                desc = "返回",
                onClick = { nav.popBackStack() },
            )
            Text(
                text = title,
                color = c.fg,
                style = Lp.type.section,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = Sp.x6)
                    .graphicsLayer { alpha = titleAlpha },
            )
            DetailGlassIconButton(
                icon = LpIcons.more,
                desc = "更多",
                onClick = { sheet = "more" },
            )
        },
    ) { pad ->
        val bottomInset = pad.calculateBottomPadding() + Sp.x8
        val f = detail
        if (f is Block.Fail && !f.isSilent) {
            Box(Modifier.fillMaxSize()) {
                ErrorState(f.message, null, Modifier.align(Alignment.Center))
            }
        } else {
            val anchors = rememberAnchorScope(PluginAnchors.Detail, detailProps(d))
            CompositionLocalProvider(
                LocalAnchors provides if (d == null) AnchorScope() else anchors,
            ) {
                val jumps = remember(d) {
                    d.strList("genres").take(4).map { Triple("genre", it, it) } +
                        d.strList("tags").take(6).map { Triple("tag", it, it) } +
                        d.namedList("studios").take(3).map { Triple("studio", it.second, it.first) }
                }
                val plainTags = remember(d) {
                    listOfNotNull(d.str("official_rating"), d.str("status"))
                }
                val videoBadges = remember(ver) { videoQualityBadges(ver) }

                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    state = list,
                    userScrollEnabled = expandedSelector == null,
                    contentPadding = PaddingValues(bottom = bottomInset),
                ) {
                    item("hero") {
                        Anchored(PluginAnchors.DETAIL_HEADER) {
                            if (isEpisode) {
                                EpisodeHero(
                                    app = app,
                                    itemId = currentItemId,
                                    d = d,
                                    list = list,
                                    videoBadges = videoBadges,
                                    onSeries = {
                                        d.str("series_id")?.let { sid ->
                                            nav.navigate(Route.Detail(sid, "Series"))
                                        }
                                    },
                                    onPlay = { toPlayer(currentItemId, null) },
                                    onLongPlay = { toPlayer(currentItemId, UiPrefs.otherEngine()) },
                                )
                            } else {
                                SeriesHero(
                                    app = app,
                                    itemId = currentItemId,
                                    d = d,
                                    heroHeight = heroHeight,
                                    list = list,
                                )
                            }
                        }
                    }

                    item("anchor-title") {
                        Anchored(PluginAnchors.DETAIL_TITLE, Modifier.padding(horizontal = Sp.x16)) {}
                    }

                    // 剧 / 影 单行居中 Meta（单集 Meta 已紧贴在单集标题下方）
                    item("meta") {
                        Anchored(PluginAnchors.DETAIL_RATINGS, Modifier.padding(horizontal = Sp.x16)) {
                            if (!isEpisode) {
                                SeriesMetaLine(
                                    d = d,
                                    isSeries = isSeries,
                                    videoBadges = videoBadges,
                                )
                            }
                        }
                    }

                    // 统一半透明标签区：从简介正文移出，直接置于标题/元信息区下方
                    if (jumps.isNotEmpty() || plainTags.isNotEmpty()) {
                        item("tags") {
                            DetailTagRow(
                                jumps = jumps,
                                plain = plainTags,
                                centered = !isEpisode,
                                onFacet = { kind, value, label ->
                                    nav.navigate(Route.Facet(kind, value, label))
                                },
                            )
                        }
                    }

                    // 主播放按钮 + 轻量动作（收藏 / 已看 / 下载 / [同看] / 换源）
                    item("actions") {
                        Anchored(PluginAnchors.DETAIL_ACTIONS) {
                            if (isBoxSet) return@Anchored
                            val resume = d.dbl("resume_secs") ?: 0.0
                            val runtime = d.dbl("runtime_secs") ?: 0.0
                            val uhdTargetId = if (isSeries) {
                                d.str("resume_item_id")?.takeIf { it.isNotBlank() }
                                    ?: d.str("next_up_item_id")?.takeIf { it.isNotBlank() }
                            } else {
                                null
                            }
                            val uhdNextLabel = if (isSeries) {
                                d.str("next_up_label")?.takeIf { it.isNotBlank() }
                            } else {
                                null
                            }
                            val nextEp = episodes.firstOrNull { !it.played } ?: episodes.firstOrNull()
                            val targetEp = uhdTargetId?.let { tid -> episodes.firstOrNull { it.id == tid } } ?: nextEp
                            val playTarget = if (isSeries) (uhdTargetId ?: nextEp?.id ?: currentItemId) else currentItemId
                            val playText = when {
                                resume > 0 && runtime > resume ->
                                    "继续观看 · 还剩 ${fmtDur(runtime - resume)}"
                                isSeries && uhdNextLabel != null ->
                                    uhdNextLabel
                                isSeries && targetEp != null && targetEp.resumeSecs > 0 ->
                                    "继续播放 · S${targetEp.seasonNo ?: 1}E${targetEp.episodeNo ?: 1}"
                                isSeries && targetEp != null ->
                                    "播放 S${targetEp.seasonNo ?: 1}E${targetEp.episodeNo ?: 1}"
                                else -> "播放"
                            }
                            val playProgress = when {
                                runtime > 0 && resume > 0 -> (resume / runtime).toFloat().coerceIn(0f, 1f)
                                isSeries && targetEp != null && targetEp.progress > 0f -> targetEp.progress
                                else -> 0f
                            }
                            val onCreateWatchParty: () -> Unit = {
                                if (!creatingParty) {
                                    creatingParty = true
                                    val wpItemId = if (isSeries) playTarget else currentItemId
                                    val wpTitle = title.ifBlank { "同看影片" }
                                    scope.launch {
                                        try {
                                            val res = app.call(
                                                "uhd.watchPartyCreate",
                                                args("item_id" to wpItemId),
                                            )
                                            val invite = res.obj().str("invite").orEmpty()
                                            app.refreshWatchParty()
                                            createdParty = CreatedWatchParty(
                                                invite = invite,
                                                itemId = wpItemId,
                                                title = wpTitle,
                                            )
                                            sheet = "watchPartyCreated"
                                        } catch (e: Throwable) {
                                            app.report(e)
                                        } finally {
                                            creatingParty = false
                                        }
                                    }
                                }
                            }
                            Column(Modifier.fillMaxWidth().padding(top = Sp.x16)) {
                                DetailPlayButton(
                                    text = playText,
                                    progress = playProgress,
                                    onClick = { toPlayer(playTarget, null) },
                                    onLongClick = { toPlayer(playTarget, UiPrefs.otherEngine()) },
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = Sp.x16),
                                )
                                DetailActionRow(
                                    favorite = favorite,
                                    played = played,
                                    showWatchParty = session?.isUhd == true,
                                    creatingParty = creatingParty,
                                    onFavorite = onToggleFavorite,
                                    onPlayed = onTogglePlayed,
                                    onDownload = onDownload,
                                    onWatchParty = onCreateWatchParty,
                                    onSwitchSource = { switching = true },
                                )
                            }
                        }
                    }

                    // 单集 & 电影：纵向独立列表行选择器（版本 / 音频 / 字幕 / 线路），点击在行正下方平滑展开选项列表
                    if (!isSeries && !isBoxSet) {
                        item("config-selectors") {
                            ConfigSelectorList(
                                app = app,
                                scope = scope,
                                versions = versions,
                                pickedVersion = pickedVersion,
                                onPickVersion = { pickedVersion = it },
                                ver = ver,
                                audioLang = audioLang,
                                onPickAudio = { l ->
                                    audioLang = l
                                    scope.launch { savePrefs(app, l, subLang) }
                                },
                                subLang = subLang,
                                onPickSub = { lang ->
                                    subLang = lang
                                    scope.launch { savePrefs(app, audioLang, lang) }
                                },
                                lineLabel = lineLabel,
                                lineOptions = lineOptions,
                                activeLineIdx = activeLineIdx,
                                serverId = serverId,
                                serverName = serverName,
                                onLineChanged = { idx, name ->
                                    activeLineIdx = idx
                                    lineLabel = serverName?.let { "$it · $name" } ?: name
                                },
                                onManageLines = {
                                    serverId?.let { sid ->
                                        nav.navigate(Route.Lines(sid, title))
                                    }
                                },
                                expandedKey = expandedSelector,
                                onToggleExpand = { key ->
                                    expandedSelector = if (expandedSelector == key) null else key
                                },
                            )
                        }
                    }

                    // 可折叠 2 行简介（仅展示剧情文本与展开/收起）
                    item("overview") {
                        Anchored(PluginAnchors.DETAIL_OVERVIEW) {
                            val ov = d.str("overview")?.takeIf { it.isNotBlank() }
                            if (ov != null) {
                                ExpandableOverview(text = ov)
                            }
                        }
                    }

                    // 季选择器（仅 1 季时自动隐藏；多季显示紧凑 LpPill 行）
                    item("seasons") {
                        Anchored(PluginAnchors.DETAIL_SEASONS) {
                            if (seasons.size <= 1) return@Anchored
                            LazyRow(
                                modifier = Modifier.fillMaxWidth().padding(top = Sp.x16),
                                contentPadding = PaddingValues(horizontal = Sp.x16),
                                horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                            ) {
                                items(seasons, key = { it.id }) { s2 ->
                                    LpPill(
                                        text = s2.name,
                                        selected = s2.id == curSeason?.id,
                                        onClick = {
                                            if (s2.id == curSeason?.id) return@LpPill
                                            curSeason = s2
                                            episodes = emptyList()
                                            scope.launch {
                                                episodes = Item.list(
                                                    app.block(
                                                        "emby.seasonEpisodes",
                                                        args("parent_id" to s2.id),
                                                    ).valueOrNull,
                                                )
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }

                    // 分集横滑卡带（剧集页与单集页共用同一套：单集页自动滚动并高亮当前集，无底部上下集按钮）
                    item("episodes") {
                        Anchored(PluginAnchors.DETAIL_EPISODES) {
                            if (episodes.isEmpty()) return@Anchored
                            val epTitle = if (seasons.size > 1 && curSeason != null) {
                                "${curSeason!!.name} · 选集"
                            } else {
                                "选集"
                            }
                            SectionTitle(
                                text = epTitle,
                                trailing = {
                                    Row(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(LpRadius.pill))
                                            .pressable({ sheet = "allEpisodes" })
                                            .padding(horizontal = Sp.x8, vertical = Sp.x6),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = "全部 ${episodes.size} 集",
                                            color = c.fg2,
                                            style = Lp.type.metaNum,
                                        )
                                        Icon(
                                            LpIcons.chevR,
                                            contentDescription = null,
                                            modifier = Modifier.size(15.dp),
                                            tint = c.fg3,
                                        )
                                    }
                                },
                            )
                            EpisodeCarousel(
                                app = app,
                                episodes = episodes,
                                currentId = currentItemId,
                                autoScrollToCurrent = isEpisode,
                                onOpen = { ep ->
                                    if (ep.id != currentItemId) {
                                        if (isEpisode) {
                                            currentItemId = ep.id
                                        } else {
                                            nav.navigate(Route.Detail(ep.id, "Episode"))
                                        }
                                    }
                                },
                            )
                        }
                    }

                    // 合集内容（影片 / 剧集 / 其它分组）
                    if (isBoxSet) {
                        if (boxLoading) {
                            item("boxbusy") { SectionTitle("正在取合集内容…") }
                        } else if (boxMovies.isEmpty() && boxSeries.isEmpty() && boxOthers.isEmpty()) {
                            item("boxempty") { SectionTitle("这个合集里没有内容") }
                        }
                        listOf("影片" to boxMovies, "剧集" to boxSeries, "其它" to boxOthers)
                            .forEach { (label, list2) ->
                                if (list2.isEmpty()) return@forEach
                                item("box-$label") {
                                    LpRow(
                                        title = "$label · ${list2.size}",
                                        items = list2,
                                        imageUrl = { app.itemImageUrl(it, "Primary", 330) },
                                        onOpen = { it2 ->
                                            nav.navigate(
                                                Route.Detail(it2.id, it2.type.ifEmpty { "Movie" }),
                                            )
                                        },
                                    )
                                }
                            }
                    }

                    // 演职人员
                    item("people") {
                        Anchored(PluginAnchors.DETAIL_CAST) {
                            if (people.isNotEmpty()) {
                                CastRow(
                                    app = app,
                                    people = people,
                                    onPersonClick = { person ->
                                        if (person.name.isNotBlank()) {
                                            nav.navigate(Route.Search(q = person.name))
                                        }
                                    },
                                )
                            }
                        }
                    }

                    // 媒体信息（仅电影与单集）
                    if (!isSeries && !isBoxSet && ver != null) {
                        item("media") {
                            SectionTitle("媒体信息")
                            MediaCards(ver)
                        }
                    }

                    // 相似推荐
                    item("similar") {
                        Anchored(PluginAnchors.DETAIL_SIMILAR) {
                            if (similar.isEmpty()) return@Anchored
                            LpRow(
                                title = "相似推荐",
                                items = similar,
                                imageUrl = { app.itemImageUrl(it, "Primary", 330) },
                                onOpen = { nav.navigate(Route.Detail(it.id, it.type)) },
                                menu = { cardActions(app, scope, it) },
                            )
                        }
                    }

                    item("tail") {
                        Anchored(PluginAnchors.DETAIL_FOOTER, Modifier.padding(horizontal = Sp.x16)) {
                            Spacer(Modifier.height(Sp.x26))
                        }
                    }
                }
            }
        }
    }

    DetailBottomSheets(
        nav = nav,
        app = app,
        scope = scope,
        sheet = sheet,
        onDismissSheet = { sheet = null },
        curSeasonName = curSeason?.name,
        episodes = episodes,
        currentItemId = currentItemId,
        isEpisode = isEpisode,
        onSelectItemId = { currentItemId = it },
        createdParty = createdParty,
        onCopyInvite = { invite ->
            clipboard.setText(AnnotatedString(invite))
            app.toast("已复制邀请码：$invite", ToastKind.Ok)
        },
        title = title,
        sourceKind = session?.sourceKind,
        sessServer = session?.server.orEmpty(),
        routeType = route.type,
        showRematch = showRematch,
        onShowRematch = { showRematch = it },
    )
}

private suspend fun savePrefs(app: AppState, audio: String?, sub: String?) {
    runCatching {
        app.call(
            "prefs.setPrefs",
            JsonObject(
                buildMap {
                    put("audio_lang", JsonPrimitive(audio ?: ""))
                    put("sub_lang", JsonPrimitive(sub ?: ""))
                    put("sub_enabled", JsonPrimitive(sub != ""))
                },
            ),
        )
    }.onFailure { app.report(it) }
}
