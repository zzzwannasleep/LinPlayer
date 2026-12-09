package xyz.linplayer.app.tv

import androidx.compose.runtime.Composable
import xyz.linplayer.app.MainActivity
import xyz.linplayer.app.data.AppState
import xyz.linplayer.app.ui.drafts.tv.TvDraftGallery

class TvActivity : MainActivity() {
    override val isTvMode: Boolean = true

    @Composable
    override fun RootContent(app: AppState) {
        val tvDraft = SelfCheck.page?.takeIf { it.startsWith("tvdrafts") }
        if (tvDraft != null) {
            TvDraftGallery(tvDraft.substringAfter(":", "0").toIntOrNull() ?: 0)
        } else {
            TvRoot(app)
        }
    }
}
