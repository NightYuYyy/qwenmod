package me.rerere.rikkahub.ui.floating

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

class FloatingChatPanelHeightTest {
    @Test
    fun phoneHeightMatchesReferencePanel() {
        assertEquals(336f, floatingPanelHeightFor(800.dp).value, 0.01f)
    }

    @Test
    fun smallAvailableHeightClampsToAvailableSpace() {
        assertEquals(240f, floatingPanelHeightFor(240.dp).value, 0f)
    }

    @Test
    fun shortScreensKeepMinimumHeight() {
        assertEquals(300f, floatingPanelHeightFor(650.dp).value, 0f)
    }

    @Test
    fun largeScreensCapPanelHeight() {
        assertEquals(400f, floatingPanelHeightFor(1200.dp).value, 0f)
    }
}
