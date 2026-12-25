package com.tigercode.evcollector.ui

import android.content.res.Configuration
import android.os.Bundle
import android.os.SystemClock
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import com.google.android.material.tabs.TabLayout
import com.tigercode.evcollector.AppPreferences
import com.tigercode.evcollector.BuildConfig
import com.tigercode.evcollector.R
import com.tigercode.evcollector.accessibility.ChargingAccessibilityService
import com.tigercode.evcollector.databinding.ActivityMainBinding
import com.tigercode.evcollector.network.DeviceCommandClient
import com.tigercode.evcollector.privileged.ShizukuMapController.Availability
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** The tabs only change which views are visible. Neither navigation nor refresh starts work. */
internal class CollectorConsole(
    private val activity: AppCompatActivity,
    private val binding: ActivityMainBinding,
    savedState: Bundle?,
) {
    private val pages = with(binding) { listOf(collectPage, toolsPage, logPage, settingsPage) }
    private val clock = DateTimeFormatter.ofPattern("HH:mm:ss")
    private val startButtons = with(binding) {
        listOf(startCollectButton, startHighFrequencyButton, startNonformalCollectButton,
            localScanButton, syncNowButton, startHenanCollectButton, startMonitorCollectButton,
            startMonitorDetailButton)
    }

    init {
        val window = activity.window
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val light = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK != Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, binding.root).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            view.updatePadding(left = safe.left, top = safe.top, right = safe.right, bottom = safe.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(binding.root)
        binding.versionText.text = "v${BuildConfig.VERSION_NAME}"
        binding.consoleTabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                activity.currentFocus?.clearFocus()
                WindowCompat.getInsetsController(window, binding.root).hide(WindowInsetsCompat.Type.ime())
                pages.forEachIndexed { index, page -> page.isVisible = index == tab.position }
            }
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = pages[tab.position].scrollTo(0, 0)
        })
        binding.consoleTabs.getTabAt(savedState?.getInt(TAB) ?: 0)?.select()
        binding.fixPermissionsButton.setOnClickListener { showSettings() }
    }

    fun saveState(outState: Bundle) = outState.putInt(TAB, binding.consoleTabs.selectedTabPosition)

    fun showSettings() { binding.consoleTabs.getTabAt(pages.indexOf(binding.settingsPage))?.select() }

    fun showCollection() { binding.consoleTabs.getTabAt(0)?.select() }

    private fun TextView.update(value: String, color: Int) {
        if (text.toString() != value) text = value
        setTextColor(activity.getColor(color))
    }

    private fun TextView.signal(value: String, ready: Boolean) =
        update(value, if (ready) R.color.console_positive else R.color.console_warning)

    fun render(scanning: Boolean, starting: Boolean, syncing: Boolean, local: Boolean, shizuku: Availability) = with(binding) {
        val active = scanning || starting || syncing || local
        startButtons.forEach { it.isEnabled = !active }
        stopCollectButton.isVisible = scanning
        stopRunButton.isVisible = active && !scanning
        val state = when {
            scanning -> "调度运行中"
            syncing -> "同步中"
            local -> "本机扫描中"
            starting -> "正在启动"
            else -> "采集已停止"
        }
        runState.update(state, if (active) R.color.console_positive else R.color.console_ink)
        val mode = when {
            !scanning -> ""
            AppPreferences.isHighFrequency(activity) -> "5 公里高频 · 高德兜底"
            AppPreferences.isNonformalMode(activity) -> "名单外站点 · 高德补采"
            AppPreferences.isMonitorMode(activity) && AppPreferences.isPriorityStationMode(activity) -> "固定站点 · 高德兜底"
            AppPreferences.isMonitorMode(activity) -> "重点站点小时监控"
            else -> "普通采集"
        }
        currentMode.isVisible = scanning
        currentMode.text = mode
        val receipt = DeviceCommandClient.lastReceipt
        val stale = receipt?.isStale(SystemClock.elapsedRealtime()) == true
        val time = receipt?.serverTime?.atZone(ZoneId.systemDefault())?.format(clock)
        heartbeatText.update(when {
            time == null -> "等待心跳"
            stale -> "心跳延迟 · $time"
            else -> "最近心跳 $time"
        }, if (stale) R.color.console_warning else R.color.console_muted)

        val connected = ChargingAccessibilityService.isConnected()
        val access = when {
            connected -> "已连接"
            ChargingAccessibilityService.isEnabled(activity) -> "等待连接"
            else -> "未开启"
        }
        accessibilitySummary.signal(access, connected)
        accessibilityDetail.text = "无障碍服务：$access"
        shizukuSummary.signal(when (shizuku) {
            Availability.READY -> "已授权"
            Availability.MISSING -> "未安装"
            Availability.STOPPED -> "未运行"
            Availability.OUTDATED -> "需更新"
            Availability.NEEDS_PERMISSION -> "未授权"
        }, shizuku == Availability.READY)
        fixPermissionsButton.isVisible = !connected || shizuku != Availability.READY

        val remote = AppPreferences.remoteStatus(activity)
        val error = AppPreferences.remoteError(activity)
        serviceStatusText.isVisible = remote.isNotBlank() && (scanning || syncing || error.isNotBlank() || remote.startsWith("无法开始"))
        serviceStatusText.text = remote
        remoteError.isVisible = error.isNotBlank() && error != remote
        remoteError.text = error
        val detail = remote.takeUnless { !active && it == "本设备采集已停止" }.orEmpty()
        dispatchDetail.text = listOf(state, mode, detail, error).filter { it.isNotBlank() }.distinct().joinToString("\n")
        val logs = AppPreferences.logs(activity).takeLast(40).asReversed()
        clearLogButton.isEnabled = logs.isNotEmpty()
        val text = logs.joinToString("\n\n").ifBlank { "暂无运行日志" }
        if (logText.text.toString() != text) logText.text = text
    }

    private companion object { const val TAB = "console.tab" }
}
