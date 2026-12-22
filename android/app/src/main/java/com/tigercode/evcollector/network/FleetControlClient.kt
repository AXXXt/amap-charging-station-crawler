package com.tigercode.evcollector.network

import android.content.Context
import com.google.gson.JsonParser
import kotlinx.coroutines.delay
import android.os.Build
import android.os.SystemClock
import com.tigercode.evcollector.core.engine.AmapSliderRestartPolicy
import com.tigercode.evcollector.engine.AmapSliderRecoveryStore
import com.tigercode.evcollector.AppPreferences
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.tigercode.evcollector.CollectorVersions
import com.tigercode.evcollector.CooldownAlarmScheduler
import com.tigercode.evcollector.accessibility.ChargingAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import retrofit2.HttpException

internal fun collectorCapabilities(context: Context): Map<String, Any> = mapOf(
    "accessibilityConnected" to ChargingAccessibilityService.isConnected(),
    "targetPackage" to ChargingAccessibilityService.AMAP_PACKAGE,
    "sdkInt" to Build.VERSION.SDK_INT,
    "manufacturer" to Build.MANUFACTURER,
    "model" to Build.MODEL,
    "fleetStopSupported" to true,
    "remoteDeviceControl" to 1,
    "remoteMapRestart" to 1,
    "health" to runCatching { DeviceHealth.sample(context) }.getOrDefault(emptyMap()),
    "nonformalPileDetails" to 1,
    "nonformalMode" to AppPreferences.isNonformalMode(context),
    "collectionRunning" to AppPreferences.isScanning(context),
    "highFrequency" to 1,
    "collectionMode" to when {
        AppPreferences.isHighFrequency(context) -> "HIGH_FREQUENCY"
        AppPreferences.isNonformalMode(context) -> "NONFORMAL_DETAIL"
        AppPreferences.isMonitorMode(context) && AppPreferences.isPriorityStationMode(context) -> "PRIORITY_DETAIL"
        else -> "OTHER"
    },
) + plannedRest(context) + switchCapabilities(context)

// ANDROID_ID is scoped to the signing key, user and handset. Never pair by model or device-code suffix.
private fun switchCapabilities(context: Context): Map<String, Any> = runCatching {
    val pm = context.packageManager
    val id = android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID)
    if (id.isNullOrBlank() || id == "9774d56d682e549c" ||
        pm.checkSignatures(context.packageName, "com.tigercode.bdcollector") != android.content.pm.PackageManager.SIGNATURE_MATCH ||
        pm.getLaunchIntentForPackage(ChargingAccessibilityService.AMAP_PACKAGE) == null) return emptyMap()
    val digest = java.security.MessageDigest.getInstance("SHA-256").digest("collector-switch-v1:$id".toByteArray())
    mapOf<String, Any>("collectorSwitch" to 1, "peerWake" to 1, "phonePair" to digest.joinToString("") { "%02x".format(it) })
}.getOrDefault(emptyMap())

private fun plannedRest(context: Context): Map<String, Any> {
    val slider = runCatching {
        AmapSliderRecoveryStore.state(context)?.let { AmapSliderRestartPolicy.remainingMs(it, SystemClock.elapsedRealtime()) }
    }.getOrNull() ?: 0L
    val remaining = maxOf(slider, AppPreferences.pacingCooldownUntil(context) - System.currentTimeMillis())
    if (remaining <= 0L) return emptyMap()
    return mapOf("plannedRestKind" to "COOLDOWN", "plannedRestSeconds" to (remaining + 999L) / 1000L)
}

class FleetStoppedException : CancellationException("收到全部停止指令")

object FleetControlClient {
    fun api(context: Context): ServerApi =
        RetrofitClient.serverApi(AppPreferences.serverUrl(context), context, controlPlane = true)

    private suspend fun register(context: Context, api: ServerApi) {
        val response = api.register(DeviceRegisterRequest(
            activationCode = AppPreferences.activationCode(context),
            deviceCode = AppPreferences.deviceCode(context),
            name = Build.MODEL,
            appVersion = CollectorVersions.APP_VERSION,
            parserVersion = CollectorVersions.PARSER_VERSION,
            targetAppVersion = "",
            capabilities = collectorCapabilities(context),
        ))
        check(response.deviceToken.isNotBlank()) { "设备注册未返回令牌" }
        AppPreferences.saveDeviceToken(context, response.deviceToken)
    }

    suspend fun control(context: Context, api: ServerApi, allowRegistration: Boolean = false): FleetControlDto {
        if (AppPreferences.deviceToken(context).isBlank()) {
            check(allowRegistration) { "等待设备注册" }
            register(context, api)
        }
        val response = try {
            api.deviceConfig()
        } catch (error: HttpException) {
            if (!allowRegistration || (error.code() != 401 && error.code() != 403)) throw error
            register(context, api)
            api.deviceConfig()
        }
        val control = response.fleetControl
        check(control?.supported == true) { "服务器尚未部署全部停止功能，请先更新服务器" }
        return control
    }

    // Called only from a user click, never from automatic recovery or polling.
    // True means the caller owns startup. An accepted command is run only by DeviceCommandProcessor.
    suspend fun resumeManually(context: Context, amapMode: String?): Boolean {
        val api = api(context)
        val control = control(context, api, allowRegistration = true)
        check(control.releaseComplete) { "全停任务仍在释放，请稍后再开始" }
        val command = control.manualStart(amapMode?.takeIf { ChargingAccessibilityService.isConnected() })
        val generation = FleetGenerationRequest(control.stopGeneration)
        repeat(4) { attempt ->
            try {
                if (command != null) {
                    val result = api.manualCommand(command).command
                    check(result.status == "QUEUED" || result.status == "APPLIED") { "指令已取消或执行失败，请重新开始" }
                    val message = if (result.switching) "已申请同机切换，等待另一端停止并归还任务" else "已提交开始采集指令"
                    AppPreferences.setRemoteStatus(context, message)
                    AppPreferences.appendLog(context, message)
                    DeviceCommandClient.pollNow()
                    return false
                }
                val resumed = api.resumeDevice(generation).fleetControl
                check(resumed?.supported == true && resumed.releaseComplete && !resumed.stopRequired &&
                    resumed.stopGeneration == control.stopGeneration
                ) { "停采状态已变化，请重新点击开始" }
                return true
            } catch (error: HttpException) {
                if (error.code() != 409) throw error
                val reason = runCatching { JsonParser.parseString(error.response()?.errorBody()?.string().orEmpty())
                    .asJsonObject.get("detail")?.asString }.getOrNull()
                if (reason != "SWITCH_PEER_BUSY") {
                    error(reason?.takeIf { it.length <= 100 && it.any { c -> c in '一'..'龥' } }
                        ?: "停采状态已变化或任务仍在释放，请稍后重新开始")
                }
                if (attempt == 3) error("同机另一端仍在采集或归还任务，请确认另一端已停止后重试")
                delay(1_500L)
                val fresh = control(context, api)
                check(fresh.stopGeneration == control.stopGeneration && fresh.releaseComplete &&
                    fresh.deviceCommand?.commandId == control.deviceCommand?.commandId
                ) { "期间收到新的调度指令，请确认后再开始" }
            }
        }
        error("同机另一端尚未停止")
    }

    // Only a button click sends this. A remote STOP, a service shutdown or a cooldown must never echo a STOP.
    suspend fun reportManualStop(context: Context) {
        if (AppPreferences.deviceToken(context).isBlank()) return
        try {
            api(context).manualCommand(ManualCollectionRequest("STOP"))
            DeviceCommandClient.pollNow()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            AppPreferences.appendLog(context, "本机已停止，未能向服务端确认停止，请检查调度状态")
        }
    }

    fun markStopped(context: Context) {
        AppPreferences.setScanning(context, false)
        CooldownAlarmScheduler.cancel(context)
        val message = "收到服务端停采指令，本机已停止；可在监控台或手机上重新开始"
        AppPreferences.setRemoteStatus(context, message)
        AppPreferences.appendLog(context, message)
        Handler(Looper.getMainLooper()).post { Toast.makeText(context, message, Toast.LENGTH_LONG).show() }
    }

    suspend fun stopAndAcknowledge(context: Context, api: ServerApi, generation: Long) {
        markStopped(context)
        withContext(NonCancellable) {
            withTimeoutOrNull(2_500L) {
                try {
                    api.acknowledgeStop(FleetGenerationRequest(generation))
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // Claim permission remains revoked even if the acknowledgement cannot arrive.
                }
            }
        }
    }

    suspend fun requireAllowed(context: Context, api: ServerApi) {
        val control = control(context, api)
        if (control.stopRequired || !control.releaseComplete) {
            stopAndAcknowledge(context, api, control.stopGeneration)
            throw FleetStoppedException()
        }
    }
}
