package com.tigercode.evcollector.core

import com.tigercode.evcollector.core.parser.ChargingStationAlias
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChargingStationAliasTest {
    private val task = "金冠智充·鑫创重卡充电站"
    private val title = "金冠智充充电站(鑫创重卡充电站)"
    private val area = ChargingStationAlias.matchAddress("", "许昌市", "禹州市")

    @Test fun keepsShortSiteWithTruckMarkerAndUnwrapsOnlyTheOperator() {
        for (name in listOf(title, "金冠智充汽车充电站（金冠智充-鑫创重卡充电站）")) {
            assertTrue(ChargingStationAlias.sameSite(task, name))
            assertTrue(ChargingStationAlias.sameSite(name, task))
        }
        val star = "星星充电汽车充电站(星星充电-禹州中联汽车重卡快速充电站)"
        assertTrue(ChargingStationAlias.sameSite(star, "星星充电-禹州中联汽车重卡快速充电站"))
        assertTrue(ChargingStationAlias.sameSite(star, "星星充电(禹州中联汽车重卡快充站)"))
    }

    @Test fun rejectsOtherSiteBrandCategoryPhaseDirectionPowerAndTruncation() {
        for (other in listOf("鑫程瑞重卡", "鑫创", "鑫创重卡二期", "鑫创重卡东", "鑫创重卡240kW", "鑫创重卡2号", "鑫创…重卡")) {
            assertFalse(other, ChargingStationAlias.sameSite(task, title.replace("鑫创重卡", other)))
        }
        assertFalse(ChargingStationAlias.sameSite(task, title.replace("金冠智充", "云快充")))
        assertFalse(ChargingStationAlias.sameSite(task, title.replace("站)", "站二期)")))
        assertFalse(ChargingStationAlias.sameSite("金冠智充·重卡充电站", "金冠智充充电站(重卡充电站)"))
        assertFalse(ChargingStationAlias.sameSite(task, "金冠智充充电站(鑫创重卡充电…)"))
    }

    @Test fun supportsCountyLevelCityWithoutInventingAStreet() {
        assertEquals("许昌市禹州市", area)
        assertEquals(area, ChargingStationAlias.matchAddress("禹州市", "许昌", "禹州市"))
        assertTrue(ChargingStationAlias.matchesAddress(area, "距您81.8km\n河南省 许昌市 禹州市 南环路东段"))
        assertTrue(ChargingStationAlias.matchesAddress(area, "24小时营业 驾车81.8公里 河南省-许昌市-禹州市-南环路东段"))
        for (other in listOf("", "河南省许昌市", "郑州市禹州市南环路", "河北省许昌市禹州市", "许昌市长葛市南环路", "禹州市\n长葛市")) {
            assertFalse(other, ChargingStationAlias.matchesAddress(area, other))
        }
        assertFalse(ChargingStationAlias.matchesAddress("", "许昌市禹州市"))
    }

    @Test fun missingAddressAllowedOnlyAfterRowVerificationAndNeverOnConflict() {
        val address = ChargingStationAlias.matchAddress("河南省许昌市禹州市南环路东段", "许昌市", "禹州市")
        assertEquals("河南省许昌市禹州市南环路东段", address)
        assertTrue(ChargingStationAlias.matchesAddress(address, "禹州市南环路东段"))
        assertFalse(ChargingStationAlias.matchesAddress(address, "禹州市南环路西段"))
        assertTrue(ChargingStationAlias.matchesAddress(address, "营业中", verifiedRow = true))
        assertFalse(ChargingStationAlias.matchesAddress(address, "河南省-许昌市-长葛市-南环路东段", verifiedRow = true))
    }
}
