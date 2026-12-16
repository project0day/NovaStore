package com.novastore.app.core.common

import java.util.concurrent.atomic.AtomicInteger

/**
 * Whether a Nova Store screen is on top right now, fed by the
 * Application's activity callbacks. More reliable than process importance
 * (which some ROMs report as "foreground service" while a download runs),
 * so notifications never pop up while the user is looking at the store.
 */
object AppVisibility {
    private val resumed = AtomicInteger(0)

    /** True after the first activity callback: [isVisible] is trustworthy. */
    @Volatile
    var tracking: Boolean = false
        private set

    fun onResumed() {
        tracking = true
        resumed.incrementAndGet()
    }

    fun onPaused() {
        tracking = true
        if (resumed.decrementAndGet() < 0) resumed.set(0)
    }

    val isVisible: Boolean get() = resumed.get() > 0
}
