// Adapted from ttrroyy/RawlineMobile rawline-1.2.3, GPL-3.0.
package app.qthrone.mobile.outbound.types

import app.qthrone.mobile.bg.carrier.CarrierBridgeCredentials
import app.qthrone.mobile.outbound.json.*
import app.qthrone.mobile.outbound.link.*
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * MRTT 1.3: TURN of a bound VK or MAX account, the client's own (the account lab) or the server owner's (a server
 * binding over pinned HTTPS or MDTT). Links and modes follow the MRTT app (LegacyMrttLink, TurnBindings, TunnelManager) and the
 * desktop's mrtt.cpp. A link imports with no account; one with server access uses the server's account.
 */
class Mrtt:Qwdtt() {
    override val carrierKind get() = app.qthrone.mobile.bg.carrier.CarrierKind.MRTT
    // Unbound profiles use guest calls unless a service was explicitly chosen.
    private var selectedProvider: String? = null
    var provider: String
        get() = selectedProvider ?: if (hasServerBinding()) "vk" else "teams"
        set(value) { selectedProvider = value }
    var customTurnIps=""
    var diagKey=""
    internal var turnAccount:JsonObject?=null
    fun availableForSelection():Boolean = validPassword(password) && when {
        provider=="teams" -> true
        useServer && hasServerBinding() -> runCatching { serverBinding(provider) }.isSuccess
        provider=="vk" -> app.qthrone.mobile.bg.carrier.VkRelayAccount.cachedAccessTokenForAutoJs()!=null
        else -> false
    }
    /** The link's server access (sa): pin, bp, prov, dns, dk. An explicit server selection may use pinned HTTPS without MDTT. */
    var serverAccess=""
    /** A v3 link's server binding (ProfileTurnBindings JSON), as the app stores it. */
    var binding=""
    /** The server binding when the link has one; otherwise, or when switched off, the client's own account. */
    var useServer=true
    var modeChosenLocally=false

    fun retainLocalMode(old: Mrtt) {
        if (!old.modeChosenLocally || old.server != server || old.serverPort != serverPort) return
        val bound = old.useServer && old.hasServerBinding() && old.provider != "teams"
        if (bound && (!hasServerBinding() || runCatching { serverBinding(old.provider) }.isFailure)) return
        if (!bound && old.provider !in listOf("vk", "teams")) return
        provider = old.provider
        useServer = bound
        modeChosenLocally = true
    }
    var clientPort=9000
    var turnTransport="udp"
    var srtpMode="auto"
    init { type="mrtt";serverPort=46000;workers=DEFAULT_WORKERS;turnTcp=false }
    override fun displayType()="MRTT ("+(if(provider=="max") "MAX" else if(provider=="teams") "VK Teams" else "VK")+")"

    override fun parseFromJson(obj:JsonObject):Boolean {
        if(obj.string("type")!="mrtt") return false
        name=obj.string("tag").ifEmpty { obj.string("name") }
        server=obj.string("server").trim()
        serverPort=if(obj.contains("server_port")) obj.int("server_port") else 46000
        password=obj.string("password")
        // Profiles of earlier versions name the provider "transport"; Jitsi is not MRTT 1.3's.
        serverAccess=obj.string("server_access")
        if(serverAccess.isNotEmpty() && jsonObject(serverAccess)==null) return false
        binding=obj.string("binding")
        val saved=jsonObject(binding)
        val access=jsonObject(serverAccess)
        if(binding.isNotEmpty() && saved==null) return false
        provider=obj.string("provider").ifEmpty {
            obj.string("transport").takeIf { it in listOf("vk","max","teams") }
                ?: access?.string("prov")?.takeIf { it in listOf("vk","max") }
                ?: if (hasServerBinding()) "vk" else "teams"
        }
        modeChosenLocally=obj.contains("local_mode") && obj.bool("local_mode")
        useServer=when {
            obj.contains("use_server") -> obj.bool("use_server")
            saved?.contains("server_selected")==true -> saved.bool("server_selected")
            saved==null && access?.contains("server_selected")==true -> access.bool("server_selected")
            else -> true
        }
        workers=(if(obj.contains("workers")) obj.int("workers") else DEFAULT_WORKERS).coerceIn(1,MAX_WORKERS)
        clientPort=if(obj.contains("client_port")) obj.int("client_port") else 9000
        diagKey=obj.string("diag_key")
        turnTransport=obj.string("turn_transport").ifEmpty { "udp" }
            .let { if(it=="udp") "udp" else "tcp" }
        srtpMode=obj.string("srtp_mode").ifEmpty { "auto" }
        customTurnIps=obj.string("custom_turn_ips").trim()
        deviceIdProvided=obj.string("device_id").isNotEmpty()
        if(deviceIdProvided) deviceId=obj.string("device_id")
        hashes=emptyList();hashSource="manual"
        return server.isNotEmpty() && serverPort in 1..65535 && provider in listOf("vk","max","teams") &&
            password.toByteArray(Charsets.UTF_8).size<=256 && password.none { it=='|' || it.isISOControl() } &&
            srtpMode in listOf("auto","wrap","dtls") && clientPort in 1..65535 && diagKey.length<=512 &&
            serverAccess.length<=2048 && binding.length<=8192
    }

    override fun parseFromLink(link:String):Boolean {
        val fields=importLink(link) ?: return false
        if (!parseFromJson(fields)) return false
        return true
    }

    override fun exportToJson()=jsonObjectOf("type" to "mrtt","tag" to name,"server" to server,"server_port" to serverPort,"password" to password,
        "provider" to provider,"server_access" to serverAccess,"binding" to binding,"use_server" to useServer,"workers" to workers,
        "client_port" to clientPort,"diag_key" to diagKey,"turn_transport" to turnTransport,"srtp_mode" to srtpMode,
        "custom_turn_ips" to customTurnIps,"device_id" to deviceId).also {
            if (modeChosenLocally) it["local_mode"]=true
        }

    override fun exportIdentity()=exportToJson().also { for(key in listOf("tag","workers","use_server","provider","device_id","local_mode")) it.remove(key) }

    /** LegacyMrttLink.shareProfile of the app. */
    override fun exportToLink():String {
        val query=mutableListOf(if(binding.isEmpty()) "v=2" else "v=3","name="+encode(name.take(100)),"host="+encode(server),"peer=$serverPort",
            "password="+encode(password),"client=$clientPort","workers=$workers")
        if(diagKey.isNotEmpty()) query+="dk="+encode(diagKey)
        if(serverAccess.isNotEmpty()) {
            val access = jsonObject(serverAccess)
            if(binding.isEmpty() && access != null && provider != "teams") {
                if(provider == "max" || access.contains("prov")) access["prov"] = provider
                if(!useServer || access.contains("server_selected")) access["server_selected"] = useServer
                query+="sa="+encode(access.toCompact())
            } else query+="sa="+encode(serverAccess)
        }
        if(binding.isNotEmpty()) {
            val saved=requireNotNull(jsonObject(binding))
            if(saved.contains("bindings") && bindingGrants(saved).any { it.string("provider")==provider })
                saved["selected"]=provider
            saved["server_selected"]=useServer && provider!="teams"
            query+="binding="+encode(saved.toCompact())
        }
        if(provider=="teams" || (provider=="vk" && binding.isEmpty() && !hasServerBinding())) query+="provider=$provider"
        if(provider=="max" && binding.isEmpty() && serverAccess.isEmpty()) query+="transport=max"
        return SCHEME+encrypt("connect?"+query.joinToString("&"))
    }

    fun hasServerBinding():Boolean {
        if(binding.isNotEmpty()) return true
        val access=jsonObject(serverAccess) ?: return false
        // An explicit server assignment must not silently request personal VK credentials
        // when an administrator omitted MDTT. serverBinding explains the missing setup.
        return hasBindingFields(access)
    }

    /** TurnBindings.forProfile of the app: the link's binding for [wanted], else one derived from the config password. */
    fun serverBinding(wanted:String):JsonObject {
        val peer=Hosts.displayAddress(server,serverPort)
        val grant:JsonObject
        if(binding.isNotEmpty()) {
            grant=bindingGrants(jsonObject(binding) ?: JsonObject()).lastOrNull { it.string("provider")==wanted }
                ?: error("В этом профиле нет серверного доступа ${wanted.uppercase()}.")
        } else {
            val access=jsonObject(serverAccess) ?: JsonObject()
            check(access.string("pin").startsWith("sha256/")) { "В ссылке нет отпечатка сертификата сервера. Попросите у владельца сервера новую ссылку на конфиг." }
            val apiPort=(if(access.contains("bp")) access.int("bp") else BINDING_PORT).takeIf { it in 1..65535 } ?: BINDING_PORT
            grant=jsonObjectOf("provider" to wanted,"peer" to peer,"url" to "https://${Hosts.displayAddress(server,apiPort)}/api/turn-binding",
                "grant" to bindingGrant(wanted,password),"workers" to MAX_WORKERS,"pin" to access.string("pin"),"dns" to access.string("dns"),"dk" to access.string("dk"))
        }
        check(grant.string("peer")==peer) { "У привязки другой адрес или порт подключения." }
        check(grant.string("dns").isEmpty()==grant.string("dk").isEmpty()) {
            "Неполные параметры MDTT. Обновите ссылку профиля."
        }
        check(grant.string("pin").isNotEmpty()) { "В ссылке нет отпечатка сертификата сервера." }
        check(validGrant(grant,peer)) { "Проверьте параметры серверной привязки и отпечаток сертификата." }
        return grant
    }

    override fun privateConfig(port:Int,udpPort:Int,credentials:CarrierBridgeCredentials):JsonObject {
        require(server.isNotBlank() && serverPort in 1..65535)
        require(validPassword(password)) { "MRTT: пароль без пробелов и «|», не длиннее 128 байт" }
        val config=jsonObjectOf("peer" to Hosts.displayAddress(server,serverPort),"password" to password,"device_id" to deviceId,
            "turn_transport" to turnTransport,"native_srtp" to srtpMode,"custom_turn_ips" to customTurnIps,"diag_key" to diagKey,
            "network_dns" to JsonArray.of(*DnsTunnel.systemResolvers().toTypedArray()),
            "listen" to Hosts.displayAddress("127.0.0.1",udpPort),"socks" to Hosts.displayAddress("127.0.0.1",port),
            "socks_user" to credentials.username,"socks_pass" to credentials.password)
        var limit=MAX_WORKERS
        if(provider=="teams") config["teams"]=true
        else if(useServer && hasServerBinding()) {
            val grant=runCatching { serverBinding(provider) }.getOrElse { throw IllegalArgumentException("MRTT: "+it.message) }
            limit=if(grant.contains("workers")) grant.int("workers") else MAX_WORKERS
            config["binding"]=jsonObjectOf("provider" to grant.string("provider"),"url" to grant.string("url"),"grant" to grant.string("grant"),
                "pin" to grant.string("pin"),"dns" to grant.string("dns"),"dk" to grant.string("dk"))
        } else config["turn_account"]=turnAccount ?: throw IllegalArgumentException(
            if(provider=="max") "MRTT MAX требует ссылку с серверной привязкой" else "MRTT: войдите в VK в настройках")
        config["workers"]=workers.coerceIn(1,limit.coerceIn(1,MAX_WORKERS))
        return config
    }

    companion object {
        const val MAX_WORKERS=100
        const val DEFAULT_WORKERS=9
        const val BINDING_PORT=56002
        const val SCHEME="mrtt://"
        const val SUBSCRIPTION_SCHEME="mrttsub://"
        private val key by lazy { SecretKeySpec(MessageDigest.getInstance("SHA-256").digest("mrtt-chiper-key".toByteArray()),"AES") }
        private val DNS_DOMAIN=Regex("^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$")
        private val GRANT=Regex("^[A-Za-z0-9_-]{43}$")
        private val DNS_KEY=Regex("^[A-Za-z0-9+/=_-]{16,128}$")
        private val KEYS=listOf("v","name","host","peer","password","client","workers","dk","sa","binding","hashes","token","max","jitsi","seats","transport")

        fun validPassword(value:String)=value.isNotEmpty() && value.toByteArray(Charsets.UTF_8).size<=128 && value.none { it=='|' || it.isWhitespace() || it.isISOControl() }
        fun generatePassword():String {
            val alphabet="0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
            val random=java.security.SecureRandom()
            return (1..16).map { alphabet[random.nextInt(alphabet.length)] }.joinToString("")
        }
        /** bindingKey of the app and bindingSecret of the server: SHA-256 of the provider and the config password. */
        fun bindingGrant(provider:String,password:String):String = Base64Strict.encode(MessageDigest.getInstance("SHA-256")
            .digest(("mrtt-turn-binding\u0000$provider\u0000$password").toByteArray(Charsets.UTF_8)),urlSafe=true,padding=false)

        private fun hasBindingFields(access: JsonObject): Boolean =
            access.bool("server_selected") || access.string("dk").isNotEmpty() || access.string("dns").isNotEmpty()

        private fun jsonObject(text:String):JsonObject? = if(text.isEmpty() || text.length>8192) null else JsonInput.parseObjectOrNull(text)
        /** The grants of a v3 binding: {selected, bindings:[...]} or one grant. */
        private fun bindingGrants(binding:JsonObject):List<JsonObject> =
            if(binding.contains("bindings")) binding.array("bindings").filterIsInstance<JsonObject>() else listOf(binding)
        /** TurnBindingConfig.parse of the app. */
        internal fun validGrant(b:JsonObject,peer:String):Boolean {
            val url=runCatching { URI(b.string("url")) }.getOrNull() ?: return false
            val pin=b.string("pin");val dns=b.string("dns")
            val workers=if(b.contains("workers")) b.int("workers") else 20
            return b.string("provider") in listOf("vk","max") && b.string("peer")==peer && url.scheme=="https" && !url.host.isNullOrEmpty() &&
                url.rawUserInfo==null && url.path=="/api/turn-binding" && url.rawQuery==null && url.rawFragment==null &&
                GRANT.matches(b.string("grant")) &&
                (pin.isEmpty() || (pin.startsWith("sha256/") && Base64Strict.decode(pin.substring(7))?.let {
                    it.size==32 && Base64Strict.encode(it,urlSafe=false,padding=true)==pin.substring(7)
                }==true)) &&
                (dns.isEmpty() || (dns.length<=120 && DNS_DOMAIN.matches(dns) && DNS_KEY.matches(b.string("dk")))) &&
                workers in 1..MAX_WORKERS
        }

        /** Nonce (HMAC of the text) || AES-256-GCM ciphertext || tag, in url-safe base64 without padding. */
        fun encrypt(plain:String):String {
            val bytes=plain.toByteArray(Charsets.UTF_8)
            val nonce=Mac.getInstance("HmacSHA256").apply { init(key) }.doFinal(bytes).copyOf(12)
            val cipher=Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE,key,GCMParameterSpec(128,nonce)) }
            return Base64Strict.encode(nonce+cipher.doFinal(bytes),urlSafe=true,padding=false)
        }
        fun decrypt(payload:String):String? {
            val clean=payload.replace("\n","").replace("\r","").replace(" ","").trim()
            val bytes=Base64Strict.decode(clean.trimEnd('='),true) ?: Base64Strict.decode(clean) ?: return null
            if(bytes.size<28) return null
            return runCatching {
                val cipher=Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,bytes,0,12)) }
                String(cipher.doFinal(bytes,12,bytes.size-12),Charsets.UTF_8)
            }.getOrNull()
        }
        private fun encode(value:String)=URLEncoder.encode(value,"UTF-8")
        /** URLDecoder of the app: "+" is a space, as URLEncoder writes it. */
        private fun decode(value:String)=runCatching { URLDecoder.decode(value,"UTF-8") }.getOrNull()
        /** parseRawQuery of the original: a repeated key is refused, concatenated parameters of older panels are still read. */
        internal fun query(raw:String):Map<String,String>? {
            val text=raw.replace("&amp;","&")
            val result=linkedMapOf<String,String>()
            for(part in text.split(Regex("[&;]"))) {
                val at=part.indexOf('=');if(at<=0) continue
                val name=decode(part.substring(0,at)) ?: continue
                if(name in result) return null
                result[name]=part.substring(at+1)
            }
            if(listOf("v","host","peer").all { it in result }) return result
            val found=linkedMapOf<String,String>()
            val matches=Regex("(${KEYS.joinToString("|")})=",RegexOption.IGNORE_CASE).findAll(text).toList()
            for((index,match) in matches.withIndex()) {
                val name=match.groupValues[1].lowercase()
                if(name in found) return null
                val end=matches.getOrNull(index+1)?.range?.first ?: text.length
                found[name]=text.substring(match.range.last+1,end)
            }
            return found.takeIf { f -> listOf("v","host","peer").all { it in f } }
        }

        fun withPeerPort(link:String,port:Int):String {
            if(port !in 1..65535 || !link.startsWith(SCHEME,ignoreCase=true)) return link
            val payload=decrypt(link.substring(SCHEME.length)) ?: return link
            if(!payload.startsWith("connect?",ignoreCase=true)) return link
            val match=Regex("(?:^|&)peer=([0-9]+)(?=&|$)").findAll(payload.substring(8)).singleOrNull() ?: return link
            val value=match.groups[1] ?: return link
            if(value.value.toIntOrNull()==port) return link
            return SCHEME+encrypt(payload.replaceRange(value.range.first+8,value.range.last+9,port.toString()))
        }

        /**
         * LegacyMrttLink.importProfile of the app, as the profile JSON; null for anything else. Older links' hashes,
         * tokens and rooms are not MRTT 1.3's and are left out: such a profile runs on the client's own account.
         */
        fun importLink(raw:String):JsonObject? {
            val text=raw.trim()
            if(!text.startsWith(SCHEME,ignoreCase=true) || text.length>(1 shl 16)) return null
            val plain=decrypt(text.substring(SCHEME.length)) ?: return null
            if(plain.contains("://") || (!plain.contains("host=") && !plain.contains("connect?"))) return null
            val values=query(if(plain.startsWith("connect?",ignoreCase=true)) plain.substring(8) else plain) ?: return null
            fun value(name:String)=values[name]?.let(::decode).orEmpty()
            val version=value("v")
            if(version!="2" && version!="3") return null
            val host=value("host").removeSurrounding("[","]")
            val port=value("peer").toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            if(host.isEmpty() || host in listOf("0.0.0.0","127.0.0.1","::1") || host.equals("localhost",true) || host.any { it.isWhitespace() || it in "/@?#" }) return null
            val secret=value("password")
            if(secret.toByteArray(Charsets.UTF_8).size>256 || secret.any { it=='|' || it.isISOControl() }) return null
            val name=value("name").trim().take(100)
            val obj=jsonObjectOf("type" to "mrtt","tag" to name.ifEmpty { "MRTT $host" },"server" to host,"server_port" to port,"password" to secret)
            val access=value("sa")
            if(access.length>2048 || ("sa" in values && access.isEmpty())) return null
            val accessJson=jsonObject(access)
            if(access.isNotEmpty() && accessJson==null) return null
            if(accessJson!=null) obj["server_access"]=access
            if(version=="3") {
                val bindingText=value("binding")
                val parsed=jsonObject(bindingText) ?: return null
                val selected=if(parsed.contains("bindings")) parsed.string("selected") else parsed.string("provider")
                val active=bindingGrants(parsed).lastOrNull { it.string("provider")==selected }?.let { validGrant(it,Hosts.displayAddress(host,port)) } ?: false
                if(secret.isBlank() || !active) return null
                obj["binding"]=bindingText
                if(parsed.contains("server_selected")) obj["use_server"]=parsed.bool("server_selected")
                obj["provider"]=selected
            } else {
                if (accessJson?.contains("server_selected") == true) obj["use_server"] = accessJson.bool("server_selected")
                val prov=accessJson?.string("prov").orEmpty()
                obj["provider"]=when {
                    prov=="vk" || prov=="max" -> prov
                    "max" in values || value("transport")=="max" || value("provider")=="max" -> "max"
                    value("provider")=="vk" || value("transport")=="vk" -> "vk"
                    accessJson != null && hasBindingFields(accessJson) -> "vk"
                    else -> "teams"
                }
            }
            if(value("provider")=="teams") {
                obj["provider"]="teams"
                obj["use_server"]=false
            }
            if("workers" in values) obj["workers"]=(value("workers").toIntOrNull() ?: DEFAULT_WORKERS).coerceIn(1,MAX_WORKERS)
            value("client").toIntOrNull()?.takeIf { it in 1..65535 }?.let { obj["client_port"]=it }
            obj["diag_key"]=value("dk").take(512)
            return obj
        }
        fun isLink(raw:String)=importLink(raw)!=null

        /** A subscription: one link with several configs. Only valid mrtt links enter: this is a trust boundary. */
        fun decodeSubscription(raw:String):List<Pair<String,String>>? {
            val text=raw.trim()
            if(!text.startsWith(SUBSCRIPTION_SCHEME,ignoreCase=true)) return null
            val json=decrypt(text.substring(SUBSCRIPTION_SCHEME.length))?.let(JsonInput::parseObjectOrNull) ?: return null
            if(json.int("v")!=1) return null
            val links=json.array("links").filterIsInstance<JsonObject>().mapIndexedNotNull { index,item ->
                val link=item.string("link").trim()
                if(!isLink(link)) null else item.string("name").ifBlank { "Ссылка ${index+1}" } to link
            }
            return links.ifEmpty { null }
        }
        fun encodeSubscription(name:String,links:List<Pair<String,String>>):String {
            val items=JsonArray.of(*links.map { (title,link) -> jsonObjectOf("name" to title,"link" to link) }.toTypedArray())
            return SUBSCRIPTION_SCHEME+encrypt(jsonObjectOf("v" to 1,"name" to name,"links" to items).toCompact())
        }
    }
}
