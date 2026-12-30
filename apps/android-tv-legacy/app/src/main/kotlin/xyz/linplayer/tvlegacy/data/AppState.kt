package xyz.linplayer.tvlegacy.data

import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.core.CoreException
import xyz.linplayer.app.core.CorePort

/**
 * 全局应用状态（纯 `StateFlow` / `SharedFlow`，零 Compose 依赖）。
 *
 * 维护：当前会话、服务器列表、活跃数据源、能力集、UHD 状态、媒体库列表、继续观看条目、
 * 失效广播与 Toast 通道；提供统一带会话注入的 [call] 与本地图片通道 URL 拼接。
 */
class AppState(val core: CorePort, scope: CoroutineScope) {

    /**
     * 进程级后台作用域（用于退出播放页上报最终进度等收尾任务，不随 Fragment 销毁取消）。
     */
    val bg: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _session = MutableStateFlow<Session?>(null)
    val session: StateFlow<Session?> = _session.asStateFlow()

    private val _accounts = MutableStateFlow<List<Account>>(emptyList())
    val accounts: StateFlow<List<Account>> = _accounts.asStateFlow()

    private val _activeAccount = MutableStateFlow<Account?>(null)
    val activeAccount: StateFlow<Account?> = _activeAccount.asStateFlow()

    /** 当前服务器是插件数据源时非空，否则为 null。 */
    private val _activeSource = MutableStateFlow<Account?>(null)
    val activeSource: StateFlow<Account?> = _activeSource.asStateFlow()

    private val _hasAnyAccount = MutableStateFlow(false)
    val hasAnyAccount: StateFlow<Boolean> = _hasAnyAccount.asStateFlow()

    /** 启动判态是否完成；null 表示尚未判完。 */
    private val _loggedIn = MutableStateFlow<Boolean?>(null)
    val loggedIn: StateFlow<Boolean?> = _loggedIn.asStateFlow()

    private val _caps = MutableStateFlow(Capabilities.EMPTY)
    val caps: StateFlow<Capabilities> = _caps.asStateFlow()

    private val _isUhdFlow = MutableStateFlow(false)
    val isUhdFlow: StateFlow<Boolean> = _isUhdFlow.asStateFlow()

    val isUhd: Boolean get() = _session.value?.isUhd == true

    /** 当前活跃的 UHD 同看房间快照（未进房或断开时为 null）。 */
    private val _watchParty = MutableStateFlow<JsonObject?>(null)
    val watchParty: StateFlow<JsonObject?> = _watchParty.asStateFlow()

    /** 当前会话的媒体库列表。 */
    private val _libraries = MutableStateFlow<List<View>>(emptyList())
    val libraries: StateFlow<List<View>> = _libraries.asStateFlow()

    /** 当前会话的继续观看列表。 */
    private val _resumeItems = MutableStateFlow<List<Item>>(emptyList())
    val resumeItems: StateFlow<List<Item>> = _resumeItems.asStateFlow()

    /** 缓存失效广播。`scope` 对应 `data.invalidate` 的 scope 字段。 */
    private val _invalidate = MutableSharedFlow<String>(extraBufferCapacity = 32)
    val invalidate: SharedFlow<String> = _invalidate.asSharedFlow()

    private val _toasts = MutableSharedFlow<Toast>(extraBufferCapacity = 8)
    val toasts: SharedFlow<Toast> = _toasts.asSharedFlow()

    @Volatile var wantsPip: Boolean = false

    private var deviceIdCache: String? = null

    init {
        scope.launch {
            core.events.collect { ev ->
                when (ev.name) {
                    "data.invalidate" ->
                        _invalidate.tryEmit((ev.data as? JsonObject).str("scope") ?: "all")
                    "account.status" -> _invalidate.tryEmit("accounts")
                    "uhd.watchPartyState" -> {
                        val obj = ev.data as? JsonObject
                        _watchParty.value = if (obj != null && obj.bool("connected")) obj else null
                    }
                    "companion.text" -> {
                        val obj = ev.data as? JsonObject
                        val text = obj.str("text") ?: ""
                        val submit = obj.bool("submit")
                        TvCompanionTextBus.emit(text, submit)
                    }
                }
            }
        }
    }

    /**
     * 启动时序第 4~5 步（SPEC §8.0）：拉取能力集、当前会话与服务器账号表。
     */
    suspend fun boot() {
        _caps.value = Capabilities.from(runCatching { core.callJson("system.capabilities") }.getOrNull())
        val s = runCatching { Session.from(core.callJson("emby.currentSession")) }.getOrNull()
        val accountList = runCatching {
            Account.list(core.callJson("account.listAccounts"))
        }.getOrDefault(emptyList())

        if (_session.value?.server != s?.server || _session.value?.userId != s?.userId) {
            PageCache.clear()
            _libraries.value = emptyList()
            _resumeItems.value = emptyList()
        }

        _session.value = s
        _accounts.value = accountList
        val active = accountList.firstOrNull { it.isActive }
        _activeAccount.value = active
        _activeSource.value = if (active?.plugin != null) active else null
        _hasAnyAccount.value = accountList.isNotEmpty()
        _isUhdFlow.value = s?.isUhd == true
        _loggedIn.value = s != null || accountList.isNotEmpty()

        if (s?.isUhd == true) {
            refreshWatchParty()
        } else {
            _watchParty.value = null
        }
    }

    suspend fun refreshSession() = boot()

    suspend fun refreshWatchParty() {
        if (!isUhd) {
            _watchParty.value = null
            return
        }
        val obj = runCatching { call("uhd.watchPartyStatus") }.getOrNull().obj()
        _watchParty.value = if (obj != null && obj.bool("connected")) obj else null
    }

    suspend fun refreshLibraries(): List<View> {
        val list = runCatching { View.list(call("emby.views")) }.getOrDefault(emptyList())
        _libraries.value = list
        return list
    }

    suspend fun refreshResumeItems(): List<Item> {
        val list = runCatching { Item.list(call("emby.listResume")) }.getOrDefault(emptyList())
        _resumeItems.value = list
        return list
    }

    fun updateLibraries(views: List<View>) {
        _libraries.value = views
    }

    fun updateResumeItems(items: List<Item>) {
        _resumeItems.value = items
    }

    /**
     * 发送核心层命令，自动注入当前会话参数（`server / token / user_id / device_id / source_kind`）。
     * 调用方显式传入的同名参数优先于默认会话值。
     */
    suspend fun call(
        command: String,
        args: JsonObject? = null,
        onPartial: ((JsonElement) -> Unit)? = null,
    ): JsonElement {
        val s = _session.value
        val merged = if (s == null) {
            args
        } else {
            JsonObject(
                mapOf(
                    "server" to JsonPrimitive(s.server),
                    "token" to JsonPrimitive(s.token),
                    "user_id" to JsonPrimitive(s.userId),
                    "device_id" to JsonPrimitive(deviceId()),
                    "source_kind" to JsonPrimitive(s.sourceKind),
                ) + (args ?: JsonObject(emptyMap()))
            )
        }
        return core.callJson(command, merged, onPartial)
    }

    fun toast(text: String, kind: ToastKind = ToastKind.Info) {
        _toasts.tryEmit(Toast(text, kind))
    }

    /**
     * 错误 → UI 提示。`E_UNSUPPORTED` / `E_SHUTDOWN` / `E_NETWORK` 静默不弹 Toast。
     */
    fun report(e: Throwable) {
        val ce = e as? CoreException ?: run {
            toast(e.message ?: "出错了", ToastKind.Error)
            return
        }
        when (ce.code) {
            "E_UNSUPPORTED", "E_SHUTDOWN", "E_NETWORK" -> Unit
            else -> toast(ce.advice, ToastKind.Error)
        }
    }

    // ---------------------------------------------------------------- 本地图片代理 URL

    fun proxiedImage(url: String?, height: Int = 330): String? {
        val base = core.localBaseUrl
        if (url.isNullOrEmpty() || base.isEmpty()) return null
        return "$base/img?src=${Uri.encode(url)}&h=${ladder(height)}"
    }

    fun imageUrl(itemId: String?, kind: String = "Primary", height: Int = 330): String? {
        if (itemId.isNullOrEmpty()) return null
        if (itemId.startsWith("http://") || itemId.startsWith("https://")) {
            return proxiedImage(itemId, height)
        }
        val sess = _session.value ?: return null
        if (sess.isUhd) return null
        val base = core.localBaseUrl
        if (base.isEmpty()) return null
        val seg = if (kind == "Backdrop") "Backdrop/0" else kind
        val upstream = "${sess.server.trimEnd('/')}/Items/$itemId/Images/$seg?quality=90"
        return "$base/img?src=${Uri.encode(upstream)}&h=${ladder(height)}"
    }

    fun itemImageUrl(item: Item, kind: String = "Primary", height: Int = 330): String? = when (kind) {
        "Logo" -> item.logoUrl?.takeIf { it.isNotEmpty() }?.let { proxiedImage(it, height) }
            ?: imageUrl(item.id, "Logo", height)
        "Backdrop" -> item.backdropUrl?.takeIf { it.isNotEmpty() }?.let { proxiedImage(it, height) }
            ?: if (!isUhd) {
                imageUrl(item.id, "Backdrop", height)
            } else {
                item.posterUrl?.takeIf { it.isNotEmpty() }?.let { proxiedImage(it, height) }
            }
        else -> (item.posterUrl?.takeIf { it.isNotEmpty() } ?: item.backdropUrl?.takeIf { it.isNotEmpty() })
            ?.let { proxiedImage(it, height) }
            ?: imageUrl(item.id, kind, height)
    }

    fun viewImageUrl(view: View, height: Int = 220): String? {
        if (!view.posterUrl.isNullOrEmpty()) return proxiedImage(view.posterUrl, height)
        return imageUrl(view.id, "Primary", height)
    }

    fun detailImageUrl(
        d: JsonObject?,
        fallbackId: String?,
        kind: String = "Primary",
        height: Int = 330,
    ): String? {
        val direct = when (kind) {
            "Logo" -> d.str("logo_url")?.takeIf { it.isNotBlank() }
            "Backdrop" -> d.str("backdrop_url")?.takeIf { it.isNotBlank() }
                ?: d.str("poster_url")?.takeIf { it.isNotBlank() }
            else -> d.str("poster_url")?.takeIf { it.isNotBlank() }
                ?: d.str("backdrop_url")?.takeIf { it.isNotBlank() }
        }
        if (!direct.isNullOrEmpty()) return proxiedImage(direct, height)
        return imageUrl(fallbackId, kind, height)
    }

    fun deviceId(): String = deviceIdCache ?: "linplayer-tv-legacy".also { deviceIdCache = it }

    fun setDeviceId(raw: String?) {
        if (!raw.isNullOrBlank()) {
            deviceIdCache = "linplayer-" + raw.take(16)
        }
    }

    private fun ladder(h: Int): Int = when {
        h <= 120 -> 120
        h <= 220 -> 220
        h <= 330 -> 330
        h <= 480 -> 480
        h <= 720 -> 720
        else -> 1080
    }
}

data class Toast(val text: String, val kind: ToastKind)

enum class ToastKind { Info, Ok, Error }

/** 记录 UHD 浏览器一键授权发起时的站点与 state，供回调校验。 */
object UhdAuthPending {
    @Volatile var server: String = "https://www.uhdnow.com"
    @Volatile var state: String = ""

    fun clear() {
        server = "https://www.uhdnow.com"
        state = ""
    }
}

/** 一条命令 → [Block]。`E_UNSUPPORTED` 转为静默 [Block.Fail]。 */
suspend fun AppState.block(command: String, args: JsonObject? = null): Block<JsonElement> =
    try {
        Block.Ok(call(command, args))
    } catch (e: CoreException) {
        Block.Fail(e.code, e.advice)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Block.Fail("E_INTERNAL", e.message ?: "出错了")
    }
