package com.tigercode.evcollector.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartbeatReceiptTest {
    @Test fun usesServerAcknowledgementAndMonotonicAge() {
        val caps = mapOf("accessibilityConnected" to true, "health" to mapOf("shizuku" to "READY"))
        val response = mapOf("device" to mapOf("lastHeartbeatAt" to "2026-12-22T06:45:31.100023+00:00", "capabilities" to caps))
        val receipt = requireNotNull(HeartbeatReceipt.from(response, 1_000L))
        assertTrue(receipt.shizukuReady && receipt.accessibilityConnected)
        assertFalse(receipt.isStale(60_999L))
        assertTrue(receipt.isStale(61_000L))
    }

    @Test fun missingOrInvalidResponsesNeverImplyReady() {
        assertNull(HeartbeatReceipt.from(emptyMap(), 0L))
        assertNull(HeartbeatReceipt.from(mapOf("device" to mapOf("lastHeartbeatAt" to "bad")), 0L))
        val response = mapOf("device" to mapOf("lastHeartbeatAt" to "2026-12-22T06:45:31Z"))
        val receipt = requireNotNull(HeartbeatReceipt.from(response, 0L))
        assertFalse(receipt.shizukuReady || receipt.accessibilityConnected)
    }
}
