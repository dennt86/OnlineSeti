package app.qthrone.mobile.bg.carrier

import app.qthrone.mobile.outbound.types.Qwdtt
import app.qthrone.mobile.outbound.types.Mrtt

object NativeHashPolicy {
    fun subscriptionIdentity(profile: Qwdtt): String = profile.exportIdentity().also {
        it.remove("hashes")
        it.remove("workers")
    }.toCompact()
    fun defaultDeviceId(hwid: String): String = java.util.UUID.nameUUIDFromBytes(
        ("qThrone-native:"+hwid).toByteArray(Charsets.UTF_8)).toString()
    fun preserve(incoming: Qwdtt, previous: List<Qwdtt>) {
        val sameType = previous.filter { it.type == incoming.type }
        val match = if (incoming is Mrtt || incoming.type == "wdttplus") {
            // Labels are not unique and may be reassigned to a different endpoint.
            val peers = sameType.filter { it.server == incoming.server && it.serverPort == incoming.serverPort }
            val exact = peers.filter { it.password == incoming.password }
            exact.singleOrNull() ?: exact.ifEmpty { peers }.singleOrNull {
                incoming.name.isNotBlank() && it.name == incoming.name
            }
        } else {
            val named = if (incoming.name.isNotBlank()) sameType.filter { it.name == incoming.name } else emptyList()
            named.singleOrNull() ?: sameType.singleOrNull {
                it.server == incoming.server && it.serverPort == incoming.serverPort && it.password == incoming.password
            }
        }
        if (incoming is Mrtt) {
            incoming.modeChosenLocally = false
            val old = match as? Mrtt ?: return
            // A reused pool address and label do not prove ownership of another access.
            if (incoming.provider == "teams" && old.provider != "teams" && old.password != incoming.password) return
            incoming.deviceId = old.deviceId
            incoming.deviceIdProvided = true
            incoming.retainLocalMode(old)
            return
        }
        match?.let {
            if (incoming.type == "wdttplus" && incoming.vkAuthMode == "teams" &&
                CarrierPlan.requiresAutoJsToken(it) && it.password != incoming.password) return
            incoming.deviceId=it.deviceId
            if (incoming.type == "wdttplus") incoming.vkAuthMode = it.vkAuthMode
            incoming.deviceIdProvided=true
            incoming.hashSource = it.hashSource; incoming.hashSourceChosen = true
            // The subscription owns its leading slots; local trailing slots survive until replaced.
            if (it.hashSource == "manual") incoming.hashes = mergeSlots(incoming.hashes,it.hashes,
                if(incoming.type=="csqtt") 6 else 4)
            incoming.workers=preservedWorkers(it.workers,workerLimit(it),workerLimit(incoming))
            // WG/RAW and TURN over TCP/UDP are the user's choice, kept like hashes and workers.
            incoming.mode=it.mode
            incoming.turnTcp=it.turnTcp
        }
    }
    fun workerLimit(profile:Qwdtt):Int {
        if(profile.type=="mrtt") return app.qthrone.mobile.outbound.types.Mrtt.MAX_WORKERS
        val slots=if(profile.type=="csqtt") 6 else 4
        val hashes=if(profile.hashSource=="auto") slots else profile.hashes.size.coerceIn(1,slots)
        // WDTT Plus groups 9 workers each up to 108 whatever the hash count.
        if(profile.type=="wdttplus") return 108
        return (hashes*27).coerceAtMost(if(profile.type=="csqtt") 126 else 108)
    }
    fun preservedWorkers(previous:Int,previousLimit:Int,currentLimit:Int):Int =
        if(previous>=previousLimit) currentLimit else previous.coerceIn(9,currentLimit)/9*9
    fun mergeSlots(subscription:List<String>, previous:List<String>,limit:Int):List<String> {
        val prefix=subscription.take(limit)
        return (prefix+previous.drop(prefix.size)).distinct().take(limit)
    }
}
