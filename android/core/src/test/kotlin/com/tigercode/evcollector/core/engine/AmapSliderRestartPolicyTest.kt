package com.tigercode.evcollector.core.engine

import com.tigercode.evcollector.core.engine.AmapSliderRestartPolicy as Policy
import org.junit.Assert.*
import org.junit.Test

class AmapSliderRestartPolicyTest {
    @Test fun rateLimitTakesPrecedenceOverFeedbackLinkOnMi8Lite() {
        val page = "访问被拒绝\n你的操作过于频繁，请稍后再试\n点我反馈 >"
        assertEquals("点我反馈", HumanVerificationDetector.find(page))
        assertEquals("操作过于频繁", Policy.rateLimitPhrase(page))
        assertEquals(Policy.Decision.RESTART, Policy.afterRateLimitWait(page, 1))
        assertEquals("操作过于频繁", Policy.rateLimitPhrase("你的操 作过于\n频繁，请稍后再试"))
        assertEquals("请求过于频繁", Policy.rateLimitPhrase("请求过于频繁"))
    }

    @Test fun doNotMistakeVerificationOrFeedbackAloneForRateLimit() {
        for (text in listOf("点我反馈 >", "访问被拒绝", "网络失败，请稍后再试", "账号已被封禁 操作过于频繁 点我反馈",
            "操作过于频繁 安全验证", "操作过于频繁 请选择符合描述的图片 点我反馈", "操作过于频繁 滑块验证")) {
            assertNull(text, Policy.rateLimitPhrase(text))
        }
        for (page in listOf("访问被拒绝", "安全验证", "操作过于频繁 账号异常", "操作过于频繁 滑块验证")) {
            assertEquals(Policy.Decision.MANUAL, Policy.afterRateLimitWait(page, 1))
        }
    }

    @Test fun rateLimitReopensImmediatelyAndWaitsTwoMinutesFromConfirmedLaunch() {
        val requested = Policy.requested(7, rateLimited = true)
        val opening = Policy.afterStop(100L, 7, requested.rateLimited)
        assertEquals(Policy.Phase.REOPENING, opening.phase)
        assertEquals(0L, Policy.remainingMs(opening, 100L))
        assertEquals(opening, Policy.advance(opening, 999_999L))
        val warming = Policy.afterOpen(2_000L, 7, opening.rateLimited)
        assertTrue(warming.rateLimited)
        assertEquals(120_000L, Policy.remainingMs(warming, 2_000L))
        assertEquals(warming, Policy.restore(warming, 7))
        assertEquals(Policy.requested(8, true), Policy.restore(warming, 8))
        assertNotNull(Policy.advance(warming, 121_999L))
        assertNull(Policy.advance(warming, 122_000L))
    }

    @Test fun rateLimitSwitchesOnlyIfStillBlockedAfterTwoRestarts() {
        val page = "访问被拒绝 你的操作过于频繁，请稍后再试 点我反馈 >"
        assertEquals(Policy.Decision.RESTART, Policy.onRateLimit(0))
        assertEquals(Policy.Decision.RESTART, Policy.afterRateLimitWait(page, 1))
        assertEquals(Policy.Decision.MANUAL, Policy.afterRateLimitWait("操作过于频繁 账号异常", 2))
        assertEquals(Policy.Decision.SWITCH_TO_BAIDU, Policy.afterRateLimitWait(page, 2))
        assertEquals(Policy.Decision.SWITCH_TO_BAIDU, Policy.onRateLimit(4))
    }

    @Test fun healthyHomeAfterSecondLaunchDoesNotResetBudget() {
        for (count in 1..2) {
            assertEquals(Policy.Decision.RESUME, Policy.afterRateLimitWait("高德地图 搜索地点 充电站", count))
        }
        assertEquals(Policy.Decision.SWITCH_TO_BAIDU, Policy.onRateLimit(2))
    }

    @Test fun sliderAndRetryPageRequestRestartWithoutGesture() {
        listOf("请滑动下方滑块完成验证", "向右 拖动验证", "拖动滑块填充拼图", "请点我重试", "点击框体重试").forEach {
            assertTrue(it, Policy.isSliderChallenge(it))
        }
    }
    @Test fun ordinaryDetailAndGenericVerificationDoNotTriggerRestart() {
        listOf("充电站 电价0.85元 空闲3", "安全验证", "请选择符合描述的图片", "网络加载失败").forEach {
            assertFalse(it, Policy.isSliderChallenge(it))
        }
    }
    @Test fun bannedAccountStillRequiresManualAttentionEvenWithSliderText() {
        assertFalse(Policy.isSliderChallenge("账户异常 请拖动滑块"))
        assertFalse(Policy.isSliderChallenge("账号已被封禁 滑块验证"))
    }
    @Test fun failedStopDoesNotStartRestOrAutomaticallyAdvance() {
        val waitingForStop = Policy.requested(7)
        assertEquals(Policy.Phase.STOPPING, Policy.advance(waitingForStop, 9_999_999L)?.phase)
        assertEquals(0L, waitingForStop.deadlineElapsedMs)
    }
    @Test fun restStartsAtConfirmedStopAndLastsFullTwoMinutes() {
        val stopped = Policy.afterStop(50_000L, 7)
        assertEquals(120_000L, Policy.remainingMs(stopped, 50_000L))
        assertEquals(Policy.Phase.RESTING, Policy.advance(stopped, 169_999L)?.phase)
        assertEquals(Policy.Phase.REOPENING, Policy.advance(stopped, 170_000L)?.phase)
    }
    @Test fun failedLaunchDoesNotAdvanceToCollection() {
        val opening = Policy.advance(Policy.afterStop(50_000L, 7), 170_000L)!!
        assertEquals(Policy.Phase.REOPENING, Policy.advance(opening, 9_999_999L)?.phase)
    }
    @Test fun warmupStartsAtConfirmedLaunchNotAtRestDeadline() {
        val launched = Policy.afterOpen(210_000L, 7)
        assertEquals(60_000L, Policy.remainingMs(launched, 210_000L))
        assertNotNull(Policy.advance(launched, 269_999L))
        assertNull(Policy.advance(launched, 270_000L))
    }
    @Test fun processRecreationPreservesRemainingWait() {
        val saved = Policy.afterStop(50_000L, 7)
        assertEquals(saved, Policy.restore(saved, 7))
        assertEquals(45_000L, Policy.remainingMs(Policy.restore(saved, 7), 125_000L))
    }
    @Test fun rebootCannotReuseAnElapsedClockDeadlineOrSkipRest() {
        listOf(Policy.afterStop(50_000L, 7), Policy.afterOpen(210_000L, 7)).forEach { saved ->
            val restored = Policy.restore(saved, 8)
            assertEquals(Policy.Phase.STOPPING, restored.phase)
            assertEquals(0L, restored.deadlineElapsedMs)
            assertEquals(8, restored.bootCount)
        }
    }
}
