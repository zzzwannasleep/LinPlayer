package xyz.linplayer.tvlegacy

import android.graphics.Typeface
import android.os.Bundle
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.content.res.AppCompatResources
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import xyz.linplayer.tvlegacy.data.UiPrefs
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

    private lateinit var topNavBar: View
    private lateinit var topNavDivider: View
    private lateinit var topNavPrimary: LinearLayout
    private lateinit var topNavUtility: LinearLayout
    private lateinit var activeServerBadge: TextView

    private val navTabs = LinkedHashMap<Int, TextView>()
    private var showingUhdTab: Boolean? = null

    private var lastBackAtMs: Long = 0L
    private var currentToast: Toast? = null
    private var booted: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(
            if (UiPrefs.theme.value == "light") {
                R.style.Theme_LinPlayerTvLegacy_Light
            } else {
                R.style.Theme_LinPlayerTvLegacy
            },
        )
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_tv_legacy)

        topNavBar = findViewById(R.id.topNavBar)
        topNavDivider = findViewById(R.id.topNavDivider)
        topNavPrimary = findViewById(R.id.topNavPrimary)
        topNavUtility = findViewById(R.id.topNavUtility)
        activeServerBadge = findViewById(R.id.tvActiveServerBadge)

        rebuildTopNavTabs(showUhd = false)

        nav.onChanged = TvNavStack.OnStackChangedListener { entry, _, _ ->
            renderRoute(entry)
        }

        observeAppState()

        if (savedInstanceState == null) {
            renderRoute(nav.top)
        }

        lifecycleScope.launch {
            TvLegacyApp.appState.boot()
            runCatching { TvLegacyApp.appState.call("companion.start") }
            booted = true
            updateTopNavVisibility()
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
                rebuildTopNavTabs(showUhd = isUhd)
            }
        }
        lifecycleScope.launch {
            state.activeAccount.collectLatest { acc ->
                activeServerBadge.text = acc?.name?.ifBlank { acc.server } ?: getString(R.string.tv_no_server)
            }
        }
        lifecycleScope.launch {
            state.hasAnyAccount.collectLatest { hasAny ->
                updateTopNavVisibility()
                if (booted && hasAny && nav.top.route == TvRoute.Onboarding) {
                    nav.resetTo(TvRoute.Home)
                }
            }
        }
    }

    private fun buildPrimaryNavItems(showUhd: Boolean): List<NavItem> {
        val list = mutableListOf(
            NavItem(1, getString(R.string.nav_home)),
            NavItem(2, getString(R.string.nav_library)),
            NavItem(3, getString(R.string.nav_favorites)),
            NavItem(4, getString(R.string.nav_discover)),
            NavItem(5, getString(R.string.nav_downloads)),
        )
        if (showUhd) {
            list += NavItem(8, getString(R.string.nav_uhd))
        }
        return list
    }

    private fun buildUtilityNavItems(): List<NavItem> = listOf(
        NavItem(0, getString(R.string.nav_search)),
        NavItem(6, getString(R.string.nav_servers)),
        NavItem(7, getString(R.string.nav_settings)),
    )

    private fun rebuildTopNavTabs(showUhd: Boolean) {
        if (showingUhdTab == showUhd && navTabs.isNotEmpty()) {
            updateActiveTab(nav.top.route.rail)
            return
        }
        showingUhdTab = showUhd

        val focusedRail = navTabs.entries.firstOrNull { it.value.isFocused }?.key

        topNavPrimary.removeAllViews()
        topNavUtility.removeAllViews()
        navTabs.clear()

        val density = resources.displayMetrics.density
        val tabHeight = (34 * density).toInt()
        val padH = (14 * density).toInt()
        val tabGap = (4 * density).toInt()
        val textColors = AppCompatResources.getColorStateList(this, R.color.tv_nav_item_text)

        fun addTabs(container: LinearLayout, items: List<NavItem>) {
            items.forEachIndexed { index, item ->
                val tab = TextView(this).apply {
                    id = View.generateViewId()
                    text = item.label
                    gravity = Gravity.CENTER
                    maxLines = 1
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setPadding(padH, 0, padH, 0)
                    isFocusable = true
                    isClickable = true
                    isFocusableInTouchMode = false
                    background = AppCompatResources.getDrawable(this@TvLegacyActivity, R.drawable.bg_top_nav_item)
                    if (textColors != null) {
                        setTextColor(textColors)
                    }
                    setOnClickListener {
                        nav.rail(railRoute(item.railIndex))
                    }
                }
                val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, tabHeight).apply {
                    if (index > 0) marginStart = tabGap
                }
                container.addView(tab, lp)
                navTabs[item.railIndex] = tab
            }
        }

        addTabs(topNavPrimary, buildPrimaryNavItems(showUhd))
        addTabs(topNavUtility, buildUtilityNavItems())

        val orderedTabs = navTabs.values.toList()
        orderedTabs.forEachIndexed { i, tab ->
            tab.nextFocusLeftId = if (i > 0) orderedTabs[i - 1].id else tab.id
            tab.nextFocusRightId = if (i < orderedTabs.lastIndex) orderedTabs[i + 1].id else tab.id
            tab.nextFocusUpId = tab.id
            tab.nextFocusDownId = R.id.fragmentContainer
        }

        updateActiveTab(nav.top.route.rail)

        if (focusedRail != null) {
            (navTabs[focusedRail] ?: navTabs[nav.top.route.rail])?.requestFocus()
        }
    }

    private fun updateActiveTab(activeRail: Int) {
        navTabs.forEach { (railIndex, tab) ->
            val isActive = railIndex == activeRail
            tab.isActivated = isActive
            tab.setTypeface(null, if (isActive) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    private fun updateTopNavVisibility(route: TvRoute = nav.top.route) {
        val showNav = route.rail >= 0 && TvLegacyApp.appState.hasAnyAccount.value
        topNavBar.visibility = if (showNav) View.VISIBLE else View.GONE
        topNavDivider.visibility = if (showNav) View.VISIBLE else View.GONE
        if (showNav) {
            updateActiveTab(route.rail)
        }
    }

    private fun renderRoute(entry: TvNavStack.Entry) {
        val route = entry.route
        updateTopNavVisibility(route)

        val tag = "route_${entry.id}"
        val fragment = createFragment(route)
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragmentContainer, fragment, tag)
            .commitAllowingStateLoss()

        topNavBar.post {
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
        if (topNavBar.visibility != View.VISIBLE) return
        val target = navTabs[nav.top.route.rail] ?: navTabs.values.firstOrNull()
        target?.requestFocus()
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
}
