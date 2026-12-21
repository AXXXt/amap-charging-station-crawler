package com.tigercode.evcollector.network

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DeviceCommandProcessorTest {
    @Test fun onlyActiveK60NotifiesPeerAndCannotPingPongOnResume() {
        assertFalse(shouldNotifyPeer("23013RK75C", false, null, 10L))
        assertFalse(shouldNotifyPeer("other", true, null, 10L))
        assertTrue(shouldNotifyPeer("23013RK75C", true, null, 10L))
        assertFalse(shouldNotifyPeer("23013RK75C", true, 10L, 15_009L))
        assertTrue(shouldNotifyPeer("23013RK75C", true, 10L, 15_010L))
    }

    @Test fun phoneStartUsesObservedStopAndOnlyQueuesStandardCollectionOnUpdatedServers() {
        val old = Device().control
        assertNull(old.manualStart("AMAP_HOURLY"))
        val stopped = old.copy(manualCommands = true, stopRequired = true,
            deviceCommand = old.deviceCommand!!.copy(action = "STOP", status = "APPLIED"))
        assertNull(stopped.manualStart(null))
        val start = stopped.manualStart("AMAP_HOURLY")!!
        assertEquals("START", start.action)
        assertEquals("AMAP_HOURLY", start.amapMode)
        assertEquals(2L, start.stopGeneration)
        assertEquals(11L, start.observedCommandId)
        val afterFleetStop = stopped.copy(deviceCommand = null, fleetStopRequired = true).manualStart("AMAP_HOURLY")!!
        assertNull(afterFleetStop.observedCommandId)
        assertNotEquals(start.requestId, afterFleetStop.requestId)
    }

    private class Device(val mode: String = "DEVICE_DISPATCH") {
        val command = DeviceCommandDto(11, "START", mode, "QUEUED", 2, true)
        var control = FleetControlDto(supported = true, stopGeneration = 2, releaseComplete = true, deviceCommand = command)
        var receipt: DeviceCommandReceipt? = null
        var starts = 0
        var startedMode: String? = null
        var switchReady = true
        val mapActions = mutableListOf<Boolean>()
        var preparations = 0
        var startPreparations = 0
        var preservingMode = false
        var onPrepare: () -> Unit = {}
        var stops = 0
        val receipts = mutableListOf<String>()
        var onStop: () -> Unit = {}
        var onStart: () -> Unit = {}
        fun processor() = DeviceCommandProcessor(mode, { "server|device" }, { receipt }, { receipt = it },
            { control }, { stops++; onStop() }, { preserve, _, selected -> preservingMode = preserve; startedMode = selected; starts++; onStart() }, { c, status, _ -> receipts.add("${c.commandId}:$status") },
            switchReady = { switchReady },
            switchMap = { open, allowed ->
                assertTrue(allowed()); assertTrue(stops > 0); mapActions.add(open); onPrepare()
            },
            prepareStart = { allowed -> startPreparations++; assertTrue(allowed()); assertEquals(0, starts); onPrepare() },
            prepareRestart = { allowed -> preparations++; assertTrue(allowed()); onPrepare() })
    }

    @Test fun phoneHandoffPreservesSelectedAmapCollectionMode() = runBlocking {
        for (mode in listOf("AMAP_HOURLY", "AMAP_DISPATCH", "PRIORITY_DETAIL")) {
            val target = Device("PRIORITY_DETAIL")
            target.control = target.control.copy(deviceCommand = target.command.copy(mode = mode, switching = true))
            target.processor().apply(target.control)
            assertEquals(mode, target.startedMode)
            assertEquals(1, target.starts)
        }
    }

    @Test fun switchingStopsAndClosesOnlyAfterReleaseThenLaunchesTargetOnce() = runBlocking {
        val source = Device("PRIORITY_DETAIL")
        source.control = source.control.copy(stopRequired = true, deviceCommand = source.command.copy(
            action = "STOP", switching = true, automatic = true))
        source.processor().apply(source.control.copy(releaseComplete = false))
        assertTrue(source.mapActions.isEmpty() && source.receipts.isEmpty())
        source.processor().apply(source.control)
        assertEquals(listOf(false), source.mapActions)
        assertEquals(listOf("11:APPLIED"), source.receipts)
        val target = Device()
        target.control = target.control.copy(deviceCommand = target.command.copy(switching = true))
        repeat(2) { target.processor().apply(target.control) }
        assertEquals(listOf(true), target.mapActions)
        assertEquals(0, target.startPreparations)
        assertEquals(1, target.starts)
        assertFalse(target.preservingMode)
    }

    @Test fun appliedStopCannotCancelManualResumeOnAccessibilityReconnect() {
        val device = Device()
        val stop = device.command.copy(action = "STOP", status = "APPLIED", switching = true)
        val control = device.control.copy(stopRequired = true, deviceCommand = stop)
        assertFalse(control.needsLocalStop(active = false, firstSeen = true))
        assertFalse(control.needsLocalStop(active = false, firstSeen = false))
        assertTrue(control.needsLocalStop(active = true, firstSeen = false))
        assertTrue(control.copy(fleetStopRequired = true).needsLocalStop(false, true))
        assertTrue(control.copy(releaseComplete = false).needsLocalStop(false, true))
        assertFalse(control.copy(deviceCommand = stop.copy(status = "QUEUED")).needsLocalStop(true, true))
    }

    @Test fun switchingRequiresPeerHeartbeatAndStillCurrentStopAfterWake() = runBlocking {
        for (expired in listOf(false, true)) {
            val source = Device()
            val stop = source.command.copy(action = "STOP", switching = true, switchPeerAwake = false)
            source.control = source.control.copy(stopRequired = true, deviceCommand = stop)
            source.onPrepare = {
                source.control = source.control.copy(deviceCommand = stop.copy(switchPeerAwake = true, switchExpired = expired))
            }
            source.processor().apply(source.control)
            assertEquals(listOf(false), source.mapActions)
            assertEquals(listOf(if (expired) "11:FAILED" else "11:APPLIED"), source.receipts)
            assertEquals(0, source.starts)
        }
    }

    @Test fun switchingHonorsRestTimeoutAndStopWhileOpening() = runBlocking {
        for (expired in listOf(false, true)) {
            val target = Device()
            target.switchReady = expired
            target.control = target.control.copy(deviceCommand = target.command.copy(switching = true, switchExpired = expired))
            target.processor().apply(target.control)
            assertEquals(0, target.stops + target.starts)
            assertEquals(listOf("11:FAILED"), target.receipts)
        }
        val target = Device()
        target.control = target.control.copy(deviceCommand = target.command.copy(switching = true))
        target.onPrepare = { target.control = target.control.copy(stopRequired = true, stopGeneration = 3) }
        target.processor().apply(target.control)
        assertEquals(0, target.starts)
        assertTrue(target.receipts.isEmpty())
    }

    @Test fun automaticRestartRequiresFreshLocalReadinessBeforeStopping() = runBlocking {
        val device = Device()
        device.control = device.control.copy(deviceCommand = device.command.copy(action = "RESTART", automatic = true))
        device.processor().apply(device.control)
        assertEquals(listOf("11:FAILED"), device.receipts)
        assertEquals(0, device.preparations + device.starts + device.stops)
    }

    @Test fun startWithoutVerifiedForegroundCannotClaimOrReportSuccess() = runBlocking {
        val device = Device()
        device.onPrepare = { error("未确认采集助手前台") }
        repeat(2) { device.processor().apply(device.control) }
        assertEquals(0, device.starts)
        assertEquals(1, device.startPreparations)
        assertEquals(listOf("11:FAILED", "11:FAILED"), device.receipts)
    }

    @Test fun stopDuringOrdinaryStartHandoffPreventsServiceStart() = runBlocking {
        val device = Device()
        device.onPrepare = { device.control = device.control.copy(stopRequired = true, stopGeneration = 3) }
        device.processor().apply(device.control)
        assertEquals(1, device.startPreparations)
        assertEquals(0, device.starts)
        assertTrue(device.receipts.isEmpty())
    }

    @Test fun bothPlatformModesStartAndAcknowledgeExactlyOnce() = runBlocking {
        for (mode in listOf("DEVICE_DISPATCH", "PRIORITY_DETAIL")) {
            val device = Device(mode)
            val processor = device.processor()
            processor.apply(device.control)
            processor.apply(device.control) // Lost acknowledgement: resend receipt, never restart service.
            assertEquals(1, device.starts)
            assertEquals(1, device.startPreparations)
            assertEquals(listOf("11:APPLIED", "11:APPLIED"), device.receipts)
        }
    }

    @Test fun globalStopOrReleaseBarrierPreventsStart() = runBlocking {
        for (control in listOf(
            Device().control.copy(stopRequired = true),
            Device().control.copy(releaseComplete = false),
            Device().control.copy(stopGeneration = 3),
        )) {
            val device = Device()
            device.processor().apply(control)
            assertEquals(0, device.starts)
            assertTrue(device.receipts.isEmpty())
        }
    }

    @Test fun newStopDuringEngineShutdownCancelsOldStart() = runBlocking {
        val device = Device()
        device.onStop = { device.control = device.control.copy(stopRequired = true,
            deviceCommand = device.command.copy(commandId = 12, action = "STOP")) }
        device.processor().apply(device.control)
        assertEquals(0, device.starts)
        assertTrue(device.receipts.isEmpty())
    }

    @Test fun globalStopAfterStartupStopsAgainAndRejectsStaleReceipt() = runBlocking {
        val device = Device()
        device.onStart = { device.control = device.control.copy(stopGeneration = 3, stopRequired = true, deviceCommand = null) }
        device.processor().apply(device.control)
        assertEquals(1, device.starts)
        assertEquals(2, device.stops)
        assertTrue(device.receipts.isEmpty())
    }

    @Test fun interruptedStartIsFailedWithoutReplayingMapLaunch() = runBlocking {
        val device = Device()
        device.receipt = DeviceCommandReceipt("server|device|2|11", "EXECUTING")
        device.processor().apply(device.control)
        assertEquals(0, device.starts)
        assertEquals(1, device.stops)
        assertEquals(listOf("11:FAILED"), device.receipts)
    }

    @Test fun wrongPlatformModeFailsInsteadOfStartingAnotherCollectionMode() = runBlocking {
        val device = Device()
        device.control = device.control.copy(deviceCommand = device.command.copy(mode = "PRIORITY_DETAIL"))
        device.processor().apply(device.control)
        assertEquals(0, device.starts)
        assertEquals(listOf("11:FAILED"), device.receipts)
    }

    @Test fun stopTakesEffectBeforeReleaseCompletesAndAcknowledgesAfterward() = runBlocking {
        val device = Device()
        device.control = device.control.copy(stopRequired = true, releaseComplete = false,
            deviceCommand = device.command.copy(action = "STOP", releaseComplete = false))
        val processor = device.processor()
        processor.apply(device.control)
        assertEquals(1, device.stops)
        assertTrue(device.receipts.isEmpty())
        device.control = device.control.copy(releaseComplete = true,
            deviceCommand = device.control.deviceCommand!!.copy(releaseComplete = true))
        processor.apply(device.control)
        assertEquals(listOf("11:APPLIED"), device.receipts)
    }

    @Test fun failedStartupStopsAndRetriesOnlyTheFailureReceipt() = runBlocking {
        val device = Device()
        device.onStart = { throw IllegalStateException("无障碍不可用") }
        val processor = device.processor()
        processor.apply(device.control)
        processor.apply(device.control)
        assertEquals(1, device.starts)
        assertEquals(2, device.stops)
        assertEquals(listOf("11:FAILED", "11:FAILED"), device.receipts)
    }

    @Test fun alreadyAcknowledgedCommandDoesNotRestartAfterManualStop() = runBlocking {
        val device = Device()
        device.processor().apply(device.control.copy(deviceCommand = device.command.copy(status = "APPLIED")))
        assertEquals(0, device.starts)
        assertEquals(0, device.stops)
    }

    @Test fun restartPreparesMapOncePreservesModeAndOnlyResendsLostReceipt() = runBlocking {
        for (mode in listOf("DEVICE_DISPATCH", "PRIORITY_DETAIL")) {
            val device = Device(mode)
            device.control = device.control.copy(deviceCommand = device.command.copy(action = "RESTART"))
            val processor = device.processor()
            processor.apply(device.control)
            processor.apply(device.control)
            assertEquals(1, device.preparations)
            assertEquals(0, device.startPreparations)
            assertEquals(1, device.starts)
            assertTrue(device.preservingMode)
            assertEquals(listOf("11:APPLIED", "11:APPLIED"), device.receipts)
        }
    }

    @Test fun restartWaitsForBothReleaseBarriers() = runBlocking {
        val device = Device()
        device.control = device.control.copy(deviceCommand = device.command.copy(action = "RESTART", releaseComplete = false))
        device.processor().apply(device.control)
        assertEquals(0, device.starts)
        assertEquals(0, device.preparations)
        assertTrue(device.receipts.isEmpty())
    }

    @Test fun stopArrivingWhileMapClosesPreventsReopenAndServiceStart() = runBlocking {
        val device = Device()
        device.control = device.control.copy(deviceCommand = device.command.copy(action = "RESTART"))
        device.onPrepare = { device.control = device.control.copy(stopRequired = true,
            deviceCommand = device.command.copy(commandId = 12, action = "STOP")) }
        device.processor().apply(device.control)
        assertEquals(1, device.preparations)
        assertEquals(0, device.starts)
        assertTrue(device.receipts.isEmpty())
    }

    @Test fun shizukuFailureDoesNotStartAndIsNotAutomaticallyRetried() = runBlocking {
        val device = Device()
        device.control = device.control.copy(deviceCommand = device.command.copy(action = "RESTART"))
        device.onPrepare = { error("Shizuku 未授权") }
        val processor = device.processor()
        processor.apply(device.control)
        processor.apply(device.control)
        assertEquals(0, device.starts)
        assertEquals(1, device.preparations)
        assertEquals(listOf("11:FAILED", "11:FAILED"), device.receipts)
    }

    @Test fun interruptedRestartDoesNotRepeatMapControl() = runBlocking {
        val device = Device()
        device.control = device.control.copy(deviceCommand = device.command.copy(action = "RESTART"))
        device.receipt = DeviceCommandReceipt("server|device|2|11", "EXECUTING")
        device.processor().apply(device.control)
        assertEquals(0, device.preparations)
        assertEquals(0, device.starts)
        assertEquals(listOf("11:FAILED"), device.receipts)
    }
}
