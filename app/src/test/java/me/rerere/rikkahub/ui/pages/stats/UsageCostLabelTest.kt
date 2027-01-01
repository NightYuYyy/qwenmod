package me.rerere.rikkahub.ui.pages.stats

import org.junit.Assert.assertEquals
import org.junit.Test

class UsageCostLabelTest {
    @Test
    fun unpricedAndFreeRequestsHaveDistinctLabels() {
        assertEquals("Unpriced", formatUsageCost(0, null, 0, 2, "Unpriced", "Mixed"))
        assertEquals("¥0.000000", formatUsageCost(0, "CNY", 1, 0, "Unpriced", "Mixed"))
        assertEquals("$0.000000", formatUsageCost(0, "USD", 1, 2, "Unpriced", "Mixed"))
    }

    @Test
    fun onlyComparablePricedSubtotalsShowAnAmount() {
        assertEquals("$0.000016", formatUsageCost(16, "USD", 1, 1, "Unpriced", "Mixed"))
        assertEquals("Mixed", formatUsageCost(24, null, 2, 1, "Unpriced", "Mixed"))
        assertEquals("¥9223372036854.775807", formatUsageCost(Long.MAX_VALUE, "CNY", 1, 0, "Unpriced", "Mixed"))
    }
}
