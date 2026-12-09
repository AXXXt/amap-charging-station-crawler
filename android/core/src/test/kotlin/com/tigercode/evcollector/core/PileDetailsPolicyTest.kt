package com.tigercode.evcollector.core

import com.tigercode.evcollector.core.engine.PileDetailsPolicy
import com.tigercode.evcollector.core.model.ChargingPileDetail
import org.junit.Assert.*
import org.junit.Test

class PileDetailsPolicyTest {
    private val rows = listOf(
        ChargingPileDetail(deviceId = "A", status = "空闲", ratedPower = "180kW"),
        ChargingPileDetail(deviceId = "B", status = "充电中", ratedPower = "180kW"),
    )

    @Test fun fullFreshEnumerationIsAccepted() { assertTrue(PileDetailsPolicy.isComplete(2, rows)) }
    @Test fun partialAndUnknownTotalsCannotShrinkHistory() {
        assertFalse(PileDetailsPolicy.isComplete(3, rows))
        assertFalse(PileDetailsPolicy.isComplete(0, rows))
        assertFalse(PileDetailsPolicy.isComplete(1, rows))
    }
    @Test fun unknownStatusAndMissingIdsAreIncomplete() {
        assertFalse(PileDetailsPolicy.isComplete(2, listOf(rows[0], rows[1].copy(status = "未知"))))
        assertFalse(PileDetailsPolicy.isComplete(2, listOf(rows[0], rows[1].copy(deviceId = ""))))
    }
    @Test fun repeatedRowCannotPretendToBeAnotherPile() {
        assertFalse(PileDetailsPolicy.isComplete(2, listOf(rows[0], rows[0])))
    }
}
