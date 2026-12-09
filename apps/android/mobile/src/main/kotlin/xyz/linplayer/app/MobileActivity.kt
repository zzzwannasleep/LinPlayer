package xyz.linplayer.app

import androidx.compose.runtime.Composable
import xyz.linplayer.app.data.AppState

class MobileActivity : MainActivity() {
    override val isTvMode: Boolean = false

    @Composable
    override fun RootContent(app: AppState) {
        PhoneRoot(app)
    }
}
