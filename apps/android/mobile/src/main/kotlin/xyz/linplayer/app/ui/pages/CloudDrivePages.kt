package xyz.linplayer.app.ui.pages

import android.annotation.SuppressLint
import android.graphics.BitmapFactory
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.navigation.NavController
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.core.CoreException
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.data.strList
import xyz.linplayer.app.ui.Route
import xyz.linplayer.app.ui.switchTab
import xyz.linplayer.app.ui.components.Body
import xyz.linplayer.app.ui.components.BtnKind
import xyz.linplayer.app.ui.components.Dim2
import xyz.linplayer.app.ui.components.Dim3
import xyz.linplayer.app.ui.components.EmptyState
import xyz.linplayer.app.ui.components.Hairline
import xyz.linplayer.app.ui.components.LpButton
import xyz.linplayer.app.ui.components.LpField
import xyz.linplayer.app.ui.components.LpIconButton
import xyz.linplayer.app.ui.components.LpPill
import xyz.linplayer.app.ui.components.LpScaffold
import xyz.linplayer.app.ui.components.LpSheet
import xyz.linplayer.app.ui.components.LpTag
import xyz.linplayer.app.ui.components.OptRow
import xyz.linplayer.app.ui.components.PrimaryButton
import xyz.linplayer.app.ui.components.Skeleton
import xyz.linplayer.app.ui.components.lpGlass
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.ui.theme.Dim
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.Sp

private val CLOUD_DRIVE_KINDS = setOf(
    "openlist", "115", "quark", "uc", "aliyun", "baidu",
    "123pan", "cloud189", "cloud139", "thunder", "pikpak",
    "onedrive", "gdrive",
)

/** 是否为本地文件夹或网盘源（支持双模式视图与本地刮削）。 */
internal fun isLocalOrCloudKind(kind: String?): Boolean {
    val k = kind?.trim()?.lowercase().orEmpty()
    return k == "local" || k in CLOUD_DRIVE_KINDS
}

/** 是否为网盘源（不含本地文件夹）。 */
internal fun isCloudDriveKind(kind: String?): Boolean {
    val k = kind?.trim()?.lowercase().orEmpty()
    return k in CLOUD_DRIVE_KINDS
}

internal data class CloudDriverMeta(
    val kind: String,
    val name: String,
    val loginModes: List<String>,
    val qrClients: List<String>,
    val supportsSpaces: Boolean,
    val defaultSafeThreads: Int,
)

private data class WebCookieTarget(
    val loginUrl: String,
    val cookieUrls: List<String>,
    val requiredKeys: List<String>,
    val anyOfKeys: List<String> = emptyList(),
    val useDesktopUa: Boolean = false,
)

private fun webCookieTargetFor(kind: String): WebCookieTarget? = when (kind.lowercase()) {
    "baidu" -> WebCookieTarget(
        loginUrl = "https://pan.baidu.com",
        cookieUrls = listOf("https://pan.baidu.com", "https://baidu.com"),
        requiredKeys = listOf("BDUSS"),
    )
    "quark" -> WebCookieTarget(
        loginUrl = "https://pan.quark.cn",
        cookieUrls = listOf("https://pan.quark.cn", "https://drive-pc.quark.cn", "https://quark.cn"),
        requiredKeys = listOf("__puus"),
        useDesktopUa = true,
    )
    "uc" -> WebCookieTarget(
        loginUrl = "https://drive.uc.cn",
        cookieUrls = listOf("https://drive.uc.cn", "https://pc-api.uc.cn", "https://uc.cn"),
        requiredKeys = listOf("__puus"),
        useDesktopUa = true,
    )
    "115" -> WebCookieTarget(
        loginUrl = "https://115.com",
        cookieUrls = listOf("https://115.com", "https://webapi.115.com"),
        requiredKeys = listOf("UID", "CID", "SEID"),
        useDesktopUa = true,
    )
    "cloud189" -> WebCookieTarget(
        loginUrl = "https://cloud.189.cn",
        cookieUrls = listOf("https://cloud.189.cn", "https://e.189.cn"),
        requiredKeys = listOf("SSON"),
    )
    "cloud139" -> WebCookieTarget(
        loginUrl = "https://yun.139.com",
        cookieUrls = listOf("https://yun.139.com", "https://caiyun.139.com"),
        requiredKeys = emptyList(),
        anyOfKeys = listOf("ORCHES-C-TOKEN", "authorization", "SESSION"),
    )
    else -> null
}

private fun loginModeLabel(mode: String): String = when (mode.lowercase()) {
    "qr" -> "扫码登录"
    "password" -> "账号密码"
    "sms" -> "短信验证"
    "cookie" -> "Cookie"
    "token" -> "Token 授权"
    "anonymous" -> "匿名访问"
    else -> mode
}

private fun qrClientLabel(client: String): String = when (client.lowercase()) {
    "web" -> "网页端"
    "android" -> "Android"
    "tv" -> "TV 端"
    "alipaymini" -> "支付宝小程序"
    "wechatmini" -> "微信小程序"
    "linux" -> "Linux"
    "mac" -> "macOS"
    "windows" -> "Windows"
    else -> client
}

private fun decodeBase64Bitmap(raw: String?): ImageBitmap? {
    if (raw.isNullOrBlank()) return null
    return runCatching {
        val clean = raw.substringAfter("base64,", raw).trim()
        val bytes = Base64.decode(clean, Base64.DEFAULT)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
    }.getOrNull()
}

/**
 * 添加网盘页面（支持全部登录方式：扫码、账密、短信、Cookie + 内置 WebView 自动抓 Cookie、Token/api.oplist.org）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AddCloudDrivePage(nav: NavController) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()

    var loading by remember { mutableStateOf(true) }
    var drivers by remember { mutableStateOf<List<CloudDriverMeta>>(emptyList()) }
    var selected by remember { mutableStateOf<CloudDriverMeta?>(null) }
    var spacePickerFor by remember { mutableStateOf<Pair<String, String>?>(null) }

    LaunchedEffect(Unit) {
        loading = true
        val res = runCatching { app.call("clouddrive.listDrivers") }.getOrNull().obj()
        drivers = res?.get("drivers").arr().mapNotNull { el ->
            val o = el.obj() ?: return@mapNotNull null
            val kind = o.str("kind") ?: return@mapNotNull null
            CloudDriverMeta(
                kind = kind,
                name = o.str("name")?.takeIf { it.isNotBlank() } ?: kind,
                loginModes = o.strList("login_modes"),
                qrClients = o.strList("qr_clients"),
                supportsSpaces = o.bool("supports_spaces"),
                defaultSafeThreads = (o.long("default_safe_threads") ?: 2L).toInt().coerceIn(2, 12),
            )
        }
        loading = false
    }

    val enterPosterWall: () -> Unit = {
        nav.switchTab(Route.Home)
    }

    val onLoginSuccess: (CloudDriverMeta, JsonObject?) -> Unit = { driver, accountObj ->
        scope.launch {
            val serverId = accountObj.str("server_id")
            if (!serverId.isNullOrBlank()) {
                runCatching { app.call("account.setActiveServer", args("server_id" to serverId)) }
            }
            app.refreshSession()
            val accName = accountObj.str("name")?.takeIf { it.isNotBlank() } ?: driver.name
            app.toast("已添加「$accName」，正在进入专属海报墙", ToastKind.Ok)
            if (driver.supportsSpaces && !serverId.isNullOrBlank()) {
                spacePickerFor = serverId to accName
            } else {
                enterPosterWall()
            }
        }
    }

    LpScaffold(
        title = selected?.name ?: "添加网盘",
        subtitle = if (selected != null) "选择登录方式" else "原生网盘接入",
        onBack = {
            if (selected != null) selected = null else nav.popBackStack()
        },
    ) { pad ->
        when {
            loading -> Column(
                Modifier
                    .fillMaxSize()
                    .padding(pad)
                    .padding(Sp.x16),
                verticalArrangement = Arrangement.spacedBy(Sp.x10),
            ) {
                repeat(5) {
                    Skeleton(Modifier.fillMaxWidth().height(68.dp), LpRadius.card)
                }
            }

            drivers.isEmpty() -> EmptyState(
                title = "暂无可用网盘驱动",
                desc = "请检查核心服务是否就绪后重试。",
                icon = LpIcons.cloud,
            )

            selected == null -> Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(
                        start = Sp.x16,
                        top = Sp.x10,
                        end = Sp.x16,
                        bottom = pad.calculateBottomPadding() + Sp.x26,
                    ),
                verticalArrangement = Arrangement.spacedBy(Sp.x12),
            ) {
                Dim3("支持 ${drivers.size} 种主流网盘，登录后自动进入专属海报墙")
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                    verticalArrangement = Arrangement.spacedBy(Sp.x8),
                    maxItemsInEachRow = 2,
                ) {
                    drivers.forEach { d ->
                        CloudDriverCard(
                            driver = d,
                            modifier = Modifier.weight(1f),
                            onClick = { selected = d },
                        )
                    }
                    if (drivers.size % 2 == 1) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }

            else -> {
                val driver = selected!!
                CloudDriveLoginContent(
                    driver = driver,
                    pad = pad,
                    onSuccess = { acc -> onLoginSuccess(driver, acc) },
                )
            }
        }
    }

    spacePickerFor?.let { (sid, name) ->
        CloudSpacePickerSheet(
            serverId = sid,
            serverName = name,
            onDismiss = {
                spacePickerFor = null
                enterPosterWall()
            },
            onPicked = {
                spacePickerFor = null
                scope.launch {
                    app.refreshSession()
                    enterPosterWall()
                }
            },
        )
    }
}

@Composable
private fun CloudDriverCard(
    driver: CloudDriverMeta,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val c = Lp.colors
    Column(
        modifier = modifier
            .lpGlass(shape = RoundedCornerShape(LpRadius.card), alpha = 0.76f, border = true)
            .pressable(onClick)
            .padding(Sp.x12),
        verticalArrangement = Arrangement.spacedBy(Sp.x8),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(LpRadius.tag))
                    .background(c.s2),
                contentAlignment = Alignment.Center,
            ) {
                Icon(LpIcons.cloud, null, Modifier.size(19.dp), tint = c.fg)
            }
            Spacer(Modifier.width(Sp.x8))
            Text(
                text = driver.name,
                color = c.fg,
                style = Lp.type.body.copy(fontWeight = FontWeight.SemiBold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        val modeSummary = driver.loginModes.take(3).joinToString(" · ") { loginModeLabel(it) }
        Dim3(modeSummary.ifBlank { "点击配置" }, maxLines = 1)
        Row(horizontalArrangement = Arrangement.spacedBy(Sp.x6)) {
            if (driver.supportsSpaces) {
                LpTag("多空间")
            }
            LpTag("建议 ${driver.defaultSafeThreads} 线程")
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CloudDriveLoginContent(
    driver: CloudDriverMeta,
    pad: PaddingValues,
    onSuccess: (JsonObject?) -> Unit,
) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val c = Lp.colors

    val modes = remember(driver) {
        driver.loginModes.ifEmpty { listOf("password") }
    }
    var activeMode by remember(driver.kind) { mutableStateOf(modes.first()) }
    var busy by remember(driver.kind) { mutableStateOf(false) }
    var errorMsg by remember(driver.kind, activeMode) { mutableStateOf<String?>(null) }

    // QR state
    val defaultQrClients = remember(driver) {
        if (driver.qrClients.isNotEmpty()) driver.qrClients
        else if (driver.kind == "115") listOf("web", "android", "tv", "alipaymini")
        else emptyList()
    }
    var qrClient by remember(driver.kind) { mutableStateOf(defaultQrClients.firstOrNull().orEmpty()) }
    var qrSessionId by remember(driver.kind) { mutableStateOf<String?>(null) }
    var qrBitmap by remember(driver.kind) { mutableStateOf<ImageBitmap?>(null) }
    var qrTip by remember(driver.kind) { mutableStateOf<String?>(null) }
    var qrStatus by remember(driver.kind) { mutableStateOf("idle") }
    var qrRefreshTick by remember(driver.kind) { mutableIntStateOf(0) }

    // Password / Anonymous state
    var baseUrl by remember(driver.kind) { mutableStateOf("") }
    var username by remember(driver.kind) { mutableStateOf("") }
    var password by remember(driver.kind) { mutableStateOf("") }

    // SMS state
    var phone by remember(driver.kind) { mutableStateOf("") }
    var smsCode by remember(driver.kind) { mutableStateOf("") }
    var smsSessionId by remember(driver.kind) { mutableStateOf("") }
    var smsCooldown by remember(driver.kind) { mutableIntStateOf(0) }

    // Cookie state
    var cookieText by remember(driver.kind) { mutableStateOf("") }
    var cookieName by remember(driver.kind) { mutableStateOf("") }
    var showWebCookieCapture by remember(driver.kind) { mutableStateOf(false) }
    val webTarget = remember(driver.kind) { webCookieTargetFor(driver.kind) }

    // Token state
    var refreshToken by remember(driver.kind) { mutableStateOf("") }
    var authProxyBase by remember(driver.kind) { mutableStateOf("https://api.oplist.org") }
    var tokenName by remember(driver.kind) { mutableStateOf("") }

    // SMS cooldown ticker
    LaunchedEffect(smsCooldown) {
        if (smsCooldown <= 0) return@LaunchedEffect
        delay(1000)
        smsCooldown = (smsCooldown - 1).coerceAtLeast(0)
    }

    // Cancel QR session when leaving QR mode or leaving screen
    DisposableEffect(driver.kind, activeMode, qrSessionId) {
        val sid = qrSessionId
        onDispose {
            if (!sid.isNullOrBlank() && qrStatus != "confirmed") {
                app.bg.launch {
                    runCatching { app.call("clouddrive.cancelQR", args("session_id" to sid)) }
                }
            }
        }
    }

    // Start + poll QR session when in QR mode
    LaunchedEffect(driver.kind, activeMode, qrClient, qrRefreshTick) {
        if (activeMode != "qr") return@LaunchedEffect
        qrSessionId = null
        qrBitmap = null
        qrTip = null
        qrStatus = "loading"
        errorMsg = null

        val startRes = runCatching {
            val a = buildMap<String, Any> {
                put("kind", driver.kind)
                if (qrClient.isNotBlank()) put("qr_client", qrClient)
            }
            app.call("clouddrive.startQR", args(*a.toList().toTypedArray())).obj()
        }.onFailure { e ->
            qrStatus = "error"
            errorMsg = (e as? CoreException)?.advice ?: e.message ?: "获取二维码失败"
        }.getOrNull() ?: return@LaunchedEffect

        val sid = startRes.str("session_id")
        if (sid.isNullOrBlank()) {
            qrStatus = "error"
            errorMsg = "未返回有效的扫码会话"
            return@LaunchedEffect
        }
        qrSessionId = sid
        qrBitmap = decodeBase64Bitmap(startRes.str("qr_png_base64"))
        qrTip = startRes.str("tip")?.takeIf { it.isNotBlank() }
        qrStatus = "waiting"

        while (true) {
            delay(2000)
            val poll = runCatching {
                app.call("clouddrive.pollQR", args("session_id" to sid)).obj()
            }.getOrNull() ?: continue
            val st = poll.str("status").orEmpty()
            qrStatus = st.ifBlank { "waiting" }
            when (st) {
                "confirmed" -> {
                    onSuccess(poll["account"].obj())
                    return@LaunchedEffect
                }
                "expired" -> {
                    errorMsg = poll.str("message")?.takeIf { it.isNotBlank() } ?: "二维码已过期，请刷新"
                    return@LaunchedEffect
                }
                "error" -> {
                    errorMsg = poll.str("message")?.takeIf { it.isNotBlank() } ?: "扫码登录失败"
                    return@LaunchedEffect
                }
            }
        }
    }

    fun submitCookie(rawCookie: String) {
        val clean = rawCookie.trim()
        if (clean.isBlank()) {
            errorMsg = "请输入或提取 Cookie"
            return
        }
        busy = true
        errorMsg = null
        scope.launch {
            runCatching {
                val a = buildMap<String, Any> {
                    put("kind", driver.kind)
                    put("cookie", clean)
                    if (cookieName.isNotBlank()) put("name", cookieName.trim())
                }
                app.call("clouddrive.loginCookie", args(*a.toList().toTypedArray())).obj()
            }.onSuccess { res ->
                onSuccess(res?.get("account").obj())
            }.onFailure { e ->
                errorMsg = (e as? CoreException)?.advice ?: e.message ?: "Cookie 登录失败"
            }
            busy = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .imePadding()
            .padding(
                start = Sp.x16,
                top = Sp.x10,
                end = Sp.x16,
                bottom = pad.calculateBottomPadding() + Sp.x26,
            ),
        verticalArrangement = Arrangement.spacedBy(Sp.x12),
    ) {
        if (modes.size > 1) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                verticalArrangement = Arrangement.spacedBy(Sp.x8),
            ) {
                modes.forEach { m ->
                    LpPill(
                        text = loginModeLabel(m),
                        selected = activeMode == m,
                        onClick = { activeMode = m },
                    )
                }
            }
        }

        when (activeMode) {
            "qr" -> {
                if (defaultQrClients.isNotEmpty()) {
                    Dim3("登录端型（防互踢）")
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                        verticalArrangement = Arrangement.spacedBy(Sp.x8),
                    ) {
                        defaultQrClients.forEach { cl ->
                            LpPill(
                                text = qrClientLabel(cl),
                                selected = qrClient == cl,
                                onClick = { qrClient = cl },
                            )
                        }
                    }
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .lpGlass(shape = RoundedCornerShape(LpRadius.panel), alpha = 0.78f, border = true)
                        .padding(Sp.x20),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(Sp.x12),
                ) {
                    Box(
                        modifier = Modifier
                            .size(216.dp)
                            .clip(RoundedCornerShape(LpRadius.card))
                            .background(Color.White)
                            .padding(Sp.x10),
                        contentAlignment = Alignment.Center,
                    ) {
                        val bmp = qrBitmap
                        when {
                            qrStatus == "loading" -> CircularProgressIndicator(
                                modifier = Modifier.size(32.dp),
                                color = Color.Black,
                                strokeWidth = 2.5.dp,
                            )
                            bmp != null -> Image(
                                bitmap = bmp,
                                contentDescription = "登录二维码",
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Fit,
                            )
                            else -> Icon(LpIcons.qr, null, Modifier.size(64.dp), tint = Color.DarkGray)
                        }
                    }
                    val statusLabel = when (qrStatus) {
                        "loading" -> "正在获取二维码…"
                        "waiting" -> "请使用对应网盘 App 扫描二维码"
                        "scanned" -> "已扫码，请在 App 内确认登录"
                        "confirmed" -> "登录成功，正在保存…"
                        "expired" -> "二维码已过期"
                        "error" -> "获取或轮询二维码失败"
                        else -> ""
                    }
                    if (statusLabel.isNotBlank()) {
                        Text(
                            text = statusLabel,
                            color = if (qrStatus == "scanned") c.ok else c.fg,
                            style = Lp.type.body.copy(fontWeight = FontWeight.Medium),
                        )
                    }
                    qrTip?.let { Dim3(it) }
                    LpButton(
                        text = "刷新二维码",
                        onClick = { qrRefreshTick++ },
                        kind = BtnKind.Secondary,
                    )
                }
            }

            "password", "anonymous" -> {
                val isOpenList = driver.kind == "openlist"
                val isAnon = activeMode == "anonymous"
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .lpGlass(shape = RoundedCornerShape(LpRadius.panel), alpha = 0.78f, border = true)
                        .padding(Sp.x16),
                    verticalArrangement = Arrangement.spacedBy(Sp.x12),
                ) {
                    if (isOpenList || isAnon) {
                        LpField(
                            value = baseUrl,
                            onChange = { baseUrl = it },
                            placeholder = "https://your-openlist.example.com",
                            label = "服务器地址 (Base URL)",
                        )
                    }
                    if (!isAnon) {
                        LpField(
                            value = username,
                            onChange = { username = it },
                            placeholder = "手机号 / 邮箱 / 用户名",
                            label = "账号",
                        )
                        LpField(
                            value = password,
                            onChange = { password = it },
                            placeholder = "输入密码",
                            label = "密码",
                            password = true,
                        )
                    } else {
                        Dim3("以游客身份访问该 OpenList 站点（仅限公开目录）。")
                    }
                }
                PrimaryButton(
                    text = if (isAnon) "匿名连接" else "登录",
                    onClick = {
                        if ((isOpenList || isAnon) && baseUrl.isBlank()) {
                            errorMsg = "请填写服务器地址"
                            return@PrimaryButton
                        }
                        if (!isAnon && username.isBlank()) {
                            errorMsg = "请填写账号"
                            return@PrimaryButton
                        }
                        busy = true
                        errorMsg = null
                        scope.launch {
                            runCatching {
                                val a = buildMap<String, Any> {
                                    put("kind", driver.kind)
                                    if (baseUrl.isNotBlank()) put("base_url", baseUrl.trim())
                                    put("username", if (isAnon) "" else username.trim())
                                    put("password", if (isAnon) "" else password)
                                }
                                app.call("clouddrive.loginPassword", args(*a.toList().toTypedArray())).obj()
                            }.onSuccess { res ->
                                onSuccess(res?.get("account").obj())
                            }.onFailure { e ->
                                errorMsg = (e as? CoreException)?.advice ?: e.message ?: "登录失败"
                            }
                            busy = false
                        }
                    },
                    m = Modifier.fillMaxWidth(),
                    loading = busy,
                )
            }

            "sms" -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .lpGlass(shape = RoundedCornerShape(LpRadius.panel), alpha = 0.78f, border = true)
                        .padding(Sp.x16),
                    verticalArrangement = Arrangement.spacedBy(Sp.x12),
                ) {
                    LpField(
                        value = phone,
                        onChange = { phone = it },
                        placeholder = "输入手机号",
                        label = "手机号",
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        Box(Modifier.weight(1f)) {
                            LpField(
                                value = smsCode,
                                onChange = { smsCode = it },
                                placeholder = "6 位验证码",
                                label = "短信验证码",
                            )
                        }
                        LpButton(
                            text = if (smsCooldown > 0) "${smsCooldown}s" else "发送验证码",
                            onClick = {
                                if (phone.isBlank()) {
                                    errorMsg = "请先填写手机号"
                                    return@LpButton
                                }
                                busy = true
                                errorMsg = null
                                scope.launch {
                                    runCatching {
                                        app.call(
                                            "clouddrive.sendSMS",
                                            args("kind" to driver.kind, "phone" to phone.trim()),
                                        ).obj()
                                    }.onSuccess { res ->
                                        smsSessionId = res.str("session_id").orEmpty()
                                        smsCooldown = (res.long("cooldown_secs") ?: 60L).toInt().coerceAtLeast(30)
                                        app.toast("验证码已发送", ToastKind.Ok)
                                    }.onFailure { e ->
                                        errorMsg = (e as? CoreException)?.advice ?: e.message ?: "发送失败"
                                    }
                                    busy = false
                                }
                            },
                            enabled = smsCooldown <= 0 && !busy,
                            kind = BtnKind.Secondary,
                        )
                    }
                }
                PrimaryButton(
                    text = "短信登录",
                    onClick = {
                        if (phone.isBlank() || smsCode.isBlank()) {
                            errorMsg = "请填写手机号与验证码"
                            return@PrimaryButton
                        }
                        busy = true
                        errorMsg = null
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
                                ).obj()
                            }.onSuccess { res ->
                                onSuccess(res?.get("account").obj())
                            }.onFailure { e ->
                                errorMsg = (e as? CoreException)?.advice ?: e.message ?: "短信登录失败"
                            }
                            busy = false
                        }
                    },
                    m = Modifier.fillMaxWidth(),
                    loading = busy,
                )
            }

            "cookie" -> {
                if (webTarget != null) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .lpGlass(shape = RoundedCornerShape(LpRadius.panel), alpha = 0.78f, border = true)
                            .padding(Sp.x16),
                        verticalArrangement = Arrangement.spacedBy(Sp.x10),
                    ) {
                        Body("推荐：内置网页登录自动提取 Cookie")
                        Dim3("在内置浏览器中完成网页登录后，将自动识别关键凭据并清空浏览器缓存，无需手动抓包。")
                        PrimaryButton(
                            text = "网页登录（自动提取）",
                            onClick = { showWebCookieCapture = true },
                            m = Modifier.fillMaxWidth(),
                            enabled = !busy,
                        )
                    }
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .lpGlass(shape = RoundedCornerShape(LpRadius.panel), alpha = 0.78f, border = true)
                        .padding(Sp.x16),
                    verticalArrangement = Arrangement.spacedBy(Sp.x12),
                ) {
                    Dim2("或手动粘贴 Cookie")
                    LpField(
                        value = cookieText,
                        onChange = { cookieText = it },
                        placeholder = "粘贴完整 Cookie 或 Authorization",
                        label = "Cookie",
                        lines = 3,
                    )
                    LpField(
                        value = cookieName,
                        onChange = { cookieName = it },
                        placeholder = "可选，例如：我的${driver.name}",
                        label = "显示名称（可选）",
                    )
                }
                LpButton(
                    text = if (busy) "正在验证…" else "使用手动 Cookie 登录",
                    onClick = { submitCookie(cookieText) },
                    m = Modifier.fillMaxWidth(),
                    kind = if (webTarget != null) BtnKind.Secondary else BtnKind.Primary,
                    enabled = !busy,
                )
            }

            "token" -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .lpGlass(shape = RoundedCornerShape(LpRadius.panel), alpha = 0.78f, border = true)
                        .padding(Sp.x16),
                    verticalArrangement = Arrangement.spacedBy(Sp.x12),
                ) {
                    Dim3("支持粘贴 refresh_token，或通过 OpenList 认证站点（默认 api.oplist.org）获取后填入。")
                    LpField(
                        value = refreshToken,
                        onChange = { refreshToken = it },
                        placeholder = "粘贴 refresh_token",
                        label = "Refresh Token",
                        lines = 3,
                    )
                    LpField(
                        value = authProxyBase,
                        onChange = { authProxyBase = it },
                        placeholder = "https://api.oplist.org",
                        label = "认证中转站点（可选）",
                    )
                    LpField(
                        value = tokenName,
                        onChange = { tokenName = it },
                        placeholder = "可选显示名称",
                        label = "显示名称（可选）",
                    )
                }
                PrimaryButton(
                    text = "Token 登录",
                    onClick = {
                        if (refreshToken.isBlank()) {
                            errorMsg = "请填写 Refresh Token"
                            return@PrimaryButton
                        }
                        busy = true
                        errorMsg = null
                        scope.launch {
                            runCatching {
                                val a = buildMap<String, Any> {
                                    put("kind", driver.kind)
                                    put("refresh_token", refreshToken.trim())
                                    if (authProxyBase.isNotBlank()) put("auth_proxy_base", authProxyBase.trim())
                                    if (tokenName.isNotBlank()) put("name", tokenName.trim())
                                }
                                app.call("clouddrive.loginToken", args(*a.toList().toTypedArray())).obj()
                            }.onSuccess { res ->
                                onSuccess(res?.get("account").obj())
                            }.onFailure { e ->
                                errorMsg = (e as? CoreException)?.advice ?: e.message ?: "Token 登录失败"
                            }
                            busy = false
                        }
                    },
                    m = Modifier.fillMaxWidth(),
                    loading = busy,
                )
            }
        }

        errorMsg?.let { msg ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(LpRadius.card))
                    .background(c.badDim)
                    .border(Dim.hairline, c.bad.copy(alpha = 0.45f), RoundedCornerShape(LpRadius.card))
                    .padding(horizontal = Sp.x12, vertical = Sp.x10),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Sp.x8),
            ) {
                Icon(LpIcons.info, null, Modifier.size(16.dp), tint = c.bad)
                Text(
                    text = msg,
                    color = c.bad,
                    style = Lp.type.meta,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }

    if (showWebCookieCapture && webTarget != null) {
        WebViewCookieCaptureDialog(
            title = "${driver.name} 网页登录",
            target = webTarget,
            onDismiss = { showWebCookieCapture = false },
            onCaptured = { captured ->
                showWebCookieCapture = false
                cookieText = captured
                submitCookie(captured)
            },
        )
    }
}

/**
 * 原生 Android WebView 自动抓 Cookie 对话框（CLOUD-DRIVE-SPEC §5.2）：
 * - 打开网盘登录页，监听页面加载/进度并轮询 `CookieManager.getInstance().getCookie(url)`；
 * - 检测到目标关键键（如 BDUSS / __puus / UID+CID+SEID / SSON）后自动提取，
 *   立即清理 WebView Cookie 与缓存并回调 `clouddrive.loginCookie`。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun WebViewCookieCaptureDialog(
    title: String,
    target: WebCookieTarget,
    onDismiss: () -> Unit,
    onCaptured: (String) -> Unit,
) {
    val c = Lp.colors
    var progress by remember { mutableIntStateOf(0) }
    var currentUrl by remember { mutableStateOf(target.loginUrl) }
    var statusTip by remember { mutableStateOf("登录完成后将自动识别关键凭据") }
    var capturedOnce by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    fun collectCookieString(extraUrl: String?): String {
        val cm = CookieManager.getInstance()
        cm.flush()
        val merged = linkedMapOf<String, String>()
        val urls = buildList {
            if (!extraUrl.isNullOrBlank()) add(extraUrl)
            addAll(target.cookieUrls)
        }.distinct()
        for (u in urls) {
            val raw = runCatching { cm.getCookie(u) }.getOrNull().orEmpty()
            if (raw.isBlank()) continue
            raw.split(';').forEach { pair ->
                val idx = pair.indexOf('=')
                if (idx > 0) {
                    val k = pair.substring(0, idx).trim()
                    val v = pair.substring(idx + 1).trim()
                    if (k.isNotEmpty() && v.isNotEmpty()) merged[k] = v
                }
            }
        }
        return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    fun hasRequiredAuthKeys(cookieStr: String): Boolean {
        if (cookieStr.isBlank()) return false
        val keys = cookieStr.split(';').mapNotNull {
            val idx = it.indexOf('=')
            if (idx > 0) it.substring(0, idx).trim() else null
        }.toSet()
        val reqOk = target.requiredKeys.all { req -> keys.any { it.equals(req, ignoreCase = true) } }
        val anyOk = target.anyOfKeys.isEmpty() || target.anyOfKeys.any { k ->
            keys.any { it.equals(k, ignoreCase = true) }
        }
        return reqOk && anyOk
    }

    fun cleanupWebView() {
        runCatching {
            val cm = CookieManager.getInstance()
            cm.removeAllCookies(null)
            cm.flush()
        }
        runCatching { WebStorage.getInstance().deleteAllData() }
        runCatching {
            webViewRef?.apply {
                stopLoading()
                clearCache(true)
                clearHistory()
                clearFormData()
            }
        }
    }

    fun tryAutoExtract(url: String?, force: Boolean = false) {
        if (capturedOnce) return
        val ck = collectCookieString(url)
        if (ck.isNotBlank() && (force || hasRequiredAuthKeys(ck))) {
            capturedOnce = true
            statusTip = "已提取凭据，正在验证…"
            cleanupWebView()
            onCaptured(ck)
        } else if (force) {
            statusTip = "暂未检测到登录 Cookie，请先在网页中完成登录"
        }
    }

    LaunchedEffect(Unit) {
        while (!capturedOnce) {
            delay(1500)
            tryAutoExtract(currentUrl, force = false)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            cleanupWebView()
            runCatching { webViewRef?.destroy() }
            webViewRef = null
        }
    }

    Dialog(
        onDismissRequest = {
            cleanupWebView()
            onDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(c.bg),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Sp.x12, vertical = Sp.x10),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Sp.x8),
            ) {
                LpIconButton(LpIcons.close, "关闭") {
                    cleanupWebView()
                    onDismiss()
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        text = title,
                        color = c.fg,
                        style = Lp.type.body.copy(fontWeight = FontWeight.SemiBold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = statusTip,
                        color = c.fg3,
                        style = Lp.type.meta,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                LpButton(
                    text = "立即提取",
                    onClick = { tryAutoExtract(currentUrl, force = true) },
                    kind = BtnKind.Secondary,
                )
            }
            if (progress in 1..99) {
                LinearProgressIndicator(
                    progress = { progress / 100f },
                    modifier = Modifier.fillMaxWidth().height(2.dp),
                    color = c.fg,
                    trackColor = c.s2,
                )
            }
            AndroidView(
                modifier = Modifier.fillMaxWidth().weight(1f),
                factory = { ctx ->
                    WebView(ctx).apply {
                        webViewRef = this
                        val cm = CookieManager.getInstance()
                        cm.setAcceptCookie(true)
                        cm.setAcceptThirdPartyCookies(this, true)
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.databaseEnabled = true
                        settings.useWideViewPort = true
                        settings.loadWithOverviewMode = true
                        if (target.useDesktopUa) {
                            settings.userAgentString =
                                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
                        }
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?,
                            ): Boolean {
                                val u = request?.url?.toString()
                                if (!u.isNullOrBlank()) {
                                    currentUrl = u
                                    tryAutoExtract(u, force = false)
                                }
                                return false
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                if (!url.isNullOrBlank()) currentUrl = url
                                tryAutoExtract(url, force = false)
                            }
                        }
                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                progress = newProgress
                                if (newProgress >= 80) {
                                    tryAutoExtract(view?.url ?: currentUrl, force = false)
                                }
                            }
                        }
                        loadUrl(target.loginUrl)
                    }
                },
            )
        }
    }
}

/**
 * 网盘多空间选择抽屉（例如天翼/移动的个人云与家庭云、阿里云盘资源盘/备份盘）。
 */
@Composable
fun CloudSpacePickerSheet(
    serverId: String,
    serverName: String,
    onDismiss: () -> Unit,
    onPicked: () -> Unit = {},
) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val c = Lp.colors

    data class SpaceItem(val id: String, val name: String, val type: String)

    var loading by remember { mutableStateOf(true) }
    var spaces by remember { mutableStateOf<List<SpaceItem>>(emptyList()) }
    var err by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(serverId) {
        loading = true
        err = null
        runCatching {
            app.call("clouddrive.listSpaces", args("server_id" to serverId)).obj()
        }.onSuccess { res ->
            spaces = res?.get("spaces").arr().mapNotNull { el ->
                val o = el.obj() ?: return@mapNotNull null
                val id = o.str("id") ?: return@mapNotNull null
                SpaceItem(
                    id = id,
                    name = o.str("name")?.takeIf { it.isNotBlank() } ?: id,
                    type = o.str("type").orEmpty(),
                )
            }
        }.onFailure { e ->
            err = (e as? CoreException)?.advice ?: e.message ?: "获取空间列表失败"
        }
        loading = false
    }

    LpSheet(onDismiss = onDismiss, title = "$serverName · 选择空间") {
        when {
            loading -> Column(verticalArrangement = Arrangement.spacedBy(Sp.x8)) {
                repeat(3) { Skeleton(Modifier.fillMaxWidth().height(48.dp), LpRadius.card) }
            }
            err != null -> {
                Text(err!!, color = c.bad, style = Lp.type.meta)
                Spacer(Modifier.height(Sp.x12))
            }
            spaces.isEmpty() -> {
                Dim3("该网盘没有可切换的空间。")
                Spacer(Modifier.height(Sp.x12))
            }
            else -> {
                val shape = RoundedCornerShape(LpRadius.card)
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .background(c.s2)
                        .border(Dim.hairline, c.line, shape),
                ) {
                    spaces.forEachIndexed { idx, sp ->
                        if (idx > 0) Hairline(Modifier.padding(start = Sp.x16))
                        OptRow(
                            label = sp.name,
                            sub = sp.type.takeIf { it.isNotBlank() },
                            onClick = {
                                scope.launch {
                                    runCatching {
                                        app.call(
                                            "clouddrive.setSpace",
                                            args("server_id" to serverId, "space_id" to sp.id),
                                        )
                                    }.onSuccess {
                                        app.toast("已切换到「${sp.name}」", ToastKind.Ok)
                                        onPicked()
                                    }.onFailure { app.report(it) }
                                }
                            },
                        )
                    }
                }
                Spacer(Modifier.height(Sp.x8))
            }
        }
    }
}
