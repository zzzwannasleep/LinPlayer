package xyz.linplayer.app.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import xyz.linplayer.app.tv.kit.TvC
import xyz.linplayer.app.tv.kit.TvDim
import xyz.linplayer.app.tv.kit.TvR
import xyz.linplayer.app.tv.kit.TvSp
import xyz.linplayer.app.tv.kit.TvW
import xyz.linplayer.app.tv.kit.tvType
import xyz.linplayer.app.ui.theme.LpIcons

private const val SuggestBannerTimeoutMs = 12_000L

/**
 * 无中文字幕时在大屏右上角弹出的非阻塞轻量提示条。
 *
 * - 确认键一键下载并挂载为主字幕；
 * - 返回键或超时自动消失，不抢占起播、不阻塞播控。
 */
@Composable
internal fun BoxScope.TvOnlineSubSuggestBanner(
    hit: SubtitleHitUi,
    loading: Boolean,
    onAccept: () -> Unit,
    onDismiss: () -> Unit,
) {
    val t = tvType
    LaunchedEffect(hit.id, loading) {
        if (loading) return@LaunchedEffect
        delay(SuggestBannerTimeoutMs)
        onDismiss()
    }
    Box(
        Modifier
            .align(Alignment.TopEnd)
            .padding(end = TvDim.safeH, top = TvDim.safeV),
    ) {
        Surface(
            onClick = { if (!loading) onAccept() },
            modifier = Modifier
                .widthIn(max = 360.dp)
                .memo("sub.suggest"),
            shape = ClickableSurfaceDefaults.shape(TvR.lg),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.03f, pressedScale = 0.98f),
            colors = ClickableSurfaceDefaults.colors(
                containerColor = TvC.surface2.copy(alpha = 0.94f),
                contentColor = TvC.fg,
                focusedContainerColor = TvC.focus,
                focusedContentColor = TvC.onFocus,
            ),
        ) {
            Row(
                Modifier
                    .border(1.dp, TvC.acc.copy(alpha = 0.65f), TvR.lg)
                    .padding(horizontal = TvSp.x12, vertical = TvSp.x8),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(28.dp)
                        .clip(TvR.md)
                        .background(TvC.accDim),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(LpIcons.sub, null, Modifier.size(16.dp), tint = TvC.acc)
                }
                Spacer(Modifier.width(TvSp.x8))
                Column(Modifier.weight(1f, fill = false)) {
                    Text(
                        if (loading) "正在加载匹配中文字幕…" else "找到匹配中文字幕",
                        fontSize = t.meta,
                        fontWeight = TvW.semi,
                        maxLines = 1,
                    )
                    Spacer(Modifier.height(TvSp.x2))
                    Text(
                        hit.displayTitle,
                        fontSize = t.body,
                        fontWeight = TvW.medium,
                        maxLines = 1,
                    )
                    val meta = listOfNotNull(
                        hit.summary.takeIf { it.isNotBlank() },
                        if (loading) null else "确认键一键加载 · 返回忽略",
                    ).joinToString(" · ")
                    if (meta.isNotBlank()) {
                        Spacer(Modifier.height(TvSp.x2))
                        Text(meta, fontSize = t.meta, maxLines = 1)
                    }
                }
            }
        }
    }
}
