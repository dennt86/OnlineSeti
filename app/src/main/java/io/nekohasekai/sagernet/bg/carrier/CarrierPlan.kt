package app.qthrone.mobile.bg.carrier

import app.qthrone.mobile.outbound.types.Qwdtt
import app.qthrone.mobile.outbound.types.Socks
import app.qthrone.mobile.outbound.json.JsonArray
import java.net.ServerSocket
import java.net.DatagramSocket
import java.net.InetAddress

/** A missing session or entitlement blocks startup but does not corrupt a saved profile. */
internal class NativeAccountRequired(message: String) : IllegalArgumentException(message)

/** One generation owns its bridge; no runtime secret is written back to a stored profile. */
class CarrierPlan private constructor(
    val profileId:Long, val kind:CarrierKind, val port:Int, val key:String,
    val credentials:CarrierBridgeCredentials, val privateJson:String,
) {
    fun outbound()=Socks().also {
        it.server="127.0.0.1";it.serverPort=port
        it.username=credentials.username;it.password=credentials.password
    }
    companion object {
        /** True when a WDTT Plus profile must have the linked VK account token before native startup. */
        fun requiresAutoJsToken(profile: app.qthrone.mobile.outbound.Outbound): Boolean =
            profile is app.qthrone.mobile.outbound.types.WdttPlus &&
                profile.vkAuthMode != "teams" && (profile.vkAuthMode == "auto_js" || profile.hashSource == "auto")

        fun qwdtt(profileId:Long, profile:NativeCarrier):CarrierPlan {
            val identity=(profile as app.qthrone.mobile.outbound.Outbound).exportToJson().also { it.remove("name");it.remove("tag") }.toCompact()
            val key=java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
            CarrierPool.activePlan(key)?.let { return it }
            val wdttPlus=profile as? app.qthrone.mobile.outbound.types.WdttPlus
            // Older profiles may have automatic account-created hashes saved while auth mode
            // was still anonymous. Auto hashes are inherently an account-backed flow for WDTT+.
            val autoJs=wdttPlus!=null && requiresAutoJsToken(wdttPlus)
            if(wdttPlus!=null && autoJs) {
                val entity=app.qthrone.mobile.database.ProfileManager.getProfile(profileId)
                val group=entity?.let { app.qthrone.mobile.database.GroupRepo.get(it.groupId) }
                val account=VkRelayAccount.uiInfo()
                if (!VkAutoJsPolicy.available(group,account.linked,account.needsRelink)) {
                    throw NativeAccountRequired("WDTT Plus Auto JS требует профиль из действующей подписки и привязанный VK-аккаунт")
                }
            }
            val runtimeProfile = if(profile is app.qthrone.mobile.outbound.types.Mrtt &&
                profile.provider=="vk" && !(profile.useServer && profile.hasServerBinding())) {
                val token=VkRelayAccount.cachedAccessTokenForAutoJs() ?: throw NativeAccountRequired("MRTT: войдите в VK в настройках")
                app.qthrone.mobile.outbound.types.Mrtt().also {
                    check(it.parseFromJson(profile.exportToJson()))
                    it.turnAccount=app.qthrone.mobile.outbound.json.jsonObjectOf("provider" to "vk","token" to token,"device_id" to it.deviceId)
                }
            } else if(wdttPlus != null && autoJs && profile.hashSource == "auto") {
                val copy = app.qthrone.mobile.outbound.OutboundFactory.newByType(wdttPlus.type) as Qwdtt
                check(copy.parseFromJson(wdttPlus.exportToJson()))
                // Auto JS owns one VK Calls conversation and fetches TURN credentials directly
                // through that account. The labels only preserve WDTT's worker-group count;
                // they are never sent to VK as anonymous call links in auto_js mode.
                val groups = ((wdttPlus.workers + 8) / 9).coerceIn(1, 12)
                copy.hashes = List(groups) { index -> "qthrone-auto-js-${index + 1}" }
                copy.hashSource = "manual"
                copy
            } else if(profile is Qwdtt && profile.type == "qwdtt" && profile.hashSource == "auto") {
                val copy = app.qthrone.mobile.outbound.OutboundFactory.newByType(profile.type) as Qwdtt
                check(copy.parseFromJson(profile.exportToJson()))
                copy.hashes = profile.hashes.ifEmpty { VkRelayAccount.hashes(((profile.workers+26)/27).coerceIn(1,4)) }
                copy.hashSource = "manual"
                copy
            } else profile
            val loopback=InetAddress.getByName("127.0.0.1")
            val credentials=CarrierBridgeCredentials.fresh()
            return ServerSocket(0,1,loopback).use { tcp -> DatagramSocket(0,loopback).use { udp ->
                val privateConfig=runtimeProfile.privateConfig(tcp.localPort,udp.localPort,credentials).also {
                        if(profile is Qwdtt && profile.type=="qwdtt" && profile.hashSource=="auto") it["vk_auth"]="account"
                        if(profile is app.qthrone.mobile.outbound.types.WdttPlus && autoJs) {
                            val accountHashes=if(profile.hashSource=="auto") (runtimeProfile as? Qwdtt)?.hashes.orEmpty() else profile.hashes
                            require(accountHashes.isNotEmpty()) { "Добавьте в профиль хэши звонков VK, созданные клиентом" }
                            it["hashes"]=JsonArray.of(*accountHashes.toTypedArray())
                            it.obj("start")["vk_hashes"]=accountHashes.joinToString(",")
                            val start=it.obj("start")
                            val accountToken=VkRelayAccount.cachedAccessTokenForAutoJs()
                                ?: throw NativeAccountRequired("Нет актуального токена VK Auto JS; обновите вход в Настройки → VK-релей")
                            // Keep the account token in the per-run private config only. The
                            // native client starts a VK Calls owner session and gets TURN data
                            // directly, without stalling on a foreground WebView confirmation.
                            start["vk_auth"]="auto_js"
                            start["vk_access_token"]=accountToken
                        }
                    }
                CarrierPlan(profileId,profile.carrierKind,tcp.localPort,key,credentials,privateConfig.toCompact())
            } }
        }
    }
}
