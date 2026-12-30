package xyz.linplayer.tvlegacy.data

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

/**
 * Android JVM / OkHttp / Glide / ExoPlayer 侧的本地代理桥。
 *
 * Go 核心层走 `httpx.SetProxy`；Android 侧的 OkHttp 与 Media3 走 Java [ProxySelector]。
 * 本对象提供回环放行的 [proxySelector]，并在启用 Mihomo / 自定义本地代理时安装为默认
 * `ProxySelector`，使非回环流量透明经过本地代理。
 */
object AppProxyBridge {
    @Volatile
    private var activeProxy: Proxy? = null

    private var installedDefault = false
    private var fallbackSelector: ProxySelector? = null

    val isActive: Boolean get() = activeProxy != null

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
