package com.tigercode.evcollector.network

import android.content.Context
import com.tigercode.evcollector.AppPreferences
import com.tigercode.evcollector.accessibility.ChargingAccessibilityService
import com.tigercode.evcollector.privileged.ShizukuMapController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Only the current durable command may close or reopen its paired map. */
internal object RemoteMapRestart {
    private fun mapIsForeground(service: ChargingAccessibilityService): Boolean {
        val root = service.rootInActiveWindow ?: return false
        return try {
            root.packageName?.toString() == ChargingAccessibilityService.AMAP_PACKAGE
        } finally {
            root.recycle()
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

    suspend fun open(context: Context, allowed: suspend () -> Boolean) {
        check(allowed()) { "地图操作已取消" }
        val service = checkNotNull(ChargingAccessibilityService.current()) { "无障碍服务已断开" }
        AppPreferences.setRemoteStatus(context, "地图控制：正在打开地图")
        // A successful am start is not evidence that Android has shown the map.
        for (attempt in 1..2) {
            check(allowed()) { "地图操作已取消" }
            val opened = ShizukuMapController.launchMapForRemoteRestart(context) {
                !AppPreferences.isScanning(context) && ChargingAccessibilityService.isConnected()
            }
            check(opened.success) { opened.message }
            val visible = withTimeoutOrNull(15_000L) {
                while (!withContext(Dispatchers.IO) { mapIsForeground(service) }) {
                    check(allowed()) { "地图操作已取消" }
                    delay(500L)
                }
                true
            }
            if (visible == true) {
                check(allowed()) { "地图操作已取消" }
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
