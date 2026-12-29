package app.qthrone.mobile.bg.carrier

import app.qthrone.mobile.outbound.json.JsonInput

// Single native output reader. Diagnostic summaries repeat the same error and
// must not count as additional attempts.
internal class VkStartupAttempts {
    @Volatile private var resets = 0
    val repeatedReset get() = resets >= 3

    fun observe(line: String) {
        if (!line.contains("[ГРУППА #")) return
        if (line.contains("Ошибка кредов:")) {
            resets = if (line.contains("Calls messages.getCallToken: request failed [reset]")) resets + 1 else 0
        } else if (line.contains("Креды OK,")) resets = 0
    }
}

// Keep only known stage names. Native errors can contain private URLs or request data.
internal enum class TeamsRequestStep(val marker: String, val description: String) {
    GUEST("guest", "регистрации гостя"),
    SESSION("startSession", "открытии сессии"),
    AUTH("getAuthToken", "получении доступа к звонкам"),
    LOGIN("anonymLogin", "входе в сервис звонков"),
    CALL("startConversation", "создании звонка");

    companion object {
        fun fromFailure(line: String): TeamsRequestStep? {
            val step = line.substringAfter("Не вышло: VK Teams ", "").substringBefore(':')
            return entries.firstOrNull { it.marker == step }
        }
    }
}

// Count one failed guest request per native attempt, ignoring repeated diagnostic lines.
internal class TeamsStartupAttempts {
    @Volatile private var failures = 0
    private var pending = false
    @Volatile var timedOut = false
        private set
    @Volatile var timeoutStep: TeamsRequestStep? = null
        private set
    val repeatedTimeout get() = failures >= 2

    fun observe(line: String) {
        if ("[VK Teams]" !in line || "[ДИАГ]" in line) return
        if (NativeSessionPolicy.teamsRequestTimedOut(line)) {
            timeoutStep = TeamsRequestStep.fromFailure(line)
            timedOut = true
        }
        when {
            "Креды получены" in line -> {
                timeoutStep = null
                timedOut = false
                failures = 0
                pending = false
            }
            "[STREAM " in line && "Регистрирую гостя" in line -> pending = true
            "Не вышло:" in line && pending -> {
                pending = false
                timedOut = NativeSessionPolicy.teamsRequestTimedOut(line)
                if (!timedOut) timeoutStep = null
                failures = if (timedOut) failures + 1 else 0
            }
        }
    }
}

internal object NativeSessionPolicy {
    fun retryHandover(handover: Boolean, failure: Throwable): Boolean =
        handover && failure is CarrierStartupTimeout && failure.kind == CarrierKind.MRTT &&
            !failure.repeatedVkReset && !failure.repeatedTeamsTimeout

    /** A broken WDTT Plus member must not prevent an auto-selector from starting its other profiles. */
    fun isOptionalAutoSelectorCarrier(autoSelector:Boolean,kind:CarrierKind):Boolean =
        autoSelector && kind in listOf(CarrierKind.WDTTPLUS, CarrierKind.MRTT)

    fun probeConfig(kind:CarrierKind,privateJson:String,interactive:Boolean,latencyProbe:Boolean=!interactive):String {
        if((interactive && !latencyProbe) || kind !in listOf(CarrierKind.QWDTT,CarrierKind.MRTT)) return privateJson
        return JsonInput.parseObject(privateJson).also {
            // Native auto captcha is allowed, visible prompts are refused by the Android bridge.
            it["probe_only"]=true;it["interactive_captcha"]=true
            if(kind==CarrierKind.QWDTT && latencyProbe) it["workers"]=9
        }.toCompact()
    }

    fun teamsRequestTimedOut(line: String): Boolean =
        "[VK Teams]" in line && ("context deadline exceeded" in line || "timeout awaiting response headers" in line)

    fun startupTimeoutMs(kind:CarrierKind,requested:Long):Long = when(kind) {
        // qWDTT can wait for its interactive account flow. WDTT Plus Auto JS must be bounded:
        // an unavailable VK Calls endpoint should release startup to the ordinary selector,
        // instead of holding the VPN in Connecting for five minutes.
        CarrierKind.QWDTT -> requested.coerceAtLeast(300_000L)
        CarrierKind.WDTTPLUS -> requested.coerceAtMost(30_000L)
        // DNS tunnels measure MTU and handshake query by query; S3 Bypass waits for the bucket.
        CarrierKind.DNSTT,CarrierKind.VAYDNS,CarrierKind.SLIPSTREAM,CarrierKind.MASTERDNS,CarrierKind.S3BYPASS -> requested.coerceAtLeast(120_000L)
        else -> requested
    }
    private val callErrorCode=Regex("error_code[\\s]*[:=][\\s]*[\"']?([0-9]+)",RegexOption.IGNORE_CASE)
    fun unavailableCall(line:String):Boolean {
        val code=callErrorCode.find(line)?.groupValues?.get(1)?.toIntOrNull()
        return line.contains("Call not found",ignoreCase=true) || code==951 || code==954 || (code!=null && code in 9000..9999)
    }
    fun rotatedHashes(privateJson:String,attempt:Int):String {
        if(attempt==0) return privateJson
        val config=JsonInput.parseObject(privateJson)
        val hashes=config.array("hashes").strings()
        if(hashes.isEmpty()) return privateJson
        val offset=attempt%hashes.size
        config["hashes"]=app.qthrone.mobile.outbound.json.JsonArray().also { array ->
            (hashes.drop(offset)+hashes.take(offset)).forEach { array.add(it) }
        }
        return config.toCompact()
    }

    fun sharesRemoteSession(firstKind:CarrierKind,first:String,secondKind:CarrierKind,second:String):Boolean {
        if(firstKind==CarrierKind.OPENFLUX && secondKind==CarrierKind.OPENFLUX) {
            // An OpenFlux exit serves one client at a time: a second one on any shared carrier takes the session over.
            fun carriers(json:String)=JsonInput.parseObject(json).array("transports")
                .filterIsInstance<app.qthrone.mobile.outbound.json.JsonObject>()
                .map { it.string("type")+" "+it.string(if(it.string("type")=="direct") "dial" else "url").trim() }.toSet()
            return carriers(first).intersect(carriers(second)).isNotEmpty()
        }
        if(firstKind==CarrierKind.MRTT && secondKind==firstKind) {
            fun host(peer:String)=peer.substringBeforeLast(':').lowercase()
            val a=JsonInput.parseObject(first)
            val b=JsonInput.parseObject(second)
            return host(a.string("peer")).isNotBlank() && host(a.string("peer"))==host(b.string("peer")) &&
                a.string("password").isNotEmpty() && a.string("password")==b.string("password") &&
                a.string("device_id")==b.string("device_id")
        }
        if(firstKind!=secondKind || firstKind != CarrierKind.QWDTT) return false
        val a=JsonInput.parseObject(first);val b=JsonInput.parseObject(second)
        return a.string("peer").isNotEmpty() && a.string("device_id").isNotEmpty() &&
            a.string("peer")==b.string("peer") && a.string("device_id")==b.string("device_id")
    }
    fun startupFailure(line:String):String? = when {
        line.contains("к этому конфигу не привязан аккаунт VK") ->
            "MRTT не получил доступ к серверному аккаунту VK. Обновите подписку или обратитесь к администратору сервера."
        line.contains("к этому конфигу не привязан аккаунт MAX") ->
            "MRTT не получил доступ к серверному аккаунту MAX. Обновите подписку или обратитесь к администратору сервера."
        line.contains("MAX отклонил сессию привязки") ->
            "Администратору сервера нужно повторно привязать аккаунт MAX для MRTT."
        line.contains("VK account token is missing",ignoreCase=true) ->
            "Нет подтверждённого VK-входа для WDTT Plus. Откройте Настройки → VK-релей и подтвердите вход"
        line.contains("[VK JS] Не удалось создать звонок аккаунта",ignoreCase=true) ->
            "Не удалось открыть звонок VK для WDTT Plus. Повторите позже; если ошибка сохраняется, проверьте VK-вход"
        line.contains("ANON_BLOCKED",ignoreCase=true) ->
            "VK отклонил запрос звонка для WDTT Plus (ANON_BLOCKED). Повторите позже; если ошибка сохраняется, проверьте VK-вход"
        line.contains("FATAL_AUTH:") -> "Сервер отклонил авторизацию: проверьте пароль, привязку устройства и срок доступа"
        line.contains("FATAL_PROTOCOL:") -> "Сервер отклонил несовместимый протокол подключения"
        else -> null
    }
}
