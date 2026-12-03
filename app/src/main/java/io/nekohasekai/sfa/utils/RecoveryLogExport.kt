package io.nekohasekai.sfa.utils

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Shared diagnostics are reconstructed from allowlisted fields. Raw lines stay on the device. */
internal object RecoveryLogExport {
    private val header = Regex("""^([+-]\d{2}:?\d{2} \d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2})\s+([A-Z]+)\s+(.*)$""")
    private val brokenStamp = Regex("""^[+-]\d\S*\s+\d{4}-""")
    private val eventHeader = Regex("""^\[([^]]+)]\s+(.*)$""")
    private val version = Regex("""^Howl (\d{1,4}(?:\.\d{1,4}){1,3}(?: \(\d{1,10}\))?)\s+·""")
    private val sdk = Regex(""" · Android [^·\r\n]{1,30} \(SDK (\d{1,3})\) ·""")
    private val profile = Regex(""" · профиль «([^»\r\n]+)»""")
    private val exit = Regex("""(?:outbound|endpoint)/([a-z0-9_-]+)\[([^]\r\n]+)]""")
    private val network = Regex("""(?:\bсеть |интерфейс → )([a-z][a-z0-9_.-]{0,31})(?=\s|$)""", RegexOption.IGNORE_CASE)
    private val dialInterface = Regex("""\bdial ([a-z][a-z0-9_.-]{0,31}) \(\d+\):""", RegexOption.IGNORE_CASE)
    private val field = Regex("""(?<!\S)([a-zA-Z][a-zA-Z0-9]*)=(-?[A-Za-z0-9_][A-Za-z0-9_-]*)(?=\s|$)""")
    private val levels = setOf("EVENT", "ERROR", "WARN", "INFO", "DEBUG", "TRACE", "FATAL", "PANIC")
    private val categories = setOf("сторож", "сеть", "узел", "старт", "стоп", "профиль", "ядро", "reliability", "питание")
    private val protocols = setOf("direct", "vless", "hysteria2", "shadowsocks", "shadowtls", "openconnect",
        "wireguard", "anytls", "trojan", "vmess", "socks", "http", "tuic", "naive")
    private val coreCauses = linkedMapOf(
        "no available network interface" to "NO_INTERFACE",
        "endpoint is not ready" to "ENDPOINT_NOT_READY",
        "network is unreachable" to "NETWORK_UNREACHABLE",
        "no route to host" to "NO_ROUTE",
        "connection refused" to "REFUSED",
        "connection reset" to "RESET",
        "software caused connection abort" to "CONNECTION_ABORT",
        "context deadline exceeded" to "DEADLINE",
        "DTLS dead peer detection expired" to "DTLS_PEER_TIMEOUT",
        "i/o timeout" to "TIMEOUT",
        "certificate" to "CERTIFICATE",
    )
    private val numbers = setOf("elapsedMs", "firstElapsedMs", "lastElapsedMs", "count", "attempts", "droppedSummaries",
        "scheduled", "completed", "alive", "bestMs", "status",
        "sessionAgeMs", "sinceNetworkChangeMs", "sinceDozeMs", "readyMs", "firstVpnMs",
        "startupMs", "coreReadyMs", "serviceAgeMs", "previousSessionAgeMs", "sinceNetworkMs",
        "previousExitSinceNetworkChangeMs", "previousExitSinceDozeChangeMs",
        "repeatCount", "firstWallMs", "lastWallMs")
    private val numeric = Regex("""\d{1,19}""")
    private val signedExitStatus = setOf("exitStatus", "previousExitStatus")
    private val probe = setOf("Reachable", "NoResponse", "Unavailable", "NotChecked")
    private val outcomes = mapOf(
        "cause" to setOf("NONE", "UNKNOWN", "NO_PHYSICAL_NETWORK", "CAPTIVE_NETWORK", "PHYSICAL_REQUESTS_FAILED",
            "SELECTED_REQUESTS_FAILED", "SYSTEM_NAME_RESOLUTION", "HTTPS_REQUEST_FAILED", "TLS_HANDSHAKE_FAILED",
            "PROBE_UNAVAILABLE", "UNSUPPORTED_EXIT", "PROFILE_INVALID", "EVIDENCE_EXPIRED", "PROCESS_EXIT"),
        "result" to setOf("FAILED", "UNAVAILABLE", "RECOVERED", "CANCELLED"),
        "previousExitKind" to setOf("UNKNOWN", "UNSUPPORTED", "PLANNED", "MATCHED"),
        "previousExitReason" to setOf("UNKNOWN", "EXIT_SELF", "SIGNALED", "LOW_MEMORY", "CRASH", "NATIVE_CRASH", "ANR",
            "INITIALIZATION_FAILURE", "PERMISSION_CHANGE", "EXCESSIVE_RESOURCE", "USER_REQUESTED", "USER_STOPPED",
            "DEPENDENCY_DIED", "OTHER", "FREEZER", "PACKAGE_STATE_CHANGE", "PACKAGE_UPDATED", "MEMORY_LIMITER", "ANOMALY"),
        "previousCause" to setOf("UNCONFIRMED"),
        "plannedStop" to setOf("ACTIVE", "USER", "REVOKE", "RELOAD", "FAILURE"),
        "startKind" to setOf("USER", "STICKY", "GUARD_RESTART", "CONFIG_RELOAD", "BOOT", "PACKAGE_UPDATE"),
        "startTrigger" to setOf("STICKY", "GUARD_RESTART"),
        "serviceRestore" to setOf("START_REJECTED"),
        "serviceMilestone" to setOf("CORE_READY", "SERVICE_READY", "FIRST_VPN_VERIFIED"),
        "networkRestoration" to setOf("VPN_VERIFIED"),
        "physicalLink" to setOf("NoNetwork", "WaitingForLink", "Ready"),
        "routeConfirmation" to probe,
        "selectedProbe" to probe,
        "routeHttps" to probe,
        "physicalProbe" to probe,
        "tlsProbe" to probe,
        "probe" to probe,
        "systemDns" to setOf("Resolved", "Failed", "Unknown"),
        "systemHttp" to setOf("Expected", "UnexpectedStatus", "HandshakeFailure", "TransportFailure", "Unknown"),
        "selected_exit" to setOf("responding"),
        "system_check" to setOf("unconfirmed"),
        "check" to setOf("deadline", "unavailable"),
        "rollback" to setOf("true", "false"),
        "reloadApplied" to setOf("true", "false"),
        "restartPending" to setOf("true", "false"),
        "coreRecoveryApplied" to setOf("true", "false"),
        "coreRecovery" to setOf("START"),
        "reserveSearch" to setOf("Exhausted", "Deadline", "Recovered", "Unavailable", "Stale"),
        "networkRecovery" to setOf("NOT_COMMITTED", "WAIT_COOLDOWN_OR_PATH", "NO_CONFIRMED_ALTERNATE"),
        "preferredReturn" to setOf("ACKNOWLEDGED"),
        "oldFlows" to setOf("RETAINED"),
    )

    private data class Record(val instant: Long?, val level: String, val message: String, var details: Int = 0)
    private data class Entry(val instant: Long?, val text: String, val repeatable: Boolean = false)
    private data class Burst(val first: Entry, var last: Entry, var count: Int = 1)

    private fun inputFormat() = SimpleDateFormat("Z yyyy-MM-dd HH:mm:ss", Locale.US).apply { isLenient = false }

    private fun parseHeader(line: String, input: SimpleDateFormat): Record? {
        val (date, level, message) = header.matchEntire(line)?.destructured ?: return null
        val normalized = if (date[3] == ':') date.removeRange(3, 4) else date
        val instant = runCatching { input.parse(normalized)?.time }.getOrNull()
        return Record(instant, level.takeIf(levels::contains) ?: "UNKNOWN", message)
    }

    /** The input order breaks ties; each source has its own continuation boundary. */
    fun build(sources: List<String>): String {
        val input = inputFormat()
        val records = mutableListOf<Record>()
        for (source in sources) {
            var previous: Record? = null
            for (line in source.lineSequence().filterNot(String::isBlank)) {
                val record = parseHeader(line, input)
                if (record != null) {
                    previous = record
                    records += previous
                } else if (previous == null || brokenStamp.containsMatchIn(line)) {
                    previous = Record(null, "UNKNOWN", "")
                    records += previous
                } else {
                    previous.details++
                }
            }
        }
        return render(records.sortedBy { it.instant ?: Long.MAX_VALUE }, "[invalid-time]")
    }

    /** Live core and hook entries may only have a relative time or a local clock value. */
    fun buildViewer(entries: List<Pair<String, String>>): String {
        val input = inputFormat()
        val records = entries.mapNotNull { (level, message) ->
            val lines = message.lineSequence().filterNot(String::isBlank).iterator()
            if (!lines.hasNext()) return@mapNotNull null
            val first = lines.next()
            val record = parseHeader(first, input)
                ?: Record(null, level.takeIf { it in levels && it != "EVENT" } ?: "UNKNOWN", first)
            while (lines.hasNext()) {
                lines.next()
                record.details++
            }
            record
        }
        return render(records, "[no-absolute-time]")
    }

    private fun render(records: List<Record>, missingTime: String): String {
        val output = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        fun stamp(instant: Long?) = instant?.let { output.format(Date(it)) } ?: missingTime
        val aliases = Aliases()
        return buildString {
            var burst: Burst? = null
            fun flush() {
                burst?.takeIf { it.count > 1 }?.let {
                    appendLine("${stamp(it.last.instant)} REPEATED count=${it.count} " +
                        "first=${stamp(it.first.instant)} last=${stamp(it.last.instant)} ${it.first.text}")
                }
                burst = null
            }
            for (record in records) {
                val entry = aliases.entry(record)
                val current = burst
                if (current != null && entry.repeatable && current.first.text == entry.text &&
                    entry.instant != null && current.first.instant != null &&
                    entry.instant - current.first.instant < 60_000L) {
                    current.last = entry
                    current.count++
                } else {
                    flush()
                    appendLine("${stamp(entry.instant)} ${entry.text}")
                    if (entry.repeatable) burst = Burst(entry, entry)
                }
            }
            flush()
        }.trimEnd()
    }

    private class Aliases {
        private val labels = mutableMapOf<String, MutableMap<String, String>>()

        private fun alias(kind: String, raw: String) = labels.getOrPut(kind) { linkedMapOf() }
            .let { values -> values.getOrPut(raw) { "$kind-${values.size + 1}" } }

        private fun path(message: String): String? {
            val name = (dialInterface.find(message) ?: network.find(message))?.groupValues?.get(1) ?: return null
            val transport = when {
                name.startsWith("wlan") -> "wifi"
                name.startsWith("rmnet") || name.startsWith("ccmni") -> "cellular"
                name.startsWith("eth") -> "ethernet"
                else -> "unknown"
            }
            return "path=${alias("path", name)} transport=$transport"
        }

        fun entry(record: Record): Entry {
            val suffix = if (record.details > 0) " detailLines=${record.details}" else ""
            if (record.level == "EVENT") return Entry(record.instant, event(record.message) + suffix)
            val msg = record.message
            val cause = coreCauses.entries.firstOrNull { (fragment, _) -> msg.contains(fragment, ignoreCase = true) }?.value
            val protocol = exit.find(msg)?.takeIf { it.groupValues[1] in protocols }
            val decoration = buildList {
                if (msg.contains("process DNS packet", ignoreCase = true)) add("operation=dns")
                if (msg.contains("retrying while CSTP remains active")) add("operation=dtls cstp=active")
                protocol?.let { add("protocol=${it.groupValues[1]} exit=${alias("exit", it.groupValues[2])}") }
                path(msg)?.let(::add)
            }
            val text = (listOf(record.level, "cause=${cause ?: "UNCLASSIFIED"}") + decoration).joinToString(" ")
            return Entry(record.instant, text + suffix,
                record.level in setOf("ERROR", "WARN") && cause != null && record.details == 0)
        }

        private fun event(line: String): String {
            val (category, msg) = eventHeader.matchEntire(line)?.destructured ?: return "EVENT [unknown]"
            if (category !in categories) return "EVENT [unknown]"
            val fields = buildList {
                when (category) {
                    "старт" -> {
                        version.find(msg)?.let { add("version=${it.groupValues[1]}") }
                        sdk.find(msg)?.let { add("sdk=${it.groupValues[1]}") }
                        profile.find(msg)?.let { add("profile=${alias("profile", it.groupValues[1])}") }
                    }
                    "сторож", "reliability", "стоп", "ядро", "сеть" -> {
                        if (msg.startsWith("сбой ·")) add("event=route_failed")
                        for (match in field.findAll(msg)) {
                            val (key, value) = match.destructured
                            when {
                                value in outcomes[key].orEmpty() -> add("$key=$value")
                                key in numbers && numeric.matches(value) && value.toLongOrNull() != null -> add("$key=$value")
                                key in signedExitStatus && value.toIntOrNull() != null -> add("$key=$value")
                                key == "sessionId" -> add("session=${alias("session", value)}")
                            }
                        }
                        path(msg)?.let(::add)
                    }
                    "питание" -> when {
                        "телефон уснул" in msg -> add("event=doze_enter")
                        "телефон проснулся" in msg -> add("event=doze_exit")
                    }
                }
            }
            return (listOf("EVENT [$category]") + fields).joinToString(" ")
        }
    }
}
