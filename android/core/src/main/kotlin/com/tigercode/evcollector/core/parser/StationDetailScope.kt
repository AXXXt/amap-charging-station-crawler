package com.tigercode.evcollector.core.parser

import com.tigercode.evcollector.core.model.NodeSnapshot

/** Recommendation cards below the POI belong to other stations. */
object StationDetailScope {
    private fun isRecommendationHeader(node: NodeSnapshot): Boolean =
        listOf(node.text, node.contentDescription).any {
            it.trim() == "相似服务推荐" || it.trim().startsWith("相似服务推荐，")
        }

    fun hasRecommendations(root: NodeSnapshot): Boolean =
        isRecommendationHeader(root) || root.children.any(::hasRecommendations)

    /** A detail page can unwrap the selected POI title. Never use the search box or related sites. */
    fun hasSiteTitle(root: NodeSnapshot, expected: String, verifiedAddress: String? = null): Boolean {
        fun firstTitle(node: NodeSnapshot): String? {
            if (node.className == "android.widget.EditText") return null
            return listOf(node.contentDescription, node.text).firstOrNull { text ->
                text.length >= 6 && !text.startsWith("搜索框") &&
                    ("充电站" in text || "快充站" in text || "超充站" in text || "充电桩" in text)
            } ?: node.children.firstNotNullOfOrNull(::firstTitle)
        }
        val detail = if (hasRecommendations(root)) withoutRecommendations(root) else root
        val title = firstTitle(detail) ?: return false
        if (!ChargingStationAlias.sameSite(expected, title)) return false
        return verifiedAddress == null || ChargingStationAlias.matchesAddress(
            verifiedAddress, DetailParser.parse(detail).address, verifiedRow = true,
        )
    }

    fun withoutRecommendations(root: NodeSnapshot): NodeSnapshot {
        var reachedRecommendations = false
        fun trim(node: NodeSnapshot): NodeSnapshot? {
            if (reachedRecommendations) return null
            if (isRecommendationHeader(node)) {
                reachedRecommendations = true
                return null
            }
            return node.copy(children = node.children.mapNotNull(::trim))
        }
        return trim(root) ?: NodeSnapshot()
    }
}
