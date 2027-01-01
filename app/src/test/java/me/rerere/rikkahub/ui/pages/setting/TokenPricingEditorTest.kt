package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.data.datastore.TokenPricing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TokenPricingEditorTest {
    @Test
    fun decimalInputPreservesExactMicros() {
        assertEquals(0L, parsePrice("0"))
        assertEquals(1L, parsePrice(".000001"))
        assertEquals(1_500_000L, parsePrice(" 1.50 "))
        assertEquals(Long.MAX_VALUE, parsePrice("9223372036854.775807"))
    }

    @Test
    fun invalidPricesCannotTurnIntoFreeRequests() {
        for (text in listOf("", ".", "abc", "-1", "-0.0000001", "0.0000001", "1e30", "9223372036854.775808")) {
            assertNull(text, parsePrice(text))
        }
    }

    @Test
    fun currencyAndPricesAreSavedTogetherWithoutLosingMetadata() {
        val original = TokenPricing("p", "m", note = "custom", updatedAt = 42)
        val usd = original.withPriceInputs("1.50", " ", "0", "0.5", "USD")!!
        assertEquals(
            original.copy(inputPriceMicrosPerMillion = 1_500_000, multiplierMicros = 500_000, currency = "USD"),
            usd,
        )
        val cny = usd.withPriceInputs("1.50", "0", "2", "0.5", "CNY")!!
        assertEquals(
            usd.copy(currency = "CNY", cachedPriceMicrosPerMillion = 0, outputPriceMicrosPerMillion = 2_000_000),
            cny
        )
    }

    @Test
    fun invalidCurrencyCacheOrMultiplierCannotSilentlyChangeThePrice() {
        val original = TokenPricing("p", "m", currency = "USD")
        assertNull(original.withPriceInputs("1", "", "2", "1", "EUR"))
        assertNull(original.withPriceInputs("1", "-", "2", "1", "USD"))
        assertNull(original.withPriceInputs("1", "", "2", "-0.0000001", "USD"))
        assertNull(original.withPriceInputs("1", "", "", "1", "USD"))
    }
}
