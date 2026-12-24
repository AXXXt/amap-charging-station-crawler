package com.tigercode.tencentcollector

import android.os.SystemClock

/** The high-frequency control screen is a safe place to wait, never a map action target. */
internal class StopWindow(
    private val app: String,
    private val high: Boolean,
    private val phase: Phase,
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    private val sleep: (Long) -> Unit = Thread::sleep
) {
    enum class Phase { STANDBY, OPENING, MAP, COLLECT }

    // Return only on a usable foreground. An interrupted action must unwind to Collector's
    // bounded station retry, not resume with the old coordinates or a cached OCR frame.
    fun await(delayMs: Long=0, check: () -> Unit, readOwner: () -> String?, onPause: () -> Unit={}) {
        // During idle polling, station breaks and network backoff no UI work is pending.
        // Keep checking the session, then require a fresh foreground before proceeding.
        val notBefore=elapsed()+delayMs
        var outsideSince: Long?=null
        var paused=false
        var sawControls=false
        while (true) {
            check()
            val left=notBefore-elapsed()
            if (left>0) { sleep(minOf(500L,left));continue }
            val owner=readOwner()
            val now=elapsed()
            if (owner==MAP || phase==Phase.STANDBY && owner==app) {
                if (paused && phase!=Phase.OPENING && phase!=Phase.STANDBY) {
                    if (!high) throw Halt("INTERRUPTED","腾讯地图已离开前台，采集已停止")
                    if (phase==Phase.COLLECT) throw Retry("腾讯地图已恢复，重新核对页面")
                }
                return
            }
            if (!paused) {
                paused=true
                if (phase!=Phase.OPENING || high) onPause()
            }
            // Viewing progress is not an absence. It does not consume the budget for
            // a later transition through the launcher, and never permits a map action.
            if (high && owner==app) {
                outsideSince=null
                sleep(250L)
                continue
            }
            if (outsideSince==null) outsideSince=now
            if (owner==app) sawControls=true
            val grace=when {
                phase==Phase.OPENING -> if (high) 30_000L else 12_000L
                high -> 8_000L
                owner==app -> 30_000L
                !sawControls && owner in RECENTS -> 5_000L
                else -> 0L
            }
            if (now-outsideSince>=grace) throw Halt("INTERRUPTED",when (phase) {
                Phase.OPENING -> "腾讯地图未打开，已停止"
                Phase.STANDBY -> "请保持采集应用或腾讯地图在前台等待"
                else -> "腾讯地图持续离开前台，采集已停止"
            })
            sleep(150L)
        }
    }
    private companion object {
        val RECENTS=setOf(null,"com.android.systemui","com.miui.home","com.android.launcher3")
    }
}
