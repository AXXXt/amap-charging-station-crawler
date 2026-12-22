package com.tigercode.evcollector.core.engine

import com.tigercode.evcollector.core.model.NodeSnapshot
import com.tigercode.evcollector.core.model.StationCandidate
import com.tigercode.evcollector.core.parser.ChargingStationAlias
import com.tigercode.evcollector.core.parser.StationNameNormalizer

data class StationMatch(
    val score: Int,
    val centerX: Int,
    val centerY: Int,
    val description: String,
    val values: List<String> = emptyList(),
    val isNameAlias: Boolean = false,
) {
    /** Only a complete, address-verified alias may replace the name used to check detail pages. */
    fun detailStationName(requestedName: String): String = if (isNameAlias) description else requestedName
}

object StationMatcher {
    private val excludedKeywords = listOf(
        "搜索框",
        "扫码充电补贴",
        "扫码优惠",
        "充电桩二维码",
        "高德红包",
        "领取",
        "查看地图",
        "展开列表",
    )

    private val stationDetailKeywords = listOf(
        "公里",
        "停车费",
        "/度",
        "桩",
        "快充",
        "超充",
        "有人充电",
    )

    private const val MIN_PARTIAL_MATCH_LENGTH = 6
    private const val NAME_ALIAS_SCORE = 600
    private const val SITE_ALIAS_SCORE = 960

    fun listViewport(root: NodeSnapshot): com.tigercode.evcollector.core.model.Rect? {
        var best: NodeSnapshot? = null

        fun walk(node: NodeSnapshot) {
            if (node.scrollable && node.bounds.isValid) {
                val isRecyclerView = node.className.contains("RecyclerView", ignoreCase = true)
                val bestIsRecyclerView = best?.className?.contains("RecyclerView", ignoreCase = true) == true
                val area = (node.bounds.right - node.bounds.left).toLong() *
                    (node.bounds.bottom - node.bounds.top).toLong()
                val bestArea = best?.let {
                    (it.bounds.right - it.bounds.left).toLong() *
                        (it.bounds.bottom - it.bounds.top).toLong()
                } ?: -1L
                if (best == null || (isRecyclerView && !bestIsRecyclerView) ||
                    (isRecyclerView == bestIsRecyclerView && area > bestArea)
                ) {
                    best = node
                }
            }
            node.children.forEach(::walk)
        }

        walk(root)
        return best?.bounds
    }

    fun visibleStationCards(root: NodeSnapshot): List<StationCandidate> {
        val cards = mutableListOf<StationCandidate>()
        val viewport = listViewport(root)

        fun walk(node: NodeSnapshot) {
            val description = node.contentDescription.trim()
            val text = node.text.trim()
            val label = description.ifEmpty { text }
            val subtreeText = collectText(node)
            if (node.clickable && isStationCard(node, label, subtreeText, viewport, root.bounds)) {
                val clickVisible = node.bounds.height >= 180
                cards.add(
                    StationCandidate(
                        name = label,
                        centerX = node.bounds.centerX,
                        centerY = node.bounds.centerY,
                        bounds = node.bounds,
                        clickVisible = clickVisible,
                    )
                )
            }
            node.children.forEach { walk(it) }
        }

        walk(root)
        return cards
            .distinctBy { "${StationNameNormalizer.normalize(it.name)}:${it.bounds}" }
            .sortedWith(compareBy({ it.centerY ?: 0 }, { it.centerX ?: 0 }))
    }

    /**
     * Return a conservative swipe distance for a paged search-result list.
     *
     * A full-screen swipe is not a stable unit across devices: on a 2400 px
     * screen it can move several AMap cards at once. Use the typical visible
     * card height instead so that previous cards remain on screen as an
     * overlap anchor after the swipe.
     */
    fun recommendedScrollDistance(root: NodeSnapshot): Int? {
        val viewport = listViewport(root) ?: return null
        val cardHeights = visibleStationCards(root)
            .mapNotNull { it.bounds?.height }
            .filter { it in 160..760 }

        if (cardHeights.isEmpty()) {
            // A missing card height is normally a transient accessibility
            // snapshot. Do not fling through a full page in that case.
            return (viewport.height * 0.28f).toInt().coerceIn(260, 620)
        }

        val sorted = cardHeights.sorted()
        val median = sorted[sorted.size / 2]
        val overlapMargin = maxOf(18, median / 12)
        val viewportCap = maxOf(260, (viewport.height * 0.42f).toInt())
        return (median + overlapMargin).coerceIn(260, viewportCap)
    }

    fun bestMatch(
        root: NodeSnapshot,
        stationName: String,
        expectedAddress: String = "",
    ): StationMatch? {
        val addressShingles = addressShingles(expectedAddress)
        var best: StationMatch? = null
        var bestRank = Long.MIN_VALUE
        val aliasRows = mutableSetOf<Pair<Int, Int>>()

        fun walk(node: NodeSnapshot) {
            if (node.clickable) {
                val description = node.contentDescription.trim()
                val text = node.text.trim()
                val label = description.ifEmpty { text }
                val values = collectText(node)
                if (isStationCard(node, label, values, null, root.bounds)) {
                    val score = stationMatchScore(stationName, label, expectedAddress, values)
                    if (score > 0 && node.bounds.isValid) {
                        val candidate = StationMatch(
                            score = score,
                            centerX = node.bounds.centerX,
                            centerY = node.bounds.centerY,
                            description = label,
                            values = listOf(values),
                            isNameAlias = score == NAME_ALIAS_SCORE || score == SITE_ALIAS_SCORE,
                        )
                        if (score == SITE_ALIAS_SCORE) aliasRows += candidate.centerX to candidate.centerY
                        val rank = candidateRank(score, addressShingles, values)
                        if (best == null || rank > bestRank) {
                            best = candidate
                            bestRank = rank
                        }
                    }
                }
            }
            node.children.forEach { walk(it) }
        }

        walk(root)
        // Price, pile counts and list order cannot resolve two equally valid branches.
        return best?.takeUnless { it.score == SITE_ALIAS_SCORE && aliasRows.size > 1 }
    }

    /**
     * Name score is the primary key. Address overlap breaks ties between
     * same-name cards; dynamic data (price / pile counts) is the final
     * tie-breaker so a card that can actually be collected wins.
     */
    private fun candidateRank(
        nameScore: Int,
        expectedShingles: Set<String>,
        candidateText: String,
    ): Long {
        val normalized = normalizeAddressText(candidateText)
        val addressHits = expectedShingles.count { it in normalized }.coerceAtMost(9)
        val dataBonus = if (hasDynamicStationData(candidateText)) 1 else 0
        return nameScore.toLong() * 10000L + addressHits.toLong() * 100L + dataBonus.toLong()
    }

    private fun addressShingles(address: String): Set<String> {
        val normalized = normalizeAddressText(address)
        if (normalized.length < 3) return emptySet()
        return normalized.windowed(3).toSet()
    }

    private fun normalizeAddressText(value: String): String =
        value.replace(Regex("[\\s·,，。.、\\-—()（）]"), "")

    private fun hasDynamicStationData(text: String): Boolean {
        if (text.isBlank()) return false
        if (Regex("空\\s*\\d+\\s*/\\s*\\d+").containsMatchIn(text)) return true
        if (Regex("(?:¥|￥)?\\s*\\d+(?:\\.\\d+)?\\s*(?:元)?\\s*/\\s*度").containsMatchIn(text)) return true
        // Do not use "超充"/"快充" here: they often appear inside the station
        // name itself (e.g. 重卡超充电站) and would tie every same-name card.
        return listOf("停车费", "有人充电", "空闲", "忙碌").any { it in text }
    }

    /**
     * Match a search-suggestion item. Suggestion rows often contain only a
     * station name and an address, so the stricter result-card checks used by
     * [bestMatch] must not be applied here.
     */
    fun bestSuggestionMatch(
        root: NodeSnapshot,
        stationName: String,
        expectedAddress: String = "",
    ): StationMatch? {
        val allNodes = mutableListOf<NodeSnapshot>()
        fun collect(node: NodeSnapshot) {
            allNodes.add(node)
            node.children.forEach(::collect)
        }
        collect(root)

        data class Candidate(val match: StationMatch, val poiLike: Boolean, val height: Int)

        val candidates = mutableListOf<Candidate>()
        fun walk(node: NodeSnapshot) {
            if (node.clickable) {
                val description = node.contentDescription.trim()
                val text = node.text.trim()
                val label = description.ifEmpty { text }
                if (
                    label.isNotBlank() &&
                    node.bounds.isValid &&
                    node.bounds.height >= 48 &&
                    !isTopSearchInput(node, root.bounds)
                ) {
                    val hasStationName =
                        (label.contains("充") && label.contains("站")) || label.contains("电站")
                    if (hasStationName) {
                        val values = collectText(node)
                        val score = stationMatchScore(stationName, label, expectedAddress, values)
                        if (score > 0) {
                            val poiLike = node.bounds.height >= 80 || hasActionSibling(node, allNodes)
                            candidates.add(
                                Candidate(
                                    match = StationMatch(
                                        score = score,
                                        centerX = node.bounds.centerX,
                                        centerY = node.bounds.centerY,
                                        description = label,
                                        values = listOf(values),
                                        isNameAlias = score == NAME_ALIAS_SCORE || score == SITE_ALIAS_SCORE,
                                    ),
                                    poiLike = poiLike,
                                    height = node.bounds.height,
                                )
                            )
                        }
                    }
                }
            }
            node.children.forEach(::walk)
        }

        walk(root)
        // Search-action rows and POI suggestions can have the same title. Prefer
        // the POI row (taller and/or paired with 打车/路线); only fall back to a
        // plain row when no POI-like candidate exists.
        val preferred = candidates.filter { it.poiLike }.ifEmpty { candidates }
        val best = preferred.maxWithOrNull(
            compareBy<Candidate> { it.match.score }
                .thenBy { it.poiLike }
                .thenBy { it.height }
                .thenBy { -it.match.centerY },
        )?.match ?: return null
        if (best.score == SITE_ALIAS_SCORE && candidates.any {
                it.match.score == SITE_ALIAS_SCORE &&
                    (it.match.centerX != best.centerX || it.match.centerY != best.centerY)
            }) return null
        return best
    }

    private fun hasActionSibling(node: NodeSnapshot, allNodes: List<NodeSnapshot>): Boolean {
        if (!node.bounds.isValid) return false
        return allNodes.any { candidate ->
            if (!candidate.bounds.isValid) return@any false
            val label = candidate.contentDescription.ifBlank { candidate.text }
            (label == "打车" || label == "路线") &&
                minOf(node.bounds.bottom, candidate.bounds.bottom) >
                maxOf(node.bounds.top, candidate.bounds.top)
        }
    }

    private fun isStationCard(
        node: NodeSnapshot,
        label: String,
        subtreeText: String,
        viewport: com.tigercode.evcollector.core.model.Rect?,
        rootBounds: com.tigercode.evcollector.core.model.Rect,
    ): Boolean {
        if (!node.clickable || label.isBlank() || !node.bounds.isValid) return false
        if (excludedKeywords.any { it in label || it in subtreeText }) return false
        if (isTopSearchInput(node, rootBounds)) return false
        val hasStationName =
            (label.contains("充") && label.contains("站")) || label.contains("电站")
        if (!hasStationName) return false
        if (viewport != null && visibleHeight(node.bounds, viewport) <= 0) return false
        if (node.bounds.height < 48) return false
        return stationDetailKeywords.any { it in subtreeText } || node.children.isEmpty()
    }

    private fun isTopSearchInput(
        node: NodeSnapshot,
        rootBounds: com.tigercode.evcollector.core.model.Rect,
    ): Boolean {
        val screenWidth = rootBounds.width.takeIf { it > 0 } ?: 1080
        val screenHeight = rootBounds.height.takeIf { it > 0 } ?: 2280
        val topLimit = rootBounds.top + maxOf(220, screenHeight / 7)
        return node.bounds.top < topLimit &&
            node.bounds.height <= maxOf(180, screenHeight / 10) &&
            node.bounds.width >= (screenWidth * 0.55f).toInt()
    }

    private fun visibleHeight(
        bounds: com.tigercode.evcollector.core.model.Rect,
        viewport: com.tigercode.evcollector.core.model.Rect,
    ): Int =
        (minOf(bounds.bottom, viewport.bottom) - maxOf(bounds.top, viewport.top)).coerceAtLeast(0)

    private fun collectText(node: NodeSnapshot): String {
        val values = mutableListOf<String>()
        fun walk(current: NodeSnapshot) {
            if (current.text.isNotBlank()) values.add(current.text)
            if (current.contentDescription.isNotBlank()) values.add(current.contentDescription)
            current.children.forEach(::walk)
        }
        walk(node)
        return values.joinToString("\n")
    }

    private fun stationMatchScore(
        targetLabel: String,
        candidateLabel: String,
        expectedAddress: String,
        candidateText: String,
    ): Int {
        if (StationNameNormalizer.isUnqualifiedMatchCandidate(targetLabel, candidateLabel)) return 0
        val targetName = StationNameNormalizer.normalize(targetLabel)
        val candidateName = StationNameNormalizer.normalize(candidateLabel)
        if (targetName.isEmpty() || candidateName.isEmpty()) return 0
        if (candidateName == targetName) return 1000
        if (ChargingStationAlias.sameSite(targetLabel, candidateLabel)) {
            val location = candidateText.lineSequence().filterNot { it.trim() == candidateLabel }.joinToString("\n")
            return if (ChargingStationAlias.matchesAddress(expectedAddress, location)) SITE_ALIAS_SCORE else 0
        }
        if (minOf(targetName.length, candidateName.length) < MIN_PARTIAL_MATCH_LENGTH) return 0
        return when {
            targetName in candidateName -> 800 + targetName.length
            candidateName in targetName -> 700 + candidateName.length
            StationNameAliasMatcher.matches(targetLabel, candidateLabel, expectedAddress, candidateText) -> NAME_ALIAS_SCORE
            else -> 0
        }
    }
}
