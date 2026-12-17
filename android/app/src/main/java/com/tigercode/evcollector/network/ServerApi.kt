package com.tigercode.evcollector.network

import com.google.gson.annotations.SerializedName
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Path

data class DeviceRegisterRequest(
    @SerializedName("activationCode") val activationCode: String,
    @SerializedName("deviceCode") val deviceCode: String,
    @SerializedName("name") val name: String,
    @SerializedName("appVersion") val appVersion: String,
    @SerializedName("parserVersion") val parserVersion: String,
    @SerializedName("targetAppVersion") val targetAppVersion: String,
    @SerializedName("capabilities") val capabilities: Map<String, Any>,
)

data class NonformalBatchDto(
    val status: String = "NOT_STARTED",
    val stationCount: Int = 0,
    val primaryRemaining: Int = 0,
    val crossRemaining: Int = 0,
)

data class DeviceRegisterResponse(
    @SerializedName("deviceCode") val deviceCode: String,
    @SerializedName("status") val status: String,
    @SerializedName("deviceToken") val deviceToken: String = "",
    @SerializedName("heartbeatIntervalSeconds") val heartbeatIntervalSeconds: Int = 15,
    @SerializedName("taskPollIntervalSeconds") val taskPollIntervalSeconds: Int = 5,
    @SerializedName("features") val features: Map<String, Int>? = null,
    @SerializedName("priorityStationScopes") val priorityStationScopes: Map<String, Int>? = null,
)

data class HeartbeatRequest(
    @SerializedName("status") val status: String,
    @SerializedName("lastError") val lastError: String,
    @SerializedName("appVersion") val appVersion: String,
    @SerializedName("parserVersion") val parserVersion: String,
    @SerializedName("targetAppVersion") val targetAppVersion: String,
    @SerializedName("capabilities") val capabilities: Map<String, Any>,
)

data class ClaimTaskRequest(
    @SerializedName("deviceCode") val deviceCode: String,
    @SerializedName("mode") val mode: String = "NORMAL",
)

data class RemoteTaskDto(
    @SerializedName("id") val id: String,
    @SerializedName("type") val type: String,
    @SerializedName("priority") val priority: Int,
    @SerializedName("province") val province: String,
    @SerializedName("city") val city: String,
    @SerializedName("district") val district: String,
    @SerializedName("keyword") val keyword: String,
    @SerializedName("searchRegion") val searchRegion: String,
    @SerializedName("leaseToken") val leaseToken: String,
    @SerializedName("attempt") val attempt: Int,
    @SerializedName("maxAttempts") val maxAttempts: Int,
    @SerializedName("recoveryAttempt") val recoveryAttempt: Int = 0,
    @SerializedName("maxRecoveryAttempts") val maxRecoveryAttempts: Int = 2,
    @SerializedName("sourceSiteId") val sourceSiteId: String = "",
    @SerializedName("sourceSiteOrder") val sourceSiteOrder: Long = 0,
    @SerializedName("stationId") val stationId: String = "",
    @SerializedName("stationName") val stationName: String = "",
    @SerializedName("stationAddress") val stationAddress: String = "",
    @SerializedName("stationLatitude") val stationLatitude: Double? = null,
    @SerializedName("stationLongitude") val stationLongitude: Double? = null,
    @SerializedName("stationSequence") val stationSequence: Int = 0,
    @SerializedName("dailyTariff") val dailyTariff: com.tigercode.evcollector.core.engine.DailyTariffCache? = null,
    @SerializedName("requirePileDetails") val requirePileDetails: Boolean = false,
    @SerializedName("sourcePayload") val sourcePayload: Map<String, Any> = emptyMap(),
)

data class ClaimTaskResponse(
    @SerializedName("task") val task: RemoteTaskDto?,
    @SerializedName("reason") val reason: String = "",
    @SerializedName("fleetControl") val fleetControl: FleetControlDto? = null,
)

data class TaskActionRequest(
    @SerializedName("deviceCode") val deviceCode: String,
    @SerializedName("mode") val mode: String = "NORMAL",
    @SerializedName("leaseToken") val leaseToken: String,
    @SerializedName("progress") val progress: Map<String, Any>? = null,
    @SerializedName("resultSummary") val resultSummary: Map<String, Any>? = null,
    @SerializedName("errorCode") val errorCode: String? = null,
    @SerializedName("errorMessage") val errorMessage: String? = null,
    @SerializedName("retryable") val retryable: Boolean? = null,
)

data class ObservationUploadRequest(
    @SerializedName("deviceCode") val deviceCode: String,
    @SerializedName("leaseToken") val leaseToken: String = "",
    @SerializedName("observations") val observations: List<Map<String, Any>>,
)

data class ObservationUploadResponse(
    @SerializedName("accepted") val accepted: Int = 0,
    @SerializedName("duplicates") val duplicates: Int = 0,
    @SerializedName("acceptedIds") val acceptedIds: List<String> = emptyList(),
    @SerializedName("duplicateIds") val duplicateIds: List<String> = emptyList(),
    @SerializedName("failedIds") val failedIds: List<String> = emptyList(),
)

data class HenanPoiImportRequest(
    @SerializedName("keyword") val keyword: String = "重卡充电站",
    @SerializedName("province") val province: String = "河南省",
    @SerializedName("adcode") val adcode: String = "410000",
    @SerializedName("priority") val priority: Int = 80,
    @SerializedName("maxAttempts") val maxAttempts: Int = 3,
    @SerializedName("skipExistingResults") val skipExistingResults: Boolean = true,
)

data class HenanPoiImportResponse(
    @SerializedName("jobId") val jobId: String = "",
    @SerializedName("status") val status: String = "",
    @SerializedName("ready") val ready: Boolean = false,
    @SerializedName("started") val started: Boolean = false,
    @SerializedName("currentCity") val currentCity: String = "",
    @SerializedName("citiesCompleted") val citiesCompleted: Int = 0,
    @SerializedName("citiesTotal") val citiesTotal: Int = 18,
    @SerializedName("reportedTotal") val total: Int = 0,
    @SerializedName("fetched") val fetched: Int = 0,
    @SerializedName("created") val created: Int = 0,
    @SerializedName("skippedTask") val skippedTask: Int = 0,
    @SerializedName("skippedResult") val skippedResult: Int = 0,
    @SerializedName("skippedDuplicatePoi") val skippedDuplicatePoi: Int = 0,
    @SerializedName("message") val message: String = "",
    @SerializedName("failedCities") val failedCities: List<String> = emptyList(),
)

data class HenanTaskResetRequest(
    @SerializedName("confirmation") val confirmation: String = "RESET_ALL_HENAN_TASKS",
)

data class HenanTaskResetResponse(
    @SerializedName("total") val total: Int = 0,
    @SerializedName("reset") val reset: Int = 0,
    @SerializedName("statusCounts") val statusCounts: Map<String, Int> = emptyMap(),
)

data class DeviceCommandDto(
    @SerializedName("commandId") val commandId: Long,
    @SerializedName("action") val action: String,
    @SerializedName("mode") val mode: String,
    @SerializedName("status") val status: String,
    @SerializedName("stopGeneration") val stopGeneration: Long,
    @SerializedName("releaseComplete") val releaseComplete: Boolean = false,
    @SerializedName("automatic") val automatic: Boolean = false,
    @SerializedName("switching") val switching: Boolean = false,
    @SerializedName("switchExpired") val switchExpired: Boolean = false,
    @SerializedName("switchPeerAwake") val switchPeerAwake: Boolean? = null,
)

data class RateLimitSwitchRequest(val requestId: String, val stopGeneration: Long)

data class DeviceCommandAckRequest(
    @SerializedName("commandId") val commandId: Long,
    @SerializedName("status") val status: String,
    @SerializedName("error") val error: String = "",
)

data class FleetControlDto(
    @SerializedName("supported") val supported: Boolean = false,
    @SerializedName("stopGeneration") val stopGeneration: Long = 0,
    @SerializedName("stopRequired") val stopRequired: Boolean = false,
    @SerializedName("releaseComplete") val releaseComplete: Boolean = false,
    @SerializedName("canStopAll") val canStopAll: Boolean = false,
    @SerializedName("fleetStopRequired") val fleetStopRequired: Boolean = false,
    @SerializedName("deviceCommand") val deviceCommand: DeviceCommandDto? = null,
    @SerializedName("captureId") val captureId: String? = null,
    @SerializedName("manualCommands") val manualCommands: Boolean = false,
)

data class DeviceConfigResponse(
    @SerializedName("fleetControl") val fleetControl: FleetControlDto? = null,
)

data class ManualCollectionRequest(
    val action: String,
    val stopGeneration: Long? = null,
    val observedCommandId: Long? = null,
    val amapMode: String? = null,
    val requestId: String = java.util.UUID.randomUUID().toString(),
)

data class ManualCollectionResponse(val command: DeviceCommandDto)

data class FleetGenerationRequest(
    @SerializedName("stopGeneration") val stopGeneration: Long,
)

data class FleetStopRequest(@SerializedName("requestId") val requestId: String)

data class FleetStopResponse(
    @SerializedName("status") val status: String = "",
    @SerializedName("stopGeneration") val stopGeneration: Long = 0,
    @SerializedName("releasedTaskCount") val releasedTaskCount: Int = 0,
    @SerializedName("deviceCount") val deviceCount: Int = 0,
)

data class MapCaptureResult(
    @SerializedName("id") val id: String,
    @SerializedName("jpeg") val jpeg: String?,
)

interface ServerApi {
    @POST("api/v1/devices/me/map-capture")
    suspend fun submitMapCapture(@Body body: MapCaptureResult)

    @POST("api/v1/nonformal-collection/start")
    suspend fun prepareNonformal(): NonformalBatchDto

    @GET("api/v1/nonformal-collection/status")
    suspend fun nonformalStatus(): NonformalBatchDto

    @POST("api/v1/devices/me/rate-limit-switch")
    suspend fun rateLimitSwitch(@Body body: RateLimitSwitchRequest): Map<String, Any>

    @POST("api/v1/devices/me/command-result")
    suspend fun acknowledgeDeviceCommand(@Body body: DeviceCommandAckRequest): Map<String, Any>

    @GET("api/v1/devices/me/config")
    suspend fun deviceConfig(): DeviceConfigResponse

    @POST("api/v1/devices/me/command")
    suspend fun manualCommand(@Body body: ManualCollectionRequest): ManualCollectionResponse

    @POST("api/v1/devices/me/resume")
    suspend fun resumeDevice(@Body body: FleetGenerationRequest): DeviceConfigResponse

    @POST("api/v1/devices/me/stopped")
    suspend fun acknowledgeStop(@Body body: FleetGenerationRequest): DeviceConfigResponse

    @POST("api/v1/devices/stop-all")
    suspend fun stopAllDevices(@Body body: FleetStopRequest): FleetStopResponse

    @POST("api/v1/devices/register")
    suspend fun register(@Body body: DeviceRegisterRequest): DeviceRegisterResponse

    @POST("api/v1/devices/heartbeat")
    suspend fun heartbeat(@Body body: HeartbeatRequest): Map<String, Any>

    @POST("api/v1/device-tasks/claim")
    suspend fun claimTask(@Body body: ClaimTaskRequest): ClaimTaskResponse

    @POST("api/v1/device-tasks/{taskId}/ack")
    suspend fun acknowledgeTask(@Path("taskId") taskId: String, @Body body: TaskActionRequest): Map<String, Any>

    @POST("api/v1/device-tasks/{taskId}/progress")
    suspend fun reportProgress(@Path("taskId") taskId: String, @Body body: TaskActionRequest): Map<String, Any>

    @POST("api/v1/device-tasks/{taskId}/complete")
    suspend fun completeTask(@Path("taskId") taskId: String, @Body body: TaskActionRequest): Map<String, Any>

    @POST("api/v1/device-tasks/{taskId}/release")
    suspend fun releaseTask(@Path("taskId") taskId: String, @Body body: TaskActionRequest): Map<String, Any>

    @POST("api/v1/device-tasks/{taskId}/fail")
    suspend fun failTask(@Path("taskId") taskId: String, @Body body: TaskActionRequest): Map<String, Any>

    @POST("api/v1/observations/batches")
    suspend fun uploadObservations(@Body body: ObservationUploadRequest): ObservationUploadResponse

    @POST("api/v1/admin/henan-poi/import")
    suspend fun importHenanPois(
        @Header("x-admin-key") adminKey: String,
        @Body body: HenanPoiImportRequest,
    ): HenanPoiImportResponse

    @GET("api/v1/admin/henan-poi/import-status")
    suspend fun henanPoiImportStatus(
        @Header("x-admin-key") adminKey: String,
    ): HenanPoiImportResponse

    @POST("api/v1/admin/henan-tasks/reset")
    suspend fun resetHenanTasks(
        @Header("x-admin-key") adminKey: String,
        @Body body: HenanTaskResetRequest,
    ): HenanTaskResetResponse

    @GET("health")
    suspend fun health(): Map<String, String>
}
