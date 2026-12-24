package app.codeg.android.shell

import app.codeg.android.core.update.UpdateCheckPolicy
import app.codeg.android.shell.display.resolvedTextZoom
import app.codeg.android.shell.error.PageRetryGate
import app.codeg.android.shell.server.ActiveRouteKind
import app.codeg.android.shell.server.ServerConnectionKind
import app.codeg.android.shell.server.ServerLatencyStatus
import app.codeg.android.shell.server.ServerProbeOutcome
import app.codeg.android.shell.server.classifyServerProbe
import app.codeg.android.shell.server.formatLatencyMs
import app.codeg.android.shell.server.pickOptimalRoute
import app.codeg.android.shell.update.cleanupStaleUpdateFiles
import app.codeg.android.shell.upload.cleanupStaleCameraFiles
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class ShellReliabilityTest {
    @Test fun successfulUpdateCheckKeepsLongCooldown() {
        assertFalse(UpdateCheckPolicy.shouldCheck(2_000_000, 1_999_000, 0, false))
    }
    @Test fun failedCheckCanRetrySoonInsteadOfWaitingSixHours() {
        assertTrue(UpdateCheckPolicy.shouldCheck(2_000_000, 0, 1_900_000, false))
        assertFalse(UpdateCheckPolicy.shouldCheck(2_000_000, 0, 1_999_000, false))
    }
    @Test fun manualUpdateCheckBypassesAutomaticCooldown() {
        assertTrue(UpdateCheckPolicy.shouldCheck(2_000_000, 1_999_000, 1_999_000, true))
    }
    @Test fun coldStartCheckBypassesCooldownOncePerProcess() {
        assertTrue(UpdateCheckPolicy.shouldCheck(2_000_000, 1_999_000, 1_999_000, manual = false, coldStart = true))
    }
    @Test fun recoveryNeverStartsTwoPageLoadsAtOnce() {
        val gate = PageRetryGate()
        assertTrue(gate.begin())
        repeat(20) { assertFalse(gate.begin()) }
        gate.finish()
        assertTrue(gate.begin())
    }
    @Test fun staleNavigationCallbacksCannotReleaseTheCurrentLoad() {
        val gate = PageRetryGate()
        val a = "https://codeg.test/a"
        val b = "https://codeg.test/b"
        val oldGeneration = gate.start(a)
        val currentGeneration = gate.start(b)
        assertTrue(currentGeneration > oldGeneration)
        assertEquals(b, gate.activeUrl)
        // The finish, network-error and HTTP-error paths all require acceptance
        // before cancelling a timeout, changing an error or releasing the gate.
        assertFalse(gate.acceptsCompletion(a, b, 100))
        repeat(2) { assertFalse(gate.accepts(a)) }
        assertTrue(gate.isLoading)
        assertFalse(gate.begin())
        assertTrue(gate.owns(currentGeneration))
        assertFalse(gate.owns(oldGeneration))
        assertTrue(gate.acceptsCompletion(b, b, 100))
        gate.finish()
        assertFalse(gate.isLoading)
        assertTrue(gate.begin())
    }
    @Test fun fragmentChangesKeepMainDocumentOwnershipButQueriesDoNot() {
        val gate = PageRetryGate()
        gate.start("https://codeg.test/workspace?session=a#one")
        assertTrue(gate.accepts("https://codeg.test/workspace?session=a#two"))
        assertTrue(gate.acceptsCompletion("https://codeg.test/workspace?session=a#one",
            "https://codeg.test/workspace?session=a#two", 100))
        assertFalse(gate.accepts("https://codeg.test/workspace?session=b#one"))
    }
    @Test fun identicalUrlRetryAdvancesTimeoutOwnershipAndRequiresCompletion() {
        val gate = PageRetryGate()
        val url = "https://codeg.test/workspace"
        val oldGeneration = gate.start(url)
        gate.finish()
        assertTrue(gate.begin())
        assertFalse(gate.owns(oldGeneration)) // Also before onPageStarted arrives.
        val generation = gate.start(url)
        assertFalse(gate.owns(oldGeneration))
        assertTrue(gate.owns(generation))
        assertFalse(gate.acceptsCompletion(url, url, 50))
        assertFalse(gate.acceptsCompletion(url, "https://codeg.test/other", 100))
        // No callback ID exists for identical URLs: keep real network errors
        // reportable even while progress is below 100 or WebView.url is old.
        assertTrue(gate.accepts(url))
        assertTrue(gate.acceptsCompletion(url, url, 100))
    }

    @Test fun recognizableWebPageIsReadyButArbitraryHtmlIsNot() {
        assertEquals(ServerProbeOutcome.READY, classifyServerProbe(200, "text/html", "<html><title>Codeg</title></html>"))
        assertEquals(ServerProbeOutcome.UNRECOGNIZED, classifyServerProbe(200, "text/html", "<html><title>Other site</title></html>"))
    }
    @Test fun authorizationAndHttpFailuresAreNotSilentSuccesses() {
        for (code in listOf(401, 403, 302)) assertEquals(ServerProbeOutcome.AUTH_REQUIRED, classifyServerProbe(code, "", ""))
        assertEquals(ServerProbeOutcome.NOT_FOUND, classifyServerProbe(404, "", ""))
        assertEquals(ServerProbeOutcome.SERVER_ERROR, classifyServerProbe(503, "", ""))
    }

    @Test fun textZoomFollowsSystemScaleWithinSafeBounds() {
        assertEquals(100, resolvedTextZoom(followSystemFont = false, fontScale = 1.3f))
        assertEquals(115, resolvedTextZoom(followSystemFont = true, fontScale = 1.15f))
        assertEquals(85, resolvedTextZoom(followSystemFont = true, fontScale = 0.5f))
        assertEquals(160, resolvedTextZoom(followSystemFont = true, fontScale = 2.0f))
        assertEquals(100, resolvedTextZoom(followSystemFont = true, fontScale = Float.NaN))
    }

    @Test fun latencyFormattingHandlesMillisecondsAndSeconds() {
        assertEquals("1 ms", formatLatencyMs(0L))
        assertEquals("42 ms", formatLatencyMs(42L))
        assertEquals("1.3 s", formatLatencyMs(1280L))
    }

    @Test fun optimalRoutePrefersFasterLanAndFailsOverToReverseProxy() {
        val proxy = "https://codeg.example.com"
        val lan = "http://192.168.1.10:3080"
        val online = { ms: Long -> ServerLatencyStatus(ServerConnectionKind.ONLINE, latencyMs = ms) }
        val auth = { ms: Long -> ServerLatencyStatus(ServerConnectionKind.AUTH_REQUIRED, latencyMs = ms) }
        val offline = ServerLatencyStatus(ServerConnectionKind.ISSUE)

        val lanFaster = pickOptimalRoute(proxy, auth(55), lan, online(8))
        assertEquals(lan, lanFaster.origin)
        assertEquals(ActiveRouteKind.LAN, lanFaster.kind)

        // Proxy clearly faster than LAN (beyond 25ms tie-breaker margin).
        val proxyMuchFaster = pickOptimalRoute(proxy, online(15), lan, online(90))
        assertEquals(proxy, proxyMuchFaster.origin)
        assertEquals(ActiveRouteKind.PRIMARY, proxyMuchFaster.kind)

        // Away from home: LAN unreachable, reverse proxy succeeds.
        val failoverToProxy = pickOptimalRoute(proxy, auth(42), lan, offline, currentOrigin = lan)
        assertEquals(proxy, failoverToProxy.origin)
        assertEquals(ActiveRouteKind.PRIMARY, failoverToProxy.kind)

        // Proxy down but LAN reachable.
        val failoverToLan = pickOptimalRoute(proxy, offline, lan, online(12), currentOrigin = proxy)
        assertEquals(lan, failoverToLan.origin)
        assertEquals(ActiveRouteKind.LAN, failoverToLan.kind)

        // Both unreachable keeps current route instead of thrashing.
        val keepCurrent = pickOptimalRoute(proxy, offline, lan, offline, currentOrigin = lan)
        assertEquals(lan, keepCurrent.origin)
        assertEquals(ActiveRouteKind.LAN, keepCurrent.kind)
    }

    @Test fun staleUpdateCacheCleanupRemovesInstalledApksAndPartialsOnly() {
        val dir = Files.createTempDirectory("codeg-update-cleanup-").toFile()
        try {
            val older = File(dir, "build-208.apk").apply { writeText("old") }
            val current = File(dir, "build-209.apk").apply { writeText("cur") }
            val newer = File(dir, "build-210.apk").apply { writeText("new") }
            val partial = File(dir, "build-210.part").apply { writeText("part") }
            cleanupStaleUpdateFiles(dir, currentVersionCode = 209)
            assertFalse(older.exists())
            assertFalse(current.exists())
            assertFalse(partial.exists())
            assertTrue(newer.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun staleCameraCleanupRemovesOldUploadTempsOnly() {
        val dir = Files.createTempDirectory("codeg-camera-cleanup-").toFile()
        try {
            val now = 1_700_000_000_000L
            val stale = File(dir, "upload-old.jpg").apply {
                writeText("old")
                setLastModified(now - 2 * 60 * 60 * 1000L)
            }
            val fresh = File(dir, "upload-new.jpg").apply {
                writeText("new")
                setLastModified(now - 5 * 60 * 1000L)
            }
            val other = File(dir, "keep.jpg").apply {
                writeText("keep")
                setLastModified(now - 3 * 60 * 60 * 1000L)
            }
            cleanupStaleCameraFiles(dir, now)
            assertFalse(stale.exists())
            assertTrue(fresh.exists())
            assertTrue(other.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
