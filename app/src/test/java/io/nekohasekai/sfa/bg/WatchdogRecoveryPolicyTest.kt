package io.nekohasekai.sfa.bg

import io.nekohasekai.sfa.connections.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class WatchdogRecoveryPolicyTest {
    @Test fun stoppedCoreTimerCannotReloadAnAlreadyRunningCore() {
        val backoff = WatchdogRestartBackoff()
        assertTrue(backoff.scheduleIfIdle(0, stoppedCore = true))
        assertTrue(backoff.due(30_000))
        assertFalse(backoff.pendingForLiveRoute())
        backoff.coreReady()
        assertFalse(backoff.pending())
        repeat(3) { backoff.exhausted(30_001) }
        assertTrue(backoff.pendingForLiveRoute())
        assertFalse(backoff.due(60_000))
        assertTrue(backoff.due(60_001))
    }

    @Test fun confirmedUnreadyOpenConnectCanProbeReserveWithoutThreeCheckCycles() {
        assertTrue(WatchdogRecoveryPolicy.canProbeReserveEarly("openconnect", WatchdogProbeResult.NoResponse,
            WatchdogProbeResult.Reachable, false, 10_000, true))
    }
    @Test fun startupOfflineCaptiveHealthyUnknownOrSupersededCannotTakeFastPath() {
        val r = WatchdogProbeResult.Reachable; val n = WatchdogProbeResult.NoResponse; val u = WatchdogProbeResult.Unavailable
        assertFalse(WatchdogRecoveryPolicy.canProbeReserveEarly("openconnect", n, r, false, 9_999, true))
        assertFalse(WatchdogRecoveryPolicy.canProbeReserveEarly("openconnect", n, n, false, 30_000, true))
        assertFalse(WatchdogRecoveryPolicy.canProbeReserveEarly("openconnect", n, u, false, 30_000, true))
        assertFalse(WatchdogRecoveryPolicy.canProbeReserveEarly("openconnect", n, r, true, 30_000, true))
        assertFalse(WatchdogRecoveryPolicy.canProbeReserveEarly("openconnect", n, r, false, 30_000, false))
        assertFalse(WatchdogRecoveryPolicy.canProbeReserveEarly("openconnect", r, r, false, 30_000, true))
        assertFalse(WatchdogRecoveryPolicy.canProbeReserveEarly("openconnect", u, r, false, 30_000, true))
        assertFalse(WatchdogRecoveryPolicy.canProbeReserveEarly("vless", n, r, false, 30_000, true))
    }
    @Test fun twoIndependentFreshFailuresConfirmSelectedPathWithoutParsingErrorText() = runBlocking {
        val urls = mutableListOf<String>(); var closes = 0
        val transport = ProbeTransport(factory = { object : OwnedProbeClient {
            override fun test(tag: String, url: String, timeoutMs: Int): ProbeReply {
                assertEquals("fixture selected", tag); synchronized(urls) { urls.add(url) }
                return ProbeReply.fromCore(0, "fixture ordinary dial failure")
            }
            override fun close() { synchronized(urls) { closes++ } }
        } })
        assertEquals(WatchdogProbeResult.NoResponse, WatchdogSelectedPathProbe(transport).confirm("fixture selected"))
        assertEquals(ConnectionChecks.urls.reversed(), urls)
        withTimeout(2000) { while (closes != 2) delay(1) }
    }
    @Test fun secondIndependentTargetSuccessIncludingZeroDelayPreventsFastRecovery() = runBlocking {
        var calls = 0
        val transport = ProbeTransport(factory = { object : OwnedProbeClient {
            override fun test(tag: String, url: String, timeoutMs: Int) = ProbeReply(0, ++calls == 1)
            override fun close() {}
        } })
        assertEquals(WatchdogProbeResult.Reachable, WatchdogSelectedPathProbe(transport).confirm("fixture"))
        assertEquals(2, calls)
    }
    @Test fun unavailableCommandClientIsNotMisclassifiedAsUnreadyEndpoint() = runBlocking {
        val probe = WatchdogSelectedPathProbe(ProbeTransport(factory = { error("private raw error") }))
        assertEquals(WatchdogProbeResult.Unavailable, probe.confirm("fixture"))
    }
    @Test fun observationExpiresAndEveryIdentityChangeDiscardsTheDecision() {
        val owner = Any(); val id = WatchdogIdentity(owner, 1, "group", "selected", "node", 2)
        val observation = WatchdogObservation(id, 1000)
        assertTrue(observation.current(id, 80_999))
        assertFalse(observation.current(id, 81_001))
        assertFalse(observation.current(id, 999))
        listOf(id.copy(owner = Any()), id.copy(profile = 3), id.copy(selector = "other"), id.copy(selection = "other"),
            id.copy(node = "other"), id.copy(generation = 3), id.copy(network = Any()), id.copy(physicalPath = Any()))
            .forEach { assertFalse(observation.current(it, 2000)) }
    }
    @Test fun acknowledgingOwnSelectionStillRequiresSameSessionProfileAndDeadline() {
        val id = WatchdogIdentity(Any(), 1, "group", "old", "old", 2)
        val observation = WatchdogObservation(id, 1000)
        assertTrue(observation.sessionCurrent(id.copy(selection = "reserve", node = "reserve"), 2000))
        assertFalse(observation.sessionCurrent(id.copy(profile = 2), 2000))
        assertFalse(observation.sessionCurrent(id.copy(generation = 3), 2000))
        assertFalse(observation.sessionCurrent(id, 81_001))
    }
    @Test fun expiredEvidenceCanBeReportedButCannotAuthorizeASelection() {
        val id = WatchdogIdentity(Any(), 1, "group", "node", "node", 2)
        val observation = WatchdogObservation(id, 1000)
        assertTrue(observation.belongsToSession(id))
        assertFalse(observation.sessionCurrent(id, 81_001))
        assertFalse(observation.belongsToSession(id.copy(profile = 2)))
        assertFalse(observation.belongsToSession(id.copy(owner = Any())))
    }

    @Test fun recoveryRequiresHttpsAndSelectedExitEvidence() {
        val r = WatchdogProbeResult.Reachable
        val n = WatchdogProbeResult.NoResponse
        val u = WatchdogProbeResult.Unavailable
        assertEquals(r, combineRouteProbes(r, r))
        assertEquals(n, combineRouteProbes(r, n))
        assertEquals(n, combineRouteProbes(n, r))
        assertEquals(u, combineRouteProbes(r, u))
        assertEquals(u, combineRouteProbes(u, r))
    }

    @Test fun failedPassesScheduleReloadAndConfirmedRecoveryResetsBackoff() {
        val backoff = WatchdogRestartBackoff()
        fun exhaust(at: Long) = repeat(3) { backoff.exhausted(at) }
        repeat(2) { backoff.exhausted(0) }
        assertFalse(backoff.pending())
        backoff.exhausted(100)
        assertFalse(backoff.due(30_099))
        assertTrue(backoff.due(30_100))
        backoff.started()
        assertFalse(backoff.pending())
        exhaust(40_000)
        assertFalse(backoff.due(99_999))
        assertTrue(backoff.due(100_000))
        backoff.started()
        exhaust(110_000)
        assertFalse(backoff.pending())
        backoff.reset()
        exhaust(400_000)
        assertTrue(backoff.due(430_000))
    }

    @Test fun fiveHourMobileOutageStopsAfterTwoReloads() {
        val backoff = WatchdogRestartBackoff()
        var reloads = 0
        val logCycleMs = 371_000L
        for (cycle in 0 until 50) {
            val now = cycle * logCycleMs
            repeat(3) { backoff.exhausted(now) }
            if (backoff.due(now + 120_000)) {
                backoff.started()
                reloads++
            }
        }
        assertEquals(2, reloads)
        assertFalse(backoff.pending())
    }

    @Test fun networkChangeCancelsPendingReloadButKeepsTheSpentAttempt() {
        val backoff = WatchdogRestartBackoff()
        repeat(3) { backoff.exhausted(0) }
        assertTrue(backoff.due(30_000))
        backoff.started()
        repeat(3) { backoff.exhausted(40_000) }
        backoff.networkChanged()
        assertFalse(backoff.pending())
        assertFalse(backoff.due(100_000))
        repeat(3) { backoff.exhausted(110_000) }
        assertFalse(backoff.due(169_999))
        assertTrue(backoff.due(170_000))
        backoff.started()
        backoff.exhausted(180_000)
        assertFalse(backoff.maySearch(299_999))
        assertTrue(backoff.maySearch(300_000))
    }
}
