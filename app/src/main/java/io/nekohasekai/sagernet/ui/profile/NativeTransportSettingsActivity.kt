package app.qthrone.mobile.ui.profile

import app.qthrone.mobile.outbound.types.VkCallHash
import android.os.Bundle
import android.text.InputType
import android.widget.Toast
import androidx.preference.*
import app.qthrone.mobile.database.DataStore
import app.qthrone.mobile.outbound.Outbound
import app.qthrone.mobile.outbound.OutboundFactory
import app.qthrone.mobile.outbound.json.*
import app.qthrone.mobile.bg.carrier.NativeCarrier
import app.qthrone.mobile.bg.carrier.CarrierBridgeCredentials
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.matsuri.nb4a.ui.SimpleMenuPreference
import app.qthrone.mobile.ui.AnchoredTextPreference
import app.qthrone.mobile.ui.HashTextPreference
import app.qthrone.mobile.bg.carrier.CarrierHashCheck
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import app.qthrone.mobile.R

/** Typed controls edit the exported document, preserving unrecognized members. */
class NativeTransportSettingsActivity : ProfileSettingsActivity<Outbound>() {
    override fun createEntity(): Outbound = OutboundFactory.newByType(intent.getStringExtra("qmobileProfileType") ?: proxyEntity?.type ?: "qwdtt")
    private fun cache(path: String) = "native.$path"
    private var document = JsonObject()
    private val fields = linkedMapOf<String, Any>()
    private var hashCheck: CarrierHashCheck? = null
    private var hashCheckJob: Job? = null
    private var captchaController: app.qthrone.mobile.ui.MobileCaptchaController? = null
    private var resetHashResults: (() -> Unit)? = null

    private fun stopHashCheck() {
        val session=hashCheck
        hashCheck=null
        session?.close()
        hashCheckJob?.cancel();hashCheckJob=null
    }

    private fun autoJsAvailable(): Boolean {
        if (!::editingOutbound.isInitialized || editingOutbound.type != "wdttplus") return false
        // This is queried while constructing and refreshing Preferences. A stale group row or a
        // temporarily unavailable encrypted VK session must disable Auto JS, not abort the whole
        // PreferenceFragment (which otherwise leaves a half-built editor on screen).
        return runCatching {
            val account=app.qthrone.mobile.bg.carrier.VkRelayAccount.uiInfo()
            app.qthrone.mobile.bg.carrier.VkAutoJsPolicy.available(
                app.qthrone.mobile.database.GroupRepo.get(DataStore.editingGroup),account.linked,account.needsRelink)
        }.onFailure { app.qthrone.mobile.ktx.Logs.e("Unable to check WDTT Plus Auto JS eligibility",it) }
            .getOrDefault(false)
    }

    override fun onStop() {
        stopHashCheck()
        resetHashResults?.invoke()
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        captchaController=app.qthrone.mobile.ui.MobileCaptchaController(this)
    }

    override fun onDestroy() {
        stopHashCheck()
        resetHashResults=null
        captchaController?.close()
        super.onDestroy()
    }

    override fun Outbound.init() {
        if(this is app.qthrone.mobile.outbound.types.Qwdtt && type in listOf("qwdtt","wdttplus") && DataStore.editingId == 0L && !hashSourceChosen) {
            val requested=DataStore.configurationStore.getString(app.qthrone.mobile.bg.carrier.VkRelayAccount.DEFAULT_SOURCE,"manual") ?: "manual"
            hashSource=if(type=="wdttplus" && requested=="auto" && !autoJsAvailable()) "manual" else requested
        }
        document = exportToJson().copy()
        fields.clear()
        if(type == "olcrtc") {
            for((key,value) in mapOf("provider" to "jitsi","transport" to "datachannel","room" to "","key" to "","token" to "","channel" to "","dns" to "8.8.8.8:53"))
                if(!document.contains(key)) document[key]=value
            val options=document.obj("options")
            for((key,value) in optionDefaults)
                if(!options.contains(key)) options[key]=value
            document["options"]=options
        }
        // A new profile is a Session; an imported one keeps exactly what its link says.
        if(type == "openflux" && document.array("transports").isEmpty()) {
            for((key,value) in mapOf("secret" to "","negotiate" to true))
                if(!document.contains(key)) document[key]=value
        }
        if(type == "openflux" && !document.contains("context")) document["context"]=""
        if(type in dnsTypes) {
            val defaults=linkedMapOf<String,Any>("domain" to "","resolvers" to JsonArray())
            when(type) {
                "dnstt" -> defaults["pubkey"]=""
                "vaydns" -> defaults.putAll(mapOf("pubkey" to "","record_type" to "txt","dnstt_compat" to false,"clientid_size" to 2,"idle_timeout" to "","keepalive" to ""))
                "slipstream" -> defaults.putAll(mapOf("cert" to "","authoritative" to false,"congestion_control" to "bbr","keep_alive_interval" to 400))
                "masterdns" -> defaults.putAll(mapOf("mkey" to "","encryption" to 1))
            }
            for((key,value) in defaults) if(!document.contains(key)) document[key]=value
            if(type!="masterdns") {
                val backend=document.obj("backend")
                for(key in listOf("user","password","pk","method")) if(!backend.contains(key)) backend[key]=""
                document["backend"]=backend
            }
        }
        if(type == "s3bypass") {
            val storage=document.obj("storage")
            for(key in listOf("endpoint","region","bucket","prefix","accessKey","secretKey")) if(!storage.contains(key)) storage[key]=""
            if(!storage.contains("sessionsDir")) storage["sessionsDir"]="sessions"
            document["storage"]=storage
            // The original app's tuning; both sides keep their own.
            val tuning=document.obj("tuning")
            for((key,value) in mapOf("pollIntervalMs" to 100,"writeIntervalMs" to 20,"idleTimeoutSec" to 300,"maxFileSizeBytes" to 2097152))
                if(!tuning.contains(key)) tuning[key]=value
            document["tuning"]=tuning
        }
        fun write(obj: JsonObject, prefix: String = "") {
            for ((key, value) in obj) {
                if (key == "type") continue
                val path = if (prefix.isEmpty()) key else "$prefix.$key"
                if (value is JsonObject) write(value, path)
                else {
                    fields[path] = value
                    DataStore.profileCacheStore.putString(cache(path), when(value) {
                        is JsonArray -> if(key in listOf("hashes","resolvers")) value.strings().joinToString("\n") else value.toCompact()
                        else -> value.toString()
                    })
                }
            }
        }
        write(document)
        val order = when(type) {
            "qwdtt" -> listOf("name","server","server_port","mode","password","hash_source") + (1..4).map { "hash_$it" } + listOf("raw_port","workers","turn_tcp","vk_anon_path","captcha_mode","obfs","go_dns","device_id")
            "mrtt" -> listOf("name","server","server_port","password","provider","use_server","workers","turn_transport","srtp_mode","device_id")
            "wdttplus" -> listOf("name","server","server_port","wg_port","local_port","password","hash_source","vk_auth_mode") + (1..4).map { "hash_$it" } + listOf("workers","captcha_mode","device_id")
            "openflux" -> listOf("name","secret") + openFluxKinds.map { "transport_$it" } + listOf("context")
            "dnstt" -> listOf("name","domain","pubkey","resolvers") + backendFields
            "vaydns" -> listOf("name","domain","pubkey","resolvers","record_type","dnstt_compat","clientid_size","idle_timeout","keepalive") + backendFields
            "slipstream" -> listOf("name","domain","cert","resolvers","authoritative","congestion_control","keep_alive_interval") + backendFields
            "masterdns" -> listOf("name","domain","mkey","encryption","resolvers")
            "s3bypass" -> listOf("name") + listOf("endpoint","region","bucket","prefix","sessionsDir","accessKey","secretKey").map { "storage.$it" } +
                listOf("pollIntervalMs","writeIntervalMs","idleTimeoutSec","maxFileSizeBytes").map { "tuning.$it" }
            else -> listOf("name","provider","transport","room","key","token","channel","dns","device_id") + optionDefaults.keys.map { "options.$it" }
        }
        if(type in listOf("qwdtt","wdttplus")) {
            val hashes=document.array("hashes").strings()
            for(i in 1..4) {
                fields["hash_$i"]=hashes.getOrElse(i-1) { "" }
                DataStore.profileCacheStore.putString(cache("hash_$i"),hashes.getOrElse(i-1) { "" })
            }
        }
        if(type=="openflux") for(kind in openFluxKinds) {
            val existing=document.array("transports").filterIsInstance<JsonObject>().firstOrNull { it.string("type")==kind }
            // Rarer carriers get a field only when the profile already uses them.
            if(existing==null && kind !in listOf("yandex","mailru","cupsonline")) continue
            val value=existing?.string(if(kind=="direct") "dial" else "url").orEmpty()
            fields["transport_$kind"]=value
            DataStore.profileCacheStore.putString(cache("transport_$kind"),value)
        }
        // write() skips every "type" member; the backend's is a field of its own.
        if(type in dnsTypes && type!="masterdns") {
            val kind=document.obj("backend").string("type").ifEmpty { "socks" }
            fields["backend_type"]=kind
            DataStore.profileCacheStore.putString(cache("backend_type"),kind)
        }
        if(!fields.containsKey("name")) {
            fields["name"]=name
            DataStore.profileCacheStore.putString(cache("name"),name)
        }
        val ordered=order.mapNotNull { path -> fields[path]?.let { path to it } }
        fields.clear()
        fields.putAll(ordered)

    }

    override fun Outbound.serialize() {
        val result = document.copy()
        if(type=="wdttplus" && DataStore.profileCacheStore.getString(cache("vk_auth_mode"))=="auto_js") {
            check(autoJsAvailable()) { "Auto JS доступен только для действующей подписки после привязки VK-аккаунта" }
        }
        for ((path, original) in fields) {
            if(path.startsWith("transport_") || path=="backend_type" || (path.startsWith("hash_") && path != "hash_source")) continue
            val parts = path.split('.')
            var obj = result
            for (part in parts.dropLast(1)) obj = obj.obj(part)
            val key = parts.last()
            val text = DataStore.profileCacheStore.getString(cache(path)) ?: ""
            if(path.startsWith("options.") && text.isBlank()) { obj.remove(key); continue }
            obj[key] = when(original) {
                is Boolean -> text.toBooleanStrict()
                is Number -> text.toLong()
                is JsonArray -> if(key in listOf("hashes","resolvers")) JsonArray.of(*text.split(Regex("[,\\s]+" )).filter { it.isNotBlank() }.toTypedArray())
                    else JsonInput.parseValue(text) as? JsonArray ?: error("$key: JSON array required")
                else -> text
            }
        }
        if(type in listOf("qwdtt","wdttplus")) {
            result["hashes"]=JsonArray.of(*fields.keys.filter { it.startsWith("hash_") && it != "hash_source" }.map { DataStore.profileCacheStore.getString(cache(it))?.trim().orEmpty() }.filter { it.isNotEmpty() }.toTypedArray())
        }
        if(type=="olcrtc") {
            val transport=DataStore.profileCacheStore.getString(cache("transport")).orEmpty()
            val options=result.obj("options")
            for(key in optionDefaults.keys) if(!optionVisible(key,transport)) options.remove(key)
        }
        if(type=="openflux") {
            val transports=JsonArray()
            fun edited(kind:String)=DataStore.profileCacheStore.getString(cache("transport_$kind"))?.trim().orEmpty()
            val handled=mutableSetOf<String>()
            // The first carrier of a type is the one its field edits; any further ones pass through untouched.
            for(item in document.array("transports").filterIsInstance<JsonObject>()) {
                val kind=item.string("type")
                if(fields.containsKey("transport_$kind") && handled.add(kind)) {
                    val value=edited(kind)
                    if(value.isNotEmpty()) transports.add(item.copy().also { it[if(kind=="direct") "dial" else "url"]=value })
                } else transports.add(item.copy())
            }
            for(kind in openFluxKinds) {
                if(!fields.containsKey("transport_$kind") || kind in handled || edited(kind).isEmpty()) continue
                transports.add(jsonObjectOf("type" to kind,(if(kind=="direct") "dial" else "url") to edited(kind)))
            }
            result["transports"]=transports
            if(result.string("context").isBlank()) result.remove("context")
            if(result.string("secret").isEmpty()) result.remove("secret")
            // Several carriers only work as a Session.
            if(transports.size>1) result["negotiate"]=true
        }
        if(fields.containsKey("backend_type")) {
            val backend=result.obj("backend")
            backend["type"]=DataStore.profileCacheStore.getString(cache("backend_type")) ?: "socks"
            // Keep only what the chosen service uses, so a link shares no stale password or key.
            val used=when(backend.string("type")) { "ssh" -> listOf("user","password","pk"); "shadowsocks" -> listOf("password","method"); else -> listOf("user","password") }
            for(key in listOf("user","password","pk","method")) if(key !in used || backend.string(key).isEmpty()) backend.remove(key)
            result["backend"]=backend
        }
        if(type in dnsTypes) for(key in listOf("cert","idle_timeout","keepalive")) if(result.string(key).isBlank()) result.remove(key)
        if(type=="mrtt") result["tag"]=result.string("name")
        val candidate = OutboundFactory.newByType(type)
        require(candidate.parseFromJson(result)) { "Проверьте параметры профиля" }
        if (this is app.qthrone.mobile.outbound.types.Mrtt && candidate is app.qthrone.mobile.outbound.types.Mrtt &&
            (provider != candidate.provider || useServer != candidate.useServer)) {
            result["local_mode"] = true
        }
        if(candidate is app.qthrone.mobile.outbound.types.Mrtt && candidate.provider=="vk" &&
            !(candidate.useServer && candidate.hasServerBinding())) {
            candidate.turnAccount=app.qthrone.mobile.outbound.json.jsonObjectOf("provider" to "vk","token" to "validation")
        }
        (candidate as NativeCarrier).privateConfig(1080,1081,CarrierBridgeCredentials("validation","validation"))
        require(parseFromJson(result))
    }

    override suspend fun saveAndExit() {
        try { super.saveAndExit() }
        catch (e: IllegalArgumentException) {
            withContext(Dispatchers.Main) { Toast.makeText(this@NativeTransportSettingsActivity, e.message ?: "Проверьте параметры профиля", Toast.LENGTH_LONG).show() }
        }
    }

    override fun PreferenceFragmentCompat.createPreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceScreen = preferenceManager.createPreferenceScreen(requireContext())
        val labels = mapOf("tag" to "Название", "name" to "Название", "server" to "Адрес сервера",
            "server_port" to "Порт сервера", "password" to "Пароль", "hashes" to "Хэши VK",
            "hash_source" to "Источник хешей", "vk_auth_mode" to "Авторизация VK", "workers" to "Воркеры", "turn_tcp" to "Транспорт TURN", "mode" to "Режим",
            "raw_port" to "Порт RAW", "wg_port" to "Порт WG", "local_port" to "Локальный порт", "obfs" to "Маскировка", "go_dns" to "DNS VK",
            "device_id" to "Идентификатор устройства", "vk_anon_path" to "Авторизация VK", "captcha_mode" to "Режим капчи",
            "secret" to "Секрет", "context" to "Контекст", "codec" to "Кодек",
            "negotiate" to "Согласование транспорта", "transports" to "Транспорты (JSON)",
            "use_server" to "Серверная привязка (HTTPS или MDTT)", "turn_transport" to "Транспорт TURN", "srtp_mode" to "Режим SRTP", "provider" to "Сервис", "transport" to "Транспорт", "room" to "Комната / ссылка",
            "key" to "Ключ (64 HEX)", "token" to "Токен сервиса", "channel" to "Канал комнаты", "dns" to "DNS",
            "vp8-fps" to "VP8: кадров/с", "vp8-batch" to "VP8: кадров в пакете", "fps" to "SEI: кадров/с", "batch" to "SEI: кадров в пакете",
            "frag" to "SEI: размер фрагмента", "ack-ms" to "SEI: ожидание ACK, мс", "video-w" to "Видео: ширина", "video-h" to "Видео: высота",
            "video-fps" to "Видео: кадров/с", "video-qr-size" to "QR: размер фрагмента (0 — авто)", "video-tile-module" to "Tile: размер модуля",
            "video-tile-rs" to "Tile: восстановление, %", "video-codec" to "Кодек видео", "video-qr-recovery" to "Восстановление QR",
            "domain" to "Домен туннеля", "pubkey" to "Публичный ключ сервера", "resolvers" to "DNS-резолверы",
            "record_type" to "Тип DNS-записи", "dnstt_compat" to "Совместимость с DNSTT", "clientid_size" to "Размер ClientID, байт",
            "idle_timeout" to "Тайм-аут простоя", "keepalive" to "Интервал keepalive", "cert" to "Сертификат сервера (PEM)",
            "authoritative" to "Резолвер — авторитетный сервер", "congestion_control" to "Управление перегрузкой",
            "keep_alive_interval" to "Keepalive QUIC, мс", "mkey" to "Ключ шифрования", "encryption" to "Шифрование",
            "backend_type" to "Сервис на сервере", "user" to "Логин", "pk" to "Приватный ключ SSH", "method" to "Метод шифрования",
            "endpoint" to "Адрес хранилища (endpoint)", "region" to "Регион", "bucket" to "Корзина (bucket)", "prefix" to "Префикс",
            "sessionsDir" to "Каталог сессий", "accessKey" to "Access Key", "secretKey" to "Secret Key",
            "pollIntervalMs" to "Опрос хранилища, мс", "writeIntervalMs" to "Запись в хранилище, мс",
            "idleTimeoutSec" to "Тайм-аут простоя, с", "maxFileSizeBytes" to "Наибольший объект, байт")
        val mrtt = editingOutbound as? app.qthrone.mobile.outbound.types.Mrtt
        val choices = mapOf("turn_transport" to listOf("udp","tcp"),"srtp_mode" to listOf("auto","wrap","dtls"),
            "workers" to (if(mrtt!=null) (1..100).map { it.toString() } else listOf("9")),"hash_source" to listOf("manual","auto"),"vk_auth_mode" to listOf("anonymous","auto_js","teams"),"mode" to listOf("raw","wg"), "obfs" to listOf("audio","video"),
            "vk_anon_path" to listOf("vkcalls","legacy"), "captcha_mode" to listOf("auto","wv","rjs"),
            "provider" to (if(mrtt!=null) listOf("vk","teams","max") else listOf("jitsi","telemost","wbstream")),
            "transport" to listOf("datachannel","vp8channel","seichannel","videochannel"),
            "turn_tcp" to listOf("false","true"), "video-codec" to listOf("qrcode","tile"),
            "video-qr-recovery" to listOf("low","medium","high","highest"),
            "backend_type" to listOf("socks","ssh","shadowsocks"), "record_type" to app.qthrone.mobile.outbound.types.DnsTunnel.RECORD_TYPES,
            "congestion_control" to listOf("bbr","dcubic"), "encryption" to listOf("0","1","2","3","4","5"),
            "method" to listOf("chacha20-ietf-poly1305","aes-256-gcm","aes-128-gcm"))
        val captions=mapOf("backend_type" to listOf("SOCKS5","SSH","Shadowsocks"),"record_type" to app.qthrone.mobile.outbound.types.DnsTunnel.RECORD_TYPES.map { it.uppercase() },
            "congestion_control" to listOf("BBR","DCUBIC"),"encryption" to listOf("Нет","XOR","ChaCha20","AES-128-GCM","AES-192-GCM","AES-256-GCM"),"hash_source" to listOf("Вручную","Авто"),"mode" to listOf("RAW","WG"),"turn_tcp" to listOf("UDP","TCP"),
            "vk_auth_mode" to listOf("По хешам","Auto JS (аккаунт VK)","VK Teams без аккаунта"),"vk_anon_path" to listOf("Звонок VK","Капча"),"captcha_mode" to listOf("Автоматически, с переходом в браузер","Окно браузера","Автоматически"),
            "provider" to (if(mrtt!=null) listOf("VK","VK Teams без аккаунта","MAX через сервер") else listOf("Jitsi","Телемост","WBStream")),"obfs" to listOf("Аудио","Видео"))
        val editors=linkedMapOf<String,Preference>()
        val checkButton=Preference(requireContext()).apply {
            title="Проверить хеши";isPersistent=false;setIcon(R.drawable.ic_mobile_hash)
        }
        fun refreshEditors() {
            val mode = DataStore.profileCacheStore.getString(cache("vk_auth_mode"))
            if(mrtt!=null) {
                val service=DataStore.profileCacheStore.getString(cache("provider"))
                editors["use_server"]?.apply {
                    isVisible=service!="teams" && mrtt.hasServerBinding()
                    isEnabled=service!="max"
                }
            }
            val guest = editingOutbound.type == "wdttplus" && mode == "teams"
            editors["hash_source"]?.isVisible = !guest
            editors["captcha_mode"]?.isVisible = !guest
            val automatic = guest || DataStore.profileCacheStore.getString(cache("hash_source")) == "auto"
            editors.filterKeys { it.startsWith("hash_") && it != "hash_source" }.values.forEach { it.isVisible = !automatic }
            checkButton.isVisible=!automatic
            checkButton.isEnabled=hashCheck!=null || fields.keys.any { it.startsWith("hash_") && it!="hash_source" && !DataStore.profileCacheStore.getString(cache(it)).isNullOrBlank() }
            editors["raw_port"]?.isEnabled=DataStore.profileCacheStore.getString(cache("mode"))!="wg"
            editors["vk_auth_mode"]?.apply {
                isEnabled=true
                summaryProvider = null
                summary=when(mode) {
                    "teams" -> "VK Teams без аккаунта и хешей"
                    "auto_js" -> if(autoJsAvailable()) "Auto JS через привязанный аккаунт VK" else "Для Auto JS привяжите VK или выберите VK Teams"
                    else -> "По хешам звонков VK"
                }
            }
            if(editingOutbound.type in listOf("qwdtt","wdttplus")) {
                val count=editors.keys.filter { it.startsWith("hash_") && it != "hash_source" }.map { DataStore.profileCacheStore.getString(cache(it))?.trim().orEmpty() }.filter { it.isNotEmpty() }.distinct().size.coerceAtLeast(1)
                val max=if(automatic || editingOutbound.type=="wdttplus") 108 else (count*27).coerceAtMost(108)
                (editors["workers"] as? ListPreference)?.apply {
                    entries=(9..max step 9).map(Int::toString).toTypedArray();entryValues=entries
                    val selected=(DataStore.profileCacheStore.getString(cache("workers"))?.toIntOrNull() ?: 9).coerceIn(9,max)/9*9
                    value=selected.toString()
                }
            }
            val backend=DataStore.profileCacheStore.getString(cache("backend_type")) ?: "socks"
            val backendUses=when(backend) { "ssh" -> listOf("user","password","pk"); "shadowsocks" -> listOf("password","method"); else -> listOf("user","password") }
            for(key in listOf("user","password","pk","method")) editors["backend.$key"]?.isVisible=key in backendUses
            val transport=DataStore.profileCacheStore.getString(cache("transport")).orEmpty()
            for((path,preference) in editors) if(path.startsWith("options.")) {
                val key=path.substringAfter('.')
                if(key in listOf("video-codec","video-qr-recovery")) { preference.isVisible=true;preference.isEnabled=transport=="videochannel" }
                else preference.isVisible=optionVisible(key,transport)
            }
        }
        for ((path, value) in fields) {
            val key = path.substringAfterLast('.')
            val preference: Preference = when {
                value is Boolean && key!="turn_tcp" -> SwitchPreference(requireContext()).apply {
                    isPersistent = false
                    isChecked = DataStore.profileCacheStore.getString(cache(path)).toBoolean()
                    setOnPreferenceChangeListener { _, next -> DataStore.profileCacheStore.putString(cache(path), next.toString()); true }
                }
                choices.containsKey(key) || key=="workers" -> SimpleMenuPreference(requireContext()).apply {
                    if(key=="provider" && mrtt!=null) optionEnabled = { index -> index!=2 || runCatching { mrtt.serverBinding("max") }.isSuccess }
                    if(key == "hash_source") optionEnabled = { index -> index != 1 || (editingOutbound.type in listOf("qwdtt","wdttplus") && app.qthrone.mobile.bg.carrier.VkRelayAccount.linked() && !app.qthrone.mobile.bg.carrier.VkRelayAccount.needsRelink() && (editingOutbound.type != "wdttplus" || autoJsAvailable())) }
                    if(key == "vk_auth_mode") optionEnabled = { index -> index != 1 || autoJsAvailable() }
                    entryValues = (choices[key] ?: listOf("9")).toTypedArray()
                    entries = (captions[key] ?: choices[key] ?: listOf("9")).toTypedArray()
                    this.value=DataStore.profileCacheStore.getString(cache(path))
                    summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
                }
                else -> (if(path in listOf("go_dns","dns")) AnchoredTextPreference(requireContext())
                    else if(path.startsWith("hash_") && path!="hash_source") HashTextPreference(requireContext())
                    else EditTextPreference(requireContext())).apply {
                    if(mrtt!=null && key=="password") {
                        summaryProvider = Preference.SummaryProvider<EditTextPreference> { if(it.text.isNullOrEmpty()) "Не задан" else "••••••••" }
                    } else summaryProvider = EditTextPreference.SimpleSummaryProvider.getInstance()
                    positiveButtonText=getString(android.R.string.ok)
                    negativeButtonText=getString(android.R.string.cancel)
                    setOnBindEditTextListener {
                        it.inputType = when {
                            mrtt!=null && key=="password" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                            value is Number -> InputType.TYPE_CLASS_NUMBER
                            key in listOf("hashes","cert","pk") || value is JsonArray -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                            else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                        }
                    }
                    setOnPreferenceChangeListener { _, next ->
                        val text = next.toString()
                        when {
                            value is Number -> text.toLongOrNull() != null
                            value is JsonArray && key != "hashes" -> JsonInput.parseValue(text) is JsonArray
                            else -> true
                        }
                    }
                }
            }
            preference.key = cache(path)
            preference.title = when {
                path=="transport_direct" -> "Сервер (адрес:порт)"
                path.startsWith("hash_") && path != "hash_source" -> "Хэш VK " + path.removePrefix("hash_")
                path=="transport_yandex" -> "Документ Яндекс"
                path=="transport_mailru" -> "Документ Mail.ru"
                path=="transport_cupsonline" -> "Документ Cups.online"
                path=="transport_vyandex" -> "Документ Яндекс (Volga)"
                path=="transport_boards" -> "Доска Яндекс"
                path=="transport_telemost" -> "Конференция Телемост"
                path=="transport_avito" -> "Комната Авито"
                else -> labels[key] ?: path.removePrefix("options.")
            }
            if(preference is EditTextPreference) preference.dialogTitle = preference.title
            preference.setOnPreferenceChangeListener { _, next ->
                // A full VK call link pasted into a hash field keeps only its hash, as in the original apps.
                val text=if(path.startsWith("hash_") && path!="hash_source") VkCallHash.strip(next.toString()) else next.toString()
                if(key == "hash_source" && text == "auto" && (editingOutbound.type !in listOf("qwdtt","wdttplus") || !app.qthrone.mobile.bg.carrier.VkRelayAccount.linked() || app.qthrone.mobile.bg.carrier.VkRelayAccount.needsRelink())) return@setOnPreferenceChangeListener false
                if(key == "hash_source" && text == "auto" && editingOutbound.type == "wdttplus" && !autoJsAvailable()) return@setOnPreferenceChangeListener false
                if(key == "vk_auth_mode" && text == "auto_js" && !autoJsAvailable()) return@setOnPreferenceChangeListener false
                val range=optionLimits[path.removePrefix("options.")]
                if(value is Number && text.toLongOrNull()==null) return@setOnPreferenceChangeListener false
                if(range!=null && text.toIntOrNull()?.let { it in range }!=true) return@setOnPreferenceChangeListener false
                if(key in listOf("server_port","raw_port") && text.toIntOrNull()?.let { it in 1..65535 }!=true) return@setOnPreferenceChangeListener false
                DataStore.profileCacheStore.putString(cache(path),text)
                // WDTT Plus automatic call hashes are created through the linked account, so
                // keep the saved auth mode consistent with the hash source selected in the UI.
                if(editingOutbound.type=="wdttplus" && key=="hash_source" && text=="auto") {
                    DataStore.profileCacheStore.putString(cache("vk_auth_mode"),"auto_js")
                    (editors["vk_auth_mode"] as? ListPreference)?.value="auto_js"
                } else if(editingOutbound.type=="wdttplus" && key=="vk_auth_mode" && text=="auto_js") {
                    DataStore.profileCacheStore.putString(cache("hash_source"),"auto")
                    (editors["hash_source"] as? ListPreference)?.value="auto"
                } else if(editingOutbound.type=="wdttplus" && key=="vk_auth_mode" && text!="auto_js" &&
                    DataStore.profileCacheStore.getString(cache("hash_source"))=="auto") {
                    DataStore.profileCacheStore.putString(cache("hash_source"),"manual")
                    (editors["hash_source"] as? ListPreference)?.value="manual"
                }
                if(path.startsWith("hash_") && path!="hash_source") (editors[path] as? HashTextPreference)?.setCheckStatus(null)
                if(path=="provider" && mrtt!=null && text=="max") {
                    DataStore.profileCacheStore.putString(cache("use_server"),"true")
                    (editors["use_server"] as? SwitchPreference)?.isChecked=true
                }
                if(path=="provider" && mrtt==null) {
                    val current=DataStore.profileCacheStore.getString(cache("transport"))
                    if((text=="telemost" && current in listOf("datachannel","seichannel")) || (text=="wbstream" && current=="datachannel")) {
                        DataStore.profileCacheStore.putString(cache("transport"),"vp8channel")
                        (editors["transport"] as? ListPreference)?.value="vp8channel"
                    }
                }
                refreshEditors()
                if(text!=next.toString()) { (preference as EditTextPreference).text=text;false } else true
            }
            if(path in listOf("go_dns","dns")) (preference as AnchoredTextPreference).onSelect = { anchor ->
                val values=(if(path=="go_dns") listOf("yandex","cloudflare","google","doh-yandex","doh-cloudflare","doh-google")
                    else listOf("8.8.8.8:53","1.1.1.1:53","77.88.8.8:53")).toMutableList()
                val current=DataStore.profileCacheStore.getString(cache(path)).orEmpty()
                if(current.isNotEmpty() && current !in values) values.add(current)
                values.add("Ввести вручную")
                app.qthrone.mobile.ui.MobileSelector.showAt(anchor, values,
                    values.indexOf(DataStore.profileCacheStore.getString(cache(path)))) { index ->
                    if(index==values.lastIndex) onDisplayPreferenceDialog(preference)
                    else if(preference.callChangeListener(values[index])) preference.text=values[index]
                }
            }
            editors[path]=preference
            preferenceScreen.addPreference(preference)
            if(path=="hash_4") {
                preferenceScreen.addPreference(checkButton)
            }
        }
        val results=linkedMapOf<Int,String>()
        fun showResults() {
            for((slot,status) in results) (editors["hash_$slot"] as? HashTextPreference)?.setCheckStatus(status)
        }
        fun unlockHashes() {
            editors.filterKeys { it.startsWith("hash_") }.values.forEach { it.isEnabled=true }
            checkButton.title="Проверить хеши"
            refreshEditors()
        }
        resetHashResults={
            results.clear()
            editors.values.filterIsInstance<HashTextPreference>().forEach { it.setCheckStatus(null) }
            unlockHashes()
        }
        checkButton.setOnPreferenceClickListener {
            val active=hashCheck
            if(active!=null) {
                stopHashCheck()
                results.replaceAll { _, status -> if(status in listOf("В очереди","Проверяется…")) "Остановлено" else status }
                showResults();unlockHashes()
            } else {
                val hashes=fields.keys.filter { it.startsWith("hash_") && it!="hash_source" }.mapNotNull { path ->
                    DataStore.profileCacheStore.getString(cache(path))?.let(VkCallHash::strip)?.takeIf { it.isNotEmpty() }?.let { path.removePrefix("hash_").toInt() to it }
                }
                if(hashes.any { !it.second.matches(Regex("[A-Za-z0-9_-]{16,512}")) }) {
                    Toast.makeText(this@NativeTransportSettingsActivity,"Некорректный хеш VK",Toast.LENGTH_SHORT).show()
                } else if(hashes.isNotEmpty()) {
                    val session=CarrierHashCheck();hashCheck=session
                    checkButton.title="Стоп"
                    editors.filterKeys { it.startsWith("hash_") }.values.forEach { it.isEnabled=false }
                    results.clear();hashes.forEach { results[it.first]="В очереди" };showResults()
                    val captchaMode=DataStore.profileCacheStore.getString(cache("captcha_mode")) ?: "auto"
                    val anonPath=DataStore.profileCacheStore.getString(cache("vk_anon_path")) ?: "vkcalls"
                    val dns=DataStore.profileCacheStore.getString(cache("go_dns"))?.takeIf { it.isNotBlank() } ?: "yandex"
                    val deviceId=DataStore.profileCacheStore.getString(cache("device_id"))
                        ?.takeIf { it.isNotBlank() } ?: (editingOutbound as? app.qthrone.mobile.outbound.types.Qwdtt)?.deviceId.orEmpty()
                    hashCheckJob=lifecycleScope.launch {
                        try {
                            val update: (Int,String) -> Unit = { slot,status -> runOnUiThread { if(hashCheck===session) { results[slot]=status;showResults() } } }
                            withContext(Dispatchers.IO) {
                                // Each client checks its hashes its own way, as its original app does.
                                if(editingOutbound.type=="wdttplus") session.runWdttPlus(this@NativeTransportSettingsActivity,hashes,captchaMode,update)
                                else session.run(this@NativeTransportSettingsActivity,hashes,captchaMode,anonPath,dns,deviceId,update)
                            }
                        } catch(error: kotlinx.coroutines.CancellationException) { throw error }
                        catch(_: Exception) { if(hashCheck===session) { results.replaceAll { _,status -> if(status in listOf("В очереди","Проверяется…")) "Ошибка проверки" else status };showResults() } }
                        finally { if(hashCheck===session) { session.close();hashCheck=null;hashCheckJob=null;unlockHashes() } }
                    }
                }
            }
            true
        }
        refreshEditors()
        if(editingOutbound.type in dnsTypes) preferenceScreen.addPreference(Preference(requireContext()).apply {
            summary=(if(editingOutbound.type in listOf("slipstream","masterdns")) "Резолверы: по одному в строке, IP или IP:порт (UDP)."
                else "Резолверы: по одному в строке — IP или IP:порт (UDP), https://… (DoH), tls://… (DoT).")+
                " Без резолверов используются DNS-серверы текущей сети."+
                if(editingOutbound.type=="masterdns") "" else " Через туннель передаётся только TCP, DNS-запросы идут по TCP."
            isSelectable=false
        })
        if(editingOutbound.type=="s3bypass") preferenceScreen.addPreference(Preference(requireContext()).apply {
            summary="Доступ к корзине S3 и префикс выдаёт сервер S3 Bypass. Параметры опроса и записи совпадают с оригинальным клиентом."
            isSelectable=false
        })
        if(editingOutbound.type=="olcrtc") preferenceScreen.addPreference(Preference(requireContext()).apply {
            summary="Только TCP. DNS внутри туннеля использует TCP. Параметры транспорта должны совпадать с сервером."
            isSelectable=false
        })
    }

    private val dnsTypes=app.qthrone.mobile.outbound.types.DnsTunnel.TYPES
    private val backendFields=listOf("backend_type","backend.user","backend.password","backend.pk","backend.method")
    /** OpenFlux carriers in the order the original apps list them. */
    private val openFluxKinds=listOf("yandex","vyandex","boards","mailru","cupsonline","avito","telemost","direct")
    private val optionDefaults=linkedMapOf<String,Any>("vp8-fps" to 30,"vp8-batch" to 64,"fps" to 30,"batch" to 64,"frag" to 900,"ack-ms" to 2000,
        "video-w" to 1080,"video-h" to 1080,"video-fps" to 30,"video-qr-size" to 0,"video-tile-module" to 4,"video-tile-rs" to 0,"video-codec" to "qrcode","video-qr-recovery" to "low")
    private val optionLimits=mapOf("vp8-fps" to 1..120,"vp8-batch" to 1..64,"fps" to 1..120,"batch" to 1..64,"frag" to 1..65535,"ack-ms" to 1..60000,
        "video-w" to 1..4096,"video-h" to 1..4096,"video-fps" to 1..120,"video-qr-size" to 0..65535,"video-tile-module" to 1..270,"video-tile-rs" to 0..200)
    private fun optionVisible(key:String,transport:String)=when(transport) {
        "videochannel" -> key.startsWith("video-")
        "vp8channel" -> key.startsWith("vp8-")
        "seichannel" -> !key.contains('-') || key=="ack-ms"
        else -> false
    }
}
