package xyz.linplayer.tvlegacy.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/*
 * 核心层的返回是 JSON，这里只做「JSON → 显示用的不可变数据类」这一步。
 *
 * 不用 @Serializable 自动反序列化：核心层的字段随版本会演进，手写容错取值可避免新增/缺失
 * 字段导致反序列化崩溃。零 Compose 依赖，适用于 Android 5.0+ 原生 View 架构。
 */

// ---------------------------------------------------------------- JSON 取值助手

fun JsonElement?.obj(): JsonObject? = this as? JsonObject
fun JsonElement?.arr(): List<JsonElement> = (this as? JsonArray) ?: emptyList()
fun JsonObject?.str(k: String): String? = this?.get(k)?.jsonPrimitive?.contentOrNull
fun JsonObject?.long(k: String): Long? = this?.get(k)?.jsonPrimitive?.longOrNull
fun JsonObject?.dbl(k: String): Double? = this?.get(k)?.jsonPrimitive?.doubleOrNull
fun JsonObject?.bool(k: String): Boolean = this?.get(k)?.jsonPrimitive?.booleanOrNull == true
fun JsonObject?.boolOrNull(k: String): Boolean? = this?.get(k)?.jsonPrimitive?.booleanOrNull
fun JsonObject?.strList(k: String): List<String> =
    this?.get(k).arr().mapNotNull { it.jsonPrimitive.contentOrNull }

/** 一串 `{name, id}`（工作室/演职员等）。返回 `(name, id)`，丢弃空名称项。 */
fun JsonObject?.namedList(k: String): List<Pair<String, String>> =
    this?.get(k).arr().mapNotNull {
        val o = it.obj() ?: return@mapNotNull null
        val n = o.str("name") ?: return@mapNotNull null
        if (n.isBlank()) null else n to (o.str("id") ?: "")
    }

/** 条目。字段名照 `core/emby/emby.go` 的 `Item`。 */
data class Item(
    val id: String,
    val name: String,
    val type: String,
    val isFolder: Boolean = false,
    val runtimeSecs: Double = 0.0,
    val resumeSecs: Double = 0.0,
    val seriesName: String? = null,
    val seriesId: String? = null,
    val episodeNo: Long? = null,
    val seasonNo: Long? = null,
    val played: Boolean = false,
    /** 未看子项数。played 时必为 0 —— 有勾优先，否则显数字。 */
    val unplayed: Long = 0,
    val genres: List<String> = emptyList(),
    val year: Long? = null,
    val rating: Double? = null,
    val overview: String? = null,
    /** 可选直连图片地址（UHD 等原生后端填充；Emby 留空回落 `/Items/{id}/Images/...`）。 */
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val logoUrl: String? = null,
) {
    val isSeries: Boolean get() = type == "Series"
    val isEpisode: Boolean get() = type == "Episode"

    /** 卡下第一行。剧集恒带剧名。 */
    val cardTitle: String get() = seriesName ?: name

    /** 卡下第二行。是某一集时写 SxEy，否则写年份。 */
    val cardSub: String?
        get() = when {
            seriesName != null && seasonNo != null && episodeNo != null -> "S${seasonNo}E${episodeNo}"
            year != null -> year.toString()
            else -> null
        }

    val progress: Float
        get() = if (runtimeSecs > 0 && resumeSecs > 0) {
            (resumeSecs / runtimeSecs).toFloat().coerceIn(0f, 1f)
        } else {
            0f
        }

    companion object {
        fun from(e: JsonElement?): Item? {
            val o = e.obj() ?: return null
            val id = o.str("id") ?: return null
            return Item(
                id = id,
                name = o.str("name") ?: "",
                type = o.str("type_") ?: o.str("type") ?: "",
                isFolder = o.bool("is_folder"),
                runtimeSecs = o.dbl("runtime_secs") ?: 0.0,
                resumeSecs = o.dbl("resume_secs") ?: 0.0,
                seriesName = o.str("series_name"),
                seriesId = o.str("series_id"),
                episodeNo = o.long("episode_no"),
                seasonNo = o.long("season_no"),
                played = o.bool("played"),
                unplayed = o.long("unplayed_item_count") ?: 0,
                genres = o.strList("genres"),
                year = o.long("year"),
                rating = o.dbl("rating"),
                overview = o.str("overview")?.takeIf { it.isNotBlank() },
                posterUrl = o.str("poster_url")?.takeIf { it.isNotBlank() },
                backdropUrl = o.str("backdrop_url")?.takeIf { it.isNotBlank() },
                logoUrl = o.str("logo_url")?.takeIf { it.isNotBlank() },
            )
        }

        /** 兼容裸数组和 `{items, total}` 两种核心层返回形状。 */
        fun list(e: JsonElement?): List<Item> {
            val src = (e as? JsonObject)?.get("items") ?: e
            return src.arr().mapNotNull { from(it) }
        }
    }
}

/** 一页结果（含总数）。`total` 为 null 表示服务端未给出总数。 */
data class Page(val items: List<Item>, val total: Long?) {
    companion object {
        fun from(e: JsonElement?): Page {
            val o = e.obj() ?: return Page(Item.list(e), null)
            return Page(Item.list(o["items"]), o.long("total"))
        }
    }
}

/** 媒体库。 */
data class View(
    val id: String,
    val name: String,
    val collectionType: String?,
    val posterUrl: String? = null,
) {
    companion object {
        fun list(e: JsonElement?): List<View> = e.arr().mapNotNull {
            val o = it.obj() ?: return@mapNotNull null
            View(
                id = o.str("id") ?: return@mapNotNull null,
                name = o.str("name") ?: "",
                collectionType = o.str("collection_type"),
                posterUrl = o.str("poster_url")?.takeIf { s -> s.isNotBlank() },
            )
        }
    }
}

/** 服务器账号。 */
data class Account(
    val id: String,
    val server: String,
    val name: String,
    val remark: String?,
    val userName: String?,
    val isActive: Boolean,
    val kind: String?,
    /** 插件数据源才有：分组、来源插件、灰显原因、上次失败。 */
    val plugin: JsonObject? = null,
    /** 允许聚合：聚合搜索与换源时是否包含此账号。 */
    val aggregate: Boolean = false,
) {
    val isUhd: Boolean get() = kind == "uhd"
    val isLocal: Boolean get() = kind == "local"
    val isCloudDrive: Boolean get() = kind == "clouddrive"

    companion object {
        fun list(e: JsonElement?): List<Account> = e.arr().mapNotNull {
            val o = it.obj() ?: return@mapNotNull null
            val server = o.str("server") ?: return@mapNotNull null
            Account(
                id = o.str("id") ?: server,
                server = server,
                name = o.str("name")?.takeIf { s -> s.isNotBlank() } ?: hostOf(server),
                remark = o.str("remark"),
                userName = o.str("user_name") ?: o.str("username"),
                isActive = o.bool("active") || o.bool("is_active"),
                kind = o.str("source_kind")?.takeIf { s -> s.isNotBlank() } ?: o.str("kind"),
                plugin = o["plugin"].obj(),
                aggregate = o.bool("aggregate"),
            )
        }

        private fun hostOf(url: String): String =
            url.substringAfter("://").substringBefore('/').substringBefore(':')
    }
}

/** 已登录的会话。`server` 是当前生效线路，拼封面地址需使用它。 */
data class Session(
    val server: String,
    val token: String,
    val userId: String,
    val userName: String,
    val sourceKind: String = "emby",
) {
    val isUhd: Boolean get() = sourceKind == "uhd"

    companion object {
        fun from(e: JsonElement?): Session? {
            val o = e.obj() ?: return null
            val s = o.str("server") ?: return null
            val kind = o.str("source_kind")?.takeIf { it.isNotBlank() } ?: "emby"
            return Session(
                server = s,
                token = o.str("token") ?: "",
                userId = o.str("user_id") ?: "",
                userName = o.str("user_name") ?: "",
                sourceKind = kind,
            )
        }
    }
}

/** `system.capabilities`（SPEC §5.6）。 */
data class Capabilities(
    val platform: String,
    val version: String,
    val unsupported: Set<String>,
    val features: Map<String, Boolean>,
) {
    fun supports(command: String): Boolean = command !in unsupported
    fun feature(name: String): Boolean = features[name] == true

    companion object {
        val EMPTY = Capabilities("android", "", emptySet(), emptyMap())

        fun from(e: JsonElement?): Capabilities {
            val o = e.obj() ?: return EMPTY
            return Capabilities(
                platform = o.str("platform") ?: "android",
                version = o.str("version") ?: "",
                unsupported = o.strList("unsupported").toSet(),
                features = (o["features"] as? JsonObject)?.mapValues {
                    it.value.jsonPrimitive.booleanOrNull == true
                } ?: emptyMap(),
            )
        }
    }
}

/** 三态块模型。页面不持有全局 loading，各区块各自维护。 */
sealed interface Block<out T> {
    data object Loading : Block<Nothing>
    data class Ok<T>(val value: T) : Block<T>
    data class Fail(val code: String, val message: String) : Block<Nothing>

    val valueOrNull: T? get() = (this as? Ok)?.value
    val isSilent: Boolean get() = this is Fail && code == "E_UNSUPPORTED"
}
