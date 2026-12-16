package com.novastore.app.core.installer

import com.novastore.app.core.common.AppResult
import com.novastore.app.core.model.InstallationMode
import com.novastore.app.core.model.NovaError
import com.novastore.app.core.model.RootAccessState
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Chooses the installation strategy for the user's configured mode.
 *
 * AUTOMATIC: root when actually available, then Shizuku when running and
 * allowed (both silent), otherwise standard.
 * ROOT / SHIZUKU (explicit): never silently fall back — unavailability is
 * an error with a clear reason (prompt #35).
 */
@Singleton
class InstallationStrategyResolver @Inject constructor(
    private val standard: StandardInstallationStrategy,
    private val root: RootInstallationStrategy,
    private val managed: ManagedDeviceInstallationStrategy,
    private val shizuku: ShizukuInstallationStrategy,
    private val rootAccessProvider: RootAccessProvider,
) {
    suspend fun resolve(mode: InstallationMode): AppResult<InstallationStrategy> = when (mode) {
        InstallationMode.STANDARD -> AppResult.success(standard)

        InstallationMode.ROOT -> {
            if (root.isAvailable()) {
                AppResult.success(root)
            } else {
                // Explicit ROOT mode never silently falls back to standard.
                AppResult.failure(NovaError.RootUnavailable)
            }
        }

        // Shizuku stopped (reboot) or removed: the standard installer still
        // works — with Android's own confirmation, so nothing is bypassed.
        InstallationMode.SHIZUKU -> {
            if (shizuku.isAvailable()) AppResult.success(shizuku) else AppResult.success(standard)
        }

        // Device Owner is an enterprise-only setup; on a normal phone the
        // standard installer (with Android's confirmation) takes over
        // instead of refusing every install.
        InstallationMode.MANAGED -> {
            if (managed.isAvailable()) AppResult.success(managed) else AppResult.success(standard)
        }

        InstallationMode.AUTOMATIC -> when {
            // Only an already-granted root is used silently here; probing `su`
            // would pop a root prompt on every install.
            rootAccessProvider.currentState() == RootAccessState.AUTHORIZED -> AppResult.success(root)
            shizuku.isAvailable() -> AppResult.success(shizuku)
            root.isAvailable() -> AppResult.success(root)
            else -> AppResult.success(standard)
        }
    }
}
