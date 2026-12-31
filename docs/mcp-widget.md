# MCP widget v1

The widget is a single fixed `AppWidgetProvider` and uses `RemoteViews` for metric, status, and digest templates. Open Settings, MCP, and the widget button to generate or paste a `rikka.widget/v1` config. The review screen shows the server, tool, arguments, and refresh period before an internal nonce-bound pin request. Launcher pin support is used when available, with the system widget picker as a fallback. A durable binding is written only after the launcher confirms placement. Installed widgets can be deleted from the same screen.

Configurations use trusted MCP `ToolAnnotations.readOnlyHint` metadata. Names and descriptions are never treated as an admission signal. Presentation fields support `template`, `theme`, `size`, an optional `presentation` object, and a solid `background` color. Each widget has its own WorkManager interval, and refreshes are deduplicated across equivalent full configurations during one refresh pass.

Android launcher pin confirmation, OAuth, and network-backed MCP refresh still require device validation. Gradle, Android, device, and full tests were intentionally deferred for the maintainer's resource-protection request in this pass. `git diff --check` is the lightweight check performed here.
