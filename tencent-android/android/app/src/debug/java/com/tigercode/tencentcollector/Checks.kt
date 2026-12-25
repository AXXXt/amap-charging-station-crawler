package com.tigercode.tencentcollector

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import java.nio.ByteBuffer
import org.json.JSONObject
import com.tigercode.tencentcollector.StopWindow.Phase

/** Replays the two distinct text formats observed on Tencent without connecting to a window. */
object Checks {
    @JvmStatic fun main(args: Array<String>) {
        fun fixture(name: String, city: String, district: String) = JSONObject()
            .put("station_name",name).put("city",city).put("district",district).put("station_address","示例西路")
        val rows=listOf(
            fixture("云快充超级充电站(示例甲园重卡充电站)","商丘市","睢阳区"),
            fixture("雲杉测试超充站甲区","郑州市","登封市"),
            fixture("云快充(示例丙园重卡充电站)","郑州市","新郑市"),
            fixture("特来电(示例丁园充电站)","郑州市","金水区"),
            fixture("云快充(示例甲园重卡充电站2号站)","商丘市","睢阳区"))
        Names.loadCatalog(rows)
        var n=0
        fun expect(label: String, ok: Boolean) { check(ok) { label }; n++ }
        expect("idle before start", !CollectorService.running.get() && Android10Capture.current==null)
        // RGBA_8888 rows: red, green. Include a nonzero offset and no trailing padding on the last row.
        for (stride in listOf(4,8)) {
            val pixels=ByteBuffer.allocateDirect(1+stride+4).apply {
                put(0);putInt(0xff0000ff.toInt());position(1+stride);putInt(0x00ff00ff);position(1)
            }
            val bitmap=rgbaFrame(pixels,1,2,stride)
            expect("RGBA stride $stride", bitmap.getPixel(0,0)==Color.RED && bitmap.getPixel(0,1)==Color.GREEN)
            bitmap.recycle()
        }
        expect("reject truncated frame", runCatching { rgbaFrame(ByteBuffer.allocate(11),1,2,8) }.isFailure)
        fun station(index: Int) = Station(rows[index-1])
        fun node(desc:String="", text:String="", parent:Node?=null): Node {
            val bounds=if (parent==null) Rect(0,0,1080,2400) else Rect(115,439,776,542)
            return Node(bounds,"","View",text,desc,"VC",parent).also { parent?.children?.add(it) }
        }
        fun screen(vararg cards:String): Screen {
            val root=node()
            return Screen(listOf(root)+cards.map { node(it,parent=root) })
        }
        val gx=station(1);val yp=station(2);val hs=station(3);val xs=station(4)
        val gxTitle="云快充(示例甲园重卡充电站)"
        val good="$gxTitle,浏览过,充电站,商丘市-睢阳区-示例西路"
        // Map 11.9 exposes the home hint and an underlying editor simultaneously.
        run {
            val root=node()
            fun control(desc:String, left:Int, right:Int, flags:String="VC", cls:String="Button", id:String="", top:Int=137) =
                Node(Rect(left,top,right,top+110),id,cls,"",desc,flags,root)
            val home=control("搜索框",176,912,cls="FrameLayout",id="input_container",top=1477)
            val covered=control("搜索输入框",176,904,"VCE","EditText",top=1514)
            val back=control("搜索返回",49,137)
            val cancel=control("搜索取消",871,1036)
            val field=control("搜索输入框",143,772,"VC","EditText")
            val editor=control("搜索输入框",143,772,"VCE","EditText")
            val submit=control("搜索确认",871,1036)
            val widgets=listOf(control("",0,1080,id="kuikly_container"),control("",0,1080,cls="RecyclerView"),
                control("",0,1080,cls="RecyclerView"))
            val start=Screen(listOf(root,covered,home)+widgets)
            expect("open collapsed home first", start.searchPage && start.home===home && start.editor==null && !start.devices)
            val typing=Screen(listOf(root,back,editor,submit))
            expect("submit only real input", typing.editor===editor && typing.modify==null && typing.search===submit)
            val first=node(good.replace(',', '，'),parent=root)
            val listing=Screen(listOf(root,back,field,cancel,first)+widgets)
            expect("continue from result bar", listing.searchPage && listing.modify===field && listing.search==null &&
                listing.editor==null && !listing.devices && !listing.detail)
            expect("verify first result", Names.best(listing,gx,false)?.node===first && Names.best(listing,xs,false)==null)
            expect("keep legacy result bar", screen("搜索：示例甲园，点击可修改").modify!=null)
            expect("not a bar without cancel", Screen(listOf(root,back,field)).modify==null)
            val title=node("$gxTitle，标题",parent=root)
            val detail=Screen(listOf(root,title,control("搜索输入框",176,759,"V","EditText")))
            expect("inert detail field", detail.detail && !detail.searchPage && detail.modify==null)
        }
        var now=0L
        fun window(phase:Phase=Phase.MAP)=StopWindow("collector",true,phase,{ now },{ now+=it;check(now<300_000) })
        val owners=listOf(null,"com.miui.home","collector","com.miui.securitycenter",MAP).iterator()
        window().await(check={},readOwner={ owners.next() })
        expect("recents and repeated map launch resume", !owners.hasNext() && now==700L)
        now=0
        val interrupted=runCatching {
            window(Phase.COLLECT).await(check={},readOwner={ if (now==0L) null else MAP })
        }.exceptionOrNull()
        expect("discard pre-switch action", interrupted is Retry)
        now=0
        window(Phase.STANDBY).await(60_000,{}, { MAP })
        expect("map can stay in front throughout backoff", now==60_000L)
        now=0
        window().await(check={},readOwner={ if (now<120_000) "collector" else MAP })
        expect("controls remain safe past 30 seconds", now==120_000L)
        now=0
        expect("long pause requires a fresh page", runCatching {
            window(Phase.COLLECT).await(check={},readOwner={ if (now<120_000) "collector" else MAP })
        }.exceptionOrNull() is Retry && now==120_000L)
        now=0
        // Three finished stations, then four empty polls on the control screen and new work.
        // Optional real-time replay still uses synthetic owners and tasks, never a real server.
        val realTime="--standby-smoke" in args
        val standby=if (realTime) StopWindow("collector",true,Phase.STANDBY) else window(Phase.STANDBY)
        val started=android.os.SystemClock.elapsedRealtime()
        var mapVisible=true
        var claims=0
        var launches=0
        var emptyPolls=0
        val queue=HighFrequencyQueue(claim={
            check(++claims<=9)
            if (claims in 4..7) null else JSONObject().put("id",claims)
        },standby={ delay ->
            standby.await(delay,{}, { if (mapVisible) MAP else "collector" })
            mapVisible
        },openMap={ launches++;mapVisible=true },onEmpty={
            check(launches==0);emptyPolls++
        })
        repeat(3) { queue.next() }
        expect("no relaunch before idle", launches==0)
        mapVisible=false
        expect("fourth task opens the map once", queue.next(3000).getInt("id")==8 && launches==1 && emptyPolls==4)
        val waited=if (realTime) android.os.SystemClock.elapsedRealtime()-started else now
        expect("wait on control screen after results", waited>=51_000L)
        expect("next task uses visible map", queue.next().getInt("id")==9 && launches==1)
        if (realTime) println("Standby replay: ${waited}ms, $emptyPolls empty polls, $launches map launch (simulated)")
        now=0
        expect("other app bounded", runCatching {
            window().await(check={},readOwner={ "other.app" })
        }.exceptionOrNull() is Halt && now in 8_000L..8_150L)
        expect("empty tree not a usable map page", !screen().knownPage)
        // Construct local accessibility nodes, never bind to an actual window or send an action.
        @Suppress("DEPRECATION")
        fun fakeRoot(desc:String, size:Boolean=true)=AccessibilityNodeInfo.obtain().apply {
            packageName=MAP; isVisibleToUser=true; contentDescription=desc
            setBoundsInScreen(if (size) Rect(0,0,1080,2400) else Rect())
        }
        val blank=fakeRoot("",false)
        val loaded=fakeRoot("搜索：示例站，点击可修改")
        val phone=object:Phone {
            override val highFrequency=true
            val roots=ArrayDeque<AccessibilityNodeInfo>()
            override fun root()=roots.removeFirst()
            override fun capture(windowId:Int):Bitmap=error("unexpected capture")
            override fun gesture(windowId:Int,x:Int,y:Int,endY:Int,ms:Long)=error("unexpected gesture")
            override fun back(windowId:Int)=error("unexpected navigation")
        }
        phone.roots.addAll(listOf(blank,loaded))
        expect("map loading settles without an action", phone.readMap().searchPage)
        phone.roots.addAll(listOf(blank,loaded))
        expect("reload invalidates gesture", runCatching { phone.readMap(guarding=true) }.exceptionOrNull() is Retry)
        phone.roots.add(loaded)
        expect("new window id invalidates gesture", runCatching { phone.requireWindow(loaded.windowId+1) }.exceptionOrNull() is Retry)
        phone.roots.add(fakeRoot("请完成验证",false))
        expect("verification still stops on blank window", (runCatching { phone.readMap() }.exceptionOrNull() as? Halt)?.status=="NEEDS_HUMAN")
        checkMapPopups(::expect)
        expect("catalog", rows.size==5)
        expect("operator alias", Names.score(gx.name,gxTitle)==990)
        expect("station suffix", Names.score(station(5).name,gxTitle)==0)
        expect("substring only", Names.score(gx.name,"甲园重卡充电站")==0)
        expect("generic operator", Names.score(gx.name,"云快充充电站")==0)
        expect("wrong brand", Names.score(gx.name,gxTitle.replace("云快充","特来电"))==0)
        expect("wrong branch", Names.score(gx.name,gxTitle.replace("站)","站西区)"))==0)
        val affordable=Station(fixture("云快充超级充电站(示例重卡平价桩)","商丘市","睢阳区"))
        val alias="云快充(示例重卡充电站)"
        val renamed="$alias,充电站,商丘市-睢阳区-示例饭庄旁"
        expect("affordable alias", Names.score(affordable.name,alias)==Names.AFFORDABLE_ALIAS)
        expect("reverse alias", Names.score(alias,affordable.name)==Names.AFFORDABLE_ALIAS)
        expect("renamed suggestion", Names.best(screen(renamed),affordable,true)?.name==alias)
        expect("renamed result", Names.best(screen(renamed.replace(',', '，')),affordable,false)?.name==alias)
        expect("renamed wrong county", Names.best(screen(renamed.replace("睢阳区","金水区")),affordable,true)==null)
        expect("renamed city alone", Names.best(screen(renamed.replace("-睢阳区","")),affordable,true)==null)
        expect("renamed tied", Names.best(screen(renamed,renamed.replace("饭庄","宾馆")),affordable,true)==null)
        expect("exact beats alias",Names.best(screen(renamed,renamed.replace(alias,affordable.name)),affordable,true)?.name==affordable.name)
        for (bad in listOf("特来电(示例重卡充电站)","云快充(示例重卡东充电站)","云快充(示例重卡充电站)2号站",
            "云快充(示例重卡二期充电站)","云快充(示例重卡600kW充电站)","云快充(示例重卡充电站2号站)","云快充(示例重卡…充电站)")) {
            expect("unrelated alias: $bad", Names.score(affordable.name,bad)==0)
        }
        expect("generic alias", Names.score("云快充(重卡平价桩)","云快充(重卡充电站)")==0)
        expect("generic", Names.genericTarget("充电站"))
        expect("cross city", !gx.locationOK("郑州市睢阳区示例西路"))
        expect("cross province", !gx.locationOK("山东省商丘市睢阳区示例西路"))
        expect("wrong district", !gx.locationOK("河南省商丘市金水区示例西路"))
        expect("valid province", gx.locationOK("河南省商丘市睢阳区示例西路"))
        expect("recommendations", Names.best(screen("以下是可能相关结果",good),gx,true)==null)
        expect("suggest", Names.best(screen(good),gx,true)?.name==gxTitle)
        expect("reject tie", Names.best(screen("$gxTitle,充电站,商丘市-睢阳区-甲","$gxTitle,充电站,商丘市-睢阳区-乙"),gx,true)==null)
        expect("simplified", Names.best(screen("云杉测试超充站甲区，充电站，距你95公里，登封市示例西路，24小时营业"),yp,false)!=null)
        expect("list", Names.best(screen("特来电(示例丁园充电站)，充电站，距你5公里，金水区示例西路，24小时营业"),xs,false)!=null)
        expect("city search", hs.queries.last()=="郑州市示例丙园重卡充电站" && Names.best(screen("云快充(示例丙园重卡充电站),浏览过,充电站,新郑市-示例西路"),hs,true)!=null)
        expect("risk stop", (runCatching { screen("安全验证").safe() }.exceptionOrNull() as? Halt)?.status=="NEEDS_HUMAN")
        val recovered=screen("$gxTitle，标题","距你5公里，商丘市-睢阳区-示例西路")
        expect("resume verified station",recovered.recoveredDetail(gx.verifiedScore(recovered.title,recovered.address)>0))
        expect("known search requires a fresh lookup",!screen("搜索：示例甲园，点击可修改").recoveredDetail(false))
        expect("never resume another site",(runCatching { recovered.recoveredDetail(false) }.exceptionOrNull() as? Halt)?.status=="INTERRUPTED")
        expect("unknown page cannot resume",(runCatching { screen("支付订单").recoveredDetail(false) }.exceptionOrNull() as? Halt)?.status=="INTERRUPTED")
        expect("risk overrides verified title",(runCatching { screen("$gxTitle，标题","安全验证").recoveredDetail(true) }.exceptionOrNull() as? Halt)?.status=="NEEDS_HUMAN")
        expect("separate kW", GunCard.counts(listOf("超", "空闲2", "/2", "320kW/1000V"))==(2 to 2))
        expect("mixed gun card", GunCard.counts(listOf("空闲8", "/12", "400kW/1000V", "空闲1/4"))==(9 to 16))
        expect("unmasked device id",gunDisplayId("设备编号：TEST0001")=="TEST0001")
        for (dots in listOf("..","...","…")) {
            expect("same masked device $dots",gunDisplayId("设备编号TEST${dots}0001")=="TEST...0001")
        }
        for (bad in listOf("TEST..0001","设备编号TEST.0001","设备编号TEST....0001","设备编号TEST..01","设备编号TEST..0001..0002")) {
            expect("reject ambiguous device $bad",gunDisplayId(bad)==null)
        }
        run {
            fun box(parent:Node?, left:Int, top:Int, right:Int, bottom:Int) =
                Node(Rect(left,top,right,bottom),"","FrameLayout","","","V",parent).also { parent?.children?.add(it) }
            val left=box(null,10,450,260,580); val right=box(null,290,450,530,580)
            val idle=box(left,55,478,100,510); val total=box(left,100,478,126,510)
            val other=box(right,330,478,402,510)
            expect("prefer left status",GunCard.status(listOf(other to "空闲2/2",idle to "空闲8",total to "/8"))===idle)
            expect("zero free still opens",GunCard.status(listOf(other to "空闲0/2"))===other)
            expect("no cross-card borrowing",GunCard.status(listOf(idle to "空闲8",other to "/8"))==null)
            expect("reject impossible counts",GunCard.status(listOf(other to "空闲3/2"))==null)
            expect("no status in power",GunCard.status(listOf(other to "320kW/1000V"))==null)
            val strip=box(null,0,20,350,90)
            val all=box(box(strip,10,30,110,80),25,42,95,68)
            val fast=box(box(strip,130,30,230,80),145,42,215,68)
            val slow=box(box(strip,250,30,340,80),265,42,325,68)
            val image=Bitmap.createBitmap(350,100,Bitmap.Config.ARGB_8888)
            val canvas=android.graphics.Canvas(image); val paint=android.graphics.Paint()
            fun filters(active:List<Node>, text:String="全部10", second:String="超充8"): AllGunsTab? {
                image.eraseColor(Color.WHITE)
                for (n in listOf(all,fast,slow)) {
                    paint.color=if (n in active) Color.rgb(75,82,107) else Color.rgb(241,241,243)
                    canvas.drawRect(n.parent!!.rect,paint)
                }
                return AllGunsTab.find(strip,listOf(all to text,fast to second,slow to "快充2"),image)
            }
            expect("card starts filtered",filters(listOf(fast))==AllGunsTab(all,10,false))
            expect("all confirmed",filters(listOf(all))==AllGunsTab(all,10,true))
            expect("ambiguous selection",filters(listOf(all,fast))?.selected==false)
            expect("no selection",filters(emptyList())?.selected==false)
            expect("only type tabs",filters(listOf(fast),"慢充1")==null)
            expect("total OCR malformed",filters(listOf(fast),"全部1O")==null)
            expect("duplicate all",filters(listOf(fast),second="全部8")==null)
            image.recycle()
        }
        val root=node();val header=node(text="分时段价格参考",parent=root)
        val tab=node(text="超充价格",parent=root)
        for (time in listOf("00:00-07:00","07:00-24:00")) {
            val row=node(parent=root)
            for (label in listOf(time,"参考价 ￥0.69/度","电费：￥0.63","服务费：￥0.06")) node(text=label,parent=row)
        }
        val page=Screen(listOf(root)+root.descendants())
        val periods=Tariff.rows(page)
        expect("price tab", Tariff.tabs(page).single()===tab)
        expect("full day", periods.size==2 && Tariff.valid(periods))
        expect("missing period", !Tariff.valid(periods.dropLast(1)))
        expect("wrong fee", !Tariff.valid(listOf(periods.first().copy(service="0.07".toBigDecimal()),periods.last())))
        expect("no heading", Tariff.rows(Screen(page.all-header)).isEmpty())
        expect("pace", CollectionPacingPolicy.requiredDetailDelayMs(List(6){0L},1000L)==60500L)
        Names.loadCatalog(emptyList())
        expect("no catalog: wrong city", !gx.locationOK("郑州市睢阳区示例西路"))
        expect("no catalog: wrong district", !gx.locationOK("商丘市金水区示例西路"))
        expect("no catalog: correct district", gx.locationOK("商丘市睢阳区示例西路"))
        // A task wrapper, a flat suggestion and a short detail title can all name one site.
        val flat="星星充电-示例联运汽车重卡快速充电站"
        val fast=Station(fixture("星星充电汽车充电站($flat)","许昌市","禹州市")
            .put("station_address","九里镇示例汽修服务站东门"))
        val short="星星充电(示例联运汽车重卡快充站)"
        val address="许昌市-禹州市-${fast.address}"
        val card="$flat,浏览过,充电站,$address,今天内核实过"
        val hit=Names.best(screen(card,"[小程序],星星充电,扫码充电","$short,附近休闲展览"),fast,true)
        expect("flat suggestion with repeated operator", hit?.name==flat && hit.addr==address)
        expect("full list", Names.best(screen(card.replace(',', '，')),fast,false)?.name==flat)
        val direct=screen("$short，标题","距你82公里，$address")
        expect("direct short title", direct.detail && fast.verifiedScore(direct.title,direct.address)==Names.SITE_ALIAS)
        expect("suggestion to short detail", fast.verifiedScore(direct.title,direct.address,hit!!.name)==Names.SITE_ALIAS)
        expect("reverse quick alias", Names.score(short,fast.name)==Names.SITE_ALIAS)
        expect("same operator without duplication", Names.score(fast.name,short.replace("快充站","快速充电站"))==Names.SITE_ALIAS)
        expect("flat quick alias", Names.score(flat,flat.replace("快速充电站","快充站"))==Names.SITE_ALIAS)
        expect("street without city prefix", fast.verifiedScore(short,"示例汽修服务站东门")>0)
        expect("reject city alone", fast.verifiedScore(short,"许昌市")==0)
        expect("reject another street", fast.verifiedScore(short,"许昌市-禹州市-东城大道加油站")==0)
        expect("reject conflicting district", fast.verifiedScore(short,address.replace("禹州市","长葛市"))==0)
        expect("reject conflicting city", fast.verifiedScore(short,address.replace("许昌市","商丘市"))==0)
        expect("reject conflicting province", fast.verifiedScore(short,"山东省$address")==0)
        expect("reject changed selection", fast.verifiedScore(short,address,flat.replace("联运","西区"))==0)
        expect("exact over spelling alias", Names.best(screen(card,card.replace(flat,fast.name)),fast,true)?.name==fast.name)
        expect("ambiguous spelling alias", Names.best(screen(card+"甲",card.replace(address,address+"乙")),fast,true)==null)
        expect("reject generic fast charge", Names.score("星星充电(重卡快速充电站)","星星充电(重卡快充站)")==0)
        for (wrong in listOf(short.replace("星星充电","云快充"), flat.replace("星星充电","云快充"),
            short.replace("快充站","超充站"),short.replace("快充站","…快充站"),"${short}2号站",
            short.replace("重卡","重卡东区"),short.replace("重卡","重卡二期"),short.replace("重卡","重卡600kW"),
            flat.replace("重卡","重卡2号"),flat.replace("联运","联运西区"))) {
            expect("reject different site: $wrong", fast.verifiedScore(wrong,address)==0)
        }
        // A company name on the suggestion can open a branded, abbreviated detail page.
        val company="禹州市示例集中式快速充电站有限公司"
        val business=Station(fixture("星星充电汽车充电站($company)","许昌市","禹州市")
            .put("station_address","夏都街道103省道"))
        val road="许昌市-禹州市-103省道示例运输有限公司对面停车场内"
        val suggestion="$company,浏览过,充电站,$road"
        val branded="星星充电(禹州市示例集中式快充站)"
        val detail=screen(branded,"收藏此地点，当前未收藏，按钮","距你82公里，河南省${road.replace("-", "")}")
        val selected=Names.best(screen(suggestion,"$branded,附近休闲展览"),business,true)
        expect("company suggestion", selected?.name==company && selected.addr==road)
        expect("company list", Names.best(screen(suggestion.replace(',', '，')),business,false)?.name==company)
        expect("company direct detail", detail.detail && business.verifiedScore(detail.title,detail.address)==Names.SITE_ALIAS)
        expect("company suggestion to branded detail", business.verifiedScore(detail.title,detail.address,selected!!.name)==Names.SITE_ALIAS)
        expect("company legal form", business.verifiedScore(branded,road,company.replace("有限公司","有限责任公司"))>0)
        expect("company brand omitted on detail", business.verifiedScore(Names.inner(branded),road,business.name)>0)
        expect("company brand added on flat detail", business.verifiedScore("星星充电-${Names.inner(branded)}",road,company)>0)
        expect("company reversed", Names.score(branded,company)==Names.SITE_ALIAS)
        expect("company flat legal forms", Names.score(company,company.replace("有限公司","股份有限公司"))==Names.SITE_ALIAS)
        expect("company flat rejects branch suffix", Names.score(company,"${company}东区")==0)
        expect("company flat rejects missing branch", Names.score("${company}2号站",company)==0)
        expect("flat station rejects extra branch", Names.score(flat,"${flat}2号站")==0)
        expect("flat station rejects extra brand", Names.score(flat,"云快充-$flat")==0)
        expect("company alias rejects tie", Names.best(screen(suggestion,suggestion+"乙"),business,true)==null)
        expect("company alias rejects wrong road on suggestion", Names.best(screen(suggestion.replace("103","104")),business,true)==null)
        expect("company alias rejects changed road on exact detail", business.verifiedScore(business.name,road.replace("103","104"),company)==0)
        expect("company rejects changed operator on selection", business.verifiedScore(branded,road,"云快充($company)")==0)
        expect("company rejects changed site on selection", business.verifiedScore(branded,road,company.replace("示例","示范"))==0)
        expect("company rejects wrong county", business.verifiedScore(branded,road.replace("禹州市","长葛市"),company)==0)
        expect("company rejects city only", business.verifiedScore(branded,"许昌市",company)==0)
        expect("company keeps non-terminal company names", Names.score("星星充电(示例运输有限公司东门快充站)","星星充电(示例运输东门快充站)")==0)
        for (other in listOf(branded.replace("星星充电","云快充"),"云快充-${Names.inner(branded)}",
            branded.replace("快充站","超充站"),branded.replace("快充站","…快充站"),"${branded}2号站",
            branded.replace("快充站","东区快充站"),branded.replace("快充站","二期快充站"),
            branded.replace("快充站","2号快充站"),branded.replace("快充站","600kW快充站"))) {
            expect("company rejects variant: $other",business.verifiedScore(other,road,company)==0)
        }
        expect("HTTPS root", TaskClient.validRoot("https://test.invalid:8443/collector"))
        for (rootUrl in listOf("http://test.invalid", "https://token@test.invalid", "https://test.invalid/?k=x",
            "https://test.invalid/#x", "https://test.invalid/../b", "https://test.invalid:99999")) {
            expect("unsafe endpoint $rootUrl", !TaskClient.validRoot(rootUrl))
        }
        val wire=JSONObject().put("status","OK").put("tencent_name","示例异名").put("screenshot","local")
            .put("prices",JSONObject().put("快充价格",org.json.JSONArray(periods.map { it.json() })))
            .put("gun_total",1).put("guns_valid",true).put("guns",org.json.JSONArray().put(JSONObject()
                .put("display_id","A").put("type","快充").put("status","空闲").put("ocr_confidence",1)))
        val priceOnly=recoveryPayload(wire.put("requested_fields",TARIFF))
        expect("price only",priceOnly.has("prices") && !priceOnly.has("guns") && !priceOnly.has("gunTotal"))
        val pileOnly=recoveryPayload(wire.put("requested_fields",PILES))
        expect("piles only",pileOnly.has("guns") && !pileOnly.has("prices") && pileOnly.getInt("gunTotal")==1)
        expect("local only",!pileOnly.has("screenshot") && !pileOnly.toString().contains("ocr_confidence"))
        val offline=checkNotNull(parseGunReading("设备编号TEST...0001","离网",.97f)).put("type","快充")
        expect("offline raw label stays local",offline.getString("raw_status")=="离网")
        wire.put("guns",org.json.JSONArray().put(offline))
        val sent=recoveryPayload(wire).getJSONArray("guns").getJSONObject(0)
        expect("offline accepted on the wire",sent.getString("status")=="离线" && !sent.has("raw_status"))
        val both=recoveryPayload(wire.put("requested_fields",BOTH))
        expect("both",both.has("prices") && both.has("guns") && both.getString("matchedName")=="示例异名")
        expect("bad guns",!recoveryPayload(wire.put("guns_valid",false)).has("guns"))
        println("PASS: $n checks (synthetic UI only)")
    }
}
