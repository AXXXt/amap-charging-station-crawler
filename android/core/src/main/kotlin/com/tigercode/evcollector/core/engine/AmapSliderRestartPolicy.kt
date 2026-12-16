package com.tigercode.evcollector.core.engine

/** Timers start only after a confirmed force-stop/return, and a confirmed launch. */
object AmapSliderRestartPolicy {
    const val REST_MS = 120_000L
    const val RATE_LIMIT_WARMUP_MS = 120_000L
    const val MAX_RATE_LIMIT_RESTARTS = 2
    const val WARMUP_MS = 60_000L
    enum class Phase { STOPPING, RESTING, REOPENING, WARMING }
    data class State(val phase: Phase, val deadlineElapsedMs: Long, val bootCount: Int, val rateLimited: Boolean = false)

    private val ratePhrases = listOf("操作过于频繁", "操作太频繁", "请求过于频繁", "访问过于频繁", "您操作太快了")
    private val whitespace = Regex("\\s+")

    // AMap shows a feedback link on both rate-limit and human-verification pages.
    fun rateLimitPhrase(text: String): String? {
        val compact = text.replace(whitespace, "")
        val phrase = ratePhrases.firstOrNull { it in compact } ?: return null
        if (HumanVerificationDetector.find(compact.replace("点我反馈", "")) != null ||
            isSliderChallenge(compact) || "封禁" in compact || "验证码" in compact) return null
        return phrase
    }

    enum class Decision { RESUME, RESTART, SWITCH_TO_BAIDU, MANUAL }

    // Also checked before force-stop when the page returns only after entering a station.
    fun onRateLimit(completedRestarts: Int) =
        if (completedRestarts < MAX_RATE_LIMIT_RESTARTS) Decision.RESTART else Decision.SWITCH_TO_BAIDU

    fun afterRateLimitWait(text: String, completedRestarts: Int): Decision = when {
        rateLimitPhrase(text) != null -> onRateLimit(completedRestarts)
        HumanVerificationDetector.find(text) != null || isSliderChallenge(text) ||
            "访问被拒绝" in text.replace(whitespace, "") || "验证码" in text || "封禁" in text -> Decision.MANUAL
        else -> Decision.RESUME
    }

    fun isSliderChallenge(text: String): Boolean {
        val compact = text.replace(Regex("\\s+"), "")
        if (listOf("账号异常", "账户异常", "账号封禁", "账户封禁", "已被封禁", "封控").any { it in compact }) return false
        return listOf("滑块", "拼图", "向右滑动验证", "向右拖动验证", "请点我重试", "点击框体重试")
            .any { it in compact }
    }

    fun requested(bootCount: Int, rateLimited: Boolean = false) = State(Phase.STOPPING, 0L, bootCount, rateLimited)
    fun afterStop(nowElapsedMs: Long, bootCount: Int, rateLimited: Boolean = false): State {
        if (rateLimited) return State(Phase.REOPENING, 0L, bootCount, true)
        return State(Phase.RESTING, nowElapsedMs + REST_MS, bootCount)
    }
    fun afterOpen(nowElapsedMs: Long, bootCount: Int, rateLimited: Boolean = false) =
        State(Phase.WARMING, nowElapsedMs + (if (rateLimited) RATE_LIMIT_WARMUP_MS else WARMUP_MS), bootCount, rateLimited)

    fun restore(state: State, currentBootCount: Int): State =
        if (state.bootCount == currentBootCount) state else requested(currentBootCount, state.rateLimited)

    fun remainingMs(state: State, nowElapsedMs: Long): Long =
        (state.deadlineElapsedMs - nowElapsedMs).coerceAtLeast(0L)

    fun advance(state: State, nowElapsedMs: Long): State? = when {
        remainingMs(state, nowElapsedMs) > 0L -> state
        state.phase == Phase.RESTING -> state.copy(phase = Phase.REOPENING, deadlineElapsedMs = 0L)
        state.phase == Phase.WARMING -> null
        else -> state
    }
}
