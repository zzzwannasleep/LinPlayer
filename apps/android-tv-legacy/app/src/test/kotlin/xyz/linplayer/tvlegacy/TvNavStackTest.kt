package xyz.linplayer.tvlegacy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.linplayer.tvlegacy.nav.TvNavStack
import xyz.linplayer.tvlegacy.nav.TvRoute
import xyz.linplayer.tvlegacy.nav.railRoute

class TvNavStackTest {

    @Test
    fun pushPopAndRootGuard() {
        val stack = TvNavStack(TvRoute.Home)
        assertEquals(1, stack.size)
        assertFalse(stack.pop())

        stack.push(TvRoute.Detail("item-1", "Movie"))
        assertEquals(2, stack.size)
        assertEquals(TvRoute.Detail("item-1", "Movie"), stack.top.route)

        assertTrue(stack.pop())
        assertEquals(1, stack.size)
        assertEquals(TvRoute.Home, stack.top.route)
    }

    @Test
    fun railSwitchPreservesHomeEntryAndFocusMemory() {
        val stack = TvNavStack(TvRoute.Home)
        val homeEntry = stack.top
        homeEntry.focusMemory.save(viewId = 1001, adapterPosition = 4)

        stack.push(TvRoute.Detail("m1", "Movie"))
        stack.push(TvRoute.Person("p1", "Actor"))
        assertEquals(3, stack.size)

        stack.rail(TvRoute.Library())
        assertEquals(2, stack.size)
        assertEquals(homeEntry.id, stack.entries.first().id)
        assertEquals(4, stack.entries.first().focusMemory.adapterPosition)
        assertEquals(TvRoute.Library(), stack.top.route)

        stack.rail(TvRoute.Home)
        assertEquals(1, stack.size)
        assertEquals(homeEntry.id, stack.top.id)
    }

    @Test
    fun replaceTopDoesNotGrowStack() {
        val stack = TvNavStack(TvRoute.Home)
        stack.push(TvRoute.Detail("s1", "Series"))
        stack.push(TvRoute.Episode("ep1"))
        assertEquals(3, stack.size)

        stack.replaceTop(TvRoute.Episode("ep2"))
        stack.replaceTop(TvRoute.Episode("ep3"))
        assertEquals(3, stack.size)
        assertEquals(TvRoute.Episode("ep3"), stack.top.route)

        assertTrue(stack.pop())
        assertEquals(TvRoute.Detail("s1", "Series"), stack.top.route)
    }

    @Test
    fun railRouteMappingCoversAllSlots() {
        assertEquals(TvRoute.Search, railRoute(0))
        assertEquals(TvRoute.Home, railRoute(1))
        assertEquals(TvRoute.Library(), railRoute(2))
        assertEquals(TvRoute.Favorites, railRoute(3))
        assertEquals(TvRoute.Discover, railRoute(4))
        assertEquals(TvRoute.Downloads, railRoute(5))
        assertEquals(TvRoute.Servers, railRoute(6))
        assertEquals(TvRoute.Settings, railRoute(7))
        assertEquals(TvRoute.Uhd, railRoute(8))
    }
}
