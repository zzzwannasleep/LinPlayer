package xyz.linplayer.app.tv

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed as lazyRowItemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import xyz.linplayer.app.core.CoreException
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.data.strList
import xyz.linplayer.app.tv.kit.Badge
import xyz.linplayer.app.tv.kit.CoverSurface
import xyz.linplayer.app.tv.kit.PageHead
import xyz.linplayer.app.tv.kit.PanelGroup
import xyz.linplayer.app.tv.kit.PanelItem
import xyz.linplayer.app.tv.kit.ScopeChips
import xyz.linplayer.app.tv.kit.Skel
import xyz.linplayer.app.tv.kit.TvButton
import xyz.linplayer.app.tv.kit.TvC
import xyz.linplayer.app.tv.kit.TvR
import xyz.linplayer.app.tv.kit.TvSp
import xyz.linplayer.app.tv.kit.TvText
import xyz.linplayer.app.tv.kit.TvW
import xyz.linplayer.app.tv.kit.bleed
import xyz.linplayer.app.tv.kit.contentArea
import xyz.linplayer.app.tv.kit.tvType
import xyz.linplayer.app.ui.pages.args
import xyz.linplayer.app.ui.theme.LpIcons

data class CloudDriverInfo(
    val kind: String,
    val name: String,
    val loginModes: List<String>,
    val qrClients: List<String>,
    val supportsSpaces: Boolean,
    val defaultSafeThreads: Long,
)

private fun parseDrivers(res: kotlinx.serialization.json.JsonElement?): List<CloudDriverInfo> =
    res.obj()?.get("drivers").arr().mapNotNull { it.obj() }.mapNotNull { o ->
        val kind = o.str("kind") ?: return@mapNotNull null
        CloudDriverInfo(
            kind = kind,
            name = o.str("name")?.takeIf { it.isNotBlank() } ?: cloudDriveDisplayName(kind),
            loginModes = o.strList("login_modes"),
            qrClients = o.strList("qr_clients"),
            supportsSpaces = o.bool("supports_spaces"),
            defaultSafeThreads = o.long("default_safe_threads") ?: 2L,
        )
    }

private fun modeLabel(mode: String): String = when (mode.lowercase()) {
    "qr" -> "扫码登录"
    "password" -> "账号密码"
    "sms" -> "短信验证"
    "cookie" -> "Cookie"
    "token" -> "Token 授权"
    "anonymous" -> "游客匿名"
    else -> mode
}

private fun qrClientLabel(client: String): String = when (client.lowercase()) {
    "tv" -> "TV 端"
    "web" -> "网页端"
    "android" -> "Android"
    "alipaymini" -> "支付宝小程序"
    "wechatmini" -> "微信小程序"
    "ios" -> "iOS"
    else -> client
}

/**
 * 渲染后端返回的 `qr_png_base64`，若为空或解码失败则回落到本地 ZXing 渲染 `qrUrl`。
 */
@Composable
fun CloudQrImage(qrPngBase64: String?, qrUrl: String?, size: Dp, modifier: Modifier = Modifier) {
    val bmp = remember(qrPngBase64) {
        if (qrPngBase64.isNullOrBlank()) null
        else runCatching {
            val clean = qrPngBase64.substringAfter("base64,", qrPngBase64)
            val bytes = Base64.decode(clean, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
        }.getOrNull()
    }
    if (bmp != null) {
        Box(modifier.size(size).clip(TvR.lg).background(Color.White).padding(size / 18)) {
            Image(bmp, null, Modifier.fillMaxSize(), filterQuality = FilterQuality.None)
        }
    } else if (!qrUrl.isNullOrBlank()) {
        QrImage(qrUrl, size, modifier)
    } else {
        Skel(modifier.size(size), TvR.lg)
    }
}

/**
 * 在「添加服务器」页面中嵌入的 2 列 D-Pad 可导航网盘网格选择器：
 * - 紧凑 2 列等宽卡片，方向键上下左右连贯无死角、不溢出；
 * - 支持扫码的网盘带「扫码」徽章，选定后直接进入大尺寸扫码/伴侣推送登录页。
 */
@Composable
fun CloudDrivePickerSection(
    onPick: (CloudDriverInfo) -> Unit,
) {
    val app = LocalApp.current
    val t = tvType
    var drivers by remember { mutableStateOf<List<CloudDriverInfo>?>(null) }
    var err by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        runCatching { app.call("clouddrive.listDrivers") }
            .onSuccess { drivers = parseDrivers(it) }
            .onFailure { err = it.message ?: "无法读取网盘列表" }
    }

    Column(Modifier.fillMaxWidth()) {
        TvText(
            "选择要接入的网盘（支持扫码的网盘将自动弹出大尺寸二维码；也可扫右侧伴侣码在手机上推送 Cookie / 密码 / Token）",
            t.meta,
            TvC.fg2,
            maxLines = 3,
        )
        Spacer(Modifier.height(TvSp.x12))
        when {
            err != null -> TvText("读取网盘列表失败：$err", t.body, TvC.bad, maxLines = 2)
            drivers == null -> Column(verticalArrangement = Arrangement.spacedBy(TvSp.x8)) {
                repeat(3) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TvSp.x8)) {
                        Skel(Modifier.weight(1f).height(62.dp), TvR.md)
                        Skel(Modifier.weight(1f).height(62.dp), TvR.md)
                    }
                }
            }
            drivers!!.isEmpty() -> TvText("暂无可用的网盘驱动", t.body, TvC.fg3)
            else -> Column(verticalArrangement = Arrangement.spacedBy(TvSp.x8)) {
                drivers!!.chunked(2).forEachIndexed { rowIdx, pair ->
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(TvSp.x8),
                    ) {
                        pair.forEachIndexed { colIdx, d ->
                            val isFirst = rowIdx == 0 && colIdx == 0
                            CloudDriveGridTile(
                                driver = d,
                                modifier = Modifier
                                    .weight(1f)
                                    .memo("gate.cd.${d.kind}", initial = isFirst),
                                onClick = { onPick(d) },
                            )
                        }
                        if (pair.size == 1) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CloudDriveGridTile(
    driver: CloudDriverInfo,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val t = tvType
    val src = remember { MutableInteractionSource() }
    val focused by src.collectIsFocusedAsState()
    val hasQr = "qr" in driver.loginModes
    val modes = driver.loginModes.take(3).joinToString(" / ") { modeLabel(it) }

    Surface(
        onClick = onClick,
        interactionSource = src,
        modifier = modifier.height(64.dp),
        shape = ClickableSurfaceDefaults.shape(TvR.md),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.03f, pressedScale = 0.98f),
        border = ClickableSurfaceDefaults.border(
            border = Border(BorderStroke(1.dp, TvC.line), shape = TvR.md),
            focusedBorder = Border(BorderStroke(2.dp, TvC.focus), inset = 2.dp, shape = TvR.md),
        ),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = TvC.surface1,
            contentColor = TvC.fg,
            focusedContainerColor = TvC.focus,
            focusedContentColor = TvC.onFocus,
        ),
    ) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = TvSp.x12, vertical = TvSp.x8),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(34.dp)
                    .clip(TvR.sm)
                    .background(if (focused) Color(0x1A000000) else TvC.accDim),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    LpIcons.cloud,
                    null,
                    Modifier.size(18.dp),
                    tint = if (focused) TvC.onFocus else TvC.acc,
                )
            }
            Spacer(Modifier.width(TvSp.x8))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = driver.name,
                        fontSize = 13.5.sp,
                        fontWeight = TvW.semi,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (hasQr) {
                        Spacer(Modifier.width(TvSp.x4))
                        Badge(
                            "扫码",
                            if (focused) Color(0x22000000) else TvC.accDim,
                            if (focused) TvC.onFocus else TvC.acc,
                        )
                    }
                }
                if (modes.isNotBlank()) {
                    Text(
                        text = modes,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = if (focused) TvC.onFocus.copy(alpha = 0.72f) else TvC.fg3,
                    )
                }
            }
        }
    }
}

/**
 * TV 端网盘登录页（扫码优先 + 伴侣页引导 + 账密 / 短信 / Cookie / Token 兜底）。
 */
@Composable
fun CloudDriveLoginPage(
    driver: CloudDriverInfo,
    onDone: () -> Unit,
    onBack: () -> Unit,
) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val t = tvType
    BackHandler(onBack = onBack)

    // 扫码优先：如果支持 qr，排第一位并默认选中
    val orderedModes = remember(driver.kind, driver.loginModes) {
        val list = driver.loginModes.distinct()
        if ("qr" in list) listOf("qr") + list.filterNot { it == "qr" }
        else list.ifEmpty { listOf("password") }
    }
    var modeIdx by remember(driver.kind) { mutableIntStateOf(0) }
    val curMode = orderedModes.getOrElse(modeIdx) { "password" }

    // 115 等多端型扫码客户端选择（优先选 tv）
    val qrClients = remember(driver.kind, driver.qrClients) {
        when {
            driver.qrClients.isNotEmpty() -> driver.qrClients
            driver.kind == "115" -> listOf("tv", "web", "android", "alipaymini")
            else -> emptyList()
        }
    }
    var qrClientIdx by remember(driver.kind) {
        mutableIntStateOf(qrClients.indexOf("tv").takeIf { it >= 0 } ?: 0)
    }
    val selectedQrClient = qrClients.getOrNull(qrClientIdx)

    // QR 会话状态
    var qrSessionId by remember { mutableStateOf<String?>(null) }
    var qrPngBase64 by remember { mutableStateOf<String?>(null) }
    var qrUrl by remember { mutableStateOf<String?>(null) }
    var qrTip by remember { mutableStateOf("") }
    var qrStatus by remember { mutableStateOf("loading") } // loading | waiting | scanned | confirmed | expired | error
    var qrMsg by remember { mutableStateOf<String?>(null) }
    var qrReload by remember { mutableIntStateOf(0) }

    // 表单输入状态（均通过 TvTextField 自动接收 companion.text）
    var baseUrl by remember(driver.kind) { mutableStateOf("") }
    var username by remember(driver.kind) { mutableStateOf("") }
    var password by remember(driver.kind) { mutableStateOf("") }
    var phone by remember(driver.kind) { mutableStateOf("") }
    var smsCode by remember(driver.kind) { mutableStateOf("") }
    var smsSessionId by remember(driver.kind) { mutableStateOf("") }
    var smsCooldown by remember(driver.kind) { mutableIntStateOf(0) }
    var cookie by remember(driver.kind) { mutableStateOf("") }
    var token by remember(driver.kind) { mutableStateOf("") }
    var authProxyBase by remember(driver.kind) { mutableStateOf("https://api.oplist.org") }
    var accountName by remember(driver.kind) { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var formErr by remember { mutableStateOf<String?>(null) }

    fun cancelActiveQr() {
        val sid = qrSessionId ?: return
        qrSessionId = null
        app.bg.launch { runCatching { app.call("clouddrive.cancelQR", args("session_id" to sid)) } }
    }

    DisposableEffect(Unit) {
        onDispose { cancelActiveQr() }
    }

    // 短信倒计时
    LaunchedEffect(smsCooldown) {
        if (smsCooldown > 0) {
            delay(1000)
            smsCooldown--
        }
    }

    // 自动发起扫码并轮询
    LaunchedEffect(driver.kind, curMode, selectedQrClient, qrReload) {
        if (curMode != "qr") {
            cancelActiveQr()
            return@LaunchedEffect
        }
        cancelActiveQr()
        qrStatus = "loading"
        qrMsg = null
        qrPngBase64 = null
        qrUrl = null
        val startArgs = buildList<Pair<String, Any>> {
            add("kind" to driver.kind)
            if (!selectedQrClient.isNullOrBlank()) add("qr_client" to selectedQrClient)
        }
        val startRes = runCatching { app.call("clouddrive.startQR", args(*startArgs.toTypedArray())) }
        if (startRes.isFailure) {
            val e = startRes.exceptionOrNull()
            qrStatus = "error"
            qrMsg = (e as? CoreException)?.advice ?: e?.message ?: "获取二维码失败"
            return@LaunchedEffect
        }
        val so = startRes.getOrNull().obj()
        val sid = so.str("session_id")
        if (sid.isNullOrBlank()) {
            qrStatus = "error"
            qrMsg = "后端未返回扫码会话 ID"
            return@LaunchedEffect
        }
        qrSessionId = sid
        qrPngBase64 = so.str("qr_png_base64")
        qrUrl = so.str("qr_url")
        qrTip = so.str("tip") ?: "请使用对应网盘 App 扫描二维码登录"
        qrStatus = "waiting"

        while (qrSessionId == sid) {
            delay(2000)
            if (qrSessionId != sid) break
            val poll = runCatching { app.call("clouddrive.pollQR", args("session_id" to sid)) }.getOrNull().obj()
                ?: continue
            val st = poll.str("status") ?: "waiting"
            qrStatus = st
            qrMsg = poll.str("message")?.takeIf { it.isNotBlank() }
            when (st) {
                "confirmed" -> {
                    qrSessionId = null
                    app.toast("已登录「${driver.name}」", ToastKind.Ok)
                    app.refreshSession()
                    onDone()
                    return@LaunchedEffect
                }
                "expired", "error" -> {
                    qrSessionId = null
                    return@LaunchedEffect
                }
            }
        }
    }

    Row(Modifier.contentArea()) {
        Column(Modifier.width(510.dp).verticalScroll(rememberScrollState())) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(TvSp.x12)) {
                TvButton("返回", LpIcons.back, modifier = Modifier.memo("cd.back"), onClick = onBack)
                Column {
                    TvText("登录 ${driver.name}", t.headline, TvC.fg, weight = TvW.semi)
                    TvText("支持多登录方式；也可扫描右侧伴侣二维码在手机上粘贴凭据", t.meta, TvC.fg3)
                }
            }
            Spacer(Modifier.height(TvSp.x12))

            if (orderedModes.size > 1) {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(TvSp.x8),
                    contentPadding = PaddingValues(vertical = 2.dp),
                ) {
                    lazyRowItemsIndexed(orderedModes) { i, mode ->
                        val active = i == modeIdx
                        TvButton(
                            label = modeLabel(mode),
                            primary = active,
                            modifier = Modifier.memo("cd.mode.$i"),
                            onClick = { modeIdx = i; formErr = null },
                        )
                    }
                }
                Spacer(Modifier.height(TvSp.x12))
            }

            when (curMode) {
                "qr" -> {
                    if (qrClients.isNotEmpty()) {
                        TvText("扫码端型（防互踢）", t.meta, TvC.fg3)
                        Spacer(Modifier.height(TvSp.x4))
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(TvSp.x8),
                            contentPadding = PaddingValues(vertical = 2.dp),
                        ) {
                            lazyRowItemsIndexed(qrClients) { i, client ->
                                val active = i == qrClientIdx
                                TvButton(
                                    label = qrClientLabel(client),
                                    primary = active,
                                    modifier = Modifier.memo("cd.qrc.$i"),
                                    onClick = { qrClientIdx = i },
                                )
                            }
                        }
                        Spacer(Modifier.height(TvSp.x12))
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(TvSp.x20),
                    ) {
                        CloudQrImage(qrPngBase64, qrUrl, 220.dp)
                        Column(Modifier.weight(1f)) {
                            val statusTitle = when (qrStatus) {
                                "loading" -> "正在获取二维码…"
                                "waiting" -> "等待手机扫码…"
                                "scanned" -> "已扫码，请在手机端确认"
                                "confirmed" -> "登录成功"
                                "expired" -> "二维码已过期"
                                else -> "获取二维码失败"
                            }
                            val statusColor = when (qrStatus) {
                                "scanned", "confirmed" -> TvC.ok
                                "expired" -> TvC.warn
                                "error" -> TvC.bad
                                else -> TvC.fg
                            }
                            TvText(statusTitle, t.title, statusColor, weight = TvW.semi, maxLines = 2)
                            Spacer(Modifier.height(TvSp.x6))
                            TvText(qrMsg ?: qrTip, t.body, TvC.fg2, maxLines = 4)
                            Spacer(Modifier.height(TvSp.x12))
                            TvButton(
                                "刷新二维码",
                                LpIcons.refresh,
                                primary = qrStatus == "expired" || qrStatus == "error",
                                modifier = Modifier.memo("cd.qr.refresh", initial = true),
                                onClick = { qrReload++ },
                            )
                        }
                    }
                }
                "password", "anonymous" -> {
                    if (driver.kind == "openlist") {
                        CloudField("服务器地址") {
                            TvTextField(baseUrl, { baseUrl = it }, "https://alist.example.com", 390.dp, Modifier.memo("cd.url", initial = true))
                        }
                    }
                    if (curMode == "password") {
                        CloudField("账号") {
                            TvTextField(username, { username = it }, "手机号 / 邮箱 / 用户名", 390.dp, Modifier.memo("cd.user", initial = driver.kind != "openlist"))
                        }
                        CloudField("密码") {
                            TvTextField(password, { password = it }, "登录密码", 390.dp, Modifier.memo("cd.pass"), password = true)
                        }
                    }
                    Spacer(Modifier.height(TvSp.x12))
                    TvButton(
                        if (busy) "登录中…" else "登录",
                        LpIcons.check,
                        primary = true,
                        modifier = Modifier.memo("cd.submit", initial = curMode == "anonymous" && driver.kind != "openlist"),
                        onClick = {
                            if (busy) return@TvButton
                            busy = true; formErr = null
                            scope.launch {
                                runCatching {
                                    app.call(
                                        "clouddrive.loginPassword",
                                        args(
                                            "kind" to driver.kind,
                                            "base_url" to baseUrl.trim(),
                                            "username" to if (curMode == "anonymous") "" else username.trim(),
                                            "password" to if (curMode == "anonymous") "" else password,
                                        ),
                                    )
                                }.onSuccess {
                                    app.toast("已登录「${driver.name}」", ToastKind.Ok)
                                    app.refreshSession()
                                    onDone()
                                }.onFailure { e ->
                                    formErr = (e as? CoreException)?.advice ?: e.message ?: "登录失败"
                                }
                                busy = false
                            }
                        },
                    )
                }
                "sms" -> {
                    CloudField("手机号") {
                        TvTextField(phone, { phone = it }, "输入手机号", 390.dp, Modifier.memo("cd.phone", initial = true), number = true)
                    }
                    Row(Modifier.padding(start = 92.dp, top = TvSp.x4, bottom = TvSp.x4)) {
                        TvButton(
                            if (smsCooldown > 0) "${smsCooldown}s 后重发" else "发送验证码",
                            enabled = smsCooldown <= 0 && !busy,
                            modifier = Modifier.memo("cd.sendsms"),
                            onClick = {
                                if (phone.isBlank()) { formErr = "请先填写手机号"; return@TvButton }
                                formErr = null
                                scope.launch {
                                    runCatching { app.call("clouddrive.sendSMS", args("kind" to driver.kind, "phone" to phone.trim())) }
                                        .onSuccess { res ->
                                            val o = res.obj()
                                            smsSessionId = o.str("session_id") ?: ""
                                            smsCooldown = (o.long("cooldown_secs") ?: 60L).toInt().coerceAtLeast(10)
                                            app.toast("验证码已发送", ToastKind.Ok)
                                        }
                                        .onFailure { e -> formErr = (e as? CoreException)?.advice ?: e.message ?: "发送失败" }
                                }
                            },
                        )
                    }
                    CloudField("验证码") {
                        TvTextField(smsCode, { smsCode = it }, "输入短信验证码", 390.dp, Modifier.memo("cd.code"), number = true)
                    }
                    Spacer(Modifier.height(TvSp.x12))
                    TvButton(
                        if (busy) "登录中…" else "验证并登录",
                        LpIcons.check,
                        primary = true,
                        modifier = Modifier.memo("cd.submit"),
                        onClick = {
                            if (busy) return@TvButton
                            busy = true; formErr = null
                            scope.launch {
                                runCatching {
                                    app.call(
                                        "clouddrive.loginSMS",
                                        args(
                                            "kind" to driver.kind,
                                            "session_id" to smsSessionId,
                                            "phone" to phone.trim(),
                                            "code" to smsCode.trim(),
                                        ),
                                    )
                                }.onSuccess {
                                    app.toast("已登录「${driver.name}」", ToastKind.Ok)
                                    app.refreshSession()
                                    onDone()
                                }.onFailure { e -> formErr = (e as? CoreException)?.advice ?: e.message ?: "登录失败" }
                                busy = false
                            }
                        },
                    )
                }
                "cookie" -> {
                    TvText("长 Cookie 建议直接用手机扫右侧伴侣二维码，在手机网页上粘贴提交。", t.meta, TvC.acc, maxLines = 2)
                    Spacer(Modifier.height(TvSp.x6))
                    CloudField("Cookie") {
                        TvTextField(cookie, { cookie = it }, "粘贴完整 Cookie / Authorization", 390.dp, Modifier.memo("cd.cookie", initial = true))
                    }
                    CloudField("备注名") {
                        TvTextField(accountName, { accountName = it }, "可选，自定义显示名称", 390.dp, Modifier.memo("cd.name"))
                    }
                    Spacer(Modifier.height(TvSp.x12))
                    TvButton(
                        if (busy) "验证中…" else "Cookie 登录",
                        LpIcons.check,
                        primary = true,
                        modifier = Modifier.memo("cd.submit"),
                        onClick = {
                            if (busy) return@TvButton
                            busy = true; formErr = null
                            scope.launch {
                                runCatching {
                                    app.call(
                                        "clouddrive.loginCookie",
                                        args("kind" to driver.kind, "cookie" to cookie.trim(), "name" to accountName.trim()),
                                    )
                                }.onSuccess {
                                    app.toast("已登录「${driver.name}」", ToastKind.Ok)
                                    app.refreshSession()
                                    onDone()
                                }.onFailure { e -> formErr = (e as? CoreException)?.advice ?: e.message ?: "Cookie 登录失败" }
                                busy = false
                            }
                        },
                    )
                }
                "token" -> {
                    TvText("可先在手机浏览器打开认证站点获取 refresh_token，再扫右侧伴侣二维码粘贴推送。", t.meta, TvC.acc, maxLines = 2)
                    Spacer(Modifier.height(TvSp.x6))
                    CloudField("Token") {
                        TvTextField(token, { token = it }, "粘贴 refresh_token", 390.dp, Modifier.memo("cd.token", initial = true))
                    }
                    CloudField("认证站点") {
                        TvTextField(authProxyBase, { authProxyBase = it }, "https://api.oplist.org", 390.dp, Modifier.memo("cd.proxy"))
                    }
                    CloudField("备注名") {
                        TvTextField(accountName, { accountName = it }, "可选，自定义显示名称", 390.dp, Modifier.memo("cd.name"))
                    }
                    Spacer(Modifier.height(TvSp.x12))
                    TvButton(
                        if (busy) "验证中…" else "Token 登录",
                        LpIcons.check,
                        primary = true,
                        modifier = Modifier.memo("cd.submit"),
                        onClick = {
                            if (busy) return@TvButton
                            busy = true; formErr = null
                            scope.launch {
                                runCatching {
                                    app.call(
                                        "clouddrive.loginToken",
                                        args(
                                            "kind" to driver.kind,
                                            "refresh_token" to token.trim(),
                                            "auth_proxy_base" to authProxyBase.trim(),
                                            "name" to accountName.trim(),
                                        ),
                                    )
                                }.onSuccess {
                                    app.toast("已登录「${driver.name}」", ToastKind.Ok)
                                    app.refreshSession()
                                    onDone()
                                }.onFailure { e -> formErr = (e as? CoreException)?.advice ?: e.message ?: "Token 登录失败" }
                                busy = false
                            }
                        },
                    )
                }
            }

            formErr?.let {
                Spacer(Modifier.height(TvSp.x8))
                TvText(it, t.meta, TvC.bad, maxLines = 3)
            }
        }
        Spacer(Modifier.width(TvSp.x24))
        Column(
            Modifier
                .weight(1f)
                .clip(TvR.lg)
                .background(TvC.surface1)
                .border(1.dp, TvC.line, TvR.lg)
                .padding(TvSp.x16),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(TvSp.x6)) {
                Icon(LpIcons.qr, null, Modifier.size(16.dp), tint = TvC.acc)
                TvText("手机伴侣快捷推送", t.body, TvC.fg, weight = TvW.semi)
            }
            Spacer(Modifier.height(TvSp.x4))
            TvText(
                "扫码在手机浏览器粘贴 Cookie / Token / 密码，自动同步到当前输入框或直接完成登录。",
                t.meta,
                TvC.fg2,
                maxLines = 3,
            )
            Spacer(Modifier.height(TvSp.x12))
            CompanionBlock(168.dp)
        }
    }
}

@Composable
private fun CloudField(label: String, input: @Composable () -> Unit) {
    Row(Modifier.padding(vertical = TvSp.x4), verticalAlignment = Alignment.CenterVertically) {
        TvText(label, tvType.meta, TvC.fg3, Modifier.width(92.dp))
        input()
    }
}

/**
 * 网盘多空间切换侧面板（如天翼/移动个人云与家庭云、阿里云盘资源盘/备份盘）。
 */
@Composable
fun BoxScope.CloudSpacePickerPanel(
    serverId: String,
    onClose: () -> Unit,
    onSwitched: () -> Unit = {},
) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    var spaces by remember { mutableStateOf<List<JsonObject>?>(null) }
    var err by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(serverId) {
        runCatching { app.call("clouddrive.listSpaces", args("server_id" to serverId)) }
            .onSuccess { res -> spaces = res.obj()?.get("spaces").arr().mapNotNull { it.obj() } }
            .onFailure { e -> err = (e as? CoreException)?.advice ?: e.message ?: "读取空间列表失败" }
    }

    TvSidePanel("切换存储空间", onClose) {
        when {
            err != null -> PanelItem("加载失败：$err", enabled = false)
            spaces == null -> PanelItem("正在加载空间列表…", enabled = false)
            spaces!!.isEmpty() -> PanelItem("该网盘只有一个默认空间", focused = true, onClick = onClose)
            else -> {
                PanelGroup("可用空间")
                spaces!!.forEachIndexed { idx, sp ->
                    val sid = sp.str("id") ?: return@forEachIndexed
                    val name = sp.str("name")?.takeIf { it.isNotBlank() } ?: sid
                    val type = sp.str("type")?.takeIf { it.isNotBlank() }
                    PanelItem(
                        name,
                        sub = type,
                        focused = idx == 0,
                        onClick = {
                            scope.launch {
                                runCatching {
                                    app.call("clouddrive.setSpace", args("server_id" to serverId, "space_id" to sid))
                                }.onSuccess {
                                    app.toast("已切换到「$name」", ToastKind.Ok)
                                    onClose()
                                    onSwitched()
                                }.onFailure { app.report(it) }
                            }
                        },
                    )
                }
            }
        }
    }
}
