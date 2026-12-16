package com.novastore.app.domain.usecase

import com.novastore.app.core.downloader.api.DownloadLinkRefresher
import com.novastore.app.core.downloader.api.DownloadSplit
import com.novastore.app.core.downloader.api.RefreshedLinks
import com.novastore.app.core.model.SOURCE_PLAY
import com.novastore.app.domain.repository.PlayStoreRepository
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject

/** Requests a fresh Google Play delivery for a resumed or retried download. */
class PlayLinkRefresher @Inject constructor(
    private val playStoreRepository: PlayStoreRepository,
) : DownloadLinkRefresher {
    override suspend fun refresh(packageName: String, versionCode: Long, source: String): RefreshedLinks? {
        if (source != SOURCE_PLAY) return null
        val files = runCatching { playStoreRepository.purchaseDownloadFiles(packageName, versionCode) }
            .getOrNull() ?: return null
        val base = files.firstOrNull { !it.isSplit } ?: return null
        return RefreshedLinks(
            url = base.url,
            fileName = base.name.ifBlank { "${packageName}_$versionCode.apk" },
            splits = files.filter { it.isSplit }
                .map { DownloadSplit(name = it.name, url = it.url, size = it.sizeBytes.takeIf { s -> s > 0 }) },
        )
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class LinkRefresherModule {
    @Binds
    abstract fun bindLinkRefresher(impl: PlayLinkRefresher): DownloadLinkRefresher
}
