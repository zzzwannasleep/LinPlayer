package xyz.linplayer.tvlegacy.ui.servers

import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.util.Base64
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.core.CoreException
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.data.ToastKind
import xyz.linplayer.tvlegacy.data.arr
import xyz.linplayer.tvlegacy.data.bool
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.data.strList
import xyz.linplayer.tvlegacy.nav.TvRoute
import xyz.linplayer.tvlegacy.ui.common.BaseTvFragment
import xyz.linplayer.tvlegacy.ui.common.FocusEffects
import xyz.linplayer.tvlegacy.ui.common.QrCodeHelper

class ServersFragment : BaseTvFragment() {

    private var rvServers: RecyclerView? = null
    private var tvStatus: TextView? = null
    private var tvCount: TextView? = null
    private lateinit var adapter: ServerAdapter
    private var accounts: List<JsonObject> = emptyList()
    private var probeMap: Map<String, Boolean> = emptyMap()
    private var qrPollJob: Job? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_servers, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        rvServers = view.findViewById(R.id.rvServers)
        tvStatus = view.findViewById(R.id.tvStatus)
        tvCount = view.findViewById(R.id.tvCount)

        val btnAddEmby = view.findViewById<Button>(R.id.btnAddEmby)
        val btnMountLocal = view.findViewById<Button>(R.id.btnMountLocal)
        val btnMountCloud = view.findViewById<Button>(R.id.btnMountCloud)
        FocusEffects.bind(btnAddEmby)
        FocusEffects.bind(btnMountLocal)
        FocusEffects.bind(btnMountCloud)

        btnAddEmby.setOnClickListener { host?.navigate(TvRoute.AddServer) }
        btnMountLocal.setOnClickListener { host?.navigate(TvRoute.LocalPicker) }
        btnMountCloud.setOnClickListener { openCloudDrivePicker() }

        adapter = ServerAdapter { obj -> showServerActions(obj) }
        rvServers?.apply {
            layoutManager = GridLayoutManager(requireContext(), 3)
            itemAnimator = null
            adapter = this@ServersFragment.adapter
        }

        loadAccounts()
    }

    private fun loadAccounts() {
        viewLifecycleOwner.lifecycleScope.launch {
            accounts = runCatching { appState.call("account.listAccounts") }
                .getOrNull().arr().mapNotNull { it.obj() }
            renderList()
            launch {
                val res = runCatching { appState.call("account.probeAccounts") }.getOrNull().arr()
                probeMap = res.mapNotNull { it.obj() }
                    .mapNotNull { o -> o.str("server")?.let { it to o.bool("ok") } }
                    .toMap()
                adapter.update(accounts, probeMap)
            }
        }
    }

    private fun renderList() {
        tvCount?.text = "${accounts.size} 个服务器 · 按确认键操作"
        if (accounts.isEmpty()) {
            tvStatus?.visibility = View.VISIBLE
            tvStatus?.text = "还没有添加任何服务器，点击上方按钮添加 Emby、本机目录或网盘"
        } else {
            tvStatus?.visibility = View.GONE
        }
        adapter.update(accounts, probeMap)
    }

    private fun showServerActions(o: JsonObject) {
        val id = o.str("server") ?: return
        val name = o.str("name")?.takeIf { it.isNotBlank() } ?: id
        val kind = o.str("source_kind") ?: o.str("kind") ?: "emby"
        val isLocal = kind == "local"
        val isCloud = kind.lowercase() in CLOUD_KINDS
        val isPlugin = o["plugin"] != null
        val isScrapable = isLocal || isCloud
        val isActive = o.bool("active") || o.bool("is_active")

        val actions = mutableListOf<Pair<String, () -> Unit>>()
        if (!isActive) {
            actions += "切换到此服务器" to { switchToServer(id, name, isScrapable) }
        }
        if (!isLocal && !isCloud && !isPlugin) {
            val lineCount = o["lines"].arr().size.coerceAtLeast(1)
            actions += "线路管理 ($lineCount 条)" to { host?.navigate(TvRoute.Lines(id, name)) }
        }
        if (isScrapable) {
            actions += "开启/关闭海报墙刮削" to { toggleScrape(id) }
            actions += "立即扫描媒体库" to { triggerScan(id) }
        }
        if (isCloud) {
            actions += "切换存储空间" to { openCloudSpaces(id) }
        }
        if (!isLocal && !isCloud) {
            val agg = o.bool("aggregate")
            actions += (if (agg) "允许聚合：开（点击关闭）" else "允许聚合：关（点击开启）") to {
                toggleAggregate(id, !agg)
            }
        }
        actions += "修改名称" to { editField(id, "name", "修改名称", name) }
        actions += "修改备注" to { editField(id, "remark", "修改备注", o.str("remark") ?: "") }
        actions += "删除此服务器" to { confirmDelete(id, name) }

        AlertDialog.Builder(requireContext(), R.style.TvDialogTheme)
            .setTitle(name)
            .setItems(actions.map { it.first }.toTypedArray()) { _, which ->
                actions[which].second.invoke()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun switchToServer(id: String, name: String, jumpHome: Boolean) {
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching { appState.call("account.setActiveServer", jsonObj("server_id" to id)) }
                .onSuccess {
                    appState.refreshSession()
                    appState.toast("已切换到「$name」", ToastKind.Ok)
                    loadAccounts()
                    if (jumpHome) host?.nav?.rail(TvRoute.Home)
                }
                .onFailure { appState.report(it) }
        }
    }

    private fun toggleScrape(serverId: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            val cur = runCatching {
                appState.call("localmedia.getSourceConfig", jsonObj("server_id" to serverId))
            }.getOrNull().obj()?.bool("enabled") ?: false
            val want = !cur
            runCatching {
                appState.call(
                    "localmedia.setSourceConfig",
                    jsonObj("server_id" to serverId, "enabled" to want, "default_view" to if (want) "library" else "folder"),
                )
            }.onSuccess {
                appState.toast(if (want) "已开启海报墙刮削" else "已切回文件夹模式", ToastKind.Ok)
            }.onFailure { appState.report(it) }
        }
    }

    private fun triggerScan(serverId: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching { appState.call("localmedia.scan", jsonObj("server_id" to serverId)) }
                .onSuccess { appState.toast("已触发媒体库扫描", ToastKind.Info) }
                .onFailure { appState.report(it) }
        }
    }

    private fun openCloudSpaces(serverId: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            val spaces = runCatching {
                appState.call("clouddrive.listSpaces", jsonObj("server_id" to serverId))
            }.getOrNull().obj()?.get("spaces").arr().mapNotNull { it.obj() }
            if (spaces.isEmpty()) {
                appState.toast("该网盘仅有一个默认空间", ToastKind.Info)
                return@launch
            }
            val labels = spaces.map { it.str("name") ?: it.str("id") ?: "" }.toTypedArray()
            AlertDialog.Builder(requireContext(), R.style.TvDialogTheme)
                .setTitle("切换存储空间")
                .setItems(labels) { _, which ->
                    val sid = spaces[which].str("id") ?: return@setItems
                    viewLifecycleOwner.lifecycleScope.launch {
                        runCatching {
                            appState.call("clouddrive.setSpace", jsonObj("server_id" to serverId, "space_id" to sid))
                        }.onSuccess {
                            appState.toast("已切换空间：${labels[which]}", ToastKind.Ok)
                        }.onFailure { appState.report(it) }
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun toggleAggregate(serverId: String, allow: Boolean) {
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                appState.call("source.setAggregate", jsonObj("server_id" to serverId, "allow" to allow))
            }.onSuccess {
                loadAccounts()
            }.onFailure { appState.report(it) }
        }
    }

    private fun editField(serverId: String, field: String, title: String, initial: String) {
        val ctx = requireContext()
        val et = EditText(ctx).apply {
            setText(initial)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        AlertDialog.Builder(ctx, R.style.TvDialogTheme)
            .setTitle(title)
            .setView(et)
            .setPositiveButton("保存") { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    runCatching {
                        appState.call("account.updateAccount", jsonObj("server_id" to serverId, field to et.text.toString().trim()))
                    }.onSuccess {
                        appState.toast("已保存", ToastKind.Ok)
                        loadAccounts()
                    }.onFailure { appState.report(it) }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmDelete(serverId: String, name: String) {
        AlertDialog.Builder(requireContext(), R.style.TvDialogTheme)
            .setTitle("删除「$name」？")
            .setMessage("本机上这台服务器的登录信息将被清除，此操作无法撤销。")
            .setPositiveButton("删除") { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    runCatching { appState.call("account.removeAccount", jsonObj("server_id" to serverId)) }
                        .onSuccess {
                            appState.refreshSession()
                            appState.toast("已删除", ToastKind.Ok)
                            loadAccounts()
                        }
                        .onFailure { appState.report(it) }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun openCloudDrivePicker() {
        viewLifecycleOwner.lifecycleScope.launch {
            val drivers = runCatching { appState.call("clouddrive.listDrivers") }
                .getOrNull().obj()?.get("drivers").arr().mapNotNull { it.obj() }
            if (drivers.isEmpty()) {
                appState.toast("暂无可用网盘驱动", ToastKind.Info)
                return@launch
            }
            val names = drivers.map { it.str("name") ?: it.str("kind") ?: "" }.toTypedArray()
            AlertDialog.Builder(requireContext(), R.style.TvDialogTheme)
                .setTitle("选择要挂载的网盘")
                .setItems(names) { _, which ->
                    val d = drivers[which]
                    val kind = d.str("kind") ?: return@setItems
                    val label = d.str("name") ?: kind
                    val modes = d.strList("login_modes")
                    val qrClients = d.strList("qr_clients")
                    if ("qr" in modes) {
                        openCloudQrDialog(kind, label, qrClients.firstOrNull { it == "tv" } ?: qrClients.firstOrNull())
                    } else {
                        openCloudFallbackDialog(kind, label, modes)
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun openCloudQrDialog(kind: String, label: String, qrClient: String?) {
        val ctx = requireContext()
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(36, 28, 36, 20)
        }
        val qrIv = ImageView(ctx).apply {
            setBackgroundColor(Color.WHITE)
            setPadding(12, 12, 12, 12)
            layoutParams = LinearLayout.LayoutParams(320, 320)
        }
        val statusTv = TextView(ctx).apply {
            setTextColor(Color.parseColor("#F2F5F8"))
            textSize = 14f
            gravity = Gravity.CENTER
            text = "正在获取 $label 授权二维码…"
            setPadding(0, 18, 0, 0)
        }
        container.addView(qrIv)
        container.addView(statusTv)

        var sessionId: String? = null
        val dialog = AlertDialog.Builder(ctx, R.style.TvDialogTheme)
            .setTitle("扫码登录 $label")
            .setView(container)
            .setNegativeButton("取消", null)
            .create()

        dialog.setOnDismissListener {
            qrPollJob?.cancel()
            val sid = sessionId
            if (!sid.isNullOrBlank()) {
                appState.bg.launch {
                    runCatching { appState.call("clouddrive.cancelQR", jsonObj("session_id" to sid)) }
                }
            }
        }
        dialog.show()

        qrPollJob?.cancel()
        qrPollJob = viewLifecycleOwner.lifecycleScope.launch {
            val startArgs = buildMap<String, JsonElement> {
                put("kind", JsonPrimitive(kind))
                if (!qrClient.isNullOrBlank()) put("qr_client", JsonPrimitive(qrClient))
            }
            val startRes = runCatching { appState.call("clouddrive.startQR", JsonObject(startArgs)) }
            if (startRes.isFailure) {
                val e = startRes.exceptionOrNull()
                statusTv.text = (e as? CoreException)?.advice ?: e?.message ?: "获取二维码失败"
                return@launch
            }
            val so = startRes.getOrNull().obj()
            val sid = so.str("session_id")
            if (sid.isNullOrBlank()) {
                statusTv.text = "后端未返回扫码会话 ID"
                return@launch
            }
            sessionId = sid
            val bmp = decodeBase64Bitmap(so.str("qr_png_base64"))
                ?: so.str("qr_url")?.let { QrCodeHelper.generate(it, 300) }
            if (bmp != null) qrIv.setImageBitmap(bmp)
            statusTv.text = so.str("tip") ?: "请使用对应网盘 App 扫码登录"

            while (isActive && sessionId == sid) {
                delay(2000)
                val poll = runCatching {
                    appState.call("clouddrive.pollQR", jsonObj("session_id" to sid))
                }.getOrNull().obj() ?: continue
                when (poll.str("status") ?: "waiting") {
                    "scanned" -> statusTv.text = "已扫码，请在手机端确认"
                    "confirmed" -> {
                        sessionId = null
                        dialog.dismiss()
                        appState.toast("已登录「$label」", ToastKind.Ok)
                        appState.refreshSession()
                        loadAccounts()
                        return@launch
                    }
                    "expired" -> {
                        sessionId = null
                        statusTv.text = "二维码已过期，请重新打开"
                        return@launch
                    }
                    "error" -> {
                        sessionId = null
                        statusTv.text = poll.str("message") ?: "扫码登录失败"
                        return@launch
                    }
                }
            }
        }
    }

    private fun openCloudFallbackDialog(kind: String, label: String, modes: List<String>) {
        val ctx = requireContext()
        val isCookie = "cookie" in modes && "password" !in modes
        val layout = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 20, 32, 12)
        }
        val et1 = EditText(ctx).apply {
            hint = if (isCookie) "粘贴 Cookie" else if (kind == "openlist") "服务器地址" else "用户名"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        val et2 = EditText(ctx).apply {
            hint = if (isCookie) "备注名（可选）" else "密码"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        layout.addView(et1)
        layout.addView(et2)

        AlertDialog.Builder(ctx, R.style.TvDialogTheme)
            .setTitle("登录 $label")
            .setView(layout)
            .setPositiveButton("登录") { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    val res = if (isCookie) {
                        runCatching {
                            appState.call("clouddrive.loginCookie", jsonObj("kind" to kind, "cookie" to et1.text.toString().trim(), "name" to et2.text.toString().trim()))
                        }
                    } else {
                        runCatching {
                            appState.call(
                                "clouddrive.loginPassword",
                                jsonObj(
                                    "kind" to kind,
                                    "base_url" to if (kind == "openlist") et1.text.toString().trim() else "",
                                    "username" to if (kind == "openlist") "" else et1.text.toString().trim(),
                                    "password" to et2.text.toString(),
                                ),
                            )
                        }
                    }
                    res.onSuccess {
                        appState.toast("已登录「$label」", ToastKind.Ok)
                        appState.refreshSession()
                        loadAccounts()
                    }.onFailure { appState.report(it) }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun decodeBase64Bitmap(raw: String?): Bitmap? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            val clean = raw.substringAfter("base64,", raw)
            val bytes = Base64.decode(clean, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull()
    }

    private fun jsonObj(vararg pairs: Pair<String, Any>): JsonObject =
        JsonObject(pairs.associate { (k, v) ->
            k to when (v) {
                is JsonElement -> v
                is Number -> JsonPrimitive(v)
                is Boolean -> JsonPrimitive(v)
                else -> JsonPrimitive(v.toString())
            }
        })

    override fun onDestroyView() {
        qrPollJob?.cancel()
        rvServers = null
        tvStatus = null
        tvCount = null
        super.onDestroyView()
    }

    private class ServerAdapter(
        private val onClick: (JsonObject) -> Unit,
    ) : RecyclerView.Adapter<ServerAdapter.VH>() {

        private var items: List<JsonObject> = emptyList()
        private var probes: Map<String, Boolean> = emptyMap()

        fun update(list: List<JsonObject>, probeMap: Map<String, Boolean>) {
            items = list
            probes = probeMap
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_button_focus)
                setPadding(20, 18, 20, 18)
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { setMargins(8, 8, 8, 8) }
                minimumHeight = 128
                gravity = Gravity.CENTER_VERTICAL
            }
            val tvName = TextView(ctx).apply {
                setTextColor(Color.parseColor("#F2F5F8"))
                textSize = 16f
                maxLines = 1
            }
            val tvKind = TextView(ctx).apply {
                setTextColor(Color.parseColor("#9AA6B8"))
                textSize = 12f
                maxLines = 1
                setPadding(0, 6, 0, 0)
            }
            val tvState = TextView(ctx).apply {
                textSize = 12f
                maxLines = 1
                setPadding(0, 8, 0, 0)
            }
            card.addView(tvName)
            card.addView(tvKind)
            card.addView(tvState)
            FocusEffects.bind(card, scale = 1.04f)
            return VH(card, tvName, tvKind, tvState)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val o = items[position]
            val id = o.str("server") ?: ""
            val name = o.str("name")?.takeIf { it.isNotBlank() } ?: id
            val remark = o.str("remark")?.takeIf { it.isNotBlank() }
            val kind = o.str("source_kind") ?: o.str("kind") ?: "emby"
            val active = o.bool("active") || o.bool("is_active")
            val ok = probes[id]

            holder.tvName.text = name
            val tag = when {
                kind == "local" -> "本机文件夹"
                kind == "uhd" -> "UHD"
                kind.lowercase() in CLOUD_KINDS -> "网盘 · $kind"
                o["plugin"] != null -> "插件源"
                else -> "Emby / Jellyfin"
            }
            holder.tvKind.text = if (remark != null) "$tag · $remark" else tag

            val stateText = buildString {
                if (active) append("● 当前使用") else append("未激活")
                when (ok) {
                    true -> append("  · 在线")
                    false -> append("  · 离线")
                    null -> Unit
                }
            }
            holder.tvState.text = stateText
            holder.tvState.setTextColor(
                when {
                    active -> Color.parseColor("#4DA3FF")
                    ok == true -> Color.parseColor("#3DD68C")
                    ok == false -> Color.parseColor("#F26464")
                    else -> Color.parseColor("#6E7B8F")
                },
            )
            holder.itemView.setOnClickListener { onClick(o) }
        }

        override fun getItemCount(): Int = items.size

        class VH(
            root: View,
            val tvName: TextView,
            val tvKind: TextView,
            val tvState: TextView,
        ) : RecyclerView.ViewHolder(root)
    }

    companion object {
        private val CLOUD_KINDS = setOf(
            "openlist", "115", "quark", "uc", "aliyun", "baidu",
            "123pan", "cloud189", "cloud139", "thunder", "pikpak",
            "onedrive", "gdrive",
        )

        fun newInstance(): ServersFragment = ServersFragment()
    }
}
