package com.tigercode.evcollector.network

import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.tigercode.evcollector.AppPreferences
import com.tigercode.evcollector.CollectorKeepAliveService
import com.tigercode.evcollector.CollectorVersions
import com.tigercode.evcollector.CooldownAlarmScheduler
import com.tigercode.evcollector.accessibility.ChargingAccessibilityService
import com.tigercode.evcollector.engine.AmapSliderRecoveryStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/** Lives with accessibility, so stopping collection does not stop command reception or heartbeat. */
object DeviceCommandClient {
    @Volatile internal var lastReceipt: HeartbeatReceipt? = null
        private set

    private val wake = Channel<Unit>(Channel.CONFLATED)
    fun pollNow() { wake.trySend(Unit) }

    private val activityStops = linkedMapOf<Any, suspend () -> Unit>()

    fun attachActivity(owner: Any, stop: suspend () -> Unit) { activityStops[owner] = stop }
    fun detachActivity(owner: Any) { activityStops.remove(owner) }

    private suspend fun stopLocal(context: Context) {
        AppPreferences.setScanning(context, false)
        CooldownAlarmScheduler.cancel(context)
        for (stop in activityStops.values.toList()) stop()
        CollectorKeepAliveService.stopForRemote(context)
    }

    fun watch(context: Context, scope: CoroutineScope): Job = scope.launch {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences("remote_device_commands", Context.MODE_PRIVATE)
        var apiServer = AppPreferences.serverUrl(app)
        var api = FleetControlClient.api(app)
        val processor = DeviceCommandProcessor(
            mode = "PRIORITY_DETAIL",
            identity = { AppPreferences.serverUrl(app) + "|" + AppPreferences.deviceCode(app) },
            load = {
                prefs.getString("receipt_key", null)?.let {
                    DeviceCommandReceipt(it, prefs.getString("receipt_status", "EXECUTING")!!, prefs.getString("receipt_error", "").orEmpty())
                }
            },
            save = { receipt ->
                check(prefs.edit().putString("receipt_key", receipt.key).putString("receipt_status", receipt.status)
                    .putString("receipt_error", receipt.error).commit()) { "无法保存设备执行回执" }
            },
            readControl = { FleetControlClient.control(app, api, allowRegistration = true) },
            stop = { stopLocal(app) },
            start = { restarting, _, mode ->
                check(ChargingAccessibilityService.isConnected()) { "无障碍未连接，请在手机上开启采集助手" }
                RemoteMapRestart.requireReady(app)
                if (!restarting) {
                    AppPreferences.setNonformalMode(app, false)
                    AppPreferences.setMonitorMode(app, mode != "AMAP_DISPATCH")
                    AppPreferences.setPriorityStationMode(app, mode == "PRIORITY_DETAIL")
                }
                AppPreferences.setScanning(app, true)
                CollectorKeepAliveService.start(app)
                check(withTimeoutOrNull(5_000L) {
                    while (!CollectorKeepAliveService.isCollectingServiceRunning()) delay(50L)
                    true
                } == true) { "采集服务启动超时，请检查后台运行权限" }
                check(AppPreferences.isScanning(app)) { "采集服务未能启动，请查看手机端日志" }
                if (restarting) {
                    AppPreferences.setRemoteStatus(app, "监控台正在恢复原采集模式")
                } else {
                    val label = when (mode) {
                        "AMAP_DISPATCH" -> "设备调度"
                        "AMAP_HOURLY" -> "重点站点小时监控"
                        else -> "固定站点 · 高德兜底"
                    }
                    AppPreferences.setRemoteStatus(app, "已启动$label")
                    AppPreferences.appendLog(app, "收到开始指令，已启动$label")
                }
            },
            acknowledge = { command, status, error ->
                val response = api.acknowledgeDeviceCommand(DeviceCommandAckRequest(command.commandId, status, error))
                val result = response["command"] as? Map<*, *>
                if (command.switching && result?.get("status") == "FAILED") {
                    val reason = result["error"] as? String ?: "请检查同机另一端"
                    AppPreferences.setRemoteStatus(app, "切换采集失败", reason)
                    AppPreferences.appendLog(app, "切换采集失败：$reason")
                    return@DeviceCommandProcessor
                }
                if (command.action == "STOP") AppPreferences.setRemoteStatus(app,
                    if (command.switching) "原端停采完成，等待同机另一端接手" else "本设备采集已停止")
                if (status == "APPLIED" && command.action == "RESTART") {
                    AppPreferences.setRemoteStatus(app, "监控台已重新启动地图并恢复采集")
                    AppPreferences.appendLog(app, "监控台重新启动完成，已按原采集模式恢复采集")
                }
                if (status == "FAILED") {
                    AppPreferences.setRemoteStatus(app, "远程设备操作失败", error)
                    AppPreferences.appendLog(app, "远程设备操作失败：$error")
                }
            },
            prepareStart = { allowed -> RemoteMapRestart.open(app, allowed, normalFirst = true) },
            prepareRestart = { allowed -> RemoteMapRestart.prepare(app, allowed) },
            switchMap = { opening, allowed ->
                if (opening) RemoteMapRestart.open(app, allowed) else RemoteMapRestart.handOff(app, allowed)
            },
            switchReady = {
                val caps = collectorCapabilities(app)
                val health = caps["health"] as? Map<*, *>
                caps["collectorSwitch"] == 1 && caps["collectionRunning"] == false && caps["plannedRestKind"] == null &&
                    health?.get("screenOn") == true && health["locked"] == false && health["shizuku"] == "READY"
            },
            autoReady = {
                val caps = collectorCapabilities(app)
                val health = caps["health"] as? Map<*, *>
                caps["collectionRunning"] == true && caps["plannedRestKind"] == null &&
                    !AmapSliderRecoveryStore.blocksNewTask(app) &&
                    health?.get("mapForeground") == true && health["locked"] == false &&
                    health["screenOn"] == true && health["shizuku"] == "READY"
            },
        )
        var lastStop: Pair<Long, Long?>? = null
        var lastRunning: Boolean? = null
        var lastGlobalStop = -1L
        var lastCapture: String? = null
        var lastHeartbeat = 0L
        var lastPeerNotice: Long? = null
        var lastErrorAt = 0L
        while (isActive) {
            try {
                val configuredServer = AppPreferences.serverUrl(app)
                if (apiServer != configuredServer) {
                    api = FleetControlClient.api(app)
                    apiServer = configuredServer
                    lastReceipt = null
                    lastStop = null
                    lastRunning = null
                    lastGlobalStop = -1L
                    lastHeartbeat = 0L
                }
                val control = FleetControlClient.control(app, api, allowRegistration = true)
                val stopping = control.stopRequired || !control.releaseComplete
                val stopKey = control.stopGeneration to control.deviceCommand?.commandId
                val active = AppPreferences.isScanning(app) || CollectorKeepAliveService.isCollectingServiceRunning()
                if (control.needsLocalStop(active, lastStop != stopKey)) {
                    stopLocal(app)
                    if (control.deviceCommand?.action != "STOP") FleetControlClient.markStopped(app)
                }
                processor.apply(control)
                lastStop = stopKey.takeIf { stopping }
                if (control.fleetStopRequired && lastGlobalStop != control.stopGeneration) {
                    api.acknowledgeStop(FleetGenerationRequest(control.stopGeneration))
                    lastGlobalStop = control.stopGeneration
                }
                val capture = control.captureId
                if (capture != null && capture != lastCapture && control.deviceCommand?.status != "QUEUED") {
                    lastCapture = capture
                    val server = apiServer
                    val client = api
                    launch { DeviceHealth.respond(app, client, server, capture) }
                }
                val now = SystemClock.elapsedRealtime()
                val running = AppPreferences.isScanning(app)
                if (running != lastRunning || now - lastHeartbeat >= 15_000L) {
                    val response = api.heartbeat(HeartbeatRequest(
                        status = if (running) "RUNNING" else "STOPPED",
                        lastError = AppPreferences.remoteError(app),
                        appVersion = CollectorVersions.APP_VERSION,
                        parserVersion = CollectorVersions.PARSER_VERSION,
                        targetAppVersion = "",
                        capabilities = collectorCapabilities(app),
                    ))
                    val receipt = HeartbeatReceipt.from(response, SystemClock.elapsedRealtime())
                    lastReceipt = receipt
                    if (com.tigercode.evcollector.BuildConfig.DEBUG && receipt != null) {
                        android.util.Log.d("CollectorHeartbeat", "server=${receipt.serverTime} sentElapsedMs=$now " +
                            "shizukuReady=${receipt.shizukuReady} accessibility=${receipt.accessibilityConnected} running=$running")
                    }
                    if (!running && !AppPreferences.isScanning(app) && !CollectorKeepAliveService.isCollectingServiceRunning()) {
                        if (AmapSliderRecoveryStore.pendingLease(app) != null) {
                            com.tigercode.evcollector.engine.AmapSliderRecoveryController(app) {}.releasePendingLease()
                        }
                    }
                    if (shouldNotifyPeer(Build.MODEL, running && AppPreferences.isScanning(app), lastPeerNotice, now)) {
                        lastPeerNotice = now
                        PeerStatusReceiver.notifyIdlePeer(app)
                    }
                    lastHeartbeat = now
                    lastRunning = running
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastErrorAt >= 60_000L) {
                    // Network errors never imply permission to start or resume.
                    AppPreferences.appendLog(app, "监控台指令连接暂不可用：${error.javaClass.simpleName}")
                    lastErrorAt = now
                }
            }
            // An activity resume also proves a frozen peer is awake, even if its mode is unchanged.
            if (withTimeoutOrNull(3_000L) { wake.receive() } != null) lastRunning = null
        }
    }
}
