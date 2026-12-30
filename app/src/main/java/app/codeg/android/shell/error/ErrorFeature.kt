package app.codeg.android.shell.error

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import android.util.Log
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.codeg.android.BuildConfig
import app.codeg.android.R
import app.codeg.android.shell.ShellFeature
import app.codeg.android.shell.ShellHost
import app.codeg.android.shell.display.ShellPrimaryButton
import app.codeg.android.shell.display.ShellSecondaryButton
import app.codeg.android.shell.display.ShellStatusScreen
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Owns only main-document failures; API and asset failures remain with the website. */
class ErrorFeature : ShellFeature {
    private var reason by mutableStateOf<Int?>(null)
    private var status by mutableIntStateOf(0)
    private var progress by mutableIntStateOf(100)
    private var loading by mutableStateOf(false)
    private var initialLoad by mutableStateOf(true)
    private var webViewVersion by mutableStateOf<String?>(null)
    private var versionWarningDismissed by mutableStateOf(false)
    private var failedUrl: String? = null
    private var failedLoad = false
    private var hasStartedPage = false

    /** True while an opaque error or compatibility page covers the WebView. */
    val isBlockingSurfaceVisible: Boolean
        get() = reason != null || (!versionWarningDismissed && webViewVersion != null)
    private var retryJob: Job? = null
    private var loadTimeoutJob: Job? = null
    private val retryGate = PageRetryGate()
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate(host: ShellHost) {
        host.activity.lifecycle.addObserver(LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) stopRecovery(host)
        })
    }

    override fun onWebViewCreated(host: ShellHost, webView: WebView) {
        resumeCheckJob?.cancel()
        resumeCheckJob = null
        clearError(host)
        loading = true
        initialLoad = true
        progress = 0
        failedLoad = false
        hasStartedPage = false
        val version = WebView.getCurrentWebViewPackage()?.versionName
        webViewVersion = version?.takeIf { it.substringBefore('.').toIntOrNull()?.let { major -> major < 111 } == true }
    }

    override fun onPageStarted(host: ShellHost, view: WebView, url: String, favicon: Bitmap?) {
        trace("started active=${view === host.webView} failed=$failedLoad")
        if (view !== host.webView || url.startsWith("chrome-error://")) return
        hasStartedPage = true
        // Internal error documents do not acquire real-navigation ownership.
        if (failedLoad && !retryGate.accepts(url)) failedLoad = false
        loading = reason == null
        progress = 0
        retryGate.start(url)
        armLoadTimeout(host, view)
    }

    override fun onProgressChanged(host: ShellHost, view: WebView, progress: Int) {
        if (view !== host.webView || !loading) return
        this.progress = progress.coerceIn(0, 100)
        // Completion is decided by onPageFinished: Chromium also reports 100 for errors.
    }

    override fun onPageFinished(host: ShellHost, view: WebView, url: String) {
        trace("finished active=${view === host.webView} failed=$failedLoad internal=${url.startsWith("chrome-error://")}")
        if (view !== host.webView || !retryGate.acceptsCompletion(url, view.url)) return
        val generation = retryGate.generation
        // Progress alone cannot identify a same-URL retry's document. Confirm
        // actual completion, then recheck ownership after the asynchronous read.
        val documentUrl = JSONObject.quote(url.substringBefore('#'))
        view.evaluateJavascript("document.readyState === 'complete' && location.href.split('#')[0] === $documentUrl") { complete ->
            if (complete != "true" || host.webView !== view || !retryGate.owns(generation) ||
                !retryGate.acceptsCompletion(url, view.url)) return@evaluateJavascript
            loadTimeoutJob?.cancel()
            retryGate.finish()
            loading = false
            initialLoad = false
            progress = 100
            if (!failedLoad) clearError(host)
        }
    }

    override fun onReceivedError(host: ShellHost, view: WebView, request: WebResourceRequest, error: WebResourceError) {
        trace("error active=${view === host.webView} main=${request.isForMainFrame} code=${error.errorCode}")
        if (view !== host.webView || !request.isForMainFrame || !retryGate.accepts(request.url.toString())) return
        failedUrl = request.url.toString()
        showError(host, when (error.errorCode) {
            WebViewClient.ERROR_HOST_LOOKUP -> R.string.shell_error_dns
            WebViewClient.ERROR_TIMEOUT -> R.string.shell_error_timeout
            WebViewClient.ERROR_FAILED_SSL_HANDSHAKE -> R.string.shell_error_ssl
            else -> R.string.shell_error_connection
        })
    }

    override fun onReceivedHttpError(host: ShellHost, view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
        trace("http active=${view === host.webView} main=${request.isForMainFrame} status=${response.statusCode}")
        if (view !== host.webView || !request.isForMainFrame || response.statusCode !in 500..599 ||
            !retryGate.accepts(request.url.toString())) return
        failedUrl = request.url.toString()
        status = response.statusCode
        showError(host, R.string.shell_error_http)
    }

    private fun showError(host: ShellHost, message: Int) {
        loadTimeoutJob?.cancel()
        retryGate.finish()
        failedLoad = true
        loading = false
        val firstFailure = reason == null
        reason = message
        if (!firstFailure) return // Failed retries must not reset the six-attempt budget.
        retryJob = host.scope.launch {
            var attempts = 0
            while (reason != null && attempts < 6) {
                delay(10_000)
                if (reason == null) return@launch
                if (retryGate.isLoading) continue
                if (!host.isWebContentVisible) continue
                attempts++
                retry(host)
            }
        }
        val manager = host.activity.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            private var recovered = false
            private var wasOffline = manager.activeNetwork?.let {
                manager.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            } != true
            override fun onLost(network: Network) { wasOffline = true }
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                // Initial registration also delivers the current network. Only retry a recovery.
                if (!wasOffline || recovered || !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return
                recovered = true
                host.scope.launch { if (reason != null) retry(host) }
            }
        }
        try {
            manager.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        } catch (_: SecurityException) {
            // Periodic and manual retries remain available if network observation is restricted.
        }
    }

    private fun trace(message: String) {
        if (BuildConfig.DEBUG) Log.d("CodegShellError", message)
    }

    private fun retry(host: ShellHost) {
        val view = host.webView ?: return
        if (!host.isWebContentVisible || !retryGate.begin()) return
        // Never interrupt an already-running manual, network or automatic load.
        failedLoad = false
        host.reload()
        armLoadTimeout(host, view)
    }

    private fun armLoadTimeout(host: ShellHost, view: WebView) {
        loadTimeoutJob?.cancel()
        val generation = retryGate.generation
        loadTimeoutJob = host.scope.launch {
            delay(45_000)
            if (host.webView !== view || !retryGate.owns(generation)) return@launch
            view.stopLoading()
            retryGate.finish()
            showError(host, R.string.shell_error_timeout)
        }
    }

    private fun openWebViewStore(host: ShellHost) {
        try {
            host.activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.google.android.webview")))
        } catch (_: ActivityNotFoundException) {
            try {
                host.activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=com.google.android.webview")))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(host.activity, R.string.shell_error_store_unavailable, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun stopRecovery(host: ShellHost) {
        loadTimeoutJob?.cancel()
        loadTimeoutJob = null
        retryGate.finish()
        retryJob?.cancel()
        retryJob = null
        networkCallback?.let {
            runCatching {
                host.activity.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it)
            }
        }
        networkCallback = null
    }

    private fun clearError(host: ShellHost) {
        reason = null
        status = 0
        failedUrl = null
        stopRecovery(host)
    }

    private var resumeCheckJob: Job? = null

    override fun onResume(host: ShellHost) {
        resumeCheckJob?.cancel()
        resumeCheckJob = host.scope.launch {
            delay(750)
            if (!host.isWebContentVisible) return@launch
            val view = host.webView ?: return@launch
            val url = view.url.orEmpty()
            val broken = url.isBlank() || url.startsWith("chrome-error://") ||
                (!initialLoad && hasStartedPage && view.progress == 0 && view.contentHeight == 0)
            if (reason != null || broken || (loading && !initialLoad && !retryGate.isLoading)) {
                retry(host)
            }
        }
    }

    override fun onPause(host: ShellHost) {
        resumeCheckJob?.cancel()
        resumeCheckJob = null
    }

    override fun onRenderProcessGone(host: ShellHost, view: WebView, detail: RenderProcessGoneDetail): Boolean {
        if (view === host.webView) {
            clearError(host)
            host.recreateWebView()
            Toast.makeText(host.activity, R.string.shell_error_reloaded, Toast.LENGTH_SHORT).show()
        }
        return true
    }

    @Composable
    override fun Overlay(host: ShellHost) {
        Box(Modifier.fillMaxSize()) {
            reason?.let { message ->
                ShellStatusScreen(
                    icon = Icons.Outlined.CloudOff,
                    iconTint = MaterialTheme.colorScheme.error,
                    iconContainerColor = MaterialTheme.colorScheme.errorContainer,
                    title = stringResource(R.string.shell_error_title),
                    message = if (message == R.string.shell_error_http) stringResource(message, status) else stringResource(message),
                    badgeText = host.currentServerUrl,
                    actions = {
                        ShellPrimaryButton(
                            text = stringResource(R.string.shell_error_retry),
                            onClick = { retry(host) },
                        )
                        ShellSecondaryButton(
                            text = stringResource(R.string.shell_error_switch),
                            onClick = { host.openServerManager() },
                        )
                    },
                )
            }
            if (loading && initialLoad && reason == null) {
                CircularProgressIndicator(Modifier.align(Alignment.Center))
            }
            AnimatedVisibility(
                visible = loading && reason == null,
                exit = fadeOut(),
                modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().displayCutoutPadding(),
            ) {
                if (progress == 0 || progress == 100) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().height(2.dp),
                        trackColor = Color.Transparent,
                    )
                } else {
                    LinearProgressIndicator(
                        progress = { progress / 100f },
                        modifier = Modifier.fillMaxWidth().height(2.dp),
                        trackColor = Color.Transparent,
                    )
                }
            }
            if (!versionWarningDismissed) webViewVersion?.let { version ->
                ShellStatusScreen(
                    icon = Icons.Outlined.SystemUpdate,
                    iconTint = MaterialTheme.colorScheme.primary,
                    iconContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                    title = stringResource(R.string.shell_error_webview_title),
                    message = stringResource(R.string.shell_error_webview_version, version, 111),
                    actions = {
                        ShellPrimaryButton(
                            text = stringResource(R.string.shell_error_webview_store),
                            onClick = { openWebViewStore(host) },
                        )
                        ShellSecondaryButton(
                            text = stringResource(R.string.shell_error_webview_continue),
                            onClick = { versionWarningDismissed = true },
                        )
                    },
                )
            }
        }
    }
}
