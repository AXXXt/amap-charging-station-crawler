package com.tigercode.tencentcollector

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.OffsetDateTime
import kotlin.random.Random

/** All actions are serial. The step trace contains text only. */
class Collector(private val phone: Phone, private val reader: Reader, private val dir: File) {
    private lateinit var page: Screen
    private var image: Bitmap?=null
    private val widgets get()=Widgets(page,::ocrFrame,reader)
    // Only Kuikly widgets without readable labels need a frame. Never write or export it.
    private fun ocrFrame(): Bitmap {
        phone.checkRunning()
        image?.let { return it }
        guard()
        val frame=phone.capture(page.windowId)
        image=frame
        guard()
        if (frame.width!=page.width || frame.height<page.height) throw Halt("INTERRUPTED","窗口尺寸发生变化")
        return frame
    }
    private var sequence=0
    private var attempt=0
    private lateinit var station: Station
    private lateinit var result: JSONObject
    private var readAllPrices=false
    private val hasPrices get()=(result.optJSONObject("prices")?.length() ?: 0)>0
    private val trace=JSONArray()
    private val errors=JSONArray()
    private val now get()=OffsetDateTime.now().toString()
    private fun persist() {
        val tmp=File(dir,"result.tmp")
        tmp.writeText(result.toString(2))
        check(tmp.renameTo(File(dir,"result.json")))
    }
    private fun waitMs(ms: Long) {
        val end=SystemClock.elapsedRealtime()+ms
        while (true) {
            phone.checkRunning()
            val left=end-SystemClock.elapsedRealtime()
            if (left<=0) return
            Thread.sleep(minOf(200L,left))
        }
    }
    private fun step(label: String, delay: Long=1050, timeout: Long=0, ready: (Screen)->Boolean={true}): Boolean {
        image?.recycle(); image=null
        waitMs(delay)
        val deadline=SystemClock.elapsedRealtime()+timeout
        while (true) {
            page=phone.readMap()
            if (page.risks || ready(page) || SystemClock.elapsedRealtime()>=deadline) break
            waitMs(420)
        }
        phone.requireWindow(page.windowId)
        val stepNumber=++sequence
        if (phone.debugNodes) {
            val dump=JSONArray()
            page.all.forEach { n -> dump.put(JSONObject().put("parent",page.all.indexOf(n.parent)).put("id",n.id)
                .put("cls",n.cls).put("flags",n.flags).put("t",n.text).put("d",n.desc)
                .put("b",JSONArray(listOf(n.rect.left,n.rect.top,n.rect.right,n.rect.bottom)))) }
            File(dir,"nodes-$stepNumber.json").writeText(dump.toString())
        }
        val log=JSONObject().put("at",now).put("attempt",attempt).put("step",stepNumber).put("label",label).put("title",page.title)
            .put("query",page.editor?.text).put("loaded",ready(page))
        trace.put(log); persist(); phone.log("$stepNumber · $label ${page.title}")
        page.safe()
        return ready(page)
    }
    // Re-check the current screen just before every tap: OCR may take time and the user may have switched apps.
    private fun guard() {
        val fresh=phone.readMap(guarding=true); fresh.safe()
        if (phone.highFrequency && page.windowId!=fresh.windowId) throw Retry("腾讯地图窗口已重建，重新核对页面")
        if (fresh.width!=page.width || fresh.height!=page.height) throw Halt("INTERRUPTED","窗口尺寸发生变化")
        if (fresh.title!=page.title || (fresh.home!=null)!=(page.home!=null) ||
            (fresh.editor!=null)!=(page.editor!=null) || fresh.modify?.desc!=page.modify?.desc ||
            fresh.tariff!=page.tariff || fresh.devices!=page.devices) {
            if (phone.highFrequency && (fresh.searchPage || isTarget(fresh))) throw Retry("页面已改变，重新定位")
            throw Halt("INTERRUPTED","页面已改变，停止点击")
        }
    }
    private fun tap(n: Node) {
        if (!n.visible || n.x !in 1 until page.width || n.y !in 1 until page.height ||
            listOf("小程序","扫码","拨打电话","导航，","路线，","支付").any { it in n.label }) throw Halt("INTERRUPTED","不可点击的目标")
        guard()
        val live=n.source
        if (live!=null) {
            val bounds=android.graphics.Rect()
            if (!live.refresh() || !live.isVisibleToUser || live.packageName?.toString()!=MAP) throw Retry("目标已失效")
            live.getBoundsInScreen(bounds)
            if (!bounds.contains(n.x,n.y) || live.contentDescription?.toString().orEmpty()!=n.desc) throw Retry("目标位置或文字已改变")
        }
        if (n===page.home) {
            phone.requireWindow(page.windowId)
            if (live?.performAction(AccessibilityNodeInfo.ACTION_CLICK)==true) return
        }
        phone.gesture(page.windowId,n.x,n.y)
    }
    private fun swipe(from: Double, to: Double, ms: Long=670) {
        guard(); phone.gesture(page.windowId,(page.width*.43).toInt(),(page.height*from).toInt(),(page.height*to).toInt(),ms)
    }
    private fun back(label: String) {
        guard();phone.back(page.windowId);step(label,1150,4500) { it.detail || it.modify!=null || it.editor!=null || it.home!=null }
    }
    private fun openInput() {
        repeat(5) {
            if (page.editor!=null) return
            val box=page.modify ?: page.home
            if (box!=null) {
                val label=if (box===page.modify) "点击结果页顶部搜索框" else "点击首页搜索框"
                tap(box);step(label,900,3500) { it.editor!=null }
            } else if (page.detail || page.tariff || (page.devices && widgets.gunHeader()!=null)) {
                back("返回搜索页")
            } else throw Halt("INTERRUPTED","请从腾讯地图首页或搜索页开始，未识别当前页面")
        }
        if (page.editor==null) throw Retry("INPUT_NOT_OPENED")
    }
    private fun edit(q: String, label: String, suggestions: Boolean): Boolean {
        val editor=page.editor ?: throw Retry("INPUT_NOT_OPENED")
        guard(); phone.requireWindow(page.windowId); editor.edit(q)
        // Text and the submit control are published by Tencent Map on separate
        // accessibility passes. Do not treat a temporarily missing button as a
        // failed input; that used to leave the app on the search page and replay
        // the whole search after two retries.
        val typed=step(label,1350,if (suggestions) 20000 else 4500) {
            it.editor?.text==q && if (suggestions) suggestionsLoaded(it) else true
        }
        if (page.editor?.text!=q) throw Retry("站名输入未确认")
        if (suggestions) return typed
        return step("等待搜索确认按钮",0,3500) { it.editor?.text==q && it.search!=null }
    }
    private fun suggestionsLoaded(s: Screen) = Names.cards(s,true).isNotEmpty() || s.nodes.any {
        it.label.contains("暂无搜索结果") || it.label.contains("未找到相关") || it.label=="查看全部结果" ||
            (it.desc.count { c -> c==',' }>=2 && "历史记录" !in it.desc && "小程序" !in it.desc && it.y>s.height*.12)
    }
    private fun isTarget(s: Screen) = s.detail && result.has("tencent_name") &&
        station.verifiedScore(s.title,s.address.ifBlank { result.optString("tencent_address") },result.getString("tencent_name"))>0
    private fun confirm(via:String, match: Names.Match?=null): Boolean {
        if (!page.detail) return false
        val addr=page.address.ifBlank { match?.addr.orEmpty() }
        val score=station.verifiedScore(page.title,addr,match?.name)
        if (score==0) return false
        result.put("tencent_name",page.title).put("name_changed",station.name!=page.title).put("tencent_address",addr)
            .put("matched_by",via).put("match_score",score).put("address_hits",station.hits(addr))
        return true
    }
    private fun enter(match: Names.Match, via:String): Boolean {
        repeat(2) { idx ->
            val chosen = if (idx==0) match else Names.best(page,station,page.editor!=null) ?: return false
            tap(chosen.node)
            step(if (idx==0) "${via}命中进入详情" else "补点匹配站点",1650,8000) { it.detail && it.title!="" && it.address.isNotBlank() }
            if (confirm(via,chosen)) return true
            if (page.detail) { back("详情复核不符返回"); return false }
            if (page.editor==null && page.modify==null) throw Retry("未进入站点详情")
        }
        throw Retry("详情入口补点失败")
    }
    private fun search(): Boolean {
        openInput()
        if (!edit(station.name,"输入完整站名",false)) throw Retry("SEARCH_BUTTON_MISSING")
        tap(page.search ?: throw Retry("SEARCH_BUTTON_MISSING"))
        val loaded=step("点击搜索查看列表",1750,8000) { s ->
            (s.modify!=null && (Names.cards(s,false).isNotEmpty() || s.recommendations || s.nodes.any { "未找到" in it.label || "暂无结果" in it.label })) ||
                (s.detail && s.title!="" && s.address.isNotBlank())
        }
        if (page.detail) {
            if (confirm("直达")) return true
            back("直达站点复核不符返回")
        } else if (page.modify!=null) {
            val related=page.recommendations
            for (i in 0..1) {
                if (!related) {
                    val candidate=Names.best(page,station,false)
                    if (candidate!=null) {
                        if (enter(candidate,"列表")) return true
                        break
                    }
                }
                if (i==1 || page.nodes.any { "没有更多" in it.label || "已经到底" in it.label }) break
                swipe(.81,.285)
                step("展开并复查结果列表",1150,3000) { it.modify!=null }
                if (page.modify==null) throw Retry("列表滚动后丢失")
            }
        } else if (!loaded && page.editor==null) throw Retry("SEARCH_NOT_LOADED")
        var opened=false
        for (i in 1..2) {
            if (page.editor!=null) { opened=true; break }
            val button=page.modify ?: page.home ?: break
            tap(button);opened=step("列表未命中转联想$i",1250,3500) { it.editor!=null }
            if (opened) break
        }
        if (!opened) throw Retry("SUGGESTION_INPUT_NOT_OPENED")
        for ((i,q) in station.queries.withIndex()) {
            val ready=if (page.editor?.text==q && suggestionsLoaded(page)) true else
                edit(q, when { i==0 -> "全名联想"; q==station.core -> "核心站名联想"; else -> "城市加核心名联想" },true)
            if (!ready) throw Retry("SUGGESTION_LIST_MISSING")
            val candidate=Names.best(page,station,true) ?: continue
            if (enter(candidate,"联想")) return true
            openInput()
        }
        return false
    }
    private fun devices() {
        if (!isTarget(page)) throw Retry("未确认目标详情，拒绝点击电站信息")
        var entry=widgets.deviceEntry()
        if (entry==null) {
            step("等待电站信息",1100,6200) { it.detail && it.nodes.any { n-> n.recycler && n.w>it.width*.75 && n.h in it.width/8..it.width/3 && n.rect.left>0 } }
            if (!isTarget(page)) throw Retry("原站点已切换")
            entry=widgets.deviceEntry()
        }
        if (entry==null) {
            swipe(.76,.42,780); step("补滚寻找电站信息")
            if (!isTarget(page)) throw Retry("详情标题未确认")
            entry=widgets.deviceEntry()
        }
        if (entry==null) { errors.put("未确认电站信息入口");return }
        result.put("station_card_ocr",JSONArray(entry.labels)).put("guns_valid",false)
        fun open(node: Node, label: String) {
            tap(node)
            step(label,1500,6500) { it.devices }
            if (phone.highFrequency && page.searchPage) throw Retry("电桩入口已退回搜索页")
            if (!page.devices && !isTarget(page)) throw Halt("INTERRUPTED","电桩入口进入未知页面")
        }
        // The right-hand link can be covered by a floating control. Prefer the leftmost status.
        entry.status?.let { open(it,"点击电桩状态卡片") }
        if (!page.devices) {
            // After a missed tap, never use a stale link from the previous screen.
            val fallback=if (entry.status==null) entry.link else widgets.deviceEntry()?.link
            fallback?.let { open(it,"电站信息查看充电桩详情") }
        }
        if (!page.devices) { errors.put("未打开充电桩详情");return }
        readGuns(entry.labels)
        back("桩明细返回站点")
        if (!isTarget(page)) throw Retry("桩明细返回后站名不符")
    }
    private fun gunHeader(): Widgets.GunHeader {
        val header=widgets.gunHeader()
        if (header?.all!=null) return header
        // A notification can temporarily cover the title or tabs. Wait without touching it.
        step("等待桩明细标题和全部标签无遮挡",4200)
        return widgets.gunHeader() ?: throw Retry("未核实充电桩详情标题")
    }
    private fun readGuns(card: List<String>) {
        val issuesBefore=errors.length()
        var header=gunHeader()
        val expected=header.all?.total ?: run { errors.put("未确认充电桩全部标签");return }
        for (n in 1..2) {
            val tab=header.all ?: break
            if (tab.selected || tab.total!=expected) break
            tap(tab.node)
            step("切换充电桩详情到全部$n",1250)
            header=gunHeader()
        }
        val guns=linkedMapOf<String,JSONObject>();var idle=0
        val rejected=JSONArray();result.put("gun_ocr_rejected",rejected)
        for (i in 1..80) {
            phone.checkRunning()
            val tab=header.all
            if (tab==null || !tab.selected) { errors.put("未确认选中全部，拒绝采集单一枪型");return }
            if (tab.total!=expected) { errors.put("切换或翻页时枪总数变化");return }
            if (i==1) result.put("gun_filters",JSONArray(header.types))
            val read=widgets.gunPage(header)
            val before=guns.size
            read.rejected.forEach { rejected.put(it) }
            for (gun in read.guns) {
                val id=gun.getString("display_id"); val old=guns[id]
                if (old!=null && old.getString("status")!=gun.getString("status")) errors.put("枪状态中途变化：$id")
                if (old==null || gun.length()>=old.length()) guns[id]=gun.put("page",i)
            }
            result.put("gun_total",expected).put("guns",JSONArray(guns.values)).put("gun_count",guns.size)
                .put("states",JSONObject(guns.values.groupingBy { it.getString("status") }.eachCount())).put("guns_at",now)
            persist()
            phone.log("充电枪第${i}页：已识别 ${guns.size}/$expected 把")
            idle=if (before==guns.size) idle+1 else 0
            if (guns.size>=expected || idle>=2 || i==80 || 'S' !in header.list.flags) break
            swipe(.835,.32,930);step("充电枪翻页${i+1}",1050)
            if (!page.devices) throw Retry("充电桩翻页后丢失")
            header=gunHeader()
        }
        result.put("truncated_id_count",guns.values.count { it.optBoolean("id_truncated") })
        if (guns.size!=expected || guns.isEmpty()) errors.put("枪数不完整 ${guns.size}/$expected")
        if (guns.values.any { it.optString("status")=="未知" }) errors.put("有设备状态未知")
        GunCard.counts(card)?.let { (idleCard,totalCard) ->
            val idleRead = guns.values.count { it.optString("status")=="空闲" }
            if (idleCard!=idleRead || totalCard!=expected) errors.put("卡片空闲/总枪数 $idleCard/$totalCard 与明细 $idleRead/$expected 不一致")
        }
        result.put("guns_valid", errors.length()==issuesBefore)
    }
    private fun prices() {
        for (i in 0..3) {
            if (!isTarget(page)) throw Retry("未确认目标详情，拒绝点击柱状图")
            for (j in 1..2) {
                val bar=widgets.priceBar() ?: break
                tap(bar)
                step("点击分时价格柱状图$j",1250,5500) { it.tariff }
                if (page.tariff) break
                if (phone.highFrequency && page.searchPage) throw Retry("分时电价已退回搜索页")
                if (!isTarget(page)) throw Halt("INTERRUPTED","点击柱状图后未进入价格参考页")
            }
            if (page.tariff) break
            if (i==3) { errors.put("未找到可点击的分时价格柱状图");return }
            val half=page.nodes.none { it.desc.endsWith("，标题") }
            swipe(if(half) .755 else .73, if(half) .315 else .51, if(half) 900 else 1000)
            step("上滑定位分时价格柱状图${i+1}",1300)
        }
        step("分时段价格参考明细",650,8000) { it.tariff && Tariff.rows(it).isNotEmpty() }
        if (!page.tariff) throw Retry("分时价格页面已切换")
        val types=Tariff.tabs(page).map { it.text }
        // If the second tab was interrupted, a verified first tab is not the whole tariff.
        val data=result.optJSONObject("prices") ?: JSONObject()
        result.put("prices",data).put("prices_at",now)
        if (types.isEmpty()) errors.put("未读取到电价类型")
        for (kind in types.ifEmpty { listOf("未分类") }) {
            if (types.size>1) {
                val tab=Tariff.tabs(page).firstOrNull { it.text==kind }
                if (tab==null) {errors.put("未找到$kind");continue}
                tap(tab); step("切换$kind",1300,7000) { it.tariff && Tariff.rows(it).isNotEmpty() }
            }
            val periods=linkedSetOf<Tariff.Period>()
            for (i in 1..10) {
                val before=periods.size
                periods.addAll(Tariff.rows(page))
                if (Tariff.valid(periods.sortedBy { it.start }) || before==periods.size || i==10 || page.nodes.none { it.cls=="WebView" && 'S' in it.flags }) break
                swipe(.8,.38,840);step("${kind}向下查看${i+1}")
                if (!page.tariff) throw Retry("分时翻页后丢失")
            }
            val rows=periods.sortedBy { it.start }
            val valid=Tariff.valid(rows)
            if (!valid) errors.put("$kind 时段不连续或电费与服务费之和不符")
            if (valid || !phone.highFrequency) data.put(kind,JSONArray(rows.map { it.json() }))
            persist()
            if (types.size>1 && Tariff.tabs(page).isEmpty()) {
                for (i in 1..10) {
                    swipe(.36,.80,780);step("返回电价类型$i")
                    if (Tariff.tabs(page).isNotEmpty()) break
                    if (!page.tariff) throw Retry("价格页已切换")
                }
            }
        }
        readAllPrices=true
        back("电价明细返回站点")
        if (!isTarget(page)) throw Retry("未回到目标站点")
    }
    // Never replay the interrupted gesture. Re-read a known page and verify the station
    // again; completed fields are kept only when resuming the original detail page.
    private fun resumeDetail(): Boolean {
        if (page.tariff || page.devices && widgets.gunHeader()!=null) back("恢复：返回核对原站")
        return page.recoveredDetail(isTarget(page))
    }
    fun collect(target: Station, missing: Int = BOTH): JSONObject {
        require(missing in 1..BOTH)
        station=target;dir.mkdirs()
        result=JSONObject().put("station",station.json).put("requested_fields",missing).put("started_at",now).put("status","RUNNING")
            .put("steps",trace).put("issues",errors).put("retries",JSONArray())
        var status="RETRY_EXHAUSTED"
        try {
            if (Names.genericTarget(station.name)) throw Halt("SKIP_GENERIC","站名过于通用")
            var n=1
            var popupResumes=0
            while (n<=2) {
                attempt=n
                try {
                    step(if(n==1 && popupResumes==0) "腾讯地图起始页" else "重新核对页面",500,if (phone.highFrequency) 5000 else 0) {
                        !phone.highFrequency || it.knownPage
                    }
                    val matched=result.has("tencent_name")
                    val resume=matched && resumeDetail()
                    if (!resume) {
                        if (matched && (result.optBoolean("guns_valid") || hasPrices)) {
                            errors.put("已退出详情，保留原站已采字段");status="PARTIAL";break
                        }
                        if (!search()) {status=if (matched) "PARTIAL" else "NO_MATCH"; break}
                    }
                    if (missing and PILES != 0 && !result.optBoolean("guns_valid")) devices()
                    if (missing and TARIFF != 0 && !readAllPrices) prices()
                    val pilesOk=missing and PILES == 0 || result.optBoolean("guns_valid")
                    val pricesOk=missing and TARIFF == 0 || hasPrices
                    status=if (errors.length()==0 && pilesOk && pricesOk) "OK" else "PARTIAL"
                    back("完成返回搜索")
                    break
                } catch(e: PopupChanged) {
                    // A close invalidates the planned tap, swipe or OCR frame, not a completed field.
                    if (++popupResumes>2) throw Halt("NEEDS_HUMAN","弹窗反复打断采集，请检查腾讯地图")
                    result.getJSONArray("retries").put(e.message)
                    phone.log("弹窗打断操作，重新核对原站点")
                } catch(e: Retry) {
                    result.getJSONArray("retries").put(e.message);phone.log("需重试：${e.message}")
                    if (result.has("tencent_name") && (!phone.highFrequency || n==2)) {
                        status="PARTIAL";errors.put(e.message);break
                    }
                    if (n==1) {
                        try { waitMs(Random.nextLong(1800,2800)) }
                        catch (_: Retry) { /* A slow renew also requires the fresh read already scheduled below. */ }
                    }
                    n++
                }
            }
        } catch(e: Halt) {status=e.status;errors.put(e.message)}
          catch(e: Exception) {status="ERROR";errors.put(e.toString());e.printStackTrace()}
        finally {
            reader.clearLabels()
            image?.recycle();image=null
            result.put("status",status).put("finished_at",now);persist()
        }
        return result
    }
}
