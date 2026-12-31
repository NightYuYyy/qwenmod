# Daily behavior diary

The diary is disabled by default and keeps aggregate summaries in app-private
`SharedPreferences`. It reads Android `UsageStatsManager` data only after the
user grants Usage access. No notification content, screenshots, keyboard input,
location, or chat history is collected.

Android may delay `AlarmManager` delivery when the special exact-alarm access is
not granted, and OEM battery policies can delay or stop background delivery.
The feature falls back to `setAndAllowWhileIdle`, reschedules after boot and
clock/time-zone changes, and never backfills a missed day.

The alarm's persisted `scheduledDate` is the local calendar day represented by
that alarm, while its `PendingIntent` intentionally carries no date extra. If the
alarm is delivered just after midnight, the receiver completes the scheduled day
once and records that date in the same-day delivery guard. A delivery older than
one local day is treated as missed and is skipped, preserving the no-backfill
policy. Rescheduling writes the next trigger date and timestamp, which also
keeps duplicate or stale deliveries from running early.

The diary posts to the selected conversation when it is available. The default
is the local daily conversation, with an explanation and fallback when a saved
selection is unavailable. Usage access or empty-day summaries are sent as an
explicit status note by default, while the optional skip setting can suppress
that note. Clearing summaries keeps the same-day delivery guard, so clearing
records cannot duplicate a diary that was already sent that day.
