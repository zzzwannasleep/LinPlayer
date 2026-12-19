package xyz.linplayer.app.data

import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.core.CoreException
import xyz.linplayer.app.core.CorePort

/**
 * 全局状态:会话 / 能力集 / 图片地址 / 失效广播。
 *
 * ★ **UI 侧不再自己做缓存层**:核心层已经发 `data.invalidate` 事件了(SPEC §5.8),
 *   再养一份缓存等于把失效时机在 UI 抄一遍,抄错还不报错。
 *   这里只把事件转成一条 Flow,页面订阅了就重取。
 */
class AppState(val core: CorePort, scope: CoroutineScope) {

    /**
     * 收尾用的作用域。**寿命跟进程,不跟 composition。**
     *
     * ☠ 退出播放页时的「上报最终进度」如果挂在 `rememberCoroutineScope()` 上,
     * 那个 scope 正在被取消 —— `launch` 出去的活**一件都不会跑**,
     * 而且不报错。表现就是「看一半退出,续播进度不落地」,
     * 和 PlaySessionId 那条老故障长得一模一样,但根因完全不同。
     * 实测:假 Emby 只收到 `POST /Sessions/Playing`,收不到 `/Sessions/Playing/Stopped`。
     */
    val bg: CoroutineScope =
        kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)

    private val _session = MutableStateFlow<Session?>(null)
    val session: StateFlow<Session?> = _session.asStateFlow()

    private val _caps = MutableStateFlow(Capabilities.EMPTY)
    val caps: StateFlow<Capabilities> = _caps.asStateFlow()

    /** 当前服务器是插件数据源时是它(首页 / 搜索 / 收藏据此换成数据源那一套),否则 null。 */
    private val _activeSource = MutableStateFlow<Account?>(null)
    val activeSource: StateFlow<Account?> = _activeSource.asStateFlow()

    private val _hasAnyAccount = MutableStateFlow(false)
    val hasAnyAccount: StateFlow<Boolean> = _hasAnyAccount.asStateFlow()

    /** 启动时序走到第 5 步了没有。null = 还没判完(画骨架,不画闸口也不画首页)。 */
    private val _loggedIn = MutableStateFlow<Boolean?>(null)
    val loggedIn: StateFlow<Boolean?> = _loggedIn.asStateFlow()

    /** 当前活跃的 UHD 同看房间快照（未进房或断开时为 null）。 */
    private val _watchParty = MutableStateFlow<JsonObject?>(null)
    val watchParty: StateFlow<JsonObject?> = _watchParty.asStateFlow()

    /** 缓存失效广播。`scope` 是 `data.invalidate` 的 scope 字段。 */
    private val _invalidate = MutableSharedFlow<String>(extraBufferCapacity = 32)
    val invalidate: SharedFlow<String> = _invalidate

    private val _toasts = MutableSharedFlow<Toast>(extraBufferCapacity = 8)
    val toasts: SharedFlow<Toast> = _toasts

    init {
        scope.launch {
            core.events.collect { ev ->
                when (ev.name) {
                    "data.invalidate" -> _invalidate.tryEmit((ev.data as? JsonObject).str("scope") ?: "all")
                    "account.status" -> _invalidate.tryEmit("accounts")
                    "uhd.watchPartyState" -> {
                        val obj = ev.data as? JsonObject
                        _watchParty.value = if (obj != null && obj.bool("connected")) obj else null
                    }
                }
            }
        }
    }

    /**
     * 启动时序第 4~5 步(SPEC §8.0)。
     *
     * ☠ **第 5 步必须同时看 `emby.currentSession` 和账号表。**
     * 只判 Emby 会话的话有一类用户永远进不了门 —— 这是有过的真实故障。
     */
    suspend fun boot() {
        _caps.value = Capabilities.from(runCatching { core.callJson("system.capabilities") }.getOrNull())
        val s = runCatching { Session.from(core.callJson("emby.currentSession")) }.getOrNull()
        val accounts = runCatching { Account.list(core.callJson("account.listAccounts")) }.getOrDefault(emptyList())
        // ☠ 换账号 / 退登必须清页面留存,否则上一个账号的内容会画给下一个人看
        if (_session.value?.server != s?.server || _session.value?.userId != s?.userId) {
            PageCache.clear()
        }
        _session.value = s
        _activeSource.value = accounts.firstOrNull { it.isActive && it.plugin != null }
        _hasAnyAccount.value = accounts.isNotEmpty()
        _loggedIn.value = s != null || accounts.isNotEmpty()
        if (s?.isUhd == true) refreshWatchParty() else _watchParty.value = null
    }

    suspend fun refreshSession() = boot()

    /** 拉取当前 UHD 同看房间快照；非 UHD 会话或未连接时清空。 */
    suspend fun refreshWatchParty() {
        if (!isUhd) {
            _watchParty.value = null
            return
        }
        val obj = runCatching { call("uhd.watchPartyStatus") }.getOrNull().obj()
        _watchParty.value = if (obj != null && obj.bool("connected")) obj else null
    }

    /**
     * 发一条命令,**自动把会话四件套并进参数**。
     *
     * ☠ 迁移期的命令层要调用方显式传 `server / token / user_id / device_id`
     * (`core/emby/commands.go` 的 `sessionFrom`,`core/player/` 里有 8 处也要)。
     * 让每个页面各自记得传 = 漏掉的那一页就是「缺少 server 或 user_id」,
     * 而它长得像后端故障。所以收成这一个口子:**页面一律走 `app.call`,
     * 不许直接用 `app.core.callJson`。**
     * 不需要这四个值的命令会把它们当未知键忽略,零代价。
     */
    suspend fun call(
        command: String,
        args: JsonObject? = null,
        onPartial: ((JsonElement) -> Unit)? = null,
    ): JsonElement {
        val s = _session.value
        val merged = if (s == null) args else JsonObject(
            mapOf(
                "server" to JsonPrimitive(s.server),
                "token" to JsonPrimitive(s.token),
                "user_id" to JsonPrimitive(s.userId),
                "device_id" to JsonPrimitive(deviceId()),
                "source_kind" to JsonPrimitive(s.sourceKind),
            ) + (args ?: JsonObject(emptyMap()))   // 调用方显式给的压过默认的
        )
        return core.callJson(command, merged, onPartial)
    }

    fun toast(text: String, kind: ToastKind = ToastKind.Info) {
        _toasts.tryEmit(Toast(text, kind))
    }

    /**
     * 错误 → UI 行为(UI_MOBILE.md §6.3)。
     *
     * ★ `E_UNSUPPORTED` **静默降级,一个字都不显示**;
     *   `E_NETWORK` **不弹 toast**(网络抖动时会刷屏),交给调用方画行内错误态。
     */
    fun report(e: Throwable) {
        val ce = e as? CoreException ?: run { toast(e.message ?: "出错了", ToastKind.Error); return }
        when (ce.code) {
            "E_UNSUPPORTED", "E_SHUTDOWN", "E_NETWORK" -> Unit
            else -> toast(ce.advice, ToastKind.Error)
        }
    }

    /**
     * 一张图的本地地址(SPEC §6 数据通道)。
     *
     * ★ **UI 传期望宽度,核心层决定实际取多大** —— 有的服务端完全忽略 maxWidth。
     * ★ 尺寸走 `h=` 不写进 `src`:写进去等于每种尺寸一个缓存键。
     */
    /** 数据源条目的图(海报地址是插件给的完整 URL,核心层已登记白名单,原样回源)。 */
    fun proxiedImage(url: String?, height: Int = 330): String? {
        val base = core.localBaseUrl
        if (url.isNullOrEmpty() || base.isEmpty()) return null
        return "$base/img?src=${Uri.encode(url)}&h=${ladder(height)}"
    }

    val isUhd: Boolean get() = _session.value?.isUhd == true

    fun imageUrl(itemId: String?, kind: String = "Primary", height: Int = 330): String? {
        if (itemId.isNullOrEmpty()) return null
        if (itemId.startsWith("http://") || itemId.startsWith("https://")) return proxiedImage(itemId, height)
        val sess = _session.value ?: return null
        if (sess.isUhd) return null
        val base = core.localBaseUrl
        if (base.isEmpty()) return null
        // Backdrop 要带序号,Primary/Logo 不带 —— 不带的话某些 fork 直接 404
        val seg = if (kind == "Backdrop") "Backdrop/0" else kind
        val upstream = "${sess.server.trimEnd('/')}/Items/$itemId/Images/$seg?quality=90"
        return "$base/img?src=${Uri.encode(upstream)}&h=${ladder(height)}"
    }

    /** 条目图片地址：UHD 优先走核心层回填的 logo_url / backdrop_url / poster_url，Emby 自动回落 /Items/{id}/Images/...。 */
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

    /** 媒体库封面地址：支持 UHD 合集直连海报与 Emby 媒体库封面。 */
    fun viewImageUrl(view: View, height: Int = 220): String? {
        if (!view.posterUrl.isNullOrEmpty()) return proxiedImage(view.posterUrl, height)
        return imageUrl(view.id, "Primary", height)
    }

    /** 详情页 JSON 对象图片地址：支持 UHD 直连 logo_url / backdrop_url / poster_url。 */
    fun detailImageUrl(d: JsonObject?, fallbackId: String?, kind: String = "Primary", height: Int = 330): String? {
        val direct = when (kind) {
            "Logo" -> d.str("logo_url")?.takeIf { it.isNotBlank() }
            "Backdrop" -> d.str("backdrop_url")?.takeIf { it.isNotBlank() } ?: d.str("poster_url")?.takeIf { it.isNotBlank() }
            else -> d.str("poster_url")?.takeIf { it.isNotBlank() } ?: d.str("backdrop_url")?.takeIf { it.isNotBlank() }
        }
        if (!direct.isNullOrEmpty()) return proxiedImage(direct, height)
        return imageUrl(fallbackId, kind, height)
    }

    /**
     * 设备 id。**必须持久** —— 每次换一个会把服务器的设备列表刷满,续播会话也对不上。
     * 用 ANDROID_ID 派生,不用 Build.SERIAL(API 26+ 拿不到)。
     */
    private var deviceIdCache: String? = null
    fun deviceId(): String = deviceIdCache ?: "linplayer-android".also { deviceIdCache = it }

    fun setDeviceId(raw: String) { deviceIdCache = "linplayer-" + raw.take(16) }

    /** 在播放页且没暂停时才进 PiP(U1.25)。不在播放页按 Home 进 PiP 是纯噪音。 */
    @Volatile var wantsPip: Boolean = false

    /** 高度归档:每种尺寸一个缓存键,不归档就是几十个键各存一份。 */
    private fun ladder(h: Int) = when {
        h <= 120 -> 120
        h <= 220 -> 220
        h <= 330 -> 330
        h <= 480 -> 480
        h <= 720 -> 720
        else -> 1080
    }
}

@Immutable data class Toast(val text: String, val kind: ToastKind)
enum class ToastKind { Info, Ok, Error }

/** 记录 UHD 浏览器一键授权发起时的站点与 state，供 `uhdnow://` 回调校验。 */
object UhdAuthPending {
    @Volatile var server: String = "https://www.uhdnow.com"
    @Volatile var state: String = ""

    fun clear() {
        server = "https://www.uhdnow.com"
        state = ""
    }
}

val LocalApp = staticCompositionLocalOf<AppState> { error("AppState 还没提供") }

/** 一条命令 → `Block`。**E_UNSUPPORTED 会变成 `Fail` 但 `isSilent` 为真**,调用方据此整块不画。 */
suspend fun AppState.block(command: String, args: JsonObject? = null): Block<JsonElement> =
    try {
        Block.Ok(call(command, args))
    } catch (e: CoreException) {
        Block.Fail(e.code, e.advice)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Throwable) {
        Block.Fail("E_INTERNAL", e.message ?: "出错了")
    }
