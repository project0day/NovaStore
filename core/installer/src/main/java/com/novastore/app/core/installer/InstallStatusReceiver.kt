package com.novastore.app.core.installer

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * Receives the PackageInstaller status callback for sessions committed by
 * the standard and managed strategies. PENDING_USER_ACTION forwards the
 * system confirmation dialog to the user (never bypassed): directly in the
 * foreground, as a per-app "tap to install" notification in the background.
 */
@AndroidEntryPoint
class InstallStatusReceiver : BroadcastReceiver() {

    @Inject
    lateinit var sessionDelegate: PackageInstallerSessionDelegate

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_INSTALL_DISMISSED -> {
                val sessionId = intent.getIntExtra(EXTRA_SESSION_ID, -1)
                if (sessionId != -1) sessionDelegate.onNotificationDismissed(sessionId)
                return
            }
            ACTION_INSTALL_STATUS -> Unit
            else -> return
        }

        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)

        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirmIntent: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_INTENT)
            }
            sessionDelegate.onUserActionRequired(sessionId, confirmIntent)
        } else {
            sessionDelegate.onSessionStatus(sessionId, status, message)
        }
    }
}
