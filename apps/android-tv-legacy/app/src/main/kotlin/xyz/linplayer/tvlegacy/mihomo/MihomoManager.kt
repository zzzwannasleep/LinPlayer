package xyz.linplayer.tvlegacy.mihomo

import android.content.Context
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import xyz.linplayer.app.core.Logs
import xyz.linplayer.app.core.toJsonObject
import xyz.linplayer.tvlegacy.data.AppProxyBridge
import xyz.linplayer.tvlegacy.data.AppState
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.data.strList
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

@Serializable
data class MihomoSubscription(
    val id: String,
    val name: String,
    val url: String,
    val updatedAt: Long = 0L,
    val nodeCount: Int = 0,
    val upload: Long = 0L,
    val download: Long = 0L,
    val total: Long = 0L,
    val expire: Long = 0L,
    val selectedNodes: Map<String, String> = emptyMap(),
)

@Serializable
data class MihomoPersistedConfig(
    val enabled: Boolean = false,
    val mixedPort: Int = 17890,
    val controllerPort: Int = 19090,
    val mode: String = "rule",
    val allowLan: Boolean = false,
    val proxyMedia: Boolean = true,
    val activeSubId: String? = null,
    val subscriptions: List<MihomoSubscription> = emptyList(),
)

data class MihomoUiState(
    val config: MihomoPersistedConfig = MihomoPersistedConfig(),
    val running: Boolean = false,
    val starting: Boolean = false,
    val kernelVersion: String? = null,
    val kernelAvailable: Boolean = true,
    val lastError: String? = null,
    val groups: List<MihomoGroup> = emptyList(),
    val nodes: Map<String, MihomoNode> = emptyMap(),
    val testingGroup: String? = null,
    val logs: List<String> = emptyList(),
) {
    val activeSub: MihomoSubscription?
        get() = config.subscriptions.firstOrNull { it.id == config.activeSubId }

    val primaryGroup: MihomoGroup?
        get() = groups.firstOrNull { it.selectable && it.name != "GLOBAL" }
            ?: groups.firstOrNull { it.name != "GLOBAL" }
            ?: groups.firstOrNull()
}

/**
 * TV Legacy 内置 Mihomo 内核与订阅/节点管理器。
 * 优先以独立子进程拉起 `libmihomo.so`（`GOMEMLIMIT=40MiB`），无二进制时回退核心层 `mihomo.*` 命令。
 */
object MihomoManager {
    private const val TAG = "mihomo"
    private const val MIHOMO_BIN_NAME = "libmihomo.so"
    private const val MAX_LOG_LINES = 120
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }
    private val opLock = Mutex()
    private val logScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val logLock = Any()
    private val logRing = ArrayDeque<String>(MAX_LOG_LINES)

    @Volatile private var appContext: Context? = null
    @Volatile private var runtimeSecret: String = UUID.randomUUID().toString().replace("-", "").take(20)
    @Volatile private var booted = false
    @Volatile private var subprocess: Process? = null
    @Volatile private var subprocessStdin: OutputStream? = null
    @Volatile private var logReaderJob: Job? = null
    @Volatile private var usingSubprocess: Boolean = false

    private val _state = MutableStateFlow(MihomoUiState())
    val state: StateFlow<MihomoUiState> = _state.asStateFlow()

    val api: MihomoApi = MihomoApi(
        baseUrlProvider = { "http://127.0.0.1:${_state.value.config.controllerPort}" },
        secretProvider = { runtimeSecret },
    )

    private fun baseDir(ctx: Context): File = File(ctx.filesDir, "mihomo").apply { mkdirs() }
    private fun profilesDir(ctx: Context): File = File(baseDir(ctx), "profiles").apply { mkdirs() }
    private fun stateFile(ctx: Context): File = File(baseDir(ctx), "state.json")
    private fun runtimeYamlFile(ctx: Context): File = File(baseDir(ctx), "runtime.yaml")
    private fun profileFile(ctx: Context, id: String): File = File(profilesDir(ctx), "$id.yaml")

    @Synchronized
    fun init(context: Context) {
        if (appContext != null) return
        val ctx = context.applicationContext
        appContext = ctx
        _state.value = _state.value.copy(config = loadPersisted(ctx), kernelAvailable = true)
    }

    suspend fun ensureAutoStarted(context: Context, app: AppState) {
        init(context)
        if (booted) return
        booted = true
        if (_state.value.config.enabled) {
            runCatching {
                opLock.withLock { startKernelInternal(requireNotNull(appContext), app, _state.value.config) }
            }.onFailure { e ->
                Logs.w(TAG, "开机自启 Mihomo 失败: ${e.message}")
                _state.value = _state.value.copy(running = false, starting = false, lastError = e.message)
            }
        }
    }

    suspend fun setEnabled(enabled: Boolean, app: AppState): Result<Unit> = runCatching {
        opLock.withLock {
            val ctx = requireNotNull(appContext) { "MihomoManager 未初始化" }
            val next = _state.value.config.copy(enabled = enabled)
            savePersisted(ctx, next)
            _state.value = _state.value.copy(config = next, lastError = null)
            if (enabled) startKernelInternal(ctx, app, next) else stopKernelInternal(app, clearAppProxy = true)
        }
    }.onFailure { e ->
        if (e is CancellationException) throw e
        _state.value = _state.value.copy(starting = false, lastError = e.message)
    }

    suspend fun setMode(mode: String): Result<Unit> = runCatching {
        opLock.withLock {
            val ctx = requireNotNull(appContext) { "MihomoManager 未初始化" }
            val clean = when (mode.lowercase()) { "global" -> "global"; "direct" -> "direct"; else -> "rule" }
            val next = _state.value.config.copy(mode = clean)
            savePersisted(ctx, next)
            _state.value = _state.value.copy(config = next)
            writeRuntimeYaml(ctx, next)
            if (_state.value.running) { api.patchConfig(mode = clean); api.closeAllConnections() }
        }
    }

    suspend fun updateOptions(
        mixedPort: Int? = null,
        allowLan: Boolean? = null,
        proxyMedia: Boolean? = null,
        app: AppState,
    ): Result<Unit> = runCatching {
        opLock.withLock {
            val ctx = requireNotNull(appContext) { "MihomoManager 未初始化" }
            val old = _state.value.config
            val port = mixedPort?.coerceIn(1024, 65000) ?: old.mixedPort
            val lan = allowLan ?: old.allowLan
            val media = proxyMedia ?: old.proxyMedia
            val next = old.copy(mixedPort = port, allowLan = lan, proxyMedia = media)
            savePersisted(ctx, next)
            _state.value = _state.value.copy(config = next)
            writeRuntimeYaml(ctx, next)
            if (_state.value.running) {
                if (port != old.mixedPort) { api.patchConfig(mixedPort = port, allowLan = lan); applyAppProxy(app, port, media) }
                else {
                    if (lan != old.allowLan) api.patchConfig(allowLan = lan)
                    if (media != old.proxyMedia) applyAppProxy(app, port, media)
                }
            }
        }
    }

    suspend fun addSubscription(name: String, url: String, app: AppState, activate: Boolean = true): Result<MihomoSubscription> = runCatching {
        val cleanUrl = url.trim()
        require(cleanUrl.startsWith("http://", true) || cleanUrl.startsWith("https://", true)) { "订阅地址必须以 http:// 或 https:// 开头" }
        val fetched = downloadSubscription(cleanUrl)
        val (yaml, nodeCount) = MihomoConfigPatcher.normalizeSubscriptionToYaml(fetched.body)
        val resolvedName = name.trim().ifEmpty {
            fetched.suggestedName?.takeIf { it.isNotBlank() }
                ?: runCatching { URI(cleanUrl).host }.getOrNull()?.takeIf { !it.isNullOrBlank() }
                ?: "订阅 ${(_state.value.config.subscriptions.size + 1)}"
        }
        opLock.withLock {
            val ctx = requireNotNull(appContext) { "MihomoManager 未初始化" }
            val id = UUID.randomUUID().toString().replace("-", "").take(12)
            profileFile(ctx, id).writeText(yaml, Charsets.UTF_8)
            val sub = MihomoSubscription(
                id = id, name = resolvedName, url = cleanUrl, updatedAt = System.currentTimeMillis(),
                nodeCount = nodeCount, upload = fetched.userInfo.upload, download = fetched.userInfo.download,
                total = fetched.userInfo.total, expire = fetched.userInfo.expire,
            )
            val old = _state.value.config
            val next = old.copy(
                activeSubId = if (activate || old.activeSubId == null) id else old.activeSubId,
                subscriptions = old.subscriptions + sub,
            )
            savePersisted(ctx, next)
            _state.value = _state.value.copy(config = next, lastError = null)
            if (next.enabled) startKernelInternal(ctx, app, next)
            sub
        }
    }

    suspend fun updateSubscription(id: String, app: AppState): Result<MihomoSubscription> = runCatching {
        val existing = _state.value.config.subscriptions.firstOrNull { it.id == id } ?: error("找不到该订阅")
        val fetched = downloadSubscription(existing.url)
        val (yaml, nodeCount) = MihomoConfigPatcher.normalizeSubscriptionToYaml(fetched.body)
        opLock.withLock {
            val ctx = requireNotNull(appContext) { "MihomoManager 未初始化" }
            profileFile(ctx, id).writeText(yaml, Charsets.UTF_8)
            val updated = existing.copy(
                updatedAt = System.currentTimeMillis(), nodeCount = nodeCount,
                upload = fetched.userInfo.upload, download = fetched.userInfo.download,
                total = fetched.userInfo.total, expire = fetched.userInfo.expire,
            )
            val old = _state.value.config
            val next = old.copy(subscriptions = old.subscriptions.map { if (it.id == id) updated else it })
            savePersisted(ctx, next)
            _state.value = _state.value.copy(config = next, lastError = null)
            if (next.enabled && next.activeSubId == id) startKernelInternal(ctx, app, next)
            updated
        }
    }

    suspend fun activateSubscription(id: String, app: AppState): Result<Unit> = runCatching {
        opLock.withLock {
            val ctx = requireNotNull(appContext) { "MihomoManager 未初始化" }
            val old = _state.value.config
            require(old.subscriptions.any { it.id == id }) { "订阅不存在" }
            val next = old.copy(activeSubId = id)
            savePersisted(ctx, next)
            _state.value = _state.value.copy(config = next, lastError = null)
            if (next.enabled) startKernelInternal(ctx, app, next)
        }
    }

    suspend fun deleteSubscription(id: String, app: AppState): Result<Unit> = runCatching {
        opLock.withLock {
            val ctx = requireNotNull(appContext) { "MihomoManager 未初始化" }
            runCatching { profileFile(ctx, id).delete() }
            val old = _state.value.config
            val remaining = old.subscriptions.filterNot { it.id == id }
            val next = old.copy(
                activeSubId = if (old.activeSubId == id) remaining.firstOrNull()?.id else old.activeSubId,
                subscriptions = remaining,
            )
            savePersisted(ctx, next)
            _state.value = _state.value.copy(config = next)
            if (next.enabled) startKernelInternal(ctx, app, next)
        }
    }

    suspend fun restart(app: AppState): Result<Unit> = runCatching {
        opLock.withLock {
            val ctx = requireNotNull(appContext) { "MihomoManager 未初始化" }
            stopKernelInternal(app, clearAppProxy = false)
            startKernelInternal(ctx, app, _state.value.config)
        }
    }

    suspend fun refreshLogs(app: AppState) {
        if (usingSubprocess || subprocess != null) {
            _state.value = _state.value.copy(logs = synchronized(logLock) { logRing.toList() })
            return
        }
        runCatching { app.call("mihomo.logs").obj().strList("lines") }.getOrNull()?.let {
            _state.value = _state.value.copy(logs = it)
        }
    }

    suspend fun refreshProxies(): Result<MihomoProxiesSnapshot> = runCatching {
        val snap = api.proxies()
        val activeId = _state.value.config.activeSubId
        val skipTypes = setOf("Selector", "URLTest", "Fallback", "LoadBalance", "Direct", "Reject", "RejectDrop", "Compatible", "Pass")
        val realNodeCount = snap.nodes.values.count { n -> skipTypes.none { it.equals(n.type, true) } }
        var nextCfg = _state.value.config
        if (activeId != null && realNodeCount > 0) {
            val cur = nextCfg.subscriptions.firstOrNull { it.id == activeId }
            if (cur != null && cur.nodeCount != realNodeCount) {
                nextCfg = nextCfg.copy(subscriptions = nextCfg.subscriptions.map {
                    if (it.id == activeId) it.copy(nodeCount = realNodeCount) else it
                })
                appContext?.let { savePersisted(it, nextCfg) }
            }
        }
        _state.value = _state.value.copy(config = nextCfg, groups = snap.groups, nodes = snap.nodes)
        snap
    }

    suspend fun selectNode(groupName: String, nodeName: String): Result<Unit> = runCatching {
        api.selectProxy(groupName, nodeName)
        api.closeAllConnections()
        val old = _state.value
        val activeId = old.config.activeSubId
        val nextCfg = if (activeId != null) {
            old.config.copy(subscriptions = old.config.subscriptions.map { sub ->
                if (sub.id == activeId) sub.copy(selectedNodes = sub.selectedNodes + (groupName to nodeName)) else sub
            })
        } else old.config
        appContext?.let { savePersisted(it, nextCfg) }
        _state.value = old.copy(
            config = nextCfg,
            groups = old.groups.map { g -> if (g.name == groupName) g.copy(now = nodeName) else g },
        )
    }

    suspend fun testNodeDelay(nodeName: String): Int? {
        val ms = api.testNodeDelay(nodeName)
        val cur = _state.value
        cur.nodes[nodeName]?.let { existing ->
            _state.value = cur.copy(nodes = cur.nodes + (nodeName to existing.copy(delayMs = ms, alive = ms != null)))
        }
        return ms
    }

    suspend fun testGroupDelay(groupName: String): Map<String, Int> {
        _state.value = _state.value.copy(testingGroup = groupName)
        return try {
            val delays = api.testGroupDelay(groupName)
            val cur = _state.value
            val groupNodes = cur.groups.firstOrNull { it.name == groupName }?.all.orEmpty().toSet()
            val updated = HashMap(cur.nodes)
            groupNodes.forEach { n ->
                updated[n]?.let { node ->
                    val ms = delays[n]
                    updated[n] = node.copy(delayMs = ms, alive = ms != null)
                }
            }
            _state.value = cur.copy(nodes = updated, testingGroup = null)
            delays
        } finally {
            if (_state.value.testingGroup == groupName) _state.value = _state.value.copy(testingGroup = null)
        }
    }

    private fun mihomoBinary(ctx: Context): File? {
        val bin = File(ctx.applicationInfo.nativeLibraryDir ?: return null, MIHOMO_BIN_NAME)
        if (!bin.exists() || !bin.isFile) return null
        if (!bin.canExecute()) runCatching { bin.setExecutable(true) }
        return bin
    }

    private fun appendSubprocessLog(rawLine: String) {
        val trimmed = rawLine.trim().take(280)
        if (trimmed.isEmpty()) return
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        synchronized(logLock) {
            while (logRing.size >= MAX_LOG_LINES) logRing.removeFirst()
            logRing.addLast("[$ts] $trimmed")
        }
    }

    private fun isProcessAlive(proc: Process): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) proc.isAlive
        else try { proc.exitValue(); false } catch (_: IllegalThreadStateException) { true }

    private suspend fun stopSubprocess() {
        val proc = subprocess; val stdin = subprocessStdin; val readerJob = logReaderJob
        subprocess = null; subprocessStdin = null; logReaderJob = null
        if (proc != null) {
            withContext(Dispatchers.IO) {
                runCatching { stdin?.close() }
                runCatching { proc.destroy() }
                val deadline = System.currentTimeMillis() + 500L
                while (isProcessAlive(proc) && System.currentTimeMillis() < deadline) runCatching { Thread.sleep(25) }
                if (isProcessAlive(proc) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) runCatching { proc.destroyForcibly() }
            }
        }
        readerJob?.cancel()
    }

    private suspend fun startKernelInternal(ctx: Context, app: AppState, cfg: MihomoPersistedConfig) {
        _state.value = _state.value.copy(starting = true, lastError = null, kernelAvailable = true)
        runtimeSecret = UUID.randomUUID().toString().replace("-", "").take(20)
        val runtimeYaml = writeRuntimeYaml(ctx, cfg)
        val ctrlAddr = "127.0.0.1:${cfg.controllerPort}"
        val bin = mihomoBinary(ctx)

        var verFromCore: String? = null
        if (bin != null) {
            stopSubprocess()
            usingSubprocess = true
            val homeDir = baseDir(ctx)
            val yamlFile = runtimeYamlFile(ctx)
            val startRes = runCatching {
                withContext(Dispatchers.IO) {
                    val pb = ProcessBuilder(
                        bin.absolutePath, "-d", homeDir.absolutePath, "-f", yamlFile.absolutePath,
                        "-ext-ctl", ctrlAddr, "-secret", runtimeSecret,
                    ).directory(homeDir).redirectErrorStream(true)
                    pb.environment().apply { put("GOMEMLIMIT", "40MiB"); put("GOGC", "50"); put("HOME", homeDir.absolutePath) }
                    val proc = pb.start()
                    subprocess = proc; subprocessStdin = proc.outputStream
                    logReaderJob = logScope.launch {
                        runCatching {
                            BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { r ->
                                while (true) { appendSubprocessLog(r.readLine() ?: break) }
                            }
                        }
                    }
                    proc
                }
            }
            if (startRes.isFailure) {
                stopSubprocess(); refreshLogs(app)
                val msg = startRes.exceptionOrNull()?.message ?: "独立 Mihomo 子进程启动失败"
                _state.value = _state.value.copy(running = false, starting = false, lastError = msg)
                error(msg)
            }
        } else {
            usingSubprocess = false
            val res = runCatching {
                app.call("mihomo.start", toJsonObject(mapOf(
                    "config_yaml" to runtimeYaml, "controller" to ctrlAddr,
                    "secret" to runtimeSecret, "home_dir" to baseDir(ctx).absolutePath,
                )))
            }
            if (res.isFailure) {
                refreshLogs(app)
                val msg = res.exceptionOrNull()?.message ?: "内置 Mihomo 内核启动失败"
                _state.value = _state.value.copy(running = false, starting = false, lastError = msg)
                error(msg)
            }
            verFromCore = res.getOrNull().obj().str("version")
        }

        var ver: MihomoVersion? = null
        val activeProc = subprocess
        for (i in 0 until 25) {
            if (activeProc != null && !isProcessAlive(activeProc)) break
            val v = runCatching { api.version() }.getOrNull()
            if (v != null) { ver = v; break }
            delay(100)
        }
        if (ver == null) {
            if (usingSubprocess) stopSubprocess()
            refreshLogs(app)
            val msg = "Mihomo 控制器连接超时 ($ctrlAddr)"
            _state.value = _state.value.copy(running = false, starting = false, lastError = msg)
            error(msg)
        }

        _state.value = _state.value.copy(
            running = true, starting = false,
            kernelVersion = ver.version.ifBlank { verFromCore ?: "v1.19.35" }, lastError = null,
        )
        restoreSavedSelections(cfg)
        refreshProxies()
        refreshLogs(app)
        applyAppProxy(app, cfg.mixedPort, cfg.proxyMedia)
    }

    private suspend fun stopKernelInternal(app: AppState, clearAppProxy: Boolean) {
        if (usingSubprocess || subprocess != null) stopSubprocess() else runCatching { app.call("mihomo.stop") }
        refreshLogs(app)
        _state.value = _state.value.copy(running = false, starting = false, groups = emptyList(), nodes = emptyMap(), testingGroup = null)
        if (clearAppProxy) clearAppProxy(app)
    }

    private suspend fun restoreSavedSelections(cfg: MihomoPersistedConfig) {
        val active = cfg.subscriptions.firstOrNull { it.id == cfg.activeSubId } ?: return
        if (active.selectedNodes.isEmpty()) return
        val snap = runCatching { api.proxies() }.getOrNull() ?: return
        for ((group, node) in active.selectedNodes) {
            val g = snap.groups.firstOrNull { it.name == group && it.selectable } ?: continue
            if (node in g.all && g.now != node) runCatching { api.selectProxy(group, node) }
        }
    }

    private suspend fun applyAppProxy(app: AppState, mixedPort: Int, proxyMedia: Boolean) {
        AppProxyBridge.setLocalHttpProxy("127.0.0.1", mixedPort)
        val cfgObj = toJsonObject(mapOf(
            "type" to "http", "host" to "127.0.0.1", "port" to mixedPort,
            "username" to "", "password" to "", "proxy_media" to proxyMedia,
        ))
        runCatching { app.call("prefs.setProxy", JsonObject(mapOf("config" to cfgObj))) }
            .onFailure { Logs.w(TAG, "同步代理到核心层失败: ${it.message}") }
    }

    private suspend fun clearAppProxy(app: AppState) {
        AppProxyBridge.clear()
        val cfgObj = toJsonObject(mapOf(
            "type" to "none", "host" to "", "port" to 0, "username" to "", "password" to "", "proxy_media" to true,
        ))
        runCatching { app.call("prefs.setProxy", JsonObject(mapOf("config" to cfgObj))) }
            .onFailure { Logs.w(TAG, "关闭核心层代理失败: ${it.message}") }
    }

    private fun writeRuntimeYaml(ctx: Context, cfg: MihomoPersistedConfig): String {
        val activeYaml = cfg.activeSubId?.let { id -> profileFile(ctx, id).takeIf { it.exists() }?.readText(Charsets.UTF_8) }
        val content = MihomoConfigPatcher.buildRuntimeYaml(
            profileYaml = activeYaml, mixedPort = cfg.mixedPort,
            controllerPort = cfg.controllerPort, secret = runtimeSecret, mode = cfg.mode, allowLan = cfg.allowLan,
        )
        runtimeYamlFile(ctx).writeText(content, Charsets.UTF_8)
        return content
    }

    private data class FetchedSub(val body: String, val userInfo: SubscriptionUserInfo, val suggestedName: String?)

    private suspend fun downloadSubscription(url: String): FetchedSub = withContext(Dispatchers.IO) {
        fun doFetch(client: OkHttpClient): FetchedSub {
            val req = Request.Builder().url(url).header("User-Agent", "clash.meta/1.19.35").header("Accept", "*/*").get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("拉取订阅失败 (HTTP ${resp.code})")
                val body = resp.body?.string().orEmpty()
                if (body.isBlank()) error("订阅返回内容为空")
                return FetchedSub(
                    body = body,
                    userInfo = MihomoConfigPatcher.parseUserInfo(resp.header("Subscription-Userinfo")),
                    suggestedName = parseDispositionFilename(resp.header("Content-Disposition")),
                )
            }
        }
        val direct = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(true).followSslRedirects(true)
            .connectTimeout(15, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).build()
        val first = runCatching { doFetch(direct) }
        if (first.isSuccess) return@withContext first.getOrThrow()

        val cur = _state.value
        if (cur.running && cur.config.mixedPort > 0) {
            val proxied = OkHttpClient.Builder()
                .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", cur.config.mixedPort)))
                .followRedirects(true).followSslRedirects(true)
                .connectTimeout(15, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).build()
            val second = runCatching { doFetch(proxied) }
            if (second.isSuccess) return@withContext second.getOrThrow()
        }
        throw first.exceptionOrNull() ?: IllegalStateException("订阅拉取失败")
    }

    private fun parseDispositionFilename(cd: String?): String? {
        if (cd.isNullOrBlank()) return null
        val utf8 = Regex("""filename\*=UTF-8''([^;\r\n]+)""", RegexOption.IGNORE_CASE).find(cd)?.groupValues?.get(1)
        if (!utf8.isNullOrBlank()) {
            return runCatching { URLDecoder.decode(utf8.trim().trim('"'), "UTF-8") }.getOrNull()
                ?.removeSuffix(".yaml")?.removeSuffix(".yml")
        }
        val plain = Regex("""filename="?([^";\r\n]+)"?""", RegexOption.IGNORE_CASE).find(cd)?.groupValues?.get(1)
        return plain?.trim()?.removeSuffix(".yaml")?.removeSuffix(".yml")?.takeIf { it.isNotBlank() }
    }

    private fun loadPersisted(ctx: Context): MihomoPersistedConfig {
        val f = stateFile(ctx)
        if (!f.exists()) return MihomoPersistedConfig()
        return runCatching { json.decodeFromString<MihomoPersistedConfig>(f.readText(Charsets.UTF_8)) }
            .getOrDefault(MihomoPersistedConfig())
    }

    private fun savePersisted(ctx: Context, cfg: MihomoPersistedConfig) {
        val f = stateFile(ctx)
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(json.encodeToString(cfg), Charsets.UTF_8)
        tmp.renameTo(f)
    }
}
