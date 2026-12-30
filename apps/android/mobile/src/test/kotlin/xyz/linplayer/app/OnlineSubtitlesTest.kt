package xyz.linplayer.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.linplayer.app.ui.pages.canonicalSettingsGroup
import xyz.linplayer.app.ui.player.OnlineSubtitleHit
import xyz.linplayer.app.ui.player.buildOnlineSubtitleContext
import xyz.linplayer.app.ui.player.extractDataUriBase64
import xyz.linplayer.app.ui.player.filterOnlineSubtitleHits
import xyz.linplayer.app.ui.player.hasChineseSubtitleTrack
import xyz.linplayer.app.ui.player.parseSubtitleChallenge
import xyz.linplayer.app.ui.player.parseSubtitleConfig
import xyz.linplayer.app.ui.player.parseSubtitleHit
import xyz.linplayer.app.ui.player.splitSubtitleQueryAndAliases
import xyz.linplayer.app.ui.player.verifyStateLabel

class OnlineSubtitlesTest {

    private fun sampleHit(id: String, langTags: List<String>) = OnlineSubtitleHit(
        id = id,
        source = "xunlei",
        title = "Sample.$id.srt",
        heading = "Sample $id",
        summary = "简中 · SRT",
        lang = "zh-hans",
        langLabel = "简中",
        langTags = langTags,
        ext = "srt",
        action = "download",
        durationMs = 0L,
        durationUnknown = false,
        exactMatch = false,
        downloads = 0,
        group = "",
        webUrl = "",
    )

    @Test
    fun `8 档语种筛选按 lang_tags 本地过滤`() {
        val hits = listOf(
            sampleHit("1", listOf("all", "bilingual", "zh-hans", "en")),
            sampleHit("2", listOf("all", "zh-hant")),
            sampleHit("3", listOf("all", "ja")),
            sampleHit("4", listOf("all", "other")),
        )
        assertEquals(4, filterOnlineSubtitleHits(hits, "all").size)
        assertEquals(listOf("1"), filterOnlineSubtitleHits(hits, "bilingual").map { it.id })
        assertEquals(listOf("1"), filterOnlineSubtitleHits(hits, "zh-hans").map { it.id })
        assertEquals(listOf("2"), filterOnlineSubtitleHits(hits, "zh-hant").map { it.id })
        assertEquals(listOf("1"), filterOnlineSubtitleHits(hits, "en").map { it.id })
        assertEquals(listOf("3"), filterOnlineSubtitleHits(hits, "ja").map { it.id })
        assertEquals(emptyList<String>(), filterOnlineSubtitleHits(hits, "ko").map { it.id })
        assertEquals(listOf("4"), filterOnlineSubtitleHits(hits, "other").map { it.id })
    }

    @Test
    fun `搜索框支持竖线分隔片名与别名并去重`() {
        val (q1, a1) = splitSubtitleQueryAndAliases("沙丘 | Dune | dune | 沙丘2")
        assertEquals("沙丘", q1)
        assertEquals(listOf("Dune", "沙丘2"), a1)

        val (q2, a2) = splitSubtitleQueryAndAliases("进击的巨人", listOf("Attack on Titan", "进击的巨人"))
        assertEquals("进击的巨人", q2)
        assertEquals(listOf("Attack on Titan"), a2)
    }

    @Test
    fun `中文字幕轨检测覆盖常见语言码与中文标题`() {
        assertTrue(hasChineseSubtitleTrack(listOf("chi" to "Track 1")))
        assertTrue(hasChineseSubtitleTrack(listOf("zh-Hans" to null)))
        assertTrue(hasChineseSubtitleTrack(listOf(null to "简体中文字幕")))
        assertTrue(hasChineseSubtitleTrack(listOf("und" to "中英双语")))
        assertTrue(hasChineseSubtitleTrack(listOf("und" to "Movie.SC.ass")))
        assertFalse(hasChineseSubtitleTrack(listOf("eng" to "English", "jpn" to "Japanese")))
        assertFalse(hasChineseSubtitleTrack(listOf("und" to "Scene Description")))
    }

    @Test
    fun `Data URI Base64 提取与验证状态文案`() {
        assertEquals("iVBORw0KGgo=", extractDataUriBase64("data:image/png;base64,iVBORw0KGgo="))
        assertEquals("AAAA", extractDataUriBase64("  AAAA  "))
        assertNull(extractDataUriBase64("   "))

        assertEquals("已验证", verifyStateLabel("verified"))
        assertEquals("已过期", verifyStateLabel("expired"))
        assertEquals("未验证", verifyStateLabel("unverified"))
        assertEquals("免验证", verifyStateLabel("none"))
    }

    @Test
    fun `JSON 契约解析 Config 与 Challenge 与 Hit`() {
        val cfgJson = Json.parseToJsonElement(
            """
            {
              "enabled_sources": ["xunlei", "assrt", "subhd"],
              "assrt_token": "tok123",
              "opensubtitles_api_key": "oskey",
              "opensubtitles_user": "alice",
              "opensubtitles_pass": "secret",
              "zimuku_mirror": "https://srtku.com",
              "subhd_mirror": "https://subhd.me",
              "auto_suggest_zh": true,
              "using_default_assrt_token": false,
              "assrt_token_url": "https://assrt.net/usercp.php",
              "opensubtitles_key_url": "https://www.opensubtitles.com/en/consumers",
              "source_statuses": [
                {
                  "source": "subhd",
                  "name": "SubHD",
                  "enabled": true,
                  "requires_verify": true,
                  "verify_state": "verified",
                  "verified_at": 1700000000,
                  "configured": true,
                  "active_mirror": "https://subhd.me"
                }
              ]
            }
            """.trimIndent(),
        ).jsonObject
        val cfg = parseSubtitleConfig(cfgJson)
        assertNotNull(cfg)
        assertEquals(listOf("xunlei", "assrt", "subhd"), cfg!!.enabledSources)
        assertTrue(cfg.autoSuggestZh)
        assertEquals("subhd", cfg.sourceStatuses.first().source)
        assertEquals("verified", cfg.sourceStatuses.first().verifyState)

        val chJson = Json.parseToJsonElement(
            """
            {
              "challenge_id": "ch_1",
              "source": "subhd",
              "kind": "wechat_qr_code",
              "title": "SubHD 下载验证",
              "hint": "请使用微信扫码",
              "image_data_uri": "data:image/png;base64,AAAA",
              "input_placeholder": "输入 6 位验证码",
              "fallback_url": "https://subhd.me/down/123",
              "can_refresh": false
            }
            """.trimIndent(),
        ).jsonObject
        val ch = parseSubtitleChallenge(chJson)
        assertNotNull(ch)
        assertEquals("wechat_qr_code", ch!!.kind)
        assertEquals("https://subhd.me/down/123", ch.fallbackUrl)

        val hitJson = Json.parseToJsonElement(
            """
            {
              "id": "h1",
              "source": "subhd",
              "title": "Dune.Part.Two.2024.srt",
              "heading": "沙丘2 官方中字",
              "summary": "简中+英语 · SRT · 同版",
              "lang": "zh-hans",
              "lang_label": "简中+英语",
              "lang_tags": ["all", "bilingual", "zh-hans", "en"],
              "ext": "srt",
              "action": "download",
              "exact_match": true
            }
            """.trimIndent(),
        ).jsonObject
        val hit = parseSubtitleHit(hitJson)
        assertNotNull(hit)
        assertEquals("沙丘2 官方中字", hit!!.displayHeading)
        assertTrue(hit.exactMatch)
        assertEquals("online_subtitles", canonicalSettingsGroup("online_subtitles"))
    }

    @Test
    fun `构造在线字幕上下文自动识别剧集与电影`() {
        val epDetail = Json.parseToJsonElement(
            """
            {
              "name": "第 3 集",
              "series_name": "葬送的芙莉莲",
              "original_title": "Sousou no Frieren",
              "season_no": 1,
              "episode_no": 3,
              "type": "Episode",
              "tmdb_id": "209867"
            }
            """.trimIndent(),
        ).jsonObject
        val epCtx = buildOnlineSubtitleContext(epDetail, "第 3 集", 1440.0)
        assertFalse(epCtx.isMovie)
        assertEquals("葬送的芙莉莲", epCtx.query)
        assertEquals(1, epCtx.season)
        assertEquals(3, epCtx.episode)
        assertEquals("209867", epCtx.tmdbId)
        assertEquals(1440000L, epCtx.durationMs)
    }
}
