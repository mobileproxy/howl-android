package io.nekohasekai.sfa.utils

import org.junit.Assert.*
import org.junit.Test

class RecoveryLogExportTest {
    @Test fun ordersByInstantAcrossOffsetsAndKeepsContinuations() {
        val later = "+0300 2026-12-03 18:26:35 ERROR network is unreachable"
        val earlier = "+04:00 2026-11-27 17:52:36 WARN no route to host\n    details"
        val sameInstant = "-05:00 2026-11-27 08:52:36 ERROR connection refused"
        val lines = RecoveryLogExport.build(listOf(later, earlier, sameInstant)).lines()
        assertTrue(lines[0].startsWith("2026-11-27T13:52:36Z WARN"))
        assertTrue(lines[0].contains("detailLines=1"))
        assertTrue(lines[1].startsWith("2026-11-27T13:52:36Z ERROR"))
        assertTrue(lines[2].startsWith("2026-12-03T15:26:35Z ERROR"))
    }

    @Test fun orphanedContinuationAndInvalidStampStartSeparateRecords() {
        val before = "+0300 2026-12-03 18:26:35 ERROR network is unreachable"
        val after = "private orphan line\n+0400 2026-11-99 17:52:36 WARN no route to host"
        val lines = RecoveryLogExport.build(listOf(before, after)).lines()
        assertEquals(3, lines.size)
        assertFalse(lines.first().contains("detailLines"))
        assertTrue(lines[1].startsWith("[invalid-time]"))
        assertTrue(lines[2].startsWith("[invalid-time]"))
        assertFalse(lines.joinToString().contains("private orphan"))
    }

    @Test fun onlyTypedFieldsAndPerExportAliasesLeaveTheApp() {
        val input = listOf(
            "+0300 2026-12-03 18:00:00 EVENT [старт] Howl 1.0.9 (833) · Android 17 (SDK 37) · профиль «Personal Name»",
            "+0300 2026-12-03 18:00:01 EVENT [сеть] интерфейс → wlan42",
            "+0300 2026-12-03 18:00:02 ERROR using outbound/shadowsocks[Private Region]: dial wlan42 (5): dial tcp [2001:db8::1]:443: no route to host",
            "+0300 2026-12-03 18:00:03 ERROR using outbound/shadowsocks[Private Region]: dial wlan42 (5): dial tcp 198.51.100.12:443: connection refused",
            "+0300 2026-12-03 18:00:04 EVENT [reliability] routeConfirmation=Reachable elapsedMs=113 token=bearer-secret sessionId=session-private",
            "+0300 2026-12-03 18:00:05 WARN peer(peer-private): https://private.example/path/123e4567-e89b-12d3-a456-426614174000?token=link-secret",
        ).joinToString("\n")
        val output = RecoveryLogExport.build(listOf(input))
        val secrets = listOf("Personal Name", "Private Region", "2001:db8::1", "198.51.100.12", "wlan42",
            "bearer-secret", "session-private", "peer-private", "private.example", "123e4567-e89b-12d3-a456-426614174000", "link-secret")
        secrets.forEach { assertFalse(it, output.contains(it)) }
        assertEquals(2, Regex("""\bexit=exit-1\b""").findAll(output).count())
        assertEquals(3, Regex("""\bpath=path-1\b""").findAll(output).count())
        assertTrue(output.contains("transport=wifi"))
        assertTrue(output.contains("version=1.0.9 (833) sdk=37 profile=profile-1"))
        assertTrue(output.contains("routeConfirmation=Reachable elapsedMs=113"))
    }

    @Test fun compactsBurstAcrossRotationsAndPreservesRecoveryBoundary() {
        val firstRotation = (0 until 180).joinToString("\n") { error(it) }
        val rest = (180 until 369).joinToString("\n") { error(it) }
        val boundary = "+0000 2026-12-03 18:01:00 EVENT [сторож] routeConfirmation=Reachable elapsedMs=2000"
        val lines = RecoveryLogExport.build(listOf(firstRotation, "$rest\n$boundary")).lines()
        assertEquals(3, lines.size)
        assertTrue(lines[0].startsWith("2026-12-03T18:00:00Z ERROR"))
        assertTrue(lines[1].contains("count=369 first=2026-12-03T18:00:00Z last=2026-12-03T18:00:59Z"))
        assertTrue(lines[2].contains("routeConfirmation=Reachable elapsedMs=2000"))
    }

    @Test fun keepsTypedNetworkProbeAndLifecycleEvidence() {
        val input = listOf(
            "+0000 2026-12-03 18:00:00 EVENT [сеть] physicalLink=WaitingForLink · интерфейс → wlan42",
            "+0000 2026-12-03 18:00:01 EVENT [сторож] networkRecovery=NO_CONFIRMED_ALTERNATE count=2",
            "+0000 2026-12-03 18:00:02 EVENT [сторож] selectedProbe=Reachable routeHttps=NoResponse " +
                "physicalProbe=NotChecked tlsProbe=Unavailable systemDns=Resolved systemHttp=HandshakeFailure",
            "+0000 2026-12-03 18:00:03 EVENT [reliability] serviceMilestone=FIRST_VPN_VERIFIED elapsedMs=550",
            "+0000 2026-12-03 18:00:04 EVENT [reliability] previousExitStatus=-3 previousSessionAgeMs=1000 " +
                "previousExitSinceNetworkChangeMs=101 previousExitSinceDozeChangeMs=303",
            "+0000 2026-12-03 18:00:05 EVENT [reliability] networkRestoration=VPN_VERIFIED elapsedMs=600",
            "+0000 2026-12-03 18:00:06 EVENT [сеть] physicalLink=private elapsedMs=-3",
        ).joinToString("\n")
        val lines = RecoveryLogExport.build(listOf(input)).lines()
        assertTrue(lines[0].contains("physicalLink=WaitingForLink path=path-1 transport=wifi"))
        assertTrue(lines[1].contains("networkRecovery=NO_CONFIRMED_ALTERNATE count=2"))
        assertTrue(lines[2].contains("selectedProbe=Reachable routeHttps=NoResponse physicalProbe=NotChecked " +
            "tlsProbe=Unavailable systemDns=Resolved systemHttp=HandshakeFailure"))
        assertTrue(lines[3].contains("serviceMilestone=FIRST_VPN_VERIFIED elapsedMs=550"))
        assertTrue(lines[4].contains("previousExitStatus=-3 previousSessionAgeMs=1000 " +
            "previousExitSinceNetworkChangeMs=101 previousExitSinceDozeChangeMs=303"))
        assertTrue(lines[5].contains("networkRestoration=VPN_VERIFIED elapsedMs=600"))
        assertTrue(lines[6].endsWith("EVENT [сеть]"))
    }

    @Test fun changingPathOrCauseFlushesSummaryBeforeNewEvent() {
        val input = listOf(error(0), error(1),
            "+0000 2026-12-03 18:00:01 EVENT [сеть] интерфейс → rmnet1",
            error(10), error(11).replace("no route to host", "connection refused"),
        ).joinToString("\n")
        val lines = RecoveryLogExport.build(listOf(input)).lines()
        assertEquals(5, lines.size)
        assertTrue(lines[1].contains("count=2"))
        assertTrue(lines[2].contains("transport=cellular"))
        assertTrue(lines[4].contains("cause=REFUSED"))
    }

    @Test fun redactsViewerEntriesWithRelativeMissingAndFullTimestamps() {
        val entries = listOf(
            "WARN" to "WARN[0024] peer(private-peer): dial tcp 198.51.100.12:443: no route to host\nprivate stack",
            "ERROR" to "ERROR[16:02:13] [private-hook]: dial [2001:db8::1]:443: connection refused",
            "WARN" to "process DNS packet: context deadline exceeded https://private.example/config?token=secret",
            "INFO" to "+0300 2026-12-03 18:00:04 EVENT [сеть] physicalLink=Ready · интерфейс → wlan42",
        )
        val lines = RecoveryLogExport.buildViewer(entries).lines()
        assertEquals(4, lines.size)
        assertTrue(lines[0].endsWith("WARN cause=NO_ROUTE detailLines=1"))
        assertTrue(lines[1].endsWith("ERROR cause=REFUSED"))
        assertTrue(lines[2].endsWith("WARN cause=DEADLINE operation=dns"))
        assertEquals("2026-12-03T15:00:04Z EVENT [сеть] physicalLink=Ready path=path-1 transport=wifi", lines[3])
        listOf("private", "198.51.100.12", "2001:db8::1", "secret", "wlan42").forEach { value ->
            assertFalse(value, lines.any { it.contains(value) })
        }
    }

    @Test fun coalescesRepeatedEventsBeforeDiskAndFlushesWhenScopeChanges() {
        val repeats = RecoveryLogRepeats()
        val rows = mutableListOf<RecoveryLogRepeats.Event>()
        repeat(369) { index ->
            rows += repeats.record("сторож", "no internet", 10_000L + index * 100, index * 100L, "network 1")
        }
        assertEquals(1, rows.size)
        rows += repeats.record("сторож", "no internet", 50_000, 40_000, "network 2")
        rows += repeats.record("сторож", "routeConfirmation=Reachable", 50_001, 40_001)
        assertEquals(4, rows.size)
        assertEquals("no internet", rows[0].message)
        assertTrue(rows[1].message.contains("repeatCount=369 firstWallMs=10000 lastWallMs=46800"))
        assertEquals("no internet", rows[2].message)
        assertTrue(rows[3].message.contains("routeConfirmation=Reachable"))
        assertNull(repeats.flush())
    }

    @Test fun emitsPeriodicAndExportSnapshotsWithoutDoubleCounting() {
        val repeats = RecoveryLogRepeats()
        assertEquals(1, repeats.record("сторож", "no internet", 1_000, 0, "scope").size)
        assertTrue(repeats.record("сторож", "no internet", 2_000, 1_000, "scope").isEmpty())
        val next = repeats.record("сторож", "no internet", 61_000, 60_000, "scope")
        assertEquals(2, next.size)
        assertTrue(next[0].message.contains("repeatCount=2"))
        assertTrue(repeats.record("сторож", "no internet", 63_000, 62_000, "scope").isEmpty())
        assertTrue(repeats.flush()?.message?.contains("repeatCount=2") == true)
        assertNull(repeats.flush())
    }

    private fun error(index: Int): String =
        "+0000 2026-12-03 18:00:${(index * 59 / 368).toString().padStart(2, '0')} ERROR " +
            "using outbound/shadowsocks[Private Node]: dial wlan42 (5): no route to host"
}
