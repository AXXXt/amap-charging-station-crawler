package com.tigercode.tencentcollector

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

fun Context.catalog() = if (assets.list("")?.contains("stations.json")==true)
    assets.open("stations.json").bufferedReader().use { JSONArray(it.readText()).objects() } else emptyList()
fun Context.prefs() = getSharedPreferences("collector",Context.MODE_PRIVATE)
fun Context.store() = File(getExternalFilesDir(null) ?: filesDir,"runs")

class CollectorService : AccessibilityService(), Phone {
    companion object {
        @Volatile var current: CollectorService? = null
            private set
        val running = AtomicBoolean(false)
        @Volatile var controlsVisible=false
        @Volatile var stopped=false
        @Volatile var progress=""
        @Volatile private var highSession: HighFrequencyService.Session?=null
        @Volatile private var interruption: String?=null
        fun stop(reason: String?=null) {
            if (!stopped) interruption=reason
            stopped=true
            highSession?.close()
            Android10Capture.current?.close()
        }
    }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) { /* Idle until an explicit Start. */ }
    override fun onServiceConnected() { current=this }
    override fun onInterrupt() { stop("无障碍服务中断，请检查权限后重新开始") }
    override fun onDestroy() { if (current===this) { stop("无障碍服务已断开，请重新授权"); current=null };super.onDestroy() }
    private var remote: TaskClient?=null
    private var collecting=false
    override val highFrequency get()=highSession!=null
    // Network retry waits must never recurse into renewIfDue().
    private fun checkPermit() {
        interruption?.let { throw Halt("NEEDS_HUMAN",it) }
        if (stopped || current!==this) throw Halt("STOPPED","已停止任务")
        highSession?.beat()
    }
    override fun checkRunning() {
        checkPermit()
        val delayed=remote?.renewIfDue()==true
        checkPermit()
        if (delayed && collecting) throw Retry("连接已恢复，重新核对地图页面")
    }
    // Never interact with another app. Once the user leaves the map, only the collector's
    // own Stop button is available; returning to the map cannot replay a stale tap.
    override fun foreground(): AccessibilityNodeInfo {
        checkRunning()
        val node=root()
        if (!controlsVisible && node?.packageName?.toString()==MAP) return node
        val gate=StopWindow(packageName)
        var owner=node?.packageName?.toString()
        while (gate.waiting(if (controlsVisible) packageName else owner,SystemClock.elapsedRealtime())) {
            log("地图操作已暂停，请点“停止采集”。超时将自动结束。")
            Thread.sleep(150)
            checkRunning()
            owner=root()?.packageName?.toString()
        }
        throw Halt("INTERRUPTED","腾讯地图已离开前台，采集已停止")
    }
    private fun awaitMap() {
        val deadline=SystemClock.elapsedRealtime()+12000
        while (controlsVisible || root()?.packageName?.toString()!=MAP) {
            checkRunning()
            if (SystemClock.elapsedRealtime()>=deadline) throw Halt("INTERRUPTED","腾讯地图未打开，已停止")
            Thread.sleep(250)
        }
        foreground();pause(1800)
    }
    override fun root(): AccessibilityNodeInfo? {
        if (Build.VERSION.SDK_INT>=33) clearCache()
        return rootInActiveWindow
    }
    override fun capture(): Bitmap {
        foreground()
        if (Build.VERSION.SDK_INT>=30) return accessibilityFrame()
        val session=Android10Capture.current ?: throw Halt("INTERRUPTED","屏幕共享已停止")
        return session.frame(this)
    }
    @android.annotation.TargetApi(30)
    private fun accessibilityFrame(): Bitmap {
        val pending=CompletableFuture<Bitmap>()
        takeScreenshot(Display.DEFAULT_DISPLAY,mainExecutor,object: TakeScreenshotCallback {
            override fun onFailure(errorCode: Int) { pending.completeExceptionally(Halt("INTERRUPTED","系统截屏失败：$errorCode")) }
            override fun onSuccess(screenshot: ScreenshotResult) {
                try {
                    screenshot.hardwareBuffer.use { buf ->
                        val raw=checkNotNull(Bitmap.wrapHardwareBuffer(buf,screenshot.colorSpace))
                        try {
                            val frame=checkNotNull(raw.copy(Bitmap.Config.ARGB_8888,false))
                            if (!pending.complete(frame)) frame.recycle()
                        }
                        finally { raw.recycle() }
                    }
                } catch (e:Exception) { pending.completeExceptionally(e) }
            }
        })
        return try { pending.get(6,TimeUnit.SECONDS) }
        catch (e:Exception) {
            if (!pending.cancel(false)) pending.thenAccept { it.recycle() }
            throw e.cause as? Halt ?: Halt("INTERRUPTED","无法临时读取电站画面")
        }
    }
    override fun gesture(x: Int, y: Int, endY: Int, ms: Long) {
        foreground()
        val path=Path().apply { moveTo(x.toFloat(),y.toFloat()); if (endY!=y) lineTo(x.toFloat(),endY.toFloat()) }
        val gesture=GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path,0,ms)).build()
        val pending=CompletableFuture<Boolean>()
        val started=dispatchGesture(gesture,object: GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) { pending.complete(true) }
            override fun onCancelled(gestureDescription: GestureDescription?) { pending.complete(false) }
        },null)
        if (!started || !pending.get(4,TimeUnit.SECONDS)) throw Halt("INTERRUPTED","手势被中断")
    }
    override fun back() { foreground(); if(!performGlobalAction(GLOBAL_ACTION_BACK)) throw Retry("系统返回失败") }
    private var prefix=""
    override fun log(message: String) { progress=prefix+message }
    private fun pause(ms:Long) {
        val until=System.currentTimeMillis()+ms
        while (System.currentTimeMillis()<until) {
            foreground();Thread.sleep(minOf(500L,(until-System.currentTimeMillis()).coerceAtLeast(1)))
        }
    }
    private fun pace() {
        val now=System.currentTimeMillis();val p=prefs()
        val stamps=p.getString("history","").orEmpty().split(',').mapNotNull { it.toLongOrNull() }
        val delay=maxOf(CollectionPacingPolicy.requiredDetailDelayMs(stamps,now),p.getLong("cooldown",0)-now)
        if (delay>0) { log("批次间隔，等待 ${delay/1000} 秒");pause(delay) }
    }
    private fun account() {
        val now=System.currentTimeMillis();val p=prefs()
        val stamps=p.getString("history","").orEmpty().split(',').mapNotNull { it.toLongOrNull() }+now
        val target=p.getInt("target",Random.nextInt(25,31));val done=p.getInt("done",0)+1
        p.edit().apply {
            putString("history",CollectionPacingPolicy.pruneDetailEntries(stamps,now).joinToString(","))
            if (done>=target) {
                putLong("cooldown",now+Random.nextLong(300000,480001));putInt("target",Random.nextInt(25,31));putInt("done",0)
            } else { putInt("target",target);putInt("done",done) }
        }.apply()
    }
    /** No polling on startup. An empty remote queue must never fall back to a local batch. */
    fun startTasks(activity: android.app.Activity, high: Boolean, tappedAt: Long) {
        val intent=packageManager.getLaunchIntentForPackage(MAP) ?: error("找不到腾讯地图")
        var mapOpened=false
        fun waitOffline(op:String, seconds:Long) {
            val action=when(op) { "result"->"重传暂存结果"; "renew"->"续租"; else->"重新连接" }
            log("高频采集 · 网络异常，${seconds} 秒后$action")
            repeat((seconds*4).toInt()) {
                checkPermit()
                if (mapOpened && (controlsVisible || root()?.packageName?.toString()!=MAP))
                    throw Halt("INTERRUPTED","重连期间腾讯地图已离开前台，请手动重新开始")
                if (!mapOpened && !controlsVisible) throw Halt("INTERRUPTED","等待重连时请保持采集应用在前台")
                Thread.sleep(250)
            }
        }
        val client=TaskClient(prefs(),high,::checkPermit,::waitOffline)
        if (!running.compareAndSet(false,true)) return
        stopped=false; interruption=null; prefix=""; progress=if (high) "正在连接高频服务…" else "正在领取待补采站点…"
        try {
            if (high) highSession=HighFrequencyService.open(activity)
        } catch (e:Exception) {
            running.set(false);throw e
        }
        Thread({
            var finished=0; var complete=0
            var phase="ERROR"
            val batch="tasks-"+LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"))
            val folder=File(store(),batch)
            try {
                highSession?.awaitReady()
                checkPermit()
                client.openSession(tappedAt)
                remote=client
                try { client.retryPending() } catch (e:Halt) {
                    if (!high || e.status!="EXPIRED") throw e
                }
                // No map launch just to poll. Abandon only the old lease, never the stop fence.
                fun nextTask(): org.json.JSONObject? {
                    while (true) {
                        checkRunning()
                        if (high && mapOpened) Screen.read(foreground()).safe()
                        if (high && !mapOpened && !controlsVisible) throw Halt("INTERRUPTED","请保持采集应用在前台等待")
                        val next=try { client.claim() } catch (e:Halt) {
                            if (!high || e.status!="EXPIRED") throw e
                            continue
                        }
                        if (!high || next!=null) return next
                        prefix=""
                        progress="高频采集 · 等待百度转入缺项，已处理 $finished 站"
                        repeat(24) { checkPermit();Thread.sleep(500) }
                    }
                }
                var task=nextTask() ?: throw Halt("EMPTY","暂无待补采站点，未打开地图")
                checkRunning()
                val opened=CompletableFuture<Boolean>()
                mainExecutor.execute {
                    if (stopped || opened.isDone || activity.isDestroyed || !activity.hasWindowFocus()) opened.complete(false)
                    else opened.complete(runCatching { activity.startActivity(intent) }.isSuccess)
                }
                val launched=try { opened.get(5,TimeUnit.SECONDS) } finally { opened.cancel(false) }
                if (!launched) throw Halt("INTERRUPTED","请保持采集应用在前台再开始")
                awaitMap()
                mapOpened=true
                check(folder.mkdirs())
                prefs().edit().putString("last",batch).apply()
                Names.loadCatalog(catalog())
                Reader(assets.open("rec.onnx").use { it.readBytes() }).use { reader ->
                    while (true) {
                        try {
                            checkRunning()
                            val fields=task.getInt("missing")
                            val label=when(fields) { TARIFF -> "分时电价"; PILES -> "电桩状态"; else -> "分时电价和电桩状态" }
                            val station=Station(task.getJSONObject("station"))
                            prefix="${station.name} · 补$label\n"
                            if (folder.usableSpace < 300L*1024*1024) throw Halt("DISK_FULL","剩余空间不足 300 MB")
                            pace();foreground()
                            val dir=File(folder,"task-${task.getLong("id")}")
                            collecting=true
                            val result=try { Collector(this,reader,dir).collect(station,fields) }
                                       finally { collecting=false }
                            if (result.has("tencent_name")) account()
                            val status=result.getString("status")
                            if (status !in setOf("OK","PARTIAL","NO_MATCH","SKIP_GENERIC","RETRY_EXHAUSTED")) {
                                throw Halt(status,result.getJSONArray("issues").let { it.optString(it.length()-1,status) })
                            }
                            if (high) checkPermit() else foreground()
                            log("正在回传补采结果")
                            val receipt=client.submit(result)
                            finished++
                            if (receipt.getInt("remaining")==0 && receipt.getString("status")!="FAILED") complete++
                            File(dir,"receipt.json").writeText(receipt.toString())
                        } catch (e:Halt) {
                            if (!high || e.status!="EXPIRED") throw e
                            log("该站任务已过期，保留本机记录，继续等待下一站")
                        }
                        pause(Random.nextLong(2500,4500));foreground()
                        task=nextTask() ?: break
                    }
                }
                progress="本次补采结束：处理 $finished 站，已齐全 $complete 站，仍缺 ${finished-complete} 站"
            } catch(e:Exception) {
                phase=when ((e as? Halt)?.status) {
                    "STOPPED","FLEET_STOPPED" -> "STOPPED"
                    "NEEDS_HUMAN","INTERRUPTED" -> "HUMAN"
                    else -> "ERROR"
                }
                progress="${prefix}${if(e is Halt) e.message else "补采中断，请检查设备或网络"}\n已处理 $finished 站，齐全 $complete 站"
            } finally {
                remote=null
                highSession?.close();highSession=null
                Android10Capture.current?.close()
                client.releaseIfUnsubmitted()
                runCatching { client.report(phase) }
                prefs().edit().putString("summary",progress).apply()
                running.set(false)
            }
        },"tencent-tasks").start()
    }

    fun startBatch(activity: android.app.Activity, start: Int, count: Int) {
        val intent=packageManager.getLaunchIntentForPackage(MAP) ?: error("找不到腾讯地图")
        if (!running.compareAndSet(false,true)) return
        stopped=false;interruption=null;prefix="";progress="等待腾讯地图打开"
        try { activity.startActivity(intent) } catch (e:Exception) { running.set(false);throw e }
        Thread({
            val batch=LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"))
            var ok=0;var finished=0
            try {
                val rows=catalog();Names.loadCatalog(rows)
                require(start>=1 && count>=1 && count<=rows.size-start+1)
                val folder=File(store(),batch).apply { check(mkdirs()) }
                prefs().edit().putString("last",batch).putInt("next",start).apply()
                awaitMap()
                Reader(assets.open("rec.onnx").use { it.readBytes() }).use { reader ->
                    for (i in start until start+count) {
                        checkRunning()
                        prefix="第 $i 站  ·  ${i-start+1}/$count\n"
                        if (folder.usableSpace < 300L*1024*1024) throw Halt("DISK_FULL","剩余空间不足 300 MB")
                        pace();foreground()
                        val result=Collector(this,reader,File(folder,"station-$i")).collect(Station(rows[i-1]))
                        val status=result.getString("status")
                        val issues=result.getJSONArray("issues")
                        if (result.has("tencent_name")) account()
                        if (status=="OK") ok++
                        if (status !in setOf("OK","PARTIAL","NO_MATCH","SKIP_GENERIC","RETRY_EXHAUSTED")) {
                            throw Halt(status,issues.optString(0,status))
                        }
                        checkRunning()
                        finished++
                        prefs().edit().putInt("next",i+1).apply()
                        if (i<start+count-1) pause(Random.nextLong(2500,4500))
                    }
                }
                progress="已检查 $finished 站，完整 $ok 站，待复核 ${finished-ok} 站"
            } catch(e:Exception) {
                progress="${prefix}${e.message ?: e.javaClass.simpleName}\n已检查 $finished 站，完整 $ok 站"
            } finally {
                Android10Capture.current?.close()
                prefs().edit().putString("summary",progress).apply();running.set(false)
            }
        },"tencent-collector").start()
    }
}

/** Allow a short trip through Recents/Home, then at most 30 seconds on our own controls. */
internal class StopWindow(private val app: String) {
    private var until: Long?=null
    private var atControls=false
    fun waiting(owner: String?, now: Long): Boolean {
        if (owner==app) {
            if (!atControls) { atControls=true;until=now+30_000 }
        } else {
            if (atControls || owner !in setOf(null,"com.android.systemui","com.miui.home","com.android.launcher3")) return false
            if (until==null) until=now+5_000
        }
        return now < checkNotNull(until)
    }
}
