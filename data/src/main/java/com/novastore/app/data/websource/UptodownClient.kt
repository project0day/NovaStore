package com.novastore.app.data.websource

import com.novastore.app.core.common.DispatcherProvider
import com.novastore.app.core.model.AppVersion
import com.novastore.app.core.model.ArtifactType
import com.novastore.app.core.model.SOURCE_UPTODOWN
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Uptodown mirror through the catalog API its own Android app uses
 * (www.uptodown.app/eapi). The website hides downloads behind a browser
 * check; this API answers apps directly:
 *
 *  1. an anonymous session token (signed request, cached until it expires);
 *  2. package name → Uptodown app id;
 *  3. app details → latest version code, store address;
 *  4. the app's version list → file id, version name, APK or XAPK;
 *  5. file id → signed download link on dw.uptodown.com.
 *
 * Only the latest build is offered (that is what installs and updates
 * need). Every failure degrades to "not on Uptodown".
 */
@Singleton
class UptodownClient @Inject constructor(
    baseClient: OkHttpClient,
    private val dispatcherProvider: DispatcherProvider,
) {

    private data class Latest(
        val version: AppVersion,
        val appId: Long,
        val fileId: Long,
        val fetchedAt: Long,
        /** Store sub-domain, e.g. "google-keep". */
        val host: String = "",
    )

    private val http: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val requestGate = Semaphore(4)
    private val tokenMutex = Mutex()

    @Volatile private var token: String? = null
    @Volatile private var tokenExpiresAt: Long = 0

    private val latestCache = ConcurrentHashMap<String, Latest>()
    /** Packages Uptodown does not carry, remembered for a while. */
    private val missing = ConcurrentHashMap<String, Long>()

    // ------------------------------------------------------------------
    // Public API
    // ------------------------------------------------------------------

    /** Latest build of [packageName] on Uptodown, or empty. */
    suspend fun versions(packageName: String): List<AppVersion> =
        withContext(dispatcherProvider.io) {
            listOfNotNull(latest(packageName)?.version)
        }

    /** Bulk lookup used by the update scan — parallel but bounded. */
    suspend fun versionsFor(packageNames: Collection<String>): Map<String, List<AppVersion>> =
        coroutineScope {
            packageNames.distinct().map { pkg ->
                async(dispatcherProvider.io) {
                    requestGate.withPermit { pkg to runCatching { versions(pkg) }.getOrDefault(emptyList()) }
                }
            }.awaitAll()
                .filter { it.second.isNotEmpty() }
                .toMap()
        }

    /** Signed download link for [versionCode] (the latest build), or null. */
    suspend fun resolveDownload(packageName: String, versionCode: Long): ApkPureClient.DownloadSpec? =
        withContext(dispatcherProvider.io) {
            val build = latest(packageName)?.takeIf { it.version.versionCode == versionCode }
                ?: return@withContext null
            val body = api("$API/eapi/apps/${build.appId}/file/${build.fileId}/downloadUrl") ?: return@withContext null
            val url = runCatching {
                val json = JSONObject(body)
                if (json.optInt("success") != 1) null else json.optJSONObject("data")?.optString("downloadURL")
            }.getOrNull()?.takeIf { it.startsWith("https://") } ?: return@withContext null
            val bundle = build.version.artifactType == ArtifactType.APK_SET
            ApkPureClient.DownloadSpec(
                url = url,
                fileName = "$packageName-$versionCode." + if (bundle) "xapk" else "apk",
                sizeBytes = build.version.size,
                isBundle = bundle,
            )
        }

    /** Screenshots from the app's Uptodown page — second backup gallery. */
    suspend fun screenshots(packageName: String): List<String> =
        withContext(dispatcherProvider.io) {
            val host = latest(packageName)?.host?.takeIf { it.isNotBlank() } ?: return@withContext emptyList()
            val page = web("https://$host.en.uptodown.com/android") ?: return@withContext emptyList()
            SCREEN_URL.findAll(page).map { it.value }.distinct().take(12).toList()
        }

    // ------------------------------------------------------------------

    private suspend fun latest(packageName: String): Latest? {
        val now = System.currentTimeMillis()
        latestCache[packageName]?.takeIf { now - it.fetchedAt < LATEST_TTL }?.let { return it }
        missing[packageName]?.takeIf { now - it < MISSING_TTL }?.let { return null }

        val found = lookup(packageName, now)
        android.util.Log.i(
            "NovaUptodown",
            if (found == null) "$packageName: not on Uptodown"
            else "$packageName: ${found.version.versionName} (${found.version.versionCode}, ${found.version.artifactType})",
        )
        if (found == null) {
            missing[packageName] = now
            latestCache.remove(packageName)
        } else {
            latestCache[packageName] = found
            missing.remove(packageName)
        }
        return found
    }

    private suspend fun lookup(packageName: String, now: Long): Latest? {
        // 2. package -> app id
        val idBody = api("$API/eapi/apps/byPackagename/$packageName") ?: return null
        val appId = runCatching { JSONObject(idBody).optJSONObject("data")?.optLong("appID") }.getOrNull()
            ?.takeIf { it > 0 } ?: return null

        // 3. details: latest version code and the store address
        val details = api("$API/eapi/v3/apps/$appId")
            ?.let { runCatching { JSONObject(it).optJSONObject("data") }.getOrNull() } ?: return null
        if (details.optString("packagename").let { it.isNotBlank() && it != packageName }) return null
        val versionCode = details.optString("lastVersionCode").toLongOrNull() ?: return null
        val host = details.optString("urlShare").let { STORE_HOST.find(it)?.groupValues?.get(1) } ?: return null

        // 4. version list (newest first): file id, name, kind
        val list = web("https://$host.en.uptodown.com/android/apps/$appId/versions/1") ?: return null
        val first = runCatching { JSONObject(list).optJSONArray("data")?.optJSONObject(0) }.getOrNull() ?: return null
        val fileId = first.optLong("fileID").takeIf { it > 0 } ?: return null
        val kind = first.optString("kindFile")
        val bundle = kind.equals("xapk", true) || kind.equals("apks", true)

        return Latest(
            version = AppVersion(
                packageName = packageName,
                versionCode = versionCode,
                versionName = first.optString("version").ifBlank { "v$versionCode" },
                source = SOURCE_UPTODOWN,
                size = details.optLong("size").takeIf { it > 0 },
                downloadUrl = "", // signed link resolved at download time
                sha256 = null,
                minSdk = null,
                targetSdk = null,
                addedAt = null,
                artifactType = if (bundle) ArtifactType.APK_SET else ArtifactType.APK,
                signer = null,
                nativeCode = emptyList(),
            ),
            appId = appId,
            fileId = fileId,
            fetchedAt = now,
            host = host,
        )
    }

    // ------------------------------------------------------------------
    // HTTP
    // ------------------------------------------------------------------

    /** Authenticated catalog API call; one retry with a fresh token on 401. */
    private suspend fun api(url: String): String? {
        repeat(2) { attempt ->
            val bearer = sessionToken(forceNew = attempt > 0) ?: return null
            val request = Request.Builder().url(url)
                .header("User-Agent", APP_USER_AGENT)
                .header("Identificador", CLIENT_ID)
                .header("Identificador-Version", CLIENT_VERSION)
                .header("Authorization", "Bearer $bearer")
                .build()
            val result = runCatching {
                http.newCall(request).execute().use { r ->
                    when {
                        r.code == 401 -> RETRY
                        r.isSuccessful -> r.body?.string()
                        else -> null
                    }
                }
            }.getOrNull()
            if (result !== RETRY) return result
        }
        return null
    }

    private fun web(url: String): String? = try {
        http.newCall(
            Request.Builder().url(url)
                .header("User-Agent", APP_USER_AGENT)
                .header("X-Requested-With", "XMLHttpRequest")
                .build(),
        ).execute().use { r -> if (r.isSuccessful) r.body?.string() else null }
    } catch (e: IOException) {
        null
    }

    /** Anonymous session: a signed timestamp gets a token valid for a while. */
    private suspend fun sessionToken(forceNew: Boolean): String? = tokenMutex.withLock {
        val now = System.currentTimeMillis()
        if (!forceNew) token?.takeIf { now < tokenExpiresAt }?.let { return@withLock it }
        val identifier = ByteArray(8).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val unixTime = (now / 1000).toString()
        val mac = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(SIGNING_KEY.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        }
        val signature = mac.doFinal(unixTime.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        val form = FormBody.Builder()
            .add("identifier", identifier)
            .add("id_plataforma", PLATFORM_ANDROID)
            .add("lang", "en")
            .add("unixtime", unixTime)
            .add("hmac", signature)
            .build()
        val request = Request.Builder()
            .url("$API/eapi/auth/token?identifier=$identifier")
            .header("User-Agent", APP_USER_AGENT)
            .header("Identificador", CLIENT_ID)
            .header("Identificador-Version", CLIENT_VERSION)
            .post(form)
            .build()
        val fresh = runCatching {
            http.newCall(request).execute().use { r ->
                if (r.isSuccessful) r.body?.string()?.let { JSONObject(it).optString("token") } else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return@withLock null
        token = fresh
        tokenExpiresAt = jwtExpiry(fresh)?.let { it * 1000 - 60_000 } ?: (now + 10 * 60_000)
        fresh
    }

    private fun jwtExpiry(jwt: String): Long? = runCatching {
        val payload = jwt.split('.')[1]
        val padded = payload + "=".repeat((4 - payload.length % 4) % 4)
        JSONObject(String(java.util.Base64.getUrlDecoder().decode(padded))).optLong("exp").takeIf { it > 0 }
    }.getOrNull()

    companion object {
        private const val API = "https://www.uptodown.app"
        private const val CLIENT_ID = "Uptodown_Android"
        private const val CLIENT_VERSION = "739"
        private const val PLATFORM_ANDROID = "13"
        /** Request-signing key of the Uptodown Android client (public, as used by Obtainium). */
        private const val SIGNING_KEY = "MDGMXUMdvHJBG/vjdFgmqX6LUdy7ecfwvYNd0gyfOCs="
        private const val LATEST_TTL = 60 * 60 * 1000L
        private const val MISSING_TTL = 6 * 60 * 60 * 1000L
        private val RETRY = String(charArrayOf('\u0000'))

        val SCREEN_URL = Regex("""https://img\.(?:utdstc\.com|uptodown\.(?:io|com))/screen/[a-z0-9]{3}/[a-z0-9]{3}/[a-f0-9]{20,}""")

        /** "https://google-keep.uptodown.com/android" -> "google-keep". */
        private val STORE_HOST = Regex("""https?://([a-z0-9-]+)\.uptodown\.com""")

        /**
         * Uptodown's API and file servers answer only Android app clients;
         * the download host rejects other user agents.
         */
        val APP_USER_AGENT: String =
            "Dalvik/2.1.0 (Linux; U; Android ${android.os.Build.VERSION.RELEASE}; " +
                "${android.os.Build.MODEL} Build/${android.os.Build.ID})"

        /** True for Uptodown's download hosts (dw.uptodown.com / .net). */
        fun isDownloadHost(host: String): Boolean =
            host.startsWith("dw.uptodown.") || host.endsWith(".uptodown.net")
    }
}
