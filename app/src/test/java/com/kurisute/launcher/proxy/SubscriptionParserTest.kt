package com.kurisute.launcher.proxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class SubscriptionParserTest {

    @Test
    fun mixedSubscriptionKeepsJapaneseAnyTlsNodes() {
        val raw = """
            trojan://demo@us.example.org:443#US
            anytls://a+b%40c@jp.example.org/?sni=t.example.org&alpn=h2%2Chttp%2F1.1&fp=chrome#%E6%97%A5%E6%9C%AC
            anytls://demo@[2001:db8::1]:8443?insecure=1#日本%20-%20北方接入
            anytls://bad:70000#invalid
        """.trimIndent()
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(raw.toByteArray())
        for (text in listOf(raw, encoded)) {
            val parsed = SubscriptionParser.parseSubscriptionContent(text)
            assertEquals(listOf("日本", "日本 - 北方接入", "US"), parsed.nodes.map { it.name })
            assertEquals(2, parsed.nodes.count { it.isJapan && it.type == "anytls" })
            val jp = parsed.rawProxies.first()
            assertEquals("a+b@c", jp["password"])
            assertEquals(443, jp["port"])
            assertEquals("t.example.org", jp["sni"])
            assertEquals(listOf("h2", "http/1.1"), jp["alpn"])
            assertEquals("chrome", jp["client-fingerprint"])
            assertEquals(false, jp["skip-cert-verify"])
            assertEquals(true, parsed.rawProxies[1]["skip-cert-verify"])
            assertEquals("2001:db8::1", parsed.rawProxies[1]["server"])
        }
    }

    @Test
    fun base64YamlPreservesAnyTls() {
        val yaml = "proxies: [{name: 日本, type: anytls, server: jp.example.org, port: 443, password: demo}]"
        val parsed = SubscriptionParser.parseSubscriptionContent(Base64.getEncoder().encodeToString(yaml.toByteArray()))
        assertTrue(parsed.nodes.single().isJapan)
        assertEquals("anytls", parsed.nodes.single().type)
    }

    @Test
    fun parseClashYaml_preservesExtendedFieldsDedupesAndSortsJapanFirst() {
        val yaml = """
            proxies:
              - name: "US-West"
                type: anytls
                server: us.example.com
                port: 443
                password: "secret"
                client-fingerprint: chrome
                alpn: [h2, http/1.1]
              - name: "日本-东京"
                type: vless
                server: jp1.example.com
                port: 443
                uuid: "11111111-1111-1111-1111-111111111111"
                tls: true
                reality-opts:
                  public-key: "pubkey123"
                  short-id: "abcd"
              - name: "日本-东京"
                type: trojan
                server: jp2.example.com
                port: 443
                password: "pw2"
        """.trimIndent()

        val parsed = SubscriptionParser.parseSubscriptionContent(yaml)
        assertEquals(3, parsed.nodes.size)
        // Japan nodes sorted first and deduplicated
        assertEquals("日本-东京", parsed.nodes[0].name)
        assertTrue(parsed.nodes[0].isJapan)
        assertEquals("日本-东京 (2)", parsed.nodes[1].name)
        assertTrue(parsed.nodes[1].isJapan)
        assertEquals("US-West", parsed.nodes[2].name)
        assertFalse(parsed.nodes[2].isJapan)

        // Extended fields preserved verbatim
        @Suppress("UNCHECKED_CAST")
        val reality = parsed.rawProxies[0]["reality-opts"] as Map<String, Any?>
        assertEquals("pubkey123", reality["public-key"])
        assertEquals("abcd", reality["short-id"])
        assertEquals("anytls", parsed.rawProxies[2]["type"])
        assertEquals("chrome", parsed.rawProxies[2]["client-fingerprint"])
    }

    @Test
    fun parseBase64UriList_handlesVlessSsTrojanHysteria2() {
        val uris = listOf(
            "ss://YWVzLTI1Ni1nY206cGFzc3dvcmQ=@1.2.3.4:8388#HK-Node",
            "trojan://pw123@jp.example.com:443?sni=jp.example.com#Osaka%20JP",
            "vless://11111111-2222-3333-4444-555555555555@t.example.com:443?security=reality&sni=www.bing.com&pbk=pk&sid=12#Tokyo%20%F0%9F%87%AF%F0%9F%87%B5",
            "hy2://pw@h.example.com:443?sni=h.example.com&obfs=salamander&obfs-password=opw#SG-Hy2"
        ).joinToString("\n")
        val b64 = Base64.getEncoder().encodeToString(uris.toByteArray(Charsets.UTF_8))

        val parsed = SubscriptionParser.parseSubscriptionContent(b64)
        assertEquals(4, parsed.nodes.size)
        assertTrue(parsed.nodes[0].isJapan)
        assertTrue(parsed.nodes[1].isJapan)
        assertFalse(parsed.nodes[2].isJapan)
        assertEquals("hysteria2", parsed.rawProxies.first { it["name"] == "SG-Hy2" }["type"])
    }

    @Test(expected = IllegalArgumentException::class)
    fun parseSubscriptionContent_rejectsHtmlWafPage() {
        SubscriptionParser.parseSubscriptionContent("<html><body>403 Forbidden</body></html>")
    }
}
