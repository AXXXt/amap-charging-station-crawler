package com.tigercode.evcollector.engine

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.tigercode.evcollector.AppPreferences
import com.tigercode.evcollector.CooldownAlarmScheduler
import com.tigercode.evcollector.accessibility.ChargingAccessibilityService
import com.tigercode.evcollector.core.engine.AmapSliderRestartPolicy as Policy
import com.tigercode.evcollector.core.model.NodeSnapshot
import com.tigercode.evcollector.network.FleetControlClient
import com.tigercode.evcollector.network.RateLimitSwitchRequest
import com.tigercode.evcollector.network.RetrofitClient
import com.tigercode.evcollector.network.TaskActionRequest
import com.tigercode.evcollector.privileged.ShizukuMapController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import retrofit2.HttpException

internal fun collectPageText(root: NodeSnapshot): String {
    val values = mutableListOf<String>()
    fun walk(node: NodeSnapshot) {
        if (node.text.isNotBlank()) values.add(node.text)
        if (node.contentDescription.isNotBlank()) values.add(node.contentDescription)
        node.children.forEach { walk(it) }
    }
    walk(root)
    return values.joinToString("\n")
}

class AmapSliderRestartException(phrase: String, val rateLimited: Boolean) :
    IllegalStateException(
        if (rateLimited) "高德提示${phrase}，暂停领取，释放当前任务后检查重启次数"
        else "高德提示${phrase}，暂停领任务，关闭地图后休息2分钟，重开后等待1分钟"
    )

/** Private durable state. A manual stop cancels the restart but must not discard a held lease. */
object AmapSliderRecoveryStore {
    data class PendingLease(val taskId: String, val deviceCode: String, val leaseToken: String, val mode: String)
    private const val RESTARTS = "rate_limit_restarts"
    private val gson = Gson()
    private fun prefs(context: Context) = context.getSharedPreferences("amap_slider_recovery", Context.MODE_PRIVATE)
    fun bootCount(context: Context): Int = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)

    @Synchronized fun state(context: Context): Policy.State? {
        val raw = prefs(context).getString("state", null) ?: return null
        val saved = gson.fromJson(raw, Policy.State::class.java)
        val restored = Policy.restore(saved, bootCount(context))
        if (restored != saved) save(context, restored)
        return restored
    }
    @Synchronized fun save(context: Context, state: Policy.State) {
        check(prefs(context).edit().putString("state", gson.toJson(state)).commit()) { "无法保存高德恢复进度" }
    }
    // Persist the lease and recovery together so a process restart cannot skip the release.
    @Synchronized fun request(context: Context, lease: PendingLease?, rateLimited: Boolean) {
        val edit = prefs(context).edit()
        if (lease != null) edit.putString("pending_lease", gson.toJson(lease))
        if (AppPreferences.isScanning(context) && state(context) == null) {
            edit.putString("state", gson.toJson(Policy.requested(bootCount(context), rateLimited)))
        }
        check(edit.commit()) { "无法保存待释放任务及高德恢复进度" }
    }
    @Synchronized fun transition(context: Context, next: Policy.State) {
        if (!AppPreferences.isScanning(context)) return
        val current = state(context) ?: return
        val edit = prefs(context).edit().putString("state", gson.toJson(next))
        // Record a confirmed launch and its deadline in the same write. Failed launches do not count.
        if (current.phase == Policy.Phase.REOPENING && next.phase == Policy.Phase.WARMING && next.rateLimited) {
            edit.putInt(RESTARTS, restarts(context) + 1)
        }
        check(edit.commit()) { "无法保存高德恢复进度" }
    }
    fun restarts(context: Context): Int = prefs(context).getInt(RESTARTS, 0)
    @Synchronized fun taskCompleted(context: Context) {
        if (restarts(context) > 0) prefs(context).edit().remove(RESTARTS).apply()
    }
    // Reaching the home page alone does not prove the next detail screen is accessible.
    @Synchronized fun finishWait(context: Context) {
        check(prefs(context).edit().remove("state").commit()) { "无法结束高德恢复等待" }
        CooldownAlarmScheduler.cancel(context)
    }
    @Synchronized fun cancel(context: Context) {
        prefs(context).edit().remove("state").remove(RESTARTS).commit()
        CooldownAlarmScheduler.cancel(context)
    }
    @Synchronized fun pendingLease(context: Context): PendingLease? =
        prefs(context).getString("pending_lease", null)?.let { gson.fromJson(it, PendingLease::class.java) }
    @Synchronized fun saveForRelease(context: Context, lease: PendingLease) {
        check(prefs(context).edit().putString("pending_lease", gson.toJson(lease)).commit()) { "无法保存待归还任务" }
    }
    @Synchronized fun clearLease(context: Context, expected: PendingLease) {
        if (pendingLease(context) != expected) return
        check(prefs(context).edit().remove("pending_lease").commit()) { "无法保存任务释放结果" }
    }
    fun blocksNewTask(context: Context): Boolean = state(context) != null || pendingLease(context) != null
}

/** Called only between tasks, after SyncManager has unwound collection and stopped lease renewal. */
class AmapSliderRecoveryController(
    private val context: Context,
    private val notify: (String) -> Unit,
) {
    private companion object {
        // The engine and stopped heartbeat may both try to return the same lease.
        val releaseLock = Mutex()
    }

    private fun running() = AppPreferences.isScanning(context)
    private var lastLoggedStatus = ""
    private var scheduledDeadlineElapsed = 0L

    private fun status(message: String, log: Boolean = false) {
        if (message != AppPreferences.remoteStatus(context)) {
            AppPreferences.setRemoteStatus(context, message)
            notify(message)
        }
        if (log && lastLoggedStatus != message) {
            AppPreferences.appendLog(context, "高德恢复：$message")
            lastLoggedStatus = message
        }
    }

    suspend fun releasePendingLease(): Boolean = releaseLock.withLock { releaseCurrentLease() }

    private suspend fun releaseCurrentLease(): Boolean = withContext(Dispatchers.IO) {
        val lease = AmapSliderRecoveryStore.pendingLease(context) ?: return@withContext true
        try {
            val api = FleetControlClient.api(context)
            val body = TaskActionRequest(deviceCode = lease.deviceCode, mode = lease.mode, leaseToken = lease.leaseToken)
            if (lease.mode.startsWith("MONITOR")) {
                check(api.releaseTask(lease.taskId, body)["released"] == true) { "服务端未确认任务释放" }
            } else {
                // The legacy NORMAL queue has no release endpoint; use its existing retry protocol.
                api.failTask(lease.taskId, body.copy(errorCode = "SLIDER_RESTART", errorMessage = "地图暂停，重启高德后重试", retryable = true))
            }
            AmapSliderRecoveryStore.clearLease(context, lease)
            AppPreferences.appendLog(context, if (lease.mode.startsWith("MONITOR")) "高德恢复：当前任务已释放回队列" else "高德恢复：普通任务已提交重试")
            true
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val detail = if (error is HttpException && error.code() == 409) runCatching {
                JsonParser.parseString(error.response()?.errorBody()?.string().orEmpty()).asJsonObject.get("detail")?.asString
            }.getOrNull() else null
            if (detail in setOf("TASK_LEASE_STALE", "TASK_NOT_ACTIVE", "TASK_NOT_FOUND")) {
                AmapSliderRecoveryStore.clearLease(context, lease)
                AppPreferences.appendLog(context, "高德恢复：原任务租约已不属于本机，无需再次释放")
                true
            } else {
                // Do not log tokens, server bodies, or guess that a failed request released the task.
                status("任务释放尚未确认，已暂停领取；请检查网络与服务端接口", log = true)
                false
            }
        }
    }

    suspend fun step(): Boolean = try {
        stepAllowed()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        status("高德恢复暂未完成（${error.javaClass.simpleName}），保持暂停并重试", log = true)
        delay(10_000L)
        true
    }

    private var switchId: String? = null

    private suspend fun switchToBaidu() {
        if (AppPreferences.isHighFrequency(context)) {
            status("高德限频，高频采集已停止，不切换到普通采集", log = true)
            AppPreferences.setScanning(context, false)
            return
        }
        val api = FleetControlClient.api(context)
        val control = FleetControlClient.control(context, api)
        if (!running()) return
        if (control.stopRequired || !control.releaseComplete) {
            delay(3_000L) // Let the independent stop watcher cancel this engine.
            return
        }
        val id = switchId ?: java.util.UUID.randomUUID().toString().also { switchId = it }
        try {
            api.rateLimitSwitch(RateLimitSwitchRequest(id, control.stopGeneration))
            // The independent accessibility poller joins this engine before acknowledging STOP.
            status("高德重启两次仍限频，已申请切换百度，等待停采确认", log = true)
        } catch (error: HttpException) {
            if (error.code() >= 500) throw error
            if (!running()) return
            AppPreferences.setScanning(context, false)
            val reason = when (error.code()) {
                404, 405 -> "请升级调度服务"
                409 -> when (val detail = runCatching {
                    JsonParser.parseString(error.response()?.errorBody()?.string().orEmpty()).asJsonObject.get("detail")?.asString
                }.getOrNull()) {
                    "SWITCH_STOPPED" -> "本机或百度端受全停保护，请确认后手动恢复对应采集端"
                    "SWITCH_PEER_BUSY" -> "百度端正在采集、归还任务或执行指令"
                    else -> detail?.takeIf { it.startsWith("请") || it.startsWith("同机") || it.startsWith("设备") || it.startsWith("目标端") }
                        ?.take(100) ?: "请检查同机百度采集端是否在线、空闲且已授权，以及设备停采状态"
                }
                else -> "请检查设备注册和调度服务（${error.code()}）"
            }
            val message = "高德重启两次仍限频，已暂停，未能切换百度。$reason"
            AppPreferences.setRemoteStatus(context, message, message)
            AppPreferences.appendLog(context, message)
        }
        delay(5_000L)
    }

    private suspend fun stepAllowed(): Boolean {
        if (!AmapSliderRecoveryStore.blocksNewTask(context)) return false
        if (!running()) return true
        if (!releasePendingLease()) {
            delay(10_000L)
            return true
        }
        if (!running()) return true
        val state = AmapSliderRecoveryStore.state(context) ?: return true
        val service = ChargingAccessibilityService.current()
        when (state.phase) {
            Policy.Phase.STOPPING -> {
                val completed = AmapSliderRecoveryStore.restarts(context)
                if (state.rateLimited && Policy.onRateLimit(completed) == Policy.Decision.SWITCH_TO_BAIDU) {
                    switchToBaidu()
                    return true
                }
                val attempt = if (state.rateLimited) "限频恢复 ${completed + 1}/${Policy.MAX_RATE_LIMIT_RESTARTS}" else "滑块恢复"
                status("$attempt，正在通过 Shizuku 关闭高德后台", log = true)
                val result = ShizukuMapController.forceStopMap(context) {
                    !running() || AmapSliderRecoveryStore.state(context)?.phase != Policy.Phase.STOPPING
                }
                if (!running()) return true
                if (!result.success) {
                    status("${result.message}；保持暂停，10秒后重试", log = true)
                    delay(10_000L)
                    return true
                }
                if (!state.rateLimited && service?.launchCollectorApp() != true) {
                    status("高德已关闭，返回采集 App 未成功，保持暂停并重试", log = true)
                    delay(10_000L)
                    return true
                }
                if (!running()) return true
                AmapSliderRecoveryStore.transition(context, Policy.afterStop(SystemClock.elapsedRealtime(), AmapSliderRecoveryStore.bootCount(context), state.rateLimited))
                if (!state.rateLimited) status("高德后台已关闭，已返回采集 App，休息2分钟", log = true)
            }
            Policy.Phase.REOPENING -> {
                status(if (state.rateLimited) "高德已关闭，立即重新打开" else "休息结束，正在打开高德地图", log = true)
                if (service?.launchAmap() != true) {
                    status("打开高德地图未成功，保持暂停，10秒后重试", log = true)
                    delay(10_000L)
                    return true
                }
                if (!running()) return true
                AmapSliderRecoveryStore.transition(context, Policy.afterOpen(SystemClock.elapsedRealtime(), AmapSliderRecoveryStore.bootCount(context), state.rateLimited))
                val message = if (state.rateLimited) {
                    "高德已重启 ${AmapSliderRecoveryStore.restarts(context)}/${Policy.MAX_RATE_LIMIT_RESTARTS}，等待2分钟后复查"
                } else "高德已打开，等待1分钟后恢复采集"
                status(message, log = true)
            }
            Policy.Phase.RESTING, Policy.Phase.WARMING -> {
                val remaining = Policy.remainingMs(state, SystemClock.elapsedRealtime())
                if (remaining == 0L) {
                    val next = Policy.advance(state, SystemClock.elapsedRealtime())
                    if (next == null) {
                        if (state.rateLimited) {
                            val root = service?.freshSnapshot()
                            if (root == null) {
                                status("等待高德回到前台，暂不领取任务")
                                delay(5_000L)
                                return true
                            }
                            if (!running()) return true
                            val count = AmapSliderRecoveryStore.restarts(context)
                            when (Policy.afterRateLimitWait(collectPageText(root), count)) {
                                Policy.Decision.RESTART -> {
                                    AmapSliderRecoveryStore.transition(context, Policy.requested(state.bootCount, true))
                                    return true
                                }
                                Policy.Decision.SWITCH_TO_BAIDU -> {
                                    switchToBaidu()
                                    return true
                                }
                                Policy.Decision.MANUAL -> {
                                    AppPreferences.setScanning(context, false)
                                    status("高德出现验证或访问异常，本机已暂停，请人工检查", log = true)
                                    return true
                                }
                                Policy.Decision.RESUME -> Unit
                            }
                        }
                        AmapSliderRecoveryStore.finishWait(context)
                        status("打开后等待已结束，继续领取任务采集", log = true)
                    } else {
                        AmapSliderRecoveryStore.transition(context, next)
                    }
                    return true
                }
                if (scheduledDeadlineElapsed != state.deadlineElapsedMs) {
                    CooldownAlarmScheduler.schedule(context, System.currentTimeMillis() + remaining)
                    scheduledDeadlineElapsed = state.deadlineElapsedMs
                }
                val seconds = ((remaining + 9_999L) / 10_000L) * 10L
                status(when {
                    state.rateLimited -> "高德已重启 ${AmapSliderRecoveryStore.restarts(context)}/${Policy.MAX_RATE_LIMIT_RESTARTS}，约${seconds}秒后复查"
                    state.phase == Policy.Phase.RESTING -> "采集 App 休息中，约${seconds}秒后打开高德"
                    else -> "高德已打开，约${seconds}秒后恢复采集"
                })
                delay(minOf(1_000L, remaining))
                return true
            }
        }
        return true
    }
}
