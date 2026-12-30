package com.novastore.playapi.helpers

import com.novastore.playapi.GooglePlayApi
import com.novastore.playapi.PlayLocale
import com.novastore.playapi.data.models.AuthData
import com.novastore.playapi.data.providers.DeviceInfoProvider
import java.util.Properties

/**
 * Session from a ready Google Play token (scope
 * oauth2:https://www.googleapis.com/auth/googleplay), as issued by a
 * device's account system (Google Play services or microG).
 */
object PlayTokenAuth {

    /**
     * Registers the device profile with Play (or reuses the registration of
     * [previous]) and checks the token with a table-of-contents call.
     */
    @Throws(Exception::class)
    fun build(email: String, playToken: String, properties: Properties, previous: AuthData? = null): AuthData {
        val auth = AuthData(email, String()).apply {
            authToken = playToken
            locale = PlayLocale.current()
            deviceInfoProvider = DeviceInfoProvider(properties, locale.toString())
        }
        val api = GooglePlayApi(auth)
        if (previous != null && previous.gsfId.isNotBlank()) {
            auth.gsfId = previous.gsfId
            auth.deviceConfigToken = previous.deviceConfigToken
            auth.deviceCheckInConsistencyToken = previous.deviceCheckInConsistencyToken
            auth.dfeCookie = previous.dfeCookie
            if (runCatching { api.toc() }.isSuccess) return auth
        }
        auth.gsfId = api.generateGsfId()
        auth.deviceConfigToken = api.uploadDeviceConfig().uploadDeviceConfigToken
        api.toc()
        return auth
    }
}
