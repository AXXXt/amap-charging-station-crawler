package com.tigercode.evcollector.network

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import com.tigercode.evcollector.AppPreferences
import com.tigercode.evcollector.accessibility.ChargingAccessibilityService
import com.tigercode.evcollector.privileged.PEER_COLLECTOR

/** MIUI may freeze a bound, idle accessibility process when its sibling returns to the foreground.
 * This signature-protected nudge carries no command or data. Only the server can request a start.
 */
class PeerStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION || !ChargingAccessibilityService.isConnected() ||
            AppPreferences.isScanning(context)) return
        DeviceCommandClient.pollNow()
    }

    companion object {
        private const val ACTION = "com.tigercode.evcollector.POLL_STATUS"

        fun notifyIdlePeer(context: Context) {
            // No foreground activity, no new timer, and no attempt to start a disabled collector.
            try {
                if (context.packageManager.checkSignatures(context.packageName, PEER_COLLECTOR) !=
                    PackageManager.SIGNATURE_MATCH) return
                val service = ComponentName(PEER_COLLECTOR, ChargingAccessibilityService::class.java.name)
                val enabled = Settings.Secure.getString(context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
                if (enabled.split(':').none { ComponentName.unflattenFromString(it) == service }) return
                context.sendBroadcast(Intent(ACTION)
                    .setClassName(PEER_COLLECTOR, PeerStatusReceiver::class.java.name)
                    .addFlags(Intent.FLAG_EXCLUDE_STOPPED_PACKAGES))
            } catch (_: RuntimeException) {
                // A missing, older or currently updating sibling must not break our command loop.
            }
        }
    }
}

internal fun shouldNotifyPeer(model: String, running: Boolean, lastSent: Long?, now: Long): Boolean =
    running && model.equals("23013RK75C", ignoreCase = true) &&
        (lastSent == null || now - lastSent >= 15_000L)
