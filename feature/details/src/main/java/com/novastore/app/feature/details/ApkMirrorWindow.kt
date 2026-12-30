package com.novastore.app.feature.details

import android.annotation.SuppressLint
import android.webkit.URLUtil
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.novastore.app.core.ui.R as UiR
import java.io.ByteArrayInputStream
import kotlinx.coroutines.delay

/**
 * APKMirror's download inside Nova Store. Its pages need a real browser, so
 * a browser runs here, behind a "preparing" card: Nova follows APKMirror's
 * own download links by itself and hands the file to its usual download,
 * signature check and installer. The page is shown only when the site asks
 * the person for a check (or when the automatic path takes too long).
 * Ads and other sites are not loaded at all.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun ApkMirrorWindow(
    pageUrl: String,
    onFile: (url: String, fileName: String, sizeBytes: Long?) -> Unit,
    onClose: () -> Unit,
) {
    var showPage by remember { mutableStateOf(false) }
    var delivered by remember { mutableStateOf(false) }
    val holder = remember { arrayOfNulls<WebView>(1) }
    // Dialog windows do not always receive the system bar insets: take them
    // from the screen underneath, where they are reliable.
    val bars = androidx.compose.foundation.layout.WindowInsets.systemBars
        .asPaddingValues()

    // Follow the download links as soon as they exist: ad-heavy pages may
    // never report "finished".
    LaunchedEffect(pageUrl) {
        var waited = 0
        while (!delivered) {
            delay(POLL_MS)
            waited += POLL_MS.toInt()
            holder[0]?.evaluateJavascript(ADVANCE_SCRIPT) { result ->
                if (result?.contains("check") == true) showPage = true
            }
            if (waited >= REVEAL_AFTER_MS) showPage = true
        }
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize().padding(bars)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Start,
                ) {
                    IconButton(onClick = onClose) {
                        Icon(Icons.Filled.Close, contentDescription = stringResource(UiR.string.apkmirror_window_close))
                    }
                    Spacer(Modifier.width(4.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = stringResource(UiR.string.apkmirror_window_title),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = stringResource(
                                if (showPage) UiR.string.apkmirror_window_hint else UiR.string.apkmirror_window_preparing,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Box(Modifier.fillMaxSize()) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { context ->
                            WebView(context).apply {
                                holder[0] = this
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                android.webkit.CookieManager.getInstance().setAcceptCookie(true)
                                webViewClient = object : WebViewClient() {
                                    // The file itself is served through a redirect to APKMirror's
                                    // storage host: redirects are followed, taps on outside links are not.
                                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                                        !request.isRedirect && !isAllowed(request.url.host.orEmpty())

                                    override fun shouldInterceptRequest(
                                        view: WebView,
                                        request: WebResourceRequest,
                                    ): WebResourceResponse? =
                                        if (request.isForMainFrame || isAllowed(request.url.host.orEmpty())) {
                                            null
                                        } else {
                                            WebResourceResponse(
                                                "text/plain",
                                                "utf-8",
                                                204,
                                                "No Content",
                                                emptyMap(),
                                                ByteArrayInputStream(ByteArray(0)),
                                            )
                                        }
                                }
                                setDownloadListener { url, _, contentDisposition, mimeType, length ->
                                    if (delivered) return@setDownloadListener
                                    delivered = true
                                    android.util.Log.i("NovaApkMirror", "file handed over: ${android.net.Uri.parse(url).host} ($length bytes)")
                                    val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
                                    onFile(url, name, length.takeIf { it > 0 })
                                }
                                loadUrl(pageUrl)
                            }
                        },
                        onRelease = {
                            holder[0] = null
                            it.stopLoading()
                            it.destroy()
                        },
                    )
                    if (!showPage) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.surface)
                                .padding(32.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            CircularProgressIndicator(Modifier.size(48.dp))
                            Spacer(Modifier.height(20.dp))
                            Text(
                                text = stringResource(UiR.string.apkmirror_window_preparing),
                                style = MaterialTheme.typography.bodyLarge,
                                textAlign = TextAlign.Center,
                            )
                            Spacer(Modifier.height(12.dp))
                            TextButton(onClick = { showPage = true }) {
                                Text(stringResource(UiR.string.apkmirror_window_show_page))
                            }
                        }
                    }
                }
            }
        }
    }
}

/** APKMirror itself and Cloudflare's human check; nothing else is loaded. */
private fun isAllowed(host: String): Boolean =
    host == "apkmirror.com" || host.endsWith(".apkmirror.com") ||
        host == "challenges.cloudflare.com"

private const val POLL_MS = 800L
private const val REVEAL_AFTER_MS = 25_000

/**
 * Opens APKMirror's next download link on the current page. Returns
 * "check" while the site shows its human check, "go" after following a
 * link, "wait" otherwise.
 */
private const val ADVANCE_SCRIPT = """
(function () {
  if (/just a moment|attention required/i.test(document.title)
      || document.querySelector('#challenge-form, #challenge-stage, iframe[src*="challenges.cloudflare.com"]')) return 'check';
  if (window.__novaAdvanced) return 'go';
  var next = document.querySelector('a#download-link')
    || document.querySelector('a[href*="download.php"]')
    || document.querySelector('a.downloadButton[href*="/download/"]')
    || document.querySelector('a[href*="/download/?key="]');
  if (next && next.href) { window.__novaAdvanced = true; window.location.href = next.href; return 'go'; }
  return 'wait';
})();
"""
