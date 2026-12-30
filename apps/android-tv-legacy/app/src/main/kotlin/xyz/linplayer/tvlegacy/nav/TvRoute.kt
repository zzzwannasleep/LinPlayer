package xyz.linplayer.tvlegacy.nav

/**
 * TV 端全量路由定义（1:1 对齐 `docs/tv-legacy/PAGES-AND-FEATURES.md` 与 `apps/android/tv/.../TvNav.kt`）。
 *
 * [rail] 表示左侧导航轨高亮项索引；`-1` 表示全屏页（不显示导航轨）。
 */
sealed interface TvRoute {
    val rail: Int

    /** 首次启动引导页（无已添加服务器时进入）。 */
    data object Onboarding : TvRoute { override val rail = -1 }

    data object Search : TvRoute { override val rail = 0 }
    data object Home : TvRoute { override val rail = 1 }

    /** 没带库 id = 选库网格；带库 id = 媒体库海报墙。 */
    data class Library(val viewId: String? = null, val title: String = "") : TvRoute { override val rail = 2 }

    data object Favorites : TvRoute { override val rail = 3 }

    /** 全局观看历史（从收藏页下钻）。 */
    data object History : TvRoute { override val rail = 3 }

    data object Discover : TvRoute { override val rail = 4 }
    data object Downloads : TvRoute { override val rail = 5 }
    data object Servers : TvRoute { override val rail = 6 }
    data object Settings : TvRoute { override val rail = 7 }

    /** 原生 UHD 4K 中心（仅 UHD 账号在导航轨可见）。 */
    data object Uhd : TvRoute { override val rail = 8 }

    // ---------------------------------------------------------------- 下钻路由（必须入栈）

    data class Lines(val serverId: String, val name: String) : TvRoute { override val rail = 6 }
    data object AddServer : TvRoute { override val rail = 6 }
    data object LocalPicker : TvRoute { override val rail = 6 }
    data class LocalDir(val dirId: String, val trail: List<Pair<String?, String>> = emptyList()) : TvRoute {
        override val rail = 2
    }
    data class Unmatched(val serverId: String) : TvRoute { override val rail = 2 }
    data class LocalPosterDetail(val itemId: String, val type: String = "Movie") : TvRoute { override val rail = -1 }

    data class Detail(val itemId: String, val type: String) : TvRoute { override val rail = -1 }
    data class Episode(val itemId: String) : TvRoute { override val rail = -1 }
    data class Person(
        val personId: String,
        val name: String = "",
        val role: String = "",
        val avatarUrl: String? = null,
    ) : TvRoute { override val rail = -1 }

    data class SourceCategory(val serverId: String, val cat: String) : TvRoute { override val rail = 1 }
    data class SourceDetail(
        val serverId: String,
        val itemId: String,
        val autoLine: String? = null,
        val autoEp: String? = null,
        val autoPos: Double = 0.0,
        val autoIndex: Int = 0,
    ) : TvRoute { override val rail = -1 }

    data class Player(
        val itemId: String,
        val title: String,
        /** 仅当用户主动确认过版本时传值；为 null 时交给核心层版本正则。 */
        val versionId: String? = null,
        val audioIndex: Long? = null,
        val subIndex: Long? = null,
        val subOff: Boolean = false,
        val engine: String? = null,
        val fromStart: Boolean = false,
        /** 本机文件夹里的视频走 `source.play`。 */
        val localEntry: Boolean = false,
        /** 下载完成的任务走 `player.playLocal`（`itemId` 为任务 id）。 */
        val download: Boolean = false,
        /** 换内核 / 换线路 / 换版本重播时接着当前位置。 */
        val resumeAt: Double? = null,
        /** 数据源播放：`{server_id, item, line_id, episode_id}` JSON 原文，走 `source.playItem`。 */
        val src: String? = null,
    ) : TvRoute { override val rail = -1 }

    data object Plugins : TvRoute { override val rail = 7 }
    data object Extensions : TvRoute { override val rail = 7 }
    data class PluginPage(val id: String, val page: String, val title: String) : TvRoute { override val rail = 7 }
}

/** 导航轨第 `index` 项对应的平级路由。 */
fun railRoute(index: Int): TvRoute = when (index) {
    0 -> TvRoute.Search
    1 -> TvRoute.Home
    2 -> TvRoute.Library()
    3 -> TvRoute.Favorites
    4 -> TvRoute.Discover
    5 -> TvRoute.Downloads
    6 -> TvRoute.Servers
    7 -> TvRoute.Settings
    8 -> TvRoute.Uhd
    else -> TvRoute.Settings
}

/** 官方插件路由名 → TV 路由对象。不支持的路由返回 null。 */
fun tvOfficialRoute(route: String, param: (String) -> String?): TvRoute? = when (route) {
    "home" -> TvRoute.Home
    "search" -> TvRoute.Search
    "library" -> TvRoute.Library(param("id") ?: param("viewId"), param("title") ?: "")
    "detail" -> TvRoute.Detail(param("id") ?: param("itemId") ?: "", param("type") ?: "Series")
    "person" -> TvRoute.Person(param("id") ?: param("personId") ?: "", param("name") ?: param("title") ?: "")
    "favorites" -> TvRoute.Favorites
    "aggregate" -> TvRoute.Discover
    "downloads" -> TvRoute.Downloads
    "servers" -> TvRoute.Servers
    "history" -> TvRoute.History
    "uhd" -> TvRoute.Uhd
    "player" -> TvRoute.Player(param("id") ?: param("itemId") ?: "", param("title") ?: "播放")
    "plugins" -> TvRoute.Plugins
    "settings.extensions" -> TvRoute.Extensions
    "settings", "settings.playback", "settings.danmaku", "settings.subtitle",
    "settings.appearance", "settings.shortcuts", "settings.storage", "settings.about" -> TvRoute.Settings
    "server.add", "login", "settings.account" -> TvRoute.AddServer
    else -> null
}
