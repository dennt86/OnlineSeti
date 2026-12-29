package app.qthrone.mobile.outbound.types

import app.qthrone.mobile.outbound.`import`.ProfileImport
import org.junit.Assert.*
import org.junit.Test

class WdttPlusLinkTest {
    @Test fun guestModeNeedsNoVkAndOnlyOpensAuthenticatedLoopbackBridge() {
        for (suffix in listOf("", "&hashes=", "&hashes=exampleHash123456789")) {
            val node = ProfileImport.parse("wdtt://connect?v=1&host=192.0.2.1&dtls=56000&wg=56001&local=9000&password=fixture" + suffix)
                .outbounds.single() as WdttPlus
            val config = node.privateConfig(1080, 1081, app.qthrone.mobile.bg.carrier.CarrierBridgeCredentials("guest-user", "fixture-password"))
            val args = config.array("args").strings()
            assertTrue("-vk-teams=true" in args)
            assertTrue("-socks-auth=true" in args)
            assertEquals("127.0.0.1:1080", args[args.indexOf("-socks-listen") + 1])
            assertEquals("127.0.0.1:1081", args[args.indexOf("-listen") + 1])
            assertEquals("", config.obj("start").string("vk_hashes"))
            assertFalse(args.any { "fixture-password" in it })
        }
    }

    @Test fun freshSubscriptionUsesTeamsAndKeepsExplicitModes() {
        val uri = "wdtt://connect?v=1&host=vpn.example.org&dtls=56000&wg=56001&local=9000&password=test"
        assertEquals("teams", WdttPlus().vkAuthMode)
        for (suffix in listOf("", "&hashes=exampleHash123456789")) {
            val node = ProfileImport.parse(uri + suffix).outbounds.single() as WdttPlus
            assertEquals("teams", node.vkAuthMode)
            assertFalse(app.qthrone.mobile.bg.carrier.CarrierPlan.requiresAutoJsToken(node))
        }
        for (mode in listOf("auto_js", "anonymous")) {
            val node = WdttPlus().apply { assertTrue(parseFromLink(uri + "&vk_auth_mode=" + mode)) }
            assertEquals(mode, node.vkAuthMode)
            val refresh = ProfileImport.parse(uri).outbounds.single() as WdttPlus
            app.qthrone.mobile.bg.carrier.NativeHashPolicy.preserve(refresh, listOf(node))
            assertEquals(mode, refresh.vkAuthMode)
            assertEquals(mode, WdttPlus().apply { assertTrue(parseFromLink(node.exportToLink())) }.vkAuthMode)
        }
    }

    @Test fun teamsSurvivesRefreshWithoutPersonalToken() {
        val profile = WdttPlus().apply {
            server = "example.org"
            password = "test"
            vkAuthMode = "teams"
            hashSource = "auto"
        }
        val saved = WdttPlus().apply { assertTrue(parseFromJson(profile.exportToJson())) }
        assertEquals("teams", saved.vkAuthMode)
        val incoming = WdttPlus().apply { server = profile.server; password = profile.password; vkAuthMode = "auto_js" }
        assertTrue(app.qthrone.mobile.bg.carrier.CarrierPlan.requiresAutoJsToken(incoming))
        app.qthrone.mobile.bg.carrier.NativeHashPolicy.preserve(incoming, listOf(saved))
        assertEquals("teams", incoming.vkAuthMode)
        assertFalse(app.qthrone.mobile.bg.carrier.CarrierPlan.requiresAutoJsToken(incoming))
    }

    @Test fun legacyXhttpPreservesSubscriptionAndMultipleUsers() {
        val profile = Custom().apply {
            subtype = Custom.CUSTOM_XRAY_OUTBOUND
            config = """{"protocol":"vless","settings":{"vnext":[{"address":"example.org","port":443,"users":[{"id":"test"}]}]},"streamSettings":{"network":"xhttp"}}"""
        }
        val runtime = profile.xrayRuntimeConfig()
        assertEquals("test",runtime.obj("settings").string("id"))
        assertEquals("none",runtime.obj("settings").string("encryption"))
        assertEquals("xhttp",runtime.obj("streamSettings").string("network"))
        assertTrue(profile.configObject().obj("settings").contains("vnext"))
        profile.config = profile.config.replace("""{"id":"test"}""","""{"id":"a"},{"id":"b"}""")
        assertTrue(profile.xrayRuntimeConfig().obj("settings").contains("vnext"))
    }

    private val hash = "abcDEF123_-xyz789"

    @Test fun connectLinksBecomeWdttPlusProfiles() {
        val result = ProfileImport.parse("wdtt://connect?v=1&host=192.0.2.5&dtls=56000&wg=56001&local=9000&password=p%40ss&hashes=$hash&name=Home&max_workers=36")
        val profile = result.outbounds.single() as WdttPlus
        assertEquals("WDTT Plus", profile.displayType())
        assertEquals("192.0.2.5", profile.server)
        assertEquals(56000, profile.serverPort)
        assertEquals("p@ss", profile.password)
        assertEquals(listOf(hash), profile.hashes)
        assertEquals("Home", profile.name)
        assertEquals(36, profile.workers)
        val again = WdttPlus().apply { assertTrue(parseFromLink(profile.exportToLink())) }
        // The device id is per install and never travels in a link.
        assertEquals(profile.exportToJson().also { it.remove("device_id") }.toCompact(), again.exportToJson().also { it.remove("device_id") }.toCompact())
    }

    @Test fun plainWdttLinksAreShownAsWdtt() {
        val profile = ProfileImport.parse("wdtt://192.0.2.6:56000:56001:9000:secret:$hash").outbounds.single() as WdttPlus
        assertEquals("WDTT", profile.displayType())
        assertEquals(56001, profile.wgPort)
        assertEquals("wdtt://192.0.2.6:56000:56001:9000:secret:$hash", profile.exportToLink())
    }

    @Test fun fullVkCallUrlsInProfileBecomeUsableHashes() {
        val links = listOf(hash, hash + "2", hash + "3").joinToString(",") {
            "https://vk.com/call/join/$it"
        }
        val encoded = java.net.URLEncoder.encode(links, "UTF-8")
        val profile = ProfileImport.parse(
            "wdtt://connect?v=1&host=192.0.2.5&dtls=56000&wg=56001&local=9000&password=p&hashes=$encoded"
        ).outbounds.single() as WdttPlus
        assertEquals(listOf(hash, hash + "2", hash + "3"), profile.hashes)
    }

    @Test fun startsLikeTheOriginalApp() {
        val profile = WdttPlus()
        assertTrue(profile.parseFromLink("wdtt://connect?v=1&host=192.0.2.5&dtls=56000&wg=56001&local=9000&password=p&hashes=$hash"))
        val config = profile.privateConfig(1080, 1081, app.qthrone.mobile.bg.carrier.CarrierBridgeCredentials("u", "pw"))
        val args = config.array("args").strings()
        for (flag in listOf("-startup-config-stdin=true", "-socks-auth=true", "-vkcalls-preflight=true", "-config-first-start=true"))
            assertTrue(flag, flag in args)
        assertEquals("18", args[args.indexOf("-n") + 1])
        assertEquals("socks5", args[args.indexOf("-mode") + 1])
        assertEquals("pw", config.obj("start").string("socks_password"))
    }
}
