package com.novastore.app.core.installer

import android.app.ActivityManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.graphics.drawable.toBitmap
import com.novastore.app.core.model.PackageInstallationPlan
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** Broadcast action sent when the user swipes away a "tap to install" notification. */
const val ACTION_INSTALL_DISMISSED = "com.novastore.app.INSTALL_DISMISSED"
const val EXTRA_SESSION_ID = "com.novastore.app.extra.SESSION_ID"

/**
 * Per-app installation notifications.
 *
 * Android refuses to open the install confirmation dialog while Nova Store
 * is in the background (minimized). Instead of losing the install, every
 * app that waits for the user gets its OWN heads-up notification; tapping
 * it opens the system dialog for exactly that app. When the install
 * finishes in the background, the same notification turns into
 * "Installed — Open" (or the failure reason).
 */
@Singleton
class InstallNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    /** Label + icon of the app being installed, read from its APK. */
    data class AppLabel(val name: String, val icon: Bitmap?)

    fun isAppInForeground(): Boolean {
        if (com.novastore.app.core.common.AppVisibility.tracking) {
            return com.novastore.app.core.common.AppVisibility.isVisible
        }
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        return info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    /** Reads the label and icon from the plan's base APK (works before installation). */
    fun labelFor(plan: PackageInstallationPlan): AppLabel {
        val pm = context.packageManager
        for (artifact in plan.artifacts) {
            val path = artifact.localPath ?: continue
            if (!File(path).isFile) continue
            val info = runCatching { pm.getPackageArchiveInfo(path, 0) }.getOrNull() ?: continue
            val app = info.applicationInfo ?: continue
            if (info.packageName != plan.packageName) continue
            app.sourceDir = path
            app.publicSourceDir = path
            val name = runCatching { app.loadLabel(pm).toString() }.getOrNull()
            if (name.isNullOrBlank() || name == plan.packageName) continue
            val icon = runCatching { app.loadIcon(pm).toBitmap(ICON_PX, ICON_PX) }.getOrNull()
            return AppLabel(name, icon)
        }
        return installedLabel(plan.packageName) ?: AppLabel(plan.packageName, null)
    }

    private fun installedLabel(packageName: String): AppLabel? = runCatching {
        val pm = context.packageManager
        val app = pm.getApplicationInfo(packageName, 0)
        AppLabel(app.loadLabel(pm).toString(), runCatching { app.loadIcon(pm).toBitmap(ICON_PX, ICON_PX) }.getOrNull())
    }.getOrNull()

    /** "AppName is ready — tap to install". Swiping it away abandons the session. */
    fun showPendingConfirmation(sessionId: Int, packageName: String, label: AppLabel, confirmIntent: Intent) {
        val tap = PendingIntent.getActivity(
            context,
            sessionId,
            confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val dismiss = PendingIntent.getBroadcast(
            context,
            sessionId,
            Intent(context, InstallStatusReceiver::class.java)
                .setAction(ACTION_INSTALL_DISMISSED)
                .putExtra(EXTRA_SESSION_ID, sessionId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_INSTALLATION)
            .setSmallIcon(smallIcon())
            .setLargeIcon(label.icon)
            .setContentTitle(label.name)
            .setContentText(context.getString(R.string.install_ready_text))
            .setContentIntent(tap)
            .setDeleteIntent(dismiss)
            .addAction(0, context.getString(R.string.install_action), tap)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setGroup(GROUP)
            .build()
        post(notificationId(packageName), notification)
    }

    /**
     * True while "Update all" runs: per-app results are folded into one
     * summary notification instead of one "Installed" card per app.
     */
    @Volatile
    var batchActive: Boolean = false

    /** Result of an install that finished while the user was elsewhere. */
    fun showResult(packageName: String, succeeded: Boolean, rawDetail: String?) {
        val detail = rawDetail?.let { com.novastore.app.core.model.UserMessages.localize(it) }
        val manager = NotificationManagerCompat.from(context)
        val id = notificationId(packageName)
        if (batchActive || isAppInForeground()) {
            // The screen already shows the result.
            manager.cancel(id)
            return
        }
        val label = installedLabel(packageName) ?: AppLabel(packageName, null)
        val builder = NotificationCompat.Builder(context, CHANNEL_INSTALLATION)
            .setSmallIcon(smallIcon())
            .setLargeIcon(label.icon)
            .setContentTitle(label.name)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setGroup(GROUP)
        if (succeeded) {
            builder.setContentText(context.getString(R.string.install_done_text))
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setSilent(true)
            context.packageManager.getLaunchIntentForPackage(packageName)?.let { launch ->
                val open = PendingIntent.getActivity(
                    context,
                    id,
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                builder.setContentIntent(open).addAction(0, context.getString(R.string.install_open_action), open)
            }
        } else {
            builder.setContentText(detail ?: context.getString(R.string.install_failed_text))
                .setStyle(NotificationCompat.BigTextStyle().bigText(detail ?: context.getString(R.string.install_failed_text)))
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { launch ->
                builder.setContentIntent(
                    PendingIntent.getActivity(context, id, launch, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE),
                )
            }
        }
        post(id, builder.build())
    }

    fun cancel(packageName: String) {
        runCatching { NotificationManagerCompat.from(context).cancel(notificationId(packageName)) }
    }

    @Suppress("MissingPermission")
    private fun post(id: Int, notification: android.app.Notification) {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        runCatching { manager.notify(id, notification) }
    }

    private fun smallIcon(): Int =
        context.resources.getIdentifier("ic_stat_nova", "drawable", context.packageName)
            .takeIf { it != 0 } ?: android.R.drawable.stat_sys_download_done

    private fun notificationId(packageName: String): Int = ID_BASE + (packageName.hashCode() and 0xFFFFF)

    private companion object {
        /** Created by the app (IMPORTANCE_HIGH → heads-up). */
        const val CHANNEL_INSTALLATION = "installation"
        const val GROUP = "nova_install"
        const val ID_BASE = 0x5000000
        const val ICON_PX = 128
    }
}
