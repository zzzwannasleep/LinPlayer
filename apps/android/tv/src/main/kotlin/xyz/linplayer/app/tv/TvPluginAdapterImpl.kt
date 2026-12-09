package xyz.linplayer.app.tv

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import xyz.linplayer.app.tv.kit.CardPoster
import xyz.linplayer.app.tv.kit.TvButton
import xyz.linplayer.app.ui.plugin.TvPluginAdapter

object TvPluginAdapterImpl : TvPluginAdapter {
    @Composable
    override fun memoModifier(modifier: Modifier, key: String, initial: Boolean): Modifier =
        modifier.memo(key, initial)

    @Composable
    override fun Button(
        label: String,
        icon: ImageVector?,
        primary: Boolean,
        modifier: Modifier,
        enabled: Boolean,
        onLongClick: (() -> Unit)?,
        onClick: () -> Unit,
    ) {
        TvButton(
            label = label,
            icon = icon,
            primary = primary,
            modifier = modifier,
            enabled = enabled,
            onLongClick = onLongClick,
            onClick = onClick,
        )
    }

    @Composable
    override fun PosterCard(
        coverUrl: String?,
        title: String,
        sub: String,
        watched: Boolean,
        unplayed: Int,
        modifier: Modifier,
        onLongClick: (() -> Unit)?,
        onClick: () -> Unit,
    ) {
        CardPoster(
            cover = { TvImage(coverUrl, Modifier.fillMaxSize()) },
            title = title,
            sub = sub,
            watched = watched,
            unplayed = unplayed,
            modifier = modifier,
            onLongClick = onLongClick,
            onClick = onClick,
        )
    }
}
