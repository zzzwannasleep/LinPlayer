package xyz.linplayer.app.ui.player

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.ui.components.BtnKind
import xyz.linplayer.app.ui.components.LpButton
import xyz.linplayer.app.ui.components.LpField
import xyz.linplayer.app.ui.components.lpGlass
import xyz.linplayer.app.ui.pages.args
import xyz.linplayer.app.ui.theme.Dim
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.Sp

/**
 * 统一在线字幕人机验证弹窗（SubHD 公众号扫码 / Zimuku WAF 图形验证码）。
 *
 * Mobile 端特别优化：
 * - `kind == "wechat_qr_code"` 时提供「保存二维码到相册」与「在浏览器打开」按钮，
 *   方便手机用户切去微信扫一扫获取验证码后再切回来粘贴提交。
 * - `can_refresh == true` 时提供「换一张」按钮刷新图形验证码。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OnlineSubChallengeDialog(
    initialChallenge: OnlineSubtitleChallenge,
    onDismiss: () -> Unit,
    onVerified: (OnlineSubtitleVerifyResult) -> Unit,
) {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val c = Lp.colors

    var challenge by remember(initialChallenge.challengeId) { mutableStateOf(initialChallenge) }
    var code by remember(challenge.challengeId) { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var savingQr by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    val imageBytes = remember(challenge.imageDataUri) {
        decodeChallengeImageBytes(challenge.imageDataUri)
    }
    val imageBitmap = remember(imageBytes) {
        imageBytes?.let { bytes ->
            runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }.getOrNull()
        }
    }
    val isWechatQr = challenge.kind == "wechat_qr_code"

    fun submitCode() {
        val trimmed = code.trim()
        if (!isWechatQr && trimmed.isEmpty()) {
            errorMsg = "请输入验证码"
            return
        }
        if (submitting) return
        submitting = true
        errorMsg = null
        scope.launch {
            val res = runCatching {
                app.call(
                    "subtitles.verifyChallenge",
                    args("challenge_id" to challenge.challengeId, "code" to trimmed),
                ).obj()
            }
            submitting = false
            res.onFailure { err ->
                errorMsg = err.message ?: "验证失败，请重试"
            }.onSuccess { obj ->
                val parsed = parseVerifyResult(obj)
                if (parsed.ok) {
                    onVerified(parsed)
                } else {
                    if (parsed.challenge != null) {
                        challenge = parsed.challenge
                        code = ""
                    }
                    errorMsg = parsed.message.ifBlank { "验证码不正确或已过期，请重试" }
                }
            }
        }
    }

    fun refreshCaptcha() {
        if (refreshing || challenge.source.isBlank()) return
        refreshing = true
        errorMsg = null
        scope.launch {
            val res = runCatching {
                app.call(
                    "subtitles.beginVerify",
                    args("source" to challenge.source, "refresh" to true),
                ).obj()
            }
            refreshing = false
            res.onFailure { err ->
                errorMsg = err.message ?: "刷新验证码失败"
            }.onSuccess { obj ->
                val next = parseSubtitleChallenge(obj?.get("challenge").obj())
                if (next != null) {
                    challenge = next
                    code = ""
                } else if (obj?.get("verified")?.toString() == "true") {
                    onVerified(
                        OnlineSubtitleVerifyResult(
                            ok = true,
                            retryReady = true,
                            localPath = "",
                            ext = "",
                            title = "",
                            lang = "",
                            sha256 = "",
                            challenge = null,
                            message = obj.str("message").orEmpty(),
                        ),
                    )
                } else {
                    errorMsg = obj.str("message")?.takeIf { it.isNotBlank() } ?: "未能获取新的验证码"
                }
            }
        }
    }

    BasicAlertDialog(
        onDismissRequest = { if (!submitting) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val shape = RoundedCornerShape(LpRadius.panel)
        Column(
            modifier = Modifier
                .padding(horizontal = Sp.x16, vertical = Sp.x16)
                .widthIn(min = 280.dp, max = 420.dp)
                .fillMaxWidth()
                .lpGlass(shape = shape, alpha = 0.94f, border = true)
                .padding(Sp.x16)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Sp.x12),
        ) {
            Text(
                text = challenge.title,
                color = c.fg,
                style = Lp.type.section,
                fontWeight = FontWeight.SemiBold,
            )

            if (challenge.hint.isNotBlank()) {
                Text(
                    text = challenge.hint,
                    color = c.fg2,
                    style = Lp.type.meta,
                    lineHeight = 18.sp,
                )
            }

            // 二维码 / 图形验证码预览区
            if (imageBitmap != null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(LpRadius.card))
                        .background(Color.White)
                        .border(Dim.hairline, c.line, RoundedCornerShape(LpRadius.card))
                        .padding(Sp.x12),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        bitmap = imageBitmap,
                        contentDescription = challenge.title,
                        modifier = if (isWechatQr) {
                            Modifier.size(196.dp)
                        } else {
                            Modifier
                                .fillMaxWidth()
                                .height(80.dp)
                        },
                        contentScale = ContentScale.Fit,
                    )
                }
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(LpRadius.card))
                        .background(c.s2)
                        .padding(Sp.x12),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "未获取到验证图片，请尝试刷新或打开网页查看",
                        color = c.fg3,
                        style = Lp.type.meta,
                    )
                }
            }

            // Mobile 端快捷辅助动作：保存二维码到相册 / 浏览器打开 / 换一张
            val showQrActions = isWechatQr && (imageBytes != null || challenge.fallbackUrl.isNotBlank())
            if (showQrActions || challenge.canRefresh) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (isWechatQr && imageBytes != null) {
                        LpButton(
                            text = if (savingQr) "保存中…" else "保存二维码到相册",
                            onClick = {
                                if (savingQr) return@LpButton
                                savingQr = true
                                scope.launch {
                                    val saved = saveQrImageToGallery(ctx, imageBytes, challenge.source)
                                    savingQr = false
                                    if (saved) {
                                        app.toast("已保存二维码到相册，可前往微信扫一扫", ToastKind.Ok)
                                    } else {
                                        app.toast("保存二维码失败", ToastKind.Error)
                                    }
                                }
                            },
                            m = Modifier.weight(1f),
                            kind = BtnKind.Secondary,
                            enabled = !savingQr,
                            icon = LpIcons.download,
                        )
                    }
                    if (challenge.canRefresh) {
                        LpButton(
                            text = if (refreshing) "刷新中…" else if (isWechatQr) "刷新数字" else "换一张",
                            onClick = { refreshCaptcha() },
                            m = if (isWechatQr) Modifier else Modifier.weight(1f),
                            kind = BtnKind.Secondary,
                            enabled = !refreshing && !submitting,
                            icon = LpIcons.refresh,
                        )
                    }
                }
                if (challenge.fallbackUrl.isNotBlank()) {
                    LpButton(
                        text = "在浏览器打开",
                        onClick = {
                            val ok = runCatching {
                                ctx.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(challenge.fallbackUrl))
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }.isSuccess
                            if (!ok) app.toast("无法打开浏览器", ToastKind.Error)
                        },
                        m = Modifier.fillMaxWidth(),
                        kind = BtnKind.Ghost,
                        icon = LpIcons.globe,
                    )
                }
            }

            // 验证码输入框
            LpField(
                value = code,
                onChange = {
                    code = it
                    if (errorMsg != null) errorMsg = null
                },
                placeholder = challenge.inputPlaceholder,
                error = errorMsg,
                enabled = !submitting,
            )

            Spacer(Modifier.height(Sp.x2))

            // 底部取消 / 提交按钮
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Sp.x8, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LpButton(
                    text = "取消",
                    onClick = onDismiss,
                    kind = BtnKind.Secondary,
                    enabled = !submitting,
                )
                LpButton(
                    text = if (submitting) "验证中…" else "提交验证",
                    onClick = { submitCode() },
                    kind = BtnKind.Primary,
                    enabled = !submitting && code.isNotBlank(),
                    loading = submitting,
                    icon = LpIcons.check,
                )
            }
        }
    }
}

private suspend fun saveQrImageToGallery(
    ctx: Context,
    pngBytes: ByteArray,
    source: String,
): Boolean = withContext(Dispatchers.IO) {
    val fileName = "LinPlayer_${source.ifBlank { "sub" }}_qr_${System.currentTimeMillis()}.png"
    val resolver = ctx.contentResolver
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/LinPlayer")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
    }
    val uri = runCatching {
        resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
    }.getOrNull() ?: return@withContext false

    val written = runCatching {
        resolver.openOutputStream(uri)?.use { out ->
            out.write(pngBytes)
            out.flush()
        } != null
    }.getOrDefault(false)

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        if (written) {
            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            runCatching { resolver.update(uri, done, null, null) }
        } else {
            runCatching { resolver.delete(uri, null, null) }
        }
    }
    written
}
