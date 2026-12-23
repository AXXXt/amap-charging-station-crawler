package com.tigercode.tencentcollector

import android.content.SharedPreferences
import java.io.IOException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

const val TARIFF=1
const val PILES=2
const val BOTH=TARIFF or PILES

/** Build a narrow wire payload. Do not send screenshots, accessibility text, paths or OCR traces. */
fun recoveryPayload(result: JSONObject): JSONObject {
    val fields=result.getInt("requested_fields")
    val body=JSONObject().put("outcome",result.getString("status"))
        .put("capturedAt",System.currentTimeMillis()).put("matchedName",result.optString("tencent_name").take(512))
    if (fields and TARIFF != 0) body.put("prices", result.optJSONObject("prices"))
    if (fields and PILES != 0 && result.optBoolean("guns_valid")) {
        val guns=JSONArray()
        for (gun in result.getJSONArray("guns").objects()) {
            guns.put(JSONObject(gun,arrayOf("display_id","id","status","type","id_truncated")))
        }
        body.put("guns",guns).put("gunTotal",result.getInt("gun_total"))
    }
    return body
}

/** Single worker, single lease and a private one-entry outbox outside the export directory. */
internal class TaskClient(
    private val prefs: SharedPreferences,
    private val high: Boolean,
    private val checkPermit: () -> Unit,
    private val waitToRetry: (String, Long) -> Unit,
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    private val transport: ((String, String, Boolean) -> JSONObject)? = null
) {
    private val endpoint=if (high) "tencent/high-frequency" else "tencent"
    private val pendingKey=if (high) "highPending" else "pending"
    private val rootKey=pendingKey+"Root"
    companion object {
        fun rejection(op: String, status: Int, detail: String): Halt = when {
            status==401 || status==403 -> Halt("AUTH","任务令牌验证失败，请检查设置")
            status==404 || status==503 && detail=="TENCENT_DISABLED" || op=="session" && status==422 ->
                Halt("UNAVAILABLE","服务未启用或版本过旧，请先部署新版腾讯高频服务")
            status==409 && detail=="FLEET_STOPPED" -> Halt("FLEET_STOPPED","服务端已停止采集，请手动重新开始")
            status==409 && detail in setOf("TASK_LEASE_STALE","STALE_LEASE") -> Halt("EXPIRED","任务租约已失效，未覆盖站点数据")
            status==422 -> Halt("INVALID","结果未通过服务校验，请检查手机时间或版本。原始记录保留在本机")
            status in setOf(408,429,500,502,503,504) -> Halt("NETWORK","任务服务暂不可用 ($status)")
            else -> Halt("API","任务服务返回 $status，已停止")
        }

        fun validRoot(value: String) = runCatching {
            val u=URI(value)
            u.scheme=="https" && !u.host.isNullOrBlank() && u.userInfo==null && u.query==null &&
                u.fragment==null && (u.port==-1 || u.port in 1..65535) && u.rawPath.split('/').none { it=="." || it==".." } &&
                u.rawPath.matches(Regex("[/A-Za-z0-9._-]*"))
        }.getOrDefault(false)
    }
    private val root=prefs.getString("apiRoot",null).orEmpty()
    private val token=prefs.getString("apiToken",null).orEmpty()
    private val deviceId=prefs.getString("txDevice",null) ?: ("tx-"+UUID.randomUUID().toString().replace("-","")).also {
        check(prefs.edit().putString("txDevice",it).commit())
    }
    private var generation: Long?=null
    private var active: JSONObject?=null
    private var nextRenew=Long.MAX_VALUE
    init { require(validRoot(root) && token.length>=32) { "请先配置任务服务" } }

    // Cleanup and diagnostics are bounded, best-effort calls, never recursive retry loops.
    private fun once(op: String, json: String, brief: Boolean=false): JSONObject {
        transport?.let { return it(op,json,brief) }
        val conn=URI("$root/api/v1/$endpoint/$op").toURL().openConnection() as HttpsURLConnection
        try {
            conn.instanceFollowRedirects=false; conn.useCaches=false
            conn.connectTimeout=if (brief) 2000 else 10000
            conn.readTimeout=if (brief) 2000 else 20000
            conn.requestMethod="POST"; conn.doOutput=true
            conn.setRequestProperty("Authorization","Bearer $token")
            conn.setRequestProperty("Content-Type","application/json; charset=utf-8")
            conn.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
            val status=conn.responseCode
            if (status==200) return conn.inputStream.bufferedReader().use { JSONObject(it.readText()) }
            val detail=runCatching {
                conn.errorStream?.bufferedReader()?.use { JSONObject(it.readText()).optString("detail") }
            }.getOrNull().orEmpty()
            throw rejection(op,status,detail)
        } catch (_: SSLPeerUnverifiedException) { throw Halt("TLS","服务器身份验证失败，已停止") }
          catch (_: SSLHandshakeException) { throw Halt("TLS","服务器安全连接验证失败，已停止") }
          catch (_: IOException) { throw Halt("NETWORK","连接任务服务失败，请检查地址及网络") }
          catch (_: org.json.JSONException) { throw Halt("API","任务服务响应异常，请检查服务版本") }
        finally { conn.disconnect() }
    }
    private fun post(op: String, json: String): JSONObject {
        var delay=5L
        while (true) {
            checkPermit()
            try {
                return once(op,json)
            } catch (e: Halt) {
                if (!high || e.status!="NETWORK") throw e
                checkPermit()
                if (op=="result") report("RETRYING")
                waitToRetry(op,delay)
                delay=minOf(delay*2,60L)
            }
        }
    }
    fun openSession(tappedAt: Long) {
        if (!high) return
        check(generation==null)
        val reply=post("session",JSONObject().put("deviceId",deviceId).toString())
        checkPermit()
        val epoch=reply.getLong("generation")
        val age=reply.getLong("secondsSinceStop")
        // Include time spent offline, in Android 10 consent, and in flight. A stop that
        // could have happened after the tap always wins, even with a skewed phone clock.
        if (epoch<0 || epoch>0 && age <= (elapsed()-tappedAt)/1000)
            throw Halt("FLEET_STOPPED","启动期间收到全停或刚刚全停，请确认后手动重新开始")
        generation=epoch
    }
    fun claim(): JSONObject? {
        check(active==null && !prefs.contains(pendingKey))
        if (high) checkNotNull(generation)
        val body=JSONObject().put("deviceId",deviceId).put("generation",generation)
        val response=post("claim",body.toString())
        val epoch=response.getLong("generation")
        if (generation!=null && generation!=epoch) throw Halt("FLEET_STOPPED","服务端停止指令已更新，请重新开始")
        generation=epoch
        active=response.optJSONObject("task")
        // Retry a lost acknowledgement as renew, never as a second claim (HF_BUSY).
        if (high && active!=null) renew()
        nextRenew=elapsed()+45000
        return active
    }
    private fun withLease(body: JSONObject=JSONObject()): JSONObject {
        val task=checkNotNull(active)
        return body.put("deviceId",deviceId).put("generation",generation)
            .put("taskId",task.getLong("id")).put("leaseToken",task.getString("leaseToken"))
    }
    private fun renew() {
        try { post("renew",withLease().toString()) }
        catch (e: Halt) {
            if (e.status=="EXPIRED") active=null
            throw e
        }
        nextRenew=elapsed()+45000
    }
    fun renewIfDue(): Boolean {
        val before=elapsed()
        if (active==null || before<nextRenew) return false
        renew()
        return high && elapsed()-before>=2000 // discard coordinates from before a long stall
    }
    fun submit(result: JSONObject): JSONObject {
        check(!prefs.contains(pendingKey))
        val receipt=withLease(recoveryPayload(result))
        check(prefs.edit().putString(pendingKey,receipt.toString()).putString(rootKey,root).commit())
        active=null // only acknowledgement or a permanent rejection clears the outbox
        return checkNotNull(retryPending())
    }
    fun retryPending(): JSONObject? {
        val pending=prefs.getString(pendingKey,null) ?: return null
        if (root!=prefs.getString(rootKey,null)) throw Halt("HOST","有待回传结果，请先恢复原服务地址")
        if (high && JSONObject(pending).getLong("generation")!=checkNotNull(generation)) {
            // A new explicit start cannot submit a pre-stop result into a new generation.
            clearPending()
            return null
        }
        val ack=try { post("result",pending) } catch (e: Halt) {
            if (e.status in setOf("EXPIRED","INVALID","FLEET_STOPPED")) {
                clearPending()
                throw e
            }
            throw Halt(e.status,"${e.message}。结果已暂存，下次开始时先重传")
        }
        if (ack.opt("status") !is String || ack.getString("status").isBlank() ||
            ack.opt("remaining") !is Int || ack.getInt("remaining") !in 0..BOTH)
            throw Halt("API","回执不完整，已保存待回传结果")
        clearPending()
        return ack
    }
    private fun clearPending() { check(prefs.edit().remove(pendingKey).remove(rootKey).commit()) }
    fun report(phase: String) {
        if (!high || generation==null) return
        val body=JSONObject().put("deviceId",deviceId).put("generation",generation).put("phase",phase)
        try { once("status",body.toString(),true) }
        catch (e: Halt) {
            if (phase=="RETRYING" && e.status!="NETWORK") throw e
        }
    }
    fun releaseIfUnsubmitted() {
        if (active!=null) runCatching { once("release",withLease().toString(),true) }
    }
}
