package xyz.linplayer.tvlegacy

import android.annotation.SuppressLint
import android.app.Application
import android.content.ComponentCallbacks2
import android.provider.Settings
import com.bumptech.glide.Glide
import com.bumptech.glide.GlideBuilder
import com.bumptech.glide.integration.okhttp3.OkHttpUrlLoader
import com.bumptech.glide.load.DecodeFormat
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.load.engine.bitmap_recycle.LruBitmapPool
import com.bumptech.glide.load.engine.cache.LruResourceCache
import com.bumptech.glide.load.model.GlideUrl
import com.bumptech.glide.request.RequestOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.Call
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import xyz.linplayer.app.core.CoreClient
import xyz.linplayer.app.core.KeystoreMasterKeyHelper
import xyz.linplayer.app.core.Logs
import xyz.linplayer.tvlegacy.data.AppProxyBridge
import xyz.linplayer.tvlegacy.data.AppState
import xyz.linplayer.tvlegacy.data.PageCache
import xyz.linplayer.tvlegacy.data.UiPrefs
import java.io.InputStream
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * 低版本 Android TV（API 21–25）客户端 Application 入口。
 *
 * 初始化顺序：
 * 1. [Logs] 异步落盘日志与未捕获异常接管
 * 2. [UiPrefs] 本地设备与低端机性能偏好
 * 3. [KeystoreMasterKeyHelper]（含 API 21–22 私有密钥回退目录）
 * 4. 共享 [OkHttpClient]（对接 [AppProxyBridge] 与可选自签证书信任开关）
 * 5. [Glide] 低内存配置（RGB_565 / 15% 内存缓存 / 10% Bitmap 复用池 / 150MB 磁盘缓存 / OkHttp 通道）
 * 6. [CoreClient] 与全局 [AppState]
 */
class TvLegacyApp : Application() {

    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    lateinit var core: CoreClient
        private set

    lateinit var appState: AppState
        private set

    @Volatile
    var httpClient: OkHttpClient = buildHttpClient(trustAllSsl = false)
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this

        Logs.init(this)
        UiPrefs.load(this)
        KeystoreMasterKeyHelper.init(this)

        val versionName = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull() ?: "0.0.0"

        core = CoreClient.start(
            dataDir = filesDir.absolutePath,
            version = versionName,
            variant = "tv-legacy",
        )
        httpClient = buildHttpClient(trustAllSsl = UiPrefs.trustAllSsl.value)
        initGlide()
        appState = AppState(core, appScope).apply {
            val androidId = runCatching {
                Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID)
            }.getOrNull()
            setDeviceId(androidId)
        }
    }

    /**
     * 运行时切换「忽略自签/不受信任 HTTPS 证书」开关后重建共享 [OkHttpClient]。
     * Glide 注册的是动态委托 `Call.Factory`，重建后自动生效，无需重启应用。
     */
    fun rebuildHttpClient(trustAllSsl: Boolean = UiPrefs.trustAllSsl.value) {
        httpClient = buildHttpClient(trustAllSsl)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
        ) {
            PageCache.trim()
        }
        runCatching { Glide.get(this).trimMemory(level) }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        PageCache.trim()
        runCatching { Glide.get(this).clearMemory() }
    }

    private fun initGlide() {
        val maxMemory = Runtime.getRuntime().maxMemory().coerceAtLeast(32L * 1024L * 1024L)
        val memCacheBytes = (maxMemory * 0.15).toLong().coerceAtLeast(4L * 1024L * 1024L)
        val bitmapPoolBytes = (maxMemory * 0.10).toLong().coerceAtLeast(4L * 1024L * 1024L)

        val decodeFormat = if (UiPrefs.lowMemRgb565.value || UiPrefs.isLowRamDevice) {
            DecodeFormat.PREFER_RGB_565
        } else {
            DecodeFormat.PREFER_ARGB_8888
        }

        val defaultOptions = RequestOptions()
            .format(decodeFormat)
            .diskCacheStrategy(DiskCacheStrategy.NONE)
            .disallowHardwareConfig()

        val builder = GlideBuilder()
            .setMemoryCache(LruResourceCache(memCacheBytes))
            .setBitmapPool(LruBitmapPool(bitmapPoolBytes))
            .setDefaultRequestOptions(defaultOptions)

        Glide.init(this, builder)

        // 使用动态 Call.Factory 委托，使运行时重建 httpClient（如切换自签证书）对 Glide 即时生效
        val callFactory = Call.Factory { request -> httpClient.newCall(request) }
        Glide.get(this).registry.replace(
            GlideUrl::class.java,
            InputStream::class.java,
            OkHttpUrlLoader.Factory(callFactory),
        )

        Logs.i(
            TAG,
            "Glide initialized: format=$decodeFormat, memCache=${memCacheBytes / (1024 * 1024)}MB, " +
                "bitmapPool=${bitmapPoolBytes / (1024 * 1024)}MB, diskCache=NONE (Go imgcache)",
        )
    }

    private fun buildHttpClient(trustAllSsl: Boolean): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .proxySelector(AppProxyBridge.proxySelector)
            .addInterceptor { chain ->
                val req = chain.request()
                val isLocal = req.url.host == "127.0.0.1" || req.url.host == "localhost"
                chain.proceed(
                    if (isLocal && ::core.isInitialized && core.localToken.isNotEmpty()) {
                        req.newBuilder().header("X-LP-Token", core.localToken).build()
                    } else {
                        req
                    },
                )
            }
            .connectionSpecs(
                listOf(
                    ConnectionSpec.MODERN_TLS,
                    ConnectionSpec.COMPATIBLE_TLS,
                    ConnectionSpec.CLEARTEXT,
                )
            )
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)

        if (trustAllSsl) {
            applyTrustAllSsl(builder)
        }
        return builder.build()
    }

    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    private fun applyTrustAllSsl(builder: OkHttpClient.Builder) {
        runCatching {
            val trustManager = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val sslContext = SSLContext.getInstance("TLS")
            sslContext.init(null, arrayOf(trustManager), SecureRandom())
            builder.sslSocketFactory(sslContext.socketFactory, trustManager)
            builder.hostnameVerifier(HostnameVerifier { _, _ -> true })
        }.onFailure { err ->
            Logs.w(TAG, "Failed to configure trust-all SSL: ${err.message}")
        }
    }

    companion object {
        private const val TAG = "TvLegacyApp"

        @Volatile
        lateinit var instance: TvLegacyApp
            private set

        val core: CoreClient get() = instance.core
        val appState: AppState get() = instance.appState
        val httpClient: OkHttpClient get() = instance.httpClient
    }
}
