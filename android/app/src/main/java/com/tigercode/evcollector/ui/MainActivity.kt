package com.tigercode.evcollector.ui

import com.tigercode.evcollector.network.DeviceHealth

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.tigercode.evcollector.privileged.ShizukuMapController
import com.tigercode.evcollector.AppPreferences
import com.tigercode.evcollector.CollectorKeepAliveService
import com.tigercode.evcollector.accessibility.ChargingAccessibilityService
import com.tigercode.evcollector.data.CollectorRepository
import com.tigercode.evcollector.databinding.ActivityMainBinding
import com.tigercode.evcollector.network.RetrofitClient
import com.tigercode.evcollector.network.HenanPoiImportRequest
import com.tigercode.evcollector.network.HenanTaskResetRequest
import com.tigercode.evcollector.engine.CollectionEngine
import com.tigercode.evcollector.engine.CollectionListener
import com.tigercode.evcollector.engine.CollectionState
import com.tigercode.evcollector.network.FleetControlClient
import com.tigercode.evcollector.network.FleetStopRequest
import com.tigercode.evcollector.network.SyncManager
import com.tigercode.evcollector.network.SyncOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var shizukuControls: ShizukuControls
    private lateinit var repository: CollectorRepository
    private lateinit var engine: CollectionEngine

    private val refreshHandler = Handler(Looper.getMainLooper())
    private val refreshRunnable = object : Runnable {
        override fun run() {
            refreshUi()
            refreshHandler.postDelayed(this, 2000)
        }
    }

    private var currentState = CollectionState.IDLE
    private var currentMessage = "待机"
    private var currentStation = ""
    private var stationCount = 0
    private var collectionJob: Job? = null
    private var startJob: Job? = null
    private var fleetWatchJob: Job? = null

    private val engineListener = CollectionListener { state, message, count, station ->
        currentState = state
        currentMessage = message
        currentStation = station
        stationCount = count
        refreshUi()
    }

    override fun onResume() {
        super.onResume()
        com.tigercode.evcollector.network.DeviceCommandClient.pollNow()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.allowWindowCapture.apply {
            isChecked = DeviceHealth.allowed(this@MainActivity)
            isEnabled = android.os.Build.VERSION.SDK_INT >= 34
            setOnCheckedChangeListener { _, checked ->
                if (checked && (!DeviceHealth.secure(AppPreferences.serverUrl(this@MainActivity)) ||
                        binding.serverUrlInput.text.toString().trimEnd('/') != AppPreferences.serverUrl(this@MainActivity).trimEnd('/'))) {
                    isChecked = false
                    Toast.makeText(this@MainActivity, "请先保存 HTTPS 服务端地址", Toast.LENGTH_LONG).show()
                } else DeviceHealth.approve(this@MainActivity, checked)
            }
        }
        repository = CollectorRepository(this)
        engine = CollectionEngine(this, repository) {
            SyncManager(this, repository, engine).uploadLocalResultsOnly()
        }
        engine.addListener(engineListener)
        com.tigercode.evcollector.network.DeviceCommandClient.attachActivity(this) {
            engine.stop()
            startJob?.cancelAndJoin()
            fleetWatchJob?.cancelAndJoin()
            collectionJob?.cancelAndJoin()
            engine.stopForRemote()
        }

        binding.serverUrlInput.setText(AppPreferences.serverUrl(this))
        binding.activationCodeInput.setText(AppPreferences.activationCode(this))
        binding.deviceNameInput.setText(AppPreferences.deviceName(this))
        binding.cityInput.setText("")
        binding.districtInput.setText("")
        binding.keywordInput.setText("")

        binding.saveConfigButton.setOnClickListener { saveConfig() }
        binding.openAccessibilityButton.setOnClickListener { openAccessibilitySettings() }
        binding.openAmapButton.setOnClickListener { openAmap() }
        shizukuControls = ShizukuControls(
            this, binding.shizukuStatusText, binding.shizukuAuthorizeButton,
            binding.shizukuStopMapButton,
        ) { AppPreferences.isScanning(this) || engine.isRunning() || fleetStartInProgress || collectionJob?.isActive == true }
        binding.startHighFrequencyButton.setOnClickListener { startWithFleetPermission { startHighFrequency() } }
        binding.startNonformalCollectButton.setOnClickListener { startWithFleetPermission { startNonformalCollect() } }
        binding.startCollectButton.setOnClickListener { startWithFleetPermission("AMAP_DISPATCH") { startCollector() } }
        binding.stopCollectButton.setOnClickListener { stopCollector(); reportManualStop() }
        binding.syncNowButton.setOnClickListener { startWithFleetPermission { syncNow() } }
        binding.importHenanPoiButton.setOnClickListener { importHenanPois() }
        binding.startHenanCollectButton.setOnClickListener { startWithFleetPermission("AMAP_DISPATCH") { startHenanCollect() } }
        binding.startMonitorCollectButton.setOnClickListener { startWithFleetPermission("AMAP_HOURLY") { startMonitorCollect() } }
        binding.startMonitorDetailButton.setOnClickListener { startWithFleetPermission("PRIORITY_DETAIL") { startPriorityDetailCollect() } }
        binding.resetHenanTasksButton.setOnClickListener { confirmResetHenanTasks() }
        binding.localScanButton.setOnClickListener { startWithFleetPermission { startLocalScan() } }
        binding.stopRunButton.setOnClickListener { stopRunning(); reportManualStop() }
        binding.clearLogButton.setOnClickListener { clearLogs() }

        // 升级安装/系统回收后，只要用户仍处于“设备调度”状态，打开 App 就自动恢复服务。
        if (AppPreferences.isScanning(this)) {
            requestNotificationPermissionIfNeeded()
            CollectorKeepAliveService.start(this)
        }

        refreshHandler.post(refreshRunnable)
        refreshUi()
    }

    override fun onDestroy() {
        com.tigercode.evcollector.network.DeviceCommandClient.detachActivity(this)
        refreshHandler.removeCallbacks(refreshRunnable)
        startJob?.cancel()
        fleetWatchJob?.cancel()
        collectionJob?.cancel()
        engine.removeListener(engineListener)
        engine.stop()
        super.onDestroy()
    }

    private fun saveConfig(): Boolean {
        val serverUrl = binding.serverUrlInput.text?.toString()?.trim().orEmpty()
        val normalizedServerUrl = AppPreferences.normalizeServerUrl(serverUrl)
        if (normalizedServerUrl == null) {
            Toast.makeText(this, "服务端地址必须以 http:// 或 https:// 开头", Toast.LENGTH_LONG).show()
            AppPreferences.appendLog(this, "配置保存失败：服务端地址格式错误")
            binding.serverUrlInput.setText(AppPreferences.serverUrl(this))
            refreshUi()
            return false
        }
        if (normalizedServerUrl != AppPreferences.serverUrl(this)) binding.allowWindowCapture.isChecked = false
        AppPreferences.saveServerUrl(
            this,
            normalizedServerUrl,
        )
        AppPreferences.saveActivationCode(
            this,
            binding.activationCodeInput.text?.toString().orEmpty(),
        )
        AppPreferences.saveDeviceName(
            this,
            binding.deviceNameInput.text?.toString()?.trim().orEmpty(),
        )
        AppPreferences.appendLog(this, "配置已保存")
        refreshUi()
        return true
    }

    private var fleetStartInProgress = false

    private var manualStopJob: Job? = null

    private fun reportManualStop() {
        if (manualStopJob?.isActive == true) return
        manualStopJob = lifecycleScope.launch { FleetControlClient.reportManualStop(applicationContext) }
    }

    private fun startWithFleetPermission(amapMode: String? = null, action: suspend () -> Unit) {
        if (ShizukuMapController.isBusy) {
            Toast.makeText(this, "正在关闭地图，请稍候再操作", Toast.LENGTH_SHORT).show()
            return
        }
        if (fleetStartInProgress) return
        if (AppPreferences.isScanning(this) || engine.isRunning() || collectionJob?.isActive == true) {
            Toast.makeText(this, "本机正在采集，请先停止后再开始", Toast.LENGTH_SHORT).show()
            return
        }
        if (!saveConfig()) return
        fleetStartInProgress = true
        startJob = lifecycleScope.launch {
            try {
                manualStopJob?.join()
                if (amapMode != null) requestNotificationPermissionIfNeeded()
                if (FleetControlClient.resumeManually(this@MainActivity, amapMode) && isActive) action()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val message = "无法开始：${error.message ?: error.javaClass.simpleName}"
                AppPreferences.setRemoteStatus(this@MainActivity, message)
                AppPreferences.appendLog(this@MainActivity, message)
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
            } finally {
                fleetStartInProgress = false
                refreshUi()
            }
        }
    }

    private fun startCollector() {
        AppPreferences.setNonformalMode(this, false)
        if (!saveConfig()) return
        requestNotificationPermissionIfNeeded()
        AppPreferences.setMonitorMode(this, false)
        AppPreferences.setScanning(this, true)
        CollectorKeepAliveService.start(this)
        AppPreferences.setRemoteStatus(this, "设备调度已启动")
        refreshUi()
    }

    private fun stopCollector() {
        startJob?.cancel()
        fleetWatchJob?.cancel()
        collectionJob?.cancel()
        engine.stop()
        AppPreferences.setMonitorMode(this, false)
        AppPreferences.setScanning(this, false)
        CollectorKeepAliveService.stop(this)
        AppPreferences.setRemoteStatus(this, "设备调度已停止")
        refreshUi()
    }

    private fun syncNow() {
        if (!saveConfig()) return
        collectionJob = lifecycleScope.launch {
            startActivityFleetWatcher()
            try {
            AppPreferences.setRemoteStatus(this@MainActivity, "正在同步")
            refreshUi()
            engine.awaitReadyForNextTask()
            when (
                val outcome = SyncManager(this@MainActivity, repository, engine).runOnce()
            ) {
                is SyncOutcome.Completed -> {
                    AppPreferences.setRemoteStatus(
                        this@MainActivity,
                        "同步完成，采集 ${outcome.stationCount} 个站点",
                    )
                    AppPreferences.appendLog(
                        this@MainActivity,
                        "同步完成，采集 ${outcome.stationCount} 个站点",
                    )
                }
                is SyncOutcome.Skipped -> {
                    AppPreferences.setRemoteStatus(
                        this@MainActivity,
                        "任务已跳过：${outcome.stationName}",
                        outcome.reason,
                    )
                    AppPreferences.appendLog(
                        this@MainActivity,
                        "任务已跳过：${outcome.stationName}（${outcome.reason}）",
                    )
                }
                is SyncOutcome.DetailRiskReleased -> {
                    AppPreferences.setRemoteStatus(
                        this@MainActivity,
                        "详情页风控，任务已释放",
                        outcome.message,
                    )
                    AppPreferences.appendLog(
                        this@MainActivity,
                        "详情页风控，任务已释放: ${outcome.message}",
                    )
                }
                is SyncOutcome.SliderRestart -> {
                    val recovery = com.tigercode.evcollector.engine.AmapSliderRecoveryController(this@MainActivity) { }
                    recovery.releasePendingLease()
                    AppPreferences.setRemoteStatus(this@MainActivity, "高德地图恢复", outcome.message)
                    if (AppPreferences.isScanning(this@MainActivity)) {
                        CollectorKeepAliveService.resumeAfterCooldown(this@MainActivity)
                    }
                }
                is SyncOutcome.HumanVerification -> {
                    AppPreferences.setScanning(this@MainActivity, false)
                    AppPreferences.setRemoteStatus(
                        this@MainActivity,
                        "人机验证，等待人工处理",
                        outcome.message,
                    )
                    AppPreferences.appendLog(
                        this@MainActivity,
                        "本机已暂停，请手动完成验证后点击开始采集: ${outcome.message}",
                    )
                }
                is SyncOutcome.Failed -> {
                    AppPreferences.setRemoteStatus(
                        this@MainActivity,
                        outcome.title,
                        outcome.message,
                    )
                    AppPreferences.appendLog(this@MainActivity, "${outcome.title}: ${outcome.message}")
                }
                is SyncOutcome.FleetStopped -> {
                    currentMessage = "收到全部停止指令，需手动开始"
                }
                is SyncOutcome.NoTask -> {
                    if (outcome.finished) AppPreferences.setScanning(this@MainActivity, false)
                    AppPreferences.setRemoteStatus(this@MainActivity, outcome.message)
                    AppPreferences.appendLog(this@MainActivity, outcome.message)
                }
            }
            refreshUi()
            } finally {
                fleetWatchJob?.cancel()
                fleetWatchJob = null
            }
        }
    }

    private fun importHenanPois() {
        if (!saveConfig()) return
        binding.importHenanPoiButton.isEnabled = false
        AppPreferences.setRemoteStatus(this, "正在按地市导入河南候选站点")
        AppPreferences.appendLog(this, "启动后台导入：郑州优先，随后按地市继续导入")
        refreshUi()
        lifecycleScope.launch {
            try {
                val api = RetrofitClient.serverApi(
                    AppPreferences.serverUrl(this@MainActivity),
                    this@MainActivity,
                )
                var status = api.importHenanPois(
                    adminKey = "dev-admin-key",
                    body = HenanPoiImportRequest(),
                )
                while (status.status == "RUNNING" && !status.ready) {
                    val city = status.currentCity.ifBlank { "首个地市" }
                    AppPreferences.setRemoteStatus(
                        this@MainActivity,
                        "正在导入${city}，完成后即可开始采集",
                    )
                    refreshUi()
                    delay(2_000)
                    status = api.henanPoiImportStatus("dev-admin-key")
                }
                if (status.ready) {
                    val message = "${status.message}；已新增 ${status.created} 条任务"
                    AppPreferences.setRemoteStatus(this@MainActivity, message)
                    AppPreferences.appendLog(
                        this@MainActivity,
                        "$message（进度 ${status.citiesCompleted}/${status.citiesTotal}，后台持续导入）",
                    )
                    AppPreferences.setHenanImportReady(this@MainActivity, true)
                    Toast.makeText(
                        this@MainActivity,
                        "首个地市已导入，可边采集边继续导入",
                        Toast.LENGTH_LONG,
                    ).show()
                } else {
                    val message = status.message.ifBlank { "河南POI导入未生成可采集任务" }
                    throw IllegalStateException(message)
                }
            } catch (error: Exception) {
                val message = error.message ?: error.javaClass.simpleName
                AppPreferences.setRemoteStatus(this@MainActivity, "导入失败", message)
                AppPreferences.appendLog(this@MainActivity, "河南POI导入失败: $message")
            } finally {
                binding.importHenanPoiButton.isEnabled = true
                refreshUi()
            }
        }
    }

    private fun startHighFrequency() {
        if (!ChargingAccessibilityService.isConnected()) {
            Toast.makeText(this, "请先开启无障碍服务", Toast.LENGTH_SHORT).show()
            openAccessibilitySettings()
            return
        }
        requestNotificationPermissionIfNeeded()
        AppPreferences.setNonformalMode(this, false)
        AppPreferences.setPriorityStationMode(this, false)
        AppPreferences.setMonitorMode(this, true)
        AppPreferences.setHighFrequency(this, true)
        AppPreferences.setRemoteStatus(this, "5公里竞品高频采集 · 高德兜底（30分钟一轮）")
        AppPreferences.setScanning(this, true)
        CollectorKeepAliveService.start(this)
        refreshUi()
    }

    private suspend fun startNonformalCollect() {
        if (!ChargingAccessibilityService.isConnected()) {
            Toast.makeText(this, "请先开启无障碍服务", Toast.LENGTH_SHORT).show()
            openAccessibilitySettings()
            return
        }
        AppPreferences.setNonformalMode(this, true)
        try {
            val batch = com.tigercode.evcollector.network.NonformalCollectionClient.prepare(this, false)
            requestNotificationPermissionIfNeeded()
            AppPreferences.setPriorityStationMode(this, false)
            AppPreferences.setMonitorMode(this, true)
            val message = "名单外补采已启动：仅领取百度转入任务（本批${batch.stationCount}站）"
            AppPreferences.setRemoteStatus(this, message)
            AppPreferences.appendLog(this, message)
            AppPreferences.setScanning(this, true)
            CollectorKeepAliveService.start(this)
            refreshUi()
        } catch (error: Exception) {
            AppPreferences.setNonformalMode(this, false)
            throw error
        }
    }

    private fun startHenanCollect() {
        AppPreferences.setNonformalMode(this, false)
        if (!ChargingAccessibilityService.isConnected()) {
            Toast.makeText(this, "请先开启无障碍服务", Toast.LENGTH_SHORT).show()
            openAccessibilitySettings()
            return
        }
        requestNotificationPermissionIfNeeded()
        AppPreferences.setMonitorMode(this, false)
        AppPreferences.setScanning(this, true)
        CollectorKeepAliveService.start(this)
        AppPreferences.setRemoteStatus(this, "河南站点采集已启动")
        AppPreferences.appendLog(this, "已启动河南省重卡站点采集调度")
        ChargingAccessibilityService.current()?.launchAmap()
        refreshUi()
    }

    private fun startMonitorCollect() {
        AppPreferences.setNonformalMode(this, false)
        if (!saveConfig()) return
        if (!ChargingAccessibilityService.isConnected()) {
            Toast.makeText(this, "请先开启无障碍服务", Toast.LENGTH_SHORT).show()
            openAccessibilitySettings()
            return
        }
        requestNotificationPermissionIfNeeded()
        AppPreferences.setMonitorMode(this, true)
        AppPreferences.setPriorityStationMode(this, false)
        AppPreferences.setScanning(this, true)
        CollectorKeepAliveService.start(this)
        AppPreferences.setRemoteStatus(this, "重点站点小时监控已启动")
        AppPreferences.appendLog(this, "已启动重点站点小时监控滚动调度")
        ChargingAccessibilityService.current()?.launchAmap()
        refreshUi()
    }
    private fun startPriorityDetailCollect() {
        AppPreferences.setNonformalMode(this, false)
        if (!saveConfig()) return
        if (!ChargingAccessibilityService.isConnected()) {
            Toast.makeText(this, "请先开启无障碍服务", Toast.LENGTH_SHORT).show()
            openAccessibilitySettings()
            return
        }
        requestNotificationPermissionIfNeeded()
        AppPreferences.setMonitorMode(this, true)
        AppPreferences.setPriorityStationMode(this, true)
        AppPreferences.setScanning(this, true)
        CollectorKeepAliveService.start(this)
        AppPreferences.setRemoteStatus(this, "高德224站详情循环采集已启动")
        AppPreferences.appendLog(this, "已启动高德224站详情循环采集：电价、电桩明细、分时电价及服务费")
        ChargingAccessibilityService.current()?.launchAmap()
        refreshUi()
    }

    private fun confirmResetHenanTasks() {
        AlertDialog.Builder(this)
            .setTitle("确认重置任务表")
            .setMessage(
                "将把全部河南任务重置为待领取，并清空租约、尝试次数和进度。\n\n" +
                    "结果表和快照表不会删除。建议先停止其他正在采集的手机。"
            )
            .setNegativeButton("取消", null)
            .setPositiveButton("确认重置") { _, _ ->
                if (AppPreferences.isScanning(this)) stopCollector()
                resetHenanTasks()
            }
            .show()
    }

    private fun resetHenanTasks() {
        if (!saveConfig()) return
        binding.resetHenanTasksButton.isEnabled = false
        AppPreferences.setRemoteStatus(this, "正在重置任务表")
        refreshUi()
        lifecycleScope.launch {
            try {
                val api = RetrofitClient.serverApi(
                    AppPreferences.serverUrl(this@MainActivity),
                    this@MainActivity,
                )
                val response = api.resetHenanTasks(
                    adminKey = "dev-admin-key",
                    body = HenanTaskResetRequest(),
                )
                val pending = response.statusCounts["PENDING"] ?: response.total
                val message = "任务表已重置：共 ${response.total} 条，待领取 $pending 条"
                AppPreferences.setRemoteStatus(this@MainActivity, message)
                AppPreferences.appendLog(this@MainActivity, message)
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
            } catch (error: Exception) {
                val message = error.message ?: error.javaClass.simpleName
                AppPreferences.setRemoteStatus(this@MainActivity, "任务表重置失败", message)
                AppPreferences.appendLog(this@MainActivity, "任务表重置失败: $message")
                Toast.makeText(this@MainActivity, "重置失败: $message", Toast.LENGTH_LONG).show()
            } finally {
                binding.resetHenanTasksButton.isEnabled = true
                refreshUi()
            }
        }
    }

    private fun startLocalScan() {
        if (!ChargingAccessibilityService.isConnected()) {
            Toast.makeText(this, "请先开启无障碍服务", Toast.LENGTH_SHORT).show()
            openAccessibilitySettings()
            return
        }
        val city = binding.cityInput.text?.toString()?.trim().orEmpty()
        val district = binding.districtInput.text?.toString()?.trim().orEmpty()
        val keyword = binding.keywordInput.text?.toString()?.trim().orEmpty()
        engine.startLocal(city, district, keyword, engineListener)
        startActivityFleetWatcher(localScan = true)
        refreshUi()
    }

    private fun startActivityFleetWatcher(localScan: Boolean = false) {
        fleetWatchJob?.cancel()
        fleetWatchJob = lifecycleScope.launch {
            val api = FleetControlClient.api(this@MainActivity)
            while (isActive) {
                    val stopped = try {
                        val control = FleetControlClient.control(this@MainActivity, api)
                        if (control.stopRequired || !control.releaseComplete) control else null
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        null
                    }
                    if (stopped != null) {
                        engine.stop()
                        // Finish the bounded receipt before cancelling the collecting job.
                        FleetControlClient.stopAndAcknowledge(this@MainActivity, api, stopped.stopGeneration)
                        collectionJob?.cancel()
                        currentMessage = "收到全部停止指令，需手动开始"
                        refreshUi()
                        return@launch
                    }
                    if (localScan && !engine.isRunning()) return@launch
                    delay(3_000L)
            }
        }
    }

    private fun stopRunning() {
        startJob?.cancel()
        fleetWatchJob?.cancel()
        collectionJob?.cancel()
        engine.stop()
        AppPreferences.setMonitorMode(this, false)
        AppPreferences.setScanning(this, false)
        CollectorKeepAliveService.stop(this)
        AppPreferences.setRemoteStatus(this, "运行已停止")
        AppPreferences.appendLog(this, "用户手动停止运行")
        refreshUi()
    }

    private fun clearLogs() {
        AppPreferences.clearLogs(this)
        refreshUi()
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (error: Exception) {
            Toast.makeText(this, "无法打开无障碍设置", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
        }
    }

    private fun openAmap() {
        if (com.tigercode.evcollector.engine.AmapSliderRecoveryStore.blocksNewTask(this)) {
            Toast.makeText(this, "高德地图恢复中，请等待恢复结束，或先停止运行", Toast.LENGTH_SHORT).show()
            return
        }
        if (ShizukuMapController.isBusy) {
            Toast.makeText(this, "正在关闭地图，请稍候再操作", Toast.LENGTH_SHORT).show()
            return
        }
        val service = ChargingAccessibilityService.current()
        if (service != null) {
            service.launchAmap()
            return
        }
        val launchIntent = packageManager.getLaunchIntentForPackage(
            ChargingAccessibilityService.AMAP_PACKAGE
        )
        if (launchIntent != null) {
            startActivity(launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } else {
            try {
                startActivity(
                    Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("market://details?id=${ChargingAccessibilityService.AMAP_PACKAGE}")
                    )
                )
            } catch (_: Exception) {
                Toast.makeText(this, "未安装高德地图", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun refreshUi() {
        if (!::binding.isInitialized) return
        if (::shizukuControls.isInitialized) shizukuControls.refresh()
        val accessibilityConnected = ChargingAccessibilityService.isConnected()
        val accessibilityEnabled = ChargingAccessibilityService.isEnabled(this)
        val scanning = AppPreferences.isScanning(this)
        binding.startHighFrequencyButton.isEnabled = !scanning
        binding.startNonformalCollectButton.isEnabled = !scanning
        binding.startHenanCollectButton.isEnabled = !scanning
        binding.startMonitorCollectButton.isEnabled = !scanning
        binding.startMonitorDetailButton.isEnabled = !scanning
        binding.serviceStatusText.text = buildString {
            append("无障碍服务: ")
            append(
                when {
                    accessibilityConnected -> "已连接"
                    accessibilityEnabled -> "已开启，等待系统连接"
                    else -> "未开启"
                }
            )
            append("\n设备调度: ")
            append(if (scanning) "运行中" else "已停止")
            append("\n采集模式: ")
            append(when {
                AppPreferences.isHighFrequency(this@MainActivity) -> "5公里高频 · 高德兜底"
                AppPreferences.isNonformalMode(this@MainActivity) -> "名单外补采（仅接百度转入）"
                AppPreferences.isMonitorMode(this@MainActivity) -> "重点站点小时监控"
                else -> "普通任务调度"
            })
            append("\n远程状态: ")
            append(AppPreferences.remoteStatus(this@MainActivity).ifBlank { "未同步" })
            if (AppPreferences.remoteError(this@MainActivity).isNotBlank()) {
                append("\n错误: ")
                append(AppPreferences.remoteError(this@MainActivity))
            }
        }
        binding.statusText.text = buildString {
            append("当前状态: ")
            append(currentState.label)
            append("\n")
            append(currentMessage)
            append("\n已采集站点: ")
            append(stationCount)
            if (currentStation.isNotBlank()) {
                append("\n当前站点: ")
                append(currentStation)
            }
        }
        binding.logText.text = AppPreferences.logs(this)
            .takeLast(40)
            .joinToString("\n")
            .ifBlank { "暂无日志" }
    }
}
