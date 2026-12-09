package com.tigercode.evcollector.network

import android.content.Context
import android.os.Build
import com.tigercode.evcollector.AppPreferences
import com.tigercode.evcollector.CollectorVersions
import retrofit2.HttpException

object NonformalCollectionClient {
    suspend fun prepare(context: Context, baiduFirst: Boolean): NonformalBatchDto {
        val api = FleetControlClient.api(context)
        val registered = api.register(DeviceRegisterRequest(
            activationCode = AppPreferences.activationCode(context),
            deviceCode = AppPreferences.deviceCode(context), name = Build.MODEL,
            appVersion = CollectorVersions.APP_VERSION, parserVersion = CollectorVersions.PARSER_VERSION,
            targetAppVersion = "", capabilities = collectorCapabilities(context),
        ))
        if (registered.deviceToken.isNotBlank()) AppPreferences.saveDeviceToken(context, registered.deviceToken)
        check(registered.features?.get("nonformalPileDetails") == 1) {
            "请先部署支持名单外电桩详情采集的服务端，再使用此入口"
        }
        val result = try {
            if (baiduFirst) api.prepareNonformal() else api.nonformalStatus()
        } catch (error: HttpException) {
            if (error.code() == 404) throw IllegalStateException("服务端尚未部署名单外采集接口，请先部署", error)
            throw error
        }
        check(result.status != "NOT_STARTED") { "请先在百度端点击名单外采集，建立本次任务" }
        check(result.status != "COMPLETED") { "本批名单外站点已采集结束，不会重复开启" }
        if (baiduFirst) check(result.primaryRemaining > 0) { "百度已完成本批任务，请使用高德端补采入口" }
        return result
    }
}
