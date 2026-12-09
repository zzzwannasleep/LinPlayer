package xyz.linplayer.app.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class TvPluginNavTest {
    private val none: (String) -> String? = { null }

    @Test fun 参数进得去TV路由对象() {
        val p = mapOf("id" to "x7", "type" to "Movie", "title" to "片名")
        assertEquals(TvRoute.Library("x7", "片名"), tvOfficialRoute("library") { p[it] })
    }

    @Test fun TV没有排行榜和追剧日历() {
        assertNull(tvOfficialRoute("ranking", none))
        assertNull(tvOfficialRoute("calendar", none))
        assertNotNull(tvOfficialRoute("settings.subtitle", none))
    }
}
