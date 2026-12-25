package com.tigercode.tencentcollector

import android.graphics.Bitmap
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

/** No real window or touch input. Use the same detector, safety checks and retry loop as collection. */
internal fun checkMapPopups(expect: (String, Boolean) -> Unit) {
    @Suppress("DEPRECATION")
    fun root(rect: Rect = Rect(0, 0, 1080, 2400)) =
        Node(rect, "", "FrameLayout", "", "", "V", null, AccessibilityNodeInfo.obtain())
    fun Node.add(id: String, label: String = "", flags: String = "V", b: Rect = Rect(790, 140, 934, 220),
                 cls: String = "View", desc: String = "") =
        Node(b, id, cls, label, desc, flags, this).also { children.add(it) }
    fun Node.snapshot() = Screen(listOf(this) + descendants())
    fun Node.home() = apply { add("input_container", flags="VC", desc="搜索框") }
    fun detect(tree: Node) = MapPopup.detect(tree.snapshot())

    // Native 11.7 update: window starts at (146,676); the X has no accessible label.
    fun upgrade(flags: String = "VC", label: String = "", copy: Boolean = false) = root(Rect(146,676,934,1785)).apply {
        val header = add("upgrade_title_container", b=Rect(146,676,934,991))
        header.add("title_text", "V11.9.0版本升级", b=Rect(250,841,831,925))
        repeat(if (copy) 2 else 1) { header.add("cancel_image", label, flags, Rect(813,676,934,797), "ImageView") }
        add("confirm_text", "立即升级", "VC", Rect(198,1622,881,1722))
    }
    val update = upgrade()
    expect("native update unlabeled X only", detect(update)?.target?.id == "cancel_image")
    expect("never tap update CTA", detect(upgrade("V"))?.target == null)
    expect("disabled X", detect(upgrade("VCD"))?.target == null)
    expect("duplicate X", detect(upgrade(copy=true))?.target == null)
    expect("conflicting X text", detect(upgrade(label="立即升级"))?.target == null)
    val ordinary = root().home().apply {
        add("cancel_image", "关闭", "VC"); add("close", "×", "VC"); add("skip", "跳过", "VC")
        add("banner", "广告"); add("guide_skip_text", "跳过", "VC")
    }
    expect("ordinary search/guide not an ad", detect(ordinary) == null)
    expect("do not close tariff", detect(root().apply { add("", "分时段价格参考"); add("close", "关闭", "VC") }) == null)
    expect("do not close devices", detect(root().apply { add("", "充电桩详情"); add("close", "关闭", "VC") }) == null)
    expect("do not close weather alert", detect(root().apply { add("billboard_view_weather"); add("billboard_view_normal_close", "关闭", "VC") }) == null)
    fun promo(flags: String = "VC") = root().home().apply {
        val card = add("common_operation_popup_container", b=Rect(70,450,1010,1800))
        card.add("common_operation_bg", b=Rect(70,450,1010,1490))
        card.add("common_operation_button_container", "立即领取", "VC", Rect(200,1200,880,1400))
        card.add("common_operation_cancel", flags=flags, b=Rect(502,1580,578,1656), cls="ImageView")
        add("close", "关闭", "VC")
    }
    val ad = promo()
    expect("promo beats underlying home", ad.snapshot().searchPage && detect(ad)?.target?.id == "common_operation_cancel")
    expect("no background close", detect(promo("V"))?.target == null)
    val splash = root().apply {
        add("splash_image", b=rect); add("splash_enter_btn", "点击进入", "VC"); add("splash_ad_icon", "广告")
        add("splash_skip", "跳过 3s", "VC")
    }
    expect("countdown skip only", detect(splash)?.target?.id == "splash_skip")
    val banner = root().apply {
        val host = add("billboard_content", b=Rect(10,125,980,300))
        host.add("banner"); host.add("banner_close", flags="VC")
    }
    expect("close marked banner", detect(banner)?.target?.id == "banner_close")
    val coupon = root().apply {
        val panel = add("dialog_root", b=rect); panel.add("cta", "立即领券", "VC"); panel.add("x", flags="VC", desc="关闭")
    }
    expect("identified coupon dialog", detect(coupon)?.target?.id == "x")
    expect("explicit ad close", detect(root().apply { add("close", flags="VC", desc="关闭广告") })?.target?.id == "close")
    expect("conflicting close label", detect(root().apply { add("cta", "立即购买", "VC", desc="关闭广告") })?.target == null)
    expect("out of bounds", detect(root().apply { add("x", "关闭广告", "VC", Rect(-40, 75, 35, 120)) })?.target == null)
    for (warning in listOf("安全验证", "访问受限", "用户协议", "权限申请", "请先登录", "确认支付")) {
        val error = runCatching { detect(promo().apply { add("", warning) }) }.exceptionOrNull()
        expect("no action on $warning", (error as? Halt)?.status == "NEEDS_HUMAN")
    }
    val phone = object : Phone {
        override fun root(): AccessibilityNodeInfo = error("unexpected window")
        override fun gesture(windowId: Int, x: Int, y: Int, endY: Int, ms: Long) = error("unexpected gesture")
        override fun capture(windowId: Int): Bitmap = error("unexpected screenshot")
        override fun back(windowId: Int) = error("unexpected back")
        override fun log(message: String) = Unit
    }
    val taps = mutableListOf<String>()
    fun replay(vararg trees: Node, guarding: Boolean = false): Result<Screen> {
        taps.clear()
        var index = 0
        var time = 0L
        return runCatching {
            phone.awaitMapPage(guarding, read={
                check(index < 100) { "unbounded popup loop" }
                trees[(index++).coerceAtMost(trees.lastIndex)].snapshot()
            }, click={ taps.add(it.id) }, clock={ time }, sleep={ time += it })
        }
    }
    val home = root().home()
    expect("chained update and promo", replay(update,update,ad,ad,home).getOrThrow().home != null &&
        taps == listOf("cancel_image", "common_operation_cancel"))
    expect("expired ad: never tap through", replay(ad,home).getOrThrow().home != null && taps.isEmpty())
    val timer = root().apply { add("splash_image", b=rect) }
    expect("splash timer can expire", replay(timer,timer,home).getOrThrow().home != null && taps.isEmpty())
    expect("splash wait bounded", (replay(timer).exceptionOrNull() as? Halt)?.status == "NEEDS_HUMAN" && taps.isEmpty())
    expect("blocking modal is not no-match", (replay(promo("V")).exceptionOrNull() as? Halt)?.status == "NEEDS_HUMAN" && taps.isEmpty())
    expect("stuck close bounded", (replay(ad).exceptionOrNull() as? Halt)?.status == "NEEDS_HUMAN" && taps.size == 2)
    val verify = promo().apply { add("", "验证码") }
    expect("verification before click", (replay(ad, verify).exceptionOrNull() as? Halt)?.status == "NEEDS_HUMAN" && taps.isEmpty())
    for (view in listOf(home, root().apply { add("", desc="搜索：示例站，点击可修改") },
        root().apply { add("", desc="示例站，标题") }, root().apply { add("", "分时段价格参考") },
        root().apply { add("kuikly_container"); repeat(2) { add("", cls="RecyclerView") } })) {
        expect("discard interrupted action and re-read page", replay(ad,ad,view,guarding=true).exceptionOrNull() is PopupChanged &&
            taps == listOf("common_operation_cancel"))
    }
}
