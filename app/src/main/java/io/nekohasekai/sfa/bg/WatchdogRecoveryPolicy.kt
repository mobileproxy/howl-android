package io.nekohasekai.sfa.bg

import io.nekohasekai.sfa.connections.ProbeTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

object WatchdogRecoveryPolicy {
    fun canProbeReserveEarly(protocol: String?, selected: WatchdogProbeResult, physical: WatchdogProbeResult,
        captive: Boolean, sinceStartMs: Long, current: Boolean): Boolean =
        protocol.equals("openconnect", ignoreCase = true) && selected == WatchdogProbeResult.NoResponse &&
            physical == WatchdogProbeResult.Reachable && !captive &&
            sinceStartMs >= WatchdogRules.MIN_FIRST_CHECK_MS && current
}

data class WatchdogIdentity(val owner: Any, val profile: Long, val selector: String?, val selection: String?,
    val node: String?, val generation: Long, val network: Any? = null, val physicalPath: Any? = null)

class WatchdogObservation(val identity: WatchdogIdentity, val startedAt: Long) {
    companion object { const val DEADLINE_MS = 80_000L }
    fun current(other: WatchdogIdentity, now: Long): Boolean = identity == other && now - startedAt in 0..DEADLINE_MS
    // Selection may change as a result of OUR acknowledged commit. Everything else still matches.
    fun belongsToSession(other: WatchdogIdentity): Boolean = identity.copy(selection = other.selection, node = other.node) == other
    fun sessionCurrent(other: WatchdogIdentity, now: Long): Boolean =
        belongsToSession(other) && now - startedAt in 0..DEADLINE_MS
}

/** Limit core reloads until the VPN responds again. Keep probing without reloading. */
class WatchdogRestartBackoff {
    private companion object {
        const val MAX_RELOADS = 2
        const val FIRST_RELOAD_DELAY_MS = 30_000L
        const val RESERVE_RECHECK_MS = 120_000L
    }

    private var exhausted = 0
    private var reloads = 0
    private var dueAt: Long? = null
    private var requiresStoppedCore = false
    private var nextSearchAt = 0L

    @Synchronized fun exhausted(now: Long) {
        if (reloads >= MAX_RELOADS) {
            nextSearchAt = now + RESERVE_RECHECK_MS
            return
        }
        if (++exhausted >= 3) scheduleIfIdle(now)
    }

    @Synchronized fun scheduleIfIdle(now: Long, stoppedCore: Boolean = false): Boolean {
        if (reloads >= MAX_RELOADS) return false
        if (dueAt == null) dueAt = now + (FIRST_RELOAD_DELAY_MS shl reloads)
        if (stoppedCore) requiresStoppedCore = true
        return true
    }

    @Synchronized fun pending() = dueAt != null
    @Synchronized fun pendingForLiveRoute() = dueAt != null && !requiresStoppedCore

    @Synchronized fun coreReady() {
        if (requiresStoppedCore) networkChanged()
    }
    @Synchronized fun due(now: Long) = dueAt?.let { now >= it } == true
    @Synchronized fun maySearch(now: Long) = now >= nextSearchAt

    @Synchronized fun started() {
        reloads++
        exhausted = 0
        dueAt = null
        requiresStoppedCore = false
    }

    /** A new network makes old probe results stale, but repeated handoffs do not grant more reloads. */
    @Synchronized fun networkChanged() {
        exhausted = 0
        dueAt = null
        requiresStoppedCore = false
        nextSearchAt = 0L
    }

    @Synchronized fun reset() {
        reloads = 0
        networkChanged()
    }
}

/** The selector proof rules out a bypass-only success. HTTPS exercises the Android VPN path. */
internal fun combineRouteProbes(selected: WatchdogProbeResult, https: WatchdogProbeResult): WatchdogProbeResult =
    when {
        selected == WatchdogProbeResult.NoResponse -> WatchdogProbeResult.NoResponse
        selected == WatchdogProbeResult.Unavailable -> WatchdogProbeResult.Unavailable
        else -> https
    }

class WatchdogSelectedPathProbe(private val transport: ProbeTransport, private val timeoutMs: Long = 9400) {
    private data class Reply(val delay: Int?)
    suspend fun confirm(tag: String): WatchdogProbeResult = try {
        // Attempt 2 tries both independent targets; a local IPC failure is not a failed endpoint.
        when (val reply = withTimeoutOrNull(timeoutMs) { Reply(transport.measure(tag, 2)) }) {
            null -> WatchdogProbeResult.Unavailable
            else -> if (reply.delay == null) WatchdogProbeResult.NoResponse else WatchdogProbeResult.Reachable
        }
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { WatchdogProbeResult.Unavailable }
}
