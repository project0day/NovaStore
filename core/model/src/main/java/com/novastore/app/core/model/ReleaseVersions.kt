package com.novastore.app.core.model

/**
 * Release pages name versions by tag ("v1.4.2", "release-1.4.2",
 * "1.4.2-fdroid"), never by versionCode. Two names are compared by their
 * leading numeric part only, so decorations on either side do not matter.
 */
object ReleaseVersions {

    private val NUMERIC = Regex("""\d+(?:\.\d+)*""")

    /** "release-v1.4.2-beta" → "1.4.2"; null when the name has no number. */
    fun core(name: String?): String? = name?.let { NUMERIC.find(it)?.value }

    /**
     * true = [tag] is a newer release than [installedName]; false = same or
     * older; null = cannot tell (a name without numbers).
     */
    fun isNewer(installedName: String?, tag: String?): Boolean? {
        val current = core(installedName) ?: return null
        val offered = core(tag) ?: return null
        return VersionComparator.compareVersionNames(current, offered) < 0
    }
}
