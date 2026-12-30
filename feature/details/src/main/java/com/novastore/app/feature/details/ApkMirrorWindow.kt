package com.novastore.app.feature.details

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.URLUtil
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.novastore.app.core.ui.R as UiR

/**
 * APKMirror's download page inside Nova Store. Its pages need a real
 * browser, so the page opens here, in the app, in front of the user. Nova
 * moves from the variant page to the file page by itself; the
 * moment the page hands over the file, the window closes and Nova's own
 * download, signature check and installer take over.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun ApkMirrorWindow(
    pageUrl: String,
    onFile: (url: String, fileName: String, sizeBytes: Long?) -> Unit,
    onClose: () -> Unit,
) {
    var loading by remember { mutableStateOf(true) }
    var delivered by remember { mutableStateOf(false) }
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize()) {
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
                            text = stringResource(UiR.string.apkmirror_window_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { context ->
                        WebView(context).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            android.webkit.CookieManager.getInstance().setAcceptCookie(true)
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                    // Stay on APKMirror: ads and other sites are not opened.
                                    val host = request.url.host.orEmpty()
                                    return !(host == "apkmirror.com" || host.endsWith(".apkmirror.com"))
                                }

                                override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                                    loading = true
                                }

                                override fun onPageFinished(view: WebView, url: String?) {
                                    loading = false
                                    // Variant page → file page → the file: follow APKMirror's
                                    // own download links, the same ones a tap would open.
                                    view.evaluateJavascript(ADVANCE_SCRIPT, null)
                                }
                            }
                            setDownloadListener { url, _, contentDisposition, mimeType, length ->
                                if (delivered) return@setDownloadListener
                                delivered = true
                                val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
                                onFile(url, name, length.takeIf { it > 0 })
                            }
                            loadUrl(pageUrl)
                        }
                    },
                    onRelease = { it.stopLoading(); it.destroy() },
                )
            }
        }
    }
}

/** Opens APKMirror's next download link on the current page, if it has one. */
private const val ADVANCE_SCRIPT = """
(function () {
  if (window.__novaAdvanced) return;
  var next = document.querySelector('a.downloadButton[href*="/download/"]')
    || document.querySelector('a[href*="download.php"]')
    || document.querySelector('a[rel="nofollow"][href*="/download/?key="]');
  if (next && next.href) { window.__novaAdvanced = true; window.location.href = next.href; }
})();
"""
