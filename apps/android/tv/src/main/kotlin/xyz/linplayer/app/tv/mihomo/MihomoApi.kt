package xyz.linplayer.app.tv.mihomo

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.Proxy
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class MihomoVersion(
    val version: String,
    val meta: Boolean,
)

data class MihomoNode(
    val name: String,
    val type: String,
    val delayMs: Int? = null,
    val alive: Boolean = true,
)

data class MihomoGroup(
    val name: String,
    val type: String, // Selector | URLTest | Fallback | LoadBalance | Relay
    val now: String,
    val all: List<String>,
) {
    val selectable: Boolean get() = type.equals("Selector", ignoreCase = true)
}

data class MihomoProxiesSnapshot(
    val groups: List<MihomoGroup>,
    val nodes: Map<String, MihomoNode>,
)

/**
 * Mihomo External Controller REST API 客户端。
 * 对照官方文档: https://wiki.metacubex.one/api/
 *
 * ★ 强制使用 `Proxy.NO_PROXY` 直连本地控制器（127.0.0.1），绝不回环到代理端口自身。
 */
class MihomoApi(
    private val baseUrlProvider: () -> String,
    private val secretProvider: () -> String,
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    private val client = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(6, TimeUnit.SECONDS)
        .build()

    private fun encPath(seg: String): String =
        URLEncoder.encode(seg, "UTF-8").replace("+", "%20")

    private fun reqBuilder(path: String): Request.Builder {
        val base = baseUrlProvider().trimEnd('/')
        val b = Request.Builder().url("$base$path")
        val sec = secretProvider()
        if (sec.isNotBlank()) {
            b.header("Authorization", "Bearer $sec")
        }
        return b
    }

    private suspend fun executeJson(req: Request): JsonElement? = withContext(Dispatchers.IO) {
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val msg = runCatching {
                    json.parseToJsonElement(body).jsonObject["message"]?.jsonPrimitive?.contentOrNull
                }.getOrNull()
                error(msg?.takeIf { it.isNotBlank() } ?: "Mihomo API HTTP ${resp.code}")
            }
            if (body.isBlank()) null else json.parseToJsonElement(body)
        }
    }

    /** `GET /version` — 检查内核连通性与版本号。 */
    suspend fun version(): MihomoVersion {
        val obj = executeJson(reqBuilder("/version").get().build())?.jsonObject
            ?: error("无法解析 Mihomo 版本信息")
        return MihomoVersion(
            version = obj["version"]?.jsonPrimitive?.contentOrNull ?: "unknown",
            meta = obj["meta"]?.jsonPrimitive?.booleanOrNull == true,
        )
    }

    /** `PATCH /configs` — 动态切换代理模式（rule / global / direct）或端口/局域网访问。 */
    suspend fun patchConfig(
        mode: String? = null,
        allowLan: Boolean? = null,
        mixedPort: Int? = null,
    ) {
        val map = linkedMapOf<String, JsonElement>()
        if (mode != null) map["mode"] = JsonPrimitive(mode)
        if (allowLan != null) map["allow-lan"] = JsonPrimitive(allowLan)
        if (mixedPort != null && mixedPort > 0) map["mixed-port"] = JsonPrimitive(mixedPort)
        if (map.isEmpty()) return
        val body = JsonObject(map).toString().toRequestBody(jsonType)
        executeJson(reqBuilder("/configs").patch(body).build())
    }

    /** `PUT /configs?force=true` — 热重载配置文件。 */
    suspend fun reloadConfig(configPath: String) {
        val body = JsonObject(mapOf("path" to JsonPrimitive(configPath))).toString().toRequestBody(jsonType)
        executeJson(reqBuilder("/configs?force=true").put(body).build())
    }

    /** `GET /proxies` — 拉取全部策略组与节点信息（含当前选中与历史延迟）。 */
    suspend fun proxies(): MihomoProxiesSnapshot {
        val root = executeJson(reqBuilder("/proxies").get().build())?.jsonObject
            ?: return MihomoProxiesSnapshot(emptyList(), emptyMap())
        val map = root["proxies"]?.jsonObject ?: return MihomoProxiesSnapshot(emptyList(), emptyMap())

        val nodes = LinkedHashMap<String, MihomoNode>(map.size)
        val groupMap = LinkedHashMap<String, MihomoGroup>()
        val groupTypes = setOf("Selector", "URLTest", "Fallback", "LoadBalance", "Relay")

        for ((name, elem) in map) {
            val o = elem as? JsonObject ?: continue
            val type = o["type"]?.jsonPrimitive?.contentOrNull ?: ""
            val alive = o["alive"]?.jsonPrimitive?.booleanOrNull ?: true
            val hist = o["history"] as? JsonArray
            val lastDelay = hist?.lastOrNull()?.let { it as? JsonObject }
                ?.get("delay")?.jsonPrimitive?.intOrNull?.takeIf { it > 0 }
            nodes[name] = MihomoNode(name = name, type = type, delayMs = lastDelay, alive = alive)

            val allArr = (o["all"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
            if (allArr.isNotEmpty() && groupTypes.any { it.equals(type, ignoreCase = true) }) {
                val now = o["now"]?.jsonPrimitive?.contentOrNull ?: allArr.firstOrNull().orEmpty()
                groupMap[name] = MihomoGroup(name = name, type = type, now = now, all = allArr)
            }
        }

        // 优先按照 GLOBAL.all 中的顺序排列策略组（符合 Clash/Mihomo 客户端习惯），GLOBAL 放末尾
        val ordered = ArrayList<MihomoGroup>()
        val seen = HashSet<String>()
        groupMap["GLOBAL"]?.all?.forEach { gName ->
            val g = groupMap[gName]
            if (g != null && seen.add(gName)) ordered.add(g)
        }
        groupMap.values.forEach { g ->
            if (g.name != "GLOBAL" && seen.add(g.name)) ordered.add(g)
        }
        groupMap["GLOBAL"]?.let { if (seen.add(it.name)) ordered.add(it) }

        return MihomoProxiesSnapshot(groups = ordered, nodes = nodes)
    }

    /** `PUT /proxies/{group}` — 切换策略组当前节点。 */
    suspend fun selectProxy(groupName: String, nodeName: String) {
        val body = JsonObject(mapOf("name" to JsonPrimitive(nodeName))).toString().toRequestBody(jsonType)
        executeJson(reqBuilder("/proxies/${encPath(groupName)}").put(body).build())
    }

    /** `DELETE /connections` — 切换节点或模式后断开旧连接，避免长连接继续留在旧节点上。 */
    suspend fun closeAllConnections() {
        runCatching { executeJson(reqBuilder("/connections").delete().build()) }
    }

    /** `GET /proxies/{name}/delay` — 单节点测速，返回延迟毫秒数（超时/失败返回 null）。 */
    suspend fun testNodeDelay(
        nodeName: String,
        timeoutMs: Int = 5000,
        testUrl: String = DEFAULT_TEST_URL,
    ): Int? {
        val qUrl = URLEncoder.encode(testUrl, "UTF-8")
        val path = "/proxies/${encPath(nodeName)}/delay?timeout=$timeoutMs&url=$qUrl"
        return runCatching {
            executeJson(reqBuilder(path).get().build())?.jsonObject?.get("delay")?.jsonPrimitive?.intOrNull
                ?.takeIf { it > 0 }
        }.getOrNull()
    }

    /** `GET /group/{group}/delay` — 整组并发测速（Mihomo 原生批量端点）。 */
    suspend fun testGroupDelay(
        groupName: String,
        timeoutMs: Int = 5000,
        testUrl: String = DEFAULT_TEST_URL,
    ): Map<String, Int> {
        val qUrl = URLEncoder.encode(testUrl, "UTF-8")
        val path = "/group/${encPath(groupName)}/delay?timeout=$timeoutMs&url=$qUrl"
        val obj = runCatching { executeJson(reqBuilder(path).get().build())?.jsonObject }.getOrNull()
            ?: return emptyMap()
        val out = LinkedHashMap<String, Int>()
        for ((k, v) in obj) {
            val ms = v.jsonPrimitive.intOrNull
            if (ms != null && ms > 0) out[k] = ms
        }
        return out
    }

    /** `GET /providers/proxies` + `PUT /providers/proxies/{name}` — 刷新远程机场 Provider。 */
    suspend fun updateProxyProviders(): Int {
        val obj = runCatching { executeJson(reqBuilder("/providers/proxies").get().build())?.jsonObject }
            .getOrNull()?.get("providers")?.jsonObject ?: return 0
        var count = 0
        for ((name, elem) in obj) {
            val vehicle = (elem as? JsonObject)?.get("vehicleType")?.jsonPrimitive?.contentOrNull
            if (vehicle.equals("HTTP", ignoreCase = true)) {
                runCatching {
                    executeJson(reqBuilder("/providers/proxies/${encPath(name)}").put("".toRequestBody(jsonType)).build())
                    count++
                }
            }
        }
        return count
    }

    companion object {
        const val DEFAULT_TEST_URL = "http://www.gstatic.com/generate_204"
    }
}
