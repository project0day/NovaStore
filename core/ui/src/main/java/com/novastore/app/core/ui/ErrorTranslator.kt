package com.novastore.app.core.ui

import android.content.Context
import com.novastore.app.core.model.UserMessages

/**
 * Translates the English error texts of the data / install layers into the
 * app language: exact known messages first, then patterns for messages
 * with variable parts (HTTP codes, host names, app names). Anything not
 * recognised is shown unchanged.
 */
object ErrorTranslator {

    private val exact: Map<String, Int> = mapOf(
        "A network error occurred. Check your connection and try again." to R.string.err_network,
        "The repository could not be read." to R.string.err_repository,
        "The source returned incomplete metadata." to R.string.err_metadata,
        "The downloaded file failed checksum verification. The download was corrupted or tampered with; installation is blocked." to R.string.err_checksum,
        "The signing certificate does not match the installed version. Automatic update was blocked for security." to R.string.err_signature,
        "The downloaded file is not a valid Android package." to R.string.err_invalid_package,
        "This application is not compatible with your device." to R.string.err_incompatible,
        "Not enough free storage to download or install this update." to R.string.err_storage,
        "The download failed." to R.string.err_download_failed,
        "The download was cancelled." to R.string.err_download_cancelled,
        "Download cancelled" to R.string.err_download_cancelled,
        "Device profile saved — Google Play uses it right away." to R.string.msg_profile_saved,
        "Root access granted." to R.string.msg_root_granted,
        "No su binary found — this device is not rooted (or root is hidden from Nova Store)." to R.string.msg_no_root,
        "Repository added." to R.string.msg_repo_added,
        "Repositories updated." to R.string.msg_repos_updated,
        "Download link expired. Tap Retry to request a fresh one." to R.string.err_link_expired,
        "Google Play sign-in failed." to R.string.err_account,
        "Installation failed." to R.string.err_install_failed,
        "A required permission is missing. Enable \"Install unknown apps\" for Nova Store in system settings." to R.string.err_permission,
        "Root mode is enabled, but this device does not provide root access." to R.string.err_root_unavailable,
        "Root permission was denied by the root management app." to R.string.err_root_denied,
        "Root permission is no longer available. The privileged operation was stopped." to R.string.err_root_revoked,
        "Android requires your confirmation to continue installation." to R.string.err_user_action,
        "The operation timed out." to R.string.err_timeout,
        "An unexpected error occurred." to R.string.err_unknown,
        "The download task was not found." to R.string.err_download_failed,
        "Installation reported success but the installed version does not match." to R.string.err_installed_mismatch,
        "The selected installation backend is not available on this device." to R.string.err_backend_unavailable,
        "Shizuku is not running or Nova Store is not allowed in Shizuku." to R.string.err_shizuku,
        "Managed installation requires Device Owner mode; Nova Store is not the device owner." to R.string.err_backend_unavailable,
        "Google Play returned no download files (app may be paid or unavailable)." to R.string.err_play_no_files,
        "Google Play returned no download URL for the base APK." to R.string.err_play_no_files,
        "This app is paid on Google Play and no free mirror carries it." to R.string.err_paid,
        "The downloaded artifact declares a different version than expected." to R.string.err_version_mismatch,
        "The downloaded bundle declares a different version than expected." to R.string.err_version_mismatch,
        "An update scan is already running." to R.string.err_scan_running,
        "The same or a newer version of this app is already installed." to R.string.err_release_not_newer,
        "The release is not newer than the installed version." to R.string.err_release_not_newer,
        "All repositories are disabled. Enable at least one in Settings." to R.string.err_repos_disabled,
        "Downloaded file is empty" to R.string.err_empty_file,
        "Downloaded file is not a valid package (no ZIP header)" to R.string.err_not_package,
        "Could not finalize the downloaded file" to R.string.err_finalize,
        "Empty response body" to R.string.err_empty_file,
        "Repository URLs must use HTTPS." to R.string.err_https,
        "Unknown repository." to R.string.err_repository,
        "This app cannot be launched." to R.string.err_cannot_launch,
        "Email and password are required." to R.string.err_email_password,
        // PackageInstaller statuses (installer detail texts).
        "Installation was cancelled" to R.string.err_install_cancelled,
        "Installation was blocked by the system or a policy" to R.string.err_install_blocked,
        "The update is signed with a different key than the installed app, or conflicts with it" to R.string.err_install_conflict,
        "The app is not compatible with this device" to R.string.err_incompatible,
        "The APK is invalid or corrupted" to R.string.err_invalid_package,
        "Not enough storage space" to R.string.err_storage,
    )

    /** Pattern → resource; group 1 (when present) fills %1$s. */
    private val patterns: List<Pair<Regex, Int>> = listOf(
        Regex("^HTTP (\\d+)$") to R.string.err_http,
        Regex("^Split .+: HTTP (\\d+)$") to R.string.err_http,
        Regex("^.+ returned HTTP (\\d+)\\.$") to R.string.err_http,
        Regex("^Split .+ is not a valid APK.*") to R.string.err_not_package,
        Regex("^Split .+ is empty$|^Split .+: empty body$|^.+ returned an empty response\\.$") to R.string.err_empty_file,
        Regex("^Could not finalize split .*") to R.string.err_finalize,
        Regex("^Server returned a web page.*") to R.string.err_web_page,
        Regex("^Connection closed early.*") to R.string.err_connection_closed,
        Regex("^Downloaded size mismatch.*") to R.string.err_connection_closed,
        Regex("^Could not reach Google.*") to R.string.err_google_unreachable,
        Regex("^Could not reach (\\S+) \\(.*") to R.string.err_unreachable,
        Regex(".*MissingDroidguard.*", RegexOption.DOT_MATCHES_ALL) to R.string.err_google_droidguard,
        Regex("^APKMirror build:.*", RegexOption.DOT_MATCHES_ALL) to R.string.err_apkmirror_open_page,
        Regex("^Google (rejected|did not accept|declined).*") to R.string.err_google_login,
        Regex("^Google Play (download could not be prepared|delivery failed).*") to R.string.err_play_delivery,
        Regex("^Google Play could not be reached anonymously.*", RegexOption.DOT_MATCHES_ALL) to R.string.err_play_unreachable,
        Regex("^No Google Play session.*", RegexOption.DOT_MATCHES_ALL) to R.string.err_play_unreachable,
        Regex("^(Google Play and the mirrors|Neither Google Play nor the mirrors|Neither mirror).*", RegexOption.DOT_MATCHES_ALL) to R.string.err_not_delivered,
        Regex("^Installation failed \\(status (-?\\d+)\\).*") to R.string.err_install_status,
        Regex("^Root installation failed.*") to R.string.err_root_failed,
        Regex("^No F-Droid repository index found.*", RegexOption.DOT_MATCHES_ALL) to R.string.err_repository,
        Regex("^The repository index (could not be parsed|contains no installable apps).*", RegexOption.DOT_MATCHES_ALL) to R.string.err_repository,
        Regex("^Updating .+ failed:.*", RegexOption.DOT_MATCHES_ALL) to R.string.err_repository,
    )

    fun install(context: Context) {
        val app = context.applicationContext
        UserMessages.translator = { text -> translate(app, text) }
    }

    private fun translate(context: Context, text: String): String {
        val trimmed = text.trim()
        exact[trimmed]?.let { return context.getString(it) }
        // Installer details: "<reason>: <system message>" — the reason is enough.
        exact[trimmed.substringBefore(": ")]?.let { return context.getString(it) }
        // "Could not load the repository: <reason>"
        if (trimmed.startsWith(REPO_PREFIX)) {
            return context.getString(R.string.err_repo_load, translate(context, trimmed.removePrefix(REPO_PREFIX)))
        }
        for ((regex, res) in patterns) {
            val match = regex.find(trimmed) ?: continue
            val arg = match.groups.drop(1).firstOrNull()?.value.orEmpty()
            return context.getString(res, arg)
        }
        return text
    }

    private const val REPO_PREFIX = "Could not load the repository: "
}
