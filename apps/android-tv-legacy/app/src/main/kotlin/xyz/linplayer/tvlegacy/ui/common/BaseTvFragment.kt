package xyz.linplayer.tvlegacy.ui.common

import android.view.KeyEvent
import androidx.fragment.app.Fragment
import xyz.linplayer.app.core.CoreClient
import xyz.linplayer.tvlegacy.TvLegacyApp
import xyz.linplayer.tvlegacy.data.AppState
import xyz.linplayer.tvlegacy.nav.TvNavStack
import xyz.linplayer.tvlegacy.nav.TvRoute

interface TvHost {
    val nav: TvNavStack
    fun navigate(route: TvRoute) = nav.push(route)
    fun openPlayer(route: TvRoute.Player) = nav.push(route)
    fun goBack(): Boolean = nav.pop()
    fun showToast(message: String)
    fun requestNavRailFocus()
}

abstract class BaseTvFragment : Fragment() {
    protected val host: TvHost? get() = activity as? TvHost
    protected val appState: AppState get() = TvLegacyApp.appState
    protected val core: CoreClient get() = TvLegacyApp.core

    /** Return true if the fragment handled the Back button itself. */
    open fun onTvBackPressed(): Boolean = false

    /** Return true if the fragment handled the Menu button itself. */
    open fun onTvMenuPressed(): Boolean = false

    /** Return true if the fragment handled a key-down event. */
    open fun onTvKeyDown(keyCode: Int, event: KeyEvent): Boolean = false
}
