package xyz.linplayer.app.ui.pages

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.UiPrefs
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.data.strList
import xyz.linplayer.app.ui.components.BtnKind
import xyz.linplayer.app.ui.components.Dim3
import xyz.linplayer.app.ui.components.LpButton
import xyz.linplayer.app.ui.components.LpDialog
import xyz.linplayer.app.ui.components.LpField
import xyz.linplayer.app.ui.components.LpIconButton
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.Sp

// ---------------------------------------------------------------- 弹幕

@Composable
internal fun DanmakuSettingsPanel() {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var official by remember { mutableStateOf<JsonObject?>(null) }
    var sources by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var words by remember { mutableStateOf("") }
    var userCount by remember { mutableStateOf(0) }
    var adding by remember { mutableStateOf(false) }
    var editWords by remember { mutableStateOf(false) }
    var reload by remember { mutableStateOf(0) }

    LaunchedEffect(reload) {
        launch { official = runCatching { app.call("danmaku.getOfficialDanmaku") }.getOrNull().obj() }
        launch {
            sources = runCatching { app.call("danmaku.getDanmakuConfig") }.getOrNull().arr()
                .mapNotNull { it.obj() }.filter { !it.bool("official") }
        }
        launch {
            val bw = runCatching { app.call("danmaku.getBlockwords") }.getOrNull().obj()
            words = bw?.strList("words").orEmpty().joinToString("\n")
            userCount = bw?.strList("users").orEmpty().size
        }
    }

    suspend fun saveSources(list: List<JsonObject>) {
        runCatching {
            app.call("danmaku.setDanmakuConfig", JsonObject(mapOf("sources" to JsonArray(list))))
        }.onFailure { app.report(it) }
        reload++
    }

    val importXml = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                val xml = withContext(Dispatchers.IO) {
                    ctx.contentResolver.openInputStream(uri)?.use {
                        val b = it.readBytes()
                        if (b.size > 8 * 1024 * 1024) error("这个文件太大，不像屏蔽表") else String(b)
                    }
                } ?: error("读不出这个文件")
                val r = app.call("danmaku.importBlocklist", args("xml" to xml)).obj()
                app.toast(
                    "导入 ${r.long("total_words") ?: 0} 个词、${r.long("total_users") ?: 0} 个用户",
                    ToastKind.Ok,
                )
                reload++
            }.onFailure { app.report(it) }
        }
    }

    Column {
        GroupLabel("官方源")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "弹弹Play 官方源",
                value = if (official.bool("enabled")) "可用" else "不可用",
                sub = if (official.bool("enabled")) null else official.str("reason"),
                arrow = false,
            )
        }
        GroupLabel("自建源")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            if (sources.isEmpty()) {
                SettingsRow("还没有自建源", arrow = false)
            }
            sources.forEachIndexed { i, src ->
                if (i > 0) InsetHairline()
                SourceRow(
                    name = src.str("name") ?: "(没名字)",
                    url = src.str("api_url") ?: "",
                    canUp = i > 0,
                    canDown = i < sources.lastIndex,
                    onMove = { d -> scope.launch { saveSources(sources.moved(i, i + d)) } },
                    onDelete = {
                        scope.launch { saveSources(sources.filterIndexed { j, _ -> j != i }) }
                    },
                )
            }
        }
        Box(Modifier.padding(horizontal = Sp.x16, vertical = Sp.x12)) {
            LpButton("添加自建源", onClick = { adding = true }, m = Modifier.fillMaxWidth(), kind = BtnKind.Secondary)
        }
        GroupLabel("屏蔽")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "屏蔽词",
                value = "${words.split("\n").count { it.isNotBlank() }} 个",
                numericValue = true,
                arrow = true,
                onClick = { editWords = true },
            )
            InsetHairline()
            SettingsRow(
                label = "屏蔽用户",
                value = "$userCount 个",
                numericValue = true,
                sub = "从弹弹Play 屏蔽表导入",
                arrow = true,
                onClick = { importXml.launch(arrayOf("*/*")) },
            )
        }
    }

    if (adding) {
        AddSourceDialog({ adding = false }) { name, url ->
            scope.launch {
                saveSources(
                    sources + JsonObject(
                        mapOf(
                            "id" to JsonPrimitive("u" + System.currentTimeMillis()),
                            "name" to JsonPrimitive(name.ifBlank { "自建源" }),
                            "api_url" to JsonPrimitive(url.trim()),
                        )
                    )
                )
            }
            adding = false
        }
    }

    if (editWords) {
        BlockwordsDialog(words, { editWords = false }) { ws ->
            scope.launch {
                runCatching {
                    app.call(
                        "danmaku.setBlockwords",
                        JsonObject(mapOf("words" to JsonArray(ws.map { JsonPrimitive(it) }))),
                    )
                }.onSuccess { words = ws.joinToString("\n"); editWords = false }
                    .onFailure { app.report(it) }
            }
        }
    }
}

/** 把第 [from] 项挪到第 [to] 位。越界原样返回。 */
internal fun <T> List<T>.moved(from: Int, to: Int): List<T> {
    if (from !in indices || to !in indices || from == to) return this
    val out = toMutableList()
    out.add(to, out.removeAt(from))
    return out
}

@Composable
private fun SourceRow(
    name: String,
    url: String,
    canUp: Boolean,
    canDown: Boolean,
    onMove: (Int) -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = 52.dp)
            .padding(start = Sp.x16, end = Sp.x6, top = Sp.x6, bottom = Sp.x6),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                name,
                color = Lp.colors.fg,
                style = Lp.type.body,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Dim3(url)
        }
        if (canUp) Box(Modifier.graphicsLayer { rotationZ = 180f }) {
            LpIconButton(LpIcons.chevD, "上移", size = 18) { onMove(-1) }
        }
        if (canDown) LpIconButton(LpIcons.chevD, "下移", size = 18) { onMove(1) }
        LpIconButton(LpIcons.trash, "删除", size = 18) { onDelete() }
    }
}

@Composable
private fun AddSourceDialog(onClose: () -> Unit, onAdd: (String, String) -> Unit) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    LpDialog(onClose, "添加弹幕源") {
        LpField(name, { name = it }, "弹幕源名字")
        Spacer(Modifier.height(Sp.x10))
        LpField(url, { url = it }, "弹幕源链接")
        Spacer(Modifier.height(Sp.x16))
        Row(horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
            LpButton("取消", onClose, Modifier.weight(1f), BtnKind.Secondary)
            LpButton("添加", { if (url.isNotBlank()) onAdd(name, url) }, Modifier.weight(1f))
        }
    }
}

@Composable
private fun BlockwordsDialog(init: String, onClose: () -> Unit, onSave: (List<String>) -> Unit) {
    var draft by remember { mutableStateOf(init) }
    LpDialog(onClose, "屏蔽词") {
        LpField(draft, { draft = it }, "一行一个", lines = 8)
        Spacer(Modifier.height(Sp.x16))
        Row(horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
            LpButton("取消", onClose, Modifier.weight(1f), BtnKind.Secondary)
            LpButton("保存", {
                onSave(draft.split("\n").map { it.trim() }.filter { it.isNotEmpty() }.distinct())
            }, Modifier.weight(1f))
        }
    }
}

// ---------------------------------------------------------------- 截屏

@Composable
internal fun ShotPanel() {
    val ctx = LocalContext.current
    val p = UiPrefs
    var pickTimeCorner by remember { mutableStateOf(false) }
    var pickLogoCorner by remember { mutableStateOf(false) }

    Column {
        GroupLabel("水印叠加")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "叠加系统时间",
                switch = p.shotTime.value,
                onSwitch = { v -> p.setShotFlag(ctx, UiPrefs.K_SHOT_TIME, v) },
            )
            if (p.shotTime.value) {
                InsetHairline()
                SettingsRow(
                    label = "时间位置",
                    value = cornerLabel(p.shotTimePos.value),
                    arrow = true,
                    onClick = { pickTimeCorner = true },
                )
            }
            InsetHairline()
            SettingsRow(
                label = "叠加条目艺术字",
                sub = "片名 Logo 图，无 Logo 时不叠加",
                switch = p.shotLogo.value,
                onSwitch = { v -> p.setShotFlag(ctx, UiPrefs.K_SHOT_LOGO, v) },
            )
            if (p.shotLogo.value) {
                InsetHairline()
                SettingsRow(
                    label = "艺术字位置",
                    value = cornerLabel(p.shotLogoPos.value),
                    arrow = true,
                    onClick = { pickLogoCorner = true },
                )
            }
        }

        GroupLabel("保存")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "保存位置",
                sub = "Pictures/LinPlayer（Android 9 及以下落到应用目录）",
                arrow = false,
            )
        }
    }

    if (pickTimeCorner) {
        OptionPickerSheet(
            title = "时间位置",
            options = CORNER_LABELS,
            current = cornerLabel(p.shotTimePos.value),
            onDismiss = { pickTimeCorner = false },
            onPick = { v -> p.setShotPos(ctx, UiPrefs.K_SHOT_TIME_POS, cornerCode(v)) },
        )
    }
    if (pickLogoCorner) {
        OptionPickerSheet(
            title = "艺术字位置",
            options = CORNER_LABELS,
            current = cornerLabel(p.shotLogoPos.value),
            onDismiss = { pickLogoCorner = false },
            onPick = { v -> p.setShotPos(ctx, UiPrefs.K_SHOT_LOGO_POS, cornerCode(v)) },
        )
    }
}

internal val CORNER_LABELS = listOf("左上", "右上", "左下", "右下")

internal fun cornerLabel(code: String) = when (code) {
    "tr" -> "右上"
    "bl" -> "左下"
    "br" -> "右下"
    else -> "左上"
}

internal fun cornerCode(label: String) = when (label) {
    "右上" -> "tr"
    "左下" -> "bl"
    "右下" -> "br"
    else -> "tl"
}

