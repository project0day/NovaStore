package com.novastore.app.core.model

/**
 * Turns the English error texts produced deep in the stack (typed errors,
 * HTTP failures, installer statuses) into the user's language. The
 * translator itself lives in the UI layer (it needs string resources) and
 * is installed once at app start; untranslatable texts pass through as-is.
 */
object UserMessages {
    @Volatile
    var translator: ((String) -> String)? = null

    fun localize(text: String?): String {
        if (text.isNullOrBlank()) return text.orEmpty()
        return runCatching { translator?.invoke(text) }.getOrNull() ?: text
    }
}
