package app.qthrone.mobile.bg.carrier

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request

/** qWDTT's request format, independently testable without an Android account. */
internal object VkRelayRequests {
    val cookieDomains=listOf("https://vk.com","https://vk.ru","https://m.vk.com","https://m.vk.ru",
        "https://login.vk.com","https://login.vk.ru","https://oauth.vk.com","https://oauth.vk.ru",
        "https://id.vk.com","https://id.vk.ru")
    /** Return only cookies captured for the current host (or its parent domain).
     * Sending the union of every VK host's cookies on every redirect can make VK reject
     * the session when duplicate session cookies have different values.
     */
    fun cookieHeader(cookies: Map<String,String>, host: String): String {
        val target=host.lowercase()
        return cookieDomains.asSequence()
            .filter { address ->
                val cookieHost=address.substringAfter("https://").lowercase()
                target==cookieHost || target.endsWith(".$cookieHost")
            }
            .flatMap { address -> cookies[address].orEmpty().split(';').asSequence() }
            .map(String::trim).filter(String::isNotEmpty).distinct().joinToString("; ")
    }
    fun startCall(token: String): Request = Request.Builder().url(
        "https://api.vk.ru/method/calls.start".toHttpUrl().newBuilder()
            .addQueryParameter("access_token",token).addQueryParameter("v","5.199").build()
    ).get().build()
}
