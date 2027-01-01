package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Card
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.TokenPricing
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel
import java.math.BigDecimal
import java.util.Locale

private val pricingCurrencies = listOf("CNY", "USD")

@Composable
fun SettingTokenPricingPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val models = remember(settings.providers) {
        settings.providers.flatMap { provider -> provider.models.map { provider to it } }
    }
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.setting_token_pricing_title)) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                Text(
                    stringResource(R.string.setting_token_pricing_intro),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }
            items(models, key = { (provider, model) -> "${provider.id}:${model.id}" }) { (provider, model) ->
                val providerId = provider.id.toString()
                val modelId = model.id.toString()
                val existing = settings.tokenPricings.firstOrNull {
                    it.providerId == providerId && it.modelId == modelId
                }
                PricingEditor(
                    title = "${provider.name} / ${model.displayName.ifBlank { model.modelId }}",
                    providerId = providerId,
                    modelId = modelId,
                    pricing = existing,
                    onChange = { value ->
                        vm.updateSettings { latest ->
                            val without = latest.tokenPricings.filterNot {
                                it.providerId == providerId && it.modelId == modelId
                            }
                            latest.copy(tokenPricings = without + value.copy(
                                providerId = providerId,
                                modelId = modelId,
                                updatedAt = System.currentTimeMillis(),
                            ))
                        }
                    },
                    onClear = {
                        vm.updateSettings { latest ->
                            latest.copy(tokenPricings = latest.tokenPricings.filterNot {
                                it.providerId == providerId && it.modelId == modelId
                            })
                        }
                    },
                )
            }
        }
    }
}

@Composable
internal fun PricingEditor(
    title: String,
    providerId: String,
    modelId: String,
    pricing: TokenPricing?,
    onChange: (TokenPricing) -> Unit,
    onClear: () -> Unit,
) {
    // Keep drafts tied to the logical provider/model identity. Saving a draft updates
    // settings and changes TokenPricing.updatedAt, which must not recreate these fields.
    var input by rememberSaveable(providerId, modelId) {
        mutableStateOf(formatPrice(pricing?.inputPriceMicrosPerMillion))
    }
    var cached by rememberSaveable(providerId, modelId) {
        mutableStateOf(formatPrice(pricing?.cachedPriceMicrosPerMillion))
    }
    var output by rememberSaveable(providerId, modelId) {
        mutableStateOf(formatPrice(pricing?.outputPriceMicrosPerMillion))
    }
    var multiplier by rememberSaveable(providerId, modelId) {
        mutableStateOf(formatPrice(pricing?.multiplierMicros ?: 1_000_000))
    }
    var currency by rememberSaveable(providerId, modelId) {
        mutableStateOf(pricing?.currency?.uppercase(Locale.ROOT) ?: "CNY")
    }
    var showValidationErrors by rememberSaveable(providerId, modelId) { mutableStateOf(false) }
    var focusedFields by remember(providerId, modelId) { mutableStateOf(emptySet<String>()) }
    val focusManager = LocalFocusManager.current

    fun saveAfterValidation(clearFocus: Boolean) {
        val updated = (pricing ?: TokenPricing(providerId, modelId))
            .withPriceInputs(input, cached, output, multiplier, currency)
        showValidationErrors = updated == null
        if (updated == null) return
        if (updated != pricing) onChange(updated)
        if (clearFocus) {
            focusedFields = emptySet()
            focusManager.clearFocus()
        }
    }

    fun fieldModifier(field: String): Modifier = Modifier
        .fillMaxWidth()
        .onFocusChanged { state ->
            if (state.isFocused) {
                focusedFields = focusedFields + field
            } else if (field in focusedFields) {
                focusedFields = focusedFields - field
                saveAfterValidation(clearFocus = false)
            }
        }

    fun clear() {
        focusedFields = emptySet()
        focusManager.clearFocus()
        onClear()
        input = ""
        cached = ""
        output = ""
        multiplier = formatPrice(1_000_000)
        currency = "CNY"
        showValidationErrors = false
    }

    // 退出页面或条目滚出视口时兜底保存：输入框还有焦点直接返回时不会触发失焦保存。
    // 用 rememberUpdatedState 保证 onDispose 读到的是最新草稿，而不是首次组合时的旧值。
    val latestPricing by rememberUpdatedState(pricing)
    val latestInput by rememberUpdatedState(input)
    val latestCached by rememberUpdatedState(cached)
    val latestOutput by rememberUpdatedState(output)
    val latestMultiplier by rememberUpdatedState(multiplier)
    val latestCurrency by rememberUpdatedState(currency)
    val latestOnChange by rememberUpdatedState(onChange)
    DisposableEffect(providerId, modelId) {
        onDispose {
            val updated = (latestPricing ?: TokenPricing(providerId, modelId))
                .withPriceInputs(
                    latestInput,
                    latestCached,
                    latestOutput,
                    latestMultiplier,
                    latestCurrency,
                )
            if (updated != null && updated != latestPricing) {
                latestOnChange(updated)
            }
        }
    }

    val inputError = showValidationErrors && parsePrice(input) == null
    val cachedError = showValidationErrors && cached.isNotBlank() && parsePrice(cached) == null
    val outputError = showValidationErrors && parsePrice(output) == null
    val multiplierError = showValidationErrors && parsePrice(multiplier) == null
    val errorText = stringResource(R.string.setting_token_pricing_invalid_number)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(stringResource(R.string.setting_token_pricing_value_hint), style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = fieldModifier("input"),
                label = { Text(stringResource(R.string.setting_token_pricing_input)) },
                isError = inputError,
                supportingText = if (inputError) ({ Text(errorText) }) else null,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { saveAfterValidation(clearFocus = true) }),
            )
            OutlinedTextField(
                value = cached,
                onValueChange = { cached = it },
                modifier = fieldModifier("cached"),
                label = { Text(stringResource(R.string.setting_token_pricing_cached)) },
                isError = cachedError,
                supportingText = if (cachedError) ({ Text(errorText) }) else null,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { saveAfterValidation(clearFocus = true) }),
            )
            OutlinedTextField(
                value = output,
                onValueChange = { output = it },
                modifier = fieldModifier("output"),
                label = { Text(stringResource(R.string.setting_token_pricing_output)) },
                isError = outputError,
                supportingText = if (outputError) ({ Text(errorText) }) else null,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { saveAfterValidation(clearFocus = true) }),
            )
            Text(stringResource(R.string.setting_token_pricing_currency), style = MaterialTheme.typography.labelLarge)
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                pricingCurrencies.forEachIndexed { index, option ->
                    SegmentedButton(
                        selected = currency == option,
                        onClick = {
                            currency = option
                            // 币种是单独的按钮，不触发输入框失焦；已有一口价或新填了有效价格的立即保存
                            if (pricing != null ||
                                TokenPricing(providerId, modelId).withPriceInputs(
                                    input, cached, output, multiplier, option
                                ) != null
                            ) {
                                saveAfterValidation(clearFocus = false)
                            }
                        },
                        shape = SegmentedButtonDefaults.itemShape(index, pricingCurrencies.size),
                    ) {
                        Text(option)
                    }
                }
            }
            if (currency !in pricingCurrencies) {
                Text(
                    text = stringResource(R.string.setting_token_pricing_invalid_currency, currency),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            OutlinedTextField(
                value = multiplier,
                onValueChange = { multiplier = it },
                modifier = fieldModifier("multiplier"),
                label = { Text(stringResource(R.string.setting_token_pricing_multiplier)) },
                isError = multiplierError,
                supportingText = if (multiplierError) ({ Text(errorText) }) else null,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { saveAfterValidation(clearFocus = true) }),
            )
            TextButton(onClick = { saveAfterValidation(clearFocus = true) }) { Text(stringResource(R.string.common_save)) }
            if (pricing != null) {
                TextButton(onClick = { clear() }) { Text(stringResource(R.string.setting_token_pricing_clear)) }
            }
        }
    }
}

private fun formatPrice(micros: Long?): String = micros?.let {
    BigDecimal.valueOf(it, 6).stripTrailingZeros().toPlainString()
}.orEmpty()

internal fun TokenPricing.withPriceInputs(
    input: String,
    cached: String,
    output: String,
    multiplier: String,
    currency: String,
): TokenPricing? {
    if (currency !in pricingCurrencies) return null
    return copy(
        inputPriceMicrosPerMillion = parsePrice(input) ?: return null,
        cachedPriceMicrosPerMillion = if (cached.isBlank()) null else parsePrice(cached) ?: return null,
        outputPriceMicrosPerMillion = parsePrice(output) ?: return null,
        multiplierMicros = parsePrice(multiplier) ?: return null,
        currency = currency,
    )
}

internal fun parsePrice(value: String): Long? {
    // Never round a negative or sub-micro draft into a valid zero price.
    if (value.contains('e', ignoreCase = true)) return null
    val decimal = value.trim().toBigDecimalOrNull() ?: return null
    return try {
        decimal.movePointRight(6).longValueExact().takeIf { it >= 0 }
    } catch (_: ArithmeticException) {
        null
    }
}
