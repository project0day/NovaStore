package com.novastore.app.core.downloader.api

/**
 * Re-resolves download links that expire (Google Play delivery URLs are
 * short-lived and single-use). The engine asks for fresh links before it
 * resumes or retries such a download, so a task paused for hours — or
 * restored after the process was killed — never fails on a stale URL.
 */
interface DownloadLinkRefresher {
    /** Fresh base URL + splits, or null when no fresh links can be obtained. */
    suspend fun refresh(packageName: String, versionCode: Long, source: String): RefreshedLinks?
}

data class RefreshedLinks(
    val url: String,
    val fileName: String,
    val splits: List<DownloadSplit>,
)
