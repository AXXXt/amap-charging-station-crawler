package com.tigercode.evcollector.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

data class DeviceCommandReceipt(val key: String, val status: String, val error: String = "")

// Accessibility can reconnect while a manual resume is in flight. An old STOP receipt
// must not cancel that click. A running engine, global stop or release barrier still wins.
internal fun FleetControlDto.needsLocalStop(active: Boolean, firstSeen: Boolean): Boolean {
    if (!stopRequired && releaseComplete) return false
    val stop = deviceCommand?.takeIf { it.action == "STOP" && it.stopGeneration == stopGeneration }
    if (stop?.status == "QUEUED") return false // Joined by DeviceCommandProcessor.
    if (active) return true
    return firstSeen && (fleetStopRequired || !releaseComplete || stop?.status != "APPLIED")
}

// Keep non-dispatch operations and pre-upgrade servers on the original local start path.
internal fun FleetControlDto.manualStart(amapMode: String?): ManualCollectionRequest? =
    if (amapMode != null && manualCommands) ManualCollectionRequest("START", stopGeneration, deviceCommand?.commandId, amapMode)
    else null

/** Commands are receipts, not a persistent instruction to auto-restart after a later stop. */
internal class DeviceCommandProcessor(
    private val mode: String,
    private val identity: () -> String,
    private val load: () -> DeviceCommandReceipt?,
    private val save: (DeviceCommandReceipt) -> Unit,
    private val readControl: suspend () -> FleetControlDto,
    private val stop: suspend () -> Unit,
    private val start: suspend (Boolean, Boolean, String) -> Unit,
    private val acknowledge: suspend (DeviceCommandDto, String, String) -> Unit,
    private val prepareStart: suspend (suspend () -> Boolean) -> Unit,
    private val prepareRestart: suspend (suspend () -> Boolean) -> Unit = { error("请升级 App 以支持重新启动") },
    private val switchMap: suspend (Boolean, suspend () -> Boolean) -> Unit = { _, _ -> error("请升级采集端") },
    private val switchReady: () -> Boolean = { false },
    private val autoReady: () -> Boolean = { false },
) {
    private fun current(command: DeviceCommandDto, control: FleetControlDto): Boolean =
        control.supported && command.stopGeneration == control.stopGeneration &&
            control.deviceCommand?.commandId == command.commandId && control.deviceCommand?.status == "QUEUED"

    suspend fun apply(control: FleetControlDto) {
        val command = control.deviceCommand ?: return
        if (!current(command, control)) return
        if (command.action == "STOP") {
            stop()
            if (!control.releaseComplete || !command.releaseComplete) return
            if (command.switching) {
                try {
                    check(!command.switchExpired) { "切换已超时，请重新操作" }
                    switchMap(false) {
                        val latest = readControl()
                        current(command, latest) && latest.releaseComplete && latest.deviceCommand?.switchExpired == false
                    }
                    // New servers require a heartbeat after the switch request. Older servers omit this field.
                    if (command.switchPeerAwake != null) {
                        check(withTimeoutOrNull(20_000L) {
                            do {
                                val latest = readControl()
                                if (!current(command, latest) || !latest.releaseComplete || latest.deviceCommand?.switchExpired != false) {
                                    return@withTimeoutOrNull false
                                }
                                if (latest.deviceCommand.switchPeerAwake == true) break
                                delay(600L)
                            } while (true)
                            true
                        } == true) { "同机采集端未及时响应或切换已取消，请检查无障碍和后台权限" }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    acknowledge(command, "FAILED", (error.message ?: "关闭地图失败").take(500))
                    return
                }
            }
            acknowledge(command, "APPLIED", "")
            return
        }
        if (command.action !in setOf("START", "RESTART") || control.stopRequired || !control.releaseComplete || !command.releaseComplete) return
        val key = "${identity()}|${command.stopGeneration}|${command.commandId}"
        val saved = load()?.takeIf { it.key == key }
        if (saved != null) {
            if (saved.status == "EXECUTING") {
                stop()
                val failed = DeviceCommandReceipt(key, "FAILED", "上次启动或重启执行中断，请重新发送指令")
                save(failed)
                acknowledge(command, failed.status, failed.error)
            } else acknowledge(command, saved.status, saved.error)
            return
        }
        // Check before stop(): stopping clears scheduled rest state on the Baidu client.
        if (command.switching && (command.switchExpired || !switchReady())) {
            val failed = DeviceCommandReceipt(key, "FAILED", "切换已超时、设备正在休息或地图权限不可用")
            save(failed)
            acknowledge(command, failed.status, failed.error)
            return
        }
        if (command.automatic && !autoReady()) {
            val failed = DeviceCommandReceipt(key, "FAILED", "设备已停采、休息或地图不在前台，取消自动重启")
            save(failed)
            acknowledge(command, failed.status, failed.error)
            return
        }
        // Quiesce the previous engine and join its release work before changing collection mode.
        stop()
        val fresh = readControl()
        if (!current(command, fresh) || fresh.stopRequired || !fresh.releaseComplete) return
        save(DeviceCommandReceipt(key, "EXECUTING"))
        val receipt = try {
            val phoneMode = mode == "PRIORITY_DETAIL" && command.action == "START" &&
                command.mode in setOf("AMAP_DISPATCH", "AMAP_HOURLY")
            check(command.mode == mode || phoneMode) { "采集模式不匹配，请更新 App 和采集服务器" }
            val restarting = command.action == "RESTART"
            val allowed: suspend () -> Boolean = {
                val latest = readControl()
                current(command, latest) && !latest.stopRequired && latest.releaseComplete &&
                    latest.deviceCommand?.switchExpired != true
            }
            when {
                command.switching -> switchMap(true, allowed)
                restarting -> prepareRestart(allowed)
                else -> prepareStart(allowed)
            }
            // A newer STOP during either foreground transition must win before any lease is claimed.
            if (!allowed()) {
                stop()
                return
            }
            start(restarting, command.switching, command.mode)
            DeviceCommandReceipt(key, "APPLIED")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            stop()
            DeviceCommandReceipt(key, "FAILED", (error.message ?: "启动失败").take(500))
        }
        save(receipt)
        val after = readControl()
        if (!current(command, after)) {
            if (after.stopRequired || !after.releaseComplete) stop()
            return
        }
        acknowledge(command, receipt.status, receipt.error)
    }
}
