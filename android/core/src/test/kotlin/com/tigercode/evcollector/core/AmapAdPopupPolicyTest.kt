package com.tigercode.evcollector.core

import com.tigercode.evcollector.core.engine.AmapAdPopupPolicy
import com.tigercode.evcollector.core.model.NodeSnapshot
import com.tigercode.evcollector.core.model.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AmapAdPopupPolicyTest {
    private val screen = Rect(0, 0, 1080, 2154)
    private val popupBounds = Rect(168, 470, 911, 1765)
    private val closeBounds = Rect(790, 470, 911, 591)

    private fun closeNode(viewId: String = "com.autonavi.minimap:id/iv_close") = NodeSnapshot(
        viewId = viewId,
        className = "android.widget.ImageView",
        bounds = closeBounds,
        clickable = true,
    )

    private fun navigationLivePopup(close: NodeSnapshot = closeNode()) = NodeSnapshot(
        bounds = screen,
        children = listOf(
            NodeSnapshot(
                viewId = "com.autonavi.minimap:id/customPanel",
                bounds = popupBounds,
                children = listOf(
                    NodeSnapshot(
                        viewId = "com.autonavi.minimap:id/update_item_iv",
                        bounds = Rect(168, 514, 910, 1257),
                    ),
                    NodeSnapshot(
                        text = "导航Live，下一代",
                        bounds = Rect(278, 1301, 801, 1369),
                    ),
                    NodeSnapshot(
                        viewId = "com.autonavi.minimap:id/button_ensure",
                        text = "立即安装(17.06.0.1363)",
                        bounds = Rect(223, 1531, 856, 1630),
                        clickable = true,
                    ),
                    close,
                ),
            ),
        ),
    )

    @Test
    fun capturedNavigationLivePopupIsRecognizedAndCloseTargetIsFound() {
        val root = navigationLivePopup()
        assertTrue(AmapAdPopupPolicy.isNavigationLivePromotion(root))

        val target = AmapAdPopupPolicy.findCloseTarget(root)
        assertNotNull(target)
        assertEquals("com.autonavi.minimap:id/iv_close", target?.viewId)
        assertEquals(closeBounds, target?.bounds)
    }

    @Test
    fun renamedArtworkUsesTitleAndInstallActionFallback() {
        val root = NodeSnapshot(
            bounds = screen,
            children = listOf(
                NodeSnapshot(
                    bounds = popupBounds,
                    children = listOf(
                        NodeSnapshot(text = "导航Live，下一代", bounds = Rect(278, 1301, 801, 1369)),
                        NodeSnapshot(text = "立即安装(17.06.0.1363)", bounds = Rect(223, 1531, 856, 1630)),
                        closeNode(),
                    ),
                ),
            ),
        )
        assertTrue(AmapAdPopupPolicy.isNavigationLivePromotion(root))
        assertNotNull(AmapAdPopupPolicy.findCloseTarget(root))
    }

    @Test
    fun searchBarCloseIsNotMistakenForPromotion() {
        val root = NodeSnapshot(
            bounds = screen,
            children = listOf(
                NodeSnapshot(text = "搜索", bounds = Rect(75, 120, 930, 230)),
                NodeSnapshot(
                    contentDescription = "关闭",
                    bounds = Rect(935, 130, 1025, 220),
                    clickable = true,
                ),
            ),
        )
        assertFalse(AmapAdPopupPolicy.isNavigationLivePromotion(root))
        assertNull(AmapAdPopupPolicy.findCloseTarget(root))
    }

    @Test
    fun chargingPileDialogCloseIsExcludedWithoutPromotion() {
        val root = NodeSnapshot(
            bounds = screen,
            children = listOf(
                NodeSnapshot(
                    bounds = popupBounds,
                    children = listOf(
                        NodeSnapshot(text = "电桩详情", bounds = Rect(278, 600, 801, 680)),
                        NodeSnapshot(
                            viewId = "com.autonavi.minimap:id/iv_close",
                            bounds = closeBounds,
                            clickable = true,
                        ),
                    ),
                ),
            ),
        )
        assertFalse(AmapAdPopupPolicy.isNavigationLivePromotion(root))
        assertNull(AmapAdPopupPolicy.findCloseTarget(root))
    }

    @Test
    fun explicitUpdateCloseWinsEvenWhenPileDetailsRemainBehindIt() {
        val root = navigationLivePopup()
        val withPile = root.copy(
            children = root.children + NodeSnapshot(
                text = "电桩详情",
                bounds = Rect(100, 900, 500, 980),
            ),
        )
        assertTrue(AmapAdPopupPolicy.isNavigationLivePromotion(withPile))
        assertEquals(
            "com.autonavi.minimap:id/iv_close",
            AmapAdPopupPolicy.findCloseTarget(withPile)?.viewId,
        )
    }
}
