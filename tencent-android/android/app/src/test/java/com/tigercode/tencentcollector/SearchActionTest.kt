package com.tigercode.tencentcollector

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchActionTest {
    @Test fun acceptsCurrentContentDescription() {
        assertTrue(isTencentSearchAction("", "搜索确认", ""))
    }

    @Test fun acceptsLegacyLabelAndTextOrResourceId() {
        assertTrue(isTencentSearchAction("", "搜索", ""))
        assertTrue(isTencentSearchAction("搜索确认", "", ""))
        assertTrue(isTencentSearchAction("", "", "com.tencent.map:id/search_confirm"))
    }

    @Test fun doesNotConfuseBackOrVoiceControlsWithSubmit() {
        assertFalse(isTencentSearchAction("", "搜索返回", ""))
        assertFalse(isTencentSearchAction("", "语音输入", ""))
        assertFalse(isTencentSearchAction("", "", "voice_input"))
    }
}
