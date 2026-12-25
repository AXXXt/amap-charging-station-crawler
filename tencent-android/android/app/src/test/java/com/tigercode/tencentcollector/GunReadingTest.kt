package com.tigercode.tencentcollector

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GunReadingTest {
    @Test fun offlineGunsCountOnceAndKeepTheOriginalLabelOnlyLocally() {
        val guns=linkedMapOf<String,JSONObject>()
        fun add(i: Int, state: String, dots: String="...") {
            val gun=checkNotNull(parseGunReading("设备编号TEST${dots}${1000+i}",state,.97f))
            guns[gun.getString("display_id")]=gun.put("type",if (i<34) "超充" else "快充")
        }
        repeat(42) { i -> add(i,if (i<30 || i in 34..37) "空闲" else "占用充电中") }
        for (dots in listOf("...","…")) for (i in 42..43) add(i,"离网",dots)
        val card=GunCard.counts(listOf("超","空闲30","/34","400kW/1000V","快","空闲4","/10","160kW/1000V"))
        assertEquals(card,guns.values.count { it.getString("status")=="空闲" } to guns.size)
        assertEquals(2,guns.values.count { it.optString("raw_status")=="离网" })
        val result=JSONObject().put("requested_fields",PILES).put("status","OK").put("guns_valid",true)
            .put("gun_total",44).put("guns",JSONArray(guns.values))
        val payload=recoveryPayload(result)
        val sent=payload.getJSONArray("guns").objects()
        assertEquals(44,payload.getInt("gunTotal"))
        assertEquals(44,sent.size)
        assertEquals(2,sent.count { it.getString("status")=="离线" })
        assertTrue(sent.none { it.has("raw_status") || it.has("ocr_confidence") })
        assertFalse(recoveryPayload(result.put("guns_valid",false)).has("guns"))
    }

    @Test fun offlineIsAnExactAliasAndDoesNotRelaxOcrValidation() {
        val id="设备编号TEST0001"
        for (state in listOf("离线","占用未充电","故障","空闲","未知")) {
            val gun=checkNotNull(parseGunReading(id,state,.90f))
            assertEquals(state,gun.getString("status"))
            assertFalse(gun.has("raw_status"))
        }
        assertNull(parseGunReading(id,"离网",.89f))
        assertNull(parseGunReading("设备编号TEST..01","离网",.99f))
        for (label in listOf("离网中","离冈","未联网","")) assertNull(parseGunReading(id,label,.99f))
    }
}
