package app.qthrone.mobile.group

import androidx.core.net.toUri
import app.qthrone.mobile.R
import app.qthrone.mobile.database.DataStore
import app.qthrone.mobile.database.SubUserInfo
import app.qthrone.mobile.ktx.HttpGetOptions
import app.qthrone.mobile.ktx.HttpGetResponse
import app.qthrone.mobile.ktx.Logs
import app.qthrone.mobile.ktx.app
import app.qthrone.mobile.ktx.appRequestsViaProxy
import app.qthrone.mobile.ktx.httpGet
import app.qthrone.mobile.ktx.readableMessage
import app.qthrone.mobile.ktx.serviceConnected
import app.qthrone.mobile.ui.OnlinesetiLinks
import java.io.ByteArrayOutputStream

/** GroupUpdater::fetch (GroupUpdater.cpp:448-463), plus the Android `content://` subscription URLs. */
object SubscriptionFetch {

    /** kMaxSubscriptionBytes (GroupUpdater.cpp:24). */
    const val MAX_BYTES = 64L * 1024 * 1024

    internal fun afterProxyRetry(primary: HttpGetResponse, retry: HttpGetResponse): HttpGetResponse =
        if (retry.ok || retry.statusCode != null) retry else primary

    /** [error] is null on success; [subInfo] is what the headers and the body's head said ([SubscriptionMetadata]). */
    class Result(@JvmField val body: String, @JvmField val subInfo: SubUserInfo, @JvmField val error: String?, val routing: String = "")

    fun fetch(url: String, name: String, identity: RequestIdentity): Result {
        Logs.i(">>>>>>>> " + app.getString(R.string.subs_requesting, name))
        val result = if (url.startsWith("content://", ignoreCase = true)) readContent(url) else request(url, identity)
        if (result.error != null) {
            Logs.w("<<<<<<<< " + app.getString(R.string.subs_request_error, name, result.error))
            return Result("", SubUserInfo(), result.error)
        }
        Logs.i("<<<<<<<< " + app.getString(R.string.subs_request_finished, name))
        return result
    }

    private fun request(url: String, identity: RequestIdentity): Result {
        val ownSubscription = OnlinesetiLinks.isSubscriptionUrl(url)
        val headers = if (ownSubscription) identity.headers() + ("X-OnlineSeti-Subscription" to "full")
            else identity.headers()
        val primary = httpGet(url, HttpGetOptions(userAgent = identity.userAgent, headers = headers, maxBytes = MAX_BYTES))
        val response = if (primary.networkUnavailable && ownSubscription &&
            !appRequestsViaProxy() && serviceConnected() && !DataStore.mixedInboundDisabled
        ) {
            // Repeat through the running VPN when Android's default socket cannot reach the first-party feed.
            afterProxyRetry(primary, httpGet(url, HttpGetOptions(
                userAgent = identity.userAgent, headers = headers, maxBytes = MAX_BYTES, useProxy = true
            )))
        } else primary
        if (!response.ok) {
            val message = when (response.statusCode) {
                404, 410 -> app.getString(R.string.subs_link_not_found, response.statusCode)
                else -> response.error
            }
            return Result("", SubUserInfo(), message)
        }
        val body = String(response.data, Charsets.UTF_8)
        return Result(body, SubscriptionMetadata.read(response::header, body), null, response.header("routing"))
    }

    private fun readContent(url: String): Result = try {
        val input = app.contentResolver.openInputStream(url.toUri()) ?: error("cannot open $url")
        val out = ByteArrayOutputStream()
        input.use {
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = it.read(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
                if (out.size() > MAX_BYTES) error(app.getString(R.string.subs_response_too_large, MAX_BYTES / (1024 * 1024)))
            }
        }
        val body = out.toString(Charsets.UTF_8.name())
        Result(body, SubscriptionMetadata.read({ "" }, body), null)
    } catch (e: Exception) {
        Result("", SubUserInfo(), e.readableMessage)
    }
}
