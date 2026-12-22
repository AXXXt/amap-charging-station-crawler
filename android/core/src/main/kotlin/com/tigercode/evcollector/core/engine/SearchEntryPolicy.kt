package com.tigercode.evcollector.core.engine

import com.tigercode.evcollector.core.model.NodeSnapshot
import com.tigercode.evcollector.core.model.Rect
import com.tigercode.evcollector.core.model.PageKind
import com.tigercode.evcollector.core.parser.PageAssessor
import com.tigercode.evcollector.core.parser.StationNameNormalizer

object SearchEntryPolicy {
    const val CLICK_JITTER_PX = 7

    fun isTapObscuredByKeyboard(x: Int, y: Int, keyboardBounds: List<Rect>): Boolean =
        keyboardBounds.any { bounds ->
            bounds.isValid &&
                x >= bounds.left - CLICK_JITTER_PX && x < bounds.right + CLICK_JITTER_PX &&
                y >= bounds.top - CLICK_JITTER_PX && y < bounds.bottom + CLICK_JITTER_PX
        }

    // AMap exposes a disabled placeholder before the real editor at the same
    // coordinates. Always read the enabled editor, even when it is empty.
    fun searchEditor(root: NodeSnapshot): NodeSnapshot? {
        val topLimit = root.bounds.top + maxOf(220, root.bounds.height / 4)
        var first: NodeSnapshot? = null
        var focused: NodeSnapshot? = null
        fun walk(node: NodeSnapshot) {
            if (node.className == "android.widget.EditText" && node.enabled &&
                node.bounds.isValid && node.bounds.top < topLimit
            ) {
                if (first == null) first = node
                if (node.focused) focused = node
            }
            node.children.forEach(::walk)
        }
        walk(root)
        return focused ?: first
    }

    fun hasFocusedSearchInput(root: NodeSnapshot): Boolean = searchEditor(root)?.focused == true

    fun searchBoxQuery(root: NodeSnapshot): String? {
        searchEditor(root)?.let { return it.text.trim() }
        val prefix = Regex("^搜索框[，,：:]\\s*(.*)$")
        var descriptionQuery: String? = null
        var topBarText: String? = null
        fun walk(node: NodeSnapshot) {
            if (node.enabled && node.bounds.isValid &&
                node.className != "android.widget.EditText"
            ) {
                val match = prefix.find(node.contentDescription.trim())
                if (descriptionQuery == null && match != null &&
                    match.groupValues[1].isNotBlank()
                ) descriptionQuery = match.groupValues[1].trim()
                val bounds = node.bounds
                if (topBarText == null && node.text.isNotBlank() &&
                    bounds.top in 70..260 && bounds.bottom <= 300 &&
                    bounds.left >= 80 && bounds.right >= 500 &&
                    node.text !in setOf("搜索", "返回", "关闭")
                ) topBarText = node.text.trim()
            }
            node.children.forEach(::walk)
        }
        walk(root)
        return descriptionQuery ?: topBarText
    }

    fun queryMatches(root: NodeSnapshot, query: String): Boolean {
        val expected = StationNameNormalizer.normalize(query)
        if (expected.isEmpty()) return false
        val displayed = searchBoxQuery(root) ?: return false
        return StationNameNormalizer.normalize(displayed) == expected
    }

    // Hiding the IME may clear focus. An editor is still required so a detail
    // title cannot be mistaken for the input used to request suggestions.
    fun hasQueryEditor(root: NodeSnapshot, query: String): Boolean =
        searchEditor(root) != null && queryMatches(root, query)

    fun isConfirmedSearchResults(root: NodeSnapshot, query: String, expectedAddress: String = ""): Boolean =
        PageAssessor.assess(root).kind == PageKind.SEARCH_RESULTS &&
            !hasFocusedSearchInput(root) &&
            (queryMatches(root, query) || StationMatcher.bestMatch(root, query, expectedAddress) != null)
}
