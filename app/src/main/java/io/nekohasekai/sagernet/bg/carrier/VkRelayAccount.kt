package app.qthrone.mobile.bg.carrier

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import app.qthrone.mobile.ktx.app
import app.qthrone.mobile.database.SagerDatabase
import app.qthrone.mobile.database.DataStore
import app.qthrone.mobile.database.GroupRepo
import app.qthrone.mobile.outbound.types.Qwdtt
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Account credentials stay outside profiles, exports, backups and logs, shared with :bg. */
object VkRelayAccount {
    const val DEFAULT_SOURCE = "vkRelayDefaultHashSource"
    private const val ALIAS = "qThrone.vk.relay"
    private val hashCreationLock = Any()
    private val tokenRefreshLock = Any()
    private fun storage() = AtomicFile(File(app.noBackupFilesDir,"vk-relay-account"))
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS,null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    @Synchronized private fun read(): JSONObject = runCatching {
        val bytes = storage().readFully()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,key(),GCMParameterSpec(128,bytes.copyOfRange(0,12)))
        JSONObject(String(cipher.doFinal(bytes.copyOfRange(12,bytes.size)),Charsets.UTF_8))
    }.getOrElse { JSONObject() }
    @Synchronized private fun write(json: JSONObject) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE,key()) }
        val bytes = cipher.iv + cipher.doFinal(json.toString().toByteArray(Charsets.UTF_8))
        val file = storage(); val output = file.startWrite()
        try { output.write(bytes); file.finishWrite(output) } catch(error: Exception) { file.failWrite(output); throw error }
    }
    @Synchronized private fun writeCurrent(session: JSONObject) {
        check(read().optJSONObject("cookies")?.toString()==session.optJSONObject("cookies")?.toString()) { "Привязка VK была изменена" }
        write(session)
    }
    private fun sessionIds(cookies: JSONObject?): Map<String,String> {
        if (cookies == null) return emptyMap()
        return cookies.keys().asSequence().mapNotNull { host ->
            cookies.optString(host).split(';').map { it.trim() }
                .filter { it.startsWith("remixsid=") }.map { it.substringAfter('=') }
                .filter { it.isNotBlank() }.distinct().singleOrNull()?.let { host to it }
        }.toMap()
    }
    fun linked() = sessionIds(read().optJSONObject("cookies")).isNotEmpty()
    fun needsRelink() = read().optString("authClient") != "qwdtt-account-turn"
    fun sessionCookies(): Map<String,String> {
        val cookies=read().optJSONObject("cookies") ?: return emptyMap()
        return cookies.keys().asSequence().associateWith { cookies.optString(it) }
    }
    /** Keep VK's device-bound web session on the same client fingerprint used when it was linked. */
    fun sessionUserAgent(): String = read().optString("userAgent").takeIf { it.isNotBlank() }
        ?: "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    @Synchronized fun linkSession(cookies: Map<String,String>, userAgent: String) {
        require(cookies.values.any { value -> value.split(';').any { it.trim().startsWith("remixsid=") && it.substringAfter('=').isNotBlank() } })
        val previous=read()
        val oldCookies=previous.optJSONObject("cookies")
        val ids = sessionIds(JSONObject(cookies))
        require(ids.isNotEmpty())
        val sameSession = previous.optString("authClient") == "qwdtt-account-turn" && ids == sessionIds(oldCookies)
        val session=if(sameSession) previous else JSONObject()
        session.put("cookies",JSONObject(cookies)).put("userAgent",userAgent).put("authClient","qwdtt-account-turn")
        write(session)
    }
    /** Persist the VK OAuth grant captured by the visible account-link WebView. */
    @Synchronized fun saveAutoJsToken(token: String, expiresIn: Long) {
        require(token.isNotBlank())
        val session = read()
        check(session.optString("authClient") == "qwdtt-account-turn" && linked()) {
            "Привязка VK была изменена"
        }
        session.put("token",token)
            .put("expires",if(expiresIn > 0) System.currentTimeMillis()+expiresIn*1000 else Long.MAX_VALUE)
        write(session)
    }
    fun userId() = read().optString("user")
    fun displayName() = read().optString("name").ifBlank { "VK ID: ${userId()}" }
    fun avatarUrl() = read().optString("avatar")
    /** Return only a currently usable cached token; config generation must never start OAuth. */
    fun cachedAccessTokenForAutoJs(): String? {
        val session = read()
        if (session.optString("authClient") != "qwdtt-account-turn" || !linked()) return null
        if (session.optLong("expires") <= System.currentTimeMillis() + 60_000) return null
        return session.optString("token").takeIf { it.isNotBlank() }
    }
    /** Best-effort silent refresh for AutoSelector preflight; never opens UI or fails the VPN start. */
    fun refreshAutoJsTokenSilently(): Boolean = synchronized(tokenRefreshLock) {
        val session = read()
        if (session.optString("authClient") != "qwdtt-account-turn" || !linked()) return false
        val cached = session.optString("token").takeIf { it.isNotBlank() }
        if (cached != null && session.optLong("expires") > System.currentTimeMillis() + 60_000) return true
        runCatching { refreshToken(session, maxDurationMs = 15_000L)?.isNotBlank() == true }.getOrDefault(false)
    }
    /** Return a valid account token from encrypted storage, refreshing through the linked VK session. */
    fun accessTokenForAutoJs(skipSilentRefresh: Boolean = false): String = synchronized(tokenRefreshLock) {
        val session = read()
        check(session.optString("authClient") == "qwdtt-account-turn" && linked()) {
            "Привяжите VK-аккаунт заново для Auto JS"
        }
        val cached = session.optString("token").takeIf { it.isNotBlank() }
        if (cached != null && session.optLong("expires") > System.currentTimeMillis() + 60_000) return cached
        val refreshed=if(skipSilentRefresh) null else refreshToken(session)?.takeIf { it.isNotBlank() }
        if(refreshed!=null) return@synchronized refreshed
        // The VK WebView shares the device-bound session cookies saved at link time. Use
        // its hidden OAuth flow as a fallback; do not hold this object's monitor while it
        // runs, since the UI needs that monitor to read the encrypted cookie snapshot.
        // CSQTTR falls back to its visible first-party OAuth WebView when the saved VK
        // session cannot silently mint a token. VK may require the user to approve the
        // client; a hidden WebView cannot complete that confirmation.
        val webToken=VkTokenRequest.obtain(automatic=false,client="wdttplus_oauth")
        if(webToken!=null) {
            session.put("token",webToken.first)
                .put("expires",if(webToken.second>0) System.currentTimeMillis()+webToken.second*1000 else Long.MAX_VALUE)
            writeCurrent(session)
            return@synchronized webToken.first
        }
        error("Не удалось обновить вход VK. Откройте приложение и повторите подключение")
    }
    data class UiInfo(val linked: Boolean,val needsRelink: Boolean,val displayName: String,val autoJsTokenReady: Boolean)
    fun uiInfo(): UiInfo {
        val session=read()
        return UiInfo(linked(),needsRelink(),session.optString("name").ifBlank { "Аккаунт VK для qWDTT" },
            cachedAccessTokenForAutoJs()!=null)
    }
    fun refreshIdentity() {
        val session = read()
        if(session.optString("token").isBlank() || session.optString("name").isNotBlank()) return
        runCatching {
            val request = Request.Builder().url("https://api.vk.ru/method/users.get")
                .post(FormBody.Builder().add("access_token",session.getString("token")).add("v","5.199").add("fields","photo_100").build()).build()
            val person = client.newCall(request).execute().use { response ->
                check(response.isSuccessful)
                JSONObject(response.body?.string().orEmpty()).getJSONArray("response").getJSONObject(0)
            }
            synchronized(this) {
                val latest=read()
                // Never resurrect credentials if the account was unlinked during the request.
                if(latest.optString("token")==session.optString("token")) {
                    latest.put("name",listOf(person.optString("first_name"),person.optString("last_name")).filter { it.isNotBlank() }.joinToString(" "))
                    latest.put("avatar",person.optString("photo_100"))
                    write(latest)
                }
            }
        }
    }
    suspend fun unlinkWithManualHashes() {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val groups = mutableSetOf<Long>()
            val db = SagerDatabase.instance
            db.runInTransaction {
                for(profile in SagerDatabase.proxyDao.getAll()) {
                    val outbound = profile.outbound as? Qwdtt ?: continue
                    outbound.hashSource = "manual"
                    outbound.hashSourceChosen = true
                    profile.putOutbound(outbound)
                    SagerDatabase.proxyDao.updateOutbound(profile.id,profile.type,profile.name,profile.outboundJson)
                    groups.add(profile.groupId)
                }
            }
            DataStore.configurationStore.putString(DEFAULT_SOURCE,"manual")
            unlink()
            for(group in groups) GroupRepo.postReload(group)
        }
    }
    /** VK login enables account-backed hashes for existing and newly added WDTT profiles. */
    suspend fun restoreAutomaticHashesAfterLink() {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val groups = mutableSetOf<Long>()
            SagerDatabase.instance.runInTransaction {
                for (profile in SagerDatabase.proxyDao.getAll()) {
                    val outbound = profile.outbound as? Qwdtt ?: continue
                    if (outbound.type !in listOf("qwdtt", "wdttplus")) continue
                    if (outbound.vkAuthMode == "teams") continue
                    outbound.hashSource = "auto"
                    outbound.hashSourceChosen = true
                    profile.putOutbound(outbound)
                    SagerDatabase.proxyDao.updateOutbound(profile.id, profile.type, profile.name, profile.outboundJson)
                    groups.add(profile.groupId)
                }
            }
            for (group in groups) GroupRepo.postReload(group)
            DataStore.configurationStore.putString(DEFAULT_SOURCE, "auto")
        }
    }
    /** The interactive OAuth page mirrors CSQTTR's VkAuthSession authorization URL. */
    fun authorizeUrl(state: String): String = "https://oauth.vk.ru/authorize?client_id=7793118&scope=1073737727&redirect_uri=https%3A%2F%2Foauth.vk.ru%2Fblank.html&display=page&response_type=token&revoke=1&v=5.199&state=$state"
    /** CSQTTR first tries this same mobile OAuth endpoint against the saved cookie snapshot. */
    fun link(token: String,user: String,expiresIn: Long,cookies: Map<String,String>,userAgent: String) {
        require(token.isNotBlank())
        require(cookies.values.any { value -> value.split(';').any { it.trim().startsWith("remixsid=") && it.substringAfter('=').isNotBlank() } })
        val previous = read()
        val account = JSONObject().put("token",token).put("user",user).put("cookies",JSONObject(cookies)).put("userAgent",userAgent)
            .put("authClient","6287487")
            .put("expires",if(expiresIn > 0) System.currentTimeMillis()+expiresIn*1000 else Long.MAX_VALUE)
        if(user.isNotBlank() && previous.optString("user") == user && previous.optString("authClient") == "6287487") {
            previous.optJSONArray("hashes")?.let { account.put("hashes",it) }
        }
        write(account)
        refreshIdentity()
    }
    @Synchronized fun unlink() { storage().delete() }
    private val client = OkHttpClient.Builder().connectTimeout(15,TimeUnit.SECONDS)
        .readTimeout(20,TimeUnit.SECONDS).callTimeout(30,TimeUnit.SECONDS).build()
    // The background process reads an encrypted snapshot, never the UI process's CookieManager.
    private fun refreshToken(session: JSONObject, maxDurationMs: Long? = null): String? {
        val cookies = session.optJSONObject("cookies") ?: return null
        // Match CSQTT's known-working token scraper, including its exact source domains.
        // OAuth-host-only cookies are intentionally excluded: they are not part of its
        // session header and may conflict with the account cookies across redirects.
        val cookieHeader = VkRelayRequests.autoJsCookieHeader(
            cookies.keys().asSequence().associateWith { cookies.optString(it) },
        )
        if (cookieHeader.isBlank()) return null
        val deadlineNanos = maxDurationMs?.let { System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(it) }
        val http = client.newBuilder().followRedirects(false).followSslRedirects(false).build()
        // Keep this endpoint identical to CSQTT's token scraper. VK's implicit grant does
        // not consistently echo optional state on blank.html, so the trusted callback host
        // and path are the binding checks for this background-only refresh.
        var url = VkRelayRequests.AUTO_JS_SCRAPE_AUTHORIZE_URL
        repeat(15) {
            val remainingMs = deadlineNanos?.let {
                TimeUnit.NANOSECONDS.toMillis(it - System.nanoTime()).coerceAtLeast(0L)
            }
            if (remainingMs != null && remainingMs == 0L) return null
            val uri = java.net.URI(url)
            if(!VkRelayOAuth.trustedHttps(uri)) return null
            val request = Request.Builder().url(url)
                .header("User-Agent",session.optString("userAgent"))
                .header("Accept","text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            request.header("Cookie",cookieHeader)
            val requestClient = if (remainingMs != null) {
                http.newBuilder().callTimeout(remainingMs, TimeUnit.MILLISECONDS).build()
            } else http
            val next = requestClient.newCall(request.build()).execute().use { response ->
                val location = response.header("Location")
                if(location != null) response.request.url.resolve(location)?.toString()
                else if(response.isSuccessful) VkRelayOAuth.nextAuthorizeUrl(response.body?.string().orEmpty())
                else null
            } ?: return null
            val fields = VkRelayOAuth.tokenFields(next,null)
            if(fields != null) {
                session.put("token",fields.first)
                session.put("expires",if(fields.second > 0) System.currentTimeMillis()+fields.second*1000 else Long.MAX_VALUE)
                writeCurrent(session)
                return fields.first
            }
            url = next
        }
        return null
    }
    fun hashes(count: Int): List<String> {
      synchronized(hashCreationLock) {
        require(count in 1..6)
        val session = read()
        check(session.optString("authClient") == "qwdtt-account-turn") { "Перепривяжите аккаунт VK: способ авторизации обновлён" }
        val cached = session.optJSONArray("hashes")
        if(cached != null && cached.length() >= count) return (0 until count).map { cached.getString(it) }
        val token = if(session.optLong("expires") > System.currentTimeMillis()+60_000) session.optString("token")
            else refreshToken(session) ?: VkTokenRequest.obtain()?.let { (token,expires) ->
                session.put("token",token).put("expires",if(expires>0) System.currentTimeMillis()+expires*1000 else Long.MAX_VALUE)
                writeCurrent(session)
                token
            }.orEmpty()
        check(token.isNotBlank()) { "Откройте привязку VK для подтверждения входа" }
        check(session.optLong("retryAfter") <= System.currentTimeMillis()) { "VK ограничил запросы. Повторите позже или используйте ручные хеши" }
        val hashes = mutableListOf<String>()
        if(cached != null) for(i in 0 until cached.length()) hashes.add(cached.getString(i))
        while(hashes.size < count) {
            if(hashes.isNotEmpty()) Thread.sleep(2000)
            val request = VkRelayRequests.startCall(token)
            val json = client.newCall(request).execute().use { response ->
                check(response.isSuccessful) { "Не удалось создать звонок VK: HTTP ${response.code}" }
                JSONObject(response.body?.string() ?: error("Пустой ответ VK"))
            }
            val vkError = json.optJSONObject("error")
            if(vkError != null) {
                val code = vkError.optInt("error_code")
                if(code in listOf(4,5,27,28)) session.put("expires",0L)
                if(code in listOf(6,9,14,29)) session.put("retryAfter",System.currentTimeMillis()+60*60*1000L)
                writeCurrent(session)
                error("Не удалось создать звонок VK: код ${vkError.optInt("error_code")}")
            }
            val call = json.optJSONObject("response") ?: error("VK не вернул ссылку звонка")
            val hash = call.optString("join_link").substringAfterLast('/').substringBefore('?').substringBefore('#')
            check(hash.length >= 16 && hash.none { it.isWhitespace() || it == '|' || it == ',' }) { "VK вернул некорректный хеш" }
            hashes.add(hash)
            session.put("hashes",org.json.JSONArray(hashes)); writeCurrent(session)
        }
        return hashes.take(count)
      }
    }
}
