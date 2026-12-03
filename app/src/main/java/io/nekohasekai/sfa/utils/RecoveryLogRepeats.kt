package io.nekohasekai.sfa.utils

/** Callers opt in per stable observation identity. Service and route transitions are written immediately. */
internal class RecoveryLogRepeats {
    data class Event(val category: String, val message: String, val wallMs: Long)

    private data class Series(val event: Event, val scope: Any, val firstElapsedMs: Long,
        var lastWallMs: Long, var count: Int = 1)

    private var series: Series? = null

    fun record(category: String, message: String, wallMs: Long, elapsedMs: Long,
        repeatScope: Any? = null): List<Event> {
        val previous = series
        if (previous != null && previous.scope == repeatScope &&
            previous.event.category == category && previous.event.message == message &&
            elapsedMs - previous.firstElapsedMs in 0 until 60_000L) {
            previous.count++
            previous.lastWallMs = wallMs
            return emptyList()
        }
        val summary = flush()
        val event = Event(category, message, wallMs)
        if (repeatScope != null) series = Series(event, repeatScope, elapsedMs, wallMs)
        return listOfNotNull(summary, event)
    }

    fun flush(): Event? {
        val previous = series
        series = null
        if (previous == null || previous.count < 2) return null
        val first = previous.event
        return Event(first.category,
            "${first.message} · repeatCount=${previous.count} firstWallMs=${first.wallMs} lastWallMs=${previous.lastWallMs}",
            previous.lastWallMs)
    }
}
