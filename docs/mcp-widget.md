# MCP widget v1

The widget is a single fixed `AppWidgetProvider` and uses `RemoteViews` for metric, status, and digest templates. Configurations are limited to `rikka.widget/v1`, declared JSON paths, and user-confirmed read-only MCP tools. Refreshes call the existing `McpManager` directly and are deduplicated by server, tool, and arguments.

Android launcher pin confirmation and rendering require a device or emulator with a launcher that supports `requestPinAppWidget`. The repository's JVM tests cover validation, mapping, parsing, and state logic. A real launcher, OAuth flow, and network-backed MCP server were not available in this environment, so placement and live refresh still need device validation.
