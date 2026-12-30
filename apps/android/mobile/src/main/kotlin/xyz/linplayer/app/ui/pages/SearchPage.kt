package xyz.linplayer.app.ui.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.toRoute
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import xyz.linplayer.app.data.Block
import xyz.linplayer.app.data.Item
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.Page
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.block
import xyz.linplayer.app.data.keepState
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.ui.Route
import xyz.linplayer.app.ui.components.Dim3
import xyz.linplayer.app.ui.components.EmptyState
import xyz.linplayer.app.ui.components.ErrorState
import xyz.linplayer.app.ui.components.Hairline
import xyz.linplayer.app.ui.components.LocalTabClearance
import xyz.linplayer.app.ui.components.LpIconButton
import xyz.linplayer.app.ui.components.LpPill
import xyz.linplayer.app.ui.components.LpRow
import xyz.linplayer.app.ui.components.MediaCard
import xyz.linplayer.app.ui.components.SectionTitle
import xyz.linplayer.app.ui.components.Skeleton
import xyz.linplayer.app.ui.components.lpGlass
import xyz.linplayer.app.ui.plugin.pageBg
import xyz.linplayer.app.ui.plugin.rememberSearchActions
import xyz.linplayer.app.ui.plugin.runSearchAction
import xyz.linplayer.app.ui.theme.Dim
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.Sp
import xyz.linplayer.app.ui.theme.lpPressScale

/**
 * 搜索(U1.7)。三个入口共用这一页:首页右上角 / 聚合页顶部 / 库内搜索(带 `viewId`)。
 *
 * 三条开关规则【用户定】:
 * 1. **「包括集」默认关。** 搜「凡人」应该先看到那部剧,不是被 200 集分集淹掉。
 * 2. **「包括集」一拨就重搜;「聚合」一拨不重搜。** 聚合一次打 N 台,来回拨两下就是 2N 个请求;
 *    而「包括集」只多打一次当前服,**不重搜才是坏的**。
 * 3. **库内搜索与聚合互斥。** 有搜索范围时聚合开关**整个不出现**。
 */
@OptIn(FlowPreview::class, ExperimentalLayoutApi::class)
@Composable
fun SearchPage(nav: NavController, entry: NavBackStackEntry) {
    val route = entry.toRoute<Route.Search>()
    val app = LocalApp.current
    val c = Lp.colors
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current

    // 带 q 进来的直接预填,不用用户再打一遍
    var q by remember { mutableStateOf(route.q.orEmpty()) }
    var includeEpisodes by remember { mutableStateOf(false) }
    // 当前是插件数据源:没有 Emby 会话,只能聚合搜(数据源一起,D258)
    val onSource = app.activeSource.collectAsState().value != null
    var aggregate by remember { mutableStateOf(onSource) }
    /** 聚合结果,一个来源一行,谁先回来谁先显示(source.aggregateSearch 的 partial)。 */
    val aggRows = remember { mutableStateListOf<JsonObject>() }
    var aggRun by remember { mutableIntStateOf(0) }
    var aggBusy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Block<List<Item>>?>(null) }
    var history by keepState<List<String>>("search.history") { emptyList() }
    var suggestions by remember { mutableStateOf<List<String>>(emptyList()) }
    var suppressSuggestFor by remember { mutableStateOf<String?>(route.q?.trim()?.takeIf { it.isNotEmpty() }) }
    val focus = remember { FocusRequester() }

    val isAggregateMode = aggregate && route.viewId == null

    fun recordHistory(raw: String) {
        val t = raw.trim()
        if (t.isNotEmpty()) history = (listOf(t) + history).distinct().take(10)
    }

    fun submitSearch() {
        val text = q.trim()
        if (text.isEmpty()) return
        suppressSuggestFor = text
        suggestions = emptyList()
        keyboard?.hide()
        if (isAggregateMode) {
            recordHistory(text)
            aggRun++
        }
    }

    fun pickSuggestion(term: String) {
        val t = term.trim()
        if (t.isEmpty()) return
        suppressSuggestFor = t
        suggestions = emptyList()
        q = t
        keyboard?.hide()
        if (isAggregateMode) {
            recordHistory(t)
            aggRun++
        }
    }

    // 预填了词就别抢焦点弹键盘 —— 用户是来看结果的,不是来打字的
    LaunchedEffect(Unit) { if (route.q.isNullOrBlank()) focus.requestFocus() }

    // 任意非空输入（含单字母、中文、英文）防抖 180ms 走爱奇艺首字母/关键词联想
    LaunchedEffect(Unit) {
        snapshotFlow { q.trim() }
            .distinctUntilChanged()
            .debounce(180)
            .collect { text ->
                if (text.isEmpty()) {
                    suggestions = emptyList()
                    suppressSuggestFor = null
                    return@collect
                }
                if (text == suppressSuggestFor) {
                    suggestions = emptyList()
                    return@collect
                }
                suppressSuggestFor = null
                val list = runCatching {
                    app.call("emby.searchSuggest", args("query" to text, "limit" to 8))
                        .arr()
                        .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
                        .filter { it.isNotEmpty() }
                }.getOrDefault(emptyList())
                if (q.trim() == text && suppressSuggestFor != text) {
                    suggestions = list
                }
            }
    }

    // 防抖 250ms 后打服务端搜索。不许本地全量过滤
    LaunchedEffect(Unit) {
        snapshotFlow { Triple(q.trim(), includeEpisodes, aggregate) }
            .debounce(250)
            .collect { (text, eps, agg) ->
                if (text.isEmpty()) { result = null; return@collect }
                if (agg && route.viewId == null) {
                    // 聚合按按钮 / IME 搜索才发(D258):每停一下就把请求撒给所有来源太重
                    result = null
                } else {
                    result = Block.Loading
                    val a = buildMap<String, Any> {
                        put("query", text)
                        put(
                            "types",
                            jsonArrayOf(
                                if (eps) listOf("Series", "Movie", "Episode") else listOf("Series", "Movie")
                            ),
                        )
                        route.viewId?.let { put("parent_id", it) }
                    }
                    result = when (val r = app.block("emby.search", args(*a.toList().toTypedArray()))) {
                        is Block.Ok -> Block.Ok(Page.from(r.value).items)
                        is Block.Fail -> r
                        else -> Block.Loading
                    }
                }
            }
    }

    LaunchedEffect(aggRun) {
        if (aggRun == 0) return@LaunchedEffect
        aggRows.clear(); aggBusy = true
        runCatching {
            app.call("source.aggregateSearch", args("query" to q.trim())) { part ->
                part.obj()?.let { app.bg.launch { aggRows.add(it) } }
            }
        }.onFailure { app.report(it) }
        aggBusy = false
    }

    val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() +
        LocalTabClearance.current + Sp.x12
    val listPad = PaddingValues(top = Sp.x8, bottom = bottomInset)

    Column(
        Modifier
            .fillMaxSize()
            .background(pageBg(c.bg))
            .statusBarsPadding()
            .imePadding()
    ) {
        // 1. 极简单行搜索顶栏：返回 + 半透明玻璃药丸输入框 + 清除 + 搜索动作
        Row(
            Modifier
                .fillMaxWidth()
                .height(Dim.topBar + Sp.x4)
                .padding(start = Sp.x4, end = Sp.x12),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Sp.x6),
        ) {
            LpIconButton(LpIcons.back, "返回", onClick = { nav.popBackStack() })

            // 半透明玻璃药丸搜索框
            Row(
                Modifier
                    .weight(1f)
                    .height(40.dp)
                    .lpGlass(shape = RoundedCornerShape(LpRadius.pill), alpha = 0.78f, border = true)
                    .padding(start = Sp.x12, end = Sp.x6),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(LpIcons.search, null, Modifier.size(17.dp), tint = c.fg3)
                Spacer(Modifier.width(Sp.x8))
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (q.isEmpty()) {
                        Text(
                            text = if (route.viewId != null) "在这个库里搜" else "搜片名、剧名或演员",
                            color = c.fg3,
                            style = Lp.type.body,
                            maxLines = 1,
                        )
                    }
                    BasicTextField(
                        value = q,
                        onValueChange = { next ->
                            q = next
                            if (next.isBlank()) {
                                suggestions = emptyList()
                                suppressSuggestFor = null
                            }
                        },
                        singleLine = true,
                        textStyle = Lp.type.body.copy(color = c.fg),
                        cursorBrush = SolidColor(c.fg),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { submitSearch() }),
                        modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    )
                }
                if (q.isNotEmpty()) {
                    val clearSrc = remember { MutableInteractionSource() }
                    Box(
                        Modifier
                            .size(30.dp)
                            .lpPressScale(clearSrc)
                            .clip(RoundedCornerShape(LpRadius.pill))
                            .clickable(
                                interactionSource = clearSrc,
                                indication = null,
                                onClick = {
                                    q = ""
                                    result = null
                                    suggestions = emptyList()
                                    suppressSuggestFor = null
                                    focus.requestFocus()
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(LpIcons.close, "清空", Modifier.size(15.dp), tint = c.fg3)
                    }
                }
            }

            if (isAggregateMode || q.isNotBlank()) {
                val active = q.isNotBlank()
                val submitSrc = remember { MutableInteractionSource() }
                val submitShape = RoundedCornerShape(LpRadius.pill)
                Box(
                    Modifier
                        .height(36.dp)
                        .lpPressScale(submitSrc)
                        .then(
                            if (active) Modifier.clip(submitShape).background(c.primaryBg)
                            else Modifier.lpGlass(shape = submitShape, alpha = 0.65f, border = true)
                        )
                        .clickable(
                            interactionSource = submitSrc,
                            indication = null,
                            enabled = active,
                            onClick = { submitSearch() },
                        )
                        .padding(horizontal = Sp.x12),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "搜索",
                        color = if (active) c.primaryFg else c.fg3,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        Hairline()

        // 2. 紧凑开关药丸（严格遵守三条业务规则）
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = Sp.x16, vertical = Sp.x10),
            horizontalArrangement = Arrangement.spacedBy(Sp.x8),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LpPill(
                text = "包括集",
                selected = includeEpisodes,
                onClick = { includeEpisodes = !includeEpisodes },
            )
            // 库内搜索与聚合互斥:有搜索范围时聚合开关整个不出现
            if (route.viewId == null && !onSource) {
                LpPill(
                    text = "聚合搜索",
                    selected = aggregate,
                    onClick = { aggregate = !aggregate },
                )
            }
        }

        // 3. 插件的搜索快捷动作(D242)。一条都没有时整行不画
        val actions = rememberSearchActions(q)
        if (actions.isNotEmpty()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(start = Sp.x16, end = Sp.x16, bottom = Sp.x8),
                horizontalArrangement = Arrangement.spacedBy(Sp.x8),
            ) {
                actions.forEach { a ->
                    LpPill(
                        text = a.str("title") ?: "",
                        selected = false,
                        onClick = { scope.launch { runSearchAction(app, a) } },
                    )
                }
            }
        }

        // 3.5 首字母 / 关键词在线联想面板（统一纵向圆角列表，避免横向胶囊拥挤与截断）
        val visibleSuggestions = remember(suggestions) { suggestions.take(6) }
        if (q.isNotBlank() && visibleSuggestions.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = Sp.x16, end = Sp.x16, bottom = Sp.x8)
                    .heightIn(max = 264.dp)
                    .lpGlass(shape = RoundedCornerShape(LpRadius.card), alpha = 0.86f, border = true)
                    .verticalScroll(rememberScrollState()),
            ) {
                visibleSuggestions.forEachIndexed { idx, term ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp)
                            .clickable { pickSuggestion(term) }
                            .padding(horizontal = Sp.x12),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(LpIcons.search, null, Modifier.size(16.dp), tint = c.fg3)
                        Spacer(Modifier.width(Sp.x10))
                        Text(
                            text = term,
                            color = c.fg,
                            style = Lp.type.body,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (idx < visibleSuggestions.lastIndex) {
                        Hairline(Modifier.padding(horizontal = Sp.x12))
                    }
                }
            }
        }

        // 4. 结果内容区
        val r = result
        when {
            isAggregateMode -> LazyColumn(Modifier.fillMaxSize(), contentPadding = listPad) {
                if (aggRun == 0) {
                    if (q.isBlank() && history.isNotEmpty()) {
                        item("agg-history") {
                            HistoryPills(
                                history = history,
                                onPick = { picked -> pickSuggestion(picked) },
                                onClear = { history = emptyList() },
                            )
                        }
                    }
                    item("hint") {
                        EmptyState(
                            "在所有来源里搜",
                            "输好关键词点「搜索」:每个来源各占一行,谁先回来谁先显示。",
                            LpIcons.search,
                        )
                    }
                }
                items(aggRows.size) { i ->
                    val g = aggRows[i]
                    val name = g.str("server_name") ?: g.str("server_id") ?: ""
                    val sid = g.str("server_id") ?: ""
                    when {
                        g.str("error") != null -> Dim3(
                            "$name 没搜成:${g.str("error")}",
                            Modifier.padding(horizontal = Sp.x16, vertical = Sp.x8),
                            maxLines = 2,
                        )
                        g.str("kind") == "plugin" -> {
                            val pluginItems = g["items"].arr().mapNotNull { it.obj() }
                            Column(Modifier.fillMaxWidth().padding(bottom = Sp.x8)) {
                                SectionTitle("$name · ${pluginItems.size} 条")
                                LazyRow(
                                    contentPadding = PaddingValues(horizontal = Sp.x16),
                                    horizontalArrangement = Arrangement.spacedBy(Sp.x10),
                                ) {
                                    items(pluginItems, key = { it.str("id") ?: "" }) { itObj ->
                                        SourceCard(
                                            itObj,
                                            { nav.navigate(Route.SourceDetail(itObj.str("source") ?: sid, itObj.str("id") ?: "")) },
                                            Modifier.width(108.dp),
                                        )
                                    }
                                }
                            }
                        }
                        // 跨服结果不给长按菜单:收藏 / 标已看是对当前活跃服务器写的
                        else -> LpRow(
                            name,
                            Item.list(g["emby_items"]),
                            { app.imageUrl(it.id, "Primary", 330) },
                            { nav.navigate(Route.Detail(it.id, it.type)) },
                            menu = null,
                        )
                    }
                }
                if (aggBusy) {
                    item("busy") {
                        Dim3("还有来源在搜…", Modifier.padding(horizontal = Sp.x16, vertical = Sp.x12))
                    }
                } else if (aggRun > 0 && aggRows.isEmpty()) {
                    item("none") {
                        EmptyState("「${q.trim()}」没搜到东西", "只包括打开了「允许聚合」的来源。")
                    }
                }
            }

            r == null -> if (history.isEmpty()) {
                EmptyState(
                    if (route.viewId != null) "在这个库里搜" else "搜片名、剧名或演员",
                    if (route.viewId != null) "输入关键词立即搜索当前媒体库。"
                    else "会搜当前服务器;打开「聚合搜索」可以一次搜所有已登录的服务器。",
                    LpIcons.search,
                )
            } else {
                LazyColumn(Modifier.fillMaxSize(), contentPadding = listPad) {
                    item("history") {
                        HistoryPills(
                            history = history,
                            onPick = { picked -> pickSuggestion(picked) },
                            onClear = { history = emptyList() },
                        )
                    }
                }
            }

            r is Block.Loading -> SearchGridSkeleton()

            r is Block.Fail -> ErrorState(r.message)

            else -> {
                val items = (r as Block.Ok).value
                if (items.isEmpty()) {
                    EmptyState(
                        "「${q.trim()}」没搜到东西",
                        "检查一下有没有打错字,或者换个关键词 —— 有些片源用的是英文原名。",
                    )
                } else {
                    // 分集单独一栏横版;剧和影走 3 列竖版网格
                    val eps = items.filter { it.isEpisode }
                    val rest = items.filterNot { it.isEpisode }
                    LazyColumn(Modifier.fillMaxSize(), contentPadding = listPad) {
                        if (rest.isNotEmpty()) {
                            item("grid") {
                                SearchPosterGrid(rest) { picked ->
                                    // 历史只在用户真的点开了某个结果时才记
                                    recordHistory(q)
                                    nav.navigate(Route.Detail(picked.id, picked.type))
                                }
                            }
                        }
                        if (eps.isNotEmpty()) {
                            item("eps") {
                                LpRow(
                                    "分集",
                                    eps,
                                    { app.imageUrl(it.id, "Primary", 220) },
                                    {
                                        recordHistory(q)
                                        nav.navigate(Route.Detail(it.id, "Episode"))
                                    },
                                    thumb = true,
                                    menu = { cardActions(app, scope, it) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchPosterGrid(items: List<Item>, onOpen: (Item) -> Unit) {
    val app = LocalApp.current
    val rows = (items.size + 2) / 3
    Column(
        Modifier.fillMaxWidth().padding(horizontal = Sp.x16),
        verticalArrangement = Arrangement.spacedBy(Sp.x12),
    ) {
        repeat(rows) { r ->
            Row(horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
                (0 until 3).forEach { cIdx ->
                    val i = r * 3 + cIdx
                    if (i < items.size) {
                        val it2 = items[i]
                        MediaCard(
                            it2,
                            app.imageUrl(it2.id, "Primary", 330),
                            { onOpen(it2) },
                            Modifier.weight(1f),
                            menu = null,
                        )
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchGridSkeleton() {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = Sp.x16, vertical = Sp.x8),
        verticalArrangement = Arrangement.spacedBy(Sp.x12),
    ) {
        repeat(3) {
            Row(horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
                repeat(3) {
                    Column(Modifier.weight(1f)) {
                        Skeleton(Modifier.fillMaxWidth().aspectRatio(2f / 3f), corner = LpRadius.card)
                        Spacer(Modifier.height(Sp.x6))
                        Skeleton(Modifier.fillMaxWidth(0.75f).height(12.dp), corner = LpRadius.tag)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HistoryPills(
    history: List<String>,
    onPick: (String) -> Unit,
    onClear: () -> Unit,
) {
    val clearSrc = remember { MutableInteractionSource() }
    Column(Modifier.fillMaxWidth()) {
        SectionTitle(
            text = "最近搜过",
            trailing = {
                Text(
                    text = "清空",
                    color = Lp.colors.fg3,
                    style = Lp.type.meta,
                    modifier = Modifier
                        .lpPressScale(clearSrc)
                        .clip(RoundedCornerShape(LpRadius.pill))
                        .clickable(interactionSource = clearSrc, indication = null, onClick = onClear)
                        .padding(horizontal = Sp.x10, vertical = Sp.x6),
                )
            },
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(horizontal = Sp.x16),
            horizontalArrangement = Arrangement.spacedBy(Sp.x8),
            verticalArrangement = Arrangement.spacedBy(Sp.x8),
        ) {
            history.forEach { term ->
                LpPill(text = term, selected = false, onClick = { onPick(term) })
            }
        }
    }
}
