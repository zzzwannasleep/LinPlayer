package xyz.linplayer.app

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.CachePolicy
import coil3.request.allowRgb565
import coil3.request.crossfade
import okhttp3.OkHttpClient
import xyz.linplayer.app.core.CoreClient
import xyz.linplayer.app.core.Logs
import xyz.linplayer.app.data.PageCache
import xyz.linplayer.app.net.AppProxyBridge
import xyz.linplayer.shared.BuildConfig

/**
 * 进程入口。核心层在这里起(SPEC §8.0 第 2 步),不在 Activity 里 ——
 * Activity 会重建,而 `lp_init` 虽然幂等,事件线程不该跟着 Activity 生死。
 */
class LinPlayerApp : Application(), SingletonImageLoader.Factory {
    lateinit var core: CoreClient
        private set

    override fun onCreate() {
        super.onCreate()
        // `:spider` 子进程只跑 TVBox jar,不起核心层(一个数据目录只能有一个核心层实例)
        if (processName().endsWith(":spider")) return
        // 最先起:核心层起不来本身就要能报上来
        Telemetry.init(this)
        // 日志排在核心层之前:核心层起不来本身就是最该留下记录的一种失败
        Logs.init(this)
        xyz.linplayer.app.data.Report.arm(this)
        // 数据根是应用私有目录:安卓上没有「绿色包同级 userdata/」那回事,
        // 也不需要 —— 卸载即清干净,而且不用任何存储权限
        // SPEC §3.2: VERSION_NAME now carries full LP_VERSION (with -buildN).
        // Pass empty string if blank/placeholder so core keeps its -ldflags version.
        val lpVersion = BuildConfig.VERSION_NAME
            .takeIf { it.isNotBlank() && it != "0.0.0" && it != "0.0.0-dev" }
            .orEmpty()
        val lpVariant = resolveVariant(this)
        core = CoreClient.start(
            dataDir = filesDir.absolutePath,
            version = lpVersion,
            variant = lpVariant,
        )
    }

    private fun processName(): String =
        if (Build.VERSION.SDK_INT >= 28) getProcessName()
        else runCatching { java.io.File("/proc/self/cmdline").readText().trimEnd(Char(0)) }.getOrDefault("")

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (processName().endsWith(":spider")) return
        if (level >= TRIM_MEMORY_RUNNING_MODERATE || level == TRIM_MEMORY_UI_HIDDEN) {
            runCatching { SingletonImageLoader.get(this).memoryCache?.clear() }
            PageCache.trim()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        super.onLowMemory()
        if (processName().endsWith(":spider")) return
        runCatching { SingletonImageLoader.get(this).memoryCache?.clear() }
        PageCache.trim()
    }

    /**
     * 图片加载器(UI_MOBILE.md §4.4)。
     *
     * ☠ **本地数据通道要 `X-LP-Token` 请求头**(`core/net/localserve`)——
     *   不带就是 401,而 401 在界面上长得和「这张图不存在」一模一样:
     *   骨架不消失、不报错、一个字都没有。查了才知道是缺一个头。
     *   token **每次启动重新随机生成**,所以只能在拦截器里现读,不能拼进 URL
     *   (拼进 URL 会进 mpv 日志,这也正是核心层把它放在头里的理由)。
     *
     * ★ **磁盘缓存关掉**:核心层的 `imgcache` 已经落过一份盘了。
     *   UI 再落一份 = 同一张图占两份磁盘,而且设置页的「清理缓存」清不到 UI 那份,
     *   变成一个安慰剂按钮。
     *
     * ★ **TV / 低内存设备关掉 Coil 内存缓存并启用 RGB_565**:
     *   1GB Android 9 电视上 Coil 默认 25% 堆缓存 + ARGB_8888 叠加核心层 `imgcache`
     *   会迅速打爆内存；关掉后全部依赖核心层磁盘持久化 `imgcache`，RGB_565 让单图解码内存减半。
     */
    override fun newImageLoader(context: PlatformContext): ImageLoader {
        val ok = OkHttpClient.Builder()
            .proxySelector(AppProxyBridge.proxySelector)
            .addInterceptor { chain ->
                val req = chain.request()
                val isLocal = req.url.host == "127.0.0.1" || req.url.host == "localhost"
                chain.proceed(
                    if (isLocal && ::core.isInitialized && core.localToken.isNotEmpty())
                        req.newBuilder().header("X-LP-Token", core.localToken).build()
                    else req
                )
            }.build()

        val lowMem = isLowMemoryProfile(context)
        return ImageLoader.Builder(context)
            .components { add(OkHttpNetworkFetcherFactory(callFactory = { ok })) }
            .diskCachePolicy(CachePolicy.DISABLED)
            .apply {
                if (lowMem) {
                    memoryCache(null)
                    memoryCachePolicy(CachePolicy.DISABLED)
                    allowRgb565(true)
                } else {
                    memoryCache {
                        MemoryCache.Builder()
                            .maxSizePercent(context, 0.15)
                            .build()
                    }
                }
            }
            .crossfade(false)   // 淡入由 NetImage 自己按 state 做,两处一起淡会闪两下
            .build()
    }

    companion object {
        /**
         * 优先从应用 Manifest `<meta-data android:name="lp_variant" />` 读取变体（`tv` / `mobile`），
         * 修复 `:shared` 模块 `BuildConfig.APP_VARIANT` 为空且 TV 与 Mobile 共用 `xyz.linplayer.app`
         * applicationId 导致 TV 恒误报 `"mobile"` 的 Bug。
         */
        fun resolveVariant(ctx: Context): String {
            val meta = runCatching {
                val ai = if (Build.VERSION.SDK_INT >= 33) {
                    ctx.packageManager.getApplicationInfo(
                        ctx.packageName,
                        PackageManager.ApplicationInfoFlags.of(PackageManager.GET_META_DATA.toLong()),
                    )
                } else {
                    @Suppress("DEPRECATION")
                    ctx.packageManager.getApplicationInfo(ctx.packageName, PackageManager.GET_META_DATA)
                }
                ai.metaData?.getString("lp_variant")
            }.getOrNull()?.trim()
            if (!meta.isNullOrEmpty()) return meta
            return BuildConfig.APP_VARIANT.ifBlank {
                if (ctx.packageName.endsWith(".tv")) "tv" else "mobile"
            }
        }

        /** TV 端、系统标记 low-RAM 或物理内存 <= 1536 MB 时走低内存档位。 */
        fun isLowMemoryProfile(ctx: Context): Boolean {
            val isTv = resolveVariant(ctx) == "tv" ||
                runCatching { ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) }
                    .getOrDefault(false)
            if (isTv) return true
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
            if (am.isLowRamDevice) return true
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            val totalMemMB = mi.totalMem / (1024L * 1024L)
            return totalMemMB in 1L..1536L
        }
    }
}
