// Adapted from ttrroyy/RawlineMobile rawline-1.2.3, GPL-3.0.
package app.qthrone.mobile.outbound.types

import app.qthrone.mobile.outbound.import.ProfileImport
import app.qthrone.mobile.outbound.json.JsonInput
import app.qthrone.mobile.outbound.json.jsonObjectOf
import org.junit.Assert.*
import org.junit.Test
import app.qthrone.mobile.bg.carrier.*

/** MRTT 1.5 links (LegacyMrttLink of the app), server bindings and the server bundle. */
class MrttLinkTest {
    private val pin = "sha256/" + "A".repeat(43) + "="
    private val key = "0123456789abcdef0123456789abcdef"
    private fun link(plain: String) = Mrtt.SCHEME + Mrtt.encrypt(plain)
    private fun encode(value: String) = java.net.URLEncoder.encode(value, "UTF-8")

    @Test fun readsAV2LinkWithServerAccess() {
        val sa = jsonObjectOf("pin" to pin, "bp" to 57000, "dns" to "m.example.org", "dk" to key, "prov" to "max").toCompact()
        val profile = Mrtt().apply {
            assertTrue(parseFromLink(link("connect?v=2&name=Home&host=vpn.example.com&peer=46000&password=p1&client=9000&workers=12&sa=" + encode(sa))))
        }
        assertEquals("vpn.example.com", profile.server); assertEquals(46000, profile.serverPort)
        assertEquals("max", profile.provider); assertEquals(12, profile.workers)
        assertTrue(profile.hasServerBinding())
        val grant = profile.serverBinding("max")
        assertEquals("https://vpn.example.com:57000/api/turn-binding", grant.string("url"))
        assertEquals(Mrtt.bindingGrant("max", "p1"), grant.string("grant"))
        assertEquals("m.example.org", grant.string("dns"))
        assertEquals(sa, Mrtt.importLink(profile.exportToLink())!!.string("server_access"))
    }
    @Test fun panelAccountChoiceSurvivesSubscriptionAndJson() {
        for (service in listOf("vk","max")) for (selected in listOf(true,false)) {
            val sa=jsonObjectOf("pin" to pin,"prov" to service,"server_selected" to selected,"dns" to "m.example.org","dk" to key).toCompact()
            val uri=link("connect?v=2&host=vpn.example.org&peer=46000&password=p&sa="+encode(sa))
            val profile=ProfileImport.parse(Mrtt.encodeSubscription("S",listOf("Home" to uri))).outbounds.single() as Mrtt
            val copy=Mrtt().apply { assertTrue(parseFromJson(profile.exportToJson())) }
            assertEquals(selected,copy.useServer)
            assertEquals(service,copy.provider)
            if(selected) assertEquals(service,copy.serverBinding(service).string("provider"))
        }
    }

    @Test fun missingMdttDoesNotRedirectServerAccountToPersonalLogin() {
        val sa=jsonObjectOf("pin" to pin,"prov" to "vk","server_selected" to true).toCompact()
        val profile=Mrtt().apply { assertTrue(parseFromLink(link("connect?v=2&host=vpn.example.org&peer=46000&password=p&sa="+encode(sa)))) }
        assertTrue(profile.useServer && profile.hasServerBinding())
        assertTrue(runCatching { profile.serverBinding("vk") }.exceptionOrNull()?.message?.contains("MDTT")==true)
    }

    @Test fun aLinkWithoutMdttRunsOnTheClientsOwnAccount() {
        val profile = Mrtt().apply { assertTrue(parseFromLink(link("connect?v=2&host=h.example&peer=46000&password=p&sa=" + encode(jsonObjectOf("pin" to pin).toCompact())))) }
        assertEquals("vk", profile.provider)
        assertFalse(profile.hasServerBinding())
        // Older links' hashes and rooms are not MRTT 1.3's: they import without them.
        val old = Mrtt().apply { assertTrue(parseFromLink(link("connect?v=2&host=h.example&peer=1&password=p&hashes=" + "a".repeat(16)))) }
        assertTrue(old.hashes.isEmpty())
    }
    @Test fun grantIsTheServersBindingSecret() {
        val grant = Mrtt.bindingGrant("vk", "secret")
        assertTrue(grant.matches(Regex("[A-Za-z0-9_-]{43}")))
        assertNotEquals(grant, Mrtt.bindingGrant("max", "secret"))
    }
    @Test fun aV3LinkNeedsAGrantForItsOwnPeer() {
        val grant = jsonObjectOf("provider" to "vk", "peer" to "vpn.example.com:46000", "url" to "https://vpn.example.com:56002/api/turn-binding",
            "grant" to Mrtt.bindingGrant("vk", "p"), "pin" to pin, "dns" to "m.example.org", "dk" to key).toCompact()
        val plain = "connect?v=3&host=vpn.example.com&peer=46000&password=p&binding=" + encode(grant)
        assertEquals("vk", Mrtt.importLink(link(plain))!!.string("provider"))
        assertNull(Mrtt.importLink(link(plain.replace("peer=46000", "peer=46001"))))
    }
    @Test fun v3AccountModeSurvivesSharingAndLatencyProbes() {
        val peer = "vpn.example.com:46000"
        val grants = listOf("vk","max").map { service ->
            jsonObjectOf("provider" to service, "peer" to peer, "url" to "https://vpn.example.com:56002/api/turn-binding",
                "grant" to Mrtt.bindingGrant(service,"p"), "pin" to pin, "dns" to "m.example.org", "dk" to key)
        }
        val binding = jsonObjectOf("selected" to "max", "server_selected" to false,
            "bindings" to app.qthrone.mobile.outbound.json.JsonArray.of(*grants.toTypedArray()))
        val profile = Mrtt()
        assertTrue(profile.parseFromLink(link("connect?v=3&host=vpn.example.com&peer=46000&password=p&binding="+encode(binding.toCompact()))))
        assertFalse(profile.useServer)
        assertEquals("max",profile.provider)
        for (service in listOf("vk","max")) for (bound in listOf(false,true)) {
            profile.provider=service
            profile.useServer=bound
            val copy=Mrtt()
            assertTrue(copy.parseFromLink(profile.exportToLink()))
            assertEquals(service,copy.provider)
            assertEquals(bound,copy.useServer)
            copy.turnAccount=jsonObjectOf("provider" to service,"token" to "fixture")
            val config=copy.privateConfig(1080,1081,CarrierBridgeCredentials.fresh())
            val probe=JsonInput.parseObject(NativeSessionPolicy.probeConfig(CarrierKind.MRTT,config.toCompact(),false))
            for (runtime in listOf(config,probe)) {
                assertEquals(bound,runtime.contains("binding"))
                assertEquals(!bound,runtime.contains("turn_account"))
                assertEquals(service,runtime.obj(if(bound) "binding" else "turn_account").string("provider"))
                assertFalse(runtime.contains("teams"))
            }
            assertTrue(NativeSessionPolicy.sharesRemoteSession(CarrierKind.MRTT,config.toCompact(),CarrierKind.MRTT,probe.toCompact()))
        }
        profile.provider="teams"
        val guest=profile.privateConfig(1080,1081,CarrierBridgeCredentials.fresh())
        assertTrue(guest.bool("teams"))
        assertFalse(guest.contains("binding") || guest.contains("turn_account"))
    }
    @Test fun sharingADeployedClientUpdatesOnlyThePeerPort() {
        val stale = "connect?v=2&host=vpn.example.com&peer=43000&password=a%2Bb&future=%2B"
        val updated = Mrtt.withPeerPort(link(stale), 43817)
        assertEquals(stale.replace("peer=43000", "peer=43817"), Mrtt.decrypt(updated.removePrefix(Mrtt.SCHEME)))
        assertEquals(updated, Mrtt.withPeerPort(updated, 43817))
    }
    @Test fun refusesWhatTheOriginalRefuses() {
        for (plain in listOf("connect?v=2&host=127.0.0.1&peer=1&password=p", "connect?v=2&host=h&peer=70000&password=p",
            "connect?v=1&host=h&peer=1&password=p", "connect?v=2&host=h&peer=1&password=p&peer=2", "mrtt://connect?v=2&host=h&peer=1"))
            assertNull(plain, Mrtt.importLink(link(plain)))
        assertNull(Mrtt.importLink("csqtt://x"))
    }
    @Test fun subscriptionTakesOnlyValidLinks() {
        val ok = link("connect?v=2&host=vpn.example.com&peer=46000&password=p")
        val sub = Mrtt.SUBSCRIPTION_SCHEME + Mrtt.encrypt(jsonObjectOf("v" to 1, "name" to "S", "links" to app.qthrone.mobile.outbound.json.JsonArray.of(
            jsonObjectOf("name" to "ok", "link" to ok), jsonObjectOf("name" to "bad", "link" to "vless://x@y:1"))).toCompact())
        val parsed = ProfileImport.parse(sub).outbounds
        assertEquals(listOf("ok"), parsed.map { it.name })
        assertEquals("mrtt", parsed.single().type)
    }
    @Test fun unavailableMaxDoesNotUseVk() {
        val p=Mrtt().apply { server="vpn.example.org";password="p";provider="max";useServer=false }
        assertFalse(p.availableForSelection())
        assertThrows(IllegalArgumentException::class.java) { p.privateConfig(1080,1081,CarrierBridgeCredentials.fresh()) }
        p.provider="teams"
        assertTrue(p.availableForSelection())
        assertFalse(p.exportToJson().contains("turn_account"))
    }

    @Test fun brokenServerBindingIsNotPersonalAuthorization() {
        assertNull(Mrtt.importLink(link("connect?v=2&host=vpn.example.org&peer=46000&password=p&sa=broken")))
    }
    @Test fun sharingPersonalMaxOrTeamsDoesNotSelectVk() {
        for(service in listOf("max","teams")) {
            val p=Mrtt().apply { server="vpn.example.org";password="p";provider=service;useServer=false }
            val saved=Mrtt()
            assertTrue(saved.parseFromLink(p.exportToLink()))
            assertEquals(service,saved.provider)
        }
    }
    @Test fun healthyAgainBeforeDeadlineDoesNotRestart() {
        var time=100L
        val h=NativeTransportHealth { time }
        h.accept("[MRTT diagnostic] READY")
        h.accept("[MRTT diagnostic] ACTIVE_ZERO")
        time+=3500
        assertFalse(h.needsRestart(false,false))
        h.accept("[MRTT diagnostic] READY")
        time+=5000
        assertFalse(h.needsRestart(false,false))
    }
}
