package com.novastore.app.data.websource

/**
 * Picks the one APK of a release that suits this phone. Releases often ship
 * arm64 / armv7 / x86 / universal (and debug) builds side by side, or
 * several flavors of one project; the newest file is not necessarily one
 * this phone runs.
 */
internal object ReleaseAssets {

    /** ABI → file-name tokens; order matters: "arm64" must not count as "armeabi". */
    private val ABI_MARKS = listOf(
        "arm64-v8a" to listOf("arm64", "aarch64", "armv8"),
        "armeabi-v7a" to listOf("armeabi-v7a", "armeabi", "armv7", "arm32"),
        "x86_64" to listOf("x86_64", "x64", "amd64"),
        "x86" to listOf("x86.", "x86-", "x86_", "-x86", "_x86", "i686"),
    )

    fun isApk(name: String): Boolean = name.lowercase().endsWith(".apk")

    /**
     * Ranks a release APK for this device; null = cannot run here. ABI builds
     * for this CPU beat universal ones, which beat unmarked ones; a file named
     * after the project beats a side flavor; debug / test builds come last.
     */
    fun score(fileName: String, projectName: String? = null): Int? {
        val name = fileName.lowercase()
        if (!name.endsWith(".apk")) return null
        val abis = android.os.Build.SUPPORTED_ABIS.map { it.lowercase() }
        val marks = ABI_MARKS.filter { (_, tokens) -> tokens.any { name.contains(it) } }.map { it.first }
        var score = when {
            marks.isEmpty() -> if (name.contains("universal")) 50 else 40
            marks.any { it in abis } -> 100 - abis.indexOfFirst { it in marks }.coerceAtLeast(0) * 10
            else -> return null
        }
        if (name.contains("debug") || Regex("[-_.]test").containsMatchIn(name)) score -= 30
        val project = projectName?.lowercase()?.filter { it.isLetterOrDigit() }
        if (!project.isNullOrEmpty() && name.filter { it.isLetterOrDigit() }.contains(project)) score += 5
        return score
    }

    /** The best of [names] for this device, or null when none runs here. */
    fun <T> pick(items: List<T>, projectName: String?, nameOf: (T) -> String): T? =
        items.mapNotNull { item -> score(nameOf(item), projectName)?.let { item to it } }
            .maxByOrNull { it.second }?.first
}
