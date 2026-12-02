package com.tigercode.evcollector.core

import com.tigercode.evcollector.core.engine.SearchEntryPolicy
import com.tigercode.evcollector.core.model.NodeSnapshot
import com.tigercode.evcollector.core.model.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchEntryPolicyTest {
    private val mi8Keyboard = listOf(Rect(0, 1370, 1080, 2362))

    @Test
    fun lowerSuggestionCannotBeTappedThroughMi8Keyboard() {
        assertTrue(SearchEntryPolicy.isTapObscuredByKeyboard(476, 1510, mi8Keyboard))
        assertFalse(SearchEntryPolicy.isTapObscuredByKeyboard(476, 925, mi8Keyboard))
        // The same coordinates become safe once the input-method window is gone.
        assertFalse(SearchEntryPolicy.isTapObscuredByKeyboard(476, 1510, emptyList()))
    }

    @Test
    fun jitterNearKeyboardEdgeIsAlsoBlocked() {
        assertTrue(SearchEntryPolicy.isTapObscuredByKeyboard(476, 1365, mi8Keyboard))
        assertFalse(SearchEntryPolicy.isTapObscuredByKeyboard(476, 1362, mi8Keyboard))
    }

    @Test
    fun floatingKeyboardOnlyBlocksItsActualRectangle() {
        val bounds = listOf(Rect(500, 1200, 1050, 1800), Rect())
        assertTrue(SearchEntryPolicy.isTapObscuredByKeyboard(750, 1500, bounds))
        assertFalse(SearchEntryPolicy.isTapObscuredByKeyboard(250, 1500, bounds))
        assertFalse(SearchEntryPolicy.isTapObscuredByKeyboard(750, 1900, bounds))
    }

    private fun page(vararg nodes: NodeSnapshot) = NodeSnapshot(
        bounds = Rect(0, 0, 1080, 2280), children = nodes.toList(),
    )

    @Test
    fun suggestionQueryRemainsRecognizableAfterEditorLosesFocus() {
        val editor = NodeSnapshot(
            className = "android.widget.EditText", text = "锐创汽车充电站",
            bounds = Rect(100, 80, 900, 200), focused = false,
        )
        assertTrue(SearchEntryPolicy.hasQueryEditor(page(editor), "锐创汽车充电站"))
        assertFalse(SearchEntryPolicy.hasQueryEditor(page(editor), "云快充充电站(红旗岗站)"))
        assertFalse(SearchEntryPolicy.hasQueryEditor(page(editor.copy(enabled = false)), editor.text))
    }

    @Test
    fun detailTitleOrLowerEditorCannotBeMistakenForSearchContext() {
        val title = NodeSnapshot(text = "锐创汽车充电站", bounds = Rect(100, 80, 900, 200))
        assertFalse(SearchEntryPolicy.hasQueryEditor(page(title), title.text))
        val lowerEditor = title.copy(className = "android.widget.EditText", bounds = Rect(100, 900, 900, 1000))
        assertFalse(SearchEntryPolicy.hasQueryEditor(page(lowerEditor), title.text))
    }

    private val query = "特来电汽车充电站(锦荣铁塔充电站)"
    private fun editor(text: String, enabled: Boolean = true, focused: Boolean = true) = NodeSnapshot(
        text = text, className = "android.widget.EditText", enabled = enabled, focused = focused,
        bounds = Rect(148, 122, 1008, 186),
    )
    private fun searchBar(text: String) = NodeSnapshot(
        contentDescription = "搜索框，$text", bounds = Rect(100, 120, 900, 200),
    )

    @Test
    fun mi8OverlappingPlaceholderCannotOverrideRealQuery() {
        val root = page(editor("充电站", enabled = false, focused = false), editor(query))
        assertEquals(query, SearchEntryPolicy.searchBoxQuery(root))
        assertTrue(SearchEntryPolicy.hasQueryEditor(root, query))
    }

    @Test
    fun emptyRealEditorCannotReusePlaceholderOrPreviousQuery() {
        val root = page(editor(query, enabled = false, focused = false), editor(""), searchBar(query))
        assertEquals("", SearchEntryPolicy.searchBoxQuery(root))
        assertFalse(SearchEntryPolicy.queryMatches(root, query))
        assertFalse(SearchEntryPolicy.hasQueryEditor(root, query))
    }

    @Test
    fun focusedEnabledEditorWinsOverOtherEnabledEditor() {
        val root = page(editor("旧站名", focused = false), editor(query))
        assertEquals(query, SearchEntryPolicy.searchBoxQuery(root))
    }

    @Test
    fun activeEditorAboveStaleResultCardsIsNotSubmittedSearch() {
        val root = page(editor(query), searchBar(query), NodeSnapshot(text = "在此区域搜索"))
        assertTrue(SearchEntryPolicy.queryMatches(root, query))
        assertFalse(SearchEntryPolicy.isConfirmedSearchResults(root, query))
    }

    @Test
    fun submittedResultsAndEmptyResultsAreRecognizedWithMatchingQuery() {
        for (resultText in listOf("在此区域搜索", "未找到信息，换个搜索词")) {
            val root = page(searchBar(query), NodeSnapshot(text = resultText))
            assertTrue(SearchEntryPolicy.isConfirmedSearchResults(root, query))
            assertFalse(SearchEntryPolicy.isConfirmedSearchResults(root, "云快充充电站(红旗岗站)"))
        }
    }

    @Test
    fun appendedCharactersAndLowerUnrelatedEditorsCannotPassQueryValidation() {
        val root = page(editor(query + "%%%%"), searchBar(query))
        assertFalse(SearchEntryPolicy.hasQueryEditor(root, query))
        val lower = editor(query).copy(bounds = Rect(100, 900, 900, 1000))
        assertFalse(SearchEntryPolicy.hasQueryEditor(page(lower, searchBar(query)), query))
    }

}
