package app.qthrone.mobile.ui

import java.net.URI

/** Only our HTTPS subscriptions and private WDTT bundles may enter through the branded setup link. */
object OnlinesetiLinks {
    const val BOT = "https://t.me/onlineseti_bot"
    // The Netherlands subscription endpoint is a first-party alias too. Auto-selector recovery uses
    // this allow-list to find the subscription after its group is recreated.
    private val hosts = setOf("openseti.ru", "onlineseti.ru", "nl-onlineseti.ru")

    fun subscription(link: String): String? = runCatching {
        val outer = URI(link)
        if (outer.scheme != "onlineseti" || outer.host != "import" ||
            outer.rawUserInfo != null || outer.port != -1 || outer.rawFragment != null ||
            !outer.rawPath.isNullOrEmpty()) return null
        val params = outer.rawQuery?.split('&') ?: return null
        if (params.size != 1 || !params[0].startsWith("url=")) return null
        val value = java.net.URLDecoder.decode(params[0].substring(4), "UTF-8")
        value.takeIf(::isSubscriptionUrl)
    }.getOrNull()

    fun isSubscriptionUrl(value: String): Boolean = runCatching {
        val uri = URI(value)
        val path = uri.rawPath ?: ""
        val supportedPath = Regex("/subscription/[A-Za-z0-9_-]{8,128}").matches(path) ||
            Regex("/bundle/[A-Za-z0-9_-]{32,64}").matches(path)
        uri.scheme == "https" && uri.host in hosts && uri.port == -1 &&
            uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null && supportedPath
    }.getOrDefault(false)
}
