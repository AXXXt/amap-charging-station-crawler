package com.tigercode.evcollector.network

import android.content.Context
import android.os.Build
import com.google.gson.JsonParser
import com.tigercode.evcollector.AppPreferences
import com.tigercode.evcollector.CollectorVersions
import com.tigercode.evcollector.accessibility.ChargingAccessibilityService
import com.tigercode.evcollector.core.model.StationDetail
import com.tigercode.evcollector.data.CollectorRepository
import com.tigercode.evcollector.engine.CollectionEngine
import com.tigercode.evcollector.engine.DetailPageRiskControlException
import com.tigercode.evcollector.engine.AmapSliderRestartException
import com.tigercode.evcollector.engine.AmapSliderRecoveryStore
import com.tigercode.evcollector.engine.HumanVerificationException
import com.tigercode.evcollector.engine.SuggestionSearchNotStartedException
import com.tigercode.evcollector.engine.StationNotFoundException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import retrofit2.HttpException
import java.util.concurrent.atomic.AtomicBoolean
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

private const val SITE_STATION_DETAIL_TASK = "SITE_STATION_DETAIL"
private const val HENAN_POI_DETAIL_TASK = "HENAN_POI_DETAIL"
private const val HENAN_POI_LIST_TASK = "HENAN_POI_LIST"

class SyncManager(
    private val context: Context,
    private val repository: CollectorRepository,
    private val engine: CollectionEngine,
) {
    suspend fun runOnce(): SyncOutcome {
        if (AmapSliderRecoveryStore.blocksNewTask(context)) {
            return SyncOutcome.SliderRestart("高德恢复或任务释放尚未结束，暂停领取新任务")
        }
        return try {
            runOnceAllowed()
        } catch (_: FleetStoppedException) {
            SyncOutcome.FleetStopped
        }
    }

    private suspend fun runOnceAllowed(): SyncOutcome {
        return withContext(Dispatchers.IO) {
            val deviceCode = AppPreferences.deviceCode(context)
            val highFrequency = AppPreferences.isHighFrequency(context)
            val nonformalMode = AppPreferences.isNonformalMode(context)
            val activationCode = AppPreferences.activationCode(context)
            val priorityStationMode = !highFrequency && !nonformalMode && AppPreferences.isMonitorMode(context) &&
                AppPreferences.isPriorityStationMode(context)
            val collectionMode = when {
                highFrequency -> "MONITOR_AMAP_HIGH_FREQUENCY"
                nonformalMode -> "MONITOR_AMAP_NONFORMAL"
                priorityStationMode -> "MONITOR_AMAP_MIN240_647"
                AppPreferences.isMonitorMode(context) -> "MONITOR"
                else -> "NORMAL"
            }
            var claimedTask: RemoteTaskDto? = null
            var api: ServerApi? = null
            var leaseRenewJob: Job? = null
            var fleetWatchJob: Job? = null
            val leaseLost = AtomicBoolean(false)
            var failureTitle = "同步失败"
            try {
                api = RetrofitClient.serverApi(AppPreferences.serverUrl(context), context)
                val activeApi = api
                val registerResponse = activeApi.register(
                    DeviceRegisterRequest(
                        activationCode = activationCode,
                        deviceCode = deviceCode,
                        name = Build.MODEL,
                        appVersion = CollectorVersions.APP_VERSION,
                        parserVersion = CollectorVersions.PARSER_VERSION,
                        targetAppVersion = "",
                        capabilities = collectorCapabilities(context),
                    )
                )
                if (registerResponse.deviceToken.isNotBlank()) {
                    AppPreferences.saveDeviceToken(context, registerResponse.deviceToken)
                }
                if (priorityStationMode &&
                    (registerResponse.priorityStationScopes?.get("AMAP_MIN240_647") ?: 0) <= 0
                ) {
                    throw IllegalStateException("服务器尚未提供高德兜底范围，请先更新服务器")
                }
                if (highFrequency && registerResponse.features?.get("highFrequency") != 1) {
                    AppPreferences.setScanning(context, false)
                    error("服务器未启用高频采集，请先升级服务端")
                }
                if (nonformalMode && registerResponse.features?.get("nonformalPileDetails") != 1) {
                    AppPreferences.setScanning(context, false)
                    error("服务端尚未部署名单外电桩详情采集，请先部署")
                }
                activeApi.heartbeat(
                    HeartbeatRequest(
                        status = if (engine.isRunning()) "RUNNING" else "IDLE",
                        lastError = "",
                        appVersion = CollectorVersions.APP_VERSION,
                        parserVersion = CollectorVersions.PARSER_VERSION,
                        targetAppVersion = "",
                        capabilities = collectorCapabilities(context),
                    )
                )

                val controlApi = FleetControlClient.api(context)
                FleetControlClient.requireAllowed(context, controlApi)
                val taskJob = currentCoroutineContext().job
                fleetWatchJob = kotlinx.coroutines.CoroutineScope(currentCoroutineContext()).launch {
                    while (isActive) {
                        delay(3_000L)
                        try {
                            val control = FleetControlClient.control(context, controlApi)
                            if (control.stopRequired || !control.releaseComplete) {
                                engine.stop()
                                FleetControlClient.stopAndAcknowledge(context, controlApi, control.stopGeneration)
                                taskJob.cancel(FleetStoppedException())
                                return@launch
                            }
                        } catch (error: CancellationException) {
                            throw error
                        } catch (_: Exception) {
                            // A transient control request failure is retried in three seconds.
                        }
                    }
                }
                failureTitle = "页面恢复失败"
                if (!highFrequency && !priorityStationMode) engine.prepareForRemoteTask()
                failureTitle = "同步失败"
                // A stop racing the claim must still receive the token before cancellation.
                currentCoroutineContext().ensureActive()
                // A claim can involve several database queues. Do not use the short poll timeout:
                // losing the response after assignment also loses the token needed to return it.
                val claim = withContext(NonCancellable) {
                    val response = withTimeoutOrNull(30_000L) {
                        activeApi.claimTask(ClaimTaskRequest(deviceCode, collectionMode))
                    } ?: error("领取任务超时，请检查调度服务")
                    response.also { claimedTask = it.task }
                }
                currentCoroutineContext().ensureActive()
                if (claim.reason == "FLEET_STOPPED") {
                    engine.stop()
                    FleetControlClient.markStopped(context)
                    try {
                        val control = claim.fleetControl ?: FleetControlClient.control(context, controlApi)
                        FleetControlClient.stopAndAcknowledge(context, controlApi, control.stopGeneration)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        // Remain stopped even when the receipt generation cannot be fetched.
                    }
                    throw FleetStoppedException()
                }
                val task = claim.task
                if (task == null) {
                    if (highFrequency) {
                        val reason = when (claim.reason) {
                            "HF_PEER_BUSY" -> "同机另一采集端运行中，请先停止冲突端"
                            "HF_EMPTY" -> "没有启用的竞品站点"
                            else -> "高频采集 · 等待百度、腾讯转入的缺项"
                        }
                        return@withContext SyncOutcome.NoTask(reason)
                    }
                    uploadPendingResults(
                        api = activeApi,
                        deviceCode = deviceCode,
                        taskId = "",
                        leaseToken = "",
                        remoteTasksOnly = true,
                    )
                    val finished = claim.reason in setOf("NONFORMAL_BAIDU_COMPLETED", "NONFORMAL_COMPLETED")
                    val message = when (claim.reason) {
                        "NONFORMAL_BAIDU_COMPLETED" -> "百度名单外任务已完成；待高德端完成转入补采"
                        "NONFORMAL_COMPLETED" -> "本批名单外站点及高德补采已结束"
                        "AMAP_WAITING_FOR_TENCENT" -> "固定站点 · 等待腾讯转入缺项"
                        "NONFORMAL_WAITING_FOR_BAIDU" -> "等待百度转入名单外补采任务"
                        "NONFORMAL_NOT_STARTED" -> "请先在百度端建立名单外采集批次"
                        "NONFORMAL_APP_UPDATE_REQUIRED" -> "请更新App和服务端后使用名单外入口"
                        else -> "当前暂无待领取任务，正在等待新任务"
                    }
                    return@withContext SyncOutcome.NoTask(message, finished)
                }

                if (claim.reason == "CLAIMED_FAILED_RETRY") {
                    val retryNumber = task.recoveryAttempt.coerceAtLeast(1)
                    val retryLimit = task.maxRecoveryAttempts.coerceAtLeast(retryNumber)
                    val message = "常规任务已完成，正在补采失败站点（第${retryNumber}/${retryLimit}次）"
                    AppPreferences.setRemoteStatus(context, message)
                    AppPreferences.appendLog(context, "$message: ${task.stationName.ifBlank { task.keyword }}")
                }

                activeApi.acknowledgeTask(
                    task.id,
                    TaskActionRequest(deviceCode = deviceCode, mode = collectionMode, leaseToken = task.leaseToken),
                )
                leaseRenewJob = startLeaseRenewal(activeApi, deviceCode, collectionMode, task, leaseLost)
                try {
                    if (highFrequency || priorityStationMode) engine.prepareForRemoteTask()
                    failureTitle = "采集失败"
                    val taskStartedAt = System.currentTimeMillis()
                    // The fixed station entry always uses the existing detail flow,
                    // including LIST tasks issued before the server mode switch.
                    val details = if (task.type == HENAN_POI_LIST_TASK && !priorityStationMode) {
                        val requestedName = task.stationName.ifBlank { task.keyword }
                        val detail = engine.runStationListSnapshotTask(
                            stationId = task.stationId,
                            stationName = requestedName,
                            address = task.stationAddress,
                            city = task.city.orEmpty(),
                            district = task.district.orEmpty(),
                            latitude = task.stationLatitude,
                            longitude = task.stationLongitude,
                            remoteTaskId = task.id,
                        ) ?: throw IllegalStateException("未采集到目标站点: $requestedName")
                        listOf(detail)
                    } else if (
                        task.type == SITE_STATION_DETAIL_TASK ||
                        task.type == HENAN_POI_DETAIL_TASK ||
                        (priorityStationMode && task.type == HENAN_POI_LIST_TASK)
                    ) {
                        val requestedName = task.stationName.ifBlank { task.keyword }
                        val detail = engine.runStationTask(
                            stationId = task.stationId,
                            stationName = requestedName,
                            address = task.stationAddress,
                            city = task.city.orEmpty(),
                            district = task.district.orEmpty(),
                            latitude = task.stationLatitude,
                            longitude = task.stationLongitude,
                            remoteTaskId = task.id,
                            dailyTariff = if (nonformalMode) null else task.dailyTariff,
                            requirePileDetails = task.requirePileDetails,
                        ) ?: throw IllegalStateException("未采集到目标站点: $requestedName")
                        listOf(detail)
                    } else {
                        engine.runRegion(
                            city = task.city,
                            district = task.district,
                            keyword = task.keyword,
                        )
                    }
                    if (leaseLost.get()) {
                        throw IllegalStateException("任务租约已失效，停止提交旧任务结果: ${task.id}")
                    }
                    val summary = linkedMapOf<String, Any>(
                        "stations" to details.size,
                        "type" to task.type,
                        "city" to task.city,
                        "district" to task.district,
                    )
                    if (
                        task.type == SITE_STATION_DETAIL_TASK ||
                        task.type == HENAN_POI_DETAIL_TASK ||
                        task.type == HENAN_POI_LIST_TASK
                    ) {
                        summary["sourceSiteId"] = task.sourceSiteId
                        summary["sourceSiteOrder"] = task.sourceSiteOrder
                        summary["stationId"] = task.stationId
                        summary["stationName"] = task.stationName.ifBlank { task.keyword }
                        summary["stationSequence"] = task.stationSequence
                    }
                    failureTitle = "上传失败"
                    val uploadedCount = uploadPendingResults(
                        api = activeApi,
                        deviceCode = deviceCode,
                        taskId = task.id,
                        taskStartedAt = taskStartedAt,
                        leaseToken = task.leaseToken,
                    )
                    if (details.isNotEmpty() && uploadedCount == 0) {
                        throw IllegalStateException(
                            "当前任务采集到 ${details.size} 条结果，但没有结果成功上传，禁止标记任务完成"
                        )
                    }
                    AppPreferences.appendLog(
                        context,
                        "当前任务结果已由服务端确认: $uploadedCount 条",
                    )
                    failureTitle = "任务状态更新失败"
                    activeApi.completeTask(
                        task.id,
                        TaskActionRequest(
                            deviceCode = deviceCode,
                            mode = collectionMode,
                            leaseToken = task.leaseToken,
                            resultSummary = summary,
                        ),
                    )
                    AmapSliderRecoveryStore.taskCompleted(context)
                    SyncOutcome.Completed(details.size)
                } finally {
                    leaseRenewJob?.cancelAndJoin()
                    leaseRenewJob = null
                }
            } catch (error: AmapSliderRestartException) {
                deferSliderRestart(claimedTask, deviceCode, collectionMode, error)
            } catch (error: DetailPageRiskControlException) {
                claimedTask?.let { task ->
                    try {
                        api?.failTask(
                            task.id,
                            TaskActionRequest(
                                deviceCode = deviceCode,
                                mode = collectionMode,
                                leaseToken = task.leaseToken,
                                errorCode = "DETAIL_RISK_CONTROL",
                                errorMessage = error.message ?: "详情页触发风控",
                                retryable = true,
                            ),
                        )
                    } catch (_: Exception) {
                        // Leave the lease to expire if the release call also fails.
                    }
                }
                SyncOutcome.DetailRiskReleased(
                    error.message ?: "详情页触发风控，任务已释放",
                )
            } catch (error: HumanVerificationException) {
                claimedTask?.let { task ->
                    try {
                        api?.failTask(
                            task.id,
                            TaskActionRequest(
                                deviceCode = deviceCode,
                                mode = collectionMode,
                                leaseToken = task.leaseToken,
                                errorCode = "HUMAN_VERIFICATION",
                                errorMessage = error.message
                                    ?: error.javaClass.simpleName,
                                retryable = true,
                            ),
                        )
                    } catch (_: Exception) {
                        // Leave the lease to expire if the release call also fails.
                    }
                }
                SyncOutcome.HumanVerification(
                    error.message ?: "检测到人机验证，已停止本设备采集",
                )
            } catch (error: SuggestionSearchNotStartedException) {
                claimedTask?.let { task ->
                    try {
                        api?.failTask(
                            task.id,
                            TaskActionRequest(
                                deviceCode = deviceCode,
                                mode = collectionMode,
                                leaseToken = task.leaseToken,
                                errorCode = "SUGGESTION_NOT_STARTED",
                                errorMessage = error.message ?: "联想搜索未真正开始",
                                retryable = true,
                            ),
                        )
                    } catch (_: Exception) {
                        // Leave the lease to expire if the release call also fails.
                    }
                }
                SyncOutcome.DetailRiskReleased(
                    error.message ?: "联想搜索未真正开始，任务已释放重试",
                )
            } catch (error: StationNotFoundException) {
                val task = claimedTask
                val activeApi = api
                if (task == null || activeApi == null) {
                    SyncOutcome.Failed(error.message ?: "目标站点不存在")
                } else {
                    try {
                        activeApi.completeTask(
                            task.id,
                            TaskActionRequest(
                                deviceCode = deviceCode,
                                mode = collectionMode,
                                leaseToken = task.leaseToken,
                                resultSummary = linkedMapOf(
                                    "stations" to 0,
                                    "type" to task.type,
                                    "city" to task.city,
                                    "district" to task.district,
                                    "sourceSiteId" to task.sourceSiteId,
                                    "sourceSiteOrder" to task.sourceSiteOrder,
                                    "stationId" to task.stationId,
                                    "stationName" to error.stationName,
                                    "stationSequence" to task.stationSequence,
                                    "skipped" to true,
                                    "skipReason" to "NO_MATCH",
                                    "skipMessage" to (error.message ?: "搜索结果中没有对应站点"),
                                ),
                            ),
                        )
                        SyncOutcome.Skipped(
                            stationName = error.stationName,
                            reason = "搜索结果中没有对应站点",
                        )
                    } catch (completionError: Exception) {
                        try {
                            activeApi.failTask(
                                task.id,
                                TaskActionRequest(
                                    deviceCode = deviceCode,
                                    mode = collectionMode,
                                    leaseToken = task.leaseToken,
                                    errorCode = "SKIP_REPORT_FAILED",
                                    errorMessage = completionError.message
                                        ?: completionError.javaClass.simpleName,
                                    retryable = true,
                                ),
                            )
                        } catch (_: Exception) {
                            // The lease will expire if neither status call reaches the server.
                        }
                        SyncOutcome.Failed(
                            "跳过任务状态提交失败: ${completionError.message ?: completionError.javaClass.simpleName}"
                        )
                    }
                }
            } catch (error: CancellationException) {
                engine.stop()
                throw error
            } catch (error: Exception) {
                if (failureTitle == "采集失败") {
                    try {
                        engine.recoverAfterCollectionFailure()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (slider: AmapSliderRestartException) {
                        return@withContext deferSliderRestart(claimedTask, deviceCode, collectionMode, slider)
                    } catch (recoveryError: Exception) {
                        AppPreferences.appendLog(context, "采集失败后页面恢复未完成: ${recoveryError.message}")
                    }
                }
                claimedTask?.let { task ->
                    try {
                        api?.failTask(
                            task.id,
                            TaskActionRequest(
                                deviceCode = deviceCode,
                                mode = collectionMode,
                                leaseToken = task.leaseToken,
                                errorCode = "COLLECTION_FAILED",
                                errorMessage = error.message ?: error.javaClass.simpleName,
                                retryable = true,
                            ),
                        )
                    } catch (_: Exception) {
                        // Local failure is reported through SyncOutcome.
                    }
                }
                SyncOutcome.Failed(friendlyNetworkError(error), failureTitle)
            } finally {
                val cancelled = !currentCoroutineContext().isActive
                withContext(NonCancellable) {
                    fleetWatchJob?.cancelAndJoin()
                    leaseRenewJob?.cancelAndJoin()
                    if (cancelled && collectionMode.startsWith("MONITOR")) claimedTask?.let { task ->
                        val lease = AmapSliderRecoveryStore.PendingLease(task.id, deviceCode, task.leaseToken, collectionMode)
                        AmapSliderRecoveryStore.saveForRelease(context, lease)
                        com.tigercode.evcollector.engine.AmapSliderRecoveryController(context) {}.releasePendingLease()
                    }
                }
            }
        }
    }

    private fun deferSliderRestart(
        task: RemoteTaskDto?, deviceCode: String, mode: String, error: AmapSliderRestartException,
    ): SyncOutcome {
        val lease = task?.let { AmapSliderRecoveryStore.PendingLease(it.id, deviceCode, it.leaseToken, mode) }
        AmapSliderRecoveryStore.request(context, lease, error.rateLimited)
        return SyncOutcome.SliderRestart(error.message.orEmpty())
    }

    private fun friendlyNetworkError(error: Exception): String {
        val root = generateSequence(error as Throwable?) { it.cause }.lastOrNull() ?: error
        val isNetworkFailure = root is ConnectException ||
            root is SocketTimeoutException ||
            root is UnknownHostException ||
            root is EOFException ||
            root is IOException
        if (!isNetworkFailure) {
            return error.message ?: error.javaClass.simpleName
        }
        return "无法连接电脑端服务 ${AppPreferences.serverUrl(context)}；请确认电脑已启动 API 服务，系统会自动重试"
    }

    suspend fun uploadLocalResultsOnly(): Int {
        val deviceCode = AppPreferences.deviceCode(context)
        val api = RetrofitClient.serverApi(AppPreferences.serverUrl(context), context)
        val registerResponse = api.register(
            DeviceRegisterRequest(
                activationCode = AppPreferences.activationCode(context),
                deviceCode = deviceCode,
                name = Build.MODEL,
                appVersion = CollectorVersions.APP_VERSION,
                parserVersion = CollectorVersions.PARSER_VERSION,
                targetAppVersion = "",
                capabilities = collectorCapabilities(context),
            )
        )
        if (registerResponse.deviceToken.isNotBlank()) {
            AppPreferences.saveDeviceToken(context, registerResponse.deviceToken)
        }
        return uploadPendingResults(api, deviceCode, "", leaseToken = "")
    }

    private suspend fun uploadPendingResults(
        api: ServerApi,
        deviceCode: String,
        taskId: String,
        taskStartedAt: Long? = null,
        leaseToken: String = "",
        remoteTasksOnly: Boolean = false,
    ): Int {
        // Filter in SQLite before applying LIMIT. Previously we loaded the
        // oldest 50 rows first and only then filtered by taskId, so a current
        // task could be hidden behind an old local outbox backlog.
        val candidates = when {
            taskId.isNotBlank() -> buildList {
                addAll(repository.pendingResultsForTask(taskId))
                if (taskStartedAt != null) {
                    addAll(repository.pendingResultsSince(taskStartedAt))
                }
            }
            remoteTasksOnly -> repository.pendingRemoteTaskResults()
            else -> repository.pendingResults()
        }
        val pending = candidates
            .distinctBy { it.idempotencyKey }
            .filter { item ->
                if (taskId.isBlank()) {
                    !remoteTasksOnly || embeddedTaskId(item.resultJson).isNotBlank()
                } else {
                    val resultTaskId = embeddedTaskId(item.resultJson)
                    resultTaskId == taskId ||
                        (!taskId.startsWith("HF-") && resultTaskId.isBlank() &&
                            taskStartedAt != null && item.createdAt >= taskStartedAt)
                }
            }
            .take(50)
        if (pending.isEmpty()) return 0
        val observations = pending.map { item ->
            val observationTaskId = embeddedTaskId(item.resultJson).ifBlank { taskId }
            mapOf(
                "observationId" to item.idempotencyKey,
                "stationId" to item.stationId,
                "taskId" to observationTaskId,
                "deviceId" to deviceCode,
                "capturedAt" to item.createdAt,
                "payload" to item.resultJson,
            )
        }
        val response = api.uploadObservations(
            ObservationUploadRequest(
                deviceCode = deviceCode,
                leaseToken = leaseToken,
                observations = observations,
            )
        )
        val acknowledgedIds = (response.acceptedIds + response.duplicateIds).toSet()
        if (acknowledgedIds.isNotEmpty() || response.failedIds.isNotEmpty()) {
            pending.filter { it.idempotencyKey in acknowledgedIds }
                .forEach { repository.markUploaded(it.idempotencyKey) }
            val uploadedCount = pending.count { it.idempotencyKey in acknowledgedIds }
            val unresolved = pending.filter { it.idempotencyKey !in acknowledgedIds }
            if (unresolved.isNotEmpty()) {
                throw IllegalStateException(
                    "服务端未确认 ${unresolved.size}/${pending.size} 条采集结果，" +
                        "失败ID=${response.failedIds.joinToString(",")}".take(500),
                )
            }
            return uploadedCount
        } else {
            // Backward compatibility for an older server that only returns
            // aggregate counts. New servers must return per-ID lists.
            val acknowledged = response.accepted + response.duplicates
            if (acknowledged < pending.size) {
                throw IllegalStateException(
                    "服务端仅确认 $acknowledged/${pending.size} 条采集结果"
                )
            }
            pending.forEach { repository.markUploaded(it.idempotencyKey) }
            return acknowledged
        }
        return pending.size
    }

    private suspend fun startLeaseRenewal(
        api: ServerApi,
        deviceCode: String,
        collectionMode: String,
        task: RemoteTaskDto,
        leaseLost: AtomicBoolean,
    ): Job {
        val parentContext = currentCoroutineContext()
        return kotlinx.coroutines.CoroutineScope(parentContext).launch(Dispatchers.IO) {
            while (isActive) {
                delay(30_000L)
                try {
                    api.reportProgress(
                        task.id,
                        TaskActionRequest(
                            deviceCode = deviceCode,
                            mode = collectionMode,
                            leaseToken = task.leaseToken,
                            progress = mapOf(
                                "leaseHeartbeatAt" to System.currentTimeMillis(),
                                "stage" to engine.monitorStep,
                            ),
                        ),
                    )
                    AppPreferences.appendLog(context, "任务租约续期成功: ${task.id}")
                } catch (error: CancellationException) {
                    throw error
                } catch (error: HttpException) {
                    if (error.code() == 401 || error.code() == 409) {
                        leaseLost.set(true)
                        AppPreferences.appendLog(context, "任务租约已失效: ${task.id}")
                        return@launch
                    }
                    AppPreferences.appendLog(
                        context,
                        "任务租约续期失败，将继续重试: ${error.message()}",
                    )
                } catch (error: Exception) {
                    AppPreferences.appendLog(
                        context,
                        "任务租约续期网络异常，将继续重试: ${error.message ?: error.javaClass.simpleName}",
                    )
                }
            }
        }
    }

    private fun embeddedTaskId(resultJson: String): String = runCatching {
        val payload = JsonParser.parseString(resultJson)
        if (!payload.isJsonObject) return@runCatching ""
        payload.asJsonObject.get("remoteTaskId")?.asString.orEmpty()
    }.getOrDefault("")
}

sealed class SyncOutcome {
    data class Completed(val stationCount: Int) : SyncOutcome()
    data class SliderRestart(val message: String) : SyncOutcome()
    data class HumanVerification(val message: String) : SyncOutcome()
    data class DetailRiskReleased(val message: String) : SyncOutcome()
    data class Skipped(
        val stationName: String,
        val reason: String,
    ) : SyncOutcome()
    data class Failed(val message: String, val title: String = "同步失败") : SyncOutcome()
    object FleetStopped : SyncOutcome()
    data class NoTask(
        val message: String = "当前暂无待领取任务，正在等待新任务",
        val finished: Boolean = false,
    ) : SyncOutcome()
}
