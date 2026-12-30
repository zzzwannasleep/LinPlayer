package xyz.linplayer.tvlegacy

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.linplayer.tvlegacy.data.Account
import xyz.linplayer.tvlegacy.data.Item
import xyz.linplayer.tvlegacy.player.advancedNaturally
import xyz.linplayer.tvlegacy.player.formatTime

class ModelsAndProgressTest {

    @Test
    fun parseItemListSupportsWrappedAndBareArray() {
        val wrapped = Json.parseToJsonElement(
            """{"items":[{"id":"1","name":"Dune","type":"Movie","runtime_secs":9300,"resume_secs":4650,"year":2021,"rating":8.1}],"total":1}""",
        )
        val items = Item.list(wrapped)
        assertEquals(1, items.size)
        assertEquals("Dune", items[0].name)
        assertEquals(0.5f, items[0].progress, 0.001f)

        val bare = Json.parseToJsonElement("""[{"id":"2","name":"Ep 1","type_":"Episode"}]""")
        val bareItems = Item.list(bare)
        assertEquals(1, bareItems.size)
        assertEquals("Episode", bareItems[0].type)
    }

    @Test
    fun parseAccountListExtractsHostAndKind() {
        val json = Json.parseToJsonElement(
            """[{"id":"a1","server":"https://emby.example.com:8920","name":"","active":true,"source_kind":"uhd"}]""",
        )
        val accounts = Account.list(json)
        assertEquals(1, accounts.size)
        assertEquals("emby.example.com", accounts[0].name)
        assertTrue(accounts[0].isActive)
        assertTrue(accounts[0].isUhd)
    }

    @Test
    fun formatTimeAndNaturalAdvanceWork() {
        assertEquals("00:00", formatTime(0.0))
        assertEquals("05:09", formatTime(309.0))
        assertEquals("1:02:03", formatTime(3723.0))
        assertTrue(advancedNaturally(10.0, 11.0))
        assertFalse(advancedNaturally(10.0, 45.0))
    }
}
