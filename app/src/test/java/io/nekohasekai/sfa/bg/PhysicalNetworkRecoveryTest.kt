package io.nekohasekai.sfa.bg

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PhysicalNetworkRecoveryTest {
    @Test fun resultIsStaleWhenAndroidLostOrReplacedTheLinkBeforeTheCallback() {
        val bound = PhysicalNetworkSnapshot("wifi", "first-route", validated = true)
        assertTrue(bound.matchesLivePath(bound.copy(validated = false)))
        assertFalse(bound.matchesLivePath(PhysicalNetworkSnapshot()))
        assertFalse(bound.matchesLivePath(bound.copy(link = "new-route")))
        assertFalse(bound.matchesLivePath(bound.copy(captivePortal = true)))
    }

    @Test fun linkReadyOnSameNetworkTriggersCheck() {
        val waiting = PhysicalNetworkSnapshot<String, String>().available("wifi")
        val ready = waiting.withLink("wifi", "route-v1")
        assertEquals(PhysicalLinkState.WaitingForLink, waiting.linkState)
        assertEquals(PhysicalLinkState.Ready, ready.linkState)
        assertNotEquals(waiting, ready)
        assertEquals(ready, ready.withLink("wifi", "route-v1"))
        assertNotEquals(ready, ready.withLink("wifi", "route-v2"))
        assertNotEquals(ready, ready.withCapabilities("wifi", validated = true, captivePortal = false))
    }

    @Test fun lostPathWithDelayedLinkPropertiesDoesNotRetainOldRoute() {
        val wifi = PhysicalNetworkSnapshot<String, String>().available("wifi").withLink("wifi", "wifi-route")
        val mobile = wifi.lost("wifi").available("mobile")
        assertEquals(PhysicalLinkState.WaitingForLink, mobile.linkState)
        assertEquals(mobile, mobile.withLink("wifi", "late-wifi-route"))
        assertEquals(mobile, mobile.lost("wifi"))
        assertNull(mobile.link)
        assertEquals(PhysicalLinkState.NoNetwork, mobile.lost("mobile").linkState)
    }

    @Test fun effectiveRequestedCellularPathReportsRouteChangesAndLossWithoutDefaultEvent() {
        val cellular = RequestedCellularPath<String, String>().available("mobile")
        val ready = cellular.withLink("mobile", "mobile-route-v1")
        assertTrue(ready.affectsEffectivePath("mobile", cellular))
        val newRoute = ready.withLink("mobile", "mobile-route-v2")
        assertTrue(newRoute.affectsEffectivePath("mobile", ready))
        val captive = newRoute.withCapabilities("mobile", validated = false, captivePortal = true)
        assertTrue(captive.affectsEffectivePath("mobile", newRoute))
        assertFalse(captive.affectsEffectivePath("wifi", newRoute))
        val lost = captive.lost("mobile")
        assertTrue(lost.affectsEffectivePath("mobile", captive))
        assertFalse(lost.isAvailable("mobile"))
        assertEquals(lost, lost.withLink("mobile", "late-route"))
        assertTrue(lost.available("mobile").isAvailable("mobile"))
    }

    @Test fun secondPhysicalCandidateCanRecoverWhileFirstIsStillBlocked() = runTest {
        val probed = mutableListOf<String>()
        val result = probePhysicalAlternatives(listOf("bad", "good", "extra"), { true }) {
            probed.add(it)
            if (it == "bad") awaitCancellation()
            delay(120)
            WatchdogProbeResult.Reachable
        }
        assertEquals(listOf("bad", "good"), probed)
        assertEquals("good", result)
        assertEquals(120L, currentTime)
    }

    @Test fun alternativePassHasOneDeadlineAndDiscardsStaleResults() = runTest {
        assertNull(probePhysicalAlternatives(listOf(1, 2), { true }) { awaitCancellation() })
        assertEquals(8_000L, currentTime)
        var current = true
        assertNull(probePhysicalAlternatives(listOf(1), { current }) {
            current = false
            WatchdogProbeResult.Reachable
        })
    }
}
