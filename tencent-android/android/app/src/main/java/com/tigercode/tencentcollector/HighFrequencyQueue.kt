package com.tigercode.tencentcollector

import org.json.JSONObject

/** One session serves every station. Standby waits for either trusted app and returns
 * true only for a foreground map. Never rely on where a previous station finished. */
internal class HighFrequencyQueue(
    private val claim: () -> JSONObject?,
    private val standby: (delayMs: Long) -> Boolean,
    private val openMap: () -> Unit,
    private val onEmpty: () -> Unit
) {
    fun next(afterMs: Long=0): JSONObject {
        var delay=afterMs
        while (true) {
            standby(delay)
            delay=0
            try {
                val task=claim()
                if (task!=null) {
                    // The foreground can change while the claim or its acknowledgement is in flight.
                    if (!standby(0)) openMap()
                    return task
                }
            } catch (e: Halt) {
                // A lease can expire while waiting for the map. Only abandon that lease.
                if (e.status!="EXPIRED") throw e
                continue
            }
            onEmpty()
            delay=12_000L
        }
    }
}
