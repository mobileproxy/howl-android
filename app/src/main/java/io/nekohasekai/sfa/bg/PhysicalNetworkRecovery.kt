package io.nekohasekai.sfa.bg

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal enum class PhysicalLinkState { NoNetwork, WaitingForLink, Ready }

/** Capabilities and link properties belong to the network that reported them. */
internal data class PhysicalNetworkSnapshot<N : Any, L : Any>(
    val network: N? = null,
    val link: L? = null,
    val validated: Boolean = false,
    val captivePortal: Boolean = false,
) {
    val linkState: PhysicalLinkState
        get() = when {
            network == null -> PhysicalLinkState.NoNetwork
            link == null -> PhysicalLinkState.WaitingForLink
            else -> PhysicalLinkState.Ready
        }

    fun matchesLivePath(live: PhysicalNetworkSnapshot<N, L>): Boolean =
        linkState == PhysicalLinkState.Ready && network == live.network && link == live.link &&
            captivePortal == live.captivePortal

    fun available(next: N): PhysicalNetworkSnapshot<N, L> =
        if (network == next) this else PhysicalNetworkSnapshot(network = next)

    fun withLink(from: N, value: L?): PhysicalNetworkSnapshot<N, L> =
        if (network == from) copy(link = value) else this

    fun withCapabilities(from: N, validated: Boolean, captivePortal: Boolean): PhysicalNetworkSnapshot<N, L> =
        if (network == from) copy(validated = validated, captivePortal = captivePortal) else this

    fun lost(from: N): PhysicalNetworkSnapshot<N, L> =
        if (network == from) PhysicalNetworkSnapshot() else this
}

/** Keep the requested LTE callbacks distinct from Android's default-network callbacks. */
internal data class RequestedCellularPath<N : Any, L : Any>(
    val snapshot: PhysicalNetworkSnapshot<N, L> = PhysicalNetworkSnapshot(),
    private val lostNetworks: Set<N> = emptySet(),
) {
    fun available(network: N): RequestedCellularPath<N, L> =
        copy(snapshot = snapshot.available(network), lostNetworks = lostNetworks - network)

    fun withLink(network: N, link: L): RequestedCellularPath<N, L> =
        copy(snapshot = snapshot.withLink(network, link))

    fun withCapabilities(network: N, validated: Boolean, captivePortal: Boolean): RequestedCellularPath<N, L> =
        copy(snapshot = snapshot.withCapabilities(network, validated, captivePortal))

    fun lost(network: N): RequestedCellularPath<N, L> =
        copy(snapshot = snapshot.lost(network), lostNetworks = lostNetworks + network)

    fun isAvailable(network: N): Boolean = network !in lostNetworks

    fun snapshotFor(network: N): PhysicalNetworkSnapshot<N, L>? = snapshot.takeIf { it.network == network }

    fun affectsEffectivePath(network: N, previous: RequestedCellularPath<N, L>): Boolean =
        isAvailable(network) != previous.isAvailable(network) || snapshotFor(network) != previous.snapshotFor(network)
}

/** Race a bounded pair so one stalled interface cannot consume the other probe's deadline. */
internal suspend fun <T : Any> probePhysicalAlternatives(
    candidates: List<T>,
    isCurrent: () -> Boolean,
    probe: suspend (T) -> WatchdogProbeResult,
): T? = withTimeoutOrNull(8_000L) {
    coroutineScope {
        val selected = candidates.distinct().take(2)
        if (selected.isEmpty() || !isCurrent()) return@coroutineScope null
        val results = Channel<Pair<T, WatchdogProbeResult>>(selected.size)
        val jobs = selected.map { candidate ->
            launch { results.send(candidate to probe(candidate)) }
        }
        try {
            repeat(jobs.size) {
                val (candidate, result) = results.receive()
                if (!isCurrent()) return@coroutineScope null
                if (result == WatchdogProbeResult.Reachable) return@coroutineScope candidate
            }
            null
        } finally {
            jobs.forEach { it.cancel() }
        }
    }
}
