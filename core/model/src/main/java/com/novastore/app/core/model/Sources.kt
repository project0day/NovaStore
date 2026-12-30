package com.novastore.app.core.model

/**
 * Canonical source identifiers used across the catalog, update engine and
 * download/install pipeline.
 */

/** Google Play, resolved through the vendored GPlayApi module. */
const val SOURCE_PLAY = "play"

/** The built-in F-Droid repository (id used in the catalog database). */
const val SOURCE_FDROID = "fdroid"

/** Installer package reported by PackageManager for apps installed from Google Play. */
const val PLAY_INSTALLER_PACKAGE = "com.android.vending"

/**
 * Nova Web Catalog — public play.google.com store pages read without any
 * account or server. Provides search, details and screenshots anonymously.
 */
const val SOURCE_PLAY_WEB = "play"

/**
 * Nova community mirror — APKPure, used as an account-less fallback for
 * versions and downloads when no Google Play session is signed in.
 */
const val SOURCE_APKPURE = "apkpure"

/**
 * Nova community mirror — APKCombo (same catalog family, different domain;
 * serves a different edge network and survives some blocks). Second stage
 * of the account-less mirror chain.
 */
const val SOURCE_APKCOMBO = "apkcombo"

/**
 * Uptodown — its catalog API (the one its Android app uses): version info
 * and direct download links, no web pages and no browser checks.
 */
const val SOURCE_UPTODOWN = "uptodown"

/**
 * APKMirror — versions from its update-checker API; the file is fetched in
 * Nova's in-app APKMirror window (its download pages need a real browser).
 */
const val SOURCE_APKMIRROR = "apkmirror"

/**
 * Nova GitHub catalog — release-tracked repositories whose APK assets are
 * installed straight from GitHub Releases.
 */
const val SOURCE_GITHUB = "github"

/**
 * Nova GitLab catalog — release-tracked projects whose APK assets are
 * installed straight from GitLab Releases.
 */
const val SOURCE_GITLAB = "gitlab"

/**
 * Nova Codeberg catalog — release-tracked repositories on codeberg.org
 * (Forgejo), installed straight from their release assets.
 */
const val SOURCE_CODEBERG = "codeberg"

/** Sources whose builds come from a project's release page, not a repository index. */
val RELEASE_SOURCES: Set<String> = setOf(SOURCE_GITHUB, SOURCE_GITLAB, SOURCE_CODEBERG)

/**
 * Catalog keys of release-page apps: `github.owner.repo`, `gitlab.<id>.<path>`,
 * `codeberg.owner.repo`. Their real package is only known from the APK.
 */
fun isReleaseCatalogKey(packageName: String): Boolean =
    packageName.startsWith("github.") || packageName.startsWith("gitlab.") || packageName.startsWith("codeberg.")

/** Account-less download mirrors (their builds come from Play, served by a third party). */
val MIRROR_SOURCES: Set<String> = setOf(SOURCE_APKPURE, SOURCE_APKCOMBO, SOURCE_UPTODOWN, SOURCE_APKMIRROR)

fun isMirrorSource(source: String?): Boolean = source != null && source in MIRROR_SOURCES

/**
 * The build to offer: the newest one, except that a one-tap download
 * (APKPure, Uptodown, …) beats a newer APKMirror build whenever it is an
 * update too. APKMirror's in-app window is for apps nobody else carries.
 */
fun preferDirectDownload(versions: List<AppVersion>, installedCode: Long?): AppVersion? {
    val newest = versions.maxByOrNull { it.versionCode } ?: return null
    if (newest.source != SOURCE_APKMIRROR) return newest
    return versions
        .filter { it.source != SOURCE_APKMIRROR && (installedCode == null || it.versionCode > installedCode) }
        .maxByOrNull { it.versionCode }
        ?: newest
}

/**
 * APKMirror is the last resort: its builds are dropped whenever APKPure,
 * Uptodown or another one-tap source carries the app at all — even with an
 * older build (they catch up within a day or two, without the in-app window).
 */
fun withoutApkMirrorWhenDirect(versions: List<AppVersion>): List<AppVersion> =
    if (versions.any { it.source != SOURCE_APKMIRROR }) versions.filter { it.source != SOURCE_APKMIRROR } else versions
