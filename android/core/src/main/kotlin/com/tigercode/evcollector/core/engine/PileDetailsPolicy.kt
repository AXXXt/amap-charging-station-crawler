package com.tigercode.evcollector.core.engine

import com.tigercode.evcollector.core.model.ChargingPileDetail

/** Only a fully enumerated fresh list may replace a station's historical equipment. */
object PileDetailsPolicy {
    private val knownStatuses = setOf("空闲", "充电中", "使用中", "占用", "已占用", "占用中", "已满", "故障", "离线", "维护中", "预约", "不可用")

    fun isComplete(expected: Int, piles: List<ChargingPileDetail>): Boolean =
        expected > 0 && piles.size == expected &&
            piles.all { it.deviceId.isNotBlank() && it.status.trim() in knownStatuses } &&
            piles.map { Triple(it.deviceId.trim(), it.chargingType, it.ratedPower) }.distinct().size == piles.size
}
