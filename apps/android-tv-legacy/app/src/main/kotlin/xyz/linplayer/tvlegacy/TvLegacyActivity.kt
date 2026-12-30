package xyz.linplayer.tvlegacy

import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import xyz.linplayer.tvlegacy.nav.TvNavStack
import xyz.linplayer.tvlegacy.nav.TvRoute
import xyz.linplayer.tvlegacy.nav.railRoute
import xyz.linplayer.tvlegacy.player.PlayerFragment
import xyz.linplayer.tvlegacy.plugin.PluginPageFragment
import xyz.linplayer.tvlegacy.plugin.PluginsFragment
import xyz.linplayer.tvlegacy.ui.collections.DownloadsFragment
import xyz.linplayer.tvlegacy.ui.collections.FavoritesFragment
import xyz.linplayer.tvlegacy.ui.collections.HistoryFragment
import xyz.linplayer.tvlegacy.ui.common.BaseTvFragment
import xyz.linplayer.tvlegacy.ui.common.TvHost
import xyz.linplayer.tvlegacy.ui.detail.DetailFragment
import xyz.linplayer.tvlegacy.ui.detail.EpisodeFragment
import xyz.linplayer.tvlegacy.ui.detail.PersonFragment
import xyz.linplayer.tvlegacy.ui.home.HomeFragment
import xyz.linplayer.tvlegacy.ui.library.DiscoverFragment
import xyz.linplayer.tvlegacy.ui.library.LibraryFragment
import xyz.linplayer.tvlegacy.ui.library.UhdFragment
import xyz.linplayer.tvlegacy.ui.local.LocalDirFragment
import xyz.linplayer.tvlegacy.ui.local.LocalPickerFragment
import xyz.linplayer.tvlegacy.ui.local.LocalPosterDetailFragment
import xyz.linplayer.tvlegacy.ui.local.UnmatchedFragment
import xyz.linplayer.tvlegacy.ui.search.SearchFragment
import xyz.linplayer.tvlegacy.ui.servers.AddServerFragment
import xyz.linplayer.tvlegacy.ui.servers.LinesFragment
import xyz.linplayer.tvlegacy.ui.servers.OnboardingFragment
import xyz.linplayer.tvlegacy.ui.servers.ServersFragment
import xyz.linplayer.tvlegacy.ui.settings.SettingsFragment
import xyz.linplayer.tvlegacy.ui.source.SourceCategoryFragment
import xyz.linplayer.tvlegacy.ui.source.SourceDetailFragment

class TvLegacyActivity : AppCompatActivity(), TvHost {

    override val nav: TvNavStack = TvNavStack(TvRoute.Home)

    private lateinit var navRailPanel: View
    private lateinit var navRailDivider: View
    private lateinit var navRailList: RecyclerView
    private lateinit var activeServerBadge: TextView
    private lateinit var navAdapter: NavRailAdapter

    private var lastBackAtMs: Long = 0L
    private var currentToast: Toast? = null
    private var booted: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_tv_legacy)

        navRailPanel = findViewById(R.id.navRailPanel)
        navRailDivider = findViewById(R.id.navRailDivider)
        navRailList = findViewById(R.id.navRailList)
        activeServerBadge = findViewById(R.id.tvActiveServerBadge)

        navAdapter = NavRailAdapter(
            items = buildNavItems(showUhd = false),
            onSelected = { item ->
                nav.rail(railRoute(item.railIndex))
            },
        )
        navRailList.layoutManager = LinearLayoutManager(this)
        navRailList.itemAnimator = null
        navRailList.adapter = navAdapter

        nav.onChanged = TvNavStack.OnStackChangedListener { entry, _, _ ->
            renderRoute(entry)
        }

        observeAppState()

        if (savedInstanceState == null) {
            renderRoute(nav.top)
        }

        lifecycleScope.launch {
            TvLegacyApp.appState.boot()
            booted = true
            if (!TvLegacyApp.appState.hasAnyAccount.value && nav.top.route == TvRoute.Home) {
                nav.resetTo(TvRoute.Onboarding)
            }
        }
    }

    private fun observeAppState() {
        val state = TvLegacyApp.appState
        lifecycleScope.launch {
            state.toasts.collect { msg ->
                showToast(msg.text)
            }
        }
        lifecycleScope.launch {
            state.isUhdFlow.collectLatest { isUhd ->
                navAdapter.updateItems(buildNavItems(showUhd = isUhd), nav.top.route.rail)
            }
        }
        lifecycleScope.launch {
            state.activeAccount.collectLatest { acc ->
                activeServerBadge.text = acc?.name?.ifBlank { acc.server } ?: getString(R.string.tv_no_server)
            }
        }
        lifecycleScope.launch {
            state.hasAnyAccount.collectLatest { hasAny ->
                if (booted && hasAny && nav.top.route == TvRoute.Onboarding) {
                    nav.resetTo(TvRoute.Home)
                }
            }
        }
    }

    private fun buildNavItems(showUhd: Boolean): List<NavItem> {
        val list = mutableListOf(
            NavItem(0, getString(R.string.nav_search)),
            NavItem(1, getString(R.string.nav_home)),
            NavItem(2, getString(R.string.nav_library)),
            NavItem(3, getString(R.string.nav_favorites)),
            NavItem(4, getString(R.string.nav_discover)),
        )
        if (showUhd) {
            list += NavItem(8, getString(R.string.nav_uhd))
        }
        list += listOf(
            NavItem(5, getString(R.string.nav_downloads)),
            NavItem(6, getString(R.string.nav_servers)),
            NavItem(7, getString(R.string.nav_settings)),
        )
        return list
    }

    private fun renderRoute(entry: TvNavStack.Entry) {
        val route = entry.route
        val showRail = route.rail >= 0
        navRailPanel.visibility = if (showRail) View.VISIBLE else View.GONE
        navRailDivider.visibility = if (showRail) View.VISIBLE else View.GONE
        if (showRail) {
            navAdapter.setActiveRail(route.rail)
        }

        val tag = "route_${entry.id}"
        val fragment = createFragment(route)
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragmentContainer, fragment, tag)
            .commitAllowingStateLoss()

        navRailList.post {
            val contentRoot = findViewById<View>(R.id.fragmentContainer)
            if (entry.focusMemory.hasSavedFocus) {
                entry.focusMemory.restoreView(contentRoot)
            }
        }
    }

    private fun createFragment(route: TvRoute): Fragment = when (route) {
        TvRoute.Onboarding -> OnboardingFragment.newInstance()
        TvRoute.Search -> SearchFragment.newInstance()
        TvRoute.Home -> HomeFragment.newInstance()
        is TvRoute.Library -> LibraryFragment.newInstance(route.viewId, route.title)
        TvRoute.Favorites -> FavoritesFragment.newInstance()
        TvRoute.History -> HistoryFragment.newInstance()
        TvRoute.Discover -> DiscoverFragment.newInstance()
        TvRoute.Downloads -> DownloadsFragment.newInstance()
        TvRoute.Servers -> ServersFragment.newInstance()
        TvRoute.Settings -> SettingsFragment.newInstance()
        TvRoute.Uhd -> UhdFragment.newInstance()
        is TvRoute.Lines -> LinesFragment.newInstance(route.serverId, route.name)
        TvRoute.AddServer -> AddServerFragment.newInstance()
        TvRoute.LocalPicker -> LocalPickerFragment.newInstance()
        is TvRoute.LocalDir -> LocalDirFragment.newInstance(route.dirId, route.trail)
        is TvRoute.Unmatched -> UnmatchedFragment.newInstance(route.serverId)
        is TvRoute.LocalPosterDetail -> LocalPosterDetailFragment.newInstance(route.itemId, route.type)
        is TvRoute.Detail -> DetailFragment.newInstance(route.itemId, route.type)
        is TvRoute.Person -> PersonFragment.newInstance(route.personId, route.name, route.role, route.avatarUrl)
        is TvRoute.Episode -> EpisodeFragment.newInstance(route.itemId)
        is TvRoute.Player -> PlayerFragment.newInstance(route)
        is TvRoute.SourceCategory -> SourceCategoryFragment.newInstance(route.serverId, route.cat)
        is TvRoute.SourceDetail -> SourceDetailFragment.newInstance(route)
        TvRoute.Plugins -> PluginsFragment.newInstance(extensionsOnly = false)
        TvRoute.Extensions -> PluginsFragment.newInstance(extensionsOnly = true)
        is TvRoute.PluginPage -> PluginPageFragment.newInstance(route.id, route.page, route.title)
    }

    private fun currentBaseFragment(): BaseTvFragment? =
        supportFragmentManager.findFragmentById(R.id.fragmentContainer) as? BaseTvFragment

    override fun showToast(message: String) {
        if (message.isBlank()) return
        runOnUiThread {
            currentToast?.cancel()
            currentToast = Toast.makeText(this, message, Toast.LENGTH_SHORT).also { it.show() }
        }
    }

    override fun requestNavRailFocus() {
        if (navRailPanel.visibility != View.VISIBLE) return
        val pos = navAdapter.activeAdapterPosition()
        if (pos >= 0) {
            navRailList.scrollToPosition(pos)
            navRailList.post {
                navRailList.findViewHolderForAdapterPosition(pos)?.itemView?.requestFocus()
            }
        } else {
            navRailList.requestFocus()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val frag = currentBaseFragment()
        if (frag != null && frag.onTvKeyDown(keyCode, event)) return true

        if (keyCode == KeyEvent.KEYCODE_MENU) {
            if (frag != null && frag.onTvMenuPressed()) return true
        }

        if (keyCode == KeyEvent.KEYCODE_BACK) {
            handleBack()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        handleBack()
    }

    private fun handleBack() {
        val frag = currentBaseFragment()
        if (frag != null && frag.onTvBackPressed()) return

        if (nav.pop()) return

        val now = SystemClock.uptimeMillis()
        if (now - lastBackAtMs < 2000L) {
            finish()
        } else {
            lastBackAtMs = now
            showToast(getString(R.string.exit_confirm_toast))
        }
    }

    private data class NavItem(val railIndex: Int, val label: String)

    private class NavRailAdapter(
        private var items: List<NavItem>,
        private val onSelected: (NavItem) -> Unit,
    ) : RecyclerView.Adapter<NavRailAdapter.VH>() {

        private var activeRail: Int = 1

        fun updateItems(newItems: List<NavItem>, active: Int) {
            items = newItems
            activeRail = active
            notifyDataSetChanged()
        }

        fun setActiveRail(rail: Int) {
            if (activeRail == rail) return
            activeRail = rail
            notifyDataSetChanged()
        }

        fun activeAdapterPosition(): Int = items.indexOfFirst { it.railIndex == activeRail }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_nav_rail, parent, false) as TextView
            return VH(view)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.label.text = item.label
            val isActive = item.railIndex == activeRail
            holder.label.isActivated = isActive
            holder.label.setTextColor(
                holder.label.context.getColorCompat(
                    if (isActive) R.color.tv_accent else R.color.tv_text_primary,
                ),
            )
            holder.label.setOnClickListener { onSelected(item) }
        }

        class VH(val label: TextView) : RecyclerView.ViewHolder(label)
    }
}

private fun android.content.Context.getColorCompat(resId: Int): Int =
    androidx.core.content.ContextCompat.getColor(this, resId)
