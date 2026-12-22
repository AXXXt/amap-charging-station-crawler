package com.tigercode.tencentcollector

import android.content.Context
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
class TaskClient(context: Context, private val high: Boolean=false) {
    private val endpoint=if (high) "tencent/high-frequency" else "tencent"
    private val pendingKey=if (high) "highPending" else "pending"
    private val rootKey=pendingKey+"Root"
    companion object {
        fun validRoot(value: String) = runCatching {
            val u=URI(value)
            u.scheme=="https" && !u.host.isNullOrBlank() && u.userInfo==null && u.query==null &&
                u.fragment==null && (u.port==-1 || u.port in 1..65535) && u.rawPath.split('/').none { it=="." || it==".." } &&
                u.rawPath.matches(Regex("[/A-Za-z0-9._-]*"))
        }.getOrDefault(false)
    }
    private val prefs=context.prefs()
    private val root=prefs.getString("apiRoot",null).orEmpty()
    private val token=prefs.getString("apiToken",null).orEmpty()
    private val deviceId=prefs.getString("txDevice",null) ?: ("tx-"+UUID.randomUUID().toString().replace("-","")).also {
        check(prefs.edit().putString("txDevice",it).commit())
    }
    private var generation: Long?=null
    private var active: JSONObject?=null
    private var nextRenew=Long.MAX_VALUE
    init { require(validRoot(root) && token.length>=32) { "请先配置任务服务" } }

    private fun post(op: String, body: JSONObject): JSONObject {
        val conn=URI("$root/api/v1/$endpoint/$op").toURL().openConnection() as HttpsURLConnection
        try {
            conn.instanceFollowRedirects=false; conn.useCaches=false
            conn.connectTimeout=10000; conn.readTimeout=20000; conn.requestMethod="POST"; conn.doOutput=true
            conn.setRequestProperty("Authorization","Bearer $token")
            conn.setRequestProperty("Content-Type","application/json; charset=utf-8")
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            when (val status=conn.responseCode) {
                200 -> return conn.inputStream.bufferedReader().use { JSONObject(it.readText()) }
                401,403 -> throw Halt("AUTH","任务令牌验证失败，请检查设置")
                404,503 -> throw Halt("UNAVAILABLE","任务服务未启用或暂不可用，请联系部署人员")
                422 -> throw Halt("INVALID","结果未通过服务校验，请检查手机时间或版本。原始记录保留在本机")
                409 -> throw Halt("EXPIRED","已停止或任务租约已失效，未覆盖站点数据")
                else -> throw Halt("API","任务服务返回 $status，已停止")
            }
        } catch (e: Halt) { throw e }
          catch (_: Exception) { throw Halt("NETWORK","连接任务服务失败，请检查地址及网络") }
        finally { conn.disconnect() }
    }
    // Never automatically retry a manual (generation-less) start after a fleet stop.
    fun canRetryPoll(): Boolean = high && generation != null

    fun claim(): JSONObject? {
        val response=post("claim",JSONObject().put("deviceId",deviceId).put("generation",generation))
        generation=response.getLong("generation")
        active=response.optJSONObject("task")
        // Mark this lease in use before opening the map. A lost claim response is
        // replayable, but a phone restart must not inspect an acknowledged task twice.
        if (high && active!=null) post("renew",withLease())
        nextRenew=SystemClock.elapsedRealtime()+45000
        return active
    }
    private fun withLease(body: JSONObject=JSONObject()): JSONObject {
        val task=checkNotNull(active)
        return body.put("deviceId",deviceId).put("generation",generation)
            .put("taskId",task.getLong("id")).put("leaseToken",task.getString("leaseToken"))
    }
    fun renewIfDue() {
        if (active!=null && SystemClock.elapsedRealtime()>=nextRenew) {
            post("renew",withLease())
            nextRenew=SystemClock.elapsedRealtime()+45000
        }
    }
    fun submit(result: JSONObject): JSONObject {
        val receipt=withLease(recoveryPayload(result))
        check(prefs.edit().putString(pendingKey,receipt.toString()).putString(rootKey,root).commit())
        active=null // only acknowledgement or a permanent rejection clears the outbox
        return checkNotNull(retryPending())
    }
    fun retryPending(): JSONObject? {
        val pending=prefs.getString(pendingKey,null) ?: return null
        if (root!=prefs.getString(rootKey,null)) throw Halt("HOST","有待回传结果，请先恢复原服务地址")
        val ack=try { post("result", JSONObject(pending)) } catch (e: Halt) {
            if (e.status=="EXPIRED" || e.status=="INVALID") {
                clearPending()
                if (high && e.status=="EXPIRED" && generation==null) return null
                throw e
            }
            throw Halt(e.status,"${e.message}。结果已暂存，下次开始时先重传")
        }
        clearPending()
        return ack
    }
    private fun clearPending() { check(prefs.edit().remove(pendingKey).remove(rootKey).commit()) }
    fun releaseIfUnsubmitted() {
        if (active!=null) runCatching { post("release",withLease()) } // Server expiry also requeues a lost release.
    }
}
