package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.datastore.TokenPricing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TokenCostTest {
    private val pricing = TokenPricing(
        providerId = "provider",
        modelId = "model",
        inputPriceMicrosPerMillion = 1_000_000,
        cachedPriceMicrosPerMillion = 250_000,
        outputPriceMicrosPerMillion = 2_000_000,
        multiplierMicros = 1_500_000,
        currency = "USD",
    )

    @Test
    fun formulaUsesNormalCachedAndOutputTokens() {
        val cost = estimateTokenCost(pricing, promptTokens = 10, completionTokens = 2, cachedTokens = 4)!!
        // ((6 * 1 + 4 * .25 + 2 * 2) * 1.5) is truncated to 16 micro-units.
        assertEquals(16L, cost.costMicros)
        assertEquals(6, cost.normalInputTokens)
        assertEquals(4, cost.cachedInputTokens)
    }

    @Test
    fun cachedTokensAreClampedAndMissingCachedPriceUsesInputPrice() {
        val noCachePrice = pricing.copy(cachedPriceMicrosPerMillion = null)
        val cost = estimateTokenCost(noCachePrice, 10, 0, 99)!!
        assertEquals(15L, cost.costMicros)
        assertEquals(0, cost.normalInputTokens)
        assertEquals(10, cost.cachedInputTokens)
    }

    @Test
    fun absentPricingIsExplicitlyUnpriced() {
        assertNull(estimateTokenCost(null, 10, 2, 0))
    }
}
