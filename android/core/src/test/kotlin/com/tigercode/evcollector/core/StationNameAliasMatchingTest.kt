package com.tigercode.evcollector.core

import com.tigercode.evcollector.core.engine.StationCardCapturePolicy
import com.tigercode.evcollector.core.engine.StationMatcher
import com.tigercode.evcollector.core.model.NodeSnapshot
import com.tigercode.evcollector.core.parser.StationDetailScope
import com.tigercode.evcollector.core.parser.XmlSnapshotParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StationNameAliasMatchingTest {
    private val task = "特来电汽车充电站(特来电洛阳栾川冷水镇锦荣铁塔充换电站)"
    private val actual = "特来电汽车充电站(特来电栾川县冷水镇锦荣铁塔充电站)"
    private val address = "河南省洛阳市栾川县冷水镇六道庵"
    private val actualAddress = "河南省洛阳市栾川县冷水镇郭陶线与S521交叉口向西50米·地上｜交叉口西50米"

    private fun root(xml: String): NodeSnapshot = checkNotNull(XmlSnapshotParser.parse(xml))
    private fun card(name: String, location: String = actualAddress, top: Int = 400): String = """
        <node clickable="true" content-desc="$name" bounds="[0,$top][1080,${top + 400}]">
            <node text="$location" />
            <node text="停车费：停车免费" />
            <node text="1.10元/度" />
        </node>
    """.trimIndent()
    private fun snapshot(vararg cards: String): NodeSnapshot =
        root("""<hierarchy bounds="[0,0][1080,2280]">${cards.joinToString("")}</hierarchy>""")
    private fun captured(): NodeSnapshot = root(checkNotNull(javaClass.getResource("/amap/jinrong-tower-search.xml")).readText())

    private val truckTask = "金冠智充·鑫创重卡充电站"
    private val truckTitle = "金冠智充充电站(鑫创重卡充电站)"
    private val truckArea = "许昌市禹州市"
    private val truckAddress = "河南省 许昌市 禹州市 南环路东段"

    @Test fun truckAliasWorksInBothListsAndFollowsTheSiteNotItsRank() {
        val valid = card(truckTitle, truckAddress, 850)
        val rows = snapshot(card(truckTitle.replace("鑫创", "鑫程瑞"), truckAddress), valid)
        for (match in listOf(StationMatcher.bestMatch(rows, truckTask, truckArea),
            StationMatcher.bestSuggestionMatch(rows, truckTask, truckArea))) {
            assertEquals(1050, checkNotNull(match).centerY)
            assertTrue(match.isNameAlias)
            assertEquals(truckTitle, match.detailStationName(truckTask))
        }
        val exact = snapshot(card(truckTitle, truckAddress), card(truckTask, truckAddress, 850))
        assertEquals(truckTask, StationMatcher.bestMatch(exact, truckTask, truckArea)?.description)
        assertEquals(truckTask, StationMatcher.bestSuggestionMatch(exact, truckTask, truckArea)?.description)
    }

    @Test fun truckAliasRejectsAmbiguityAndCannotBorrowTheNextRowsCounty() {
        val other = card(truckTitle.replace("鑫创", "鑫程瑞"), truckAddress, 850)
        for (rows in listOf(
            snapshot(card(truckTitle, ""), other),
            snapshot(card(truckTitle, truckAddress.replace("禹州市", "长葛市")), other),
            snapshot(card(truckTitle, truckAddress), card(truckTitle, truckAddress, 850)),
        )) {
            assertNull(StationMatcher.bestMatch(rows, truckTask, truckArea))
            assertNull(StationMatcher.bestSuggestionMatch(rows, truckTask, truckArea))
        }
        assertNull(StationMatcher.bestMatch(snapshot(card(truckTitle, truckAddress)), truckTask))
    }

    @Test fun truckDetailMayReturnToFlatTitleButRecommendationsCannotProveTheSite() {
        val info = """<node text="电站信息" /><node text="营业时间" /><node text="24小时营业" /><node text="1.10元/度" />"""
        val actual = """<node text="$truckTask" />"""
        assertNotNull(StationCardCapturePolicy.read(snapshot(actual, info), truckTitle))
        assertTrue(StationDetailScope.hasSiteTitle(snapshot(actual, info), truckTitle, truckArea))
        val otherCounty = """<node text="河南省许昌市长葛市南环路东段" />"""
        assertFalse(StationDetailScope.hasSiteTitle(snapshot(actual, otherCounty, info), truckTitle, truckArea))
        assertNull(StationCardCapturePolicy.read(snapshot(info, """<node text="相似服务推荐" />""", actual), truckTitle))
        assertNull(StationCardCapturePolicy.read(snapshot(actual.replace("鑫创", "鑫程瑞"), info), truckTitle))
    }

    @Test
    fun capturedPhoneScreenMatchesFirstCardWithAddressBackedAlias() {
        val match = checkNotNull(StationMatcher.bestMatch(captured(), task, address))
        assertEquals(actual, match.description)
        assertEquals(481, match.centerY)
        assertTrue(match.isNameAlias)
        assertEquals(actual, match.detailStationName(task))
    }

    @Test
    fun capturedPhoneScreenDoesNotGuessWithoutTaskAddress() {
        assertNull(StationMatcher.bestMatch(captured(), task))
    }

    @Test
    fun sameAliasAlsoWorksForSuggestionMatching() {
        val row = snapshot(card(actual))
        val match = checkNotNull(StationMatcher.bestSuggestionMatch(row, task, address))
        assertEquals(actual, match.description)
        assertTrue(match.isNameAlias)
        assertNull(StationMatcher.bestSuggestionMatch(row, task))
    }

    @Test
    fun candidatePositionDoesNotDetermineAliasMatch() {
        val wrong = "特来电汽车充电站(特来电栾川县冷水镇春喜重卡充电站)"
        val match = StationMatcher.bestMatch(snapshot(card(wrong), card(actual, top = 850)), task, address)
        assertEquals(actual, match?.description)
        assertEquals(1050, match?.centerY)
    }

    @Test
    fun otherStationsOnCapturedScreenRemainDistinct() {
        val wrongNames = listOf(
            "特来电汽车充电站(特来电栾川县冷水镇春喜重卡充电站)",
            "特来电汽车充电站(特来电洛阳栾川三川锦荣重卡充电站)",
            "特来电汽车充电站(特来电洛阳栾川冷水拓元重卡充电站)",
            "特来电汽车充电站(特来电洛阳栾川县大清沟充电站)",
        )
        for (wrong in wrongNames) {
            val row = snapshot(card(wrong))
            assertNull(wrong, StationMatcher.bestMatch(row, task, address))
            assertNull(wrong, StationMatcher.bestSuggestionMatch(row, task, address))
        }
    }

    @Test
    fun optionalProvinceCityCountySuffixAndRepeatedBrandAreCompatible() {
        for (name in listOf(
            "特来电充电站(栾川县冷水镇锦荣铁塔充电站)",
            "特来电汽车充电站(特来电河南省洛阳市栾川县冷水镇锦荣铁塔充电站)",
            "特来电汽车充电站(特来电洛阳市栾川县冷水镇锦荣铁塔充换电站)",
        )) {
            assertEquals(name, StationMatcher.bestMatch(snapshot(card(name)), task, address)?.description)
        }
    }

    @Test
    fun aliasWorksInReverseDirection() {
        val match = StationMatcher.bestMatch(snapshot(card(task)), actual, address)
        assertEquals(task, match?.description)
        assertTrue(checkNotNull(match).isNameAlias)
    }

    @Test
    fun changingBrandTownshipStationMarkerOrRoadNumberDoesNotMatch() {
        for (name in listOf(
            actual.replace("特来电", "云快充"),
            actual.replace("冷水镇", "三川镇"),
            actual.replace("锦荣铁塔", "锦荣重卡"),
            actual.replace("锦荣铁塔", "锦荣铁塔二号"),
            actual.replace("栾川县", "嵩县"),
            "特来电充电站(栾川县冷水镇S522锦荣铁塔充电站)",
        )) {
            assertNull(name, StationMatcher.bestMatch(snapshot(card(name)), task, address))
        }
        val numberedTask = task.replace("锦荣铁塔", "S521锦荣铁塔")
        val wrongRoad = actual.replace("锦荣铁塔", "S522锦荣铁塔")
        assertNull(StationMatcher.bestMatch(snapshot(card(wrongRoad)), numberedTask, address))
    }

    @Test
    fun conflictingProvinceCityOrCountyInAddressRejectsAlias() {
        for (wrongAddress in listOf(
            actualAddress.replace("河南省", "河北省"),
            actualAddress.replace("洛阳市", "郑州市"),
            actualAddress.replace("栾川县", "嵩县"),
        )) {
            assertNull(wrongAddress, StationMatcher.bestMatch(snapshot(card(actual, wrongAddress)), task, address))
            assertNull(wrongAddress, StationMatcher.bestSuggestionMatch(snapshot(card(actual, wrongAddress)), task, address))
        }
    }

    @Test
    fun incorrectOrIncompleteTaskAddressCannotSupplyAdministrativeAlias() {
        for (unsupported in listOf("", "河南省洛阳市", "河南省洛阳市嵩县冷水镇", task)) {
            assertNull(unsupported, StationMatcher.bestMatch(snapshot(card(actual)), task, unsupported))
        }
    }

    @Test
    fun shortGenericAndTruncatedNamesCannotCreateAliases() {
        for ((target, candidate) in listOf(
            task to actual.replace("铁塔充电站)", "铁塔充电..."),
            task.replace("铁塔充换电站)", "铁塔充换...") to actual,
            task.replace("冷水镇锦荣铁塔", "重卡") to actual.replace("冷水镇锦荣铁塔", "重卡"),
            task to "特来电汽车充电站",
            task to "汽车充电站",
        )) {
            assertNull("$target / $candidate", StationMatcher.bestMatch(snapshot(card(candidate)), target, address))
        }
    }

    @Test
    fun exactNameRetainsPriorityOverGeographicAlias() {
        val match = checkNotNull(StationMatcher.bestMatch(snapshot(card(actual), card(task, top = 850)), task, address))
        assertEquals(task, match.description)
        assertEquals(1000, match.score)
        assertFalse(match.isNameAlias)
    }

    @Test
    fun resolvedAliasSupportsDetailVerificationAndLiveFieldReading() {
        val match = checkNotNull(StationMatcher.bestMatch(captured(), task, address))
        val detail = snapshot("""
            <node text="$actual" />
            <node text="电站信息" />
            <node text="营业时间" />
            <node text="24小时营业" />
            <node text="当前电价" />
            <node text="1.10元/度" />
            <node text="快充 空2/4" />
        """.trimIndent())
        // The original name must not be used to reject the successfully opened alias.
        assertNull(StationCardCapturePolicy.read(detail, task))
        assertNotNull(StationCardCapturePolicy.read(detail, match.detailStationName(task)))
    }

    @Test
    fun strictTruncatedMatchKeepsOriginalFullNameForDetailVerification() {
        val truncated = task.replace("铁塔充换电站)", "铁塔充换...")
        val match = checkNotNull(StationMatcher.bestMatch(snapshot(card(truncated)), task, address))
        assertFalse(match.isNameAlias)
        assertEquals(task, match.detailStationName(task))
    }
}
