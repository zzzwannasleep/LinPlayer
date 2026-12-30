package xyz.linplayer.app.tv

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.linplayer.app.data.obj

class TvOnlineSubtitlesModelTest {

    @Test
    fun parseAndFilterHitsByLangTags() {
        val raw = Json.parseToJsonElement(
            """
            {
              "hits": [
                {
                  "id": "h1",
                  "source": "xunlei",
                  "title": "Movie.2024.CHS.ENG.ass",
                  "heading": "双语字幕",
                  "summary": "双语 · ASS",
                  "lang": "zh&en",
                  "lang_label": "简中+英语",
                  "lang_tags": ["all", "bilingual", "zh-hans", "en"],
                  "ext": "ass",
                  "action": "download"
                },
                {
                  "id": "h2",
                  "source": "subhd",
                  "title": "Movie 2024",
                  "heading": "SubHD 影片页",
                  "summary": "点击展开",
                  "lang_tags": ["all", "ja"],
                  "action": "expand"
                }
              ],
              "message": "ok"
            }
            """.trimIndent(),
        )
        val parsed = parseOnlineSubSearch(raw)
        assertEquals(2, parsed.hits.size)
        assertEquals("双语字幕", parsed.hits[0].displayTitle)
        assertEquals("expand", parsed.hits[1].action)

        assertEquals(2, filterHitsByLang(parsed.hits, "all").size)
        assertEquals(listOf("h1"), filterHitsByLang(parsed.hits, "bilingual").map { it.id })
        assertEquals(listOf("h1"), filterHitsByLang(parsed.hits, "zh-hans").map { it.id })
        assertEquals(listOf("h2"), filterHitsByLang(parsed.hits, "ja").map { it.id })
        assertTrue(filterHitsByLang(parsed.hits, "ko").isEmpty())
    }

    @Test
    fun parseConfigAndVerifyStates() {
        val raw = Json.parseToJsonElement(
            """
            {
              "enabled_sources": ["xunlei", "assrt", "subhd"],
              "assrt_token": "",
              "opensubtitles_api_key": "k123",
              "auto_suggest_zh": true,
              "using_default_assrt_token": true,
              "assrt_token_url": "https://assrt.net/usercp.php",
              "opensubtitles_key_url": "https://www.opensubtitles.com/en/consumers",
              "source_statuses": [
                {
                  "source": "subhd",
                  "name": "SubHD",
                  "enabled": true,
                  "requires_verify": true,
                  "verify_state": "verified",
                  "active_mirror": "https://subhd.me"
                },
                {
                  "source": "zimuku",
                  "name": "字幕库",
                  "enabled": false,
                  "requires_verify": true,
                  "verify_state": "expired"
                }
              ]
            }
            """.trimIndent(),
        )
        val cfg = parseOnlineSubConfig(raw)
        assertTrue(cfg.autoSuggestZh)
        assertTrue(cfg.usingDefaultAssrtToken)
        assertEquals("k123", cfg.openSubtitlesApiKey)
        assertEquals(2, cfg.sourceStatuses.size)
        assertEquals("已验证", verifyStateLabel(cfg.sourceStatuses[0].verifyState))
        assertEquals("已过期", verifyStateLabel(cfg.sourceStatuses[1].verifyState))
        assertEquals("未验证", verifyStateLabel("unverified"))
    }

    @Test
    fun parseChallengeAndDetectChineseTracks() {
        val raw = Json.parseToJsonElement(
            """
            {
              "challenge_id": "ch_1",
              "source": "zimuku",
              "kind": "image_captcha",
              "title": "字幕库访问认证",
              "hint": "请输入图中 4~5 位字符",
              "image_data_uri": "data:image/png;base64,iVBORw0KGgo=",
              "input_placeholder": "输入图形验证码",
              "can_refresh": true
            }
            """.trimIndent(),
        )
        val ch = parseSubtitleChallenge(raw.obj())
        assertNotNull(ch)
        assertEquals("ch_1", ch!!.challengeId)
        assertTrue(ch.canRefresh)

        val noZh = listOf(
            Json.parseToJsonElement("""{"kind":"sub","lang":"eng","title":"English"}""").obj()!!,
            Json.parseToJsonElement("""{"kind":"audio","lang":"chi","title":"国语"}""").obj()!!,
        )
        assertFalse(hasChineseSubtitleTrack(noZh, null))

        val withZh = noZh + Json.parseToJsonElement("""{"kind":"sub","lang":"chi","title":"简体中文"}""").obj()!!
        assertTrue(hasChineseSubtitleTrack(withZh, null))
    }
}
