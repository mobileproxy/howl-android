package io.nekohasekai.sfa.bg

import io.nekohasekai.sfa.connections.SoftSwitch
import io.nekohasekai.sfa.connections.SwitchOutcome
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class WatchdogGroupsTest {
    private val selector = WatchdogGroup("gone", mapOf("auto" to null, "direct" to null, "backup" to 0))
    private val groups = WatchdogGroups("main", "auto", selector, null)
    private val eligible = setOf("backup")

    @Test fun missingManualSelectionCanStartReserveSearchButWorkingSelectionCannot() {
        assertTrue(groups.canSearchMissingExit(true, false, eligible))
        val working = groups.copy(selector = selector.copy(selected = "backup"))
        assertEquals(SelectedExit.Checkable, working.exit)
        assertFalse(working.canSearchMissingExit(true, false, eligible))
    }

    @Test fun autoCannotInheritANodeFromThePreviousSnapshotOrAnotherGroup() {
        val automatic = groups.copy(selector = selector.copy(selected = "auto"))
        val working = automatic.copy(auto = WatchdogGroup("old", mapOf("old" to 10)))
        assertEquals("old", working.node)
        assertEquals(SelectedExit.Checkable, working.exit)
        assertNull(automatic.node)
        assertTrue(automatic.canSearchMissingExit(true, false, eligible))

        val staleLeaf = automatic.copy(auto = WatchdogGroup("backup", mapOf("other" to 20)))
        assertEquals(SelectedExit.Missing, staleLeaf.exit)
        assertTrue(staleLeaf.canSearchMissingExit(true, false, eligible))
        assertTrue(staleLeaf.copy(auto = WatchdogGroup(null, mapOf("other" to 20)))
            .canSearchMissingExit(true, false, eligible))
    }

    @Test fun unavailableGroupsUnsupportedExitAndIneligibleCandidatesCannotStartSearch() {
        val unavailable = groups.copy(selector = null)
        assertEquals(SelectedExit.Unknown, unavailable.exit)
        assertFalse(unavailable.canSearchMissingExit(true, false, eligible))
        val direct = groups.copy(selector = selector.copy(selected = "direct"))
        assertEquals(SelectedExit.Unsupported, direct.exit)
        assertFalse(direct.canSearchMissingExit(true, false, eligible))
        assertFalse(groups.canSearchMissingExit(null, false, eligible))
        assertFalse(groups.canSearchMissingExit(false, false, eligible))
        assertFalse(groups.canSearchMissingExit(true, true, eligible))
        assertFalse(groups.canSearchMissingExit(true, false, setOf("direct", "auto", "foreign")))
    }

    @Test fun reserveForExplicitlyEmptySelectionCanCommitOnlyWhileContextIsCurrent() = runTest {
        val choices = SoftSwitch()
        val ticket = choices.automatic()!!
        val emptySelection = groups.copy(selector = selector.copy(selected = null))
        assertTrue(emptySelection.canSearchMissingExit(true, false, eligible))

        var selected: String? = null
        assertEquals(SwitchOutcome.Switched, choices.select(ticket, "backup", null, { selected },
            stillCurrent = { true }, probe = { 10 }, commit = { selected = "backup" }))
        assertEquals("backup", selected)
        assertEquals(SwitchOutcome.Stale, choices.select(ticket, "other", null, { selected },
            probe = { 10 }, commit = { error("The selection is no longer empty") }))

        selected = null
        assertEquals(SwitchOutcome.Stale, choices.select(ticket, "backup", null, { selected },
            probe = { choices.manual(); 10 }, commit = { error("Manual selection took priority") }))
    }
}
