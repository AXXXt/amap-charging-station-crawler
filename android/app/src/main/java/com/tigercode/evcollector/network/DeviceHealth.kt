package com.tigercode.evcollector.network

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import android.util.Base64
import com.tigercode.evcollector.AppPreferences
import com.tigercode.evcollector.BuildConfig
import com.tigercode.evcollector.accessibility.ChargingAccessibilityService
import com.tigercode.evcollector.privileged.ShizukuMapController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

internal object DeviceHealth {
    private const val TARGET = ChargingAccessibilityService.AMAP_PACKAGE
    private fun prefs(context: Context) = context.getSharedPreferences("map_diagnostics", Context.MODE_PRIVATE)

    fun secure(url: String) = url.startsWith("https://", true) ||
        (BuildConfig.DEBUG && url == "http://127.0.0.2:18874/")

    fun allowed(context: Context): Boolean {
        val url = AppPreferences.serverUrl(context)
        return Build.VERSION.SDK_INT >= 34 && secure(url) && prefs(context).getString("approved", null) == url
    }

    fun approve(context: Context, enabled: Boolean) {
        val url = AppPreferences.serverUrl(context)
        prefs(context).edit().putString("approved", url.takeIf { enabled && secure(it) }).apply()
    }

    private fun mapWindow(service: ChargingAccessibilityService?): Int? {
        val root = service?.rootInActiveWindow ?: return null
        return try { root.windowId.takeIf { it >= 0 && root.packageName?.toString() == TARGET } }
        finally { root.recycle() }
    }

    private fun screenOn(context: Context) = context.getSystemService(PowerManager::class.java)?.isInteractive == true
    private fun locked(context: Context) = context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false

    fun screenReady(context: Context) = screenOn(context) && !locked(context)

    fun sample(context: Context): Map<String, Any> = buildMap {
        put("version", 1)
        put("capture", when {
            Build.VERSION.SDK_INT < 34 -> "UNSUPPORTED"
            !secure(AppPreferences.serverUrl(context)) -> "HTTPS_REQUIRED"
            !allowed(context) -> "DISABLED"
            else -> "READY"
        })
        put("screenOn", screenOn(context))
        put("locked", locked(context))
        put("shizuku", ShizukuMapController.availability(context).name)
        runCatching { put("mapForeground", mapWindow(ChargingAccessibilityService.current()) != null) }
        runCatching { context.packageManager.getPackageInfo(TARGET, 0).versionName?.let { put("mapVersion", it) } }
        runCatching { put("freeMb", StatFs(context.filesDir.path).availableBytes / 1048576) }
        runCatching {
            val manager = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching
            val caps = manager.getNetworkCapabilities(manager.activeNetwork)
            put("network", when {
                caps == null -> "NONE"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "MOBILE"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETHERNET"
                else -> "OTHER"
            })
        }
        runCatching {
            val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return@runCatching
            val level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level in 0..scale && scale > 0) put("battery", level * 100 / scale)
            if (battery.hasExtra(BatteryManager.EXTRA_PLUGGED)) put("plugged", battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0)
            if (battery.hasExtra(BatteryManager.EXTRA_STATUS)) put("charging", battery.getIntExtra(BatteryManager.EXTRA_STATUS, 0) == BatteryManager.BATTERY_STATUS_CHARGING)
            if (battery.hasExtra(BatteryManager.EXTRA_TEMPERATURE)) put("tempTenths", battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0))
            if (battery.hasExtra(BatteryManager.EXTRA_VOLTAGE)) put("voltageMv", battery.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0))
        }
    }

    // Never fall back to capturing the display: it may include another app or a notification.
    @android.annotation.TargetApi(34)
    private suspend fun jpeg(service: ChargingAccessibilityService, window: Int): String? = withContext(Dispatchers.IO) {
        val bytes = withTimeoutOrNull(3_000L) {
            suspendCancellableCoroutine<ByteArray?> { continuation ->
                service.takeScreenshotOfWindow(window, java.util.concurrent.Executor { Dispatchers.IO.dispatch(continuation.context, it) },
                    object : AccessibilityService.TakeScreenshotCallback {
                        override fun onFailure(code: Int) = continuation.resume(null)
                        override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                            val data = runCatching {
                                result.hardwareBuffer.use { buffer ->
                                    if (!continuation.isActive) return@use null
                                    val hardware = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace) ?: return@use null
                                    val bitmap = try { hardware.copy(Bitmap.Config.ARGB_8888, false) } finally { hardware.recycle() }
                                    try {
                                        val scale = minOf(1.0, 1440.0 / maxOf(bitmap.width, bitmap.height))
                                        val small = Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt(), (bitmap.height * scale).toInt(), true)
                                        try {
                                            val stream = ByteArrayOutputStream()
                                            check(small.compress(Bitmap.CompressFormat.JPEG, 74, stream))
                                            stream.toByteArray().takeIf { it.size <= 480_000 }
                                        } finally { if (small !== bitmap) small.recycle() }
                                    } finally { bitmap.recycle() }
                                }
                            }.getOrNull()
                            continuation.resume(data)
                        }
                    })
            }
        }
        bytes?.let { Base64.encodeToString(it, Base64.NO_WRAP) }
    }

    suspend fun respond(context: Context, api: ServerApi, server: String, id: String) {
        try {
            val image = runCatching {
                check(Build.VERSION.SDK_INT >= 34 && allowed(context) && AppPreferences.serverUrl(context) == server)
                val service = checkNotNull(ChargingAccessibilityService.current())
                check(screenOn(context) && !locked(context))
                val window = checkNotNull(mapWindow(service))
                val data = jpeg(service, window)
                check(screenOn(context) && !locked(context) && mapWindow(service) == window && allowed(context))
                data
            }.onFailure { if (it is CancellationException) throw it }.getOrNull()
            if (server != AppPreferences.serverUrl(context)) return
            api.submitMapCapture(MapCaptureResult(id, image))
            AppPreferences.appendLog(context, if (image == null) "未能截取地图窗口" else "已向监控台回传地图窗口截图")
        } catch (error: CancellationException) { throw error }
        catch (_: Exception) { AppPreferences.appendLog(context, "地图截图回传失败") }
    }
}
