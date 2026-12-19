package xyz.linplayer.app

import android.content.Intent
import android.os.Bundle
import androidx.compose.runtime.Composable
import xyz.linplayer.app.data.AppState
import xyz.linplayer.app.ui.components.WatchPartyReturnSignal

class MobileActivity : MainActivity() {
    override val isTvMode: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleWatchPartyReturn(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleWatchPartyReturn(intent)
    }

    private fun handleWatchPartyReturn(intent: Intent?) {
        if (intent?.getBooleanExtra(WatchPartyReturnSignal.EXTRA_RETURN, false) == true) {
            intent.removeExtra(WatchPartyReturnSignal.EXTRA_RETURN)
            WatchPartyReturnSignal.trigger()
        }
    }

    @Composable
    override fun RootContent(app: AppState) {
        PhoneRoot(app)
    }
}
