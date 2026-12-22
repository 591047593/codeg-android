package app.codeg.android.core.datastore

import kotlinx.serialization.Serializable

/**
 * A saved codeg server connection with a primary (e.g. reverse-proxy) origin
 * and an optional LAN origin for automatic route selection. Web login sessions
 * live inside the WebView's origin storage.
 */
@Serializable
data class ServerProfile(
    val id: String,
    val name: String,
    val baseUrl: String,
    val lanUrl: String? = null,
)
