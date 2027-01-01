# Token pricing v1

Prices are user-entered per provider and model. Input, cached-input, and output prices are stored as integer micro-units per million tokens, with a fixed-point multiplier. Every usage row stores the effective prices, multiplier, currency, and computed amount at request time. Missing pricing remains `NULL` and is shown as **Unpriced**.

The dashboard keeps a single numeric estimate for the selected range. If rows use both CNY and USD, that value is labeled **mixed currencies** and is not converted. Currency conversion and reference prices are intentionally deferred until a later version so historical snapshots remain deterministic.
