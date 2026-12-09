package com.tigercode.evcollector.core.engine

import com.tigercode.evcollector.core.model.NodeSnapshot
import com.tigercode.evcollector.core.model.Rect

/**
 * Recognizes AMap's "导航Live，下一代" update promotion and its unlabeled
 * `iv_close` image button. The close control has no content description, so
 * matching only `关闭` is not sufficient for this popup.
 */
object AmapAdPopupPolicy {
    const val CLOSE_VIEW_ID_SUFFIX = ":id/iv_close"
    const val UPDATE_ARTWORK_VIEW_ID_SUFFIX = ":id/update_item_iv"
    const val UPDATE_ACTION_VIEW_ID_SUFFIX = ":id/button_ensure"

    private const val NAVIGATION_LIVE_TITLE = "导航Live"
    private const val INSTALL_ACTION = "立即安装"
    private const val CHARGING_PILE_DIALOG_TITLE = "电桩详情"
    private const val CLOSE_LABEL = "关闭"

    data class CloseTarget(
        val viewId: String,
        val bounds: Rect,
        val label: String,
    )

    fun isNavigationLivePromotion(root: NodeSnapshot): Boolean {
        var hasUpdateArtwork = false
        var hasNavigationLiveTitle = false
        var hasInstallAction = false

        fun walk(node: NodeSnapshot) {
            if (node.bounds.isValid) {
                val values = "${node.text}\n${node.contentDescription}"
                if (node.viewId.endsWith(UPDATE_ARTWORK_VIEW_ID_SUFFIX)) {
                    hasUpdateArtwork = true
                }
                if (values.contains(NAVIGATION_LIVE_TITLE)) {
                    hasNavigationLiveTitle = true
                }
                if (node.viewId.endsWith(UPDATE_ACTION_VIEW_ID_SUFFIX) ||
                    values.contains(INSTALL_ACTION)
                ) {
                    hasInstallAction = true
                }
            }
            node.children.forEach(::walk)
        }

        walk(root)
        // `update_item_iv` is specific to AMap's update promotion. Keeping the
        // title/action pair as a fallback lets a later build rename the view
        // id without losing popup protection.
        return hasUpdateArtwork || (hasNavigationLiveTitle && hasInstallAction)
    }

    fun findCloseTarget(root: NodeSnapshot): CloseTarget? {
        val promotionPresent = isNavigationLivePromotion(root)
        val chargingPilePresent = containsExactValue(root, CHARGING_PILE_DIALOG_TITLE)
        if (!promotionPresent && chargingPilePresent) return null

        val screenWidth = root.bounds.width.takeIf { it > 0 } ?: 1080
        val screenHeight = root.bounds.height.takeIf { it > 0 } ?: 1920

        fun visit(
            node: NodeSnapshot,
            ancestors: List<Rect>,
            onlyExplicitViewId: Boolean,
        ): CloseTarget? {
            if (isCloseCandidate(node, ancestors, screenWidth, screenHeight, onlyExplicitViewId)) {
                val label = node.text.ifBlank { node.contentDescription }
                return CloseTarget(node.viewId, node.bounds, label)
            }
            val nextAncestors = if (node.bounds.isValid) ancestors + node.bounds else ancestors
            for (child in node.children) {
                visit(child, nextAncestors, onlyExplicitViewId)?.let { return it }
            }
            return null
        }

        // On a page that also exposes the charging-pile close button, only
        // the update promotion's explicit `iv_close` id is safe to click.
        if (promotionPresent) {
            visit(root, emptyList(), onlyExplicitViewId = true)?.let { return it }
            if (chargingPilePresent) return null
        }
        return visit(root, emptyList(), onlyExplicitViewId = false)
    }

    private fun isCloseCandidate(
        node: NodeSnapshot,
        ancestors: List<Rect>,
        screenWidth: Int,
        screenHeight: Int,
        onlyExplicitViewId: Boolean,
    ): Boolean {
        if (!node.clickable || !node.enabled || !node.bounds.isValid) return false

        val explicitViewId = node.viewId.endsWith(CLOSE_VIEW_ID_SUFFIX)
        val hasCloseLabel = node.text.trim() == CLOSE_LABEL ||
            node.contentDescription.trim() == CLOSE_LABEL
        if (!explicitViewId && (onlyExplicitViewId || !hasCloseLabel)) return false

        val hasPopupAncestor = ancestors.any { bounds ->
            bounds.isValid &&
                bounds.top >= (screenHeight * 0.20f).toInt() &&
                bounds.width >= (screenWidth * 0.55f).toInt() &&
                bounds.height >= (screenHeight * 0.30f).toInt()
        }
        val isSearchChromeClose = !hasPopupAncestor &&
            node.bounds.top <= (screenHeight * 0.18f).toInt() &&
            node.bounds.right >= (screenWidth * 0.80f).toInt()
        return !isSearchChromeClose &&
            (hasPopupAncestor || node.bounds.top >= (screenHeight * 0.35f).toInt())
    }

    private fun containsExactValue(root: NodeSnapshot, expected: String): Boolean {
        if (root.text.trim() == expected || root.contentDescription.trim() == expected) return true
        return root.children.any { containsExactValue(it, expected) }
    }
}
