package xyz.linplayer.app.ui.pages

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.MainActivity
import xyz.linplayer.app.core.CoreException
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.UhdAuthPending
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.ui.components.BtnKind
import xyz.linplayer.app.ui.components.Dim2
import xyz.linplayer.app.ui.components.Dim3
import xyz.linplayer.app.ui.components.H1
import xyz.linplayer.app.ui.components.LpButton
import xyz.linplayer.app.ui.components.LpDialog
import xyz.linplayer.app.ui.components.LpField
import xyz.linplayer.app.ui.components.LpPill
import xyz.linplayer.app.ui.components.LpScaffold
import xyz.linplayer.app.ui.components.PrimaryButton
import xyz.linplayer.app.ui.components.UhdBrandIcon
import xyz.linplayer.app.ui.components.lpGlass
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.ui.theme.LocalMotionScale
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpDuration
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.LpSpring
import xyz.linplayer.app.ui.theme.Sp
import xyz.linplayer.app.ui.theme.lpTween

/**
 * 首登闸口 / 添加服务器（Monochrome Gallery）：
 * - 无边框 `s1` 输入框，顶部弹簧分段切换（手动输入 / 批量导入），全宽主按钮 `PrimaryButton`。
 * - 完整保留 Emby 登录、测试连接、批量解析导入（`account.batchParse` / `account.batchAddServers`）、
 *   插件表单（`source.formSchema`）与真机自检入口。
 */
@Composable
fun GatePage(
    onDone: suspend () -> Unit,
    embedded: Boolean = false,
    onBrowseLocal: (() -> Unit)? = null,
    onAddCloudDrive: (() -> Unit)? = null,
    initialMode: Int = 0,
) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val ctx = LocalContext.current

    // 0 = 手动输入, 1 = 批量导入, 2 = UHD
    var mode by remember { mutableIntStateOf(initialMode.coerceIn(0, 2)) }

    // 手动输入状态
    var server by remember { mutableStateOf("") }
    var path by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var hint by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<Pair<String, String>?>(null) }
    var selfCheckLogin by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }

    // 批量导入状态
    var batchText by remember { mutableStateOf("") }
    var batchUser by remember { mutableStateOf("") }
    var batchPass by remember { mutableStateOf("") }
    var parsedBlocks by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var batchHint by remember { mutableStateOf<String?>(null) }
    var batchBusy by remember { mutableStateOf(false) }

    // UHD 原生登录状态：0 = 账号密码, 1 = 授权码登录, 2 = 浏览器一键授权
    var uhdSubMode by remember { mutableIntStateOf(0) }
    var uhdServer by remember { mutableStateOf("https://www.uhdnow.com") }
    var uhdUser by remember { mutableStateOf("") }
    var uhdPass by remember { mutableStateOf("") }
    var uhdCode by remember { mutableStateOf("") }
    var uhdName by remember { mutableStateOf("") }
    var uhdHint by remember { mutableStateOf<String?>(null) }
    var uhdBusy by remember { mutableStateOf(false) }

    // 插件服务器类型
    var pluginForms by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var kind by remember { mutableStateOf<JsonObject?>(null) }
    val pluginValues = remember { mutableStateMapOf<String, String>() }
    var fileTarget by remember { mutableStateOf<String?>(null) }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val k = fileTarget
        if (uri != null && k != null) {
            val text = runCatching {
                ctx.contentResolver.openInputStream(uri)!!.use { i ->
                    val cap = 4 * 1024 * 1024
                    val buf = ByteArray(cap + 1)
                    var n = 0
                    while (n < buf.size) {
                        val r = i.read(buf, n, buf.size - n)
                        if (r < 0) break
                        n += r
                    }
                    if (n > cap) null else String(buf, 0, n)
                }
            }.getOrNull()
            if (text == null) app.toast("这个文件读不出来，或者太大了", ToastKind.Error)
            else pluginValues[k] = text
        }
    }
    var flow by remember { mutableStateOf<Map<String, String>?>(null) }

    LaunchedEffect(Unit) {
        pluginForms = runCatching { app.call("source.formSchema") }.getOrNull()
            .arr().mapNotNull { it.obj() }.filter { it.str("kind") == "plugin" }
    }

    LaunchedEffect(Unit) {
        if (mode == 0) runCatching { focus.requestFocus() }
    }

    LaunchedEffect(Unit) {
        val sc = MainActivity.SelfCheck.login ?: return@LaunchedEffect
        MainActivity.SelfCheck.login = null
        val parts = sc.split("|")
        server = parts.getOrElse(0) { "" }
        user = parts.getOrElse(1) { "" }
        pass = parts.getOrElse(2) { "" }
        selfCheckLogin = true
    }

    fun runManual(block: suspend () -> Unit) {
        busy = true
        scope.launch {
            try {
                block()
            } catch (e: CoreException) {
                hint = e.advice
            } catch (e: Throwable) {
                hint = e.message
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(selfCheckLogin) {
        if (!selfCheckLogin) return@LaunchedEffect
        selfCheckLogin = false
        busy = true
        try {
            val finalServer = composeServerUrl(server, path)
            val normPath = normalizeServerPath(path)
            app.call(
                "emby.login",
                JsonObject(
                    buildMap {
                        put("server", JsonPrimitive(finalServer))
                        if (normPath.isNotEmpty()) put("path", JsonPrimitive(normPath))
                        put("username", JsonPrimitive(user))
                        put("password", JsonPrimitive(pass))
                        put("device_id", JsonPrimitive(app.deviceId()))
                    }
                ),
            )
            onDone()
        } catch (e: Throwable) {
            hint = (e as? CoreException)?.advice ?: e.message
        } finally {
            busy = false
        }
    }

    fun runUhd(block: suspend () -> Unit) {
        uhdBusy = true
        uhdHint = null
        scope.launch {
            try {
                block()
            } catch (e: CoreException) {
                uhdHint = e.advice
            } catch (e: Throwable) {
                uhdHint = e.message
            } finally {
                uhdBusy = false
            }
        }
    }

    suspend fun openUhdAuthorize(savePending: Boolean) {
        val base = withScheme(uhdServer.trim().ifBlank { "https://www.uhdnow.com" })
        val res = app.call(
            "uhd.buildAuthorizeUrl",
            args(
                "server" to base,
                "callback" to "uhdnow://linplayer/auth",
                "client" to "LinPlayer",
            ),
        ).obj()
        val authUrl = res.str("url")
        val state = res.str("state").orEmpty()
        if (authUrl.isNullOrBlank()) {
            uhdHint = "未能生成授权地址，请检查站点地址。"
            return
        }
        if (savePending) {
            UhdAuthPending.server = base
            UhdAuthPending.state = state
        }
        runCatching {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(authUrl)))
        }.onSuccess {
            uhdHint = if (savePending) {
                "已打开浏览器，完成授权后将自动返回 LinPlayer。"
            } else {
                "已打开浏览器，请登录并复制 8 位授权码回填到上方输入框。"
            }
        }.onFailure {
            uhdHint = "无法打开系统浏览器：${it.message}"
        }
    }

    val body = @Composable {
        Column(Modifier.fillMaxWidth().imePadding()) {
            H1("连接到你的媒体服务器")
            Spacer(Modifier.height(Sp.x6))
            Dim2(
                when (mode) {
                    0 -> "填写服务器地址与账号即可登录，也可以先测试连通性。"
                    1 -> "粘贴分享文本或线路清单，自动解析并逐条测通导入。"
                    else -> "支持账号密码、授权码与浏览器一键授权，自动同步线路与官方弹幕源。"
                }
            )
            Spacer(Modifier.height(Sp.x20))

            // 手动输入 / 批量导入 / UHD 弹簧分段切换
            SpringSegmentedToggle(
                options = listOf("手动输入", "批量导入", "UHD"),
                selectedIndex = mode,
                onSelect = {
                    mode = it
                    hint = null
                    batchHint = null
                    uhdHint = null
                },
            )

            Spacer(Modifier.height(Sp.x20))

            val contentAnim = lpTween<Float>(LpDuration.fast)
            AnimatedContent(
                targetState = mode,
                transitionSpec = { fadeIn(contentAnim) togetherWith fadeOut(contentAnim) },
                label = "gateMode",
            ) { currentMode ->
                if (currentMode == 0) {
                    Column(Modifier.fillMaxWidth()) {
                        if (pluginForms.isNotEmpty()) {
                            Row(
                                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                            ) {
                                LpPill("Emby", selected = kind == null, onClick = { kind = null })
                                pluginForms.forEach { f ->
                                    LpPill(
                                        text = f.str("label") ?: "",
                                        selected = kind == f,
                                        onClick = { kind = f; pluginValues.clear() },
                                    )
                                }
                            }
                            Spacer(Modifier.height(Sp.x16))
                        }

                        val pk = kind
                        if (pk != null) {
                            Dim3("由插件「${pk.str("plugin_name") ?: ""}」提供")
                            Spacer(Modifier.height(Sp.x12))
                            pk["fields"].arr().mapNotNull { it.obj() }.forEach { f ->
                                val key = f.str("key") ?: return@forEach
                                LpField(
                                    value = pluginValues[key] ?: "",
                                    onChange = { pluginValues[key] = it },
                                    placeholder = f.str("placeholder") ?: "",
                                    label = f.str("label"),
                                    password = f.str("type") == "password",
                                    lines = if (f.bool("multiline")) 5 else 1,
                                )
                                if (f.bool("multiline")) {
                                    Spacer(Modifier.height(Sp.x6))
                                    LpButton(
                                        "从文件读入",
                                        { fileTarget = key; pickFile.launch(arrayOf("*/*")) },
                                        kind = BtnKind.Ghost,
                                    )
                                }
                                Spacer(Modifier.height(Sp.x12))
                            }
                            hint?.let {
                                Dim2(it)
                                Spacer(Modifier.height(Sp.x12))
                            }
                            PrimaryButton(
                                text = "添加",
                                onClick = { keyboard?.hide(); flow = pluginValues.toMap() },
                                m = Modifier.fillMaxWidth(),
                            )
                        } else {
                            LpField(
                                value = server,
                                onChange = { server = it },
                                placeholder = "https://example.com:8096",
                                m = Modifier.focusRequester(focus),
                                label = "服务器地址",
                            )
                            Spacer(Modifier.height(Sp.x12))
                            LpField(
                                value = path,
                                onChange = { path = it },
                                placeholder = "/emby（反代子路径，可留空）",
                                label = "路径（可选）",
                            )
                            val previewUrl = remember(server, path) { composeServerUrl(server, path) }
                            if (path.isNotBlank() && previewUrl.isNotEmpty()) {
                                Spacer(Modifier.height(Sp.x6))
                                Text(
                                    text = "实际地址：$previewUrl",
                                    color = Lp.colors.fg3,
                                    style = Lp.type.meta,
                                )
                            }
                            Spacer(Modifier.height(Sp.x12))
                            LpField(
                                value = user,
                                onChange = { user = it },
                                placeholder = "用户名",
                                label = "用户名",
                            )
                            Spacer(Modifier.height(Sp.x12))
                            LpField(
                                value = pass,
                                onChange = { pass = it },
                                placeholder = "密码",
                                password = true,
                                label = "密码",
                            )
                            hint?.let {
                                Spacer(Modifier.height(Sp.x12))
                                Text(it, color = Lp.colors.fg2, style = Lp.type.meta)
                            }
                            Spacer(Modifier.height(Sp.x20))
                            PrimaryButton(
                                text = "登录",
                                onClick = {
                                    keyboard?.hide()
                                    runManual {
                                        val finalServer = composeServerUrl(server, path)
                                        val normPath = normalizeServerPath(path)
                                        app.call(
                                            "emby.login",
                                            JsonObject(
                                                buildMap {
                                                    put("server", JsonPrimitive(finalServer))
                                                    if (normPath.isNotEmpty()) put("path", JsonPrimitive(normPath))
                                                    put("username", JsonPrimitive(user))
                                                    put("password", JsonPrimitive(pass))
                                                    put("device_id", JsonPrimitive(app.deviceId()))
                                                }
                                            ),
                                        )
                                        onDone()
                                    }
                                },
                                m = Modifier.fillMaxWidth(),
                                loading = busy,
                            )
                            Spacer(Modifier.height(Sp.x10))
                            LpButton(
                                text = "测试连接",
                                onClick = {
                                    keyboard?.hide()
                                    busy = true
                                    scope.launch {
                                        try {
                                            val finalServer = composeServerUrl(server, path)
                                            val normPath = normalizeServerPath(path)
                                            val d = app.call(
                                                "account.testConnection",
                                                JsonObject(
                                                    buildMap {
                                                        put("server", JsonPrimitive(finalServer))
                                                        if (normPath.isNotEmpty()) put("path", JsonPrimitive(normPath))
                                                        put("username", JsonPrimitive(user))
                                                        put("password", JsonPrimitive(pass))
                                                    }
                                                ),
                                            ).obj()
                                            val who = d.str("user_name").orEmpty()
                                            val head = "${d.str("name").orEmpty()} · 版本 ${d.str("version").orEmpty()}"
                                            val tail = if (who.isNotEmpty()) "已用「$who」登录成功。"
                                            else "（没填账号，只验了地址通不通）"
                                            hint = "连上了：$head $tail"
                                            report = "连接成功" to (head + "\n" + tail)
                                        } catch (e: CoreException) {
                                            hint = e.advice
                                            report = "连不上" to e.advice
                                        } catch (e: Throwable) {
                                            hint = e.message
                                            report = "连不上" to (e.message ?: "不知道为什么")
                                        } finally {
                                            busy = false
                                        }
                                    }
                                },
                                m = Modifier.fillMaxWidth(),
                                kind = BtnKind.Secondary,
                                loading = busy,
                            )
                        }
                    }
                } else if (currentMode == 1) {
                    // 批量导入模式
                    Column(Modifier.fillMaxWidth()) {
                        LpField(
                            value = batchText,
                            onChange = {
                                batchText = it
                                parsedBlocks = emptyList()
                                batchHint = null
                            },
                            placeholder = "粘贴包含服务器地址、线路与账号的分享文本…",
                            label = "分享文本",
                            lines = 5,
                        )
                        Spacer(Modifier.height(Sp.x12))
                        Row(horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
                            LpField(
                                value = batchUser,
                                onChange = { batchUser = it },
                                placeholder = "默认用户名（可选）",
                                m = Modifier.weight(1f),
                                label = "备用用户名",
                            )
                            LpField(
                                value = batchPass,
                                onChange = { batchPass = it },
                                placeholder = "默认密码（可选）",
                                m = Modifier.weight(1f),
                                password = true,
                                label = "备用密码",
                            )
                        }
                        if (parsedBlocks.isNotEmpty()) {
                            Spacer(Modifier.height(Sp.x12))
                            Column(
                                Modifier.fillMaxWidth()
                                    .lpGlass(shape = RoundedCornerShape(LpRadius.panel), alpha = 0.78f, border = true)
                                    .padding(Sp.x12),
                                verticalArrangement = Arrangement.spacedBy(Sp.x4),
                            ) {
                                Text(
                                    text = "已识别 ${parsedBlocks.size} 组服务器配置",
                                    color = Lp.colors.ok,
                                    style = Lp.type.metaNum.copy(fontWeight = FontWeight.Medium),
                                )
                                parsedBlocks.take(4).forEachIndexed { idx, b ->
                                    val lineCnt = b["lines"].arr().size
                                    val u = b.str("username")?.takeIf { it.isNotBlank() } ?: batchUser.ifBlank { "未指定用户" }
                                    Text(
                                        text = "${idx + 1}. $u · $lineCnt 条线路",
                                        color = Lp.colors.fg2,
                                        style = Lp.type.metaNum,
                                    )
                                }
                                if (parsedBlocks.size > 4) {
                                    Dim3("另有 ${parsedBlocks.size - 4} 组…")
                                }
                            }
                        }
                        batchHint?.let {
                            Spacer(Modifier.height(Sp.x12))
                            Text(it, color = Lp.colors.fg2, style = Lp.type.meta)
                        }
                        Spacer(Modifier.height(Sp.x20))
                        PrimaryButton(
                            text = if (batchBusy) "正在导入…" else "批量导入",
                            onClick = {
                                keyboard?.hide()
                                val rawText = batchText.trim()
                                if (rawText.isEmpty()) {
                                    batchHint = "请先粘贴服务器分享文本。"
                                    return@PrimaryButton
                                }
                                batchBusy = true
                                batchHint = null
                                scope.launch {
                                    try {
                                        val blocks = parsedBlocks.ifEmpty {
                                            app.call("account.batchParse", args("text" to rawText))
                                                .arr().mapNotNull { it.obj() }
                                        }
                                        if (blocks.isEmpty()) {
                                            batchHint = "未能从文本中识别出有效的服务器线路。"
                                            return@launch
                                        }
                                        parsedBlocks = blocks
                                        val res = app.call(
                                            "account.batchAddServers",
                                            JsonObject(
                                                mapOf(
                                                    "blocks" to JsonArray(blocks),
                                                    "fallback_username" to JsonPrimitive(batchUser.trim()),
                                                    "fallback_password" to JsonPrimitive(batchPass),
                                                )
                                            ),
                                        ).arr().mapNotNull { it.obj() }
                                        val okCnt = res.count { !it.str("server_id").isNullOrEmpty() }
                                        val failLines = res.mapNotNull { r ->
                                            val err = r.str("error") ?: return@mapNotNull null
                                            val nm = r.str("name") ?: "服务器"
                                            "$nm：$err"
                                        }
                                        if (okCnt > 0) {
                                            app.toast("成功导入 $okCnt 台服务器", ToastKind.Ok)
                                            if (failLines.isNotEmpty()) {
                                                report = "部分导入完成（成功 $okCnt 台）" to failLines.joinToString("\n")
                                            }
                                            onDone()
                                        } else {
                                            val msg = failLines.joinToString("\n").ifEmpty { "所有服务器均无法连接" }
                                            batchHint = msg
                                            report = "导入失败" to msg
                                        }
                                    } catch (e: CoreException) {
                                        batchHint = e.advice
                                    } catch (e: Throwable) {
                                        batchHint = e.message
                                    } finally {
                                        batchBusy = false
                                    }
                                }
                            },
                            m = Modifier.fillMaxWidth(),
                            loading = batchBusy,
                        )
                        Spacer(Modifier.height(Sp.x10))
                        LpButton(
                            text = "预解析核对",
                            onClick = {
                                keyboard?.hide()
                                val rawText = batchText.trim()
                                if (rawText.isEmpty()) {
                                    batchHint = "请先粘贴服务器分享文本。"
                                    return@LpButton
                                }
                                batchBusy = true
                                batchHint = null
                                scope.launch {
                                    try {
                                        val blocks = app.call("account.batchParse", args("text" to rawText))
                                            .arr().mapNotNull { it.obj() }
                                        parsedBlocks = blocks
                                        if (blocks.isEmpty()) {
                                            batchHint = "未能识别出服务器线路，请检查格式。"
                                        }
                                    } catch (e: Throwable) {
                                        batchHint = (e as? CoreException)?.advice ?: e.message
                                    } finally {
                                        batchBusy = false
                                    }
                                }
                            },
                            m = Modifier.fillMaxWidth(),
                            kind = BtnKind.Secondary,
                            loading = batchBusy,
                        )
                    }
                } else {
                    // UHD 原生登录模式
                    Column(Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .lpGlass(shape = RoundedCornerShape(LpRadius.panel), alpha = 0.78f, border = true)
                                .padding(horizontal = Sp.x16, vertical = Sp.x12),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            UhdBrandIcon(size = 40.dp)
                            Spacer(Modifier.width(Sp.x12))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = "连接 UHD 原生服务",
                                    color = Lp.colors.fg,
                                    style = Lp.type.body.copy(fontWeight = FontWeight.SemiBold),
                                )
                                Text(
                                    text = "登录后自动同步线路与官方弹幕源",
                                    color = Lp.colors.fg3,
                                    style = Lp.type.meta,
                                    modifier = Modifier.padding(top = Sp.x2),
                                )
                            }
                        }
                        Spacer(Modifier.height(Sp.x16))
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                        ) {
                            LpPill("账号密码", selected = uhdSubMode == 0, onClick = { uhdSubMode = 0; uhdHint = null })
                            LpPill("授权码登录", selected = uhdSubMode == 1, onClick = { uhdSubMode = 1; uhdHint = null })
                            LpPill("浏览器一键授权", selected = uhdSubMode == 2, onClick = { uhdSubMode = 2; uhdHint = null })
                        }
                        Spacer(Modifier.height(Sp.x16))

                        LpField(
                            value = uhdServer,
                            onChange = { uhdServer = it },
                            placeholder = "https://www.uhdnow.com",
                            label = "站点地址",
                        )
                        Spacer(Modifier.height(Sp.x12))

                        when (uhdSubMode) {
                            0 -> {
                                LpField(
                                    value = uhdUser,
                                    onChange = { uhdUser = it },
                                    placeholder = "用户名或邮箱",
                                    label = "用户名",
                                )
                                Spacer(Modifier.height(Sp.x12))
                                LpField(
                                    value = uhdPass,
                                    onChange = { uhdPass = it },
                                    placeholder = "密码",
                                    password = true,
                                    label = "密码",
                                )
                                Spacer(Modifier.height(Sp.x12))
                                LpField(
                                    value = uhdName,
                                    onChange = { uhdName = it },
                                    placeholder = "可选，例如：UHD 主站",
                                    label = "显示名称",
                                )
                                uhdHint?.let {
                                    Spacer(Modifier.height(Sp.x12))
                                    Text(it, color = Lp.colors.fg2, style = Lp.type.meta)
                                }
                                Spacer(Modifier.height(Sp.x20))
                                PrimaryButton(
                                    text = "登录 UHD",
                                    onClick = {
                                        keyboard?.hide()
                                        val base = withScheme(uhdServer.trim().ifBlank { "https://www.uhdnow.com" })
                                        val u = uhdUser.trim()
                                        if (u.isEmpty() || uhdPass.isEmpty()) {
                                            uhdHint = "请填写用户名和密码。"
                                            return@PrimaryButton
                                        }
                                        runUhd {
                                            val params = buildMap<String, JsonPrimitive> {
                                                put("server", JsonPrimitive(base))
                                                put("username", JsonPrimitive(u))
                                                put("password", JsonPrimitive(uhdPass))
                                                if (uhdName.isNotBlank()) put("name", JsonPrimitive(uhdName.trim()))
                                            }
                                            app.call("uhd.login", JsonObject(params))
                                            app.toast("已连接 UHD（已自动同步线路与官方弹幕源）", ToastKind.Ok)
                                            onDone()
                                        }
                                    },
                                    m = Modifier.fillMaxWidth(),
                                    loading = uhdBusy,
                                )
                            }

                            1 -> {
                                LpField(
                                    value = uhdCode,
                                    onChange = { uhdCode = it },
                                    placeholder = "请输入 8 位授权码",
                                    label = "授权码",
                                )
                                Spacer(Modifier.height(Sp.x10))
                                LpButton(
                                    text = "打开浏览器获取",
                                    onClick = {
                                        keyboard?.hide()
                                        runUhd { openUhdAuthorize(savePending = false) }
                                    },
                                    m = Modifier.fillMaxWidth(),
                                    kind = BtnKind.Secondary,
                                    loading = uhdBusy,
                                )
                                Spacer(Modifier.height(Sp.x12))
                                LpField(
                                    value = uhdName,
                                    onChange = { uhdName = it },
                                    placeholder = "可选，例如：UHD 主站",
                                    label = "显示名称",
                                )
                                uhdHint?.let {
                                    Spacer(Modifier.height(Sp.x12))
                                    Text(it, color = Lp.colors.fg2, style = Lp.type.meta)
                                }
                                Spacer(Modifier.height(Sp.x20))
                                PrimaryButton(
                                    text = "使用授权码登录",
                                    onClick = {
                                        keyboard?.hide()
                                        val base = withScheme(uhdServer.trim().ifBlank { "https://www.uhdnow.com" })
                                        val code = uhdCode.trim()
                                        if (code.isEmpty()) {
                                            uhdHint = "请输入 8 位授权码。"
                                            return@PrimaryButton
                                        }
                                        runUhd {
                                            val params = buildMap<String, JsonPrimitive> {
                                                put("server", JsonPrimitive(base))
                                                put("code", JsonPrimitive(code))
                                                if (uhdName.isNotBlank()) put("name", JsonPrimitive(uhdName.trim()))
                                            }
                                            app.call("uhd.loginCode", JsonObject(params))
                                            app.toast("已连接 UHD（已自动同步线路与官方弹幕源）", ToastKind.Ok)
                                            onDone()
                                        }
                                    },
                                    m = Modifier.fillMaxWidth(),
                                    loading = uhdBusy,
                                )
                            }

                            else -> {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .lpGlass(shape = RoundedCornerShape(LpRadius.panel), alpha = 0.72f, border = true)
                                        .padding(Sp.x16),
                                    verticalArrangement = Arrangement.spacedBy(Sp.x6),
                                ) {
                                    Text(
                                        text = "一键唤起浏览器完成登录授权",
                                        color = Lp.colors.fg,
                                        style = Lp.type.body.copy(fontWeight = FontWeight.Medium),
                                    )
                                    Dim2("点击下方按钮后将在系统浏览器中打开授权页面，确认后自动通过 uhdnow://linplayer/auth 回调返回 LinPlayer 并完成登录。")
                                    Dim3("若部分手机浏览器拦截了自动跳转，可复制网页上显示的 8 位授权码，切到「授权码登录」填入完成登录。")
                                }
                                uhdHint?.let {
                                    Spacer(Modifier.height(Sp.x12))
                                    Text(it, color = Lp.colors.fg2, style = Lp.type.meta)
                                }
                                Spacer(Modifier.height(Sp.x20))
                                PrimaryButton(
                                    text = "前往浏览器一键授权",
                                    onClick = {
                                        keyboard?.hide()
                                        runUhd { openUhdAuthorize(savePending = true) }
                                    },
                                    m = Modifier.fillMaxWidth(),
                                    loading = uhdBusy,
                                )
                            }
                        }
                    }
                }
            }

            if (onAddCloudDrive != null) {
                Spacer(Modifier.height(Sp.x12))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .lpGlass(shape = RoundedCornerShape(LpRadius.panel), alpha = 0.78f, border = true)
                        .pressable(onAddCloudDrive)
                        .padding(horizontal = Sp.x16, vertical = Sp.x12),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(LpIcons.cloud, null, Modifier.size(20.dp), tint = Lp.colors.fg2)
                    Spacer(Modifier.width(Sp.x12))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "添加网盘",
                            color = Lp.colors.fg,
                            style = Lp.type.body.copy(fontWeight = FontWeight.Medium),
                        )
                        Text(
                            text = "115 / 夸克 / 阿里云盘 / 百度 / 123 / 天翼 / 移动 / OpenList",
                            color = Lp.colors.fg3,
                            style = Lp.type.meta,
                            modifier = Modifier.padding(top = Sp.x2),
                        )
                    }
                    Icon(LpIcons.chevR, null, Modifier.size(16.dp), tint = Lp.colors.fg3)
                }
            }
            if (onBrowseLocal != null) {
                Spacer(Modifier.height(Sp.x20))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .lpGlass(shape = RoundedCornerShape(LpRadius.panel), alpha = 0.78f, border = true)
                        .pressable(onBrowseLocal)
                        .padding(horizontal = Sp.x16, vertical = Sp.x12),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(LpIcons.folder, null, Modifier.size(20.dp), tint = Lp.colors.fg2)
                    Spacer(Modifier.width(Sp.x12))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "浏览本地文件",
                            color = Lp.colors.fg,
                            style = Lp.type.body.copy(fontWeight = FontWeight.Medium),
                        )
                        Text(
                            text = "直接播放本机视频，无需连接服务器",
                            color = Lp.colors.fg3,
                            style = Lp.type.meta,
                            modifier = Modifier.padding(top = Sp.x2),
                        )
                    }
                    Icon(LpIcons.chevR, null, Modifier.size(16.dp), tint = Lp.colors.fg3)
                }
            }
        }
    }

    flow?.let { form ->
        val pk = kind ?: return@let
        PluginSourceFlow(pk.str("plugin_id") ?: "", pk.str("type_id") ?: "", form) { ok ->
            flow = null
            if (ok) scope.launch { onDone() }
        }
    }

    report?.let { (title, text) ->
        LpDialog({ report = null }, title) {
            Dim2(text)
            Spacer(Modifier.height(Sp.x16))
            PrimaryButton("知道了", { report = null }, Modifier.fillMaxWidth())
        }
    }

    val scrollState = rememberScrollState()
    if (embedded) {
        LpScaffold(
            title = "添加服务器",
            onBack = { scope.launch { onDone() } },
            scrolled = scrollState.value > 0,
        ) { pad ->
            Column(
                Modifier.fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(pad)
                    .padding(horizontal = Sp.x20, vertical = Sp.x16)
            ) { body() }
        }
    } else {
        LpScaffold(scrolled = scrollState.value > 0) { pad ->
            Box(
                Modifier.fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(pad)
                    .padding(horizontal = Sp.x20, vertical = Sp.x26),
                contentAlignment = Alignment.Center,
            ) {
                body()
            }
        }
    }
}

/**
 * 弹簧分段切换器（`LpSpring.snappy()`，`graphicsLayer` 零重组位移，遵循 `LocalMotionScale`）。
 */
@Composable
private fun SpringSegmentedToggle(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    m: Modifier = Modifier,
) {
    val c = Lp.colors
    val motionScale = LocalMotionScale.current
    val spec = if (motionScale <= 0f) tween<Float>(0) else LpSpring.snappy()
    val progress by animateFloatAsState(
        targetValue = selectedIndex.toFloat(),
        animationSpec = spec,
        label = "segToggle",
    )
    BoxWithConstraints(
        m.fillMaxWidth()
            .height(44.dp)
            .lpGlass(shape = RoundedCornerShape(LpRadius.pill), alpha = 0.74f, border = true)
            .padding(4.dp)
    ) {
        val count = options.size.coerceAtLeast(1)
        val segWidth = maxWidth / count
        val segWidthPx = with(LocalDensity.current) { segWidth.toPx() }
        Box(
            Modifier
                .width(segWidth)
                .fillMaxHeight()
                .graphicsLayer { translationX = progress * segWidthPx }
                .clip(RoundedCornerShape(LpRadius.pill))
                .background(c.primaryBg)
        )
        Row(Modifier.fillMaxSize()) {
            options.forEachIndexed { idx, label ->
                val selected = idx == selectedIndex
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(LpRadius.pill))
                        .pressable({ if (!selected) onSelect(idx) }),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        color = if (selected) c.primaryFg else c.fg2,
                        fontSize = 13.5.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
