package com.novastore.app.feature.account

import android.accounts.Account
import android.accounts.AccountManager
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext

private const val GOOGLE_ACCOUNT_TYPE = "com.google"

/** Ready Google Play token, issued (device check included) by Play services or microG. */
private const val PLAY_SCOPE = "oauth2:https://www.googleapis.com/auth/googleplay"

/**
 * Sign-in with an account the phone already has (Google Play services or
 * microG). [pick] opens Android's own account chooser, which lists every
 * Google account of the device and grants Nova Store access to the chosen
 * one; the account system then asks the user once to allow Play access and
 * issues the token. No password passes through Nova Store.
 */
class DeviceAccountLogin internal constructor(
    /** True when the phone has a Google account system (Play services or microG). */
    val available: Boolean,
    private val onPick: () -> Unit,
    private val onRequest: (String) -> Unit,
) {
    fun pick() = onPick()
    fun requestToken(email: String) = onRequest(email)
}

@Composable
fun rememberDeviceAccountLogin(
    onToken: (email: String, playToken: String) -> Unit,
    onError: (String) -> Unit,
): DeviceAccountLogin {
    val context = LocalContext.current
    val available = remember(context) {
        runCatching {
            AccountManager.get(context).authenticatorTypes.any { it.type == GOOGLE_ACCOUNT_TYPE }
        }.getOrDefault(false)
    }
    val requestToken: (String) -> Unit = { email ->
        val activity = context.findActivity()
        if (activity == null) {
            onError("Device account sign-in failed: no window.")
        } else {
            AccountManager.get(activity).getAuthToken(
                Account(email, GOOGLE_ACCOUNT_TYPE),
                PLAY_SCOPE,
                null,
                activity,
                { future ->
                    val token = runCatching { future.result?.getString(AccountManager.KEY_AUTHTOKEN) }
                    val value = token.getOrNull()
                    if (!value.isNullOrBlank()) {
                        onToken(email, value)
                    } else {
                        val reason = token.exceptionOrNull()?.message ?: "no token"
                        onError("Google declined the device account for $email: $reason")
                    }
                },
                null,
            )
        }
    }
    val chooser = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        result.data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME)
            ?.takeIf { it.isNotBlank() }
            ?.let(requestToken)
    }
    return DeviceAccountLogin(
        available = available,
        onPick = {
            chooser.launch(
                AccountManager.newChooseAccountIntent(
                    null, null, arrayOf(GOOGLE_ACCOUNT_TYPE), null, null, null, null,
                ),
            )
        },
        onRequest = requestToken,
    )
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
