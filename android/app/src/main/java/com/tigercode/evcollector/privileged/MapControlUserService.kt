package com.tigercode.evcollector.privileged

import android.content.ComponentName
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.Process
import android.util.Log
import androidx.annotation.Keep
import com.tigercode.evcollector.BuildConfig
import com.tigercode.evcollector.core.control.MapProcessPolicy
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

internal const val PEER_COLLECTOR = "com.tigercode.bdcollector"

/** Loaded by Shizuku as shell/root, not as a regular Android Service. */
@Keep
class MapControlUserService : IMapControlService.Stub() {
    override fun destroy() = exitProcess(0)

    @Synchronized
    override fun forceStopMap(): Bundle {
        val target = MapProcessPolicy.targetFor(BuildConfig.APPLICATION_ID)
        val executingUid = Process.myUid()
        val callerUid = Binder.getCallingUid()
        val userId = callerUid / 100_000
        val result = Bundle().apply {
            putString("package", target.packageName)
            putInt("executing_uid", executingUid)
            putInt("user_id", userId)
        }
        try {
            check(executingUid == 2000 || executingUid == 0) { "Shizuku 未提供 shell/root 身份" }
            Log.i(TAG, "STOP_REQUEST package=${target.packageName} user=$userId uid=$executingUid caller=$callerUid")
            command("强行停止", 6_000, "/system/bin/am", "force-stop", "--user", userId.toString(), target.packageName)
            val dump = command("读取停止状态", 6_000, "/system/bin/dumpsys", "package", target.packageName)
            val stopped = MapProcessPolicy.stoppedForUser(dump, userId)
            Log.i(TAG, "STOP_STATE package=${target.packageName} user=$userId stopped=$stopped")
            val processes = command("核实后台进程", 4_000, "/system/bin/ps", "-A", "-o", "UID,NAME")
            val remaining = MapProcessPolicy.runningMapProcesses(processes, target, userId)
            val success = stopped == true && remaining.isEmpty()
            val message = when {
                stopped == null -> "未能核实${target.displayName}的停止状态，请重试"
                !success -> "${target.displayName}关闭未通过核验：stopped=$stopped，残留进程=${remaining.size}"
                else -> "${target.displayName}已强行停止，后台残留进程 0 个"
            }
            result.putBoolean("success", success)
            result.putString("message", message)
            Log.i(TAG, "success=$success package=${target.packageName} user=$userId uid=$executingUid stopped=$stopped remaining=${remaining.size}")
        } catch (error: Exception) {
            result.putBoolean("success", false)
            result.putString("message", "关闭失败：${error.message ?: error.javaClass.simpleName}")
            Log.w(TAG, "Stop failed for ${target.packageName}", error)
        }
        return result
    }

    /** Request a launcher activity only; the caller must separately confirm the actual foreground. */
    @Synchronized
    override fun launchMap(): Bundle = launch()

    @Synchronized
    override fun wakePeerCollector(): Bundle = launch(PEER_COLLECTOR)

    @Synchronized
    override fun wakeOwnCollector(): Bundle = launch(BuildConfig.APPLICATION_ID)

    private fun launch(collector: String? = null): Bundle {
        val target = MapProcessPolicy.targetFor(BuildConfig.APPLICATION_ID)
        val packageName = collector ?: target.packageName
        val label = if (collector != null) "采集助手" else target.displayName
        val executingUid = Process.myUid()
        val callerUid = Binder.getCallingUid()
        val userId = callerUid / 100_000
        val result = Bundle().apply {
            putString("package", packageName)
            putInt("executing_uid", executingUid)
            putInt("user_id", userId)
        }
        try {
            check(executingUid == 2000 || executingUid == 0) { "Shizuku 未提供 shell/root 身份" }
            Log.i(TAG, "START_REQUEST package=$packageName user=$userId uid=$executingUid caller=$callerUid")
            // am start -p can fail on launchers without CATEGORY_DEFAULT. Resolve the installed
            // map alias (it changes by version), then explicitly start only the expected package.
            val component = if (collector != null) {
                ComponentName(packageName, "com.tigercode.evcollector.ui.MainActivity")
            } else {
                val resolved = command(
                    "解析地图入口", 4_000, "/system/bin/cmd", "package", "resolve-activity", "--brief",
                    "--user", userId.toString(), "-a", Intent.ACTION_MAIN, "-c", Intent.CATEGORY_LAUNCHER,
                    "-p", packageName,
                )
                checkNotNull(resolved.lineSequence().mapNotNull { ComponentName.unflattenFromString(it.trim()) }
                    .firstOrNull { it.packageName == packageName }) { "未找到${label}启动入口" }
            }
            val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            val output = command(
                "启动$label", 10_000, "/system/bin/am", "start", "--user", userId.toString(),
                "-a", Intent.ACTION_MAIN, "-c", Intent.CATEGORY_LAUNCHER,
                "-n", component.flattenToShortString(), "-f", flags.toString(),
            )
            // Activity Manager can print an error even when its command exits with code zero.
            check(!output.contains("Error:", ignoreCase = true) && !output.contains("Exception", ignoreCase = true)) {
                "系统未接受${label}启动请求：${output.trim().take(160)}"
            }
            result.putBoolean("success", true)
            result.putString("message", "已通过 Shizuku 请求启动${label}，等待前台核验")
        } catch (error: Exception) {
            result.putBoolean("success", false)
            result.putString("message", "启动失败：${error.message ?: error.javaClass.simpleName}")
            Log.w(TAG, "Start failed for $packageName", error)
        }
        return result
    }

    /** Argument arrays only; bounded execution and output, including error paths. */
    private fun command(label: String, timeoutMs: Long, vararg arguments: String): String {
        val process = ProcessBuilder(*arguments).redirectErrorStream(true).start()
        val reader = Executors.newSingleThreadExecutor { task ->
            Thread(task, "map-control-output").apply { isDaemon = true }
        }
        val output = reader.submit<String> {
            process.inputStream.bufferedReader().use { stream ->
                val text = StringBuilder()
                val buffer = CharArray(4096)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    if (text.length + count > 1_048_576) throw IOException("$label 输出过长，无法核验")
                    text.append(buffer, 0, count)
                }
                text.toString()
            }
        }
        try {
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                throw IOException("$label 超时")
            }
            val text = output.get(1_000, TimeUnit.MILLISECONDS)
            check(process.exitValue() == 0) { "$label 失败（退出码 ${process.exitValue()}）：${text.take(240)}" }
            return text
        } finally {
            if (process.isAlive) process.destroyForcibly()
            runCatching { process.inputStream.close() }
            runCatching { process.outputStream.close() }
            runCatching { process.errorStream.close() }
            output.cancel(true)
            reader.shutdownNow()
        }
    }

    companion object {
        private const val TAG = "ShizukuMapControl"
    }
}
