package app.qthrone.mobile.bg.carrier

import app.qthrone.mobile.outbound.types.Qwdtt
import app.qthrone.mobile.outbound.types.Socks
import app.qthrone.mobile.outbound.json.JsonArray
import java.net.ServerSocket
import java.net.DatagramSocket
import java.net.InetAddress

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
                (profile.vkAuthMode == "auto_js" || profile.hashSource == "auto")

        fun qwdtt(profileId:Long, profile:NativeCarrier):CarrierPlan {
            val identity=(profile as app.qthrone.mobile.outbound.Outbound).exportToJson().also { it.remove("name");it.remove("tag") }.toCompact()
            val key=java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
            CarrierPool.activePlan(key)?.let { return it }
            val wdttPlus=profile as? app.qthrone.mobile.outbound.types.WdttPlus
            // Older profiles may have automatic account-created hashes saved while auth mode
            // was still anonymous. Auto hashes are inherently an account-backed flow for WDTT+.
            val autoJs=wdttPlus!=null && requiresAutoJsToken(wdttPlus)
            if(wdttPlus!=null && (autoJs || profile.hashSource=="auto")) {
                val entity=app.qthrone.mobile.database.ProfileManager.getProfile(profileId)
                val group=entity?.let { app.qthrone.mobile.database.GroupRepo.get(it.groupId) }
                val account=VkRelayAccount.uiInfo()
                require(autoJs && VkAutoJsPolicy.available(group,account.linked,account.needsRelink)) {
                    "WDTT Plus Auto JS требует профиль из действующей подписки и привязанный VK-аккаунт"
                }
            }
            val runtimeProfile = if(wdttPlus != null && autoJs && profile.hashSource == "auto") {
                val copy = app.qthrone.mobile.outbound.OutboundFactory.newByType(wdttPlus.type) as Qwdtt
                check(copy.parseFromJson(wdttPlus.exportToJson()))
                // Auto JS gets TURN credentials from its account-owned Calls session. These
                // labels only tell the native client how many independent worker groups to run;
                // creating real VK join calls here both duplicates the Auto JS flow and can
                // block startup on the interactive OAuth screen.
                val groups = ((wdttPlus.workers + 8) / 9).coerceIn(1, 12)
                copy.hashes = (1..groups).map { "auto-js-group-$it" }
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
                            start["vk_auth"]="auto_js"
                            // Never let WDTT silently fall back to anonymous VK calls. The service
                            // preflight must finish OAuth before config generation reaches here.
                            val token=VkRelayAccount.cachedAccessTokenForAutoJs()
                                ?: error("Нет подтверждённого VK-входа для WDTT Plus. Откройте Настройки → VK-релей и подтвердите вход")
                            start["vk_access_token"]=token
                        }
                    }
                CarrierPlan(profileId,profile.carrierKind,tcp.localPort,key,credentials,privateConfig.toCompact())
            } }
        }
    }
}
