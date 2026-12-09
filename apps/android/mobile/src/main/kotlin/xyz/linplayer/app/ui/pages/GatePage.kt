package xyz.linplayer.app.ui.pages

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.core.CoreException
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.ui.components.BtnKind
import xyz.linplayer.app.ui.components.Dim2
import xyz.linplayer.app.ui.components.H1
import xyz.linplayer.app.ui.components.LpButton
import xyz.linplayer.app.ui.components.LpDialog
import xyz.linplayer.app.ui.components.LpField
import xyz.linplayer.app.ui.components.LpScaffold
import xyz.linplayer.app.ui.components.Panel
import xyz.linplayer.app.ui.theme.Sp

/**
 * 首登闸口 / 添加服务器(U1.2)。
 *
 * **同一页的两种版式**:首登 = 全屏居中卡片(无返回);添加 = 从服务器页推入(有返回)。
 * 两套的话新增一种源就要改两处,漏掉的那处就是「某个入口加不了这种源」。
 *
 * Emby 表单写在这一处;插件提供的服务器类型(D131 D423)按 `source.formSchema` 渲染,
 * 只有装了数据源插件时才出现那排类型片。
 */
@Composable
fun GatePage(onDone: suspend () -> Unit, embedded: Boolean = false) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current

    var server by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var hint by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    /* 「测试连接」的结果走**弹窗**不走 hint(用户 2026-09-11)。
       hint 那行小字在按钮上面,而这一屏三个输入框一弹键盘就把它顶出屏幕 ——
       用户看到的是「点了没反应」。弹窗要点一下才消失,跑不掉。 */
    var report by remember { mutableStateOf<Pair<String, String>?>(null) }
    var selfCheckLogin by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    var pluginForms by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    /** null = Emby;否则是选中的插件服务器类型。 */
    var kind by remember { mutableStateOf<JsonObject?>(null) }
    val pluginValues = remember { androidx.compose.runtime.mutableStateMapOf<String, String>() }
    /* 多行字段的「从文件读入」:插件读不到本地文件(宿主不给它 file://),
       所以导入一份 vod.json / m3u 只能是壳把文件读出来填进输入框。
       ★ launcher 只起**一个**,要填哪个框放 state 里 —— 在 forEach 里按条件起
         launcher 会随字段表变动而增减,那是组合期的忌讳。 */
    var fileTarget by remember { mutableStateOf<String?>(null) }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val pickFile = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        val k = fileTarget
        if (uri != null && k != null) {
            val text = runCatching {
                ctx.contentResolver.openInputStream(uri)!!.use { i ->
                    // 配置文件都是几十 KB 的量级;真选中一个几百兆的,填进输入框只会把界面卡死。
                    // 多读一个字节:读满了就说明它比上限还大(readNBytes 要 API 33,这里 minSdk 24)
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
            if (text == null) app.toast("这个文件读不出来,或者太大了", xyz.linplayer.app.data.ToastKind.Error)
            else pluginValues[k] = text
        }
    }
    var flow by remember { mutableStateOf<Map<String, String>?>(null) }
    LaunchedEffect(Unit) {
        pluginForms = runCatching { app.call("source.formSchema") }.getOrNull().arr().mapNotNull { it.obj() }.filter { it.str("kind") == "plugin" }
    }

    // 打开就把光标放进第一个要填的框:这一屏只有一件事可做,
    // 还要用户先点一下输入框,那一下点击是白让人做的
    LaunchedEffect(Unit) { focus.requestFocus() }

    // 真机自检:`am start ... -e lp_login "<地址>|<用户>|<密码>"` 直接填好并点登录
    LaunchedEffect(Unit) {
        val sc = xyz.linplayer.app.MainActivity.SelfCheck.login ?: return@LaunchedEffect
        xyz.linplayer.app.MainActivity.SelfCheck.login = null
        val parts = sc.split("|")
        server = parts.getOrElse(0) { "" }
        user = parts.getOrElse(1) { "" }
        pass = parts.getOrElse(2) { "" }
        selfCheckLogin = true
    }

    fun run(block: suspend () -> Unit) {
        busy = true
        scope.launch {
            try { block() } catch (e: CoreException) {
                // 登录失败**原样显示核心层的 msg**,不要换成「网络不通」
                hint = e.advice
            } catch (e: Throwable) {
                hint = e.message
            } finally { busy = false }
        }
    }

    // 自检填完就点登录。分两个 effect 是因为要等 server/user/pass 真的写进 state
    LaunchedEffect(selfCheckLogin) {
        if (!selfCheckLogin) return@LaunchedEffect
        selfCheckLogin = false
        busy = true
        try {
            app.call("emby.login", JsonObject(mapOf(
                "server" to JsonPrimitive(withScheme(server)),
                "username" to JsonPrimitive(user),
                "password" to JsonPrimitive(pass),
                "device_id" to JsonPrimitive(app.deviceId()),
            )))
            onDone()
        } catch (e: Throwable) {
            hint = (e as? CoreException)?.advice ?: e.message
        } finally { busy = false }
    }

    val body = @Composable {
        Column(Modifier.fillMaxWidth().imePadding()) {
            H1("连接到你的媒体服务器")
            if (pluginForms.isNotEmpty()) {
                Spacer(Modifier.height(Sp.x10))
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Sp.x6)) {
                    xyz.linplayer.app.ui.components.ToneChip("Emby", on = kind == null) { kind = null }
                    pluginForms.forEach { f -> xyz.linplayer.app.ui.components.ToneChip(f.str("label") ?: "", on = kind == f) { kind = f; pluginValues.clear() } }
                }
            }
            Spacer(Modifier.height(Sp.x6))
            val pk = kind
            if (pk != null) {
                Dim2("由插件「${pk.str("plugin_name") ?: ""}」提供。")
                Spacer(Modifier.height(Sp.x20))
                pk["fields"].arr().mapNotNull { it.obj() }.forEach { f ->
                    val key = f.str("key") ?: return@forEach
                    LpField(pluginValues[key] ?: "", { pluginValues[key] = it }, f.str("placeholder") ?: "", label = f.str("label"),
                        password = f.str("type") == "password", lines = if (f.bool("multiline")) 5 else 1)
                    if (f.bool("multiline")) {
                        Spacer(Modifier.height(Sp.x6))
                        LpButton("从文件读入", { fileTarget = key; pickFile.launch(arrayOf("*/*")) }, kind = BtnKind.Ghost)
                    }
                    Spacer(Modifier.height(Sp.x12))
                }
                hint?.let { Dim2(it); Spacer(Modifier.height(Sp.x12)) }
                LpButton("添加", { keyboard?.hide(); flow = pluginValues.toMap() }, Modifier.fillMaxWidth())
                return@Column
            }
            Dim2("填服务器地址和账号即可。先点「测试连接」可以确认地址对不对。")
            Spacer(Modifier.height(Sp.x20))

            LpField(server, { server = it }, "你的服务器地址", Modifier.focusRequester(focus),
                label = "服务器地址")
            Spacer(Modifier.height(Sp.x12))
            LpField(user, { user = it }, "用户名", label = "用户名")
            Spacer(Modifier.height(Sp.x12))
            LpField(pass, { pass = it }, "密码", password = true, label = "密码")
            /* ☠ 提示放在按钮**上面**。放下面的话键盘一弹就把它盖住了 ——
               实测「地址填错 → 登录失败」那一屏,用户看到的是「点了没反应」,
               而错误明明已经写出来了,只是在屏幕外。 */
            hint?.let {
                Spacer(Modifier.height(Sp.x12))
                Dim2(it)
            }
            Spacer(Modifier.height(Sp.x20))

            Row(horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
                LpButton("登录", {
                    keyboard?.hide()
                    run {
                        app.call("emby.login", JsonObject(mapOf(
                            "server" to JsonPrimitive(withScheme(server)),
                            "username" to JsonPrimitive(user),
                            "password" to JsonPrimitive(pass),
                            // 设备 id 必须**持久**:每次换一个会把服务器的设备列表刷满,
                            // 续播会话也对不上
                            "device_id" to JsonPrimitive(app.deviceId()),
                        )))
                        onDone()
                    }
                }, Modifier.weight(1f), loading = busy)
                /* 填了账号就**真登一次**。只探 /System/Info/Public 的话,
                   地址对而密码错的服务器照样报「连上了」,
                   用户点「登录」才发现不行 —— 两句话自相矛盾。 */
                LpButton("测试连接", {
                    keyboard?.hide()
                    busy = true
                    scope.launch {
                        try {
                            val d = app.call("account.testConnection", JsonObject(mapOf(
                                "server" to JsonPrimitive(withScheme(server)),
                                "username" to JsonPrimitive(user),
                                "password" to JsonPrimitive(pass),
                            ))).obj()
                            val who = d.str("user_name").orEmpty()
                            val head = "${d.str("name").orEmpty()} · 版本 ${d.str("version").orEmpty()}"
                            val tail = if (who.isNotEmpty()) "已用「$who」登录成功。"
                            else "(没填账号,只验了地址通不通)"
                            hint = "连上了:$head $tail"
                            report = "连接成功" to (head + "\n" + tail)
                        } catch (e: CoreException) {
                            hint = e.advice
                            report = "连不上" to e.advice
                        } catch (e: Throwable) {
                            hint = e.message
                            report = "连不上" to (e.message ?: "不知道为什么")
                        } finally { busy = false }
                    }
                }, kind = BtnKind.Secondary, loading = busy)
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
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                LpButton("知道了", { report = null })
            }
        }
    }

    if (embedded) {
        LpScaffold(title = "添加服务器", onBack = { scope.launch { onDone() } }) { pad ->
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .padding(pad).padding(Sp.x16)) { body() }
        }
    } else {
        LpScaffold { pad ->
            Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(pad),
                contentAlignment = Alignment.Center) {
                Panel(Modifier.padding(Sp.x16)) {
                    Column(Modifier.padding(Sp.x20)) { body() }
                }
            }
        }
    }
}

/**
 * 地址补全:用户没写 `http://` 时补一个。
 *
 * 不补的表现是 Go 的 URL 解析报「first path segment in URL cannot contain colon」——
 * 一句纯英文技术话。补在 UI 侧不动核心层的 NormServer(那是从黄金实现逐字移植的,
 * 动了会破坏差分对账基准)。
 * ★ **默认补 http 不是 https**:补错协议只会连不上,而补 https 到一台只有 http 的
 * 服务器上,报的是看不懂的 TLS 错。
 */

