package com.tigercode.evcollector.network

import java.time.Instant

/** Only retain the server's acknowledgement, never the device payload or credentials. */
internal data class HeartbeatReceipt(
    val serverTime: Instant,
    val receivedAtElapsedMs: Long,
    val shizukuReady: Boolean,
    val accessibilityConnected: Boolean,
) {
    fun isStale(nowElapsedMs: Long) = nowElapsedMs - receivedAtElapsedMs >= 60_000L

    companion object {
        fun from(response: Map<String, Any>, receivedAtElapsedMs: Long): HeartbeatReceipt? {
            val device = response["device"] as? Map<*, *> ?: return null
            val stamp = device["lastHeartbeatAt"] as? String ?: return null
            val time = runCatching { Instant.parse(stamp) }.getOrNull() ?: return null
            val caps = device["capabilities"] as? Map<*, *>
            val health = caps?.get("health") as? Map<*, *>
            return HeartbeatReceipt(time, receivedAtElapsedMs, health?.get("shizuku") == "READY",
                caps?.get("accessibilityConnected") == true)
        }
    }
}
