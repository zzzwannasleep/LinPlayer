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
import xyz.linplayer.tvlegacy.data.long
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.data.strList
import xyz.linplayer.tvlegacy.nav.TvRoute
import xyz.linplayer.tvlegacy.ui.common.BaseTvFragment
import xyz.linplayer.tvlegacy.ui.common.FocusEffects
import xyz.linplayer.tvlegacy.ui.common.QrCodeHelper

class OnboardingFragment : BaseTvFragment() {

    private var qrBox: View? = null
    private var ivQr: ImageView? = null
    private var tvQrUrl: TextView? = null
    private var tvQrStatus: TextView? = null
    private var tvStatus: TextView? = null
    private var lastQrUrl: String? = null
    private var qrPollJob: Job? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_onboarding, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        qrBox = view.findViewById(R.id.qrBox)
        ivQr = view.findViewById(R.id.ivQr)
        tvQrUrl = view.findViewById(R.id.tvQrUrl)
        tvQrStatus = view.findViewById(R.id.tvQrStatus)
        tvStatus = view.findViewById(R.id.tvStatus)

        val btnManualEmby = view.findViewById<Button>(R.id.btnManualEmby)
        val btnMountLocal = view.findViewById<Button>(R.id.btnMountLocal)
        val btnMountCloud = view.findViewById<Button>(R.id.btnMountCloud)

        FocusEffects.bind(btnManualEmby)
        FocusEffects.bind(btnMountLocal)
        FocusEffects.bind(btnMountCloud)

        btnManualEmby.setOnClickListener { host?.navigate(TvRoute.AddServer) }
        btnMountLocal.setOnClickListener { host?.navigate(TvRoute.LocalPicker) }
        btnMountCloud.setOnClickListener { openCloudDrivePicker() }

        btnManualEmby.post { btnManualEmby.requestFocus() }

        startCompanionPolling()
        observeAccountAdded()
    }

    private fun startCompanionPolling() {
        viewLifecycleOwner.lifecycleScope.launch {
            launch {
                core.events.collect { ev ->
                    if (ev.name == "companion.status") {
                        renderCompanionStatus(ev.data.obj())
                    }
                }
            }
            while (isActive) {
                val st = runCatching { appState.call("companion.status") }.getOrNull().obj()
                renderCompanionStatus(st)
                delay(5000)
            }
        }
    }

    private fun observeAccountAdded() {
        viewLifecycleOwner.lifecycleScope.launch {
            appState.invalidate.collect { scope ->
                if (scope == "accounts" || scope == "all") {
                    appState.refreshSession()
                    if (appState.hasAnyAccount.value) {
                        host?.nav?.resetTo(TvRoute.Home)
                    }
                }
            }
        }
    }

    private fun renderCompanionStatus(s: JsonObject?) {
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
            hideQr("手机遥控已关闭（设置 → 通用开启）")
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
            val msg = if (port > 0L) {
                "未获取到局域网 IP，可访问 http://电视IP:$port"
            } else {
                "正在启动手机伴侣服务…"
            }
            hideQr(msg)
            return
        }
        qrBox?.visibility = View.VISIBLE
        urlTv.visibility = View.VISIBLE
        urlTv.text = url
        if (url != lastQrUrl) {
            lastQrUrl = url
            qrIv.setImageBitmap(QrCodeHelper.generate(url, 320))
        }
        statusTv.text = if (s.bool("connected")) "已连接 · 等待手机提交" else "手机与电视同 Wi-Fi 扫码即可添加"
    }

    private fun openCloudDrivePicker() {
        viewLifecycleOwner.lifecycleScope.launch {
            val drivers = runCatching { appState.call("clouddrive.listDrivers") }
                .getOrNull().obj()?.get("drivers").arr().mapNotNull { it.obj() }
            if (drivers.isEmpty()) {
                host?.showToast("暂无可用网盘驱动")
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
                        openCloudCookieOrPassDialog(kind, label, modes)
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
                statusTv.text = "未返回扫码会话 ID"
                return@launch
            }
            sessionId = sid
            val bmp = decodeBase64Bitmap(so.str("qr_png_base64"))
                ?: so.str("qr_url")?.let { QrCodeHelper.generate(it, 300) }
            if (bmp != null) qrIv.setImageBitmap(bmp)
            statusTv.text = so.str("tip") ?: "请使用对应网盘 App 扫码确认登录"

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
                        appState.toast("已登录 $label", ToastKind.Ok)
                        appState.refreshSession()
                        host?.nav?.resetTo(TvRoute.Home)
                        return@launch
                    }
                    "expired" -> {
                        sessionId = null
                        statusTv.text = "二维码已过期，请关闭重试"
                        return@launch
                    }
                    "error" -> {
                        sessionId = null
                        statusTv.text = poll.str("message") ?: "扫码授权失败"
                        return@launch
                    }
                }
            }
        }
    }

    private fun openCloudCookieOrPassDialog(kind: String, label: String, modes: List<String>) {
        val ctx = requireContext()
        val isCookie = "cookie" in modes && "password" !in modes
        val layout = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 20, 32, 12)
        }
        val etPrimary = EditText(ctx).apply {
            hint = if (isCookie) "粘贴 Cookie" else if (kind == "openlist") "服务器地址 (https://...)" else "用户名 / 账号"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        val etSecondary = EditText(ctx).apply {
            hint = if (isCookie) "备注名（可选）" else "密码"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        layout.addView(etPrimary)
        layout.addView(etSecondary)

        AlertDialog.Builder(ctx, R.style.TvDialogTheme)
            .setTitle("登录 $label")
            .setView(layout)
            .setPositiveButton("登录") { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    val res = if (isCookie) {
                        runCatching {
                            appState.call(
                                "clouddrive.loginCookie",
                                jsonObj("kind" to kind, "cookie" to etPrimary.text.toString().trim(), "name" to etSecondary.text.toString().trim()),
                            )
                        }
                    } else {
                        runCatching {
                            appState.call(
                                "clouddrive.loginPassword",
                                jsonObj(
                                    "kind" to kind,
                                    "base_url" to if (kind == "openlist") etPrimary.text.toString().trim() else "",
                                    "username" to if (kind == "openlist") "" else etPrimary.text.toString().trim(),
                                    "password" to etSecondary.text.toString(),
                                ),
                            )
                        }
                    }
                    res.onSuccess {
                        appState.toast("已登录 $label", ToastKind.Ok)
                        appState.refreshSession()
                        host?.nav?.resetTo(TvRoute.Home)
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
        qrBox = null
        ivQr = null
        tvQrUrl = null
        tvQrStatus = null
        tvStatus = null
        super.onDestroyView()
    }

    companion object {
        fun newInstance(): OnboardingFragment = OnboardingFragment()
    }
}
