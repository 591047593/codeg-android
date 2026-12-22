package app.codeg.android.shell.server

import android.os.SystemClock
import app.codeg.android.R
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

internal enum class ServerProbeOutcome { READY, AUTH_REQUIRED, NOT_FOUND, SERVER_ERROR, UNRECOGNIZED }

internal enum class ServerConnectionKind { CHECKING, ONLINE, AUTH_REQUIRED, ISSUE }

internal enum class ActiveRouteKind { PRIMARY, LAN }

internal data class ServerLatencyStatus(
    val kind: ServerConnectionKind,
    val latencyMs: Long? = null,
    val problemRes: Int? = null,
)

internal data class ServerDualLatencyStatus(
    val primary: ServerLatencyStatus,
    val lan: ServerLatencyStatus? = null,
)

internal data class ProbeReport(
    val outcome: ServerProbeOutcome? = null,
    val problemRes: Int? = null,
    val latencyMs: Long? = null,
)

internal data class OptimalRouteSelection(
    val origin: String,
    val kind: ActiveRouteKind,
    val latencyMs: Long? = null,
)

internal fun classifyServerProbe(code: Int, contentType: String, sample: String): ServerProbeOutcome = when {
    code == 401 || code == 403 || code in 300..399 -> ServerProbeOutcome.AUTH_REQUIRED
    code == 404 -> ServerProbeOutcome.NOT_FOUND
    code !in 200..299 -> ServerProbeOutcome.SERVER_ERROR
    contentType.contains("text/html", ignoreCase = true) &&
        Regex("<title[^>]*>[^<]*codeg[^<]*</title>", RegexOption.IGNORE_CASE).containsMatchIn(sample) -> ServerProbeOutcome.READY
    else -> ServerProbeOutcome.UNRECOGNIZED
}

internal fun ServerLatencyStatus.isReachable(): Boolean =
    kind == ServerConnectionKind.ONLINE || kind == ServerConnectionKind.AUTH_REQUIRED

/**
 * Chooses between the reverse-proxy/primary origin and an optional LAN origin.
 * When both are reachable, LAN wins if its latency is faster or within a small
 * tie-breaker margin ([LAN_PREFERENCE_MARGIN_MS]), avoiding public hairpin traffic.
 */
internal fun pickOptimalRoute(
    primaryOrigin: String,
    primaryStatus: ServerLatencyStatus?,
    lanOrigin: String?,
    lanStatus: ServerLatencyStatus?,
    currentOrigin: String? = null,
): OptimalRouteSelection {
    if (lanOrigin.isNullOrBlank() || lanOrigin == primaryOrigin) {
        return OptimalRouteSelection(primaryOrigin, ActiveRouteKind.PRIMARY, primaryStatus?.latencyMs)
    }
    val primaryOk = primaryStatus?.isReachable() == true
    val lanOk = lanStatus?.isReachable() == true
    return when {
        primaryOk && lanOk -> {
            val primaryMs = primaryStatus?.latencyMs ?: Long.MAX_VALUE
            val lanMs = lanStatus?.latencyMs ?: Long.MAX_VALUE
            if (lanMs <= primaryMs + LAN_PREFERENCE_MARGIN_MS) {
                OptimalRouteSelection(lanOrigin, ActiveRouteKind.LAN, lanStatus?.latencyMs)
            } else {
                OptimalRouteSelection(primaryOrigin, ActiveRouteKind.PRIMARY, primaryStatus?.latencyMs)
            }
        }
        lanOk -> OptimalRouteSelection(lanOrigin, ActiveRouteKind.LAN, lanStatus?.latencyMs)
        primaryOk -> OptimalRouteSelection(primaryOrigin, ActiveRouteKind.PRIMARY, primaryStatus?.latencyMs)
        currentOrigin == lanOrigin -> OptimalRouteSelection(lanOrigin, ActiveRouteKind.LAN, null)
        else -> OptimalRouteSelection(primaryOrigin, ActiveRouteKind.PRIMARY, null)
    }
}

internal fun formatLatencyMs(latencyMs: Long): String {
    val clamped = latencyMs.coerceAtLeast(1L)
    return if (clamped < 1000L) "$clamped ms" else String.format(java.util.Locale.US, "%.1f s", clamped / 1000.0)
}

private const val LAN_PREFERENCE_MARGIN_MS = 25L

internal val serverProbeClient: OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(8, TimeUnit.SECONDS)
    .readTimeout(8, TimeUnit.SECONDS)
    .callTimeout(10, TimeUnit.SECONDS)
    .followRedirects(false)
    .followSslRedirects(false)
    .build()

internal val serverLatencyClient: OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(4, TimeUnit.SECONDS)
    .readTimeout(4, TimeUnit.SECONDS)
    .callTimeout(5, TimeUnit.SECONDS)
    .followRedirects(false)
    .followSslRedirects(false)
    .build()

internal val lanFastProbeClient: OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(2, TimeUnit.SECONDS)
    .readTimeout(2, TimeUnit.SECONDS)
    .callTimeout(2500, TimeUnit.MILLISECONDS)
    .followRedirects(false)
    .followSslRedirects(false)
    .build()

internal suspend fun probeServerDetailed(
    origin: String,
    client: OkHttpClient = serverProbeClient,
): ProbeReport = withContext(Dispatchers.IO) {
    val startedAt = SystemClock.elapsedRealtime()
    try {
        client.newCall(Request.Builder().url("$origin/").get().build()).execute().use { response ->
            val elapsed = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L)
            val body = response.body
            val sample = if (body == null || response.code !in 200..299) "" else body.byteStream().use { input ->
                val bytes = ByteArray(64 * 1024)
                var count = 0
                while (count < bytes.size) {
                    val read = input.read(bytes, count, bytes.size - count)
                    if (read < 0) break
                    count += read
                }
                String(bytes, 0, count, Charsets.UTF_8)
            }
            val outcome = classifyServerProbe(response.code, response.header("Content-Type").orEmpty(), sample)
            val problem = when (outcome) {
                ServerProbeOutcome.READY -> null
                ServerProbeOutcome.AUTH_REQUIRED -> R.string.shell_server_auth_required
                ServerProbeOutcome.NOT_FOUND -> R.string.shell_server_not_found
                ServerProbeOutcome.SERVER_ERROR -> R.string.shell_server_http_error
                ServerProbeOutcome.UNRECOGNIZED -> R.string.shell_server_unrecognized
            }
            ProbeReport(outcome = outcome, problemRes = problem, latencyMs = elapsed)
        }
    } catch (_: SocketTimeoutException) { ProbeReport(problemRes = R.string.shell_server_timeout) }
    catch (_: java.io.InterruptedIOException) { ProbeReport(problemRes = R.string.shell_server_timeout) }
    catch (_: SSLException) { ProbeReport(problemRes = R.string.shell_server_certificate) }
    catch (_: java.io.IOException) { ProbeReport(problemRes = R.string.shell_server_unreachable) }
}

internal suspend fun probeServerLatency(
    origin: String,
    client: OkHttpClient = serverLatencyClient,
): ServerLatencyStatus {
    val report = probeServerDetailed(origin, client)
    return when (report.outcome) {
        ServerProbeOutcome.READY -> ServerLatencyStatus(ServerConnectionKind.ONLINE, latencyMs = report.latencyMs)
        ServerProbeOutcome.AUTH_REQUIRED -> ServerLatencyStatus(ServerConnectionKind.AUTH_REQUIRED, latencyMs = report.latencyMs)
        else -> ServerLatencyStatus(ServerConnectionKind.ISSUE, latencyMs = report.latencyMs, problemRes = report.problemRes)
    }
}
