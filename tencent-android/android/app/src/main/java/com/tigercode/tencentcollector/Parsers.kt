package com.tigercode.tencentcollector

import android.graphics.Bitmap
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal

object GunCard {
    // Keep the separator before the kW field: ["空闲2", "/2", "320kW"] is 2/2, not 2/2320.
    fun counts(labels: List<String>): Pair<Int,Int>? {
        val matches=Regex("""空闲\s*(\d{1,5})\s*/\s*(\d{1,5})(?!\d)""").findAll(labels.joinToString(" ")).toList()
        if (matches.isEmpty()) return null
        return matches.sumOf { it.groupValues[1].toInt() } to matches.sumOf { it.groupValues[2].toInt() }
    }
}

class Widgets(val s: Screen, private val bitmap: () -> Bitmap, private val reader: Reader) {
    private val memo = mutableMapOf<Node,Reader.Read>()
    private fun read(n: Node) = memo.getOrPut(n) { reader.line(bitmap(),n.rect) }
    private fun text(n: Node) = read(n).let { if (it.confidence>=.80f) it.value else "" }
    private val w=s.width; private val h=s.height
    private val horizontal = s.nodes.filter { it.recycler && it.w>w*.74 && it.h in (w*.11).toInt()..(w*.36).toInt() }
    private val bottom = s.nodes.firstOrNull { it.desc.startsWith("导航，") }?.rect?.top ?: (h*.88).toInt()

    // These labels are drawn by Kuikly without text/contentDescription. Check both labels,
    // the right-facing arrow and the sibling carousel before touching the header.
    fun deviceLink(): Node? {
        for (list in horizontal) {
            val peers = list.parent?.visibleChildren() ?: continue
            val link = peers.firstOrNull { it.x>w*.72 && it.y<list.rect.top && it.y<bottom-20 &&
                it.visibleChildren().any { icon -> icon.cls=="ImageView" } } ?: continue
            val title = peers.firstOrNull { it.rect.left<w*.13 && it.y<list.rect.top && it.w in w/8..w/2 } ?: continue
            if (text(title)!="电站信息") continue
            if (link.visibleChildren().any { it.cls=="FrameLayout" && text(it)=="查看详情" }) return link
        }
        return null
    }
    fun card(link: Node): List<String> {
        val carousel=link.parent?.visibleChildren()?.firstOrNull { it.recycler } ?: return emptyList()
        return carousel.descendants().filter { it.cls=="FrameLayout" && it.children.isEmpty() && it.h>w*.026 && it.rect.bottom < bottom }
            .map { text(it) }.filter(String::isNotBlank)
    }

    // Tap a bar itself, not the tab, the heading, the floating navigation strip or a mini-program.
    fun priceBar(): Node? {
        for (list in horizontal) {
            if (list.rect.bottom > bottom-12 || list.rect.top < h*.12) continue
            val group = list.parent ?: continue
            val titles = group.parent?.visibleChildren().orEmpty().filter {
                it.rect.left<w*.14 && it.rect.bottom<=group.rect.top && it.w>w*.22 && it.h>w*.034
            }
            val tabs = group.visibleChildren().filter { it.y < list.rect.top }.flatMap { it.descendants() }
            val heading=titles.any { text(it).contains("分时") && text(it).contains("价格") }
            if (!heading && !tabs.any { text(it).endsWith("充价格") }) continue
            val bars = list.descendants().filter { n ->
                val col=n.parent
                col!=null && col.h > list.h*.60 && col.w in (w*.11).toInt()..(w*.34).toInt() &&
                    n.w in (w*.065).toInt()..(w*.18).toInt() && n.h>w*.018 && n.children.isEmpty() &&
                    n.rect.bottom==col.rect.bottom && n.rect.bottom < list.rect.bottom && n.y < bottom-30
            }
            if (bars.isNotEmpty()) return bars.minByOrNull { kotlin.math.abs(it.x-w*.36) }
        }
        return null
    }
    data class GunPage(val total: Int?, val guns: List<JSONObject>, val types: List<String>, val rejected: List<String>)
    fun gunPage(): GunPage? {
        if (!s.devices) return null
        val list=s.nodes.firstOrNull { it.recycler && it.h>h*.50 && it.rect.top>h*.08 } ?: return null
        val siblings=list.parent?.visibleChildren().orEmpty()
        val tabs=siblings.firstOrNull { it.recycler && it.rect.bottom<=list.rect.top } ?: return null
        val title=siblings.firstOrNull { it.y < tabs.rect.top && it.x in w*3/10..w*7/10 && it.w in w/8..w/2 } ?: return null
        if (text(title)!="充电桩详情") return null
        val filter=tabs.descendants().filter { it.children.isEmpty() && it.h>20 }.map { text(it) }
        val total=filter.firstNotNullOfOrNull { Regex("全部(\\d+)").matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }
        val rejected=mutableListOf<String>(); val guns=mutableListOf<JSONObject>()
        val rows=list.descendants().filter { it.w>w*.82 && it.h>w*.19 && it.h<w*.46 && it.visibleChildren().size>=5 }
        for (row in rows) {
            val cols = row.visibleChildren().filter { it.h > w*.02 }
            val status = cols.firstOrNull { it.x<w*.25 && it.visibleChildren().any { n-> n.cls=="ImageView" } } ?: continue
            val right = cols.filter { it.rect.left>w*.22 && it.rect.right<=w && it.h>w*.025 }
            val idNode = right.firstOrNull { it.w>w*.30 && it.y < status.y } ?: continue
            if (status.h < w*.17 || idNode.h < w*.031 || idNode.rect.top < list.rect.top) continue
            val idLine=read(idNode)
            val id=Regex("""设备编号[：:]?([0-9A-Za-z_-]{4,40}(?:\.{3}[0-9A-Za-z_-]{4,40})?)""")
                .matchEntire(idLine.value.replace("…","..."))?.groupValues?.get(1)
            val states=status.visibleChildren().filter { it.cls=="FrameLayout" }.sortedBy { it.y }.map { read(it) }
            val state=states.joinToString("") { it.value }
            val confidence=minOf(idLine.confidence,states.minOfOrNull { it.confidence } ?: 0f)
            if (id==null || confidence<.90f || state !in setOf("空闲","占用未充电","充电中","充电","占用","占用充电中","故障","离线","不可用","维护中","预约中","已预约","使用中","停用","未知")) {
                rejected.add("${idLine.value} / $state ($confidence)"); continue
            }
            val kind=right.filter { it.x>idNode.x && it!==idNode && it.y<idNode.rect.bottom }.flatMap { it.visibleChildren() }
                .map { text(it) }.firstOrNull { it.endsWith("充") }
            val masked="..." in id
            val gun=JSONObject().put("display_id",id).put("id_truncated",masked)
                .put("id",if (masked) JSONObject.NULL else id).put("status",state).put("type",kind).put("ocr_confidence",confidence.toDouble())
            for (n in right.filter { it.rect.top>=idNode.rect.bottom-2 }) {
                val a=Regex("额定(功率|电压|电流)[：:]?(\\d+(?:\\.\\d+)?)(kW|KW|V|A)").matchEntire(text(n)) ?: continue
                val key = mapOf("功率" to "power_kw","电压" to "voltage_v","电流" to "current_a").getValue(a.groupValues[1])
                gun.put(key,a.groupValues[2].toDouble())
            }
            guns.add(gun)
        }
        return GunPage(total,guns,filter,rejected)
    }
}

object Tariff {
    private val time=Regex("(\\d{1,2}:[0-5]\\d)[-~—至](\\d{1,2}:[0-5]\\d)")
    private val price=Regex("参考价[：:]?[¥￥]?(\\d+(?:\\.\\d+)?)(?:元)?/度")
    private val fees=Regex("电费[：:]?[¥￥]?(\\d+(?:\\.\\d+)?)(?:元)?服务费[：:]?[¥￥]?(\\d+(?:\\.\\d+)?)")
    private fun minutes(value: String) = value.substringBefore(':').toInt()*60+value.substringAfter(':').toInt()
    fun tabs(s: Screen) = s.nodes.filter { it.text.matches(Regex(".{1,6}充价格")) && 'C' in it.flags }.distinctBy { it.text }.sortedBy { it.x }
    data class Period(val start: Int, val end: Int, val total: BigDecimal, val energy: BigDecimal, val service: BigDecimal) {
        fun json() = JSONObject().put("start","%02d:%02d".format(java.util.Locale.ROOT,start/60,start%60))
            .put("end","%02d:%02d".format(java.util.Locale.ROOT,end/60,end%60)).put("price",total.toPlainString())
            .put("electricity",energy.toPlainString()).put("service",service.toPlainString())
    }
    fun rows(s: Screen): List<Period> {
        if (!s.tariff) return emptyList()
        return s.nodes.mapNotNull { n ->
            val t=time.matchEntire(n.text.replace(" ","")) ?: return@mapNotNull null
            val line=n.parent?.children?.joinToString("") { it.text }?.replace(Regex("\\s"),"") ?: return@mapNotNull null
            val total=price.find(line)?.groupValues?.get(1) ?: return@mapNotNull null
            val pair=fees.find(line)?.groupValues ?: return@mapNotNull null
            val end=minutes(t.groupValues[2])
            Period(minutes(t.groupValues[1]),if(end==0)1440 else end,total.toBigDecimal(),pair[1].toBigDecimal(),pair[2].toBigDecimal())
        }.distinct().sortedBy { it.start }
    }
    fun valid(rows: List<Period>): Boolean = rows.isNotEmpty() && rows.first().start==0 && rows.last().end==1440 &&
        rows.zipWithNext().all { (a,b)->a.end==b.start } && rows.all { it.end>it.start && it.total.compareTo(it.energy+it.service)==0 }
}
