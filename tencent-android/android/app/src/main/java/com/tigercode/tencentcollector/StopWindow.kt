package com.tigercode.tencentcollector

import android.os.SystemClock

/** One continuous absence has one budget, even if Android keeps changing window owners. */
internal class StopWindow(
    private val app: String,
    private val high: Boolean,
    private val phase: Phase,
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    private val sleep: (Long) -> Unit = Thread::sleep
) {
    enum class Phase { BEFORE_TASK, OPENING, MAP, COLLECT }

    // Return only on a usable foreground. An interrupted action must unwind to Collector's
    // bounded station retry, not resume with the old coordinates or a cached OCR frame.
    fun await(delayMs: Long=0, check: () -> Unit, readOwner: () -> String?, onPause: () -> Unit={}) {
        val notBefore=elapsed()+delayMs
        var awaySince: Long?=null
        var sawControls=false
        while (true) {
            check()
            val owner=readOwner()
            val now=elapsed()
            if (owner==MAP || phase==Phase.BEFORE_TASK && owner==app) {
                if (awaySince!=null && phase!=Phase.OPENING && phase!=Phase.BEFORE_TASK) {
                    if (!high) throw Halt("INTERRUPTED","腾讯地图已离开前台，采集已停止")
                    if (phase==Phase.COLLECT) throw Retry("腾讯地图已恢复，重新核对页面")
                }
                if (now>=notBefore) return
                awaySince=null
                sawControls=false
            } else {
                if (awaySince==null) {
                    awaySince=now
                    if (phase!=Phase.OPENING) onPause()
                }
                if (owner==app) sawControls=true
                val grace=when {
                    phase==Phase.OPENING -> if (high) 30_000L else 12_000L
                    high -> if (sawControls) 30_000L else 8_000L
                    owner==app -> 30_000L
                    !sawControls && owner in RECENTS -> 5_000L
                    else -> 0L
                }
                if (now-awaySince>=grace) throw Halt("INTERRUPTED",when (phase) {
                    Phase.OPENING -> "腾讯地图未打开，已停止"
                    Phase.BEFORE_TASK -> "请保持采集应用或腾讯地图在前台等待"
                    else -> "腾讯地图持续离开前台，采集已停止"
                })
            }
            sleep(if (delayMs>0) 250L else 150L)
        }
    }
    private companion object {
        val RECENTS=setOf(null,"com.android.systemui","com.miui.home","com.android.launcher3")
    }
}
