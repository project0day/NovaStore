package com.novastore.app.domain.repository

import com.novastore.app.core.model.AppVersion
import com.novastore.app.core.model.InstalledApp

/**
 * Links installed apps to the release page they are published on (GitHub,
 * GitLab, Codeberg), so their new releases arrive as updates.
 *
 * A link is made when Nova installs an app from a release page, when the
 * user opens a repository link, or automatically when a repository index
 * (F-Droid, IzzyOnDroid…) names the app's source repository.
 */
interface ReleaseTrackingRepository {

    /** How an installed package is linked to a release page. */
    data class Link(
        val packageName: String,
        /** Catalog key of the release app: `github.owner.repo`, `gitlab.<id>.<path>`, `codeberg.owner.repo`. */
        val catalogKey: String,
        /** Source id (github / gitlab / codeberg). */
        val source: String,
        /** Human readable project: "owner/repo". */
        val project: String,
        /** true = made by the user or a Nova install; false = found automatically. */
        val explicit: Boolean,
    )

    /** Remembers that [packageName] is published at [catalogKey]. */
    suspend fun track(packageName: String, catalogKey: String)

    /** Stops following releases for [packageName] (also blocks automatic re-linking). */
    suspend fun untrack(packageName: String)

    /** The release builds of this link were signed with another key: never offered again. */
    suspend fun markForeign(packageName: String)

    /** Explicit links, by package. */
    suspend fun links(): Map<String, Link>

    /** The link for [packageName], explicit or found automatically. */
    suspend fun linkFor(packageName: String): Link?

    /** The installed package an explicit link points to for [catalogKey], if any. */
    suspend fun packageFor(catalogKey: String): String?

    /**
     * Links for [installed] apps: every explicit link, plus automatic ones
     * found from repository metadata for [candidatesForDiscovery].
     */
    suspend fun resolveLinks(
        installed: List<InstalledApp>,
        candidatesForDiscovery: Set<String>,
    ): List<Link>

    /** Release builds offered as updates for [link] (stable releases first). */
    suspend fun updateVersions(link: Link): List<AppVersion>
}
