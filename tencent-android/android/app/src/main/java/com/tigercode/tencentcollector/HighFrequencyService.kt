package com.tigercode.tencentcollector

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** A one-shot supervisor, not a second collector. No Intent can start or resume work. */
internal class HighFrequencyService : Service() {
    companion object {
        private const val CHANNEL="high_frequency"
        private val main=Handler(Looper.getMainLooper())
        private var pending: Session?=null // main thread only

        fun open(context: Context): Session {
            check(pending==null)
            val session=Session(context.applicationContext)
            pending=session
            try {
                checkNotNull(context.startForegroundService(Intent(context,HighFrequencyService::class.java)))
            } catch (e: Exception) {
                pending=null
                throw Halt("INTERRUPTED","高频前台服务启动失败，请检查系统权限")
            }
            return session
        }
    }

    class Session(context: Context) {
        private val power=context.getSystemService(PowerManager::class.java)
        private val keyguard=context.getSystemService(KeyguardManager::class.java)
        val ready=CompletableFuture<Boolean>()
        var owner: HighFrequencyService?=null // main thread only
        @Volatile var lastBeat=SystemClock.elapsedRealtime()
        @Volatile var closed=false
        @Volatile var failure: String?=null

        fun awaitReady() {
            if (!runCatching { ready.get(8,TimeUnit.SECONDS) }.getOrDefault(false)) {
                if (closed && failure==null) throw Halt("STOPPED","已停止高频采集")
                throw Halt("INTERRUPTED",failure ?: "高频前台服务未就绪，未启动采集")
            }
            beat()
        }
        fun beat() {
            failure?.let { throw Halt("INTERRUPTED",it) }
            if (closed) throw Halt("STOPPED","已停止高频采集")
            if (!power.isInteractive || keyguard.isKeyguardLocked)
                throw Halt("NEEDS_HUMAN","手机已熄屏或锁定，解锁后请手动重新开始")
            lastBeat=SystemClock.elapsedRealtime()
        }
        fun close() {
            closed=true
            ready.complete(false)
            main.post {
                if (pending===this) pending=null
                owner?.takeIf { it.session===this }?.finishSession()
            }
        }
    }

    private var session: Session?=null
    private var lock: PowerManager.WakeLock?=null
    private val watchdog=object: Runnable {
        override fun run() {
            val run=session ?: return
            if (run.closed) return finishSession()
            if (SystemClock.elapsedRealtime()-run.lastBeat>75_000 || CollectorService.current==null ||
                !CollectorService.running.get()) {
                run.failure="高频采集长时间无响应或无障碍已断开，请检查后手动重新开始"
                return finishSession()
            }
            try {
                // A timed, non-reference-counted lock is refreshed only by a healthy session.
                // No ACQUIRE_CAUSES_WAKEUP, no keyguard dismissal and no system timeout edits.
                checkNotNull(lock).acquire(90_000L)
                main.postDelayed(this,20_000L)
            } catch (_: Exception) {
                run.failure="无法维持亮屏，请检查系统电源管理后重新开始"
                finishSession()
            }
        }
    }
    override fun onBind(intent: Intent?)=null

    @Suppress("DEPRECATION") // FLAG_KEEP_SCREEN_ON cannot keep another foreground activity (the map) awake.
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val run=pending
        pending=null
        if (run==null || run.closed || CollectorService.stopped) {
            run?.ready?.complete(false)
            if (session==null) stopSelf(startId)
            return START_NOT_STICKY
        }
        // A previous worker may have just closed while its main-thread cleanup was queued.
        if (session!=null) detach()
        session=run
        run.owner=this
        try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL,"高频采集",NotificationManager.IMPORTANCE_LOW))
            val open=PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),PendingIntent.FLAG_IMMUTABLE)
            val notice=Notification.Builder(this,CHANNEL).setSmallIcon(R.drawable.station)
                .setContentTitle("腾讯站点采集 · 高频模式运行中")
                .setContentText("保持亮屏，点此返回采集应用查看进度或停止")
                .setContentIntent(open).setOngoing(true).build()
            if (Build.VERSION.SDK_INT>=34) startForeground(2,notice,ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(2,notice)
            run.beat()
            lock=getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK,"TencentCollector:HighFrequency")
                .apply { setReferenceCounted(false) }
            watchdog.run()
            run.ready.complete(!run.closed)
        } catch (_: Exception) {
            run.failure="无法启动前台服务或保持亮屏，请检查权限和锁屏状态"
            finishSession()
        }
        return START_NOT_STICKY
    }
    private fun detach() {
        main.removeCallbacks(watchdog)
        lock?.let { if (it.isHeld) it.release() }
        lock=null
        session?.let { it.owner=null; it.closed=true; it.ready.complete(false) }
        session=null
    }
    private fun finishSession() {
        detach()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
    override fun onDestroy() {
        session?.failure="高频前台服务已中断，请手动重新开始"
        detach()
        super.onDestroy()
    }
}
