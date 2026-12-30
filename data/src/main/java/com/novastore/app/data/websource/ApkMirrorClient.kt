package com.novastore.app.data.websource

import android.content.res.Resources
import android.os.Build
import android.util.Base64
import android.util.Log
import com.novastore.app.core.common.DispatcherProvider
import com.novastore.app.core.model.AppVersion
import com.novastore.app.core.model.ArtifactType
import com.novastore.app.core.model.SOURCE_APKMIRROR
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * APKMirror through the catalog API it offers to update checkers
 * (wp-json/apkm/v1/app_exists): one request answers many packages with the
 * latest release and every variant of it (ABIs, screen densities, minimum
 * Android version, signing certificate).
 *
 * APKMirror keeps its download pages behind a browser check, so the file
 * itself is fetched in Nova's in-app APKMirror window (a real browser the
 * user sees); this client only finds the right variant and its page.
 */
@Singleton
class ApkMirrorClient @Inject constructor(
    baseClient: OkHttpClient,
    private val dispatcherProvider: DispatcherProvider,
) {

    private data class Entry(
        val version: AppVersion?,
        /** Absolute address of the chosen variant's download page. */
        val page: String?,
        val fetchedAt: Long,
    )

    private val http: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val cache = ConcurrentHashMap<String, Entry>()

    /** Latest build of [packageName] on APKMirror that fits this phone, or empty. */
    suspend fun versions(packageName: String): List<AppVersion> =
        versionsFor(listOf(packageName))[packageName].orEmpty()

    /** Bulk lookup used by the update scan: one request per [BATCH] packages. */
    suspend fun versionsFor(packageNames: Collection<String>): Map<String, List<AppVersion>> =
        withContext(dispatcherProvider.io) {
            val now = System.currentTimeMillis()
            val wanted = packageNames.distinct()
            val stale = wanted.filter { pkg ->
                val hit = cache[pkg] ?: return@filter true
                now - hit.fetchedAt > if (hit.version == null) MISSING_TTL else LATEST_TTL
            }
            stale.chunked(BATCH).forEach { chunk -> runCatching { lookup(chunk, now) } }
            wanted.mapNotNull { pkg -> cache[pkg]?.version?.let { pkg to listOf(it) } }.toMap()
        }

    /**
     * The download page of [versionCode] for this phone, opened by the
     * in-app APKMirror window. Null when APKMirror has no fitting build.
     */
    suspend fun downloadPage(packageName: String, versionCode: Long): String? {
        versions(packageName)
        val entry = cache[packageName] ?: return null
        return entry.page?.takeIf { entry.version?.versionCode == versionCode }
    }

    private fun lookup(packageNames: List<String>, now: Long) {
        val body = JSONObject()
            .put("pnames", JSONArray(packageNames))
            .put("exclude", JSONArray(listOf("alpha", "beta")))
            .toString()
            .toRequestBody(JSON)
        val request = Request.Builder()
            .url(API)
            .post(body)
            .header("Authorization", AUTH)
            .header("User-Agent", CLIENT_AGENT)
            .header("Accept", "application/json")
            .build()
        val text = http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                Log.w(TAG, "lookup HTTP ${response.code}")
                return
            }
            response.body?.string() ?: return
        }
        val data = JSONObject(text).optJSONArray("data") ?: return
        val answered = HashSet<String>()
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            val pkg = item.optString("pname")
            if (pkg.isBlank()) continue
            answered += pkg
            val chosen = if (item.optBoolean("exists")) pickVariant(item) else null
            if (chosen == null) {
                cache[pkg] = Entry(null, null, now)
                continue
            }
            val (apk, release) = chosen
            val code = apk.optString("version_code").toLongOrNull()
            if (code == null) {
                cache[pkg] = Entry(null, null, now)
                continue
            }
            val bundle = apk.optJSONArray("download_types")?.let { types ->
                (0 until types.length()).any { types.optString(it).contains("bundle", true) || types.optString(it).contains("apkm", true) }
            } ?: false
            val page = SITE + apk.optString("link")
            val version = AppVersion(
                packageName = pkg,
                versionCode = code,
                versionName = release?.optString("version")?.takeIf { it.isNotBlank() },
                source = SOURCE_APKMIRROR,
                size = null,
                downloadUrl = page,
                sha256 = null,
                minSdk = apk.optString("minapi").toIntOrNull(),
                targetSdk = null,
                addedAt = null,
                artifactType = if (bundle) ArtifactType.APK_SET else ArtifactType.APK,
                nativeCode = apk.optJSONArray("arches").strings(),
            )
            cache[pkg] = Entry(version, page, now)
            Log.i(TAG, "$pkg: ${version.versionName} ($code) ${apk.optString("description")}")
        }
        packageNames.filter { it !in answered }.forEach { cache[it] = Entry(null, null, now) }
    }

    /**
     * The variant of the latest release that installs here: Android version
     * first, then CPU architecture (required when the build has native
     * code), then the plain APK over a bundle, the screen density closest to
     * this phone, and the most specific build.
     */
    private fun pickVariant(item: JSONObject): Pair<JSONObject, JSONObject?>? {
        val apks = item.optJSONArray("apks") ?: return null
        val sdk = Build.VERSION.SDK_INT
        val abis = Build.SUPPORTED_ABIS.toList()
        val density = Resources.getSystem().displayMetrics.densityDpi
        val fitting = (0 until apks.length()).mapNotNull { apks.optJSONObject(it) }.filter { apk ->
            val min = apk.optString("minapi").toIntOrNull() ?: 0
            val arches = apk.optJSONArray("arches").strings().map { it.lowercase() }
            min <= sdk && (arches.isEmpty() || arches.any { it == "noarch" || it == "universal" || it in abis })
        }
        val best = fitting.maxWithOrNull(
            compareBy<JSONObject>(
                { apk -> apk.optString("version_code").toLongOrNull() ?: 0L },
                { apk -> if (apk.optJSONArray("download_types").strings().any { it.contains("bundle", true) || it.contains("apkm", true) }) 0 else 1 },
                { apk -> if (apk.optJSONArray("arches").strings().contains(abis.firstOrNull())) 1 else 0 },
                { apk -> densityScore(apk.optJSONArray("dpis").strings(), density) },
                { apk -> -apk.optJSONArray("arches").strings().size },
            ),
        ) ?: return null
        return best to item.optJSONObject("release")
    }

    private fun densityScore(dpis: List<String>, density: Int): Int {
        if (dpis.isEmpty() || dpis.any { it.equals("nodpi", true) }) return 2
        val values = dpis.mapNotNull { it.toIntOrNull() }
        return if (values.any { it >= density }) 1 else 0
    }

    private fun JSONArray?.strings(): List<String> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optString(it).takeIf(String::isNotBlank) }

    companion object {
        private const val TAG = "NovaApkMirror"
        const val SITE = "https://www.apkmirror.com"
        private const val API = "$SITE/wp-json/apkm/v1/app_exists/"

        /** Public update-checker credentials of APKMirror's catalog API. */
        private val AUTH = "Basic " + Base64.encodeToString(
            "api-apkupdater:rm5rcfruUjKy04sMpyMPJXW8".toByteArray(),
            Base64.NO_WRAP,
        )
        private const val CLIENT_AGENT = "APKUpdater-v3.0.3"
        private val JSON = "application/json; charset=utf-8".toMediaType()

        private const val BATCH = 50
        private const val LATEST_TTL = 60 * 60 * 1000L
        private const val MISSING_TTL = 6 * 60 * 60 * 1000L
    }
}
