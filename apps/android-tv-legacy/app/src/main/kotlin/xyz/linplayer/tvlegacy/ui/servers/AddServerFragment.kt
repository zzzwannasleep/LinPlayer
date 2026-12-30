package xyz.linplayer.tvlegacy.ui.servers

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.core.CoreException
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.data.ToastKind
import xyz.linplayer.tvlegacy.data.TvCompanionTextBus
import xyz.linplayer.tvlegacy.data.bool
import xyz.linplayer.tvlegacy.data.long
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.nav.TvRoute
import xyz.linplayer.tvlegacy.ui.common.BaseTvFragment
import xyz.linplayer.tvlegacy.ui.common.FocusEffects
import xyz.linplayer.tvlegacy.ui.common.QrCodeHelper

class AddServerFragment : BaseTvFragment() {

    private var etName: EditText? = null
    private var etServer: EditText? = null
    private var etPath: EditText? = null
    private var tvPathLabel: TextView? = null
    private var etUser: EditText? = null
    private var etPass: EditText? = null
    private var tvHint: TextView? = null
    private var btnConnect: Button? = null
    private var btnTest: Button? = null
    private var btnKindEmby: Button? = null
    private var btnKindUhd: Button? = null
    private var qrBox: View? = null
    private var ivQr: ImageView? = null
    private var tvQrUrl: TextView? = null
    private var tvQrStatus: TextView? = null

    private var focusedEdit: EditText? = null
    private var isUhdMode: Boolean = false
    private var busy: Boolean = false
    private var lastQrUrl: String? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_add_server, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        etName = view.findViewById(R.id.etName)
        etServer = view.findViewById(R.id.etServer)
        etPath = view.findViewById(R.id.etPath)
        tvPathLabel = view.findViewById(R.id.tvPathLabel)
        etUser = view.findViewById(R.id.etUser)
        etPass = view.findViewById(R.id.etPass)
        tvHint = view.findViewById(R.id.tvHint)
        btnConnect = view.findViewById(R.id.btnConnect)
        btnTest = view.findViewById(R.id.btnTest)
        btnKindEmby = view.findViewById(R.id.btnKindEmby)
        btnKindUhd = view.findViewById(R.id.btnKindUhd)
        qrBox = view.findViewById(R.id.qrBox)
        ivQr = view.findViewById(R.id.ivQr)
        tvQrUrl = view.findViewById(R.id.tvQrUrl)
        tvQrStatus = view.findViewById(R.id.tvQrStatus)

        listOfNotNull(btnConnect, btnTest, btnKindEmby, btnKindUhd).forEach { FocusEffects.bind(it) }
        listOfNotNull(etName, etServer, etPath, etUser, etPass).forEach { bindCompanionField(it) }

        btnKindEmby?.setOnClickListener { setMode(false) }
        btnKindUhd?.setOnClickListener { setMode(true) }
        btnConnect?.setOnClickListener { submitConnect() }
        btnTest?.setOnClickListener { testConnection() }

        setMode(false)
        // Initial focus on Connect button so IME does not cover the companion QR code
        btnConnect?.post { btnConnect?.requestFocus() }

        observeCompanionText()
        startCompanionPolling()
    }

    private fun bindCompanionField(et: EditText) {
        et.setOnFocusChangeListener { _, hasFocus ->
            TvCompanionTextBus.onFieldFocusChanged(hasFocus)
            if (hasFocus) focusedEdit = et else if (focusedEdit === et) focusedEdit = null
        }
    }

    private fun setMode(uhd: Boolean) {
        isUhdMode = uhd
        btnKindEmby?.isSelected = !uhd
        btnKindUhd?.isSelected = uhd
        val pathVis = if (uhd) View.GONE else View.VISIBLE
        etPath?.visibility = pathVis
        tvPathLabel?.visibility = pathVis
        btnTest?.visibility = pathVis
        if (uhd && etServer?.text.isNullOrBlank()) {
            etServer?.setText("https://www.uhdnow.com")
        }
        tvHint?.visibility = View.GONE
    }

    private fun observeCompanionText() {
        viewLifecycleOwner.lifecycleScope.launch {
            TvCompanionTextBus.events.collect { ev ->
                val target = focusedEdit ?: etServer
                target?.setText(ev.text)
                target?.setSelection(ev.text.length)
                if (ev.submit && target === etPass) {
                    submitConnect()
                }
            }
        }
    }

    private fun startCompanionPolling() {
        viewLifecycleOwner.lifecycleScope.launch {
            launch {
                core.events.collect { ev ->
                    if (ev.name == "companion.status") {
                        renderCompanion(ev.data.obj())
                    }
                }
            }
            while (isActive) {
                val st = runCatching { appState.call("companion.status") }.getOrNull().obj()
                renderCompanion(st)
                delay(5000)
            }
        }
    }

    private fun renderCompanion(s: JsonObject?) {
        val statusTv = tvQrStatus ?: return
        val urlTv = tvQrUrl ?: return
        val qrIv = ivQr ?: return
        fun hideQr(message: String) {
            qrBox?.visibility = View.GONE
            qrIv.setImageDrawable(null)
            lastQrUrl = null
            urlTv.text = ""
            urlTv.visibility = View.GONE
            statusTv.text = message
        }
        if (s == null) {
            hideQr("正在获取伴侣地址…")
            return
        }
        if (!s.bool("enabled")) {
            hideQr("手机伴侣已关闭")
            return
        }
        val err = s.str("error")
        if (!err.isNullOrBlank()) {
            hideQr("伴侣服务未启动：$err")
            return
        }
        val url = s.str("url")
        if (url.isNullOrBlank()) {
            val port = s.long("port") ?: 0L
            hideQr(if (port > 0L) "未获取到局域网 IP（端口 $port）" else "正在启动手机伴侣服务…")
            return
        }
        qrBox?.visibility = View.VISIBLE
        urlTv.visibility = View.VISIBLE
        urlTv.text = url
        if (url != lastQrUrl) {
            lastQrUrl = url
            qrIv.setImageBitmap(QrCodeHelper.generate(url, 280))
        }
        statusTv.text = if (s.bool("connected")) "已连接 · 正在接收文字" else "等待手机扫码…"
    }

    private fun submitConnect() {
        if (busy) return
        val name = etName?.text?.toString()?.trim().orEmpty()
        val rawServer = etServer?.text?.toString()?.trim().orEmpty()
        val rawPath = etPath?.text?.toString()?.trim().orEmpty()
        val user = etUser?.text?.toString()?.trim().orEmpty()
        val pass = etPass?.text?.toString().orEmpty()

        if (rawServer.isBlank()) {
            showHint("请填写服务器地址")
            return
        }

        busy = true
        btnConnect?.text = "连接中…"
        tvHint?.visibility = View.GONE

        viewLifecycleOwner.lifecycleScope.launch {
            try {
                if (isUhdMode) {
                    if (user.isBlank() || pass.isBlank()) {
                        showHint("请填写 UHD 用户名和密码")
                        return@launch
                    }
                    val base = withScheme(rawServer.ifBlank { "https://www.uhdnow.com" })
                    appState.call(
                        "uhd.login",
                        jsonObj(
                            "server" to base,
                            "username" to user,
                            "password" to pass,
                            "name" to name,
                        ),
                    )
                    appState.toast("已连接 UHD", ToastKind.Ok)
                } else {
                    val finalServer = composeServerUrl(rawServer, rawPath)
                    val normPath = normalizeServerPath(rawPath)
                    val payload = buildMap<String, JsonElement> {
                        put("server", JsonPrimitive(finalServer))
                        if (normPath.isNotEmpty()) put("path", JsonPrimitive(normPath))
                        put("username", JsonPrimitive(user))
                        put("password", JsonPrimitive(pass))
                        put("device_id", JsonPrimitive(appState.deviceId()))
                    }
                    val r = appState.call("emby.login", JsonObject(payload)).obj()
                    val serverId = r.str("server")
                    if (name.isNotBlank() && serverId != null) {
                        runCatching {
                            appState.call("account.updateAccount", jsonObj("server_id" to serverId, "name" to name))
                        }
                    }
                    appState.toast("已添加服务器", ToastKind.Ok)
                }
                appState.refreshSession()
                val nav = host?.nav
                val fromOnboarding = nav != null && (
                    nav.entries.any { it.route == TvRoute.Onboarding } ||
                        (nav.size <= 2 && nav.entries.firstOrNull()?.route != TvRoute.Home)
                )
                if (fromOnboarding) {
                    nav?.resetTo(TvRoute.Home)
                } else if (host?.goBack() != true) {
                    nav?.resetTo(TvRoute.Home)
                }
            } catch (e: CoreException) {
                showHint(e.advice)
            } catch (e: Throwable) {
                showHint(e.message ?: "连接失败")
            } finally {
                busy = false
                btnConnect?.text = "连接"
            }
        }
    }

    private fun testConnection() {
        val rawServer = etServer?.text?.toString()?.trim().orEmpty()
        val rawPath = etPath?.text?.toString()?.trim().orEmpty()
        val user = etUser?.text?.toString()?.trim().orEmpty()
        val pass = etPass?.text?.toString().orEmpty()
        if (rawServer.isBlank()) {
            showHint("请先填写服务器地址")
            return
        }
        tvHint?.visibility = View.GONE
        viewLifecycleOwner.lifecycleScope.launch {
            val finalServer = composeServerUrl(rawServer, rawPath)
            val normPath = normalizeServerPath(rawPath)
            val payload = buildMap<String, JsonElement> {
                put("server", JsonPrimitive(finalServer))
                if (normPath.isNotEmpty()) put("path", JsonPrimitive(normPath))
                put("username", JsonPrimitive(user))
                put("password", JsonPrimitive(pass))
                put("device_id", JsonPrimitive(appState.deviceId()))
            }
            runCatching { appState.call("account.testConnection", JsonObject(payload)).obj() }
                .onSuccess { d ->
                    val msg = "连接成功：${d.str("name").orEmpty()} · 版本 ${d.str("version").orEmpty()}"
                    appState.toast(msg, ToastKind.Ok)
                }
                .onFailure { e ->
                    showHint((e as? CoreException)?.advice ?: e.message ?: "测试连接失败")
                }
        }
    }

    private fun showHint(msg: String) {
        tvHint?.visibility = View.VISIBLE
        tvHint?.text = msg
    }

    private fun withScheme(raw: String): String {
        val t = raw.trim()
        if (t.isEmpty()) return ""
        val withProto = if (t.startsWith("http://", true) || t.startsWith("https://", true)) {
            t
        } else {
            val authority = t.substringBefore('/').substringBefore('?')
            val port = if (authority.contains(':')) authority.substringAfterLast(':') else ""
            if (port == "443" || port == "8443") "https://$t" else "http://$t"
        }
        return withProto.trimEnd('/')
    }

    private fun normalizeServerPath(rawPath: String): String {
        var p = rawPath.trim().substringBefore('?').substringBefore('#')
        if (p.isEmpty()) return ""
        if (!p.startsWith("/")) p = "/$p"
        p = p.trimEnd('/')
        return if (p == "/") "" else p
    }

    private fun composeServerUrl(rawServer: String, rawPath: String): String {
        val base = withScheme(rawServer)
        if (base.isEmpty()) return ""
        val normPath = normalizeServerPath(rawPath)
        return when {
            normPath.isEmpty() -> base
            base.endsWith(normPath, ignoreCase = true) -> base
            else -> base + normPath
        }
    }

    private fun jsonObj(vararg pairs: Pair<String, Any>): JsonObject =
        JsonObject(pairs.associate { (k, v) -> k to JsonPrimitive(v.toString()) })

    override fun onDestroyView() {
        if (focusedEdit != null) {
            TvCompanionTextBus.onFieldFocusChanged(false)
            focusedEdit = null
        }
        etName = null
        etServer = null
        etPath = null
        tvPathLabel = null
        etUser = null
        etPass = null
        tvHint = null
        btnConnect = null
        btnTest = null
        btnKindEmby = null
        btnKindUhd = null
        qrBox = null
        ivQr = null
        tvQrUrl = null
        tvQrStatus = null
        super.onDestroyView()
    }

    companion object {
        fun newInstance(): AddServerFragment = AddServerFragment()
    }
}
