package com.tigercode.tencentcollector

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.widget.Toast
import java.nio.ByteBuffer

/** Android 10 only. Neither the grant nor the start action survives a process restart. */
internal class Android10Capture : Service() {
    private class Request(val grant: Intent, val start: () -> Unit)
    companion object {
        private const val CHANNEL="map_ocr"
        private const val STOP="stop_map_ocr"
        private var pending: Request?=null // Main thread only, consumed once by onStartCommand.
        @Volatile var current: Android10Capture?=null
            private set

        fun open(context: Context, grant: Intent, start: () -> Unit) {
            check(Build.VERSION.SDK_INT==29 && pending==null && current==null && !CollectorService.running.get())
            pending=Request(grant,start)
            try { checkNotNull(context.startForegroundService(Intent(context,Android10Capture::class.java))) }
            catch (e:Exception) { pending=null;throw e }
        }
    }
    @Volatile private var projection: MediaProjection?=null
    override fun onBind(intent: Intent?)=null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action==STOP) {
            if (current===this) CollectorService.stop() else stopSelf(startId)
            return START_NOT_STICKY
        }
        val request=pending
        pending=null
        if (Build.VERSION.SDK_INT!=29 || request==null || CollectorService.running.get()) {
            if (current!==this) stopSelf(startId)
            return START_NOT_STICKY
        }
        try {
            val notifications=getSystemService(NotificationManager::class.java)
            notifications.createNotificationChannel(NotificationChannel(CHANNEL,"腾讯地图画面识别",NotificationManager.IMPORTANCE_LOW))
            val stop=PendingIntent.getService(this,0,Intent(this,Android10Capture::class.java).setAction(STOP),PendingIntent.FLAG_IMMUTABLE)
            val notice=Notification.Builder(this,CHANNEL).setSmallIcon(R.drawable.station)
                .setContentTitle("腾讯站点采集 · 屏幕共享中").setContentText("仅按需识别腾讯地图，不保存图片")
                .setOngoing(true).addAction(Notification.Action.Builder(null,"停止采集",stop).build()).build()
            startForeground(1,notice,ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            val session=checkNotNull(getSystemService(MediaProjectionManager::class.java)
                .getMediaProjection(Activity.RESULT_OK,request.grant))
            projection=session
            session.registerCallback(object: MediaProjection.Callback() {
                override fun onStop() { if (projection===session && current===this@Android10Capture) CollectorService.stop("屏幕共享已撤销，请重新授权") }
            },Handler(Looper.getMainLooper()))
            current=this
            request.start()
        } catch (_:Exception) {
            Toast.makeText(this,"无法启动屏幕共享，未开始采集",Toast.LENGTH_LONG).show()
        } finally {
            if (!CollectorService.running.get()) close()
        }
        return START_NOT_STICKY
    }
    @Synchronized fun close() {
        if (current===this) current=null
        val session=projection
        projection=null
        runCatching { session?.stop() }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
    override fun onDestroy() {
        if (current===this) CollectorService.stop("屏幕共享已中断，请重新授权")
        super.onDestroy()
    }

    // No display/surface while polling or navigating. Only request one frame for an OCR widget.
    @Suppress("DEPRECATION")
    fun frame(owner: CollectorService, windowId: Int): Bitmap {
        fun requireMap() {
            if (current!==this || CollectorService.current!==owner)
                throw Halt("INTERRUPTED","屏幕共享已停止")
            owner.checkFrameWindow(windowId)
        }
        try {
            val session=checkNotNull(projection)
            val metrics=DisplayMetrics()
            getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(metrics)
            val w=metrics.widthPixels;val h=metrics.heightPixels
            check(h>w)
            ImageReader.newInstance(w,h,PixelFormat.RGBA_8888,2).use { reader ->
                requireMap()
                val display=checkNotNull(session.createVirtualDisplay("map-ocr",w,h,metrics.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,reader.surface,null,null))
                try {
                    val deadline=SystemClock.elapsedRealtime()+4000
                    while (SystemClock.elapsedRealtime()<deadline) {
                        requireMap()
                        reader.acquireLatestImage()?.use { image ->
                            requireMap()
                            val plane=image.planes.single()
                            check(plane.pixelStride==4)
                            return rgbaFrame(plane.buffer,w,h,plane.rowStride)
                        }
                        Thread.sleep(40)
                    }
                } finally { display.release() }
            }
        } catch (e:Halt) { throw e }
          catch (e:Retry) { throw e }
          catch (e:PopupChanged) { throw e }
          catch (_:Exception) { throw Halt("INTERRUPTED","无法临时读取腾讯地图画面，请重新授权屏幕共享") }
        throw Halt("INTERRUPTED","等待腾讯地图画面超时")
    }
}

// ImageReader may omit the last row's trailing padding; never assume stride * height bytes.
internal fun rgbaFrame(source: ByteBuffer, width: Int, height: Int, stride: Int): Bitmap {
    val row=width*4
    require(stride>=row && source.remaining()>=(height-1)*stride+row)
    val pixels=if (stride==row) source else {
        val result=ByteBuffer.allocate(row*height)
        val line=source.duplicate()
        repeat(height) { y ->
            val start=source.position()+y*stride
            line.limit(start+row).position(start)
            result.put(line)
        }
        result.rewind()
        result
    }
    return Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(pixels) }
}
