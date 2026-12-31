# Daily behavior diary

The diary is disabled by default and keeps aggregate summaries in app-private
`SharedPreferences`. It reads Android `UsageStatsManager` data only after the
user grants Usage access. No notification content, screenshots, keyboard input,
location, or chat history is collected.

Android may delay `AlarmManager` delivery when the special exact-alarm access is
not granted, and OEM battery policies can delay or stop background delivery.
The feature falls back to `setAndAllowWhileIdle`, reschedules after boot and
clock/time-zone changes, and never backfills a missed day.

The diary posts to the selected conversation when it is available. The default
is the local daily conversation, with an explanation and fallback when a saved
selection is unavailable. Usage access or empty-day summaries are sent as an
explicit status note by default, while the optional skip setting can suppress
that note. Clearing summaries keeps the same-day delivery guard, so clearing
records cannot duplicate a diary that was already sent that day.
