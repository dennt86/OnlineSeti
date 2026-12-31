package app.qthrone.mobile.update

import android.content.Context
import android.os.Build
import app.qthrone.mobile.BuildConfig
import app.qthrone.mobile.R
import app.qthrone.mobile.database.DataStore
import app.qthrone.mobile.ktx.Logs
import app.qthrone.mobile.ktx.USER_AGENT
import app.qthrone.mobile.ktx.appRequestsViaProxy
import app.qthrone.mobile.ktx.newHttpClient
import app.qthrone.mobile.ktx.readableMessage
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * GitHub releases of Onlineseti VPN (the desktop's CheckUpdate: `allow_beta_update` admits pre-releases). A release
 * built by CI carries `onlineseti-update.json` (buildScript/release_assets.py) and can be installed in-app; older releases
 * are offered in the browser only.
 */
object UpdateChecker {

    const val REPOSITORY = "dennt86/OnlineSeti"
    const val RELEASES_PAGE = "https://github.com/$REPOSITORY/releases"
    private const val RELEASES_API = "https://api.github.com/repos/$REPOSITORY/releases?per_page=20"
    private val manifestName: String
        get() = if (BuildConfig.BUILD_TYPE == "client") "onlineseti-update-client.json" else "onlineseti-update.json"
    private const val MAX_MANIFEST_BYTES = 256 * 1024
    private const val MAX_RELEASES_BYTES = 4 * 1024 * 1024
    private const val MAX_ERROR_BYTES = 8 * 1024
    private const val MAX_APK_BYTES = 512L * 1024 * 1024
    private val safeAssetName = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}\\.apk")

    class Asset(val name: String, val size: Long, val url: String)

    class Release(
        val tag: String,
        val htmlUrl: String,
        val body: String,
        val prerelease: Boolean,
        val assets: List<Asset>,
    )

    class ManifestAsset(val name: String, val size: Long, val sha256: String, val signerSha256: String)

    /**
     * The newest eligible release. [apk] and [expected] are set when it can be installed in-app; otherwise
     * [browserReason] says why only the release page is offered.
     */
    class Offer(
        val release: Release,
        val versionName: String,
        val versionCode: Long,
        val abi: String?,
        val apk: Asset?,
        val expected: ManifestAsset?,
        val browserReason: String?,
    ) {
        val installable get() = apk != null && expected != null && browserReason == null
    }

    sealed class Result {
        object UpToDate : Result()
        class Available(val offer: Offer) : Result()
        class Failed(val message: String) : Result()
    }

    // Always verified TLS, unlike net_insecure: the downloaded APK is trusted on this channel's word.
    fun httpClient(timeoutSeconds: Long = 30): OkHttpClient =
        newHttpClient(viaProxy = appRequestsViaProxy(), allowInsecure = false, timeoutSeconds = timeoutSeconds)
            .newBuilder().followSslRedirects(false).build()

    fun check(context: Context): Result = try {
        find(context)
    } catch (e: Exception) {
        Logs.w("Update check failed", e)
        val message = when (e) {
            is java.net.UnknownHostException -> {
                val network = context.getSystemService(android.net.ConnectivityManager::class.java)?.activeNetwork
                context.getString(if (network == null) R.string.ux_update_offline else R.string.ux_update_dns)
            }
            is java.net.SocketTimeoutException -> context.getString(R.string.ux_update_timeout)
            else -> e.readableMessage
        }
        Result.Failed(message)
    }

    private fun find(context: Context): Result {
        val client = httpClient()
        val allowBeta = DataStore.allowBetaUpdate
        // Debug builds display a trailing D (for example 0.2.3D); strip it before SemVer comparison.
        val installed = Semver.parse(BuildConfig.VERSION_NAME.removeSuffix("D"))
        val candidates = fetchReleases(context, client)
            .filter { release -> allowBeta || !release.prerelease }
            .mapNotNull { release -> Semver.parse(release.tag)?.let { release to it } }
            .filter { (release, version) -> release.assets.any { it.name == manifestName } || installed == null || Semver.compare(version, installed) > 0 }
            .sortedWith { a, b -> Semver.compare(b.second, a.second) }
            .map { it.first }
        if (candidates.isEmpty()) return Result.UpToDate

        // Never silently offer an older build when the newest release's manifest is temporarily unavailable or
        // invalid. That looks like a staged update (0.1.17 -> 0.1.18 -> 0.1.19) even though the newest build exists.
        val newestRelease = candidates.first()
        val manifestAsset = newestRelease.assets.firstOrNull { it.name == manifestName }
        if (manifestAsset != null) {
            val manifest = fetchManifest(client, manifestAsset)
            if (!isNewerCompatibleManifest(manifest, newestRelease.tag, context.packageName,
                    BuildConfig.VERSION_CODE.toLong(), Build.VERSION.SDK_INT)) return Result.UpToDate
            return Result.Available(offerOf(context, newestRelease, manifest))
        }

        // Releases without a manifest predate the in-app updater: open the newest release in the browser.
        return Result.Available(
            Offer(
                newestRelease, newestRelease.tag.removePrefix("v"), 0, null, null, null,
                context.getString(R.string.update_reason_no_manifest)
            )
        )
    }

    internal fun isNewerCompatibleManifest(
        manifest: JSONObject, tag: String, packageName: String, installedCode: Long, sdk: Int,
    ): Boolean {
        if (manifest.optString("packageName") != packageName) {
            throw IOException("Update manifest of $tag has an unexpected package name")
        }
        val code = manifest.optLong("versionCode")
        if (code <= 0 || manifest.optInt("schema") != 1) {
            throw IOException("Update manifest of $tag is invalid")
        }
        return code > installedCode && manifest.optInt("minSdk", 1) <= sdk
    }

    internal fun selectAbi(assets: JSONObject, installed: String?, supported: Array<String>): String? =
        if (installed != null) installed.takeIf { assets.has(it) } else supported.firstOrNull { assets.has(it) }

    private fun offerOf(context: Context, release: Release, manifest: JSONObject): Offer {
        val versionName = manifest.optString("versionName").ifEmpty { release.tag.removePrefix("v") }
        val versionCode = manifest.getLong("versionCode")
        val assets = manifest.optJSONObject("assets") ?: JSONObject()
        fun browserOnly(abi: String?, reason: String) = Offer(release, versionName, versionCode, abi, null, null, reason)
        if (manifest.optInt("schema") != 1) {
            return browserOnly(null, context.getString(R.string.update_reason_no_manifest))
        }
        // Never switch ABI silently: the installed split decides, the device list is only a fallback.
        val installedAbi = installedAbi(context)
        val abi = selectAbi(assets, installedAbi, Build.SUPPORTED_ABIS)
        if (abi == null) {
            val wanted = installedAbi ?: Build.SUPPORTED_ABIS.joinToString()
            return browserOnly(installedAbi, context.getString(R.string.update_reason_no_abi, wanted))
        }
        val entry = assets.getJSONObject(abi)
        val expected = ManifestAsset(
            entry.getString("name"), entry.getLong("size"), entry.getString("sha256").lowercase(),
            manifest.optString("signerSha256").lowercase(),
        )
        if (!safeAssetName.matches(expected.name) || expected.size !in 1..MAX_APK_BYTES ||
            !expected.sha256.matches(Regex("[0-9a-f]{64}")) ||
            !expected.signerSha256.matches(Regex("[0-9a-f]{64}")) ||
            BuildConfig.UPDATE_SIGNER_SHA256.isEmpty() || expected.signerSha256 != BuildConfig.UPDATE_SIGNER_SHA256) {
            throw IOException("Update manifest of ${release.tag} contains invalid APK metadata")
        }
        val apk = release.assets.firstOrNull { it.name == expected.name && it.size == expected.size }
            ?: return browserOnly(abi, context.getString(R.string.update_reason_no_abi, abi))
        val downloadUrl = apk.url.toHttpUrlOrNull()
        if (downloadUrl?.isHttps != true || downloadUrl.host != "github.com") {
            throw IOException("Update APK URL is not trusted")
        }
        return Offer(release, versionName, versionCode, abi, apk, expected, null)
    }

    /** The ABI of the installed split: the extracted native library directory (useLegacyPackaging) names it. */
    fun installedAbi(context: Context): String? {
        return when (File(context.applicationInfo.nativeLibraryDir ?: return null).name) {
            "arm64" -> "arm64-v8a"
            "arm" -> "armeabi-v7a"
            "x86_64" -> "x86_64"
            "x86" -> "x86"
            else -> null
        }
    }

    private fun fetchReleases(context: Context, client: OkHttpClient): List<Release> {
        val cache = File(context.cacheDir, "update/releases.json")
        val cached = runCatching {
            if (cache.length() > MAX_RELEASES_BYTES + 32 * 1024) return@runCatching null
            JSONObject(cache.readText())
        }.getOrNull()
        val request = Request.Builder().url(RELEASES_API)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", USER_AGENT)
            .apply { cached?.optString("etag")?.takeIf { it.isNotEmpty() }?.let { header("If-None-Match", it) } }
            .build()
        val body = client.newCall(request).execute().use { response ->
            when {
                response.code == 304 && cached != null -> cached.getString("body")
                response.isSuccessful -> response.body?.byteStream()?.let { String(readLimited(it, MAX_RELEASES_BYTES)) }.orEmpty().also { body ->
                    response.header("ETag")?.let { etag -> saveCache(cache, etag, body) }
                }
                else -> {
                    val message = runCatching {
                        JSONObject(response.body?.byteStream()?.let { String(readLimited(it, MAX_ERROR_BYTES)) }.orEmpty())
                            .optString("message")
                    }
                        .getOrNull().orEmpty()
                    throw IOException("GitHub: HTTP ${response.code} $message".trim())
                }
            }
        }
        return parseReleases(JSONArray(body))
    }

    private fun saveCache(cache: File, etag: String, body: String) {
        runCatching {
            cache.parentFile?.mkdirs()
            val temp = File(cache.path + ".tmp")
            temp.writeText(JSONObject().put("etag", etag).put("body", body).toString())
            if (!temp.renameTo(cache)) temp.delete()
        }
    }

    private fun parseReleases(array: JSONArray): List<Release> {
        val releases = ArrayList<Release>()
        for (i in 0 until array.length()) {
            val json = array.optJSONObject(i) ?: continue
            if (json.optBoolean("draft")) continue
            val assetsJson = json.optJSONArray("assets") ?: JSONArray()
            val assets = (0 until assetsJson.length()).mapNotNull { j ->
                val asset = assetsJson.optJSONObject(j) ?: return@mapNotNull null
                Asset(asset.optString("name"), asset.optLong("size"), asset.optString("browser_download_url"))
            }
            releases += Release(
                json.optString("tag_name"),
                json.optString("html_url").ifEmpty { RELEASES_PAGE },
                json.optString("body"),
                json.optBoolean("prerelease"),
                assets,
            )
        }
        return releases
    }

    private fun fetchManifest(client: OkHttpClient, asset: Asset): JSONObject {
        val url = asset.url.toHttpUrlOrNull()
        if (url?.isHttps != true || url.host != "github.com") throw IOException("Update manifest URL is not trusted")
        val request = Request.Builder().url(asset.url).header("User-Agent", USER_AGENT).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val stream = response.body?.byteStream() ?: throw IOException("empty response")
            return JSONObject(String(readLimited(stream, MAX_MANIFEST_BYTES)))
        }
    }

    private fun readLimited(input: InputStream, max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            out.write(buffer, 0, n)
            if (out.size() > max) throw IOException("manifest larger than $max bytes")
        }
        return out.toByteArray()
    }
}
