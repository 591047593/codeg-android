package app.codeg.android.shell

import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import app.codeg.android.R
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlinx.coroutines.launch
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The single [ShellHost] implementation, owned by MainActivity. */
class ShellActivityHost(
    override val activity: ComponentActivity,
    val features: ShellFeatures = ShellFeatures(),
) : ShellHost {
    override val scope: CoroutineScope get() = activity.lifecycleScope

    override var webView: WebView? = null
        private set
    private var webViewServer: String? = null
    private var activityResumed = false

    override val currentServerUrl: String? get() = features.server.current.value

    override val activeServerLabel: String? get() = features.server.activeLabel(activity)

    private val managerOpen = MutableStateFlow(false)
    val serverManagerOpen: StateFlow<Boolean> = managerOpen.asStateFlow()
    override val isWebContentVisible: Boolean get() = !managerOpen.value

    private var pendingTarget: Pair<String, String>? = null
    private var targetRequest = 0L
    private val targetMutex = Mutex()

    private val generation = MutableStateFlow(0)
    val webViewGeneration: StateFlow<Int> = generation.asStateFlow()

    internal fun createWebView(context: Context): WebView {
        val view = WebView(context)
        view.applyShellLayout()
        view.webViewClient = ShellWebViewClient(this, features.all)
        view.webChromeClient = ShellChromeClient(this, features.all)
        webView = view
        webViewServer = currentServerUrl
        features.all.forEach { it.onWebViewCreated(this, view) }
        if (activityResumed) view.onResume()
        currentServerUrl?.let { server ->
            val pending = pendingTarget?.takeIf { it.first == server }
            if (pending != null) pendingTarget = null
            view.loadUrl(pending?.second ?: server)
        }
        if (managerOpen.value) view.visibility = View.INVISIBLE
        return view
    }

    internal fun releaseWebView(view: WebView) {
        if (webView === view) {
            webView = null
            webViewServer = null
        }
        if (activityResumed) view.onPause()
        view.stopLoading()
        view.destroy()
    }

    override fun loadUrl(url: String) {
        webView?.loadUrl(url)
    }

    override fun reload() {
        val view = webView ?: return
        val server = currentServerUrl ?: return
        val currentUrl = view.url
        if (webViewServer != server || currentUrl.isNullOrEmpty() ||
            currentUrl.startsWith("chrome-error://") || currentUrl.startsWith("about:blank")) {
            webViewServer = server
            view.loadUrl(server)
        } else {
            view.reload()
        }
    }

    override fun recreateWebView() {
        val page = runCatching { webView?.url?.toHttpUrlOrNull() }.getOrNull()
        val server = currentServerUrl?.toHttpUrlOrNull()
        if (page != null && server != null && page.scheme == server.scheme && page.host == server.host && page.port == server.port) {
            pendingTarget = currentServerUrl!! to page.toString()
        }
        generation.value += 1
    }

    override fun openServerManager() {
        managerOpen.value = true
        webView?.let {
            activity.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(it.windowToken, 0)
            it.clearFocus()
            it.visibility = View.INVISIBLE
            it.evaluateJavascript("window.__codegShellSetHidden && window.__codegShellSetHidden(true)", null)
        }
    }

    fun closeServerManager() {
        managerOpen.value = false
        val resumed = activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        webView?.let {
            it.visibility = if (resumed) View.VISIBLE else View.INVISIBLE
            if (resumed) it.requestFocus()
            it.evaluateJavascript("window.__codegShellSetHidden && window.__codegShellSetHidden(${!resumed})", null)
        }
    }

    override fun checkForUpdates() = features.update.checkNow(this)

    override val followSystemFont: StateFlow<Boolean> get() = features.display.followSystemFont

    override fun setFollowSystemFont(enabled: Boolean) = features.display.setFollowSystemFont(this, enabled)

    override val keepAliveEnabled: StateFlow<Boolean> get() = features.notify.keepAliveEnabled

    override fun setKeepAliveEnabled(enabled: Boolean) = features.notify.setKeepAliveEnabled(this, enabled)

    override fun syncKeepAliveNotification() = features.notify.syncKeepAlive(this, activeServerLabel.orEmpty())

    override fun isIgnoringBatteryOptimizations(): Boolean = runCatching {
        activity.getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(activity.packageName) == true
    }.getOrDefault(false)

    override fun openBatteryOptimizationSettings() = features.notify.openBatteryOptimizationSettings(this)

    override fun preservePathAcrossRouteSwitch(oldOrigin: String, newOrigin: String) {
        val page = runCatching { webView?.url?.toHttpUrlOrNull() }.getOrNull() ?: return
        val oldUrl = oldOrigin.toHttpUrlOrNull() ?: return
        val newUrl = newOrigin.toHttpUrlOrNull() ?: return
        if (page.scheme != oldUrl.scheme || page.host != oldUrl.host || page.port != oldUrl.port) return
        val carried = page.newBuilder()
            .scheme(newUrl.scheme)
            .host(newUrl.host)
            .port(newUrl.port)
            .build()
            .toString()
        pendingTarget = newOrigin to carried
    }

    override fun clearWebData() {
        webView?.clearCache(true)
        webView?.clearHistory()
        WebStorage.getInstance().deleteAllData()
        val cookies = CookieManager.getInstance()
        cookies.removeAllCookies {
            cookies.flush()
            activity.runOnUiThread {
                if (activity.isDestroyed) return@runOnUiThread
                pendingTarget = null
                generation.value += 1
                Toast.makeText(activity, R.string.shell_server_web_data_cleared, Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun openServerTarget(serverOrigin: String, targetUrl: String): Boolean {
        val source = serverOrigin.toHttpUrlOrNull() ?: return false
        val target = targetUrl.toHttpUrlOrNull() ?: return false
        if (source.username.isNotEmpty() || source.password.isNotEmpty() || target.username.isNotEmpty() || target.password.isNotEmpty() ||
            source.scheme != target.scheme || source.host != target.host || source.port != target.port) return false
        val normalized = app.codeg.android.shell.server.serverOrigin(serverOrigin) ?: return false
        val request = ++targetRequest
        pendingTarget = null // Supersede an older staged restore before its factory can consume it.
        scope.launch {
            // Serialize selection side effects too, not just the final WebView load.
            targetMutex.withLock {
                if (request != targetRequest) return@withLock
                val restore = normalized to target.toString()
                var restored = false
                try {
                    if (!features.server.awaitInitialization() || request != targetRequest) return@withLock
                    val profile = features.server.savedProfile(normalized) ?: return@withLock
                    if (request != targetRequest) return@withLock
                    val sameProfileSelected = features.server.selectedId == profile.id && currentServerUrl != null
                    // If this profile is already active on its other route (e.g. switched between
                    // LAN and reverse proxy), rewrite the target onto the active origin.
                    val activeOrigin = if (sameProfileSelected) currentServerUrl!! else normalized
                    val activeTarget = if (activeOrigin != normalized) {
                        val base = activeOrigin.toHttpUrlOrNull()
                        if (base != null) {
                            target.newBuilder()
                                .scheme(base.scheme)
                                .host(base.host)
                                .port(base.port)
                                .build()
                                .toString()
                        } else target.toString()
                    } else target.toString()
                    val effectiveRestore = activeOrigin to activeTarget
                    val switching = !sameProfileSelected
                    if (switching) {
                        // refresh can publish the new server before select returns;
                        // its WebView factory must already have the destination.
                        pendingTarget = effectiveRestore
                        features.server.select(profile.id, preferredOrigin = normalized)
                    }
                    if (request != targetRequest) return@withLock
                    if (!switching) {
                        if (webView == null || webViewServer != activeOrigin) {
                            pendingTarget = effectiveRestore
                        } else {
                            pendingTarget = null
                            webView?.loadUrl(activeTarget)
                        }
                    }
                    closeServerManager()
                    restored = true
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                  catch (_: java.io.IOException) { /* Keep saved profiles and current page on read failure. */ }
                finally {
                    // Never clear a newer/recreated view's pending destination.
                    if (!restored && pendingTarget?.first == normalized) pendingTarget = null
                }
            }
        }
        return true
    }

    fun onCreate() = features.all.forEach { it.onCreate(this) }
    fun onResume() {
        activityResumed = true
        webView?.onResume()
        webView?.visibility = if (managerOpen.value) View.INVISIBLE else View.VISIBLE
        features.all.forEach { it.onResume(this) }
    }
    fun onPause() {
        activityResumed = false
        features.all.forEach { it.onPause(this) }
        webView?.onPause()
    }
    fun onIntent(intent: Intent) = features.all.any { it.onIntent(this, intent) }

    /** Back: the open server manager first, then features; false = let the activity finish. */
    fun onBack(): Boolean {
        if (managerOpen.value && currentServerUrl != null) {
            closeServerManager()
            return true
        }
        return features.all.any { it.onBack(this) }
    }
}
