package me.rerere.rikkahub.ui.pages

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.TokenPricing
import me.rerere.rikkahub.data.db.dao.UsageTotals
import me.rerere.rikkahub.ui.pages.setting.PricingEditor
import me.rerere.rikkahub.ui.pages.stats.UsageRange
import me.rerere.rikkahub.ui.pages.stats.UsageStats
import me.rerere.rikkahub.ui.pages.stats.UsageTotalsGrid
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TokenPricingUiTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val saved = mutableStateOf(TokenPricing("provider", "model"))

    private fun openEditor() {
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    PricingEditor(
                        title = "Test model",
                        providerId = "provider",
                        modelId = "model",
                        pricing = saved.value,
                        onChange = { saved.value = it.copy(updatedAt = saved.value.updatedAt + 1) },
                        onClear = { error("Unexpected clear") },
                    )
                }
            }
        }
    }

    @Test
    fun decimalsSurviveRecompositionAndCommitOnImeDoneAndBlur() {
        openEditor()
        val fields = compose.onAllNodes(hasSetTextAction())
        val input = fields[0]
        val cached = fields[1]
        input.performTouchInput { click() }
        input.performTextClearance()
        input.performTextInput("1")
        input.performTextInput(".")
        compose.runOnIdle { saved.value = saved.value.copy(updatedAt = 10) }
        input.assertTextContains("1.")
        input.performTextInput("50")
        compose.runOnIdle { assertEquals(0L, saved.value.inputPriceMicrosPerMillion) }
        input.performImeAction()
        compose.runOnIdle {
            assertEquals(1_500_000L, saved.value.inputPriceMicrosPerMillion)
            assertEquals(11L, saved.value.updatedAt)
        }
        input.assertIsNotFocused()
        input.assertTextContains("1.50")
        cached.performScrollTo().performClick().performTextInput("0.25")
        input.performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(250_000L, saved.value.cachedPriceMicrosPerMillion)
            assertEquals(12L, saved.value.updatedAt)
        }
    }

    @Test
    fun currencySwitchAndSaveRespectInvalidDrafts() {
        openEditor()
        val save = compose.onNodeWithText(context.getString(R.string.common_save))
        val multiplier = compose.onAllNodes(hasSetTextAction())[3]
        compose.onNodeWithText("USD").performScrollTo().performClick().assertIsSelected()
        multiplier.performScrollTo().performClick().performTextReplacement("0.0000001")
        multiplier.performImeAction()
        compose.onNodeWithText(context.getString(R.string.setting_token_pricing_invalid_number))
            .performScrollTo().assertIsDisplayed()
        multiplier.assertTextContains("0.0000001")
        compose.runOnIdle { assertEquals(0L, saved.value.updatedAt) }
        multiplier.performTextReplacement("1.25")
        save.performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals("USD", saved.value.currency)
            assertEquals(1_250_000L, saved.value.multiplierMicros)
        }
        compose.onNodeWithText("CNY").performScrollTo().performClick().assertIsSelected()
        save.performScrollTo().performClick()
        compose.runOnIdle { assertEquals("CNY", saved.value.currency) }
    }

    @Test
    fun statisticsDistinguishUnpricedFreeAndMixedCurrencies() {
        val totals = mutableStateOf(UsageTotals(promptTokens = 5, requestCount = 1, unpricedCount = 1))
        compose.setContent {
            MaterialTheme {
                UsageTotalsGrid(UsageStats(UsageRange.ALL, totals.value, emptyList(), true, emptyList(), emptyList()))
            }
        }
        val unpriced = compose.onNodeWithText(context.getString(R.string.chat_message_usage_unpriced))
        unpriced.assertIsDisplayed()
        compose.onNodeWithText("0.000000").assertDoesNotExist()
        compose.runOnIdle {
            totals.value = totals.value.copy(unpricedCount = 0, costCurrency = "CNY", currencyCount = 1)
        }
        unpriced.assertDoesNotExist()
        compose.onNodeWithText("¥0.000000").assertIsDisplayed()
        compose.runOnIdle { totals.value = totals.value.copy(costCurrency = "USD", costMicros = 16) }
        compose.onNodeWithText("$0.000016").assertIsDisplayed()
        compose.runOnIdle {
            totals.value = totals.value.copy(requestCount = 2, costCurrency = null, currencyCount = 2)
        }
        compose.onNodeWithText(context.getString(R.string.stats_page_mixed_currency)).assertIsDisplayed()
        compose.onNodeWithText("$0.000016").assertDoesNotExist()
    }
}
