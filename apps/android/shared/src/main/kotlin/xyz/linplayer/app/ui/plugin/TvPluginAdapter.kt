package xyz.linplayer.app.ui.plugin

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector

/**
 * TV 插件 UI 适配器：由 `:tv` 模块注入，使 `:shared` 的插件渲染器在不依赖 `tv-material` 的情况下
 * 使用 TV 端焦点记忆与焦点组件。
 */
interface TvPluginAdapter {
    @Composable
    fun memoModifier(modifier: Modifier, key: String, initial: Boolean = false): Modifier

    @Composable
    fun Button(
        label: String,
        icon: ImageVector? = null,
        primary: Boolean = false,
        modifier: Modifier = Modifier,
        enabled: Boolean = true,
        onLongClick: (() -> Unit)? = null,
        onClick: () -> Unit,
    )

    @Composable
    fun PosterCard(
        coverUrl: String?,
        title: String,
        sub: String,
        watched: Boolean,
        unplayed: Int,
        modifier: Modifier = Modifier,
        onLongClick: (() -> Unit)? = null,
        onClick: () -> Unit,
    )
}

val LocalTvPluginAdapter = staticCompositionLocalOf<TvPluginAdapter?> { null }
