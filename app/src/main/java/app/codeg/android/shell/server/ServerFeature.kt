package app.codeg.android.shell.server

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.net.Uri
import android.view.HapticFeedbackConstants
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import androidx.compose.runtime.Composable
import app.codeg.android.BuildConfig
import app.codeg.android.R
import app.codeg.android.core.datastore.ServerProfile
import app.codeg.android.core.datastore.ServerStore
import app.codeg.android.core.security.SecretStore
import app.codeg.android.shell.ShellFeature
import app.codeg.android.shell.ShellHost
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.Locale
import java.util.UUID

@EntryPoint
@InstallIn(SingletonComponent::class)
interface ServerDependencies {
    fun serverStore(): ServerStore
    fun secretStore(): SecretStore
}

internal fun serverOrigin(input: String): String? {
    val text = input.trim()
    val url = (if ("://" in text) text else "http://$text").toHttpUrlOrNull() ?: return null
    if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
    return url.newBuilder().encodedPath("/").query(null).fragment(null).build().toString().removeSuffix("/")
}

class ServerFeature : ShellFeature {
    private data class NativeSnapshot(
        val token: String = "",
        val origin: String? = null,
        val view: WebView? = null,
    )

    private data class HostSummary(
        val id: String,
        val name: String,
        val origin: String,
    )

    private val state = MutableStateFlow<String?>(null)
    val current: StateFlow<String?> = state
    internal val profiles = MutableStateFlow<List<ServerProfile>>(emptyList())
    internal var selectedId: String? = null
        private set
    @Volatile private var hostSummary: HostSummary? = null
    @Volatile private var nativeSnapshot = NativeSnapshot()
    private lateinit var store: ServerStore
    private lateinit var secrets: SecretStore
    private val migrating = mutableSetOf<String>()
    internal val ready = MutableStateFlow(false)
    internal val startupFailed = MutableStateFlow(false)
    private var startupJob: Job? = null

    override fun onCreate(host: ShellHost) {
        val deps = EntryPointAccessors.fromApplication(host.activity.applicationContext, ServerDependencies::class.java)
        store = deps.serverStore()
        secrets = deps.secretStore()
        retryStartup(host)
        val intent = Intent(ACTION).setClassName(host.activity.packageName, "app.codeg.android.MainActivity")
        // Launcher shortcuts are optional; restrictions must not prevent startup.
        runCatching {
            host.activity.getSystemService(ShortcutManager::class.java).addDynamicShortcuts(listOf(
                ShortcutInfo.Builder(host.activity, "shell_server_manager")
                    .setShortLabel(host.activity.getString(R.string.shell_server_switch))
                    .setIntent(intent).build(),
            ))
        }
    }

    internal fun retryStartup(host: ShellHost) {
        if (startupJob?.isActive == true) return
        startupFailed.value = false
        startupJob = host.scope.launch {
            try { refresh(); ready.value = true }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { startupFailed.value = true }
        }
    }

    /** Restoration must not race the startup refresh or treat failure as an empty store. */
    internal suspend fun awaitInitialization(): Boolean {
        startupJob?.join()
        return ready.value && !startupFailed.value
    }

    internal suspend fun savedProfile(origin: String): ServerProfile? =
        store.profiles.first().firstOrNull { serverOrigin(it.baseUrl) == origin }

    private suspend fun refresh() {
        val list = store.profiles.first()
        val selected = store.selectedId.first()
        val profile = list.firstOrNull { it.id == selected } ?: list.firstOrNull()
        if (profile?.id != selected) store.select(profile?.id)
        profiles.value = list
        selectedId = profile?.id
        val origin = profile?.baseUrl?.let(::serverOrigin)
        hostSummary = if (profile != null && origin != null) {
            val fallbackName = origin.toHttpUrlOrNull()?.let { url ->
                val defaultPort = if (url.isHttps) 443 else 80
                if (url.port == defaultPort) url.host else "${url.host}:${url.port}"
            } ?: origin
            HostSummary(profile.id, profile.name.ifBlank { fallbackName }, origin)
        } else null
        state.value = origin
    }

    internal suspend fun save(profile: ServerProfile) {
        val old = profiles.value.firstOrNull { it.id == profile.id }
        // A token belongs to its original origin, never to an edited address.
        if (old != null && serverOrigin(old.baseUrl) != profile.baseUrl) secrets.remove(profile.id)
        store.upsert(profile)
        refresh()
    }

    internal suspend fun select(id: String) { store.select(id); refresh() }
    internal suspend fun delete(id: String) { store.delete(id); secrets.remove(id); refresh() }

    override fun onIntent(host: ShellHost, intent: Intent): Boolean {
        if (intent.action != ACTION) return false
        host.openServerManager()
        return true
    }

    override fun onWebViewCreated(host: ShellHost, webView: WebView) {
        nativeSnapshot = NativeSnapshot()
        webView.addJavascriptInterface(NativeShellBridge(host, webView), "CodegShellNative")
    }

    override fun onRenderProcessGone(host: ShellHost, view: WebView, detail: RenderProcessGoneDetail): Boolean {
        if (nativeSnapshot.view === view) nativeSnapshot = NativeSnapshot()
        return false
    }

    override fun onPageStarted(host: ShellHost, view: WebView, url: String, favicon: Bitmap?) {
        if (host.webView !== view) return
        val origin = current.value
        if (origin != null && serverOrigin(url) == origin) {
            val token = UUID.randomUUID().toString()
            nativeSnapshot = NativeSnapshot(token = token, origin = origin, view = view)
            view.evaluateJavascript(nativeShellScript(origin, token), null)
        } else {
            nativeSnapshot = NativeSnapshot()
        }
    }

    override fun shouldInterceptRequest(
        host: ShellHost,
        view: WebView,
        request: WebResourceRequest,
    ): WebResourceResponse? {
        val expectedOrigin = current.value ?: return null
        val requestUrl = request.url.toString()
        if (serverOrigin(requestUrl) != expectedOrigin) return null
        val path = request.url.encodedPath ?: return null
        if (!path.startsWith(NATIVE_PREFIX)) return null
        // Reject cross-site or sandboxed-iframe (`Origin: null`) calls.
        val secFetchSite = headerIgnoreCase(request.requestHeaders, "Sec-Fetch-Site")
        if (secFetchSite != null && secFetchSite.equals("cross-site", ignoreCase = true)) {
            return jsonWebResponse(403, """{"error":"forbidden"}""")
        }
        val reqOrigin = headerIgnoreCase(request.requestHeaders, "Origin")
        if (reqOrigin != null && ("://" !in reqOrigin || serverOrigin(reqOrigin) != expectedOrigin)) {
            return jsonWebResponse(403, """{"error":"forbidden"}""")
        }
        val endpoint = path.removePrefix(NATIVE_PREFIX)
        val method = request.method.uppercase(Locale.ROOT)
        if (endpoint == "info" && method == "GET") {
            val payload = buildNativeInfoJson(expectedOrigin)
                ?: return jsonWebResponse(503, """{"error":"unavailable"}""")
            return jsonWebResponse(200, payload)
        }
        if (endpoint == "switcher" && method == "POST") {
            host.activity.runOnUiThread {
                val active = host.webView
                if (!host.activity.isDestroyed && active === view &&
                    current.value == expectedOrigin && serverOrigin(active.url.orEmpty()) == expectedOrigin
                ) {
                    host.openServerManager()
                }
            }
            return emptyWebResponse(204)
        }
        return jsonWebResponse(404, """{"error":"not_supported"}""")
    }

    override fun onPageFinished(host: ShellHost, view: WebView, url: String) {
        val origin = current.value ?: return
        if (serverOrigin(url) != origin || serverOrigin(view.url ?: "") != origin || host.webView !== view) return
        val currentSnap = nativeSnapshot
        val token = if (currentSnap.view === view && currentSnap.origin == origin && currentSnap.token.isNotEmpty()) {
            currentSnap.token
        } else {
            UUID.randomUUID().toString().also {
                nativeSnapshot = NativeSnapshot(token = it, origin = origin, view = view)
            }
        }
        view.evaluateJavascript(nativeShellScript(origin, token), null)
        val profile = profiles.value.firstOrNull { it.id == selectedId } ?: return
        val prefs = host.activity.getSharedPreferences("shell_server_migrations", Context.MODE_PRIVATE)
        val key = "${profile.id}:$origin"
        if (prefs.getBoolean(key, false) || !migrating.add(key)) return
        host.scope.launch {
            val token = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { secrets.get(profile.id)?.takeIf { it.isNotBlank() } }
            if (host.webView !== view || current.value != origin || serverOrigin(view.url ?: "") != origin) {
                migrating.remove(key)
                return@launch
            }
            val script = """
                (function() {
                  if (location.origin !== ${JSONObject.quote(origin)}) return 'retry';
                  try {
                    if (!localStorage.getItem('codeg_token') && ${token != null}) {
                      localStorage.setItem('codeg_token', ${JSONObject.quote(token ?: "")});
                      return 'reload';
                    }
                    return 'done';
                  } catch (_) { return 'retry'; }
                })()
            """.trimIndent()
            view.evaluateJavascript(script) { result ->
                migrating.remove(key)
                if (result == "\"done\"" || result == "\"reload\"") {
                    prefs.edit().putBoolean(key, true).apply()
                    if (result == "\"reload\"" && host.webView === view && current.value == origin && serverOrigin(view.url ?: "") == origin) view.reload()
                }
            }
        }
    }

    @Composable
    fun SetupScreen(host: ShellHost) = ServerEditor(this, host, null, onDone = {})

    @Composable
    fun ManagerScreen(host: ShellHost, onClose: () -> Unit) = ServerManager(this, host, onClose)

    private fun buildNativeInfoJson(expectedOrigin: String): String? {
        val summary = hostSummary?.takeIf { it.origin == expectedOrigin } ?: return null
        return JSONObject().apply {
            put("contract", 1)
            put("app", JSONObject().apply {
                put("version", BuildConfig.VERSION_NAME)
                put("platform", "android")
            })
            put("host", JSONObject().apply {
                put("id", summary.id)
                put("name", summary.name)
            })
            put("route", "direct")
            put("features", JSONArray(listOf("switcher", "haptics", "open-external")))
        }.toString()
    }

    private fun headerIgnoreCase(headers: Map<String, String>?, name: String): String? =
        headers?.entries?.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    private fun jsonWebResponse(status: Int, body: String): WebResourceResponse = WebResourceResponse(
        "application/json",
        "utf-8",
        status,
        reasonPhrase(status),
        mapOf("Cache-Control" to "no-store"),
        ByteArrayInputStream(body.toByteArray(Charsets.UTF_8)),
    )

    private fun emptyWebResponse(status: Int): WebResourceResponse = WebResourceResponse(
        "text/plain",
        "utf-8",
        status,
        reasonPhrase(status),
        mapOf("Cache-Control" to "no-store"),
        ByteArrayInputStream(ByteArray(0)),
    )

    private fun reasonPhrase(status: Int): String = when (status) {
        200 -> "OK"
        204 -> "No Content"
        403 -> "Forbidden"
        404 -> "Not Found"
        503 -> "Service Unavailable"
        else -> "Error"
    }

    private inner class NativeShellBridge(private val host: ShellHost, private val view: WebView) {
        private fun authorized(token: String): NativeSnapshot? {
            val snap = nativeSnapshot
            return snap.takeIf {
                token.isNotEmpty() && token == it.token && it.origin != null && it.view === view
            }
        }

        private fun isActiveOnUi(snap: NativeSnapshot): Boolean =
            !host.activity.isDestroyed && host.webView === view &&
                nativeSnapshot.token == snap.token && nativeSnapshot.view === view &&
                current.value == snap.origin && serverOrigin(view.url.orEmpty()) == snap.origin

        @JavascriptInterface
        fun info(token: String): String? {
            val snap = authorized(token) ?: return null
            return buildNativeInfoJson(snap.origin!!)
        }

        @JavascriptInterface
        fun openSwitcher(token: String): Boolean {
            val snap = authorized(token) ?: return false
            return view.post {
                if (isActiveOnUi(snap)) host.openServerManager()
            }
        }

        @JavascriptInterface
        fun haptic(token: String, kind: String): Boolean {
            val snap = authorized(token) ?: return false
            val feedback = when (kind) {
                "success" -> HapticFeedbackConstants.CONFIRM
                "warning" -> HapticFeedbackConstants.REJECT
                else -> HapticFeedbackConstants.CLOCK_TICK
            }
            return view.post {
                if (isActiveOnUi(snap) && host.isWebContentVisible) {
                    view.performHapticFeedback(feedback)
                }
            }
        }

        @JavascriptInterface
        fun openExternal(token: String, url: String): Boolean {
            val snap = authorized(token) ?: return false
            val uri = runCatching { Uri.parse(url.trim()) }.getOrNull() ?: return false
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
            if (scheme !in setOf("http", "https", "mailto")) return false
            if ((scheme == "http" || scheme == "https") && serverOrigin(uri.toString()) == snap.origin) {
                return false
            }
            return view.post {
                if (!isActiveOnUi(snap)) return@post
                val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                    if (scheme == "http" || scheme == "https") addCategory(Intent.CATEGORY_BROWSABLE)
                }
                try {
                    host.activity.startActivity(intent)
                } catch (_: ActivityNotFoundException) {
                } catch (_: SecurityException) {
                }
            }
        }
    }

    private companion object {
        const val ACTION = "app.codeg.android.action.MANAGE_SERVERS"
        const val NATIVE_PREFIX = "/__codeg_native/v1/"
    }
}
