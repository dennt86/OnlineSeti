package app.qthrone.mobile.route

import org.junit.Assert.*
import org.junit.Test
import app.qthrone.mobile.outbound.config.*
import app.qthrone.mobile.outbound.types.Socks
import app.qthrone.mobile.outbound.json.JsonInput
import app.qthrone.mobile.outbound.json.JsonObject

class OnlinesetiRoutingTest {
    @Test fun generatedConfigHasDirectDnsAndOfflineSeeds() {
        val proxy = Socks().apply { server = "192.0.2.1"; serverPort = 1080 }
        val catalog = RuleSetCatalog(OnlinesetiRouting.bundledTags.map { it to "https://example.org/$it.srs" })
        val generated = ConfigGenerator(ProfileProvider { proxy }, GeneratorSettings(vpnMode = true),
            routing = RoutingInput(OnlinesetiRouting.defaultProfile(), catalog)).build(1)
        assertNull(generated.error)
        val config = JsonInput.parseObject(generated.coreConfig)
        val route = config.obj("route")
        assertEquals("proxy", route.string("final"))
        val sets = route.array("rule_set").filterIsInstance<JsonObject>()
        assertEquals(4, sets.size)
        sets.forEach {
            assertEquals("remote", it.string("type"))
            assertEquals("https://example.org/${it.string("tag")}.srs", it.string("url"))
            assertEquals("12h", it.string("update_interval"))
            assertEquals(OnlinesetiRouting.seedPath(it.string("tag")), it.string("initial_path"))
            assertEquals("proxy", it.obj("http_client").string("detour"))
        }
        assertTrue(route.array("rules").filterIsInstance<JsonObject>().any {
            it.array("rule_set").contains("geoip-ru") && it.string("outbound") == "direct" &&
                it.array("network_type").contains("wifi")
        })
        assertTrue(config.obj("dns").array("rules").filterIsInstance<JsonObject>().any {
            it.array("rule_set").contains("geosite-category-ru") && it.string("server") == "dns-direct"
        })
    }
    @Test fun russianAndLocalTrafficIsDirectWhileDefaultRemainsProxy() {
        val p = OnlinesetiRouting.defaultProfile()
        assertEquals(OutboundIds.PROXY, p.default_outbound_id)
        assertEquals("hijack-dns", p.rules.first().action)
        assertTrue(p.rules[1].ip_is_private)
        assertEquals(OutboundIds.DIRECT, p.rules[1].outbound_id)
        assertEquals(OutboundIds.DIRECT, p.rules[2].outbound_id)
        assertEquals(listOf("wifi"), p.rules[2].network_type)
        assertFalse(p.directSites().contains("ruleset:geosite-category-ru"))
        assertFalse(p.directIps().contains("ruleset:geoip-ru"))
        assertTrue(p.conditionalSites().any {
            it.outbound == OutboundIds.DIRECT && it.conditions.array("network_type").contains("wifi") &&
                it.sites.contains("ruleset:geosite-category-ru")
        })
    }

    @Test fun migrationPreservesCustomizedProfiles() {
        assertTrue(OnlinesetiRouting.isLegacyDefault(RouteProfile.defaultProfile()))
        assertFalse(OnlinesetiRouting.isLegacyDefault(RouteProfile.defaultProfile().apply {
            rules[0].domain.add("example.org")
        }))
        assertFalse(OnlinesetiRouting.isLegacyDefault(RouteProfile.defaultProfile().apply {
            rules.add(RouteRule().apply { ip_is_private = true })
        }))
        assertFalse(OnlinesetiRouting.isLegacyDefault(RouteProfile.defaultProfile().apply {
            default_outbound_id = OutboundIds.DIRECT
        }))
        assertFalse(OnlinesetiRouting.isLegacyDefault(OnlinesetiRouting.defaultProfile()))
    }

    @Test fun cellularBypassMigrationOnlyChangesUntouchedStockProfile() {
        val oldStock = OnlinesetiRouting.defaultProfile().apply {
            rules.last().network_type.clear()
            rules.last().name = "Российские сервисы напрямую"
        }
        assertTrue(OnlinesetiRouting.isUnrestrictedRussiaDefault(oldStock))
        assertFalse(OnlinesetiRouting.isUnrestrictedRussiaDefault(OnlinesetiRouting.defaultProfile()))
        assertFalse(OnlinesetiRouting.isUnrestrictedRussiaDefault(oldStock.copy().apply {
            rules.last().domain.add("private.example")
        }))
        assertFalse(OnlinesetiRouting.isUnrestrictedRussiaDefault(oldStock.copy().apply {
            default_outbound_id = OutboundIds.DIRECT
        }))
    }

    @Test fun onlyBundledSetsUseOfflineSeed() {
        assertNull(OnlinesetiRouting.seedPath("geosite-unknown"))
        assertEquals("onlineseti-rules/geoip-ru.srs", OnlinesetiRouting.seedPath("geoip-ru"))
    }

    @Test fun cellularDirectSwitchOnlyChangesUntouchedStockProfileAndDoesNotMutateIt() {
        val stock = OnlinesetiRouting.defaultProfile()
        assertTrue(OnlinesetiRouting.isStockRussiaProfile(stock))

        val enabled = OnlinesetiRouting.withCellularDirect(stock, true)
        assertTrue(enabled.rules.last().network_type.isEmpty())
        assertEquals(listOf("wifi"), stock.rules.last().network_type)
        assertTrue(OnlinesetiRouting.isStockRussiaProfile(enabled))

        val disabled = OnlinesetiRouting.withCellularDirect(enabled, false)
        assertEquals(listOf("wifi"), disabled.rules.last().network_type)
        val custom = stock.copy().apply { rules.last().domain_suffix.add("private.example") }
        assertFalse(OnlinesetiRouting.isStockRussiaProfile(custom))
        assertSame(custom, OnlinesetiRouting.withCellularDirect(custom, true))
    }

    @Test fun defaultRussiaRulesWorkWhenRemoteCatalogIsEmpty() {
        val proxy = Socks().apply { server = "192.0.2.1"; serverPort = 1080 }
        val generated = ConfigGenerator(ProfileProvider { proxy }, GeneratorSettings(vpnMode = true),
            routing = RoutingInput(OnlinesetiRouting.defaultProfile(), RuleSetCatalog(emptyList()))).build(1)
        assertNull(generated.error)
        val ruleSets = JsonInput.parseObject(generated.coreConfig).obj("route").array("rule_set")
            .filterIsInstance<JsonObject>()
        assertEquals(OnlinesetiRouting.bundledTags.toSet(), ruleSets.map { it.string("tag") }.toSet())
        ruleSets.forEach {
            assertEquals("local", it.string("type"))
            assertEquals(OnlinesetiRouting.seedPath(it.string("tag")), it.string("path"))
        }
    }
}
