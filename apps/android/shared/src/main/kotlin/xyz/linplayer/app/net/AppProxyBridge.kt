package xyz.linplayer.app.net

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

/**
 * Android JVM / OkHttp / ExoPlayer(HttpURLConnection) 侧的本地代理桥。
 *
 * ★ Go 核心层走 `httpx.SetProxy`；Android 侧的 Coil(OkHttp) 与 ExoPlayer(DefaultHttpDataSource)
 *   走 Java ProxySelector。这里提供统一的回环放行 ProxySelector，并在启用 Mihomo 时安装为默认
 *   ProxySelector，确保全端非回环流量都能透明经过本地代理。
 */
object AppProxyBridge {
    @Volatile
    private var activeProxy: Proxy? = null

    private var installedDefault = false
    private var fallbackSelector: ProxySelector? = null

    val proxySelector: ProxySelector = object : ProxySelector() {
        override fun select(uri: URI?): List<Proxy> {
            val p = activeProxy
            val host = uri?.host?.lowercase()?.trim('[', ']') ?: ""
            if (p == null || isLoopbackHost(host)) {
                return listOf(Proxy.NO_PROXY)
            }
            return listOf(p)
        }

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
            // 代理暂时不可达时由上层重试，不抛异常阻塞调用栈
        }
    }

    @Synchronized
    fun setLocalHttpProxy(host: String, port: Int) {
        if (host.isBlank() || port <= 0) {
            clear()
            return
        }
        if (!installedDefault) {
            fallbackSelector = ProxySelector.getDefault()
            ProxySelector.setDefault(proxySelector)
            installedDefault = true
        }
        activeProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))
    }

    @Synchronized
    fun clear() {
        activeProxy = null
        if (installedDefault) {
            ProxySelector.setDefault(fallbackSelector)
            installedDefault = false
        }
    }

    private fun isLoopbackHost(host: String): Boolean =
        host.isEmpty() || host == "localhost" || host == "::1" || host.startsWith("127.")
}
