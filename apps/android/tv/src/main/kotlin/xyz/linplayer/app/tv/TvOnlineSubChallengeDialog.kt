package xyz.linplayer.app.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import xyz.linplayer.app.core.CoreException
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.tv.kit.TvButton
import xyz.linplayer.app.tv.kit.TvC
import xyz.linplayer.app.tv.kit.TvR
import xyz.linplayer.app.tv.kit.TvSp
import xyz.linplayer.app.tv.kit.TvText
import xyz.linplayer.app.tv.kit.TvW
import xyz.linplayer.app.tv.kit.tvType

/**
 * TV 大屏统一在线字幕人机验证弹窗（SubHD 公众号二维码 / Zimuku WAF 图形验证码）。
 *
 * - 大屏白底高清展示 `image_data_uri`（SubHD 扫码在电视上最顺手）；
 * - 验证码输入框复用 [TvTextField]，天然支持手机伴侣页远程输码；
 * - 提交调用 `subtitles.verifyChallenge`，换一张调用 `subtitles.beginVerify(source, refresh=true)`。
 */
@Composable
internal fun BoxScope.TvOnlineSubChallengeDialog(
    initialChallenge: SubtitleChallengeUi,
    onDismiss: () -> Unit,
    onVerified: (OnlineSubVerifyUi) -> Unit,
) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val t = tvType

    var challenge by remember(initialChallenge.challengeId) { mutableStateOf(initialChallenge) }
    var code by remember(initialChallenge.challengeId) { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }

    val bitmap = remember(challenge.imageDataUri) { decodeDataUriBitmap(challenge.imageDataUri) }
    val isQr = challenge.kind == "wechat_qr_code"

    BackHandler(onBack = onDismiss)

    val containerFocus = remember(challenge.challengeId) { FocusRequester() }
    val inputFocus = remember(challenge.challengeId) { FocusRequester() }
    var inside by remember { mutableStateOf(false) }
    LaunchedEffect(challenge.challengeId) {
        repeat(2) { withFrameNanos { } }
        repeat(8) {
            if (inside) return@LaunchedEffect
            if (runCatching { inputFocus.requestFocus() }.getOrDefault(false)) return@LaunchedEffect
            runCatching { containerFocus.requestFocus() }
            withFrameNanos { }
        }
    }

    fun submitCode(raw: String = code) {
        val trimmed = raw.trim()
        if (!isQr && trimmed.isEmpty()) {
            isError = true
            statusMsg = "请先输入验证码"
            return
        }
        if (busy) return
        busy = true
        isError = false
        statusMsg = "正在提交验证…"
        scope.launch {
            runCatching { callSubtitlesVerifyChallenge(app, challenge.challengeId, trimmed) }
                .onSuccess { res ->
                    busy = false
                    if (res.ok) {
                        app.toast(res.message.ifBlank { "${sourceDisplayName(challenge.source)} 验证通过" }, ToastKind.Ok)
                        onVerified(res)
                    } else {
                        isError = true
                        statusMsg = res.message.ifBlank { "验证码不正确或已过期，请重试" }
                        if (res.challenge != null) {
                            challenge = res.challenge
                            code = ""
                        }
                    }
                }
                .onFailure { err ->
                    busy = false
                    isError = true
                    statusMsg = (err as? CoreException)?.advice ?: err.message ?: "提交验证失败"
                }
        }
    }

    fun refreshChallenge() {
        if (busy || !challenge.canRefresh) return
        busy = true
        isError = false
        statusMsg = "正在刷新验证码…"
        scope.launch {
            runCatching { callSubtitlesBeginVerify(app, challenge.source, refresh = true) }
                .onSuccess { res ->
                    busy = false
                    if (res.verified) {
                        app.toast("${sourceDisplayName(challenge.source)} 当前已通过验证", ToastKind.Ok)
                        onVerified(
                            OnlineSubVerifyUi(
                                ok = true,
                                retryReady = true,
                                localPath = "",
                                ext = "",
                                title = "",
                                lang = "",
                                sha256 = "",
                                challenge = null,
                                message = res.message,
                            ),
                        )
                    } else if (res.challenge != null) {
                        challenge = res.challenge
                        code = ""
                        statusMsg = null
                    } else {
                        isError = true
                        statusMsg = res.message.ifBlank { "未能获取新的验证码" }
                    }
                }
                .onFailure { err ->
                    busy = false
                    isError = true
                    statusMsg = (err as? CoreException)?.advice ?: err.message ?: "刷新验证码失败"
                }
        }
    }

    Box(Modifier.fillMaxSize().background(TvC.scrim)) {
        Column(
            Modifier
                .align(Alignment.Center)
                .width(640.dp)
                .heightIn(max = 460.dp)
                .clip(TvR.lg)
                .background(TvC.surface2)
                .border(1.dp, TvC.lineStrong, TvR.lg)
                .padding(TvSp.x24)
                .focusRequester(containerFocus)
                .onFocusChanged { inside = it.hasFocus }
                .focusProperties { onExit = { cancelFocusChange() } }
                .focusGroup(),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    TvText(challenge.title, t.headline, TvC.fg, weight = TvW.semi, maxLines = 1)
                    Spacer(Modifier.height(TvSp.x2))
                    TvText(
                        "来源：${sourceDisplayName(challenge.source)} · 可用手机伴侣页直接输入验证码",
                        t.meta,
                        TvC.fg3,
                        maxLines = 1,
                    )
                }
                TvButton("关闭", enabled = !busy, onClick = onDismiss)
            }

            Spacer(Modifier.height(TvSp.x16))

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(TvSp.x20),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 左侧大屏清晰渲染二维码 / 图形验证码
                Box(
                    Modifier
                        .size(
                            width = if (isQr) 200.dp else 230.dp,
                            height = if (isQr) 200.dp else 110.dp,
                        )
                        .clip(TvR.md)
                        .background(Color.White)
                        .border(1.dp, TvC.lineStrong, TvR.md)
                        .padding(TvSp.x8),
                    contentAlignment = Alignment.Center,
                ) {
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap,
                            contentDescription = challenge.title,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit,
                            filterQuality = if (isQr) FilterQuality.None else FilterQuality.High,
                        )
                    } else {
                        TvText("验证码图片加载失败", t.meta, Color.DarkGray, maxLines = 2)
                    }
                }

                // 右侧说明 + 验证码输入框 + 动作按钮
                Column(Modifier.weight(1f)) {
                    if (challenge.hint.isNotBlank()) {
                        TvText(challenge.hint, t.body, TvC.fg2, maxLines = 4)
                        Spacer(Modifier.height(TvSp.x12))
                    }

                    TvTextField(
                        value = code,
                        onValueChange = { code = it },
                        placeholder = challenge.inputPlaceholder,
                        width = 340.dp,
                        modifier = Modifier.focusRequester(inputFocus),
                        onSubmit = { submitCode(it) },
                    )

                    Spacer(Modifier.height(TvSp.x12))

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(TvSp.x8),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TvButton(
                            label = if (busy) "验证中…" else "提交验证",
                            primary = true,
                            enabled = !busy,
                            onClick = { submitCode() },
                        )
                        if (challenge.canRefresh) {
                            TvButton(
                                label = "换一张",
                                enabled = !busy,
                                onClick = { refreshChallenge() },
                            )
                        }
                    }

                    if (!statusMsg.isNullOrBlank()) {
                        Spacer(Modifier.height(TvSp.x8))
                        TvText(
                            statusMsg!!,
                            t.meta,
                            if (isError) TvC.bad else TvC.acc,
                            maxLines = 2,
                        )
                    }

                    if (challenge.fallbackUrl.isNotBlank()) {
                        Spacer(Modifier.height(TvSp.x8))
                        TvText(
                            "备用页面：${challenge.fallbackUrl}",
                            t.meta,
                            TvC.fg3,
                            maxLines = 2,
                        )
                    }
                }
            }
        }
    }
}
