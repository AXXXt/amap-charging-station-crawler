package com.tigercode.evcollector.accessibility

import android.content.Intent
import com.tigercode.evcollector.AppPreferences
import com.tigercode.evcollector.network.DeviceHealth
import com.tigercode.evcollector.privileged.ShizukuMapController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

// Never trust a cached accessibility event or a successful launch request as proof of focus.
internal suspend fun ChargingAccessibilityService.visiblePackage(): String? = withContext(Dispatchers.IO) {
    val root = rootInActiveWindow ?: return@withContext null
    try { root.packageName?.toString() } finally { root.recycle() }
}

internal suspend fun ChargingAccessibilityService.requestLauncher(target: String, active: () -> Boolean): Boolean =
    withContext(Dispatchers.IO) {
        try {
            val intent = packageManager.getLaunchIntentForPackage(target) ?: return@withContext false
            if (!isActive || !active()) return@withContext false
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false // Some ROMs reject background launches; allow the fixed-target Shizuku fallback.
        }
    }

internal suspend fun ChargingAccessibilityService.ensureOwnForeground(
    canOperate: () -> Boolean,
    stillAllowed: suspend () -> Boolean = { true },
): Boolean {
    val owner = currentCoroutineContext()
    fun active() = owner.isActive && ChargingAccessibilityService.current() === this &&
        canOperate() && DeviceHealth.screenReady(this)
    suspend fun confirmed(): Boolean {
        if (!active() || visiblePackage() != packageName) return false
        delay(300L) // Let the activity resume and reject transient splash windows.
        return active() && visiblePackage() == packageName
    }
    suspend fun awaitFocus(timeout: Long) = withTimeoutOrNull(timeout) {
        while (active()) {
            if (confirmed()) return@withTimeoutOrNull true
            delay(150L)
        }
        false
    } == true
    if (confirmed()) return true
    if (!active() || !stillAllowed()) return false
    if (requestLauncher(packageName, ::active) && awaitFocus(2_500L)) return true
    if (!active() || !stillAllowed()) return false
    if (confirmed()) return true
    AppPreferences.appendLog(this, "未确认采集助手前台，使用 Shizuku 再次唤醒本端")
    val result = ShizukuMapController.wakeOwnCollector(this, ::active)
    if (!result.success) AppPreferences.appendLog(this, "采集助手唤醒失败：${result.message}")
    return result.success && awaitFocus(4_000L)
}
