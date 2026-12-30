package xyz.linplayer.tvlegacy.plugin

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import xyz.linplayer.app.core.toJsonObject
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.data.arr
import xyz.linplayer.tvlegacy.data.bool
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.nav.TvRoute
import xyz.linplayer.tvlegacy.ui.common.BaseTvFragment
import xyz.linplayer.tvlegacy.ui.common.FocusEffects
import xyz.linplayer.tvlegacy.ui.settings.showTextInputDialog

class PluginsFragment : BaseTvFragment() {

    private data class InstalledPlugin(
        val id: String,
        val name: String,
        val version: String,
        val author: String,
        val description: String,
        val enabled: Boolean,
        val status: String,
        val pageTarget: String?,
    )

    private data class MarketPlugin(
        val id: String,
        val name: String,
        val description: String,
        val author: String,
        val repo: String,
        val repoName: String,
        val bestVersion: String,
        val installedVersion: String,
    )

    private lateinit var tvTitle: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvEmpty: TextView
    private lateinit var btnInstalled: Button
    private lateinit var btnMarket: Button
    private lateinit var btnAddRepo: Button
    private lateinit var btnRefresh: Button
    private lateinit var rvPlugins: RecyclerView

    private val adapter = PluginListAdapter()
    private var showMarketTab = false
    private var installedList: List<InstalledPlugin> = emptyList()
    private var marketList: List<MarketPlugin> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showMarketTab = arguments?.getBoolean(ARG_EXTENSIONS_ONLY, false) == true
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_plugins, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        tvTitle = view.findViewById(R.id.tvPluginsTitle)
        tvStatus = view.findViewById(R.id.tvPluginsStatus)
        tvEmpty = view.findViewById(R.id.tvPluginsEmpty)
        btnInstalled = view.findViewById(R.id.btnTabInstalled)
        btnMarket = view.findViewById(R.id.btnTabMarket)
        btnAddRepo = view.findViewById(R.id.btnAddRepo)
        btnRefresh = view.findViewById(R.id.btnRefreshPlugins)
        rvPlugins = view.findViewById(R.id.rvPlugins)

        tvTitle.text = if (showMarketTab) "插件市场与扩展" else "插件管理"

        FocusEffects.bind(btnInstalled, scale = 1.04f)
        FocusEffects.bind(btnMarket, scale = 1.04f)
        FocusEffects.bind(btnAddRepo, scale = 1.04f)
        FocusEffects.bind(btnRefresh, scale = 1.04f)

        rvPlugins.layoutManager = LinearLayoutManager(requireContext())
        rvPlugins.itemAnimator = null
        rvPlugins.adapter = adapter

        btnInstalled.setOnClickListener {
            showMarketTab = false
            updateTabStyles()
            loadData(refreshMarket = false)
        }
        btnMarket.setOnClickListener {
            showMarketTab = true
            updateTabStyles()
            loadData(refreshMarket = false)
        }
        btnAddRepo.setOnClickListener { promptAddRepo() }
        btnRefresh.setOnClickListener { loadData(refreshMarket = showMarketTab) }

        updateTabStyles()
        loadData(refreshMarket = false)
    }

    private fun updateTabStyles() {
        val ctx = requireContext()
        val activeColor = ContextCompat.getColor(ctx, R.color.tv_accent)
        val normalColor = ContextCompat.getColor(ctx, R.color.tv_text_primary)
        btnInstalled.setTextColor(if (!showMarketTab) activeColor else normalColor)
        btnMarket.setTextColor(if (showMarketTab) activeColor else normalColor)
        btnInstalled.isActivated = !showMarketTab
        btnMarket.isActivated = showMarketTab
    }

    private fun loadData(refreshMarket: Boolean) {
        tvStatus.visibility = View.VISIBLE
        tvStatus.text = if (showMarketTab) "正在加载插件市场…" else "正在加载已安装插件…"
        viewLifecycleOwner.lifecycleScope.launch {
            if (showMarketTab) {
                loadMarket(refreshMarket)
            } else {
                loadInstalled()
            }
        }
    }

    private suspend fun loadInstalled() {
        val sidebarPages = runCatching { appState.call("plugin.sidebar") }.getOrNull().arr()
            .mapNotNull { it.obj() }
            .associate {
                val pid = it.str("pluginId") ?: it.str("plugin_id") ?: it.str("plugin").orEmpty()
                val target = it.str("page") ?: it.str("target") ?: it.str("id").orEmpty()
                pid to target
            }

        runCatching { appState.call("plugin.list", toJsonObject(mapOf("with_updates" to false))) }
            .onSuccess { res ->
                val list = res.obj()?.get("plugins").arr().mapNotNull { el ->
                    val o = el.obj() ?: return@mapNotNull null
                    val id = o.str("id") ?: return@mapNotNull null
                    InstalledPlugin(
                        id = id,
                        name = o.str("name")?.ifBlank { id } ?: id,
                        version = o.str("version").orEmpty(),
                        author = o.str("author").orEmpty(),
                        description = o.str("description").orEmpty(),
                        enabled = o.bool("enabled"),
                        status = o.str("status").orEmpty(),
                        pageTarget = sidebarPages[id]?.takeIf { it.isNotBlank() },
                    )
                }
                installedList = list
                tvStatus.text = "共 ${list.size} 个已安装插件（点击条目进行启停、打开页面或卸载）"
                renderInstalled()
            }
            .onFailure { err ->
                tvStatus.text = "加载失败：${err.message}"
                installedList = emptyList()
                renderInstalled()
            }
    }

    private suspend fun loadMarket(refresh: Boolean) {
        runCatching { appState.call("plugin.market", toJsonObject(mapOf("refresh" to refresh))) }
            .onSuccess { res ->
                val entries = res.obj()?.get("entries").arr().mapNotNull { el ->
                    val o = el.obj() ?: return@mapNotNull null
                    val id = o.str("id") ?: return@mapNotNull null
                    val best = o["best"].obj()
                    MarketPlugin(
                        id = id,
                        name = o.str("name")?.ifBlank { id } ?: id,
                        description = o.str("description").orEmpty(),
                        author = o.str("author").orEmpty(),
                        repo = o.str("repo").orEmpty(),
                        repoName = o.str("repoName").orEmpty(),
                        bestVersion = best.str("version").orEmpty(),
                        installedVersion = o.str("installed").orEmpty(),
                    )
                }
                marketList = entries
                tvStatus.text = "市场共 ${entries.size} 个可用插件（点击条目安装或更新）"
                renderMarket()
            }
            .onFailure { err ->
                tvStatus.text = "加载市场失败：${err.message}"
                marketList = emptyList()
                renderMarket()
            }
    }

    private fun renderInstalled() {
        val rows = installedList.map { p ->
            val sub = buildString {
                if (p.version.isNotBlank()) append("v${p.version}")
                if (p.author.isNotBlank()) append(" · ${p.author}")
                if (p.description.isNotBlank()) append(" · ${p.description}")
            }
            PluginRowUi(
                title = p.name,
                subtitle = sub,
                badge = if (p.enabled) "已启用" else "已停用",
                badgeOk = p.enabled,
                onClick = { showInstalledActions(p) },
            )
        }
        submitRows(rows, "暂无已安装插件，可切换到「插件市场」浏览安装")
    }

    private fun renderMarket() {
        val rows = marketList.map { m ->
            val sub = buildString {
                if (m.bestVersion.isNotBlank()) append("v${m.bestVersion}")
                if (m.repoName.isNotBlank()) append(" · ${m.repoName}")
                if (m.description.isNotBlank()) append(" · ${m.description}")
            }
            val installed = m.installedVersion.isNotBlank()
            PluginRowUi(
                title = m.name,
                subtitle = sub,
                badge = if (installed) "已装 v${m.installedVersion}" else "安装",
                badgeOk = installed,
                onClick = { installMarketPlugin(m) },
            )
        }
        submitRows(rows, "当前仓库暂无可用插件，可点击「添加仓库」订阅扩展源")
    }

    private fun submitRows(rows: List<PluginRowUi>, emptyText: String) {
        adapter.submit(rows)
        if (rows.isEmpty()) {
            rvPlugins.visibility = View.GONE
            tvEmpty.visibility = View.VISIBLE
            tvEmpty.text = emptyText
        } else {
            tvEmpty.visibility = View.GONE
            rvPlugins.visibility = View.VISIBLE
        }
    }

    private fun showInstalledActions(p: InstalledPlugin) {
        val options = ArrayList<Pair<String, () -> Unit>>()
        options += (if (p.enabled) "停用插件" else "启用插件") to {
            togglePluginEnabled(p.id, !p.enabled)
        }
        val page = p.pageTarget ?: "main"
        if (p.enabled) {
            options += "打开插件页面" to {
                host?.navigate(TvRoute.PluginPage(id = p.id, page = page, title = p.name))
            }
        }
        options += "卸载插件" to { confirmUninstall(p) }

        AlertDialog.Builder(requireContext(), R.style.TvDialogTheme)
            .setTitle("${p.name} (${p.id})")
            .setItems(options.map { it.first }.toTypedArray()) { _, which ->
                options.getOrNull(which)?.second?.invoke()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun togglePluginEnabled(id: String, enable: Boolean) {
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                appState.call("plugin.setEnabled", toJsonObject(mapOf("id" to id, "enabled" to enable)))
            }.onSuccess {
                host?.showToast(if (enable) "已启用插件" else "已停用插件")
                loadInstalled()
            }.onFailure { host?.showToast("操作失败：${it.message}") }
        }
    }

    private fun confirmUninstall(p: InstalledPlugin) {
        AlertDialog.Builder(requireContext(), R.style.TvDialogTheme)
            .setTitle("卸载 ${p.name}？")
            .setMessage("卸载后将移除该插件及其缓存。")
            .setPositiveButton("卸载") { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    runCatching {
                        appState.call("plugin.uninstall", toJsonObject(mapOf("id" to p.id, "delete_data" to false)))
                    }.onSuccess {
                        host?.showToast("已卸载 ${p.name}")
                        loadInstalled()
                    }.onFailure { host?.showToast("卸载失败：${it.message}") }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun installMarketPlugin(m: MarketPlugin) {
        if (m.bestVersion.isBlank() || m.repo.isBlank()) {
            host?.showToast("该插件暂无适配当前平台的版本")
            return
        }
        host?.showToast("正在安装 ${m.name} v${m.bestVersion}…")
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                appState.call(
                    "plugin.installFromRepo",
                    toJsonObject(mapOf("repo" to m.repo, "id" to m.id, "version" to m.bestVersion)),
                )
            }.onSuccess {
                host?.showToast("已安装 ${m.name}")
                loadMarket(refresh = false)
            }.onFailure { host?.showToast("安装失败：${it.message}") }
        }
    }

    private fun promptAddRepo() {
        showTextInputDialog(
            ctx = requireContext(),
            title = "添加插件仓库 URL",
            initial = "",
            hint = "https://.../index.json",
        ) { url ->
            val clean = url.trim()
            if (clean.isBlank()) return@showTextInputDialog
            viewLifecycleOwner.lifecycleScope.launch {
                runCatching { appState.call("plugin.addRepo", toJsonObject(mapOf("url" to clean))) }
                    .onSuccess {
                        host?.showToast("已添加仓库")
                        showMarketTab = true
                        updateTabStyles()
                        loadMarket(refresh = true)
                    }
                    .onFailure { host?.showToast("添加仓库失败：${it.message}") }
            }
        }
    }

    private data class PluginRowUi(
        val title: String,
        val subtitle: String,
        val badge: String,
        val badgeOk: Boolean,
        val onClick: () -> Unit,
    )

    private class PluginListAdapter : RecyclerView.Adapter<PluginListAdapter.VH>() {
        private val items = ArrayList<PluginRowUi>()

        fun submit(list: List<PluginRowUi>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_setting_row, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            holder.bind(items[position])
        }

        class VH(itemView: View) : RecyclerView.ViewHolder(itemView) {
            private val tvTitle: TextView = itemView.findViewById(R.id.tvRowTitle)
            private val tvSub: TextView = itemView.findViewById(R.id.tvRowSubtitle)
            private val tvValue: TextView = itemView.findViewById(R.id.tvRowValue)

            init {
                FocusEffects.bind(itemView, scale = 1.02f)
            }

            fun bind(row: PluginRowUi) {
                val ctx = itemView.context
                tvTitle.text = row.title
                tvSub.text = row.subtitle
                tvSub.visibility = if (row.subtitle.isBlank()) View.GONE else View.VISIBLE
                tvValue.text = row.badge
                tvValue.visibility = View.VISIBLE
                tvValue.setTextColor(
                    ContextCompat.getColor(ctx, if (row.badgeOk) R.color.tv_status_ok else R.color.tv_accent)
                )
                itemView.setOnClickListener { row.onClick() }
            }
        }
    }

    companion object {
        private const val ARG_EXTENSIONS_ONLY = "extensions_only"

        fun newInstance(extensionsOnly: Boolean = false): PluginsFragment =
            PluginsFragment().apply {
                arguments = Bundle().apply {
                    putBoolean(ARG_EXTENSIONS_ONLY, extensionsOnly)
                }
            }
    }
}
