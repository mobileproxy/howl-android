package io.nekohasekai.sfa.bg

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

data class ReserveMeasurement(val tag: String, val delay: Int?, val completed: Boolean)

/** Keep up to six probes running until the first usable reserve starts the comparison window. */
suspend fun probeReserveBatch(tags: List<String>, timeoutMs: Long, compareMs: Long = 250,
    preferred: Set<String> = emptySet(),
    completed: (ReserveMeasurement) -> Unit = {},
    probe: suspend (String) -> Int?): List<ReserveMeasurement> = coroutineScope {
    val waiting = ArrayDeque(tags.distinct())
    val replies = Channel<ReserveMeasurement>(6)
    val running = mutableMapOf<String, Job>()
    fun launchNext() {
        val tag = waiting.removeFirstOrNull() ?: return
        running[tag] = launch {
            val result = try {
                withTimeoutOrNull(timeoutMs) { ReserveMeasurement(tag, probe(tag), true) }
                    ?: ReserveMeasurement(tag, null, false)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { ReserveMeasurement(tag, null, false) }
            replies.send(result)
        }
    }
    fun accept(reply: ReserveMeasurement, results: MutableList<ReserveMeasurement>) {
        running.remove(reply.tag)
        results.add(reply)
        completed(reply)
    }
    repeat(minOf(6, waiting.size)) { launchNext() }
    val results = mutableListOf<ReserveMeasurement>()
    try {
        while (running.isNotEmpty()) {
            val next = replies.receive()
            accept(next, results)
            if (next.delay == null) {
                launchNext()
                continue
            }
            withTimeoutOrNull(compareMs) {
                while (running.isNotEmpty()) accept(replies.receive(), results)
            }
            if (next.tag !in preferred && results.none { it.tag in preferred && it.delay != null }) {
                withTimeoutOrNull((750 - compareMs).coerceAtLeast(0)) {
                    while (running.keys.any { it in preferred }) {
                        val reply = replies.receive()
                        accept(reply, results)
                        if (reply.tag in preferred && reply.delay != null) break
                    }
                }
            }
            break
        }
        results.toList()
    } finally {
        running.values.forEach { it.cancel() }
    }
}

/** Mix two preferred-city probes with backups, then rank by fresh latency. */
internal fun reserveGroup(remaining: List<String>, preferred: Set<String>, size: Int = 6): List<String> =
    (remaining.filter { it in preferred }.take(2) + remaining.filterNot { it in preferred } + remaining)
        .distinct().take(size)

internal fun rankReserves(results: List<ReserveMeasurement>, preferred: Set<String>): List<ReserveMeasurement> {
    val alive = results.filter { it.delay != null }.sortedBy { it.delay }
    val fastest = alive.firstOrNull()?.delay ?: return emptyList()
    return alive.sortedBy { it.tag !in preferred || it.delay!! - fastest > 250 }
}

internal enum class ReserveSearchOutcome { Recovered, Exhausted, Deadline, Unavailable, Unconfirmed, Superseded }

/** Each measured candidate is consumed once. Probes cancelled by the comparison window
 * get another opportunity after the untouched candidates. */
internal suspend fun searchWatchdogReserves(ordered: List<String>, preferred: Set<String>, current: () -> Boolean,
    measure: suspend (List<String>, Set<String>) -> List<ReserveMeasurement>,
    apply: suspend (ReserveMeasurement) -> WatchdogProbeResult,
    consumed: (String) -> Unit = {}, budgetMs: Long = 60_000, batchSize: Int = 6): ReserveSearchOutcome = withTimeoutOrNull(budgetMs) {
    val remaining = ordered.distinct().toMutableList()
    val deferred = mutableListOf<String>()
    var unresolved = false
    while (remaining.isNotEmpty() || deferred.isNotEmpty()) {
        if (!current()) return@withTimeoutOrNull ReserveSearchOutcome.Superseded
        val group = reserveGroup(if (remaining.isNotEmpty()) remaining else deferred, preferred, batchSize)
        val results = measure(group, group.filter { it in preferred }.toSet())
        if (!current()) return@withTimeoutOrNull ReserveSearchOutcome.Superseded
        results.filter { it.completed && it.delay == null }.forEach { consumed(it.tag) }
        val answered = results.filter { it.completed }.map { it.tag }.toSet()
        if (remaining.isEmpty() && group.any { it !in answered }) unresolved = true
        deferred.removeAll(group.toSet())
        deferred.addAll(group.filter { it in remaining && it !in answered })
        remaining.removeAll(group.toSet())
        for (candidate in rankReserves(results, preferred)) {
            if (!current()) return@withTimeoutOrNull ReserveSearchOutcome.Superseded
            when (apply(candidate)) {
                WatchdogProbeResult.Reachable -> return@withTimeoutOrNull ReserveSearchOutcome.Recovered
                WatchdogProbeResult.NoResponse -> consumed(candidate.tag)
                WatchdogProbeResult.Unavailable -> return@withTimeoutOrNull ReserveSearchOutcome.Unconfirmed
            }
        }
    }
    if (unresolved) ReserveSearchOutcome.Unavailable else ReserveSearchOutcome.Exhausted
} ?: ReserveSearchOutcome.Deadline
