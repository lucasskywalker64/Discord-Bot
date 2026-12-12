# Keep guild enrollment separate from stored settings

The [legacy import](https://github.com/lucasskywalker64/Discord-Bot/issues/75)
can restore guild settings before anyone proves ownership. Ordinary enrollment
reuses those settings after verification, so imported guilds need no separate
claim flow. Neither stored settings nor bot membership alone enables service.

Removing the bot suspends service and preserves enrollment and settings until
the enrolled owner explicitly reconnects. A temporary Discord outage can recover
automatically.

Explicit detachment and administrator release both clear operational settings
even if the same account later enrolls the same guild. This prevents a future
enrollment from silently resuming old work. Ticket history, transcripts, audit
records and historical access remain intact.
