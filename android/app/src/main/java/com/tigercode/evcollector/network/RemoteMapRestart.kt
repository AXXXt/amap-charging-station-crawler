package com.tigercode.evcollector.network

import android.content.Context
import com.tigercode.evcollector.AppPreferences
import com.tigercode.evcollector.accessibility.ChargingAccessibilityService
import com.tigercode.evcollector.privileged.ShizukuMapController
import com.tigercode.evcollector.accessibility.ensureOwnForeground
import com.tigercode.evcollector.accessibility.requestLauncher
import com.tigercode.evcollector.accessibility.visiblePackage
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Only the current durable command may close or reopen its paired map. */
internal object RemoteMapRestart {
    suspend fun requireReady(context: Context) {
        val service = checkNotNull(ChargingAccessibilityService.current()) { "无障碍服务已断开" }
        check(service.visiblePackage() == ChargingAccessibilityService.AMAP_PACKAGE &&
            ChargingAccessibilityService.current() === service && DeviceHealth.screenReady(context)) {
            "地图已离开前台或屏幕已锁定，取消本次启动"
        }
    }

    suspend fun prepare(context: Context, allowed: suspend () -> Boolean) {
        close(context, allowed)
        open(context, allowed)
    }

    suspend fun close(context: Context, allowed: suspend () -> Boolean) {
        check(ChargingAccessibilityService.isConnected()) { "无障碍未连接，请在手机上开启采集助手" }
        check(allowed()) { "地图操作已取消" }
        check(com.tigercode.evcollector.engine.AmapSliderRecoveryController(context) {}.releasePendingLease()) { "当前任务释放未确认，请检查网络后重试" }
        check(allowed()) { "地图操作已取消" }
        AppPreferences.setRemoteStatus(context, "地图控制：正在通过 Shizuku 关闭地图")
        val result = ShizukuMapController.forceStopMap(context) { AppPreferences.isScanning(context) }
        check(result.success) { result.message }
        AppPreferences.appendLog(context, "地图控制：Shizuku 已关闭地图并核验无残留进程")
        check(allowed()) { "地图操作已取消" }
    }

    suspend fun open(context: Context, allowed: suspend () -> Boolean, normalFirst: Boolean = false) {
        val service = checkNotNull(ChargingAccessibilityService.current()) { "无障碍服务已断开" }
        fun active() = !AppPreferences.isScanning(context) && ChargingAccessibilityService.current() === service &&
            DeviceHealth.screenReady(context)
        suspend fun checkCurrent() {
            check(allowed() && active()) { "地图操作已取消、屏幕锁定或无障碍已断开" }
        }
        suspend fun awaitMap(timeout: Long) = withTimeoutOrNull(timeout) {
            while (service.visiblePackage() != ChargingAccessibilityService.AMAP_PACKAGE) {
                check(active()) { "地图操作已取消或屏幕已锁定" }
                delay(400L)
                checkCurrent()
            }
            true
        } == true

        checkCurrent()
        AppPreferences.setRemoteStatus(context, "地图控制：正在确认采集助手前台")
        check(service.ensureOwnForeground(::active, allowed)) { "未确认采集助手前台，请检查后台弹出界面权限及 Shizuku" }
        AppPreferences.appendLog(context, "地图控制：已确认本端采集助手在前台，准备切回地图")
        AppPreferences.setRemoteStatus(context, "地图控制：正在打开地图")
        // Ordinary START must still work without Shizuku. RESTART and peer switch keep their original policy.
        if (normalFirst) {
            checkCurrent()
            if (service.requestLauncher(ChargingAccessibilityService.AMAP_PACKAGE, ::active) && awaitMap(4_000L)) {
                AppPreferences.appendLog(context, "地图控制：普通启动已确认地图前台")
                return
            }
            AppPreferences.appendLog(context, "地图控制：普通启动未确认地图前台，改用 Shizuku")
        }
        for (attempt in 1..2) {
            checkCurrent()
            val opened = ShizukuMapController.launchMapForRemoteRestart(context, ::active)
            check(opened.success) { opened.message }
            if (awaitMap(15_000L)) {
                AppPreferences.appendLog(context, "地图控制：地图已进入前台，准备启动采集")
                return
            }
            if (attempt == 1) AppPreferences.appendLog(context, "地图未进入前台，再尝试唤起一次")
        }
        error("地图未进入前台，请检查锁屏及后台启动权限")
    }

    suspend fun handOff(context: Context, allowed: suspend () -> Boolean) {
        close(context, allowed)
        // Wake before ACK: the server cannot issue the peer START until this step finishes.
        // Waking after ACK could steal focus from a map that already started.
        val wake = ShizukuMapController.wakePeerCollector(context)
        if (!wake.success) AppPreferences.appendLog(context, "唤醒同机采集端失败，等待其主动轮询：${wake.message}")
        check(allowed()) { "切换已取消" }
    }
}
