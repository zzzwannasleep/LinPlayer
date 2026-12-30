package xyz.linplayer.app.core

import android.util.Log
import android.view.Surface
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import xyz.linplayer.core.LinPlayerAbi
import xyz.linplayer.core.LinPlayerCommands
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** 核心层抛回来的错误（SPEC §5.4：错误是对象不是字符串）。 */
class CoreException(
    val code: String,
    override val message: String,
    val retryable: Boolean,
    val detail: String? = null,
) : Exception(message) {

    /** 给用户看的一句话，始终保留核心层给出的真实原因。 */
    val advice: String
        get() {
            val what = when (code) {
                "E_AUTH" -> "登录状态失效或凭据不对，请重新登录"
                "E_NETWORK" -> "连不上服务器"
                "E_UNSUPPORTED" -> "这台服务器或这个平台不支持这项功能"
                "E_NOTFOUND" -> "找不到这个内容"
                "E_PERMISSION" -> "当前账号没有权限"
                else -> ""
            }
            var why = message
            if (!detail.isNullOrBlank()) why = if (why.isNotBlank()) "$why($detail)" else detail
            if (what.isEmpty()) return why.ifBlank { "出错了($code)" }
            return if (why.isNotBlank() && why != what) "$what —— $why" else what
        }
}

/** 主动事件（SPEC §5.5）。`name` 是事件名，`data` 是载荷。 */
data class CoreEvent(val name: String, val data: JsonElement)

/**
 * 命令通道 + 事件泵。进程内唯一实例（由 `TvLegacyApp` 持有）。
 *
 * 负责：发命令并挂起到 result、把主动事件广播成 Flow、保存本地数据通道的地址与 token。
 */
class CoreClient private constructor() : LinPlayerCommands, CorePort {

    private val seq = AtomicLong(0)
    private val pending = ConcurrentHashMap<Long, CancellableContinuation<JsonElement>>()
    private val partials = ConcurrentHashMap<Long, (JsonElement) -> Unit>()
    @Volatile private var stop = false

    private val _events = MutableSharedFlow<CoreEvent>(
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val events: SharedFlow<CoreEvent> = _events

    /** 本地数据通道的基址与 token（SPEC §6）。图片 URL 从这里拼。 */
    @Volatile override var localBaseUrl: String = ""; private set
    @Volatile override var localToken: String = ""; private set

    companion object {
        private const val TAG = "LinPlayer"
        @Volatile private var instance: CoreClient? = null

        /**
         * 启动核心层。**幂等** —— Activity 重建不会重复初始化。
         * 先校验 ABI 版本，再执行 `Native.init`。
         */
        fun start(dataDir: String, version: String, variant: String = "tv-legacy"): CoreClient =
            instance ?: synchronized(this) {
                instance ?: CoreClient().also { c ->
                    val abi = Native.abiVersion()
                    check(abi == LinPlayerAbi.VERSION) {
                        "核心层 ABI 是 $abi，本程序按 ${LinPlayerAbi.VERSION} 编译 —— 版本对不上，不能继续"
                    }
                    val cfg = """{"dataDir":${q(dataDir)},"platform":"android","version":${q(version)},"variant":${q(variant)}}"""
                    check(Native.init(cfg) == 0) { "核心层初始化失败" }
                    c.startPump()
                    instance = c
                }
            }

        fun isStarted(): Boolean = instance != null

        fun get(): CoreClient =
            instance ?: error("CoreClient 还没起来 —— 启动时序错了（SPEC §8.0 第 2 步）")

        private fun q(s: String): String =
            Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(s))
    }

    // ---------------------------------------------------------------- 命令

    override suspend fun call(command: String, args: Map<String, Any?>?): JsonElement =
        callJson(command, args?.let { toJsonObject(it) })

    /**
     * 发一条命令，挂起到它的 result 事件回来。
     * 取消时同步通知核心层取消任务，避免事件队列堆积。
     */
    override suspend fun callJson(
        command: String,
        args: JsonObject?,
        onPartial: ((JsonElement) -> Unit)?,
    ): JsonElement = suspendCancellableCoroutine { cont ->
        val s = seq.incrementAndGet()
        pending[s] = cont
        if (onPartial != null) partials[s] = onPartial
        cont.invokeOnCancellation {
            Native.cancel(s)
            pending.remove(s)
            partials.remove(s)
        }
        val rc = Native.call(s, command, args?.toString() ?: "{}")
        if (rc != 0) {
            pending.remove(s)
            partials.remove(s)
            cont.resumeWithException(CoreException("E_INTERNAL", "命令没发出去($command,rc=$rc)", false))
        }
    }

    override fun setSurface(surface: Surface?, w: Int, h: Int): Int =
        Native.setSurface(surface, w, h)

    fun shutdown() {
        stop = true
        Native.shutdown()
    }

    // ---------------------------------------------------------------- 事件泵

    private fun startPump() {
        thread(name = "lp-events", isDaemon = true) {
            while (!stop) {
                val rawBytes = Native.nextEvent(200) ?: continue
                val jsonText = String(rawBytes, Charsets.UTF_8)
                try {
                    dispatch(jsonText)
                } catch (e: Throwable) {
                    Logs.w(TAG, "事件处理出错(已吞): " + Log.getStackTraceString(e))
                }
            }
        }
    }

    private fun dispatch(raw: String) {
        val root = Json.parseToJsonElement(raw).jsonObject
        when (root["t"]?.jsonPrimitive?.contentOrNull) {
            "result" -> {
                val s = root["seq"]!!.jsonPrimitive.long
                partials.remove(s)
                val cont = pending.remove(s) ?: return
                val ok = root["ok"]?.jsonPrimitive?.booleanOrNull == true
                if (ok) {
                    cont.resume(root["data"] ?: JsonNull)
                } else {
                    val err = root["err"] as? JsonObject
                    cont.resumeWithException(
                        CoreException(
                            code = err?.str("code") ?: "E_INTERNAL",
                            message = err?.str("msg") ?: "核心层报错",
                            retryable = err?.get("retryable")?.jsonPrimitive?.booleanOrNull == true,
                            detail = err?.str("detail"),
                        )
                    )
                }
            }
            "partial" -> {
                val s = root["seq"]!!.jsonPrimitive.long
                partials[s]?.invoke(root["data"] ?: JsonNull)
            }
            "event" -> {
                val name = root["name"]?.jsonPrimitive?.contentOrNull ?: return
                val data = root["data"] ?: JsonNull
                if (name == "localserve.ready") {
                    localBaseUrl = (data as? JsonObject)?.str("baseUrl") ?: ""
                    localToken = (data as? JsonObject)?.str("token") ?: ""
                }
                if (name == "log") {
                    val d = data as? JsonObject
                    val line = "[核心层:${d?.str("level")}] ${d?.str("msg")}"
                    Logs.d(TAG, line)
                }
                _events.tryEmit(CoreEvent(name, data))
            }
            "eof" -> stop = true
        }
    }

    private fun JsonObject.str(k: String): String? = this[k]?.jsonPrimitive?.contentOrNull
}

/** `Map<String, Any?>` → `JsonObject`。生成的绑定层用弱类型入参，这里收口转换。 */
fun toJsonObject(m: Map<String, Any?>): JsonObject =
    JsonObject(m.mapValues { (_, v) -> toJsonElement(v) })

private fun toJsonElement(v: Any?): JsonElement = when (v) {
    null -> JsonNull
    is JsonElement -> v
    is Boolean -> JsonPrimitive(v)
    is Number -> JsonPrimitive(v)
    is String -> JsonPrimitive(v)
    is Map<*, *> -> JsonObject(v.entries.associate { (k, x) -> k.toString() to toJsonElement(x) })
    is Iterable<*> -> JsonArray(v.map { toJsonElement(it) })
    else -> JsonPrimitive(v.toString())
}
