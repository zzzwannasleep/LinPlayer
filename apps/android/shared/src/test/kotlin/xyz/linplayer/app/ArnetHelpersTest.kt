package xyz.linplayer.app

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.linplayer.app.ui.pages.applyProgress
import xyz.linplayer.app.ui.pages.arnetStatusLabel
import xyz.linplayer.app.ui.pages.formatArnetBytes
import xyz.linplayer.app.ui.pages.parseArnetProgress
import xyz.linplayer.app.ui.pages.parseArnetState

class ArnetHelpersTest {

    @Test
    fun parseStateSplitsDefaultAndAdvanced() {
        val raw = buildJsonObject {
            put("gpu", "Adreno 740")
            put("busy", false)
            put("active_level", "off")
            put(
                "levels",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("id", "arnet_b8")
                            put("name", "ARNet Lite · 轻量超分")
                            put("subtitle", "9.8K 参数 · 1× 算力 · 手机/TV/核显适用")
                            put("category", "default")
                            put("bytes", 171068L)
                            put("status", "not_installed")
                            put("selected", false)
                            put("error", "")
                        },
                    )
                    add(
                        buildJsonObject {
                            put("id", "arnet_b8_box")
                            put("name", "老番线条修复 · 轻量")
                            put("subtitle", "Box 退化线条还原 + 轻降噪 · 1× 算力")
                            put("category", "advanced")
                            put("bytes", 171021L)
                            put("status", "ready")
                            put("selected", true)
                            put("error", "")
                        },
                    )
                },
            )
        }

        val state = parseArnetState(raw)
        assertNotNull(state)
        state!!
        assertEquals("Adreno 740", state.gpu)
        assertFalse(state.busy)
        assertEquals(1, state.defaultLevels.size)
        assertEquals(1, state.advancedLevels.size)
        assertEquals("arnet_b8", state.defaultLevels[0].id)
        assertEquals("未下载", arnetStatusLabel(state.defaultLevels[0]))
        assertEquals("arnet_b8_box", state.advancedLevels[0].id)
        assertEquals("已设为默认", arnetStatusLabel(state.advancedLevels[0]))
        assertEquals("167 KB", formatArnetBytes(171068L))
        assertEquals("1.25 MB", formatArnetBytes(1308422L))
    }

    @Test
    fun applyProgressUpdatesLifecycleAndErrors() {
        val initial = parseArnetState(
            buildJsonObject {
                put("busy", false)
                put("active_level", "off")
                put(
                    "levels",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("id", "arnet_b8")
                                put("name", "ARNet Lite · 轻量超分")
                                put("category", "default")
                                put("bytes", 171068L)
                                put("status", "not_installed")
                                put("selected", false)
                            },
                        )
                    },
                )
            },
        )!!

        val downloading = parseArnetProgress(
            buildJsonObject {
                put("level", "arnet_b8")
                put("stage", "downloading")
                put("done", 85534L)
                put("total", 171068L)
                put("message", "正在下载 50%")
            },
        )!!
        val s1 = initial.applyProgress(downloading)
        assertTrue(s1.busy)
        assertEquals("downloading", s1.levels[0].status)
        assertEquals(0.5f, s1.levels[0].progressFraction!!, 0.01f)
        assertEquals("下载中 50%", arnetStatusLabel(s1.levels[0]))

        val compiling = parseArnetProgress(
            buildJsonObject {
                put("level", "arnet_b8")
                put("stage", "compiling")
                put("done", 171068L)
                put("total", 171068L)
                put("message", "正在预编译着色器缓存…")
            },
        )!!
        val s2 = s1.applyProgress(compiling)
        assertTrue(s2.busy)
        assertEquals("compiling", s2.levels[0].status)
        assertNull(s2.levels[0].progressFraction)
        assertEquals("编译中…", arnetStatusLabel(s2.levels[0]))

        val failed = parseArnetProgress(
            buildJsonObject {
                put("level", "arnet_b8")
                put("stage", "failed")
                put("message", "下载超时")
            },
        )!!
        val s3 = s2.applyProgress(failed)
        assertFalse(s3.busy)
        assertTrue(s3.levels[0].isFailed)
        assertEquals("下载超时", s3.levels[0].error)
        assertEquals("失败", arnetStatusLabel(s3.levels[0]))

        val ready = parseArnetProgress(
            buildJsonObject {
                put("level", "arnet_b8")
                put("stage", "ready")
                put("done", 171068L)
                put("total", 171068L)
                put("message", "已就绪")
            },
        )!!
        val s4 = s3.applyProgress(ready)
        assertFalse(s4.busy)
        assertTrue(s4.levels[0].isReady)
        assertEquals("", s4.levels[0].error)
        assertEquals("已就绪", arnetStatusLabel(s4.levels[0]))
    }
}
