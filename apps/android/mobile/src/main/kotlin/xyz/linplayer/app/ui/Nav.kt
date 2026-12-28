package xyz.linplayer.app.ui

import androidx.navigation.NavController
import androidx.navigation.NavGraph.Companion.findStartDestination
import kotlinx.serialization.Serializable

/**
 * 类型安全路由(Navigation Compose 2.8+ 的 `@Serializable` 路由对象)。
 *
 * ★ 加页面要同时改两处:这里 + 引到它的那个入口。
 *   只加一处的表现是「点了没反应」,而且**不报错**。
 */
object Route {
    @Serializable data object Gate            // 首登闸口 / 添加服务器(U1.2)
    @Serializable data object Home            // 首页(U1.3)· Tab 0
    @Serializable data object Aggregate       // 聚合视界(U1.8)· Tab 1
    @Serializable data object Servers         // 服务器管理(U1.9b)· Tab 2

    @Serializable data class Library(val viewId: String, val title: String)   // U1.4
    @Serializable data class Detail(val itemId: String, val type: String)     // U1.5
    /** 本地 / 网盘专属独立影视详情页（不复用 Emby DetailPage）。 */
    @Serializable data class LocalDetail(val itemId: String, val type: String, val serverId: String = "")
    @Serializable data class Search(val viewId: String? = null, val q: String? = null) // U1.7
    @Serializable data object Favorites                                       // U1.9a · Tab 2
    /** 全局观看历史(SPEC 8.7)。本地库,跨服续播靠它 —— 和「全部收藏」是一对。 */
    @Serializable data object History

    /**
     * 「按某个类型 / 标签 / 工作室 列条目」的落地页
     * 【用户定 2026-09-12:「支持点击 标签 工作室 类型 的跳转」】。
     *
     * kind ∈ genre / tag / studio。**工作室那一档 value 传的是 id 不是名字** ——
     * 实测(Emby 4.9.5)`Studios=<名字>` 被完全无视,返回全库 1673 条。
     */
    @Serializable data class Facet(val kind: String, val value: String, val label: String)
    @Serializable data class Lines(val serverId: String, val name: String)    // U1.9b
    @Serializable data object Browse                                          // U1.10
    @Serializable data object Downloads                                       // U1.12
    @Serializable data class Plugins(val tab: Int = 0)                        // 插件页四标签(插件 SPEC 14.4)
    @Serializable data class PluginDetail(val id: String)
    /** 插件自己画的页面(SPEC 7.2 的 page surface)。 */
    @Serializable data class PluginPage(val id: String, val page: String, val title: String)
    @Serializable data object Extensions                                      // 扩展组件(插件 SPEC 18.5)
    /** 数据源分类页。`cat` 是分类对象的 JSON 原文(带筛选维度与海报比例)。 */
    @Serializable data class SourceCategory(val serverId: String, val cat: String)
    /** 数据源详情。auto* 非空 = 进来就接着那一集起播(继续观看 / 换源带进度)。 */
    @Serializable data class SourceDetail(
        val serverId: String, val itemId: String,
        val autoLine: String? = null, val autoEp: String? = null, val autoPos: Double = 0.0, val autoIndex: Int = 0,
    )
    @Serializable data object SourceFavorites
    @Serializable data object Ranking                                         // U1.14a
    @Serializable data object Calendar                                        // U1.14b
    @Serializable data object Settings                                        // U1.15
    @Serializable data class SettingsSub(val group: String)                   // U1.15 二级
    /**
     * U1.6。`versionId` = 详情页选中的 MediaSource —— 不传就让核心层按版本正则自己挑。
     *
     * `engine` = 这一次用哪个内核(`mpv` / `exo`)。不传就用设置里的默认。
     * ★ 跟着**这一次跳转**走而不是读全局开关:长按播放键换内核只影响按下的这一次,
     *   不该把设置也改掉 —— 换回来还得再进一趟设置页,那不是「另一个内核试一下」。
     */
    @Serializable data class Player(
        val itemId: String, val title: String, val versionId: String? = null,
        val engine: String? = null,
        /* 片源宽高比。详情页点播放那一刻就知道(它手里的 Version 带着 width/height),
           带过来是为了在**第一帧之前**把横竖屏定下来 —— 让播放页自己去问一次网络的话,
           用户会先看见一个竖屏的播放页,再整块转过去。0 = 不知道,播放页自己去问。 */
        val ar: Float = 0f,
        /** 数据源播放:`{server_id, item, line_id, episode_id}` 的 JSON 原文。非空时走 source.playItem。 */
        val src: String? = null,
    )
    @Serializable data object AddServer                                       // U1.2 的「添加」版式
    @Serializable data object AddCloudDrive                                   // 添加网盘（扫码/账密/短信/Cookie/Token）
    @Serializable data object Uhd                                             // UHD 中心（概览/媒体库/测速/同看）
    @Serializable data object AddUhdServer                                    // 预设为 UHD 模式的添加服务器页
}

/**
 * 底栏切 Tab。**三个 Tab 各自独立返回栈**(UI_MOBILE.md §5.3)——
 * `saveState` / `restoreState` 保住每个 Tab 的滚动位置与页面栈。
 */
fun NavController.switchTab(route: Any) {
    navigate(route) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}
