package xyz.linplayer.app.ui.pages

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.rememberAsyncImagePainter
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.UiPrefs
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.ui.components.LpSheet
import xyz.linplayer.app.ui.components.OptRow
import xyz.linplayer.app.ui.components.SliderRow
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.ui.plugin.Wallpaper
import xyz.linplayer.app.ui.theme.Dim
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.Sp

private const val OFFICIAL = "官方主题"
private const val LOCAL_WALL_PREFIX = "ui-wallpaper-"

/** 这一端能选的主题。TV 的包只在 TV 上出现(D72),所以 platform 要按形态给。 */
@Composable
private fun platform(): String =
    if (xyz.linplayer.app.ui.plugin.LocalPluginTv.current) "android_tv" else "android"

/**
 * 主题插件分组（SPEC 11.6 / MOBILE-UI-POLISH-SPEC §4.2）：
 * **仅当已安装第三方主题插件时才渲染整个分组**，未安装时完全隐藏，消灭空壳入口。
 * 切换主题仍需重启生效 —— token 在第一次组合之前就定下来了。
 */
@Composable
fun ThemePickerCell() {
    val app = LocalApp.current
    val plat = platform()
    var list by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var current by remember { mutableStateOf("") }
    var open by remember { mutableStateOf(false) }
    LaunchedEffect(plat) {
        list = runCatching { app.call("plugin.themes", args("platform" to plat)) }
            .getOrNull().let { it as? JsonArray }?.mapNotNull { e -> e.obj() }.orEmpty()
        current = runCatching { app.call("plugin.activeTheme", args("platform" to plat)) }
            .getOrNull().obj().str("plugin_id").orEmpty()
    }
    if (list.isEmpty()) return

    val items = remember(list) {
        listOf("" to OFFICIAL) + list.map { t ->
            val id = t.str("plugin_id").orEmpty()
            id to (t.str("name") ?: id)
        }
    }
    val currentName = items.firstOrNull { it.first == current }?.second ?: OFFICIAL

    GroupLabel("主题插件")
    SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
        SettingsRow(
            label = "界面主题",
            sub = "切换主题需重启应用生效",
            value = currentName,
            arrow = true,
            onClick = { open = true },
        )
    }
    if (!open) return
    OptionPickerSheet(
        title = "界面主题",
        options = items.map { it.second },
        current = currentName,
        onDismiss = { open = false },
        onPick = { picked ->
            val id = items.firstOrNull { it.second == picked }?.first.orEmpty()
            pick(app, id) { current = id }
        },
    )
}

private fun pick(app: xyz.linplayer.app.data.AppState, id: String, onOk: () -> Unit) {
    app.bg.launch {
        runCatching { app.call("plugin.setActiveTheme", args("id" to id)) }
            .onSuccess { onOk(); app.toast("重启后生效", ToastKind.Ok) }
            .onFailure { app.report(it) }
    }
}

/**
 * 背景壁纸选择（SPEC 11.5 / MOBILE-UI-POLISH-SPEC §4.2）：
 * - 支持直接从手机相册选图并持久化到应用私有目录，**即时生效**；
 * - 若已安装壁纸插件，底部抽屉内一并列出插件壁纸；
 * - 有壁纸（本机或插件）时自动展开模糊与压暗滑块，并提供一键清除。
 */
@Composable
fun WallpaperPickerCell() {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val c = Lp.colors
    var list by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var current by remember { mutableStateOf("") }
    var open by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        list = runCatching { app.call("plugin.wallpapers") }
            .getOrNull().let { it as? JsonArray }?.mapNotNull { e -> e.obj() }.orEmpty()
        current = runCatching { app.call("plugin.activeWallpaper") }.getOrNull().obj().str("id").orEmpty()
    }

    val localPath = UiPrefs.localWallpaper.value
    val localFile = remember(localPath) {
        localPath.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.isFile }
    }
    val hasAnyWallpaper = localFile != null || Wallpaper.content != null

    val pluginItems = remember(list) {
        list.map { w ->
            val id = w.str("plugin_id").orEmpty()
            id to (w.str("title") ?: w.str("name") ?: id)
        }
    }
    val currentLabel = when {
        localFile != null -> "本机图片"
        current.isNotEmpty() -> pluginItems.firstOrNull { it.first == current }?.second ?: "插件壁纸"
        Wallpaper.content != null -> "主题默认"
        else -> "无"
    }

    val pickMedia = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val saved = withContext(Dispatchers.IO) { copyLocalWallpaper(ctx, uri) }
            if (saved == null) {
                app.toast("无法读取所选图片", ToastKind.Error)
                return@launch
            }
            UiPrefs.setLocalWallpaper(ctx, saved)
            if (current.isNotEmpty() || Wallpaper.content != null) {
                setWall(app, "") { current = "" }
            }
            app.toast("已更换本机壁纸", ToastKind.Ok)
        }
    }

    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = 52.dp)
            .pressable(onClick = { open = true })
            .padding(horizontal = Sp.x16, vertical = Sp.x8),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = "背景壁纸",
                color = c.fg,
                style = Lp.type.body,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "支持手机相册图片，切换即时生效",
                color = c.fg3,
                style = Lp.type.meta,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = Sp.x2),
            )
        }
        if (localFile != null) {
            val thumbShape = RoundedCornerShape(LpRadius.tag)
            Image(
                painter = rememberAsyncImagePainter(localFile),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .padding(start = Sp.x10)
                    .size(32.dp)
                    .clip(thumbShape)
                    .border(Dim.hairline, c.line, thumbShape),
            )
        }
        Text(
            text = currentLabel,
            color = c.fg2,
            style = Lp.type.meta,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = Sp.x8),
        )
        Icon(
            LpIcons.chevR,
            null,
            Modifier.padding(start = Sp.x6).size(16.dp),
            tint = c.fg3,
        )
    }

    if (hasAnyWallpaper) {
        if (xyz.linplayer.app.ui.plugin.canBlurWallpaper) {
            InsetHairline()
            SliderRow(
                "壁纸模糊",
                UiPrefs.wallBlur.value,
                0f..1f,
                { UiPrefs.setWall(ctx, it, UiPrefs.wallDim.value) },
                sub = "柔化壁纸细节，保证正文清晰可读",
                fmt = { "${(it * 100).toInt()}%" },
            )
        }
        InsetHairline()
        SliderRow(
            "壁纸压暗",
            UiPrefs.wallDim.value,
            0f..1f,
            { UiPrefs.setWall(ctx, UiPrefs.wallBlur.value, it) },
            fmt = { "${(it * 100).toInt()}%" },
        )
    }

    if (!open) return
    LpSheet(onDismiss = { open = false }, title = "背景壁纸") {
        val groupShape = RoundedCornerShape(LpRadius.card)
        Column(
            Modifier.fillMaxWidth()
                .clip(groupShape)
                .background(c.s2)
        ) {
            SettingsRow(
                label = "从相册选择图片",
                icon = LpIcons.image,
                sub = "导入图片保存至本地，冷启动自动恢复",
                arrow = true,
                onClick = {
                    open = false
                    pickMedia.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    )
                },
            )
        }

        if (pluginItems.isNotEmpty()) {
            Text(
                text = "插件壁纸",
                color = c.fg3,
                style = Lp.type.meta,
                modifier = Modifier.padding(start = Sp.x4, top = Sp.x16, bottom = Sp.x8),
            )
            Column(
                Modifier.fillMaxWidth()
                    .clip(groupShape)
                    .background(c.s2)
            ) {
                pluginItems.forEachIndexed { idx, (id, name) ->
                    if (idx > 0) InsetHairline()
                    OptRow(
                        label = name,
                        selected = localFile == null && id == current,
                        onClick = {
                            open = false
                            UiPrefs.setLocalWallpaper(ctx, "")
                            clearLocalWallpapers(ctx)
                            setWall(app, id) { current = id }
                        },
                    )
                }
            }
        }

        if (hasAnyWallpaper) {
            Spacer(Modifier.height(Sp.x12))
            Column(
                Modifier.fillMaxWidth()
                    .clip(groupShape)
                    .background(c.s2)
            ) {
                SettingsRow(
                    label = "清除壁纸",
                    icon = LpIcons.trash,
                    arrow = false,
                    danger = true,
                    onClick = {
                        open = false
                        UiPrefs.setLocalWallpaper(ctx, "")
                        clearLocalWallpapers(ctx)
                        if (current.isNotEmpty() || Wallpaper.content != null) {
                            setWall(app, "") { current = "" }
                        }
                        app.toast("已清除壁纸", ToastKind.Ok)
                    },
                )
            }
        }
        Spacer(Modifier.height(Sp.x8))
    }
}

private fun copyLocalWallpaper(ctx: Context, uri: Uri): String? = runCatching {
    val dst = File(ctx.filesDir, "$LOCAL_WALL_PREFIX${System.currentTimeMillis()}.jpg")
    val bytes = ctx.contentResolver.openInputStream(uri)?.use { input ->
        dst.outputStream().use { output -> input.copyTo(output) }
    } ?: 0L
    if (bytes <= 0L) {
        dst.delete()
        return@runCatching null
    }
    ctx.filesDir.listFiles { f ->
        f.name.startsWith(LOCAL_WALL_PREFIX) && f.absolutePath != dst.absolutePath
    }?.forEach { it.delete() }
    dst.absolutePath
}.getOrNull()

private fun clearLocalWallpapers(ctx: Context) {
    ctx.filesDir.listFiles { f -> f.name.startsWith(LOCAL_WALL_PREFIX) }?.forEach { it.delete() }
}

private fun setWall(app: xyz.linplayer.app.data.AppState, id: String, onOk: () -> Unit) {
    app.bg.launch {
        runCatching {
            app.call("plugin.setActiveWallpaper", args("id" to id))
            // 换完问一次:只实现 `wallpaper` 入口、从不调 set 的插件靠它才画得出来
            if (id.isEmpty()) Wallpaper.set(null)
            else Wallpaper.set(app.call("plugin.initialWallpaper").obj())
        }.onSuccess { onOk() }.onFailure { app.report(it) }
    }
}
