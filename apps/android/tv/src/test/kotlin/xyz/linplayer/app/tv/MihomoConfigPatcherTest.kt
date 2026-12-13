package xyz.linplayer.app.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.linplayer.app.tv.mihomo.MihomoConfigPatcher
import java.util.Base64

class MihomoConfigPatcherTest {

    @Test
    fun parseUserInfoExtractsFields() {
        val info = MihomoConfigPatcher.parseUserInfo("upload=1024; download=2048; total=1048576; expire=1800000000")
        assertEquals(1024L, info.upload)
        assertEquals(2048L, info.download)
        assertEquals(1048576L, info.total)
        assertEquals(1800000000L, info.expire)
    }

    @Test
    fun buildRuntimeYamlOverridesPortsDisablesTunAndAddsDns() {
        val raw = """
            port: 7890
            mixed-port: 7891
            external-controller: 0.0.0.0:9090
            tun:
              enable: true
              stack: system
            proxies:
              - { name: "HK-01", type: ss, server: 1.2.3.4, port: 443, cipher: aes-128-gcm, password: pass }
            proxy-groups:
              - name: "节点选择"
                type: select
                proxies:
                  - HK-01
            rules:
              - MATCH,节点选择
        """.trimIndent()

        val out = MihomoConfigPatcher.buildRuntimeYaml(
            profileYaml = raw,
            mixedPort = 17890,
            controllerPort = 19090,
            secret = "sec123",
            mode = "global",
            allowLan = true,
        )

        assertTrue(out.contains("mixed-port: 17890"))
        assertTrue(out.contains("external-controller: 127.0.0.1:19090"))
        assertTrue(out.contains("secret: \"sec123\""))
        assertTrue(out.contains("mode: global"))
        assertTrue(out.contains("allow-lan: true"))
        assertTrue(out.contains("find-process-mode: off"))
        assertTrue(out.contains("dns:\n  enable: true"))
        assertFalse(out.contains("stack: system"))
        assertTrue(out.contains("HK-01"))
        assertTrue(out.contains("MATCH,节点选择"))
    }

    @Test
    fun normalizeBase64ShareLinksToClashYaml() {
        val rawLinks = listOf(
            "trojan://secretpass@example.com:443?sni=example.com#HongKong-1",
            "hy2://mypwd@jp.example.com:8443?sni=jp.example.com#Japan-1",
        ).joinToString("\n")
        val b64 = Base64.getEncoder().encodeToString(rawLinks.toByteArray(Charsets.UTF_8))

        val (yaml, count) = MihomoConfigPatcher.normalizeSubscriptionToYaml(b64)
        assertEquals(2, count)
        assertTrue(yaml.contains("type: trojan"))
        assertTrue(yaml.contains("type: hysteria2"))
        assertTrue(yaml.contains("HongKong-1"))
        assertTrue(yaml.contains("Japan-1"))
        assertTrue(yaml.contains("🚀 节点选择"))
    }
}
