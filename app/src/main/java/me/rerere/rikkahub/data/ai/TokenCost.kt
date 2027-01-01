package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.datastore.TokenPricing
import java.math.BigInteger

/**
 * Immutable copy of the fixed-point values used to price one logical request.
 * Keeping this separate from the settings object prevents a later settings edit
 * from changing a request that is still streaming or retrying.
 */
data class TokenPricingSnapshot(
    val providerId: String,
    val modelId: String,
    val inputPriceMicrosPerMillion: Long,
    val cachedPriceMicrosPerMillion: Long?,
    val outputPriceMicrosPerMillion: Long,
    val currency: String,
    val multiplierMicros: Long,
) {
    fun asTokenPricing() = TokenPricing(
        providerId = providerId,
        modelId = modelId,
        inputPriceMicrosPerMillion = inputPriceMicrosPerMillion,
        cachedPriceMicrosPerMillion = cachedPriceMicrosPerMillion,
        outputPriceMicrosPerMillion = outputPriceMicrosPerMillion,
        currency = currency,
        multiplierMicros = multiplierMicros,
    )

    companion object {
        fun from(pricing: TokenPricing) = TokenPricingSnapshot(
            providerId = pricing.providerId,
            modelId = pricing.modelId,
            inputPriceMicrosPerMillion = pricing.inputPriceMicrosPerMillion,
            cachedPriceMicrosPerMillion = pricing.cachedPriceMicrosPerMillion,
            outputPriceMicrosPerMillion = pricing.outputPriceMicrosPerMillion,
            currency = pricing.currency,
            multiplierMicros = pricing.multiplierMicros,
        )
    }
}

/** A deterministic fixed-point estimate. Monetary values are micro-units per million tokens. */
data class TokenCostEstimate(
    val costMicros: Long,
    val currency: String,
    val normalInputTokens: Int,
    val cachedInputTokens: Int,
    val outputTokens: Int,
)

/**
 * Calculates a request cost using integer arithmetic. [TokenPricing] stores prices in
 * millionths of the currency unit per million tokens and the multiplier in millionths.
 * A null pricing entry means that the request is unpriced.
 */
fun estimateTokenCost(
    pricing: TokenPricing?,
    promptTokens: Int,
    completionTokens: Int,
    cachedTokens: Int,
): TokenCostEstimate? {
    if (pricing == null) return null
    val prompt = promptTokens.coerceAtLeast(0)
    val output = completionTokens.coerceAtLeast(0)
    val cached = cachedTokens.coerceIn(0, prompt)
    val normal = prompt - cached
    val inputPrice = pricing.inputPriceMicrosPerMillion.coerceAtLeast(0)
    val cachedPrice = (pricing.cachedPriceMicrosPerMillion ?: pricing.inputPriceMicrosPerMillion).coerceAtLeast(0)
    val outputPrice = pricing.outputPriceMicrosPerMillion.coerceAtLeast(0)
    // (tokens * micro-currency / 1e6) * multiplier / 1e6.
    val weighted = BigInteger.valueOf(normal.toLong()) * BigInteger.valueOf(inputPrice) +
        BigInteger.valueOf(cached.toLong()) * BigInteger.valueOf(cachedPrice) +
        BigInteger.valueOf(output.toLong()) * BigInteger.valueOf(outputPrice)
    val multiplier = pricing.multiplierMicros.coerceAtLeast(0)
    val cost = if (weighted == BigInteger.ZERO || multiplier == 0L) {
        0L
    } else {
        // Divide only after multiplication so small values are retained. Saturate on
        // overflow because a malformed user-entered price must not wrap negative.
        (weighted * BigInteger.valueOf(multiplier) / BigInteger.valueOf(1_000_000_000_000L))
            .coerceAtMost(BigInteger.valueOf(Long.MAX_VALUE))
            .coerceAtLeast(BigInteger.ZERO)
            .toLong()
    }
    return TokenCostEstimate(cost, pricing.currency, normal, cached, output)
}
