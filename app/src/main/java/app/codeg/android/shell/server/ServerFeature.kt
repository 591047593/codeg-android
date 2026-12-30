package app.codeg.android.shell.server

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.view.HapticFeedbackConstants
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.codeg.android.BuildConfig
import app.codeg.android.R
import app.codeg.android.core.datastore.ServerProfile
import app.codeg.android.core.datastore.ServerStore
import app.codeg.android.shell.ShellFeature
import app.codeg.android.shell.ShellHost
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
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
    private val routeKindState = MutableStateFlow(ActiveRouteKind.PRIMARY)
    internal val activeRouteKind: StateFlow<ActiveRouteKind> = routeKindState.asStateFlow()
    internal val profiles = MutableStateFlow<List<ServerProfile>>(emptyList())
    internal var selectedId: String? = null
        private set
    @Volatile private var hostSummary: HostSummary? = null
    @Volatile private var nativeSnapshot = NativeSnapshot()
    private var hostRef: ShellHost? = null
    private lateinit var store: ServerStore
    internal val ready = MutableStateFlow(false)
    internal val startupFailed = MutableStateFlow(false)
    private var startupJob: Job? = null
    private var routeCheckJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var lastNetworkKey: String? = null
    private var lastErrorFailoverAt: Long = 0L
    private var lastReconnectRequestAt: Long = 0L

    override fun onCreate(host: ShellHost) {
        hostRef = host
        val deps = EntryPointAccessors.fromApplication(host.activity.applicationContext, ServerDependencies::class.java)
        store = deps.serverStore()
        registerNetworkObserver(host)
        host.activity.lifecycle.addObserver(LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) {
                routeCheckJob?.cancel()
                routeCheckJob = null
                unregisterNetworkObserver(host)
                hostRef = null
            }
        })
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
        store.profiles.first().firstOrNull {
            serverOrigin(it.baseUrl) == origin ||
                (!it.lanUrl.isNullOrBlank() && serverOrigin(it.lanUrl) == origin)
        }

    internal fun activeLabel(context: Context): String? {
        val summary = hostSummary ?: return null
        val profile = profiles.value.firstOrNull { it.id == selectedId }
        val hasLan = !profile?.lanUrl.isNullOrBlank()
        if (!hasLan) return summary.name
        val routeTag = context.getString(
            if (routeKindState.value == ActiveRouteKind.LAN) R.string.shell_server_route_lan
            else R.string.shell_server_route_proxy,
        )
        return "${summary.name} · $routeTag"
    }

    private suspend fun refresh(preferredOrigin: String? = null) {
        val list = store.profiles.first()
        val selected = store.selectedId.first()
        val profile = list.firstOrNull { it.id == selected } ?: list.firstOrNull()
        if (profile?.id != selected) store.select(profile?.id)
        profiles.value = list
        selectedId = profile?.id
        val primaryOrigin = profile?.baseUrl?.let(::serverOrigin)
        val lanOrigin = profile?.lanUrl?.let(::serverOrigin)?.takeIf { it != primaryOrigin }
        if (profile == null || primaryOrigin == null) {
            hostSummary = null
            routeKindState.value = ActiveRouteKind.PRIMARY
            state.value = null
            hostRef?.syncKeepAliveNotification()
            return
        }
        val selection = when {
            lanOrigin == null -> OptimalRouteSelection(primaryOrigin, ActiveRouteKind.PRIMARY)
            preferredOrigin == lanOrigin -> OptimalRouteSelection(lanOrigin, ActiveRouteKind.LAN)
            preferredOrigin == primaryOrigin -> OptimalRouteSelection(primaryOrigin, ActiveRouteKind.PRIMARY)
            else -> resolveOptimalRoute(primaryOrigin, lanOrigin, currentOrigin = state.value)
        }
        publishSelection(profile, selection, preserveSameProfilePath = preferredOrigin == null)
    }

    private fun publishSelection(
        profile: ServerProfile,
        selection: OptimalRouteSelection,
        preserveSameProfilePath: Boolean = false,
    ) {
        val previousId = hostSummary?.id
        val previousOrigin = state.value
        if (preserveSameProfilePath && previousId == profile.id &&
            previousOrigin != null && previousOrigin != selection.origin
        ) {
            hostRef?.preservePathAcrossRouteSwitch(previousOrigin, selection.origin)
        }
        val fallbackName = selection.origin.toHttpUrlOrNull()?.let { url ->
            val defaultPort = if (url.isHttps) 443 else 80
            if (url.port == defaultPort) url.host else "${url.host}:${url.port}"
        } ?: selection.origin
        hostSummary = HostSummary(profile.id, profile.name.ifBlank { fallbackName }, selection.origin)
        routeKindState.value = selection.kind
        state.value = selection.origin
        hostRef?.syncKeepAliveNotification()
    }

    private suspend fun resolveOptimalRoute(
        primaryOrigin: String,
        lanOrigin: String,
        currentOrigin: String?,
    ): OptimalRouteSelection {
        if (!canReachLanTransport()) {
            return OptimalRouteSelection(primaryOrigin, ActiveRouteKind.PRIMARY)
        }
        // Fast-path race: if LAN answers quickly (<= 150ms) don't wait out a slow proxy;
        // if proxy answers first, give LAN only a brief 350ms grace window so external Wi-Fi
        // doesn't stall cold start for the full 2.5s LAN timeout.
        return coroutineScope {
            val lanDeferred = async { probeServerLatency(lanOrigin, lanFastProbeClient) }
            val primaryDeferred = async { probeServerLatency(primaryOrigin, serverLatencyClient) }
            try {
                val earlyLan = withTimeoutOrNull(LAN_FAST_WIN_WINDOW_MS) { lanDeferred.await() }
                if (earlyLan != null && earlyLan.isReachable()) {
                    primaryDeferred.cancel()
                    return@coroutineScope OptimalRouteSelection(lanOrigin, ActiveRouteKind.LAN, earlyLan.latencyMs)
                }
                val primaryStatus = primaryDeferred.await()
                val lanStatus = if (earlyLan != null) {
                    earlyLan
                } else if (primaryStatus.isReachable()) {
                    withTimeoutOrNull(LAN_GRACE_AFTER_PROXY_MS) { lanDeferred.await() }
                } else {
                    lanDeferred.await()
                }
                lanDeferred.cancel()
                pickOptimalRoute(
                    primaryOrigin = primaryOrigin,
                    primaryStatus = primaryStatus,
                    lanOrigin = lanOrigin,
                    lanStatus = lanStatus,
                    currentOrigin = currentOrigin,
                )
            } finally {
                lanDeferred.cancel()
                primaryDeferred.cancel()
            }
        }
    }

    private fun canReachLanTransport(): Boolean {
        val host = hostRef ?: return true
        val manager = host.activity.getSystemService(ConnectivityManager::class.java) ?: return true
        val capabilities = manager.activeNetwork?.let { manager.getNetworkCapabilities(it) } ?: return true
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

    private fun registerNetworkObserver(host: ShellHost) {
        val manager = host.activity.getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return
                val wifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                val eth = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                val vpn = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                val cell = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                val key = "${network.networkHandle}:$wifi:$eth:$vpn:$cell"
                host.activity.runOnUiThread {
                    if (host.activity.isDestroyed) return@runOnUiThread
                    val previous = lastNetworkKey
                    lastNetworkKey = key
                    if (previous != null && previous != key) {
                        scheduleRouteRecheck(host, delayMs = 1200L, showToast = true)
                    }
                }
            }

            override fun onLost(network: Network) {
                host.activity.runOnUiThread {
                    if (!host.activity.isDestroyed) lastNetworkKey = "lost"
                }
            }
        }
        runCatching {
            manager.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        }
    }

    private fun unregisterNetworkObserver(host: ShellHost) {
        val callback = networkCallback ?: return
        networkCallback = null
        runCatching {
            host.activity.getSystemService(ConnectivityManager::class.java)
                ?.unregisterNetworkCallback(callback)
        }
    }

    private fun scheduleRouteRecheck(host: ShellHost, delayMs: Long, showToast: Boolean) {
        val profile = profiles.value.firstOrNull { it.id == selectedId } ?: return
        val primaryOrigin = serverOrigin(profile.baseUrl) ?: return
        val lanOrigin = profile.lanUrl?.let(::serverOrigin)?.takeIf { it != primaryOrigin } ?: return
        routeCheckJob?.cancel()
        routeCheckJob = host.scope.launch {
            if (delayMs > 0L) delay(delayMs)
            if (selectedId != profile.id) return@launch
            val beforeOrigin = state.value
            val selection = resolveOptimalRoute(primaryOrigin, lanOrigin, currentOrigin = beforeOrigin)
            if (selectedId != profile.id) return@launch
            if (selection.origin != beforeOrigin) {
                publishSelection(profile, selection, preserveSameProfilePath = true)
                if (showToast && host.isWebContentVisible &&
                    host.activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                ) {
                    val routeName = host.activity.getString(
                        if (selection.kind == ActiveRouteKind.LAN) R.string.shell_server_route_lan
                        else R.string.shell_server_route_proxy,
                    )
                    val message = if (selection.latencyMs != null) {
                        host.activity.getString(
                            R.string.shell_server_auto_switched_latency,
                            routeName,
                            formatLatencyMs(selection.latencyMs),
                        )
                    } else {
                        host.activity.getString(R.string.shell_server_auto_switched, routeName)
                    }
                    Toast.makeText(host.activity, message, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    internal suspend fun save(profile: ServerProfile) {
        store.upsert(profile)
        refresh()
    }

    internal suspend fun select(id: String, preferredOrigin: String? = null) {
        store.select(id)
        refresh(preferredOrigin = preferredOrigin)
    }

    internal suspend fun delete(id: String) { store.delete(id); refresh() }

    override fun onIntent(host: ShellHost, intent: Intent): Boolean {
        if (intent.action != ACTION) return false
        host.openServerManager()
        return true
    }

    override fun onResume(host: ShellHost) {
        if (host.isWebContentVisible) scheduleRouteRecheck(host, delayMs = 250L, showToast = false)
    }

    override fun onReceivedError(host: ShellHost, view: WebView, request: WebResourceRequest, error: WebResourceError) {
        if (host.webView !== view || !request.isForMainFrame) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastErrorFailoverAt < 5_000L) return
        lastErrorFailoverAt = now
        scheduleRouteRecheck(host, delayMs = 300L, showToast = true)
    }

    private fun triggerRouteRecheckForReconnect(host: ShellHost) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastReconnectRequestAt < 2_000L) return
        lastReconnectRequestAt = now
        scheduleRouteRecheck(host, delayMs = 0L, showToast = true)
    }

    private fun redirectToLogin(host: ShellHost, view: WebView, expectedOrigin: String) {
        val loginUrl = "$expectedOrigin/login"
        view.evaluateJavascript(
            "(function(){try{localStorage.removeItem('codeg_token');localStorage.removeItem('codeg_proxy_auth');}catch(_){}})()",
        ) {
            if (!host.activity.isDestroyed && host.webView === view && current.value == expectedOrigin) {
                view.loadUrl(loginUrl)
            }
        }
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
            val revoked = request.url.getQueryParameter("reason") == "revoked"
            host.activity.runOnUiThread {
                val active = host.webView
                if (!host.activity.isDestroyed && active === view &&
                    current.value == expectedOrigin && serverOrigin(active.url.orEmpty()) == expectedOrigin
                ) {
                    if (revoked) redirectToLogin(host, active, expectedOrigin)
                    else host.openServerManager()
                }
            }
            return emptyWebResponse(204)
        }
        if (endpoint == "reconnect" && method == "POST") {
            host.activity.runOnUiThread {
                val active = host.webView
                if (!host.activity.isDestroyed && active === view &&
                    current.value == expectedOrigin && serverOrigin(active.url.orEmpty()) == expectedOrigin
                ) {
                    triggerRouteRecheckForReconnect(host)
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
            put("features", JSONArray(listOf("switcher", "haptics", "open-external", "reconnect")))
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
        fun relogin(token: String): Boolean {
            val snap = authorized(token) ?: return false
            return view.post {
                if (isActiveOnUi(snap)) redirectToLogin(host, view, snap.origin!!)
            }
        }

        @JavascriptInterface
        fun reconnect(token: String): Boolean {
            val snap = authorized(token) ?: return false
            return view.post {
                if (isActiveOnUi(snap)) triggerRouteRecheckForReconnect(host)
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
        const val LAN_FAST_WIN_WINDOW_MS = 180L
        const val LAN_GRACE_AFTER_PROXY_MS = 350L
    }
}
