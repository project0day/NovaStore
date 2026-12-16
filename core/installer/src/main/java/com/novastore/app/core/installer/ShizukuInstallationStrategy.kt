package com.novastore.app.core.installer

import android.content.Context
import android.content.pm.PackageManager
import com.novastore.app.core.common.DispatcherProvider
import com.novastore.app.core.model.InstallResult
import com.novastore.app.core.model.NovaError
import com.novastore.app.core.model.PackageInstallationPlan
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

/** What Nova Store can do with Shizuku right now. */
enum class ShizukuState {
    /** The Shizuku app is not installed. */
    NOT_INSTALLED,
    /** Installed, but its service is not started. */
    NOT_RUNNING,
    /** Running; Nova Store has not been allowed yet. */
    PERMISSION_REQUIRED,
    /** Running and allowed: silent installs work. */
    READY,
}

/**
 * Shizuku access: state, permission request and shell commands with
 * Shizuku's (adb shell) privileges — enough to install any app silently,
 * without root.
 */
@Singleton
class ShizukuAccess @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val stateFlow = MutableStateFlow(ShizukuState.NOT_INSTALLED)
    val state: StateFlow<ShizukuState> = stateFlow.asStateFlow()

    private var listening = false

    /** Starts following Shizuku's binder and permission changes. */
    fun start() {
        if (listening) return
        listening = true
        runCatching {
            Shizuku.addBinderReceivedListenerSticky { refresh() }
            Shizuku.addBinderDeadListener { refresh() }
            Shizuku.addRequestPermissionResultListener { _, _ -> refresh() }
        }
        refresh()
    }

    fun refresh(): ShizukuState {
        val next = when {
            !isShizukuInstalled() -> ShizukuState.NOT_INSTALLED
            !runCatching { Shizuku.pingBinder() }.getOrDefault(false) -> ShizukuState.NOT_RUNNING
            runCatching { Shizuku.isPreV11() }.getOrDefault(true) -> ShizukuState.NOT_RUNNING
            runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false) ->
                ShizukuState.READY
            else -> ShizukuState.PERMISSION_REQUIRED
        }
        stateFlow.value = next
        return next
    }

    fun isReady(): Boolean = refresh() == ShizukuState.READY

    /** Shows Shizuku's "Allow Nova Store?" dialog. */
    fun requestPermission() {
        if (refresh() == ShizukuState.PERMISSION_REQUIRED) {
            runCatching { Shizuku.requestPermission(REQUEST_CODE) }
        }
    }

    /** Opens the Shizuku app (to start its service). */
    fun launchShizukuApp(): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE) ?: return false
        return runCatching {
            context.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
    }

    private fun isShizukuInstalled(): Boolean = runCatching {
        context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
        true
    }.getOrDefault(false)

    data class ShellResult(val exitCode: Int, val stdout: String, val stderr: String) {
        val isSuccess: Boolean get() = exitCode == 0 && !stdout.contains("Failure")
    }

    /**
     * Runs [command] through `sh -c` with Shizuku's privileges; [stdin] is
     * streamed into the process (app files are private, so APK bytes are
     * piped instead of passing a path the shell user cannot read).
     */
    fun exec(command: String, stdin: File? = null, timeoutSeconds: Long = 300): ShellResult {
        val process = newProcess(arrayOf("sh", "-c", command))
        try {
            process.outputStream.use { out ->
                stdin?.inputStream()?.use { input -> input.copyTo(out, 256 * 1024) }
            }
            val stdout = process.inputStream.bufferedReader().readText()
            val stderr = process.errorStream.bufferedReader().readText()
            // Shizuku's remote process does not support the timed waitFor
            // (it throws): both streams are at EOF here, so the plain wait
            // returns right away.
            val code = process.waitFor()
            val result = ShellResult(code, stdout.trim(), stderr.trim())
            if (!result.isSuccess) {
                android.util.Log.w(TAG, "'$command' → exit=$code out='${result.stdout}' err='${result.stderr}'")
            }
            return result
        } finally {
            runCatching { process.destroy() }
        }
    }

    /** Shizuku API 13 keeps newProcess private; it is still the simplest stable entry point. */
    private fun newProcess(cmd: Array<String>): Process {
        val method = Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java,
        )
        method.isAccessible = true
        return method.invoke(null, cmd, null, null) as Process
    }

    companion object {
        const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val TAG = "NovaShizuku"
        private const val REQUEST_CODE = 7301
    }
}

/**
 * Silent installation through Shizuku (adb-level privileges, no root):
 * `pm install-create` → `pm install-write … -` (APK piped via stdin) per
 * file → `pm install-commit`. No confirmation dialog, also for apps
 * originally installed by Google Play. Nova Store stays the installer of record.
 */
@Singleton
class ShizukuInstallationStrategy @Inject constructor(
    @ApplicationContext private val context: Context,
    private val shizuku: ShizukuAccess,
    private val dispatcherProvider: DispatcherProvider,
    private val notifier: InstallNotifier,
) : InstallationStrategy {

    override suspend fun isAvailable(): Boolean = shizuku.isReady()

    override suspend fun install(plan: PackageInstallationPlan): InstallResult = withContext(dispatcherProvider.io) {
        if (!shizuku.isReady()) {
            return@withContext InstallResult.Failure(
                NovaError.InstallationFailed(detail = "Shizuku is not running or Nova Store is not allowed in Shizuku."),
            )
        }
        val files = plan.artifacts.map { artifact ->
            val file = artifact.localPath?.let(::File)
            if (file == null || !file.isFile || file.length() == 0L) {
                return@withContext InstallResult.Failure(NovaError.InvalidPackage)
            }
            artifact.fileName to file
        }
        val totalSize = files.sumOf { it.second.length() }

        val create = runCatching {
            shizuku.exec("pm install-create -r -i ${context.packageName} --user current -S $totalSize")
        }.getOrElse {
            android.util.Log.w("NovaShizuku", "install-create failed", it)
            return@withContext failure("Shizuku: ${it.message}")
        }
        val sessionId = Regex("\\[(\\d+)]").find(create.stdout)?.groupValues?.get(1)
            ?: return@withContext failure(create.stderr.ifBlank { create.stdout.ifBlank { "pm install-create failed" } })

        try {
            files.forEachIndexed { index, (name, file) ->
                val safeName = sanitize(name.ifBlank { "split_$index.apk" }, index)
                val write = shizuku.exec("pm install-write -S ${file.length()} $sessionId $safeName -", stdin = file)
                if (!write.isSuccess) {
                    abandon(sessionId)
                    return@withContext failure(write.stderr.ifBlank { write.stdout })
                }
            }
            val commit = shizuku.exec("pm install-commit $sessionId")
            if (!commit.isSuccess) {
                return@withContext failure(commit.stderr.ifBlank { commit.stdout })
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            abandon(sessionId)
            android.util.Log.w("NovaShizuku", "install failed", t)
            return@withContext failure("Shizuku: ${t.message}")
        }
        notifier.showResult(plan.packageName, succeeded = true, rawDetail = null)
        InstallResult.Success(plan.packageName, plan.versionCode)
    }

    private fun abandon(sessionId: String) {
        runCatching { shizuku.exec("pm install-abandon $sessionId") }
    }

    private fun failure(detail: String): InstallResult =
        InstallResult.Failure(NovaError.InstallationFailed(detail = detail))

    /** Session file names go into a shell command: keep them to a safe charset. */
    private fun sanitize(name: String, index: Int): String {
        val clean = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val unique = "${index}_$clean"
        return if (unique.endsWith(".apk")) unique else "$unique.apk"
    }
}
