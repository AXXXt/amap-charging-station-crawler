package com.tigercode.tencentcollector

import ai.onnxruntime.*
import android.graphics.Bitmap
import android.graphics.Rect
import java.io.Closeable
import java.nio.FloatBuffer
import kotlin.math.ceil

/** Single-line recognizer. Only crop labels inside Tencent's native station widgets. */
class Reader(model: ByteArray) : Closeable {
    private val env = OrtEnvironment.getEnvironment()
    private val session = OrtSession.SessionOptions().use {
        it.setIntraOpNumThreads(2); it.setInterOpNumThreads(1)
        env.createSession(model, it)
    }
    private val alphabet = listOf("") + session.metadata.customMetadata.getValue("character").split('\n') + " "
    private val key = session.inputNames.single()
    data class Read(val value: String, val confidence: Float)
    override fun close() = session.close()
    fun line(image: Bitmap, rect: Rect, pad: Int = 0): Read {
        val b = Rect(rect).apply { inset(-pad,-pad) }
        if (!b.intersect(0,0,image.width,image.height) || b.height()<8 || b.width()<8) return Read("",0f)
        val crop = Bitmap.createBitmap(image,b.left,b.top,b.width(),b.height())
        val w = ceil(48.0 * b.width() / b.height()).toInt().coerceIn(8,960)
        val width = maxOf(w,320); val plane = width*48
        val scaled = Bitmap.createScaledBitmap(crop,w,48,true)
        val px = IntArray(w*48); scaled.getPixels(px,0,w,0,0,w,48)
        if (scaled!==image && scaled!==crop) scaled.recycle()
        if (crop!==image) crop.recycle()
        val channels = FloatArray(plane*3)
        for (y in 0 until 48) for (x in 0 until w) {
            val v = px[y*w+x]; val pos = y*width+x
            for (c in 0..2) channels[pos + plane*c] = ((v ushr (8*c)) and 255)/127.5f - 1f
        }
        OnnxTensor.createTensor(env,FloatBuffer.wrap(channels),longArrayOf(1,3,48,width.toLong())).use { input ->
            session.run(mapOf(key to input)).use { out ->
                val tensor = out[0] as OnnxTensor
                check(tensor.info.shape.last().toInt() == alphabet.size)
                val scores = tensor.floatBuffer; val row = FloatArray(alphabet.size)
                var previous = 0; var sum = 0f; var count = 0
                val text = StringBuilder()
                while (scores.hasRemaining()) {
                    scores.get(row); var best=0
                    for (i in 1 until row.size) if (row[i]>row[best]) best=i
                    if (best!=0 && best!=previous && alphabet[best].isNotBlank()) {
                        text.append(alphabet[best]); sum+=row[best]; count++
                    }
                    previous=best
                }
                return Read(text.toString(),sum/maxOf(1,count))
            }
        }
    }
}
