package com.tigercode.tencentcollector

import com.tigercode.tencentcollector.StopWindow.Phase
import org.junit.Assert.*
import org.junit.Test

/** Replay window observations with a monotonic clock. No real pauses, gestures or network. */
class StopWindowTest {
    private val app="collector"
    private var now=0L
    private fun gate(phase: Phase=Phase.MAP, high: Boolean=true) =
        StopWindow(app,high,phase,{ now },{ now+=it;check(now<600_000) { "unbounded wait" } })
    private fun interrupted(block: () -> Unit) {
        assertEquals("INTERRUPTED",assertThrows(Halt::class.java,block).status)
    }

    @Test fun repeatedMapActivitiesDoNotPauseOrConsumeAttempts() {
        val gate=gate(Phase.COLLECT)
        repeat(100) { gate.await(check={},readOwner={ MAP },onPause={ fail("map still visible") }) }
        assertEquals(0L,now)
    }

    @Test fun repeatedRelaunchesResumeTheSameWait() {
        val gate=gate()
        var pauses=0
        repeat(100) {
            val owners=listOf(null,"com.miui.home","com.miui.securitycenter","com.android.systemui",app,null,MAP).iterator()
            gate.await(check={},readOwner={ owners.next() },onPause={ pauses++ })
            assertFalse(owners.hasNext())
        }
        assertEquals(100,pauses)
    }

    @Test fun foregroundRecoveryDiscardsInFlightActionButNotSession() {
        val gate=gate(Phase.COLLECT)
        val owners=listOf(null,"other.app",MAP).iterator()
        var taps=0
        assertThrows(Retry::class.java) {
            gate.await(check={},readOwner={ owners.next() })
            taps++
        }
        assertEquals(0,taps)
        assertFalse(owners.hasNext())
        gate.await(check={},readOwner={ MAP }) // fresh station/page check
    }

    @Test fun unrelatedAppIsNeverReadyAndChangingOwnersCannotExtendTimeout() {
        val windows=listOf(null,"com.miui.home","other.app","com.android.systemui")
        var count=0
        interrupted { gate().await(check={},readOwner={ windows[count++%windows.size] }) }
        assertTrue(now in 8000L..8150L)
        now=0
        interrupted { gate(Phase.COLLECT).await(check={},readOwner={ "other.app" }) }
        assertTrue(now in 8000L..8150L)
    }

    @Test fun longControlScreenVisitsDoNotConsumeTheTransitionBudget() {
        for (phase in listOf(Phase.OPENING,Phase.MAP)) {
            now=0
            var pauses=0
            gate(phase).await(check={},readOwner={ when {
                now<120_000 -> app
                now<126_000 -> "com.miui.home"
                else -> MAP
            } },onPause={ pauses++ })
            assertEquals(126_000L,now)
            assertEquals(1,pauses)
        }
        now=0
        interrupted { gate().await(check={},readOwner={ if (now<120_000) app else "other.app" }) }
        assertTrue(now in 128_000L..128_150L)
    }

    @Test fun longPauseDuringCollectionChecksTheLeaseAndDiscardsOldAction() {
        var beats=0
        var pauses=0
        assertThrows(Retry::class.java) {
            gate(Phase.COLLECT).await(check={ beats++ },readOwner={ if (now<120_000) app else MAP },
                onPause={ pauses++ })
        }
        assertEquals(120_000L,now)
        assertEquals(481,beats)
        assertEquals(1,pauses)
    }

    @Test fun startupHasItsOwnBudgetAndDoesNotCountAsInterruptedAction() {
        gate(Phase.OPENING).await(check={},readOwner={ if (now<24_000) "com.miui.securitycenter" else MAP })
        assertEquals(24_000L,now)
        now=0
        interrupted { gate(Phase.OPENING).await(check={},readOwner={ null }) }
        assertEquals(30_000L,now)
        now=0
        interrupted { gate(Phase.OPENING,false).await(check={},readOwner={ app }) }
        assertEquals(12_000L,now)
    }

    @Test fun standbyAllowsOnlyTheCollectorOrAnAlreadyOpenMap() {
        val gate=gate(Phase.STANDBY)
        gate.await(check={},readOwner={ if (now<3_000) null else app })
        gate.await(check={},readOwner={ MAP })
        assertEquals(3000L,now)
        interrupted { gate.await(check={},readOwner={ "other.app" }) }
    }

    @Test fun offlineBackoffBeatsWithoutReadingWindowsThenRequiresTrustedForeground() {
        var beats=0
        var reads=0
        gate(Phase.STANDBY).await(60_000,{ beats++ },{ reads++;app })
        assertEquals(60_000L,now)
        assertEquals(121,beats)
        assertEquals(1,reads)
        now=0
        gate(Phase.STANDBY).await(20_000,{}, { if (now<21_000) "com.android.systemui" else MAP })
        assertTrue(now in 21_000L..21_150L)
        now=0
        interrupted { gate(Phase.STANDBY).await(12_000,{}, { "other.app" }) }
        assertTrue(now in 20_000L..20_150L)
    }

    @Test fun stopInterruptsIdlePollWithoutWaitingForItsDeadline() {
        val error=assertThrows(Halt::class.java) {
            gate(Phase.STANDBY).await(12_000,{ if (now>=500) throw Halt("STOPPED","stop") },
                { error("must not inspect UI after stop") })
        }
        assertEquals("STOPPED",error.status)
        assertEquals(500L,now)
    }

    @Test fun stopLockOrFleetFenceTakesPriorityEvenOnRecoveryPoll() {
        for (reason in listOf("STOPPED","NEEDS_HUMAN","FLEET_STOPPED")) {
            now=0
            val error=assertThrows(Halt::class.java) {
                gate(Phase.COLLECT).await(check={ if (now>=60_000) throw Halt(reason,"stop") },
                    readOwner={ if (now<60_000) app else MAP })
            }
            assertEquals(reason,error.status)
            assertEquals(60_000L,now)
        }
    }

    @Test fun ordinaryModeDoesNotReplayAfterSwitchingBack() {
        val normal=gate(high=false)
        interrupted { normal.await(check={},readOwner={ "other.app" }) }
        assertEquals(0L,now)
        interrupted { normal.await(check={},readOwner={ if (now<150) null else MAP }) }
        assertEquals(150L,now)
        now=0
        interrupted { normal.await(check={},readOwner={ app }) }
        assertEquals(30_000L,now)
    }
}
