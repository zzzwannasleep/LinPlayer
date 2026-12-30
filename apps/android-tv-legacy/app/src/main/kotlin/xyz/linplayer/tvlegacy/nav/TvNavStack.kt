package xyz.linplayer.tvlegacy.nav

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * TV 端自研返回栈（零 Compose / Navigation Component 依赖）。
 *
 * 语义与 `apps/android/tv/.../TvNav.kt` 保持一致：
 * - [push]：下钻入栈；
 * - [pop]：弹出栈顶，栈底仅剩 1 项时返回 `false`；
 * - [rail]：导航轨平级切换，栈重置为 `[Home, target]`（保留首页实例与焦点记忆）；
 * - [replaceTop]：替换栈顶（如单集页换集不叠加栈深）；
 * - [resetTo]：清空整栈并重置为单一根路由（如引导页完成 → 首页）。
 */
class TvNavStack(initialRoute: TvRoute = TvRoute.Home) {

    enum class Action { PUSH, POP, RAIL, REPLACE, RESET }

    class Entry(
        val id: Long,
        val route: TvRoute,
        val focusMemory: FocusMemory = FocusMemory(),
    )

    fun interface OnStackChangedListener {
        fun onStackChanged(top: Entry, action: Action, removedIds: List<Long>)
    }

    private var seq: Long = 0L
    private val _entries = ArrayList<Entry>().apply {
        add(Entry(seq++, initialRoute))
    }

    private val _currentEntry = MutableStateFlow(_entries.last())
    val currentEntry: StateFlow<Entry> = _currentEntry.asStateFlow()

    private val listeners = LinkedHashSet<OnStackChangedListener>()

    val top: Entry get() = _entries.last()
    val size: Int get() = _entries.size
    val entries: List<Entry> get() = _entries.toList()

    /** 兼容单回调写法：替换监听器（传 null 清除）。 */
    var onChanged: OnStackChangedListener? = null

    fun addListener(listener: OnStackChangedListener) {
        listeners.add(listener)
    }

    fun removeListener(listener: OnStackChangedListener) {
        listeners.remove(listener)
    }

    fun push(route: TvRoute): Entry {
        val entry = Entry(seq++, route)
        _entries.add(entry)
        notifyChanged(Action.PUSH, emptyList())
        return entry
    }

    fun pop(): Boolean {
        if (_entries.size <= 1) return false
        val removed = _entries.removeAt(_entries.lastIndex)
        notifyChanged(Action.POP, listOf(removed.id))
        return true
    }

    /** 导航轨平级切换：保留栈底 Home，弹出其余页后压入目标页（目标就是 Home 时只保留 Home）。 */
    fun rail(route: TvRoute) {
        if (_entries.first().route != TvRoute.Home) {
            resetTo(TvRoute.Home)
            if (route != TvRoute.Home) {
                push(route)
            }
            return
        }
        if (route == TvRoute.Home && _entries.size == 1) return
        if (route != TvRoute.Home && _entries.size == 2 && top.route == route) return

        val removed = ArrayList<Long>()
        while (_entries.size > 1) {
            removed.add(_entries.removeAt(_entries.lastIndex).id)
        }
        if (route != TvRoute.Home) {
            _entries.add(Entry(seq++, route))
        }
        notifyChanged(Action.RAIL, removed)
    }

    /** 替换栈顶路由（如单集页换集不叠加返回栈深度）。 */
    fun replaceTop(route: TvRoute): Entry {
        val old = _entries[_entries.lastIndex]
        val next = Entry(seq++, route)
        _entries[_entries.lastIndex] = next
        notifyChanged(Action.REPLACE, listOf(old.id))
        return next
    }

    /** 清空全部条目并重置为新的根路由（例如 Onboarding 完成后进入 Home）。 */
    fun resetTo(route: TvRoute): Entry {
        val removed = _entries.map { it.id }
        _entries.clear()
        val root = Entry(seq++, route)
        _entries.add(root)
        notifyChanged(Action.RESET, removed)
        return root
    }

    private fun notifyChanged(action: Action, removedIds: List<Long>) {
        val current = _entries.last()
        _currentEntry.value = current
        onChanged?.onStackChanged(current, action, removedIds)
        for (l in listeners.toList()) {
            l.onStackChanged(current, action, removedIds)
        }
    }
}
