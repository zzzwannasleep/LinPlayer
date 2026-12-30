package xyz.linplayer.tvlegacy.data

/**
 * 页面数据的进程级 LRU 留存（非 TTL 缓存，失效统一由 `AppState.invalidate` 广播触发）。
 *
 * 键应携带页面参数（例如 `"tv.library.$viewId"`），避免不同媒体库/详情页串数据。
 */
object PageCache {
    private const val MAX_SLOTS = 40
    private val lock = Any()
    private val slots = object : LinkedHashMap<String, Any?>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Any?>?): Boolean =
            size > MAX_SLOTS
    }

    @Suppress("UNCHECKED_CAST")
    fun <T> get(key: String): T? = synchronized(lock) { slots[key] as T? }

    fun put(key: String, value: Any?) = synchronized(lock) {
        slots[key] = value
    }

    fun remove(key: String) = synchronized(lock) {
        slots.remove(key)
    }

    @Suppress("UNCHECKED_CAST")
    fun <T> getOrPut(key: String, defaultValue: () -> T): T = synchronized(lock) {
        val existing = slots[key] as T?
        if (existing != null) {
            existing
        } else {
            defaultValue().also { slots[key] = it }
        }
    }

    /** 内存紧张 / 退后台时清理非首页槽位，保留 `"home"` / `"tv.home"` 前缀。 */
    fun trim() = synchronized(lock) {
        val it = slots.entries.iterator()
        while (it.hasNext()) {
            val k = it.next().key
            if (!k.startsWith("home") && !k.startsWith("tv.home")) {
                it.remove()
            }
        }
    }

    /** 退登 / 换账号时清空全部槽位。 */
    fun clear() = synchronized(lock) { slots.clear() }
}
