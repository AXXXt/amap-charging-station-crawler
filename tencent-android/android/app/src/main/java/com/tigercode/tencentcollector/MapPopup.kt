package com.tigercode.tencentcollector

import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo

/** A blocked window is not a failed search. A null target means wait, never tap behind it. */
internal class MapPopup(val name: String, val target: Node? = null, val splash: Boolean = false) {
    companion object {
        private val updateActions = setOf("立即升级", "立即更新", "马上升级", "立即安装")
        private val closeLabels = setOf("关闭", "关闭按钮", "关闭弹窗", "关闭广告", "关闭活动", "×", "✕")
        private val skip = Regex("(?:\\d{1,2}[sS秒]?[|·]?)?跳过(?:广告)?(?:[|·(（]?\\d{1,2}[sS秒]?[)）]?)?")
        private val splashIds = setOf("splash_image", "splash_video", "splash_ad", "splash_ad_icon", "splash_ams")
        private val skipIds = setOf("splash_skip", "splash_eggskip")
        private val dialogs = setOf("dialog_root", "parentPanel", "global_tip_popup_container", "ad_popup_container", "ad_dialog", "promotion_popup")
        private val actionIds = setOf("confirm_text", "common_operation_button_container", "splash_enter_btn", "show_more")
        private val sensitive = Regex("隐私政策|隐私保护|用户协议|服务协议|同意并继续|权限申请|申请权限|请求授权|允许访问|开启定位权限|" +
            "授权登录|登录验证|请先登录|请登录|立即登录|手机号登录|确认支付|立即支付|确认下单|输入密码|安全提示|实名认证")
        private val promotion = Regex("^(?:广告|限时优惠|新人专享|立即领券|立即领取|领取优惠券|领取红包|限时领取|充电优惠券)$")

        private fun Node.smallControl(root: Rect) = 'C' in flags && 'D' !in flags && 'E' !in flags &&
            visible && cls != "EditText" && root.contains(rect) && w <= root.width() * .40 && h <= root.width() * .23 &&
            children.none { it.visible && it.label.isNotBlank() }

        // Check both fields. Never accept a clickable promotion with a misleading close description.
        private fun Node.hasLabels(allowBlank: Boolean, accept: (String) -> Boolean): Boolean {
            val values = listOf(text.trim(), desc.trim()).filter { it.isNotEmpty() }
            return (allowBlank || values.isNotEmpty()) && values.all(accept)
        }

        fun detect(screen: Screen): MapPopup? {
            screen.checkRisk()
            val nodes = screen.nodes
            val root = screen.all.first().rect // A native dialog can have a non-zero origin.
            fun guarded(popup: MapPopup): MapPopup {
                if (screen.all.any { 'V' in it.flags && (sensitive.containsMatchIn(it.text) || sensitive.containsMatchIn(it.desc)) })
                    throw Halt("NEEDS_HUMAN", "弹窗涉及权限、协议、登录或安全确认，请手动处理")
                return popup
            }
            fun Node.closeIcon(id: String) = this.id == id && smallControl(root) && hasLabels(true, closeLabels::contains)

            // Map 11.7: the unlabeled X is inside the title, not the full-screen map window.
            val titles = nodes.filter { it.id == "upgrade_title_container" }
            val upgrade = nodes.any { it.id == "confirm_text" && it.label in updateActions }
            if (titles.isNotEmpty() || upgrade) {
                val header = titles.singleOrNull()
                val close = if (header == null || !upgrade || header.visibleChildren().none {
                        it.id == "title_text" && ("版本升级" in it.label || "版本更新" in it.label)
                    }) null else header.visibleChildren().singleOrNull {
                    it.closeIcon("cancel_image") && it.cls == "ImageView" && header.rect.contains(it.rect) &&
                        it.x > header.rect.left + header.w * .70 && it.y < header.rect.top + header.h * .60
                }
                return guarded(MapPopup("版本升级", close))
            }

            val cards = nodes.filter { it.id == "common_operation_popup_container" }
            if (cards.isNotEmpty()) {
                val card = cards.singleOrNull()
                val close = card?.visibleChildren()?.singleOrNull { it.closeIcon("common_operation_cancel") && card.rect.contains(it.rect) }
                return guarded(MapPopup("活动广告", close))
            }
            if (nodes.any { it.id in splashIds || it.id in skipIds }) {
                val close = nodes.singleOrNull { n ->
                    n.id !in actionIds && n.smallControl(root) && (n.id in skipIds || n.y < root.top + root.height() * .25) &&
                        n.hasLabels(n.id in skipIds) { skip.matches(it.replace(" ", "")) || it == "关闭广告" }
                }
                return guarded(MapPopup("开屏广告", close, splash = true))
            }
            // Dynamic cards must expose actual promotion text AND a unique, explicitly named close.
            val panels = nodes.filter { it.id in dialogs }
            if (panels.isNotEmpty()) {
                val panel = panels.singleOrNull()
                val contents = panel?.descendants().orEmpty()
                val ad = contents.any { promotion.matches(it.label) || it.label == "关闭广告" || it.label == "跳过广告" }
                val close = if (!ad || panel == null) null else contents.singleOrNull { n ->
                    n.id !in actionIds && n.smallControl(root) && panel.rect.contains(n.rect) &&
                        n.hasLabels(false) { it in closeLabels || it == "跳过广告" }
                }
                return guarded(MapPopup(if (ad) "促销弹窗" else "未识别弹窗", close))
            }
            val banners = nodes.filter { it.id == "billboard_view_operation" || it.id == "billboard_content" }
                .filter { host -> host.visibleChildren().any { it.id == "billboard_view_operation_banner" || it.id == "banner" } }
            if (banners.isNotEmpty()) {
                val close = banners.singleOrNull()?.visibleChildren()?.singleOrNull {
                    it.closeIcon("billboard_view_operation_close") || it.closeIcon("banner_close")
                }
                return guarded(MapPopup("横幅广告", close))
            }
            val adControls = nodes.filter { it.label == "关闭广告" || it.label == "跳过广告" }
            if (adControls.isNotEmpty()) {
                val close = adControls.singleOrNull()?.takeIf { n -> n.id !in actionIds && n.smallControl(root) &&
                    n.hasLabels(false) { it == "关闭广告" || it == "跳过广告" } }
                return guarded(MapPopup("广告", close))
            }
            return null
        }
    }
}

/** The caller must discard the pending gesture/frame and re-verify this station. */
internal class PopupChanged : Exception("弹窗打断操作，重新核对页面")

internal fun Phone.clickPopup(node: Node) {
    val live = node.source ?: return
    if (foreground().windowId != live.windowId || !live.refresh() || !live.isEnabled || !live.isClickable ||
        !live.isVisibleToUser || live.isPassword || live.isEditable || live.packageName?.toString() != MAP ||
        live.viewIdResourceName.orEmpty().substringAfter(":id/") != node.id ||
        live.className?.toString().orEmpty().substringAfterLast('.') != node.cls ||
        live.text?.toString().orEmpty() != node.text || live.contentDescription?.toString().orEmpty() != node.desc ||
        Rect().also(live::getBoundsInScreen) != node.rect) return
    // Never fall back to a coordinate, Back, the primary CTA or a click on the parent.
    live.performAction(AccessibilityNodeInfo.ACTION_CLICK)
}

/** Called only by active collection, never from an idle accessibility event or a queue poll. */
internal fun Phone.awaitMapPage(
    guarding: Boolean, read: () -> Screen, click: (Node) -> Unit,
    clock: () -> Long = SystemClock::elapsedRealtime, sleep: (Long) -> Unit = Thread::sleep
): Screen {
    val deadline = clock() + 8_000
    var waited = false
    var popupSeen = false
    var waitingFor: String? = null
    var clicks = 0
    while (true) {
        val screen = read()
        val popup = MapPopup.detect(screen)
        if (popup != null) {
            popupSeen = true
            if (clock() >= deadline || clicks >= 2)
                throw Halt("NEEDS_HUMAN", "${popup.name}仍遮挡腾讯地图，请手动关闭后重新开始")
            val target = popup.target
            if (target == null) {
                if (!popup.splash && waitingFor == popup.name) throw Halt("NEEDS_HUMAN", "未确认${popup.name}的关闭按钮，已停止操作")
                if (waitingFor != popup.name) log("等待${popup.name}消失或出现可用的关闭按钮")
                waitingFor = popup.name
                sleep(if (popup.splash) 200 else 550)
                continue
            }
            waitingFor = null
            // An ad may time out between detection and action. Re-read the whole context, not just the X.
            val fresh = read()
            val current = MapPopup.detect(fresh)
            val button = current?.target
            if (button != null && fresh.windowId == screen.windowId && current.name == popup.name &&
                button.id == target.id && button.rect == target.rect && button.cls == target.cls) {
                clicks++
                log("尝试关闭${popup.name}（$clicks/2）")
                click(button)
                sleep(550)
            } else sleep(100)
            continue
        }
        if (!highFrequency && !popupSeen) return screen
        screen.safe(allowEmpty = true)
        if (screen.width > 0 && screen.height > 0 && screen.knownPage) {
            if (popupSeen) {
                log("弹窗已消失，重新核对腾讯地图页面")
                if (guarding) throw PopupChanged()
            }
            if (guarding && waited) throw Retry("腾讯地图重新加载，重新核对页面")
            return screen
        }
        if (clock() >= deadline) throw Halt("INTERRUPTED", "无法确认腾讯地图页面，请手动检查")
        waited = true
        sleep(200)
    }
}
