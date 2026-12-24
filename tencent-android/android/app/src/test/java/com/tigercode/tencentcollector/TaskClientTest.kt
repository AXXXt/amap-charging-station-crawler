package com.tigercode.tencentcollector

import android.content.SharedPreferences
import com.tigercode.tencentcollector.StopWindow.Phase
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy

/** Real TaskClient, fake monotonic time, preferences and HTTPS transport. Never contacts a fleet. */
class TaskClientTest {
    private val saved=mutableMapOf("apiRoot" to "https://test.invalid", "apiToken" to "x".repeat(32))
    private val prefs=Proxy.newProxyInstance(javaClass.classLoader,
        arrayOf(SharedPreferences::class.java,SharedPreferences.Editor::class.java)) { proxy, method, args ->
        when (method.name) {
            "getString" -> saved[args[0]] ?: args[1]
            "contains" -> saved.containsKey(args[0])
            "edit" -> proxy
            "putString" -> { saved[args[0] as String]=args[1] as String; proxy }
            "remove" -> { saved.remove(args[0]); proxy }
            "commit" -> true
            else -> error(method.name)
        }
    } as SharedPreferences
    private var now=0L
    private var stopped=false
    private val waits=mutableListOf<Long>()
    private val calls=mutableListOf<Pair<String,String>>()
    private var onWait: (String) -> Unit = {}
    private var respond: (String) -> JSONObject = { default(it) }
    private fun default(op:String): JSONObject = when(op) {
        "session" -> JSONObject().put("generation",3).put("secondsSinceStop",600)
        "claim" -> JSONObject().put("generation",3).put("task",JSONObject().put("id",1010).put("leaseToken","test"))
        "result" -> JSONObject().put("status","COMPLETE").put("remaining",0)
        else -> JSONObject().put("status","RUNNING")
    }
    private fun client(high:Boolean=true)=TaskClient(prefs,high,
        { if (stopped) throw Halt("STOPPED","test") },
        { op, seconds -> waits.add(seconds); now+=seconds*1000; onWait(op) }, { now }) { op, json, _ ->
            calls.add(op to json);respond(op)
        }
    private fun result()=JSONObject().put("requested_fields",BOTH).put("status","NO_MATCH")
    private fun network(): Nothing=throw Halt("NETWORK","offline")
    private fun halt(status:String, action:()->Unit) {
        assertEquals(status,assertThrows(Halt::class.java,action).status)
    }
    @Test fun offlineFromFirstTapUsesOneFenceAndCappedBackoff() {
        var failures=7
        respond={ if (it=="session" && failures-->0) network() else default(it) }
        val worker=client();worker.openSession(0);worker.claim()
        assertEquals(listOf(5L,10L,20L,40L,60L,60L,60L),waits)
        assertEquals(1,calls.filter { it.first=="session" }.distinct().size)
        calls.takeLast(2).forEach { assertEquals(3,JSONObject(it.second).getInt("generation")) }
    }
    @Test fun stopWhileFirstHandshakeWasLostCannotSilentlyRestart() {
        respond={ if (now==0L) network() else default(it).put("secondsSinceStop",4) }
        halt("FLEET_STOPPED") { client().openSession(0) }
        assertTrue(calls.all { it.first=="session" })
    }
    @Test fun veryRecentStopAndConsentDelayFailClosed() {
        now=600_000
        halt("FLEET_STOPPED") { client().openSession(0) }
        assertEquals(1,calls.size)
        client().openSession(now) // a new, explicit press only
    }
    @Test fun noPriorStopAllowsLongOfflineWait() {
        now=86_400_000
        respond={ JSONObject().put("generation",0).put("secondsSinceStop",-1) }
        client().openSession(0)
    }
    @Test fun controlScreenPollsForADayAfterFirstResultAndOpensMapOnlyForNewWork() {
        val worker=client();worker.openSession(0)
        var owner=MAP
        var opens=0
        var empty=0
        val gate=StopWindow("collector",true,Phase.STANDBY,{ now },{ now+=it;check(now<87_000_000) })
        val queue=HighFrequencyQueue(worker::claim,standby={ delay ->
            gate.await(delay,{ worker.renewIfDue() },{ owner })
            owner==MAP
        },openMap={ opens++;owner=MAP },onEmpty={ empty++ })
        queue.next();worker.submit(result())
        assertEquals(0,opens)
        owner="collector"
        respond={ op ->
            if (op=="claim" && empty<7200) {
                assertEquals(0,opens)
                assertEquals(3000L+12_000L*empty,now)
                JSONObject().put("generation",3).put("task",JSONObject.NULL)
            } else default(op)
        }
        queue.next(3000);worker.submit(result())
        assertEquals(86_403_000L,now)
        assertEquals(7200,empty)
        assertEquals(1,opens)
        queue.next(3000) // map is still visible, no need to bring it forward again
        assertEquals(1,opens)
        assertEquals(1,calls.count { it.first=="session" })
        assertEquals(7203,calls.count { it.first=="claim" })
        assertTrue(calls.drop(1).all { JSONObject(it.second).getInt("generation")==3 })
    }
    @Test fun foregroundIsRecheckedAfterClaimAndStopStillWins() {
        val worker=client();worker.openSession(0)
        var map=true
        var opens=0
        val queue=HighFrequencyQueue(worker::claim,{ map },{ opens++ },{ error("unexpected empty queue") })
        respond={ if (it=="claim") map=!map;default(it) }
        queue.next();worker.submit(result())
        assertEquals(1,opens) // returned to the control screen during the claim
        queue.next();worker.submit(result())
        assertEquals(1,opens) // went to the map during the claim
        respond={ throw TaskClient.rejection(it,409,"FLEET_STOPPED") }
        halt("FLEET_STOPPED") { queue.next() }
        assertEquals(1,opens)
        assertEquals(1,calls.count { it.first=="session" })
    }
    @Test fun expiredLeaseDuringLongControlScreenPauseDoesNotEndTheSession() {
        val worker=client();worker.openSession(0)
        var opens=0
        var renewals=0
        var claims=0
        respond={ op ->
            if (op=="renew" && ++renewals==3) throw TaskClient.rejection(op,409,"STALE_LEASE")
            default(op).also { if (op=="claim") it.getJSONObject("task").put("id",++claims) }
        }
        val queue=HighFrequencyQueue(worker::claim,{ false },openMap={
            if (++opens==1) {
                val gate=StopWindow("collector",true,Phase.OPENING,{ now },{ now+=it;check(now<=90_000) })
                gate.await(check={ worker.renewIfDue() },readOwner={ "collector" })
            }
        },onEmpty={ error("unexpected empty queue") })
        assertEquals(2,queue.next().getInt("id"))
        assertEquals(90_000L,now)
        assertEquals(2,opens)
        assertEquals(listOf("session","claim","renew","renew","renew","claim","renew"),calls.map { it.first })
        worker.submit(result())
        assertEquals(2,JSONObject(calls.last().second).getInt("taskId"))
    }
    @Test fun lostClaimAndAcknowledgementRetryOnlyTheInterruptedOperation() {
        val worker=client();worker.openSession(0)
        respond={ op -> if (calls.count { it.first==op }==1) network() else default(op) }
        assertEquals(1010,worker.claim()!!.getInt("id"))
        assertEquals(listOf("session","claim","claim","renew","renew"),calls.map { it.first })
        assertEquals(calls[1],calls[2]);assertEquals(calls[3],calls[4])
    }
    @Test fun delayedRenewalInvalidatesPreDisconnectGestures() {
        val worker=client();worker.openSession(0);worker.claim()
        now=44_999;assertFalse(worker.renewIfDue())
        now++
        respond={ if (now==45_000L) network() else default(it) }
        assertTrue(worker.renewIfDue());assertFalse(worker.renewIfDue())
        assertEquals(calls[2],calls[3]);assertEquals(calls[3],calls[4])
    }
    @Test fun expiredLeaseIsNotAFullStopOrANewSession() {
        val worker=client();worker.openSession(0);worker.claim();now=50_000
        respond={ throw TaskClient.rejection(it,409,"TASK_LEASE_STALE") }
        halt("EXPIRED") { worker.renewIfDue() }
        worker.releaseIfUnsubmitted()
        respond={ default(it) };worker.claim()
        assertEquals(listOf("session","claim","renew","renew","claim","renew"),calls.map { it.first })
    }
    @Test fun lostResultAckRetriesExactDurablePayloadBeforeAnotherClaim() {
        val worker=client();worker.openSession(0);worker.claim()
        respond={ op ->
            if (op=="result") {
                assertEquals(calls.last().second,saved["highPending"])
                if (now==0L) network()
            }
            default(op)
        }
        worker.submit(result());worker.claim()
        assertEquals(listOf("session","claim","renew","result","status","result","claim","renew"),calls.map { it.first })
        assertEquals("RETRYING",JSONObject(calls[4].second).getString("phase"))
        assertEquals(calls[3],calls[5]);assertFalse(saved.containsKey("highPending"))
    }
    @Test fun manualStopInBackoffRetainsOutboxUntilExplicitStart() {
        val worker=client();worker.openSession(0);worker.claim()
        respond={ if (it=="result") network() else default(it) };onWait={ stopped=true }
        halt("STOPPED") { worker.submit(result()) }
        worker.releaseIfUnsubmitted()
        assertEquals(1,calls.count { it.first=="result" })
        val original=saved.getValue("highPending")
        stopped=false;respond={ default(it) }
        val restart=client();restart.openSession(now)
        assertThrows(IllegalStateException::class.java) { restart.claim() }
        restart.retryPending();assertEquals("result" to original,calls.last())
        assertFalse(saved.containsKey("highPending"))
    }
    @Test fun staleOutboxNeverChangesGenerationOrDestination() {
        val worker=client();worker.openSession(0);worker.claim()
        respond={ throw Halt("AUTH","test") };halt("AUTH") { worker.submit(result()) }
        saved["apiRoot"]="https://other.invalid";respond={ default(it).put("generation",4) }
        val moved=client();moved.openSession(0);halt("HOST") { moved.retryPending() }
        saved["apiRoot"]="https://test.invalid"
        val restart=client();restart.openSession(0);assertNull(restart.retryPending())
        assertFalse(saved.containsKey("highPending"));assertEquals(1,calls.count { it.first=="result" })
    }
    @Test fun fleetStopIsTerminalDuringPollingRenewalAndUpload() {
        for (op in listOf("claim","renew","result")) {
            val worker=client();worker.openSession(now)
            respond={ if (it==op) throw TaskClient.rejection(it,409,"FLEET_STOPPED") else default(it) }
            halt("FLEET_STOPPED") { worker.claim();worker.submit(result()) }
            assertEquals(op,calls.last().first);assertTrue(waits.isEmpty())
            respond={ default(it) }
        }
    }
    @Test fun stopDuringClaimReleasesLeaseWithoutAcknowledgingOrReopening() {
        val worker=client();worker.openSession(0)
        respond={ if (it=="claim") stopped=true;default(it) }
        halt("STOPPED") { worker.claim() }
        worker.releaseIfUnsubmitted()
        assertEquals(listOf("session","claim","release"),calls.map { it.first })
    }
    @Test fun fullStopWhileReportingRetryDoesNotRetryUpload() {
        val worker=client();worker.openSession(0);worker.claim()
        respond={ if (it=="status") throw TaskClient.rejection(it,409,"FLEET_STOPPED") else network() }
        halt("FLEET_STOPPED") { worker.submit(result()) }
        assertEquals(listOf("session","claim","renew","result","status"),calls.map { it.first })
        assertTrue(waits.isEmpty());assertFalse(saved.containsKey("highPending"))
    }
    @Test fun malformedReceiptCannotAcknowledgePersistedResult() {
        val worker=client();worker.openSession(0);worker.claim()
        respond={ JSONObject().put("status","COMPLETE").put("remaining","broken") }
        halt("API") { worker.submit(result()) }
        val original=saved.getValue("highPending")
        respond={ default(it) };worker.retryPending()
        assertEquals("result" to original,calls.last());assertFalse(saved.containsKey("highPending"))
    }
    @Test fun invalidReceiptNeverDropsOrOverwritesOutbox() {
        val worker=client();worker.openSession(0);worker.claim();respond={ JSONObject() }
        halt("API") { worker.submit(result()) }
        assertTrue(saved.containsKey("highPending"));assertThrows(IllegalStateException::class.java) { worker.claim() }
    }
    @Test fun ordinaryQueueDoesNotAutoPollOrChangeOutbox() {
        val worker=client(false);worker.openSession(0);respond={ network() }
        halt("NETWORK") { worker.claim() }
        assertEquals(listOf("claim"),calls.map { it.first });assertTrue(waits.isEmpty())
    }
    @Test fun serviceConfigurationAndUnknownConflictAreNotTransient() {
        for (code in listOf(408,429,500,502,503,504)) assertEquals("NETWORK",TaskClient.rejection("claim",code,"").status)
        assertEquals("UNAVAILABLE",TaskClient.rejection("session",422,"").status)
        assertEquals("UNAVAILABLE",TaskClient.rejection("session",503,"TENCENT_DISABLED").status)
        assertEquals("API",TaskClient.rejection("result",409,"OTHER").status)
        assertEquals("AUTH",TaskClient.rejection("renew",403,"").status)
        assertEquals("INVALID",TaskClient.rejection("result",422,"").status)
    }
}
