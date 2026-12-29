package app.qthrone.mobile.group

import app.qthrone.mobile.bg.ProfileValidator
import app.qthrone.mobile.bg.carrier.*
import app.qthrone.mobile.database.ProxyGroup
import app.qthrone.mobile.database.SubUserInfo
import app.qthrone.mobile.database.SubscriptionOptions
import app.qthrone.mobile.outbound.import.ProfileImport
import app.qthrone.mobile.outbound.types.*
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class NativeBundleIncidentTest {
    private val regular = "socks://192.0.2.10:1080#Standard"
    private val wd = "wdtt://connect?v=1&host=wd.invalid&dtls=56000&wg=56001&local=9000&password=test&name=WDTT"
    private val mr = Mrtt.SCHEME + Mrtt.encrypt("connect?v=2&host=mr.invalid&peer=56020&password=test&name=MRTT")
    private fun parse(text: String) = ProfileImport.parse(text).outbounds

    @Test fun fullBundleAndBase64RetainBothWithoutHashes() {
        for (suffix in listOf("", "&hashes=", "&hashes=exampleHash123456789")) {
            val text = listOf(regular, wd + suffix, mr).joinToString("\n")
            for (input in listOf(text, Base64.getEncoder().encodeToString(text.toByteArray()))) {
                val parsed = parse(input)
                val kept = SubscriptionNameFilter.apply(parsed, SubscriptionOptions(), "lab")
                assertEquals(listOf("socks","wdttplus","mrtt"), kept.map { it.type })
                val w = kept[1] as WdttPlus
                assertEquals("teams", w.vkAuthMode)
                assertFalse(CarrierPlan.requiresAutoJsToken(w))
                assertEquals("teams", (kept[2] as Mrtt).provider)
                val excluded = SubscriptionOptions(nameExclude = "WDTT|MRTT")
                assertEquals(listOf("socks"), SubscriptionNameFilter.apply(parsed, excluded, "lab").map { it.type })
            }
        }
    }

    @Test fun legacySixToFullEightKeepsOldRowsAndLocalChoicesOnRefresh() {
        val six = (1..6).joinToString("\n") { "socks://192.0.2.$it:1080#Node$it" }
        val legacy = parse(Base64.getEncoder().encodeToString(six.toByteArray()))
        val bundle = "$six\n$wd\n$mr"
        val first = parse(bundle)
        assertEquals(6, legacy.size)
        assertEquals(8, first.size)
        val old = legacy.mapIndexed { i, node ->
            OldEntry(i.toLong(), SubscriptionReconcile.contentKey(node.exportToJson().toCompact()),
                SubscriptionReconcile.identityKey(node.type, node.exportIdentity().toCompact()), node.name)
        }
        val index = ContentIndex(old)
        val entries = first.mapIndexed { i, node ->
            NewEntry(node.name).apply {
                content = SubscriptionReconcile.contentKey(node.exportToJson().toCompact())
                contentKnown = index.knows(content)
                index.noteArrival(content)
                val claimed = index.claim(content)
                reused = claimed != null
                id = claimed ?: (100L + i)
                identity = SubscriptionReconcile.identityKey(node.type, node.exportIdentity().toCompact())
            }
        }
        val plan = SubscriptionReconcile.reconcile(old, entries, index)
        assertEquals((0L..5L).toList(), plan.order.take(6))
        assertEquals(2, plan.added.size)
        assertTrue(plan.stale.isEmpty())
        val previous = first.filterIsInstance<Qwdtt>()
        (previous.first() as WdttPlus).apply { workers = 18; vkAuthMode = "teams" }
        (previous.last() as Mrtt).apply { provider = "vk"; modeChosenLocally = true; useServer = false }
        val next = parse(bundle).filterIsInstance<Qwdtt>()
        next.forEach { NativeHashPolicy.preserve(it, previous) }
        assertEquals(18, next.first().workers)
        assertEquals("teams", (next.first() as WdttPlus).vkAuthMode)
        assertEquals("vk", (next.last() as Mrtt).provider)
        assertEquals(previous.map { it.deviceId }, next.map { it.deviceId })
    }

    @Test fun invalidLinesDoNotInventProfilesOrHideValidSibling() {
        assertEquals(listOf("socks"), parse(regular).map { it.type })
        assertEquals(listOf("socks","mrtt"), parse(regular+"\n"+wd.replace("wg=56001","wg=bad")+"\n"+mr).map { it.type })
        assertEquals(listOf("wdttplus"), parse(wd+"\nmrtt://bad").map { it.type })
    }

    @Test fun newGuestAtReusedAddressDoesNotBorrowPersonalMode() {
        val oldW = parse(wd).single() as WdttPlus
        oldW.vkAuthMode = "auto_js"
        oldW.hashSource = "auto"
        oldW.deviceId = "old-device"
        val oldM = parse(mr).single() as Mrtt
        oldM.provider = "vk"
        oldM.useServer = false
        oldM.modeChosenLocally = true
        oldM.deviceId = "old-device"
        for (same in listOf(false,true)) {
            val fresh = parse(wd+"&vk_auth_mode=teams\n"+Mrtt.SCHEME+Mrtt.encrypt(
                "connect?v=2&host=mr.invalid&peer=56020&password=test&name=MRTT&provider=teams"))
            val w = fresh.first() as WdttPlus
            val m = fresh.last() as Mrtt
            for (node in listOf<Qwdtt>(w,m)) {
                if (!same) node.password = "separate-access"
                node.deviceId = "fresh-device"
                NativeHashPolicy.preserve(node, listOf(oldW,oldM))
                assertEquals(if (same) "old-device" else "fresh-device", node.deviceId)
            }
            assertEquals(if (same) "auto_js" else "teams",w.vkAuthMode)
            assertEquals(if (same) "vk" else "teams",m.provider)
        }
    }

    @Test fun expiredOrUnlinkedBlocksStartupButIsNotCorruptConfiguration() {
        val group = ProxyGroup(url="https://lab.invalid/", subMetadata=SubUserInfo(valid=true, expire=100))
        assertTrue(VkAutoJsPolicy.available(group,true,false,99))
        assertFalse(VkAutoJsPolicy.available(group,true,false,100))
        assertFalse(VkAutoJsPolicy.available(group,false,false,99))
        assertTrue(ProfileValidator.nativeConfiguration { throw NativeAccountRequired("missing") }.valid)
        assertFalse(ProfileValidator.nativeConfiguration { throw IllegalArgumentException("bad port") }.valid)
    }
}
