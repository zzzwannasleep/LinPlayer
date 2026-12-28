package xyz.linplayer.app.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.tv.kit.PanelItem
import xyz.linplayer.app.tv.kit.TvButton
import xyz.linplayer.app.tv.kit.TvC
import xyz.linplayer.app.tv.kit.TvR
import xyz.linplayer.app.tv.kit.TvSp
import xyz.linplayer.app.tv.kit.TvText
import xyz.linplayer.app.tv.kit.TvW
import xyz.linplayer.app.tv.kit.tvType
import xyz.linplayer.app.ui.pages.args

// ---------------------------------------------------------------- 同步

@Composable
internal fun SyncGroup(overlay: Overlay) {
    val app = LocalApp.current
    val mem = LocalFocusMemory.current
    val scope = rememberCoroutineScope()
    val t = tvType
    // null = 还没问到;不许画成「未连接」(否则每次进页闪一下)
    var trakt by remember { mutableStateOf<JsonElement?>(null) }
    var ducklog by remember { mutableStateOf<JsonElement?>(null) }
    var bangumi by remember { mutableStateOf<JsonElement?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var device by remember { mutableStateOf<JsonObject?>(null) }
    var duckDevice by remember { mutableStateOf<JsonObject?>(null) }
    var duckMigrating by remember { mutableStateOf(false) }
    var duckMigrateResult by remember { mutableStateOf<String?>(null) }
    var bgmToken by remember { mutableStateOf("") }
    var bgmUrl by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(reload) {
        launch { trakt = runCatching { app.call("sync.traktAccount") }.getOrElse { JsonNull } }
        launch { ducklog = runCatching { app.call("sync.ducklogAccount") }.getOrElse { JsonNull } }
        launch { bangumi = runCatching { app.call("sync.bangumiAccount") }.getOrElse { JsonNull } }
        launch { bgmUrl = runCatching { app.call("sync.bangumiAuthorizeUrl") }.getOrNull().let { (it as? JsonPrimitive)?.content ?: it.obj().str("url") } }
    }
    // Trakt 设备码轮询：间隔听服务端的 interval，补齐 expires_in 上限（最多 600s）、
    // slowDown 退避（上限 30s）、单次网络抖动重试与显式取消退出（SPEC §3.11.4）。
    LaunchedEffect(device) {
        val d = device ?: return@LaunchedEffect
        val code = d.str("device_code").orEmpty()
        if (code.isBlank()) {
            device = null
            app.toast("Trakt 设备码无效", ToastKind.Error)
            return@LaunchedEffect
        }
        var interval = (d.long("interval") ?: 5L).coerceAtLeast(1L) * 1000L
        val maxExpireSec = (d.long("expires_in") ?: 600L).coerceIn(10L, 600L)
        val deadlineMs = System.currentTimeMillis() + maxExpireSec * 1000L
        var networkRetries = 0
        while (true) {
            if (System.currentTimeMillis() >= deadlineMs) {
                device = null
                app.toast("授权已超时，请重新点击连接", ToastKind.Error)
                return@LaunchedEffect
            }
            delay(interval)
            if (System.currentTimeMillis() >= deadlineMs) {
                device = null
                app.toast("授权已超时，请重新点击连接", ToastKind.Error)
                return@LaunchedEffect
            }
            val res = runCatching { app.call("sync.traktPoll", args("device_code" to code)) }
            val r = res.getOrNull().obj()
            if (res.isFailure || r == null) {
                if (networkRetries < 1) {
                    networkRetries++
                    continue
                }
                val errMsg = res.exceptionOrNull()?.message?.takeIf { it.isNotBlank() } ?: "Trakt 连接失败（网络异常）"
                device = null
                app.toast(errMsg, ToastKind.Error)
                return@LaunchedEffect
            }
            networkRetries = 0
            when (r.str("state")) {
                "pending" -> Unit
                "slowDown" -> interval = (interval + 5000L).coerceAtMost(30_000L)
                "authorized" -> { device = null; reload++; app.toast("Trakt 已连接", ToastKind.Ok); return@LaunchedEffect }
                "expired" -> { device = null; app.toast("设备码过期了,再点一次连接", ToastKind.Error); return@LaunchedEffect }
                "denied" -> { device = null; app.toast("在手机上被拒绝了", ToastKind.Error); return@LaunchedEffect }
                else -> {
                    val errMsg = r.str("error")?.takeIf { it.isNotBlank() } ?: "Trakt 连接失败"
                    device = null
                    app.toast(errMsg, ToastKind.Error)
                    return@LaunchedEffect
                }
            }
        }
    }
    LaunchedEffect(duckDevice) {
        val d = duckDevice ?: return@LaunchedEffect
        val code = d.str("device_code").orEmpty()
        if (code.isBlank()) {
            duckDevice = null
            app.toast("Ducklog 设备码无效", ToastKind.Error)
            return@LaunchedEffect
        }
        var interval = (d.long("interval") ?: 5L).coerceAtLeast(1L) * 1000L
        val maxExpireSec = (d.long("expires_in") ?: 600L).coerceIn(10L, 600L)
        val deadlineMs = System.currentTimeMillis() + maxExpireSec * 1000L
        var networkRetries = 0
        while (true) {
            if (System.currentTimeMillis() >= deadlineMs) {
                duckDevice = null
                app.toast("Ducklog 授权已超时，请重新点击连接", ToastKind.Error)
                return@LaunchedEffect
            }
            delay(interval)
            if (System.currentTimeMillis() >= deadlineMs) {
                duckDevice = null
                app.toast("Ducklog 授权已超时，请重新点击连接", ToastKind.Error)
                return@LaunchedEffect
            }
            val res = runCatching { app.call("sync.ducklogPoll", args("device_code" to code)) }
            val r = res.getOrNull().obj()
            if (res.isFailure || r == null) {
                if (networkRetries < 1) {
                    networkRetries++
                    continue
                }
                val errMsg = res.exceptionOrNull()?.message?.takeIf { it.isNotBlank() } ?: "Ducklog 连接失败（网络异常）"
                duckDevice = null
                app.toast(errMsg, ToastKind.Error)
                return@LaunchedEffect
            }
            networkRetries = 0
            when (r.str("state")) {
                "pending" -> Unit
                "slowDown" -> interval = (interval + 5000L).coerceAtMost(30_000L)
                "authorized" -> { duckDevice = null; reload++; app.toast("Ducklog 已连接", ToastKind.Ok); return@LaunchedEffect }
                "expired" -> { duckDevice = null; app.toast("设备码过期了，再点一次连接", ToastKind.Error); return@LaunchedEffect }
                "denied" -> { duckDevice = null; app.toast("在手机上被拒绝了", ToastKind.Error); return@LaunchedEffect }
                else -> {
                    val errMsg = r.str("error")?.takeIf { it.isNotBlank() } ?: "Ducklog 连接失败"
                    duckDevice = null
                    app.toast(errMsg, ToastKind.Error)
                    return@LaunchedEffect
                }
            }
        }
    }
    fun logout(name: String, cmd: String) {
        overlay.open {
            TvConfirm("断开 $name?", "断开后不再同步观看记录。之后可以重新连接。", "断开", onCancel = { overlay.close() }, onConfirm = {
                scope.launch { runCatching { app.call(cmd) }.onSuccess { overlay.close(); reload++ }.onFailure { app.report(it) } }
            })
        }
    }
    Column {
        Group("Trakt")
        val tr = trakt
        val trObj = tr as? JsonObject
        val trConnected = trObj != null && trObj.bool("connected")
        when {
            tr == null -> SkelRows(1)
            trConnected -> {
                val reauth = trObj.bool("needs_reauth")
                PanelItem(
                    "Trakt",
                    value = trObj.str("username") ?: "已连接",
                    sub = if (reauth) "授权已过期，请断开后重新连接" else null,
                    enabled = false,
                )
                PanelItem("断开 Trakt", danger = true, modifier = Modifier.memo("set.trakt.out"), onClick = { logout("Trakt", "sync.traktLogout") })
            }
            else -> {
                PanelItem("连接 Trakt", sub = "电视上出一个码,在手机上输入", chevron = true, modifier = Modifier.memo("set.trakt.in"), onClick = {
                    scope.launch {
                        runCatching { app.call("sync.traktDeviceCode") }.onSuccess { device = it.obj() }.onFailure { app.report(it) }
                    }
                })
                device?.let { d ->
                    Column(Modifier.padding(start = TvSp.x16, top = TvSp.x8, bottom = TvSp.x8), verticalArrangement = Arrangement.spacedBy(TvSp.x6)) {
                        TvText("在手机上打开 ${d.str("verification_url") ?: ""}", t.body, TvC.fg2, maxLines = 2)
                        TvText((d.str("user_code") ?: "").toCharArray().joinToString(" "), t.numeral, TvC.acc, weight = TvW.bold)
                        TvText("等待授权中…（最长 ${(d.long("expires_in") ?: 600L).coerceIn(10L, 600L)} 秒后自动超时）", t.meta, TvC.fg3)
                        Spacer(Modifier.height(TvSp.x2))
                        TvButton("取消授权", modifier = Modifier.memo("set.trakt.cancel"), onClick = {
                            device = null
                            app.toast("已取消 Trakt 授权轮询", ToastKind.Info)
                            mem.restore("set.trakt.in")
                        })
                    }
                }
            }
        }
        Group("Ducklog")
        val dl = ducklog
        val dlObj = dl as? JsonObject
        val dlConnected = dlObj != null && dlObj.bool("connected")
        when {
            dl == null -> SkelRows(1)
            dlConnected -> {
                val reauth = dlObj.bool("needs_reauth")
                PanelItem(
                    "Ducklog",
                    value = dlObj.str("username") ?: "已连接",
                    sub = if (reauth) "授权已过期，请断开后重新连接" else null,
                    enabled = false,
                )
                PanelItem(
                    "从 Trakt 一键迁移到 Ducklog",
                    sub = if (!trConnected) {
                        "请先在上方连接 Trakt 账号，连接后即可一键迁移"
                    } else {
                        duckMigrateResult ?: "选择要迁移的记录并二次确认"
                    },
                    value = if (duckMigrating) "迁移中…" else if (!trConnected) "需先连 Trakt" else null,
                    chevron = !duckMigrating,
                    enabled = !duckMigrating,
                    modifier = Modifier.memo("set.ducklog.migrate"),
                    onClick = {
                        if (!trConnected) {
                            app.toast("请先在上方连接 Trakt 账号", ToastKind.Info)
                            return@PanelItem
                        }
                        overlay.open {
                                var selHistory by remember { mutableStateOf(true) }
                                var selWatchlist by remember { mutableStateOf(true) }
                                var selFavorites by remember { mutableStateOf(false) }
                                val anySelected = selHistory || selWatchlist || selFavorites
                                TvModalCard("确认从 Trakt 迁移记录到 Ducklog", { overlay.close() }, width = 640.dp) {
                                    Column(
                                        Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                                        verticalArrangement = Arrangement.spacedBy(TvSp.x12),
                                    ) {
                                        TvText(
                                            "请勾选需要迁移的项目。重复记录会自动跳过，不会删除或修改 Trakt 原数据。",
                                            20.sp,
                                            TvC.fg,
                                            weight = TvW.bold,
                                            maxLines = 3,
                                        )
                                        PanelItem(
                                            "观看历史（电影 + 剧集单集）",
                                            sub = "保留原始观看时间，按 TMDB / IMDb 精确匹配",
                                            switch = selHistory,
                                            onClick = { selHistory = !selHistory },
                                        )
                                        PanelItem(
                                            "待看列表（Watchlist）",
                                            sub = "同步 Trakt 中的想看电影与追剧清单",
                                            switch = selWatchlist,
                                            onClick = { selWatchlist = !selWatchlist },
                                        )
                                        PanelItem(
                                            "收藏列表（Favorites，可选）",
                                            sub = "Ducklog 收藏上限 100 部，超出部分将自动跳过",
                                            switch = selFavorites,
                                            onClick = { selFavorites = !selFavorites },
                                        )
                                        TvText(
                                            "已选：${listOfNotNull(
                                                if (selHistory) "观看历史" else null,
                                                if (selWatchlist) "待看列表" else null,
                                                if (selFavorites) "收藏列表" else null,
                                            ).joinToString(" + ").ifEmpty { "未选择任何项" }}",
                                            18.sp,
                                            TvC.acc,
                                            weight = TvW.bold,
                                            maxLines = 2,
                                        )
                                        Spacer(Modifier.height(TvSp.x4))
                                        Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x12)) {
                                            TvButton("取消", focused = true, onClick = { overlay.close() })
                                            TvButton(
                                                "确认开始迁移",
                                                primary = true,
                                                enabled = anySelected,
                                                onClick = {
                                                    val h = selHistory
                                                    val w = selWatchlist
                                                    val f = selFavorites
                                                    overlay.close()
                                                    duckMigrating = true
                                                    duckMigrateResult = "正在从 Trakt 迁移到 Ducklog，请稍候…"
                                                    scope.launch {
                                                        runCatching {
                                                            app.call(
                                                                "sync.migrateTraktToDucklog",
                                                                args(
                                                                    "include_history" to h,
                                                                    "include_watchlist" to w,
                                                                    "include_favorites" to f,
                                                                ),
                                                            ).obj()
                                                        }.onSuccess { res ->
                                                            val hm = res.long("history_movies_added") ?: 0L
                                                            val he = res.long("history_episodes_added") ?: 0L
                                                            val wm = res.long("watchlist_movies_added") ?: 0L
                                                            val ws = res.long("watchlist_shows_added") ?: 0L
                                                            val fa = res.long("favorites_added") ?: 0L
                                                            val nf = (res.long("history_not_found") ?: 0L) +
                                                                (res.long("watchlist_not_found") ?: 0L) +
                                                                (res.long("favorites_not_found") ?: 0L)
                                                            val parts = buildList {
                                                                if (h) add("电影 $hm / 剧集 $he")
                                                                if (w) add("待看 ${wm + ws}")
                                                                if (f) add("收藏 $fa")
                                                            }
                                                            val summary = "迁移完成：${parts.joinToString(" · ")}" +
                                                                if (nf > 0L) "（未匹配 $nf 条）" else ""
                                                            duckMigrateResult = summary
                                                            duckMigrating = false
                                                            app.toast(summary, ToastKind.Ok)
                                                        }.onFailure { err ->
                                                            duckMigrateResult = "迁移失败：${err.message ?: "请重试"}"
                                                            duckMigrating = false
                                                            app.report(err)
                                                        }
                                                    }
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        },
                    )
                PanelItem("断开 Ducklog", danger = true, modifier = Modifier.memo("set.ducklog.out"), onClick = { logout("Ducklog", "sync.ducklogLogout") })
            }
            else -> {
                PanelItem("连接 Ducklog", sub = "兼容 Trakt · 电视上出码在手机上输入", chevron = true, modifier = Modifier.memo("set.ducklog.in"), onClick = {
                    scope.launch {
                        runCatching { app.call("sync.ducklogDeviceCode") }.onSuccess { duckDevice = it.obj() }.onFailure { app.report(it) }
                    }
                })
                duckDevice?.let { d ->
                    Column(Modifier.padding(start = TvSp.x16, top = TvSp.x8, bottom = TvSp.x8), verticalArrangement = Arrangement.spacedBy(TvSp.x6)) {
                        TvText("在手机上打开 ${d.str("verification_url") ?: ""}", t.body, TvC.fg2, maxLines = 2)
                        TvText((d.str("user_code") ?: "").toCharArray().joinToString(" "), t.numeral, TvC.acc, weight = TvW.bold)
                        TvText("等待授权中…（最长 ${(d.long("expires_in") ?: 600L).coerceIn(10L, 600L)} 秒后自动超时）", t.meta, TvC.fg3)
                        Spacer(Modifier.height(TvSp.x2))
                        TvButton("取消授权", modifier = Modifier.memo("set.ducklog.cancel"), onClick = {
                            duckDevice = null
                            app.toast("已取消 Ducklog 授权轮询", ToastKind.Info)
                            mem.restore("set.ducklog.in")
                        })
                    }
                }
            }
        }
        Group("Bangumi")
        val bg = bangumi
        val bgObj = bg as? JsonObject
        val bgConnected = bgObj != null && bgObj.bool("connected")
        when {
            bg == null -> SkelRows(1)
            bgConnected -> {
                val reauth = bgObj.bool("needs_reauth")
                PanelItem(
                    "Bangumi",
                    value = bgObj.str("username") ?: "已连接",
                    sub = if (reauth) "授权已过期，请断开后重新连接" else null,
                    enabled = false,
                )
                PanelItem("断开 Bangumi", danger = true, modifier = Modifier.memo("set.bgm.out"), onClick = { logout("Bangumi", "sync.bangumiLogout") })
            }
            else -> {
                // 主推 Access Token:授权码 30+ 字符区分大小写,遥控器敲一次好几分钟;令牌也可以用手机遥控页填过来
                fun submitBgmToken(tok: String) {
                    if (tok.isBlank()) {
                        app.toast("请先填写 Bangumi Access Token", ToastKind.Error)
                        return
                    }
                    scope.launch {
                        runCatching { app.call("sync.bangumiLoginToken", args("token" to tok.trim())) }
                            .onSuccess {
                                bgmToken = ""
                                reload++
                                app.toast("Bangumi 已连接", ToastKind.Ok)
                            }
                            .onFailure { app.report(it) }
                    }
                }
                Row(Modifier.fillMaxWidth().height(t.rowH).padding(horizontal = TvSp.x16), verticalAlignment = Alignment.CenterVertically) {
                    TvText("粘贴令牌", t.body, TvC.fg2, Modifier.weight(1f))
                    TvTextField(bgmToken, { bgmToken = it }, "Access Token", 200.dp, Modifier.memo("set.bgm.token"),
                        onSubmit = { submitBgmToken(it) })
                }
                PanelItem("连接 Bangumi", modifier = Modifier.memo("set.bgm.connect"), onClick = { submitBgmToken(bgmToken) })
                // 授权链接**常驻显示在行下**,不用 Toast:几十上百字符,3 秒没了抄不完
                bgmUrl?.takeIf { it.isNotBlank() }?.let {
                    TvText("在手机上打开 $it 生成令牌", t.meta, TvC.fg3, Modifier.padding(start = TvSp.x16), maxLines = 3)
                }
            }
        }
    }
}

// ---------------------------------------------------------------- 跨服务器进度回传状态面板

@Composable
internal fun BoxScope.WritebackStatusPanel(onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val t = tvType
    val scroll = rememberScrollState()
    var status by remember { mutableStateOf<JsonObject?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun refresh() {
        if (busy) return
        busy = true
        scope.launch {
            runCatching { app.call("emby.writebackStatus") }
                .onSuccess { status = it.obj() }
                .onFailure { app.report(it) }
            busy = false
        }
    }

    LaunchedEffect(Unit) { refresh() }

    fun stateLabel(st: String): Pair<String, androidx.compose.ui.graphics.Color> = when (st) {
        "pending" -> "待处理" to TvC.warn
        "running" -> "执行中" to TvC.acc
        "succeeded" -> "已成功" to TvC.ok
        "skipped" -> "已跳过" to TvC.fg3
        "failed" -> "失败" to TvC.bad
        "cancelled" -> "已取消" to TvC.fg3
        else -> st to TvC.fg2
    }

    TvModalCard("跨服务器进度回传状态", onClose, width = 560.dp) {
        Column(Modifier.weight(1f, fill = false).verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(TvSp.x8)) {
            val st = status
            if (st == null) {
                SkelRows(3)
            } else {
                val enabled = st.bool("enabled")
                val pending = st.long("pending") ?: 0L
                val running = st.long("running") ?: 0L
                val okCnt = st.long("succeeded_recent") ?: 0L
                val failCnt = st.long("failed_recent") ?: 0L
                val items = st["items"].arr().mapNotNull { it.obj() }

                Column(
                    Modifier.fillMaxWidth().clip(TvR.md).background(TvC.surface1).padding(TvSp.x12),
                    verticalArrangement = Arrangement.spacedBy(TvSp.x4),
                ) {
                    TvText("状态：${if (enabled) "已开启" else "未开启"} · 待处理 $pending · 执行中 $running · 成功 $okCnt · 失败 $failCnt", t.body, TvC.fg, weight = TvW.semi)
                    st.str("last_error")?.takeIf { it.isNotBlank() }?.let { err ->
                        TvText("最近错误：$err", t.meta, TvC.bad, maxLines = 3)
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x8)) {
                    TvButton(if (busy) "刷新中…" else "刷新状态", focused = true, onClick = { refresh() })
                    if (failCnt > 0L) {
                        TvButton(
                            "重试全部失败",
                            primary = true,
                            onClick = {
                                if (busy) return@TvButton
                                scope.launch {
                                    runCatching { app.call("emby.writebackRetry") }
                                        .onSuccess { r ->
                                            app.toast("已重置 ${r.obj().long("retried") ?: 0} 条失败任务", ToastKind.Ok)
                                            refresh()
                                        }
                                        .onFailure { app.report(it) }
                                }
                            },
                        )
                    }
                    TvButton(
                        "清理已结束",
                        onClick = {
                            if (busy) return@TvButton
                            scope.launch {
                                runCatching { app.call("emby.writebackClearFinished") }
                                    .onSuccess { r ->
                                        app.toast("已清理 ${r.obj().long("cleared") ?: 0} 条记录", ToastKind.Ok)
                                        refresh()
                                    }
                                    .onFailure { app.report(it) }
                            }
                        },
                    )
                }

                if (items.isEmpty()) {
                    TvText("队列暂无回传记录。", t.meta, TvC.fg3, Modifier.padding(top = TvSp.x4))
                } else {
                    items.take(40).forEach { tk ->
                        val tid = tk.str("task_id").orEmpty()
                        val title = tk.str("title")?.takeIf { it.isNotBlank() } ?: tid
                        val target = tk.str("target_server").orEmpty()
                        val (label, col) = stateLabel(tk.str("state").orEmpty())
                        val err = tk.str("last_error")?.takeIf { it.isNotBlank() }
                        val played = tk.bool("played")
                        val attempts = tk.long("attempts") ?: 0L
                        Column(
                            Modifier.fillMaxWidth().clip(TvR.md).background(TvC.surface1).padding(TvSp.x12),
                            verticalArrangement = Arrangement.spacedBy(TvSp.x4),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                TvText(title, t.body, TvC.fg, weight = TvW.semi, modifier = Modifier.weight(1f))
                                TvText(label, t.meta, col, weight = TvW.semi)
                            }
                            TvText(
                                "目标：$target · ${if (played) "已看完" else "播放进度"} · 重试 $attempts 次",
                                t.meta,
                                TvC.fg3,
                                maxLines = 2,
                            )
                            err?.let { TvText(it, t.meta, TvC.bad, maxLines = 2) }
                            if (tk.str("state") == "failed" || tk.str("state") == "cancelled") {
                                TvButton("重试此条", onClick = {
                                    scope.launch {
                                        runCatching { app.call("emby.writebackRetry", args("task_id" to tid)) }
                                            .onSuccess {
                                                app.toast("已加入重试队列", ToastKind.Ok)
                                                refresh()
                                            }
                                            .onFailure { app.report(it) }
                                    }
                                })
                            }
                        }
                    }
                }
            }
        }
    }
}
