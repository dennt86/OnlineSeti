package app.qthrone.mobile.bg.carrier

import app.qthrone.mobile.outbound.json.JsonInput
import app.qthrone.mobile.outbound.json.JsonObject

/** Custom full configurations must not reopen the per-app VPN bypass through local listeners. */
object VpnListenerPolicy {
    fun check(config:String, allowSharing: Boolean = false) {
        val json=JsonInput.parseObject(config)
        for(value in json.array("inbounds")) {
            val inbound=value as? JsonObject ?: error("Invalid VPN inbound configuration")
            if(inbound.string("type")=="tun") continue
            check(inbound.string("type") in listOf("socks","http","mixed")) {
                "VPN custom configuration contains an unsupported listening inbound; use the TUN inbound"
            }
            val explicitSharing = allowSharing &&
                (inbound.string("tag") == "mixed-in" && inbound.string("type") == "socks" ||
                    inbound.string("tag") == "http-in" && inbound.string("type") == "http") &&
                inbound.string("listen") == "0.0.0.0"
            check(explicitSharing || inbound.string("listen") in listOf("127.0.0.1","::1")) {
                "VPN proxy listeners must bind to loopback and require authentication"
            }
            if (explicitSharing) {
                validateSharedRoute(json, inbound.string("tag"))
            }
            val users=inbound.array("users")
            check(users.isNotEmpty()) { "VPN proxy listener requires authentication to prevent routing bypass" }
            for(user in users) {
                val account=user as? JsonObject ?: error("Invalid VPN proxy credentials")
                check(account.string("username").isNotEmpty() && account.string("password").length>=32) {
                    "VPN proxy listener requires a strong password of at least 32 characters"
                }
            }
        }
        val api=json.obj("experimental").obj("clash_api")
        if(api.string("external_controller").isNotEmpty()) {
            check(api.string("secret").length>=32) { "VPN dashboard API requires a strong secret of at least 32 characters" }
        }
    }

    private fun validateSharedRoute(config: JsonObject, tag: String) {
        for (value in config.obj("route").array("rules")) {
            val rule = value as? JsonObject ?: error("Invalid LAN proxy rule")
            val matches = rule.array("inbound").contains(tag)
            if (rule.string("action") == "reject") {
                if (matches && rule.size == 2) return
                continue
            }
            check(matches && rule.size == 3 && rule.string("action") == "route" &&
                rule.string("outbound") == "proxy") { "LAN proxy requires an unconditional tunnel route" }
            val nodes = (config.array("outbounds") + config.array("endpoints"))
                .filterIsInstance<JsonObject>().groupBy { it.string("tag") }
            val pending = ArrayDeque<String>()
            val verified = mutableSetOf<String>()
            pending.add("proxy")
            while (pending.isNotEmpty()) {
                val name = pending.removeFirst()
                if (!verified.add(name)) continue
                val node = nodes[name]?.singleOrNull() ?: error("Missing or ambiguous LAN proxy target")
                when (node.string("type")) {
                    "", "direct", "dns" -> error("Direct LAN proxy egress is disabled")
                    "auto-selector", "selector", "urltest" -> {
                        val members = node.array("outbounds").strings()
                        check(members.isNotEmpty()) { "Empty LAN proxy group" }
                        pending.addAll(members)
                    }
                }
            }
            return
        }
        error("Missing LAN proxy route")
    }
}
