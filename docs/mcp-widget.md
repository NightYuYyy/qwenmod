# MCP widget v1

Open **Settings → MCP → Widgets**. Generate a `rikka.widget/v1` document from a connected read-only tool or paste one. Edit the arguments and `refreshMinutes`, then review the server, tool, arguments and interval before confirming. The generated digest uses `{{.}}` as its body to display a bounded text or JSON response. Use a path such as `{{cpu.usage}}` to show a particular field.

- If the launcher supports pinning, confirm placement in its dialog. A one-time callback binds only a newly placed instance. A rejected request is cleared immediately. If you dismiss the launcher dialog, cancel the pending request in Widgets or let it expire after ten minutes.
- If pinning is unavailable, long-press the home screen and add the app’s widget from the launcher’s widget list. Tap the empty widget, choose its number, review the document and confirm the binding.
- Tap a configured widget to manage it. Copy uses the displayed snapshot. Deleting the configuration clears saved data and stops refreshes. Remove the empty widget from the launcher separately. Removing the widget from the launcher also clears its binding.

The fixed `AppWidgetProvider` renders metric, status and digest templates with `RemoteViews`. Presentation fields support `template`, `theme`, `size`, an optional `presentation` object and a solid `background` color. Tool admission requires a current MCP `readOnlyHint`, an enabled server and tool, and no approval requirement. The widget document cannot grant these permissions.

Placement and system updates enqueue an immediate refresh. WorkManager groups periodic work by each widget’s requested interval (15–1440 minutes). Equivalent full configurations share one tool call per batch. Android controls actual delivery times. A failed update keeps the last good snapshot marked stale, or shows an error if no response has succeeded.
