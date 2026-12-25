package com.tigercode.tencentcollector

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

const val MAP = "com.tencent.map"

/** Labels used by Tencent Map's search-submit control across app versions. */
internal fun isTencentSearchAction(text: String, desc: String, id: String): Boolean {
    val labels = listOf(desc, text).map { it.trim() }.filter { it.isNotEmpty() }
    val ids = listOf(id, id.substringAfterLast('/'))
    return labels.any { it == "搜索" || it == "搜索确认" || it == "确认搜索" || it == "搜索按钮" } ||
        ids.any { it in setOf("search", "search_button", "search_confirm", "search_confirm_button") }
}
class Halt(val status: String, reason: String): Exception(reason)
class Retry(reason: String): Exception(reason)

interface Phone {
    val debugNodes get()=false
    val highFrequency get()=false
    fun root(): AccessibilityNodeInfo?
    fun capture(windowId: Int): Bitmap
    fun gesture(windowId: Int, x: Int, y: Int, endY: Int = y, ms: Long = 75)
    fun back(windowId: Int)
    fun checkRunning() {}
    fun log(message: String) = println(message)
    fun foreground(): AccessibilityNodeInfo {
        checkRunning()
        val r = root() ?: throw Halt("INTERRUPTED", "没有前台窗口，已停止")
        if (r.packageName?.toString() != MAP) throw Halt("INTERRUPTED", "腾讯地图不在前台，已停止")
        return r
    }
}

// A relaunch can replace the window without ever changing the foreground package.
internal fun Phone.requireWindow(expected: Int) {
    val current=foreground()
    if (current.windowId!=expected) {
        // A separate modal can appear between the page guard and the actual gesture.
        if (MapPopup.detect(Screen.read(current))!=null) throw PopupChanged()
        if (highFrequency) throw Retry("腾讯地图窗口已重建，重新核对页面")
        throw Halt("INTERRUPTED","腾讯地图窗口已切换")
    }
}

// Always inspect the foreground for blockers before accepting even a known background page.
internal fun Phone.readMap(guarding: Boolean=false): Screen =
    awaitMapPage(guarding, read={ Screen.read(foreground()) }, click=::clickPopup)

class Node(val rect: Rect, val id: String, val cls: String, val text: String, val desc: String,
           val flags: String, val parent: Node?, val source: AccessibilityNodeInfo? = null) {
    val children = mutableListOf<Node>()
    val label get() = desc.ifBlank { text }
    val x get() = rect.centerX()
    val y get() = rect.centerY()
    val h get() = rect.height()
    val w get() = rect.width()
    val visible get() = 'V' in flags && !rect.isEmpty
    val recycler get() = cls.endsWith("RecyclerView")
    fun visibleChildren() = children.filter { it.visible }
    fun descendants(): List<Node> = visibleChildren().flatMap { listOf(it) + it.descendants() }

    fun edit(query: String) {
        val n = source ?: throw Retry("输入框已失效")
        if (!n.refresh() || !n.isEditable || n.isPassword || n.packageName?.toString() != MAP ||
            n.contentDescription?.toString() != "搜索输入框") throw Retry("未确认搜索输入框")
        if (!n.isFocused) n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, query) }
        if (!n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) throw Retry("站名输入失败")
    }
}

class Screen(val all: List<Node>) {
    val windowId get()=checkNotNull(all.first().source).windowId
    val nodes = all.filter { it.visible }
    val width = all.first().rect.width()
    val height = all.first().rect.height()
    val home = nodes.firstOrNull { it.id in setOf("input_text", "input_container") && it.desc == "搜索框" && 'C' in it.flags }
    // Map 11.9 can expose a writable EditText underneath the collapsed home search box.
    val editor = nodes.firstOrNull {
        'E' in it.flags && it.desc == "搜索输入框" && (home == null || !Rect.intersects(home.rect, it.rect))
    }
    val modify = nodes.firstOrNull { it.desc.startsWith("搜索：") && "点击可修改" in it.desc }
        // On the new result list the query is a clickable, read-only field between Back and Cancel.
        ?: nodes.firstOrNull { field ->
            home == null && editor == null && field.cls == "EditText" && field.desc == "搜索输入框" &&
                'C' in field.flags && 'E' !in field.flags && field.y < height * .2 &&
                nodes.any { it.desc == "搜索返回" && 'C' in it.flags && it.x < field.rect.left && it.y in field.rect.top until field.rect.bottom } &&
                nodes.any { it.desc == "搜索取消" && 'C' in it.flags && it.x > field.rect.right && it.y in field.rect.top until field.rect.bottom }
        }
    // Tencent Map currently exposes the submit control as an android.widget.Button
    // with contentDescription="搜索确认". Older builds used "搜索" and some
    // builds expose the label as text or a search-button resource id instead.
    // Keep the right-side position/clickability guard so the voice and back
    // controls are never mistaken for submit.
    val search = nodes.firstOrNull { it.x > width*.75 && 'C' in it.flags && isSearchAction(it) }
    val tariff = nodes.any { it.label == "分时段价格参考" }
    val searchPage = !tariff && (editor!=null || modify!=null || home!=null)
    val devices = !searchPage && nodes.any { it.id == "kuikly_container" } && nodes.count { it.recycler } >= 2 &&
        nodes.none { it.desc.startsWith("收藏此地点") }
    val detail = !searchPage && nodes.any { it.desc.startsWith("收藏此地点") || it.desc.endsWith("，标题") }
    val knownPage get() = searchPage || detail || tariff || devices

    private fun isSearchAction(n: Node): Boolean = isTencentSearchAction(n.text, n.desc, n.id)
    val address = nodes.firstOrNull { it.desc.startsWith("距你") && '，' in it.desc }?.desc?.substringAfter('，').orEmpty()
    val title: String get() {
        if (!detail) return ""
        val head = nodes.firstOrNull { it.desc.endsWith("，标题") }
        return head?.desc?.removeSuffix("，标题") ?: nodes.firstOrNull {
            'C' in it.flags && it.rect.left < width*.15 && it.w > width*.18 && it.y < height*.72 &&
                it.desc.isNotBlank() && !it.desc.contains('，') && ("充" in it.desc || "电站" in it.desc)
        }?.desc.orEmpty()
    }
    // Visible verification text can arrive before Android assigns bounds to its node.
    val risks = all.any { 'V' in it.flags && risk.containsMatchIn(it.desc + " " + it.text) }
    val recommendations get() = nodes.any { "未找到符合结果" in it.label || "以下是可能相关结果" in it.label }
    // After backing out of a trusted drill-down, never continue against a different POI.
    internal fun recoveredDetail(verified: Boolean): Boolean {
        safe()
        if (searchPage) return false
        if (detail && !devices && !tariff && verified) return true
        throw Halt("INTERRUPTED","无法确认恢复页面，请手动检查腾讯地图")
    }
    internal fun checkRisk() {
        if (risks) throw Halt("NEEDS_HUMAN", "出现验证或访问限制，请手动处理后重新开始")
    }
    fun safe(allowEmpty: Boolean=false) {
        checkRisk()
        if (allowEmpty && (width<=0 || height<=0)) return
        if (height <= width || width<=0) throw Halt("INTERRUPTED", "请使用竖屏")
    }
    companion object {
        private val risk = Regex("人机验证|安全验证|请完成验证|身份验证|验证码|拖动滑块|滑动验证|(?:操作|请求|访问)(?:过于|太)?频繁|操作太快|访问受限|异常访问|账号存在风险")
        fun read(root: AccessibilityNodeInfo): Screen {
            val list = mutableListOf<Node>()
            fun visit(a: AccessibilityNodeInfo, p: Node?, depth: Int) {
                if (depth > 65 || list.size >= 5000 || a.packageName?.toString() != MAP) return
                val rect = Rect().also(a::getBoundsInScreen)
                val flags = (if (a.isVisibleToUser) "V" else "") + (if (a.isClickable) "C" else "") +
                    (if (a.isScrollable) "S" else "") + (if (a.isEditable && !a.isPassword) "E" else "") +
                    (if (!a.isEnabled || a.isPassword) "D" else "")
                val n = Node(rect, a.viewIdResourceName.orEmpty().substringAfter(":id/"), a.className?.toString().orEmpty().substringAfterLast('.'),
                    if (a.isPassword) "" else a.text?.toString().orEmpty(), if (a.isPassword) "" else a.contentDescription?.toString().orEmpty(), flags, p, a)
                list.add(n); p?.children?.add(n)
                for (i in 0 until a.childCount) a.getChild(i)?.let { visit(it, n, depth + 1) }
            }
            visit(root, null, 0)
            if (list.isEmpty()) throw Halt("INTERRUPTED", "腾讯地图窗口已切换")
            return Screen(list)
        }
    }
}

fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }
class Station(val json: JSONObject) {
    val name = json.getString("station_name").trim()
    val city = json.optString("city").trim()
    val district = json.optString("district").trim()
    val address = json.optString("station_address").trim()
    val core = Names.inner(name).ifBlank { name }.replace('雲','云')
    val queries = listOf(name, core, if (core.startsWith(city)) core else city + core).distinct()
    private val grams = Names.address(address).windowed(3).distinct()
    fun hits(value: String): Int {
        val a = Names.address(value)
        return grams.count { it in a }.coerceAtMost(9)
    }
    private fun street(value: String) = Names.address(value).removePrefix("河南省")
        .removePrefix(city).removePrefix(district).lowercase()

    // Suggestions, direct hits and details opened from a card use the same checks.
    fun verifiedScore(title: String, addr: String, selected: String? = null): Int {
        val score = Names.score(name, title)
        if (score == 0 || !locationOK(addr, score)) return 0
        // A renamed card must still prove its location even if the detail exactly matches the task.
        if (selected != null && Names.normalize(selected) != Names.normalize(title)) {
            if (!Names.siteAlias(selected, title, name)) return 0
            if (score != Names.SITE_ALIAS && !locationOK(addr, Names.SITE_ALIAS)) return 0
            return minOf(score, Names.SITE_ALIAS)
        }
        return score
    }
    fun locationOK(addr: String, matchScore: Int = 0): Boolean {
        // A city alone is too weak for a renamed site. Require the county or overlapping address text.
        if (matchScore == Names.AFFORDABLE_ALIAS && (district.isBlank() || district !in addr) && hits(addr) == 0) return false
        val raw = addr.trimStart()
        if (Names.outsideProvince.containsMatchIn(raw)) return false
        val head = raw.removePrefix("河南省").trimStart(' ', '-')
        if (city.isNotEmpty() && Names.cities.any { it != city && head.startsWith(it) }) return false
        // A task-only build may have no bundled catalogue. Reject explicit
        // conflicting city/district prefixes even then (county cities are valid).
        val statedCity = Regex("^([一-龥]{2,5}?市)").find(head)?.value
        if (city.isNotBlank() && statedCity!=null && statedCity!=city && statedCity!=district) return false
        val rest = if (city.isEmpty()) head else head.removePrefix(city).trimStart('-',' ')
        val county = Regex("^([\\u4e00-\\u9fa5]{1,5}?[县区市])").find(rest)?.value
        if (county != null && district.isNotBlank() && !rest.startsWith(district) && county != city &&
            (rest.startsWith("$county-") || county in Names.districts || (Names.districts.isEmpty() && head.startsWith(city)))) return false
        if (matchScore == Names.SITE_ALIAS) {
            // Do not count a shared province/city/county as street evidence for different addresses.
            val expected = street(address); val actual = street(addr)
            val size = minOf(5, expected.length, actual.length)
            return if (size >= 3) expected.windowed(size).any { it in actual }
                else district.isNotBlank() && district in addr
        }
        return (city.isNotEmpty() && city in head) || (district.isNotEmpty() && district in head) || hits(head) >= 1 ||
            (city.isBlank() && district.isBlank() && address.isBlank())
    }
}

object Names {
    private val noise = Regex("[\\s（）()·•\\-—_.．。…]+")
    private val generic = setOf("充电站","重卡充电站","新能源充电站","重卡快充站","充电桩","充电","重卡超充站")
    private val dynamic = Regex("空\\s*\\d+\\s*/\\s*\\d+|\\d+(?:\\.\\d+)?(?:元)?/度|停车费|有人充电|空闲|忙碌")
    private val category = Regex("[,，](?:汽车)?充电[站桩][,，]")
    // The bundled catalogue contains Henan stations only. A same-named district in another province is not a match.
    val outsideProvince = Regex("^(?:(?!河南省)[一-龥]{2,3}省|北京市|天津市|上海市|重庆市|内蒙古自治区|广西壮族自治区|西藏自治区|宁夏回族自治区|新疆维吾尔自治区)")
    var cities = emptySet<String>()
    var districts = emptySet<String>()
    fun loadCatalog(rows: List<JSONObject>) {
        cities = rows.map { it.optString("city") }.filter(String::isNotBlank).toSet()
        districts = rows.map { it.optString("district") }.filter(String::isNotBlank).toSet()
    }
    fun address(s: String) = s.replace(Regex("[\\s·,，。.、\\-—()（）]"), "")
    private fun plain(s: String) = noise.replace(s, "").replace("汽车充电站", "充电站").replace("超级充电站", "充电站").replace('雲','云').lowercase()
    fun inner(s: String): String {
        val i = s.indexOfAny(charArrayOf('(','（')); val j = s.lastIndexOfAny(charArrayOf(')','）'))
        return if (i >= 0 && j > i) s.substring(i+1,j).trim() else ""
    }
    private fun outer(s: String) = plain(s.takeWhile { it != '(' && it != '（' })
    fun normalize(s: String): String {
        val i = s.indexOfAny(charArrayOf('(','（')); val head = outer(s); val brand = head.removeSuffix("充电站")
        if (i >= 0 && head.endsWith("充电站") && head !in generic && brand.length >= 2) {
            val rest = plain(s.substring(i+1))
            if (rest.startsWith(brand) && rest.length-brand.length>=2) return head+rest.removePrefix(brand)
        }
        return plain(s)
    }
    fun genericTarget(s: String) = normalize(s) in generic || (inner(s).isEmpty() && normalize(s).length <= 7)
    const val SITE_ALIAS = 985
    const val AFFORDABLE_ALIAS = 980
    private val chargingSuffixes = listOf("充电站", "充电桩", "快充站", "超充站")
    private val wrapped = Regex("[^（）()…]+[（(][^（）()…]+[）)]")
    private val truncated = Regex("…|⋯|[.．]{3}")
    private val companySuffix = Regex("(?:股份有限公司|有限责任公司|有限公司)$")
    private fun distinctive(stem: String) = stem.length >= 4 && stem !in generic &&
        stem !in setOf("新能源重卡", "重卡专用", "重卡快充", "重卡超充")

    // Suggestions can omit the operator entirely. If both displayed names are flat,
    // only the task's explicit operator may be removed, never an arbitrary prefix.
    fun siteAlias(left: String, right: String, task: String? = null): Boolean {
        val names = listOf(left.trim(), right.trim())
        if (names.any { truncated.containsMatchIn(it) }) return false
        val boxed = task?.takeIf { wrapped.matches(it) } ?: names.firstOrNull { wrapped.matches(it) }
        val brand = boxed?.let { outer(it).removeSuffix("充电站") }.orEmpty()
        if (boxed != null && (brand.length < 2 || brand in generic)) return false
        fun key(s: String): String? {
            val site = if (wrapped.matches(s)) {
                if (outer(s) in generic || outer(s).removeSuffix("充电站") != brand) return null
                plain(inner(s))
            } else {
                if (s.any { it in "（）()" }) return null
                plain(s)
            }
            // Strip a legal ending only after a station type. Keep e.g. “有限公司东门” intact.
            val branch = site.removePrefix(brand).replace(companySuffix, "")
            val core = if (branch.endsWith("快速充电站")) branch.removeSuffix("快速充电站") + "快充站" else branch
            val suffix = chargingSuffixes.firstOrNull(core::endsWith) ?: return null
            val stem = core.removeSuffix(suffix)
            if (!distinctive(stem) || (brand.isEmpty() && stem.length < 8)) return null
            return core
        }
        val first = key(names[0]) ?: return false
        return first == key(names[1])
    }

    private fun affordableAlias(target: String, candidate: String, t: String, c: String): Boolean {
        // Only swap the terminal description, never strip a direction, phase, power or branch number.
        val brand = outer(target).removeSuffix("充电站")
        if (brand.length < 2 || brand in generic || outer(target) in generic || outer(candidate) in generic) return false
        if (listOf(target,candidate).any { !wrapped.matches(it.trim()) || "..." in it || "⋯" in it }) return false
        val (cheap, regular) = if (t.endsWith("平价桩")) t to c else c to t
        if (!cheap.endsWith("平价桩")) return false
        val suffix = chargingSuffixes.firstOrNull(regular::endsWith) ?: return false
        val stem = cheap.removeSuffix("平价桩")
        return distinctive(stem) && stem == regular.removeSuffix(suffix)
    }
    fun score(target: String, candidate: String): Int {
        if (truncated.containsMatchIn(target) || truncated.containsMatchIn(candidate)) return 0
        val a = normalize(target); val b = normalize(candidate)
        if (a.isEmpty() || b.isEmpty() || b in generic || genericTarget(target)) return 0
        if (inner(target).isNotEmpty() && (b == outer(target) || b == outer(target).removeSuffix("充电站"))) return 0
        if (a == b) return 1000
        val t = plain(inner(target)); val c = plain(inner(candidate))
        val bothWrapped = t.isNotBlank() && c.isNotBlank()
        if (bothWrapped) {
            if (outer(target).removeSuffix("充电站") != outer(candidate).removeSuffix("充电站")) return 0
            if (t == c && t !in generic && wrapped.matches(target) && wrapped.matches(candidate)) return 990
            if (affordableAlias(target,candidate,t,c)) return AFFORDABLE_ALIAS
        }
        if (siteAlias(target, candidate)) return SITE_ALIAS
        if (bothWrapped) return 0
        // A complete, unwrapped station name is not a substring match for a different branch.
        if (t.isBlank() && listOf(a, b).any { value ->
            val site = value.replace(companySuffix, "")
            chargingSuffixes.any(site::endsWith)
        }) return 0
        if (t.isNotBlank() && c.isBlank()) {
            // The operator may be omitted, not the identifying part of the station name.
            if (t.length < 6 || t in generic) return 0
            val brand = outer(target).removeSuffix("充电站")
            if (b != t && b != brand+t && b != outer(target)+t) return 0
        }
        if (minOf(a.length, b.length) < 6) return 0
        return when { a in b -> 800 + a.length; b in a -> 700 + b.length; else -> 0 }
    }
    data class Match(val node: Node, val name: String, val addr: String, val rank: Long)
    fun cards(s: Screen, suggestion: Boolean): List<Node> = s.nodes.filter { n ->
        n.y > s.height*.12 && n.h >= s.width*.042 && n.w >= s.width*.25 &&
            category.containsMatchIn(n.desc) && (if (suggestion) ',' in n.desc else '，' in n.desc) &&
            listOf("小程序", "历史记录", "图片", "点击可修改", "查看路线", "搜索框").none { it in n.desc }
    }
    fun best(s: Screen, station: Station, suggestion: Boolean): Match? {
        if (s.recommendations) return null
        val choices = cards(s,suggestion).mapNotNull { n ->
            val name = n.desc.takeWhile { it != '，' && it != ',' }.trim()
            val addr = category.split(n.desc, 2).last().split('，', ',').firstOrNull { !it.startsWith("距你") }.orEmpty()
            val score = station.verifiedScore(name, addr)
            if (score == 0) return@mapNotNull null
            val block = n.parent?.parent?.descendants()?.joinToString(" ") { it.label } ?: n.desc
            val rank = score * 10000L + station.hits(addr) * 100L + if (dynamic.containsMatchIn(block)) 1L else 0L
            Match(n,name,addr,rank)
        }.distinctBy { it.name to it.addr }.sortedByDescending { it.rank }
        if (choices.size > 1 && choices[0].rank == choices[1].rank) return null
        return choices.firstOrNull()
    }
}
