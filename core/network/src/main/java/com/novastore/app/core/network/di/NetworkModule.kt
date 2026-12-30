package com.novastore.app.core.network.di

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.novastore.app.core.common.DispatcherProvider
import com.novastore.app.core.network.fdroid.FdroidIndexClient
import com.novastore.app.core.network.monitor.NetworkStatusMonitor
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient

@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {

    @Provides
    @Singleton
    fun provideJson(): Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private fun isApkMirror(host: String) = host == "apkmirror.com" || host.endsWith(".apkmirror.com")

    @Volatile private var cachedWebAgent: String? = null

    private fun webViewAgent(context: Context): String =
        cachedWebAgent ?: runCatching { android.webkit.WebSettings.getDefaultUserAgent(context) }
            .getOrDefault("Mozilla/5.0 (Linux; Android ${android.os.Build.VERSION.RELEASE}) Mobile")
            .also { cachedWebAgent = it }

    @Provides
    @Singleton
    fun provideOkHttpClient(@ApplicationContext context: Context): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .addInterceptor { chain ->
            // Some repository hosts and CDNs reject requests without a User-Agent.
            // Uptodown's file servers answer Android app clients only.
            val request = chain.request()
            val host = request.url.host
            val agent = when {
                request.header("User-Agent") != null -> request.header("User-Agent")!!
                host.startsWith("dw.uptodown.") || host.endsWith(".uptodown.net") ->
                    "Dalvik/2.1.0 (Linux; U; Android ${android.os.Build.VERSION.RELEASE}; " +
                        "${android.os.Build.MODEL} Build/${android.os.Build.ID})"
                isApkMirror(host) -> webViewAgent(context)
                else -> "NovaStore/1.0 (Android; F-Droid compatible client)"
            }
            val builder = request.newBuilder().header("User-Agent", agent)
            // A file caught in the in-app APKMirror window is fetched with
            // that window's session, exactly as the browser would.
            if (isApkMirror(host) && request.header("Cookie") == null) {
                runCatching { android.webkit.CookieManager.getInstance().getCookie(request.url.toString()) }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?.let { builder.header("Cookie", it) }
            }
            chain.proceed(builder.build())
        }
        .build()

    @Provides
    @Singleton
    fun provideFdroidIndexClient(
        okHttpClient: OkHttpClient,
        dispatcherProvider: DispatcherProvider,
    ): FdroidIndexClient = FdroidIndexClient(okHttpClient, dispatcherProvider)

    @Provides
    @Singleton
    fun provideNetworkStatusMonitor(@ApplicationContext context: Context): NetworkStatusMonitor =
        NetworkStatusMonitor(context)
}
